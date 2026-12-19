package io.github.djasdh.hermes_go.offline.management

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals

/**
 * 离线模型仓库/下载/导入/租约生命周期契约与测试专用反射适配器。
 *
 * 基线期生产包 `io.github.djasdh.hermes_go.offline.management` 尚不存在；
 * 本文件只用反射绑定生产类型，因此测试在基线期可以编译，并在每个用例中给出
 * `RED[missing-capability]` / `RED[contract-mismatch]` 失败。
 *
 * 生产接口冻结如下（全部 public，位于 `io.github.djasdh.hermes_go.offline.management`）：
 *
 * ```kotlin
 * enum class ModelManagementErrorCode {
 *     INVALID_ARGUMENT, NOT_FOUND, CHECKSUM_MISMATCH, SIZE_MISMATCH,
 *     DOWNLOAD_FAILED, NO_SOURCE_AVAILABLE, IO_ERROR,
 * }
 *
 * class ModelManagementException(
 *     val code: ModelManagementErrorCode,
 *     message: String,
 *     cause: Throwable? = null,
 * ) : Exception(message, cause)
 *
 * data class ModelSource(val url: String, val domestic: Boolean = false)
 *
 * data class ModelDescriptor(
 *     val id: String,
 *     val version: String,
 *     val fileName: String,
 *     val sizeBytes: Long,
 *     val sha256: String,
 *     val sources: List<ModelSource> = emptyList(),
 * )
 *
 * data class InstalledModel(
 *     val id: String,
 *     val version: String,
 *     val file: File,
 *     val sizeBytes: Long,
 *     val sha256: String,
 * )
 *
 * data class DownloadPolicy(
 *     val probeWindowMs: Long = 5_000L,
 *     val maxConcurrentProbes: Int = 2,
 *     val connectTimeoutMs: Int = 5_000,
 *     val readTimeoutMs: Int = 10_000,
 * )
 *
 * class ModelRepository(
 *     val rootDir: File,
 *     val cacheDir: File = File(rootDir, ".cache"),
 * ) {
 *     fun modelFile(descriptor: ModelDescriptor): File
 *     fun installed(descriptor: ModelDescriptor): InstalledModel?
 *     fun listInstalled(descriptors: List<ModelDescriptor>): List<InstalledModel>
 *     fun verify(model: InstalledModel): Boolean
 *     fun importVerified(descriptor: ModelDescriptor, source: File): InstalledModel
 * }
 *
 * class ModelDownloader(
 *     private val repository: ModelRepository,
 *     private val policy: DownloadPolicy = DownloadPolicy(),
 * ) {
 *     fun selectSource(sources: List<ModelSource>): ModelSource
 *     fun download(descriptor: ModelDescriptor): InstalledModel
 * }
 *
 * fun interface ModelLoader {
 *     fun load(model: InstalledModel): AutoCloseable
 * }
 *
 * class ModelLease internal constructor(
 *     val model: InstalledModel,
 *     val handle: AutoCloseable,
 *     private val onClose: () -> Unit,
 * ) : AutoCloseable {
 *     override fun close()
 * }
 *
 * class ModelLeaseManager(private val loader: ModelLoader) {
 *     fun acquire(model: InstalledModel): ModelLease
 *     fun loadedCount(): Int
 * }
 * ```
 *
 * 行为约定（由测试冻结，参考 Android AtomicFile、RFC 9110 Range/If-Range/206/200/416）：
 * - 最终模型路径固定为 `rootDir/<id>/<version>/<fileName>`，缓存/临时文件只在 `cacheDir`；
 *   `installed` 每次都按大小与 SHA-256 复核，不信任旧元数据；`listInstalled` 保持入参顺序且只返回已验证项。
 * - `importVerified` 先校验来源大小与 SHA-256，再经临时文件原子替换目标；失败不改变旧目标且不残留临时文件。
 * - 测速探测并行执行，总窗口默认 5 秒，同时探测数不超过 `maxConcurrentProbes`；可响应源中优先
 *   `domestic=true`，同组按单次探测延迟升序，平局保持输入顺序；全部失败/超时抛 `NO_SOURCE_AVAILABLE`。
 * - `download` 若已安装则直接返回且不发网络请求；否则先选源。下载按模型 id/version/fileName 隔离缓存分片
 *   和校验器；遗留分片优先发 `Range: bytes=<len>-` 与 `If-Range`；206 校验起点/总长/ETag（变化则丢弃重下），
 *   200 丢弃分片从零重写，416 同样丢弃重下。单个源一次传输尝试；读流中断抛 `DOWNLOAD_FAILED` 并保留
 *   已落盘分片供下次调用（甚至全新实例）续传。完整后校验大小/SHA-256，失败抛对应错误且不覆盖已装模型。
 * - `ModelLeaseManager` 按模型身份复用同一个 `AutoCloseable` 句柄；仅最后一个租约关闭时卸载一次，
 *   lease.close 幂等；加载失败不得污染池，之后可重试；并发 acquire 同一模型只加载一次。
 */
