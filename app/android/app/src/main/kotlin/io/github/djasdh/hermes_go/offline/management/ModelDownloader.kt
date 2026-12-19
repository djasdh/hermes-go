package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 下载器策略。
 *
 * 默认值对应 5 秒并行测速窗口，并限制同时探测的连接数，避免测速本身造成连接风暴。
 */
data class DownloadPolicy(
    val probeWindowMs: Long = 5_000L,
    val maxConcurrentProbes: Int = 2,
    val connectTimeoutMs: Int = 5_000,
    val readTimeoutMs: Int = 10_000,
)

/**
 * 模型下载器。
 *
 * `selectSource` 以并发真实 GET（`Range: bytes=0-0`）按首响应延迟选择源，并在可响应源中优先国内源。
 * `download` 会在 5 秒测速总预算内用真实多字节 Range GET 采样吞吐（每源最多 8 MiB，兼容忽略 Range
 * 返回 200 的源），同组按实测吞吐选择、国内源优先，并拒绝 HTML 登录/错误页；失败或摘要不符时切换
 * 其他来源，暂停/取消则立即停止且不切换。下载缓存按模型 id/version/fileName 隔离在
 * [ModelRepository.cacheDir] 中，支持 RFC 9110 Range/If-Range 断点续传、206/200/416 处理、流式写入
 * 与摘要校验，最终通过 [ModelRepository.importVerified] 原子安装。整个过程不会把模型整体读入内存。
 */
