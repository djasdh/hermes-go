package io.github.djasdh.hermes_go.phone

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/** 手机桥接帧超长；调用方应关闭该连接。 */
internal class PhoneBridgeFrameTooLarge : IOException("phone bridge frame too large")

/** 手机桥接读超时（握手或空闲）。 */
internal class PhoneBridgeReadTimeout : IOException("phone bridge read timeout")

/**
 * 跨 Android LocalSocket 与 JVM 测试共用的有界逐行读取器。
 * 只读取 `\n` 结尾的 UTF-8 行（兼容 `\r\n`）；单行（不含换行符）最多 [maxBytes] 字节。
 * 超时通过 [armTimeout] 设置底层 socket 的读取超时，避免慢连接无限占用线程。
 */
internal class PhoneBridgeLineReader(
    private val input: InputStream,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private val buffer = ByteArray(8192)
    private var position = 0
    private var limit = 0

    @Throws(IOException::class)
    fun readLine(maxBytes: Int, timeoutMs: Int = 0, armTimeout: (Int) -> Unit = {}): String? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val deadline = if (timeoutMs > 0) clockNanos() + timeoutMs.toLong() * 1_000_000L else Long.MAX_VALUE
        val out = ByteArrayOutputStream()
        while (true) {
            if (position >= limit) {
                if (deadline != Long.MAX_VALUE) {
                    val remaining = deadline - clockNanos()
                    if (remaining <= 0) throw PhoneBridgeReadTimeout()
                    val remainingMs = ((remaining + 999_999L) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                    armTimeout(remainingMs)
                }
                val read = input.read(buffer)
                if (read < 0) {
                    limit = 0
                    position = 0
                    if (out.size() == 0) return null
                    throw IOException("手机桥接帧缺少换行符")
                }
                limit = read
                position = 0
            }
            val byte = buffer[position++].toInt() and 0xff
            if (byte == '\n'.code) return decode(out)
            if (out.size() >= maxBytes) throw PhoneBridgeFrameTooLarge()
            out.write(byte)
        }
    }

    private fun decode(bytes: ByteArrayOutputStream): String {
        val raw = bytes.toByteArray()
        val length = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
        return raw.decodeToString(endIndex = length, throwOnInvalidSequence = true)
    }
}

/** 单条已认证连接的抽象通道；测试使用内存实现，Android 使用 LocalSocket。 */
internal interface PhoneBridgeChannel : java.io.Closeable {
    @Throws(IOException::class)
    fun readLine(maxBytes: Int, timeoutMs: Int): String?

    @Throws(IOException::class)
    fun writeLine(line: String)

    override fun close()
}

/**
 * 单条连接：先校验一行 hello，再在同一连接上循环处理连续 JSON Lines 请求。
 * 所有异常都会关闭连接；不读取未认证连接上的任何请求。
 */
internal class PhoneBridgeConnection(
    private val channel: PhoneBridgeChannel,
    private val token: String,
    private val host: PhoneCallHost,
    private val maxFrameBytes: Int = PhoneBridgeProtocol.MAX_FRAME_BYTES,
    private val helloTimeoutMs: Int = PhoneBridgeProtocol.HELLO_TIMEOUT_MS,
    private val idleTimeoutMs: Int = PhoneBridgeProtocol.IDLE_TIMEOUT_MS,
) {
    fun serve() {
        try {
            val hello = channel.readLine(PhoneBridgeProtocol.MAX_HELLO_BYTES, helloTimeoutMs) ?: return
            if (!PhoneBridgeProtocol.helloOk(hello, token)) return
            while (true) {
                val line = try {
                    channel.readLine(maxFrameBytes, idleTimeoutMs)
                } catch (_: PhoneBridgeFrameTooLarge) {
                    return
                } ?: return
                val response = PhoneBridgeProtocol.handle(line, host, maxFrameBytes) ?: continue
                channel.writeLine(response)
            }
        } catch (_: Exception) {
            // 连接结束、超时、协议或底层 IO 错误都只影响本条连接。
        } finally {
            runCatching { channel.close() }
        }
    }
}