internal const val MANAGEMENT_PACKAGE = "io.github.djasdh.hermes_go.offline.management"

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal data class SourceFixture(val url: String, val domestic: Boolean = false)

internal data class DescriptorFixture(
    val id: String,
    val version: String,
    val fileName: String,
    val bytes: ByteArray,
    val sha256: String = sha256Hex(bytes),
    val sizeBytes: Long = bytes.size.toLong(),
    val sources: List<SourceFixture> = emptyList(),
) {
    fun toProduction(): Any = ManagementBridge.construct(
        "ModelDescriptor",
        id,
        version,
        fileName,
        sizeBytes,
        sha256,
        sources.map { ManagementBridge.construct("ModelSource", it.url, it.domestic) },
    )
}

internal data class DownloadPolicyFixture(
    val probeWindowMs: Long = 5_000L,
    val maxConcurrentProbes: Int = 2,
    val connectTimeoutMs: Int = 5_000,
    val readTimeoutMs: Int = 10_000,
) {
    fun toProduction(): Any = ManagementBridge.construct(
        "DownloadPolicy",
        probeWindowMs,
        maxConcurrentProbes,
        connectTimeoutMs,
        readTimeoutMs,
    )
}

internal object ManagementBridge {
    fun productionClass(name: String): Class<*> {
        val fq = "$MANAGEMENT_PACKAGE.$name"
        return try {
            Class.forName(fq, true, ManagementBridge::class.java.classLoader)
        } catch (error: ClassNotFoundException) {
            throw AssertionError(
                "RED[missing-capability]: 缺少生产类 $fq（接口契约见 ManagementTestSupport.kt）",
                error,
            )
        }
    }

    private fun primitiveWrapper(type: Class<*>): Class<*>? = when (type) {
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
        Short::class.javaPrimitiveType -> Short::class.javaObjectType
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        Double::class.javaPrimitiveType -> Double::class.javaObjectType
        Char::class.javaPrimitiveType -> Char::class.javaObjectType
        else -> null
    }

    private fun accepts(param: Class<*>, arg: Any?): Boolean {
        if (arg == null) return !param.isPrimitive
        val effective = if (param.isPrimitive) primitiveWrapper(param)!! else param
        return effective.isInstance(arg)
    }

    private fun describeArgs(args: Array<out Any?>): String =
        args.joinToString(", ", "(", ")") { it?.javaClass?.name ?: "null" }