class ModelDownloader(
    private val repository: ModelRepository,
    private val policy: DownloadPolicy = DownloadPolicy(),
) {
    fun selectSource(sources: List<ModelSource>): ModelSource {
        if (sources.isEmpty()) {
            throw ModelManagementException(
                ModelManagementErrorCode.NO_SOURCE_AVAILABLE,
                "模型没有可用下载源",
            )
        }

        val windowNanos = TimeUnit.MILLISECONDS.toNanos(policy.probeWindowMs.coerceAtLeast(1L))
        val responsive = probeResponsiveSources(sources, System.nanoTime() + windowNanos)
        if (responsive.isEmpty()) {
            throw ModelManagementException(
                ModelManagementErrorCode.NO_SOURCE_AVAILABLE,
                "所有模型下载源均不可响应",
            )
        }

        val domestic = responsive.filter { it.source.domestic }
        val candidates = if (domestic.isNotEmpty()) domestic else responsive
        return candidates.minWithOrNull(
            compareBy<ProbeHit> { it.latencyNanos }.thenBy { it.index },
        )!!.source
    }

    private fun probeResponsiveSources(
        sources: List<ModelSource>,
        deadline: Long,
    ): List<ProbeHit> {
        if (sources.isEmpty()) return emptyList()
        val workers = minOf(sources.size, policy.maxConcurrentProbes.coerceAtLeast(1))
        val activeConnections: MutableSet<HttpURLConnection> =
            Collections.newSetFromMap(ConcurrentHashMap())
        val executor = Executors.newFixedThreadPool(workers) { runnable ->
            Thread(runnable, "model-probe").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<ProbeHit?>(executor)
        val futures = ArrayList<Future<ProbeHit?>>(sources.size)
        val responsive = ArrayList<ProbeHit>()

        try {
            sources.forEachIndexed { index, source ->
                futures += completion.submit(Callable {
                    probeSource(index, source, deadline, activeConnections)
                })
            }

            var pending = sources.size
            while (pending > 0) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                pending--
                val hit = try {
                    future.get()
                } catch (_: Throwable) {
                    null
                }
                if (hit != null) responsive += hit
            }
        } finally {
            futures.forEach { future ->
                if (!future.isDone) future.cancel(true)
            }
            activeConnections.toList().forEach { connection ->
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
            executor.shutdownNow()
        }
        return responsive
    }

    fun download(descriptor: ModelDescriptor): InstalledModel =
        download(descriptor, { _, _ -> }, { false })

    /**
     * 下载并安装模型。[onProgress] 的参数为已下载字节数与总字节数；[shouldStop] 返回 true 时
     * 停止传输并保留已落盘分片，供后续调用断点续传。
     */
    fun download(
        descriptor: ModelDescriptor,
        onProgress: (Long, Long) -> Unit,
        shouldStop: () -> Boolean,
    ): InstalledModel {
        val alreadyInstalled = repository.installed(descriptor)
        if (alreadyInstalled != null) {
            onProgress(alreadyInstalled.sizeBytes, descriptor.sizeBytes)
            return alreadyInstalled
        }
        if (shouldStop()) {
            throw downloadFailed("下载已停止")
        }
        if (descriptor.sources.isEmpty()) {
            throw ModelManagementException(
                ModelManagementErrorCode.NO_SOURCE_AVAILABLE,
                "模型没有可用下载源",
            )
        }

        val partial = partialFile(descriptor)
        val meta = metaFile(descriptor)
        // 单轮并行探测：同一截止时间/总窗口内一次完成实测吞吐与可达性确认，结果保留给后续故障切换。
        val probeDeadline = System.nanoTime() +
            TimeUnit.MILLISECONDS.toNanos(policy.probeWindowMs.coerceAtLeast(1L))
        val hits = probeDownloadCandidates(descriptor.sources, descriptor, probeDeadline)
        if (hits.isEmpty()) {
            throw ModelManagementException(
                ModelManagementErrorCode.NO_SOURCE_AVAILABLE,
                "所有模型下载源均不可响应",
            )
        }

        val domesticCount = descriptor.sources.count { it.domestic }
        val otherCount = descriptor.sources.size - domesticCount
        val domesticHits = hits.filter { it.source.domestic }
        val otherHits = hits.filter { !it.source.domestic }
        val domestic = if (domesticCount > 1) {
            domesticHits.sortedWith(
                compareByDescending<DownloadCandidate> { it.bytesPerSecond }
                    .thenBy { it.index },
            )
        } else {
            domesticHits.sortedBy { it.index }
        }
        val others = if (otherCount > 1) {
            otherHits.sortedWith(
                compareByDescending<DownloadCandidate> { it.bytesPerSecond }
                    .thenBy { it.index },
            )
        } else {
            otherHits.sortedBy { it.index }
        }
        val orderedSources = domestic.map { it.source } + others.map { it.source }

        var lastError: ModelManagementException? = null
        var triedAnyCandidate = false
        for (source in orderedSources) {
            if (shouldStop()) throw downloadFailed("下载已停止")
            triedAnyCandidate = true
            try {
                fetchToPartial(descriptor, source, partial, meta, onProgress, shouldStop)
                return verifyAndInstall(descriptor, partial, meta, onProgress)
            } catch (error: ModelManagementException) {
                // 暂停/取消必须立刻停下，绝不因本地停止错误切换来源。
                if (shouldStop()) throw error
                if (error.code == ModelManagementErrorCode.CHECKSUM_MISMATCH ||
                    error.code == ModelManagementErrorCode.SIZE_MISMATCH
                ) {
                    discardCacheFiles(partial, meta)
                }
                if (error.code == ModelManagementErrorCode.DOWNLOAD_FAILED ||
                    error.code == ModelManagementErrorCode.CHECKSUM_MISMATCH ||
                    error.code == ModelManagementErrorCode.SIZE_MISMATCH
                ) {
                    lastError = error
                    continue
                }
                throw error
            }
        }

        lastError?.let { throw it }
        if (!triedAnyCandidate) {
            throw ModelManagementException(
                ModelManagementErrorCode.NO_SOURCE_AVAILABLE,
                "没有通过测速的模型下载源",
            )
        }
        throw downloadFailed("所有模型下载源均失败")
    }

    private fun probeDownloadCandidates(
        sources: List<ModelSource>,
        descriptor: ModelDescriptor,
        deadline: Long,
    ): List<DownloadCandidate> {
        if (sources.isEmpty()) return emptyList()
        val domesticCount = sources.count { it.domestic }
        val otherCount = sources.size - domesticCount
        val orderedSources = sources.withIndex().sortedWith(
            compareBy<IndexedValue<ModelSource>> { if (it.value.domestic) 0 else 1 }
                .thenBy { it.index },
        )
        val workers = minOf(sources.size, policy.maxConcurrentProbes.coerceAtLeast(1))
        val activeConnections: MutableSet<HttpURLConnection> =
            Collections.newSetFromMap(ConcurrentHashMap())
        val executor = Executors.newFixedThreadPool(workers) { runnable ->
            Thread(runnable, "model-download-probe").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<DownloadCandidate?>(executor)
        val futures = ArrayList<Future<DownloadCandidate?>>(sources.size)
        val hits = ArrayList<DownloadCandidate>()

        try {
            orderedSources.forEach { indexed ->
                val index = indexed.index
                val source = indexed.value
                val useThroughput = if (source.domestic) domesticCount > 1 else otherCount > 1
                futures += completion.submit(Callable {
                    if (useThroughput) {
                        probeThroughput(
                            index = index,
                            source = source,
                            descriptor = descriptor,
                            deadline = deadline,
                            activeConnections = activeConnections,
                        )?.let { hit ->
                            DownloadCandidate(
                                index = hit.index,
                                source = hit.source,
                                bytesPerSecond = hit.bytesPerSecond,
                                latencyNanos = 0L,
                            )
                        }
                    } else {
                        probeSource(index, source, deadline, activeConnections)?.let { hit ->
                            DownloadCandidate(
                                index = hit.index,
                                source = hit.source,
                                bytesPerSecond = 0.0,
                                latencyNanos = hit.latencyNanos,
                            )
                        }
                    }
                })
            }

            var pending = orderedSources.size
            while (pending > 0) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                pending--
                val hit = try {
                    future.get()
                } catch (_: Throwable) {
                    null
                }
                if (hit != null) hits += hit
            }
        } finally {
            futures.forEach { future ->
                if (!future.isDone) future.cancel(true)
            }
            activeConnections.toList().forEach { connection ->
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
            executor.shutdownNow()
        }
        return hits
    }

    private fun probeThroughput(
        index: Int,
        source: ModelSource,
        descriptor: ModelDescriptor,
        deadline: Long,
        activeConnections: MutableSet<HttpURLConnection>,
    ): ThroughputHit? {
        val started = System.nanoTime()
        var current = parseHttpUrl(source.url) ?: return null
        var redirects = 0
        val sampleEnd = sampleRangeEnd(descriptor.sizeBytes)
        val sampleLimit = minOf(
            MAX_PROBE_BYTES,
            if (descriptor.sizeBytes > 0L) descriptor.sizeBytes else MAX_PROBE_BYTES,
        )

        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return null
            val connection = try {
                current.openConnection() as? HttpURLConnection
            } catch (_: Throwable) {
                null
            } ?: return null
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.requestMethod = "GET"
                connection.connectTimeout = timeoutMillis(policy.connectTimeoutMs, remaining)
                connection.readTimeout = timeoutMillis(policy.readTimeoutMs, remaining)
                connection.setRequestProperty("Range", "bytes=0-$sampleEnd")
                connection.setRequestProperty("Accept-Encoding", "identity")
                activeConnections += connection
                connection.connect()
                val status = connection.responseCode
                if (status in REDIRECT_STATUSES) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) return null
                    redirects++
                    current = resolveRedirect(current, location) ?: return null
                    continue
                }
                if (status != 200 && status != 206) return null
                if (isHtmlContentType(connection.contentType)) return null
                if (status == 206) {
                    val range = parseContentRange(connection.getHeaderField("Content-Range")) ?: return null
                    if (range.first != 0L) return null
                    if (range.total != null && range.total != descriptor.sizeBytes) return null
                } else {
                    val length = connection.contentLengthLong
                    if (length >= 0L && length != descriptor.sizeBytes) return null
                }

                val input = connection.inputStream
                var totalBytes = 0L
                var firstChunk = true
                try {
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (totalBytes < sampleLimit) {
                        val leftNanos = deadline - System.nanoTime()
                        if (leftNanos <= 0L) break
                        val toRead = minOf(BUFFER_SIZE.toLong(), sampleLimit - totalBytes)
                            .coerceAtLeast(1L)
                            .toInt()
                        val count = try {
                            input.read(buffer, 0, toRead)
                        } catch (_: IOException) {
                            break
                        }
                        if (count < 0) break
                        if (count == 0) continue
                        if (firstChunk) {
                            firstChunk = false
                            if (looksLikeHtml(buffer, count)) return null
                        }
                        totalBytes += count.toLong()
                    }
                } finally {
                    try {
                        input.close()
                    } catch (_: Throwable) {
                    }
                }

                if (totalBytes <= 0L) return null
                val elapsedNanos = (System.nanoTime() - started).coerceAtLeast(1L)
                val bytesPerSecond = totalBytes.toDouble() /
                    (elapsedNanos.toDouble() / 1_000_000_000.0)
                return ThroughputHit(index, source, bytesPerSecond)
            } catch (_: Throwable) {
                return null
            } finally {
                activeConnections -= connection
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 清除该模型在缓存目录中的下载分片及续传元数据。 */
    fun discard(descriptor: ModelDescriptor) {
        val partial = partialFile(descriptor)
        val meta = metaFile(descriptor)
        discardCacheFiles(partial, meta)
    }

    private fun probeSource(
        index: Int,
        source: ModelSource,
        deadline: Long,
        activeConnections: MutableSet<HttpURLConnection>,
    ): ProbeHit? {
        val started = System.nanoTime()
        var current = parseHttpUrl(source.url) ?: return null
        var redirects = 0
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return null
            val connection = try {
                current.openConnection() as? HttpURLConnection
            } catch (_: Throwable) {
                null
            } ?: return null
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.requestMethod = "GET"
                connection.connectTimeout = timeoutMillis(policy.connectTimeoutMs, remaining)
                connection.readTimeout = timeoutMillis(policy.readTimeoutMs, remaining)
                connection.setRequestProperty("Range", "bytes=0-0")
                connection.setRequestProperty("Accept-Encoding", "identity")
                activeConnections += connection
                connection.connect()
                val status = connection.responseCode
                if (status in REDIRECT_STATUSES) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) return null
                    redirects++
                    current = resolveRedirect(current, location) ?: return null
                    continue
                }
                if (status in 200..299) {
                    if (isHtmlContentType(connection.contentType)) return null
                    return ProbeHit(index, source, System.nanoTime() - started)
                }
                return null
            } catch (_: Throwable) {
                return null
            } finally {
                activeConnections -= connection
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun fetchToPartial(
        descriptor: ModelDescriptor,
        source: ModelSource,
        partial: File,
        meta: File,
        onProgress: (Long, Long) -> Unit,
        shouldStop: () -> Boolean,
    ) {
        var rangeRestarts = 0
        while (true) {
            if (shouldStop()) throw downloadFailed("下载已停止")

            var existing = if (partial.isFile) partial.length() else 0L
            if (existing > descriptor.sizeBytes) {
                discardCacheFiles(partial, meta)
                existing = 0L
            }
            if (existing > 0L && existing == descriptor.sizeBytes) {
                if (sha256Hex(partial).equals(descriptor.sha256, ignoreCase = true)) {
                    return
                }
                discardCacheFiles(partial, meta)
                existing = 0L
            }

            val resuming = existing > 0L
            var savedValidator: FileValidator? = null
            if (resuming) {
                savedValidator = readMeta(meta)
                if (savedValidator == null) {
                    savedValidator = fetchHeadValidator(source)
                    if (savedValidator != null) {
                        writeMeta(meta, savedValidator)
                    }
                }
            }

            val headers = linkedMapOf<String, String>()
            if (resuming) {
                headers["Range"] = "bytes=$existing-"
                val validator = savedValidator?.ifRangeValue()
                if (!validator.isNullOrBlank()) {
                    headers["If-Range"] = validator
                }
            }

            val (connection, status) = openGet(source.url, headers)
            when (status) {
                200 -> {
                    if (isHtmlContentType(connection.contentType)) {
                        try {
                            connection.disconnect()
                        } catch (_: Throwable) {
                        }
                        throw downloadFailed("拒绝 HTML 响应")
                    }
                    val validator = validatorFrom(connection)
                    // RFC 9110：服务器忽略 Range 返回 200 时丢弃旧分片，从零重写。
                    discardCacheFiles(partial, meta)
                    ensureParent(partial)
                    writeMeta(meta, validator)
                    val expectedLength = connection.contentLengthLong
                    try {
                        streamBody(
                            connection = connection,
                            target = partial,
                            append = false,
                            startOffset = 0L,
                            expectedLength = expectedLength,
                            descriptor = descriptor,
                            onProgress = onProgress,
                            shouldStop = shouldStop,
                        )
                    } catch (error: HtmlResponseException) {
                        discardCacheFiles(partial, meta)
                        throw downloadFailed("拒绝 HTML 响应", error)
                    }
                    return
                }

                206 -> {
                    if (isHtmlContentType(connection.contentType)) {
                        try {
                            connection.disconnect()
                        } catch (_: Throwable) {
                        }
                        throw downloadFailed("拒绝 HTML 响应")
                    }
                    val contentRange = parseContentRange(connection.getHeaderField("Content-Range"))
                    val responseValidator = validatorFrom(connection)
                    val contentLength = connection.contentLengthLong
                    val expectedRangeLength = if (contentRange?.total != null) {
                        contentRange.total - contentRange.first
                    } else {
                        -1L
                    }
                    val startsAtPartial = resuming && contentRange != null && contentRange.first == existing
                    val totalMatches = contentRange?.total == descriptor.sizeBytes
                    val endMatches = contentRange?.total != null &&
                        contentRange.last == contentRange.total - 1L
                    val validatorChanged = validatorDiffers(savedValidator, responseValidator)
                    val lengthMatches = contentLength < 0L ||
                        (expectedRangeLength >= 0L && contentLength == expectedRangeLength)

                    if (!startsAtPartial || !totalMatches || !endMatches || validatorChanged || !lengthMatches) {
                        try {
                            connection.disconnect()
                        } catch (_: Throwable) {
                        }
                        if (++rangeRestarts > MAX_RANGE_RESTARTS) {
                            throw downloadFailed("服务器 Range 响应不一致")
                        }
                        discardCacheFiles(partial, meta)
                        continue
                    }

                    val effectiveValidator = responseValidator ?: savedValidator
                    ensureParent(partial)
                    writeMeta(meta, effectiveValidator)
                    try {
                        streamBody(
                            connection = connection,
                            target = partial,
                            append = true,
                            startOffset = existing,
                            expectedLength = if (contentLength >= 0L) contentLength else expectedRangeLength,
                            descriptor = descriptor,
                            onProgress = onProgress,
                            shouldStop = shouldStop,
                        )
                    } catch (error: HtmlResponseException) {
                        discardCacheFiles(partial, meta)
                        throw downloadFailed("拒绝 HTML 响应", error)
                    }
                    return
                }

                416 -> {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                    if (++rangeRestarts > MAX_RANGE_RESTARTS) {
                        throw downloadFailed("服务器拒绝 Range 请求")
                    }
                    discardCacheFiles(partial, meta)
                    continue
                }

                else -> {
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                    throw downloadFailed("下载失败：HTTP $status")
                }
            }
        }
    }

    private fun streamBody(
        connection: HttpURLConnection,
        target: File,
        append: Boolean,
        startOffset: Long,
        expectedLength: Long,
        descriptor: ModelDescriptor,
        onProgress: (Long, Long) -> Unit,
        shouldStop: () -> Boolean,
    ) {
        val total = descriptor.sizeBytes
        var received = 0L
        var readFailure: IOException? = null
        var stopped = false
        var overflow = false

        onProgress(startOffset.coerceAtMost(total), total)
        try {
            val input: InputStream = connection.inputStream
            input.use { source ->
                val buffer = ByteArray(BUFFER_SIZE)
                var output: FileOutputStream? = null
                try {
                    while (true) {
                        if (shouldStop()) {
                            stopped = true
                            break
                        }
                        val remainingAllowed = total - startOffset - received
                        if (remainingAllowed < 0L) {
                            overflow = true
                            break
                        }
                        val toRead = minOf(buffer.size.toLong(), remainingAllowed + 1L)
                            .coerceAtLeast(1L)
                            .toInt()
                        val count = try {
                            source.read(buffer, 0, toRead)
                        } catch (error: IOException) {
                            readFailure = error
                            break
                        }
                        if (count < 0) break
                        if (count == 0) continue
                        if (startOffset + received + count > total) {
                            overflow = true
                            break
                        }
                        if (output == null) {
                            if (looksLikeHtml(buffer, count)) {
                                throw HtmlResponseException()
                            }
                            output = FileOutputStream(target, append)
                        }
                        try {
                            output.write(buffer, 0, count)
                        } catch (error: IOException) {
                            readFailure = error
                            break
                        }
                        received += count
                        onProgress(startOffset + received, total)
                        if (shouldStop()) {
                            stopped = true
                            break
                        }
                    }
                    if (output != null) {
                        try {
                            output.flush()
                            try {
                                output.fd.sync()
                            } catch (_: Throwable) {
                            }
                        } catch (_: IOException) {
                        }
                    }
                } finally {
                    try {
                        output?.close()
                    } catch (_: IOException) {
                    }
                }
            }
        } catch (error: IOException) {
            if (readFailure == null) readFailure = error
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }

        if (stopped || shouldStop()) throw downloadFailed("下载已停止")
        if (readFailure != null) {
            val failure = readFailure
            throw downloadFailed("读取下载流失败：${failure?.message}", failure)
        }
        if (overflow) {
            throw ModelManagementException(
                ModelManagementErrorCode.SIZE_MISMATCH,
                "下载内容超过模型声明大小 ${descriptor.sizeBytes}",
            )
        }
        if (expectedLength >= 0L && received < expectedLength) {
            throw downloadFailed("下载未完成：期望 $expectedLength 字节，实际 $received 字节")
        }
    }

    private fun verifyAndInstall(
        descriptor: ModelDescriptor,
        partial: File,
        meta: File,
        onProgress: (Long, Long) -> Unit,
    ): InstalledModel {
        if (!partial.isFile) {
            throw downloadFailed("下载完成后未找到模型分片")
        }
        val length = partial.length()
        if (length != descriptor.sizeBytes) {
            throw ModelManagementException(
                ModelManagementErrorCode.SIZE_MISMATCH,
                "模型大小不符：期望 ${descriptor.sizeBytes}，实际 $length",
            )
        }
        val actualSha = sha256Hex(partial)
        if (!actualSha.equals(descriptor.sha256, ignoreCase = true)) {
            throw ModelManagementException(
                ModelManagementErrorCode.CHECKSUM_MISMATCH,
                "模型 SHA-256 校验失败：期望 ${descriptor.sha256}，实际 $actualSha",
            )
        }
        val installed = repository.importVerified(descriptor, partial)
        discardCacheFiles(partial, meta)
        onProgress(installed.sizeBytes, descriptor.sizeBytes)
        return installed
    }

    private fun fetchHeadValidator(source: ModelSource): FileValidator? {
        var current = parseHttpUrl(source.url) ?: return null
        var redirects = 0
        while (true) {
            val connection = try {
                current.openConnection() as? HttpURLConnection
            } catch (_: Throwable) {
                null
            } ?: return null
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.requestMethod = "HEAD"
                connection.connectTimeout = policy.connectTimeoutMs.coerceAtLeast(1)
                connection.readTimeout = policy.readTimeoutMs.coerceAtLeast(1)
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.connect()
                val status = connection.responseCode
                if (status in REDIRECT_STATUSES) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) return null
                    redirects++
                    current = resolveRedirect(current, location) ?: return null
                    continue
                }
                return if (status in 200..299) validatorFrom(connection) else null
            } catch (_: Throwable) {
                return null
            } finally {
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun openGet(
        url: String,
        headers: Map<String, String>,
    ): Pair<HttpURLConnection, Int> {
        var current = parseHttpUrl(url) ?: throw downloadFailed("非法下载地址：$url")
        var redirects = 0
        while (true) {
            val connection = try {
                current.openConnection() as? HttpURLConnection
            } catch (error: Throwable) {
                throw downloadFailed("无法打开下载连接：${error.message}", error)
            } ?: throw downloadFailed("不支持的下载协议：${current.protocol}")

            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.requestMethod = "GET"
                connection.connectTimeout = policy.connectTimeoutMs.coerceAtLeast(1)
                connection.readTimeout = policy.readTimeoutMs.coerceAtLeast(1)
                connection.setRequestProperty("Accept-Encoding", "identity")
                headers.forEach { (name, value) ->
                    connection.setRequestProperty(name, value)
                }
                connection.connect()
                val status = connection.responseCode
                if (status in REDIRECT_STATUSES) {
                    val location = connection.getHeaderField("Location")
                    try {
                        connection.disconnect()
                    } catch (_: Throwable) {
                    }
                    if (location.isNullOrBlank()) {
                        throw downloadFailed("重定向响应缺少 Location")
                    }
                    if (++redirects > MAX_REDIRECTS) {
                        throw downloadFailed("重定向次数过多")
                    }
                    val next = resolveRedirect(current, location)
                        ?: throw downloadFailed("非法或降级重定向地址：$location")
                    current = next
                    continue
                }
                return connection to status
            } catch (error: ModelManagementException) {
                throw error
            } catch (error: Throwable) {
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
                throw downloadFailed("下载请求失败：${error.message}", error)
            }
        }
    }

    private fun partialFile(descriptor: ModelDescriptor): File =
        File(File(File(repository.cacheDir, descriptor.id), descriptor.version), "${descriptor.fileName}.part")

    private fun metaFile(descriptor: ModelDescriptor): File {
        val partial = partialFile(descriptor)
        return File(partial.parentFile, "${partial.name}.meta")
    }

    private fun discardCacheFiles(partial: File, meta: File) {
        deleteQuietly(partial)
        deleteQuietly(meta)
        deleteQuietly(File(meta.parentFile, "${meta.name}.tmp"))
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.delete() && file.isDirectory) {
                file.listFiles()?.forEach { deleteQuietly(it) }
                file.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureParent(file: File) {
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw ModelManagementException(
                ModelManagementErrorCode.IO_ERROR,
                "无法创建缓存目录：${parent.path}",
            )
        }
    }

    private fun readMeta(meta: File): FileValidator? {
        if (!meta.isFile) return null
        return try {
            val properties = Properties()
            meta.inputStream().use { properties.load(it) }
            val etag = properties.getProperty("etag")?.takeIf { it.isNotBlank() }
            val lastModified = properties.getProperty("lastModified")?.takeIf { it.isNotBlank() }
            if (etag == null && lastModified == null) {
                null
            } else {
                FileValidator(etag, lastModified)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeMeta(meta: File, validator: FileValidator?) {
        if (validator == null) {
            deleteQuietly(meta)
            return
        }
        val parent = meta.parentFile
        if (parent != null) ensureParent(meta)
        val temporary = File(parent, "${meta.name}.tmp")
        try {
            val properties = Properties()
            validator.etag?.let { properties.setProperty("etag", it) }
            validator.lastModified?.let { properties.setProperty("lastModified", it) }
            temporary.outputStream().use { output ->
                properties.store(output, null)
            }
            if (!temporary.renameTo(meta)) {
                meta.delete()
                if (!temporary.renameTo(meta)) {
                    temporary.inputStream().use { input ->
                        meta.outputStream().use { output -> input.copyTo(output) }
                    }
                    temporary.delete()
                }
            }
        } catch (_: Throwable) {
            deleteQuietly(temporary)
        }
    }

    private fun validatorFrom(connection: HttpURLConnection): FileValidator? {
        val etag = connection.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
        val lastModified = if (etag == null) {
            connection.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return if (etag == null && lastModified == null) null else FileValidator(etag, lastModified)
    }

    private fun validatorDiffers(saved: FileValidator?, received: FileValidator?): Boolean {
        if (saved == null || received == null) return false
        if (saved.etag != null && received.etag != null && saved.etag != received.etag) return true
        if (saved.etag == null && received.etag == null &&
            saved.lastModified != null && received.lastModified != null &&
            saved.lastModified != received.lastModified
        ) {
            return true
        }
        return false
    }

    private fun parseHttpUrl(raw: String): URL? = try {
        val url = URL(raw)
        if (url.protocol == "http" || url.protocol == "https") url else null
    } catch (_: Throwable) {
        null
    }

    private fun resolveRedirect(current: URL, location: String): URL? {
        val next = try {
            URL(current, location.trim())
        } catch (_: Throwable) {
            return null
        }
        if (next.protocol != "http" && next.protocol != "https") return null
        // 禁止 HTTPS 向 HTTP 降级，避免模型与校验元数据被中间人替换。
        if (current.protocol.equals("https", ignoreCase = true) &&
            next.protocol.equals("http", ignoreCase = true)
        ) {
            return null
        }
        return next
    }

    private fun isHtmlContentType(value: String?): Boolean {
        val lower = value?.lowercase() ?: return false
        return lower.contains("text/html") || lower.contains("application/xhtml+xml")
    }

    private fun looksLikeHtml(buffer: ByteArray, length: Int): Boolean {
        var index = 0
        if (length >= 3 &&
            (buffer[0].toInt() and 0xff) == 0xEF &&
            (buffer[1].toInt() and 0xff) == 0xBB &&
            (buffer[2].toInt() and 0xff) == 0xBF
        ) {
            index = 3
        }
        while (index < length && (buffer[index].toInt() and 0xff) <= 0x20) index++
        if (index >= length) return false
        val end = minOf(length, index + 64)
        val prefix = String(buffer, index, end - index, Charsets.ISO_8859_1).lowercase()
        return prefix.startsWith("<!doctype html") ||
            prefix.startsWith("<html") ||
            prefix.startsWith("<head") ||
            prefix.startsWith("<body")
    }

    private fun sampleRangeEnd(sizeBytes: Long): Long {
        val modelEnd = if (sizeBytes > 0L) sizeBytes - 1L else 0L
        return minOf(modelEnd, MAX_PROBE_BYTES - 1L).coerceAtLeast(0L)
    }

    private fun timeoutMillis(configured: Int, remainingNanos: Long): Int {
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
        return minOf(configured.coerceAtLeast(1).toLong(), remainingMillis)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    private fun downloadFailed(message: String, cause: Throwable? = null): ModelManagementException =
        ModelManagementException(ModelManagementErrorCode.DOWNLOAD_FAILED, message, cause)

    private data class ProbeHit(
        val index: Int,
        val source: ModelSource,
        val latencyNanos: Long,
    )

    private data class ThroughputHit(
        val index: Int,
        val source: ModelSource,
        val bytesPerSecond: Double,
    )

    private data class DownloadCandidate(
        val index: Int,
        val source: ModelSource,
        val bytesPerSecond: Double,
        val latencyNanos: Long,
    )

    private class HtmlResponseException : RuntimeException("HTML response")

    private data class FileValidator(
        val etag: String?,
        val lastModified: String?,
    ) {
        fun ifRangeValue(): String? = etag ?: lastModified
    }

    private data class ParsedContentRange(
        val first: Long,
        val last: Long,
        val total: Long?,
    )

    private fun parseContentRange(header: String?): ParsedContentRange? {
        val match = contentTypeRangePattern.matchEntire(header?.trim() ?: return null) ?: return null
        val first = match.groupValues[1].toLongOrNull() ?: return null
        val last = match.groupValues[2].toLongOrNull() ?: return null
        val totalRaw = match.groupValues[3]
        val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
        if (last < first) return null
        return ParsedContentRange(first, last, total)
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_REDIRECTS = 5
        const val MAX_RANGE_RESTARTS = 2
        const val MAX_PROBE_BYTES = 8L * 1024L * 1024L
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val contentTypeRangePattern =
            Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
    }
}