/**
 * `tools/hermes_mcp/device.py` 现有协议的纯 Kotlin 编解码层：
 * - hello：`{"hermesPhone":1,"token":"..."}`（常量时间比较 token）
 * - `tools/call`：JSON-RPC 结果转换为 MCP `content` 文本/图片块与 `isError`
 * - `hermes-go/phone-run-end`：精确 session/run 结束围栏
 *
 * 不启动 MCP 服务、不提供 initialize/tools/list 等模型发现入口，也不做任何授权决定。
 */
internal object PhoneBridgeProtocol {
    const val CALLER_META_KEY = "hermes-go/phone-caller"
    const val RUN_END_METHOD = "hermes-go/phone-run-end"

    const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    const val MAX_HELLO_BYTES = 4096
    const val HELLO_TIMEOUT_MS = 10_000
    const val IDLE_TIMEOUT_MS = 120_000
    const val MAX_CONNECTIONS = 8

    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val SERVER_ERROR = -32000

    private val RUN_END_COMPLETIONS = setOf("completed", "other", "unknown")

    /** hello 行的严格校验：版本必须为 1，token 常量时间比较。 */
    fun helloOk(line: String, token: String): Boolean {
        if (token.isEmpty()) return false
        val message = try {
            Json.parseStrict(line) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return false
        if (message["hermesPhone"] != 1L) return false
        val got = message["token"] as? String ?: return false
        return MessageDigest.isEqual(got.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
    }

    /** 处理一行请求并返回一行响应；通知/空行/对端响应返回 null。 */
    fun handle(line: String, host: PhoneCallHost, maxFrameBytes: Int = MAX_FRAME_BYTES): String? {
        if (line.isBlank()) return null
        val parsed = try {
            Json.parseStrict(line, maxDepth = 48)
        } catch (_: Exception) {
            return error(null, PARSE_ERROR, "Parse error")
        }
        if (parsed !is Map<*, *>) return error(null, INVALID_REQUEST, "Invalid Request")
        val hasId = parsed.containsKey("id")
        val id = parsed["id"]
        val method = parsed["method"]
        if (method == null) {
            return if (hasId && !parsed.containsKey("result") && !parsed.containsKey("error")) {
                error(id, INVALID_REQUEST, "Invalid Request")
            } else null
        }
        if (method !is String) return if (hasId) error(id, INVALID_REQUEST, "Invalid Request") else null
        if (!hasId) return null
        if (parsed["jsonrpc"] != "2.0" || (id !is Long && PhoneCaller.identifier(id) == null)) {
            return error(null, INVALID_REQUEST, "Invalid Request")
        }
        val rawParams = parsed["params"]
        if (rawParams != null && rawParams !is Map<*, *>) {
            return error(id, INVALID_PARAMS, "Invalid params")
        }
        val params = rawParams as? Map<*, *> ?: emptyMap<String, Any?>()
        val response = when (method) {
            "tools/call" -> return toolCall(id, params, host, maxFrameBytes)
            RUN_END_METHOD -> runEnd(id, params, host)
            else -> error(id, METHOD_NOT_FOUND, "Method not found")
        }
        val bytes = response.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxFrameBytes) response
        else error(id, INTERNAL_ERROR, "手机桥接响应超过长度上限")
    }

    private fun toolCall(id: Any?, params: Map<*, *>, host: PhoneCallHost, maxFrameBytes: Int): String {
        val name = params["name"] as? String
        if (name == null || name !in PhoneToolCatalog.names) return error(id, INVALID_PARAMS, "Unknown phone tool")
        val rawArgs = params["arguments"]
        if (rawArgs != null && rawArgs !is Map<*, *>) {
            return error(id, INVALID_PARAMS, "Invalid tool arguments")
        }
        val args = LinkedHashMap<String, Any?>()
        if (rawArgs is Map<*, *>) {
            for ((key, value) in rawArgs) {
                if (key !is String) return error(id, INVALID_PARAMS, "Invalid tool arguments")
                args[key] = value
            }
        }
        val meta = params["_meta"] as? Map<*, *> ?: return error(id, INVALID_PARAMS, "Missing call metadata")
        val caller = PhoneCaller.parse(meta[CALLER_META_KEY] ?: meta[PhoneCaller.META_KEY])
            ?.takeIf { it.runLifecycle == 1 } ?: return error(id, INVALID_PARAMS, "Invalid phone caller context")
        if (name == PhoneToolCatalog.MASCOT) return mascotCall(id, caller, args, host, maxFrameBytes)
        val admission = try {
            host.admit(caller)
        } catch (_: Exception) {
            return error(id, INTERNAL_ERROR, "手机操控暂时无法接纳本次调用")
        }
        // 只有实际选中的、未超长的回执才可提交屏幕编号和输入框焦点。
        val ticket = PhoneReplyCommit()
        return try {
            checkNotNull(PhoneCallWork(invoke = {
                val output = admission.run(name, args)
                val line = result(id, toolResult(output))
                if (line.toByteArray(Charsets.UTF_8).size > maxFrameBytes) {
                    error(id, INTERNAL_ERROR, "手机桥接响应超过长度上限")
                } else {
                    if (!output.isError && output.focusObservation?.bind(ticket) == true) ticket.encoded()
                    PhoneCallWork.encoded(ticket, output, line)
                    line
                }
            }, nativeReplyCommit = ticket).run())
        } catch (_: Exception) {
            error(id, INTERNAL_ERROR, "手机操控内部错误，结果未确认")
        }
    }

    /** 吉祥物调用不占任务/屏幕租约，也不经过 PhoneReplyCommit；结果仍按同一帧上限校验。 */
    private fun mascotCall(id: Any?, caller: PhoneCaller, args: Map<String, Any?>, host: PhoneCallHost, maxFrameBytes: Int): String {
        return try {
            val output = host.mascot(caller, args)
            val line = result(id, toolResult(output))
            if (line.toByteArray(Charsets.UTF_8).size > maxFrameBytes) {
                error(id, INTERNAL_ERROR, "手机桥接响应超过长度上限")
            } else line
        } catch (_: Exception) {
            error(id, INTERNAL_ERROR, "吉祥物调用失败")
        }
    }

    private fun runEnd(id: Any?, params: Map<*, *>, host: PhoneCallHost): String {
        val sessionId = PhoneCaller.identifier(params["sessionId"])
        val runId = PhoneCaller.identifier(params["runId"])
        val completion = if (params.containsKey("completion")) params["completion"] else "unknown"
        if (params["v"] != 1L || sessionId == null || runId == null ||
            completion !is String || completion !in RUN_END_COMPLETIONS) {
            return error(id, INVALID_PARAMS, "Invalid phone run end context")
        }
        val failure = try {
            host.endRun(sessionId, runId, completion)
        } catch (_: PhoneTaskSessions.CapacityExceeded) {
            PhoneTaskSessions.CAPACITY_MESSAGE
        } catch (_: Exception) {
            return error(id, INTERNAL_ERROR, "手机操控结束处理失败")
        }
        return if (failure == null) result(id, emptyMap<String, Any?>())
        else error(id, SERVER_ERROR, failure)
    }

    /** device.py 期望的 MCP tool result：文本块必有，截图以 base64 图片块附加。 */
    fun toolResult(output: ToolOutput): Map<String, Any?> {
        val content = ArrayList<Map<String, Any?>>(2)
        content += linkedMapOf("type" to "text", "text" to output.text)
        val image = output.image
        val mime = output.imageMime
        if (image != null && image.isNotEmpty() && !mime.isNullOrBlank()) {
            content += linkedMapOf(
                "type" to "image",
                "data" to Base64.getEncoder().encodeToString(image),
                "mimeType" to mime,
            )
        }
        return linkedMapOf("content" to content, "isError" to output.isError)
    }

    fun result(id: Any?, result: Any?): String =
        Json.write(linkedMapOf("jsonrpc" to "2.0", "id" to id, "result" to result))

    fun error(id: Any?, code: Int, message: String): String =
        Json.write(linkedMapOf("jsonrpc" to "2.0", "id" to id, "error" to linkedMapOf("code" to code, "message" to message)))
}