    private inline fun <T> invokeReflectively(block: () -> T): T = try {
        block()
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    fun construct(name: String, vararg args: Any?): Any {
        val type = productionClass(name)
        val constructor = type.constructors.firstOrNull { candidate ->
            candidate.parameterCount == args.size &&
                candidate.parameterTypes.indices.all { index -> accepts(candidate.parameterTypes[index], args[index]) }
        } ?: throw AssertionError(
            "RED[contract-mismatch]: ${type.name} 缺少匹配的生产构造器 ${describeArgs(args)}",
        )
        return invokeReflectively { constructor.newInstance(*args) }
    }

    fun constructNoArg(name: String): Any {
        val type = productionClass(name)
        val constructor = try {
            type.getDeclaredConstructor()
        } catch (error: NoSuchMethodException) {
            throw AssertionError(
                "RED[contract-mismatch]: ${type.name} 需要带默认值的无参构造器（所有主构造参数都有默认值）",
                error,
            )
        }
        return invokeReflectively { constructor.newInstance() }
    }

    fun call(target: Any, name: String, vararg args: Any?): Any? {
        val type = target.javaClass
        val method = type.methods.firstOrNull { candidate ->
            candidate.name == name &&
                candidate.parameterCount == args.size &&
                candidate.parameterTypes.indices.all { index -> accepts(candidate.parameterTypes[index], args[index]) }
        } ?: throw AssertionError(
            "RED[contract-mismatch]: ${type.name}.$name${describeArgs(args)} 不存在",
        )
        return invokeReflectively { method.invoke(target, *args) }
    }

    fun defaultDownloadPolicy(): Any = constructNoArg("DownloadPolicy")
}

internal class InstalledFixture(val raw: Any) {
    val id: String = ManagementBridge.call(raw, "getId") as String
    val version: String = ManagementBridge.call(raw, "getVersion") as String
    val file: File = ManagementBridge.call(raw, "getFile") as File
    val sizeBytes: Long = (ManagementBridge.call(raw, "getSizeBytes") as Number).toLong()
    val sha256: String = ManagementBridge.call(raw, "getSha256") as String
}

internal class RepositoryFixture(root: File, cache: File) {
    val raw: Any = ManagementBridge.construct("ModelRepository", root, cache)

    fun modelFile(descriptor: DescriptorFixture): File =
        ManagementBridge.call(raw, "modelFile", descriptor.toProduction()) as File

    fun installed(descriptor: DescriptorFixture): InstalledFixture? =
        ManagementBridge.call(raw, "installed", descriptor.toProduction())?.let(::InstalledFixture)

    fun listInstalled(descriptors: List<DescriptorFixture>): List<InstalledFixture> =
        (ManagementBridge.call(raw, "listInstalled", descriptors.map { it.toProduction() }) as List<*>)
            .filterNotNull()
            .map(::InstalledFixture)

    fun verify(model: InstalledFixture): Boolean =
        ManagementBridge.call(raw, "verify", model.raw) as Boolean

    fun importVerified(descriptor: DescriptorFixture, source: File): InstalledFixture =
        InstalledFixture(
            ManagementBridge.call(raw, "importVerified", descriptor.toProduction(), source)
                ?: throw AssertionError("importVerified 返回了 null"),
        )
}

internal class DownloaderFixture(
    repository: RepositoryFixture,
    policy: DownloadPolicyFixture = DownloadPolicyFixture(),
) {
    val raw: Any = ManagementBridge.construct("ModelDownloader", repository.raw, policy.toProduction())

    fun selectSource(sources: List<SourceFixture>): SourceFixture {
        val productionSources = sources.map { ManagementBridge.construct("ModelSource", it.url, it.domestic) }
        val result = ManagementBridge.call(raw, "selectSource", productionSources)
            ?: throw AssertionError("selectSource 返回了 null")
        return SourceFixture(
            url = ManagementBridge.call(result, "getUrl") as String,
            domestic = ManagementBridge.call(result, "getDomestic") as Boolean,
        )
    }

    fun download(descriptor: DescriptorFixture): InstalledFixture =
        InstalledFixture(
            ManagementBridge.call(raw, "download", descriptor.toProduction())
                ?: throw AssertionError("download 返回了 null"),
        )
}

internal class FakeLoadedHandle : AutoCloseable {
    val closeCalls = AtomicInteger(0)
    override fun close() {
        closeCalls.incrementAndGet()
    }
}

internal class LoaderProbe {
    val loadCalls = AtomicInteger(0)
    val handles = CopyOnWriteArrayList<FakeLoadedHandle>()

    @Volatile
    var failure: Throwable? = null

    @Volatile
    var failOnce: Boolean = false

    fun load(): AutoCloseable {
        loadCalls.incrementAndGet()
        failure?.let { error ->
            if (failOnce) failure = null
            throw error
        }
        val handle = FakeLoadedHandle()
        handles += handle
        return handle
    }
}

internal class LeaseFixture(val raw: Any) {
    val model: InstalledFixture = InstalledFixture(ManagementBridge.call(raw, "getModel")!!)
    val handle: AutoCloseable = ManagementBridge.call(raw, "getHandle") as AutoCloseable
    fun close() {
        ManagementBridge.call(raw, "close")
    }
}

internal class LeaseManagerFixture(val loaderProbe: LoaderProbe) {
    private val raw: Any

    init {
        val loaderClass = ManagementBridge.productionClass("ModelLoader")
        val proxy = Proxy.newProxyInstance(
            loaderClass.classLoader ?: LeaseManagerFixture::class.java.classLoader,
            arrayOf(loaderClass),
        ) { _, method, _ ->
            when (method.name) {
                "load" -> loaderProbe.load()
                "toString" -> "LoaderProbe"
                "hashCode" -> System.identityHashCode(loaderProbe)
                "equals" -> false
                else -> throw UnsupportedOperationException("unexpected ModelLoader call: ${method.name}")
            }
        }
        raw = ManagementBridge.construct("ModelLeaseManager", proxy)
    }

    fun acquire(model: InstalledFixture): LeaseFixture =
        LeaseFixture(ManagementBridge.call(raw, "acquire", model.raw)!!)

    fun loadedCount(): Int = (ManagementBridge.call(raw, "loadedCount") as Number).toInt()
}

internal fun expectManagementError(expectedCode: String? = null, block: () -> Unit): Throwable {
    var thrown: Throwable? = null
    try {
        block()
    } catch (error: Throwable) {
        thrown = error
    }
    val error = thrown ?: throw AssertionError(
        "期望抛出 ModelManagementException(${expectedCode ?: "*"}) 但调用正常返回",
    )
    if (error is AssertionError) throw error
    assertEquals(
        "期望生产异常 ModelManagementException，实际 ${error.javaClass.name}: ${error.message}",
        "$MANAGEMENT_PACKAGE.ModelManagementException",
        error.javaClass.name,
    )
    if (expectedCode != null) {
        val code = ManagementBridge.call(error, "getCode").toString()
        assertEquals("错误码不符：${error.message}", expectedCode, code)
    }
    return error
}

internal data class RecordedRequest(
    val method: String,
    val path: String,
    val headers: Map<String, List<String>>,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    val range: String? get() = header("Range")
    val ifRange: String? get() = header("If-Range")
}

/** JDK 本地 HTTP 测试服务器；应答逻辑由用例注入，支持并发探测与主动断流。 */
internal class LocalHttpServer(
    private val path: String = "/model.litertlm",
    private val handler: (TestHttpExchange, RecordedRequest) -> Unit,
) : AutoCloseable {
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "management-http-test").apply { isDaemon = true }
    }
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val acceptThread = Thread({
        while (!serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            executor.execute { handleConnection(socket) }
        }
    }, "management-http-accept").apply {
        isDaemon = true
        start()
    }

    val url: String get() = "http://127.0.0.1:${serverSocket.localPort}$path"
    val recorded: List<RecordedRequest> get() = requests.toList()
    fun requestCount(method: String? = null): Int =
        if (method == null) requests.size else requests.count { it.method.equals(method, ignoreCase = true) }

    fun clearRecords() {
        requests.clear()
    }

    private fun handleConnection(socket: Socket) {
        var exchange: TestHttpExchange? = null
        try {
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val requestPath = target.substringBefore('?')
            val headers = linkedMapOf<String, MutableList<String>>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers.getOrPut(name) { mutableListOf() } += value
            }
            val record = RecordedRequest(method, requestPath, headers.mapValues { it.value.toList() })
            requests += record
            exchange = TestHttpExchange(socket, method, requestPath)
            try {
                handler(exchange, record)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: IOException) {
                // 测试中客户端取消或服务端主动断流都可能走到这里。
            } catch (_: Throwable) {
                // 客户端在超时后关闭连接时写响应会失败；不向测试线程抛出。
            }
        } catch (_: Throwable) {
            // 连接建立/解析失败不向测试线程抛出。
        } finally {
            try {
                exchange?.close()
            } catch (_: Throwable) {
            }
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ArrayList<Byte>(128)
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.ISO_8859_1)
            if (value == '\n'.code) {
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
                return String(bytes.toByteArray(), Charsets.ISO_8859_1)
            }
            bytes += value.toByte()
        }
    }

    override fun close() {
        try {
            serverSocket.close()
        } catch (_: Throwable) {
        }
        acceptThread.interrupt()
        executor.shutdownNow()
        executor.awaitTermination(1, TimeUnit.SECONDS)
    }
}

internal class ResponseHeaderMap {
    private val values = linkedMapOf<String, String>()
    fun set(name: String, value: String) {
        values[name] = value
    }

    fun entries(): List<Pair<String, String>> = values.toList()
}

/** 与 com.sun.net.httpserver.HttpExchange 部分同形的最小实现，避免依赖 jdk.httpserver 模块。 */
internal class TestHttpExchange(
    private val socket: Socket,
    val requestMethod: String,
    val requestPath: String,
) {
    val responseHeaders = ResponseHeaderMap()
    private val output = BufferedOutputStream(socket.getOutputStream())
    private var headersSent = false
    private var bodyClosed = false
    val responseBody: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            ensureHeadersSent()
            output.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            ensureHeadersSent()
            output.write(b, off, len)
        }

        override fun flush() {
            output.flush()
        }

        override fun close() {
            if (bodyClosed) return
            bodyClosed = true
            try {
                output.flush()
            } catch (_: IOException) {
            }
            try {
                socket.shutdownOutput()
            } catch (_: IOException) {
            }
        }
    }

    private fun ensureHeadersSent() {
        if (!headersSent) sendResponseHeaders(200, -1)
    }

    fun sendResponseHeaders(status: Int, responseLength: Long) {
        if (headersSent) return
        headersSent = true
        val reason = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Status"
        }
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        val hasContentLength = responseHeaders.entries().any { it.first.equals("Content-Length", ignoreCase = true) }
        if (!hasContentLength && responseLength >= 0) {
            builder.append("Content-Length: ").append(responseLength).append("\r\n")
        }
        builder.append("Connection: close\r\n")
        for ((name, value) in responseHeaders.entries()) {
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        builder.append("\r\n")
        output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    fun close() {
        if (!headersSent) {
            try {
                sendResponseHeaders(503, -1)
            } catch (_: Throwable) {
            }
        }
        try {
            responseBody.close()
        } catch (_: Throwable) {
        }
        try {
            socket.close()
        } catch (_: Throwable) {
        }
    }
}

internal fun parseRangeStart(range: String?): Long? {
    val match = range?.let { Regex("^bytes=(\\d+)-(\\d*)$").matchEntire(it.trim()) } ?: return null
    return match.groupValues[1].toLongOrNull()
}

/**
 * 返回模型文件响应：支持/忽略 Range、If-Range 校验、206/416/200，并可在写出 prefix 字节后
 * 主动关闭响应（固定 Content-Length 不满足，模拟网络中断）。
 */
internal fun TestHttpExchange.respondArtifact(
    record: RecordedRequest,
    bytes: ByteArray,
    etag: String,
    supportRange: Boolean = true,
    honorIfRange: Boolean = true,
    abortAfterBytes: Int? = null,
) {
    val rangeStart = parseRangeStart(record.range)
    val ifRange = record.ifRange
    val rangeAllowed = supportRange &&
        rangeStart != null &&
        (!honorIfRange || ifRange == null || ifRange == etag)
    responseHeaders.set("ETag", etag)
    responseHeaders.set("Accept-Ranges", if (supportRange) "bytes" else "none")
    if (rangeAllowed) {
        val start = rangeStart
        if (start >= bytes.size) {
            responseHeaders.set("Content-Range", "bytes */${bytes.size}")
            sendResponseHeaders(416, -1)
            return
        }
        val slice = bytes.copyOfRange(start.toInt(), bytes.size)
        responseHeaders.set("Content-Range", "bytes $start-${bytes.size - 1}/${bytes.size}")
        sendResponseHeaders(206, slice.size.toLong())
        writeAbortable(slice, abortAfterBytes)
    } else {
        sendResponseHeaders(200, bytes.size.toLong())
        writeAbortable(bytes, abortAfterBytes)
    }
}

private fun TestHttpExchange.writeAbortable(bytes: ByteArray, abortAfterBytes: Int?) {
    val count = abortAfterBytes?.coerceIn(0, bytes.size) ?: bytes.size
    if (count > 0) responseBody.write(bytes, 0, count)
    responseBody.flush()
    // 未写满 Content-Length 就关闭连接，模拟中断；生产下载器应保留已落盘分片。
    responseBody.close()
}
