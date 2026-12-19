package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 针对 `ModelDownloader.download(descriptor)` 的真实吞吐测速与源切换行为用例。
 *
 * 背景：既有 `selectSource` 只按首响应延迟选源（保留其旧测试，不改实现）；但真实模型下载
 * 不能只探测 `Range: bytes=0-0` 的 1 字节。以下行为在基线实现上应为 RED：
 * 1. 同组多源：源 A 首字节立即返回但持续传输极慢，源 B 稍晚返回但吞吐高；
 *    `download` 必须用真实 Range 多字节、限量采样测吞吐，并在默认 5 秒预算内选 B 完成下载。
 * 2. 不支持 Range 的源（忽略 Range 仍返回 200 全量）也必须能被吞吐测速识别并完成下载。
 * 3. 快速返回 200 HTML 登录/错误页的源不得被当成模型源，应及时拒绝并选择正常模型源。
 * 4. 源 A 返回与声明大小相同但 SHA-256 错误的内容时，必须丢弃并切换下一个源 B 安装正确文件。
 *
 * 本地 HTTP 服务均由 JDK ServerSocket 提供，全部确定性运行在本机，无外部网络依赖。
 */
class ModelThroughputTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val servers = mutableListOf<LocalHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun server(handler: (TestHttpExchange, RecordedRequest) -> Unit): LocalHttpServer =
        LocalHttpServer(handler = handler).also { servers += it }

    private fun repository(name: String): Pair<ModelRepository, File> {
        val base = File(temp.root, name)
        return ModelRepository(File(base, "models"), File(base, "cache")) to base
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun modelBytes(size: Int, seed: Int): ByteArray =
        ByteArray(size) { ((it * 31 + seed) and 0xff).toByte() }

    private data class ByteRange(val start: Long, val endInclusive: Long?)

    private fun parseRange(header: String?): ByteRange? {
        val match = Regex("^bytes=(\\d+)-(\\d*)$").matchEntire(header?.trim() ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val endText = match.groupValues[2]
        return ByteRange(start, if (endText.isEmpty()) null else endText.toLongOrNull())
    }

    private fun isMultiByteRange(header: String?): Boolean {
        val range = parseRange(header) ?: return false
        return range.endInclusive == null || range.endInclusive > range.start
    }

    /** 准备标准 200/206/416 响应头并返回待写出的字节；HEAD 只发响应头。 */
    private fun prepareResponse(
        exchange: TestHttpExchange,
        record: RecordedRequest,
        bytes: ByteArray,
        etag: String,
        supportRange: Boolean,
        contentType: String = "application/octet-stream",
    ): ByteArray? {
        exchange.responseHeaders.set("ETag", etag)
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set("Accept-Ranges", if (supportRange) "bytes" else "none")
        if (record.method.equals("HEAD", true)) {
            exchange.responseHeaders.set("Content-Length", bytes.size.toString())
            exchange.sendResponseHeaders(200, -1)
            return null
        }
        if (!record.method.equals("GET", true)) {
            exchange.sendResponseHeaders(405, -1)
            return null
        }
        val range = if (supportRange) parseRange(record.range) else null
        if (range != null) {
            if (range.start < 0 || range.start >= bytes.size) {
                exchange.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                exchange.sendResponseHeaders(416, -1)
                return null
            }
            val end = (range.endInclusive ?: (bytes.size - 1L)).coerceAtMost(bytes.size - 1L)
            if (end < range.start) {
                exchange.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                exchange.sendResponseHeaders(416, -1)
                return null
            }
            val slice = bytes.copyOfRange(range.start.toInt(), end.toInt() + 1)
            exchange.responseHeaders.set("Content-Range", "bytes ${range.start}-$end/${bytes.size}")
            exchange.sendResponseHeaders(206, slice.size.toLong())
            return slice
        }
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        return bytes
    }

    /**
     * 首字节立即返回、后续按 1 字节/20ms 慢慢吐，并在 [SLOW_BUDGET_MS] 后提前断流；
     * 无论 Range 是否支持都能模拟“首包快但持续吞吐极低”的坏镜像。
     */
    private fun slowSource(
        bytes: ByteArray,
        etag: String,
        supportRange: Boolean,
    ): LocalHttpServer = server { exchange, record ->
        val payload = prepareResponse(exchange, record, bytes, etag, supportRange)
        if (payload != null && payload.isNotEmpty()) {
            val output = exchange.responseBody
            var index = 0
            try {
                output.write(payload, 0, 1)
                output.flush()
                index = 1
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SLOW_BUDGET_MS)
                while (index < payload.size && System.nanoTime() < deadline) {
                    Thread.sleep(SLOW_BYTE_INTERVAL_MS)
                    output.write(payload, index, 1)
                    output.flush()
                    index++
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: IOException) {
                // 客户端完成限量采样后主动断开；本连接结束即可。
            }
        }
    }

    /** 首响应稍晚（[firstByteDelayMs]）但随后高速写出完整 Range/全量数据的健康镜像。 */
    private fun fastSource(
        bytes: ByteArray,
        etag: String,
        supportRange: Boolean,
        firstByteDelayMs: Long,
    ): LocalHttpServer = server { exchange, record ->
        if (firstByteDelayMs > 0L) Thread.sleep(firstByteDelayMs)
        val payload = prepareResponse(exchange, record, bytes, etag, supportRange)
        if (payload != null && payload.isNotEmpty()) {
            exchange.responseBody.write(payload)
            exchange.responseBody.flush()
        }
    }

    @Test
    fun downloadUsesMultiByteRangeThroughputProbeAndPicksHighThroughputSourceWithinFiveSeconds() {
        val bytes = modelBytes(256 * 1024, seed = 17)
        val slow = slowSource(bytes, etag = "\"slow\"", supportRange = true)
        val fast = fastSource(bytes, etag = "\"fast\"", supportRange = true, firstByteDelayMs = 120L)
        val (repo, _) = repository("throughput-range")
        val descriptor = ModelDescriptor(
            id = "org.example/throughput",
            version = "1.0",
            fileName = "model.litertlm",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
            sources = listOf(
                // 同一优先组（都标国内），必须靠真实吞吐而非国内标记/首字节延迟取胜。
                ModelSource(slow.url, domestic = true),
                ModelSource(fast.url, domestic = true),
            ),
        )
        val started = System.nanoTime()
        val installed = ModelDownloader(repo).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        val rangeHeaders = (slow.recorded + fast.recorded).mapNotNull { it.range }
        assertTrue(
            "吞吐测速必须发起真实多字节 Range（不能只有 bytes=0-0），实际请求 Range=$rangeHeaders",
            rangeHeaders.any(::isMultiByteRange),
        )
        assertTrue(
            "下载应在默认 5 秒总预算内选出高吞吐源并完成，实际 ${elapsedMs}ms",
            elapsedMs < 5_000L,
        )
    }

    @Test
    fun throughputProbeSupportsSourcesIgnoringRangeAndStillSelectsFasterMirror() {
        val bytes = modelBytes(192 * 1024, seed = 29)
        // 两个源都不支持 Range：即使客户端带 Range 头也返回 200 全量正文。
        val slow = slowSource(bytes, etag = "\"slow-no-range\"", supportRange = false)
        val fast = fastSource(
            bytes,
            etag = "\"fast-no-range\"",
            supportRange = false,
            firstByteDelayMs = 120L,
        )
        val (repo, _) = repository("throughput-no-range")
        val descriptor = ModelDescriptor(
            id = "org.example/no-range",
            version = "2.0",
            fileName = "weights.bin",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
            sources = listOf(
                ModelSource(slow.url, domestic = false),
                ModelSource(fast.url, domestic = false),
            ),
        )
        val started = System.nanoTime()
        val installed = ModelDownloader(repo).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        assertTrue(
            "无 Range 源也应支持吞吐测速并在 5 秒预算内完成，实际 ${elapsedMs}ms",
            elapsedMs < 5_000L,
        )
    }

    @Test
    fun html200ErrorPageIsRejectedDuringProbeAndDownloadUsesRealModelSource() {
        val bytes = modelBytes(160 * 1024, seed = 43)
        val htmlBody = "<!DOCTYPE html><html><head><title>login</title></head><body>请先登录下载模型</body></html>"
            .toByteArray()
        val htmlFullDownloadAttempts = AtomicInteger(0)
        val html = server { exchange, record ->
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.set("Accept-Ranges", "none")
            if (record.method.equals("GET", true) && record.range == null) {
                htmlFullDownloadAttempts.incrementAndGet()
            }
            if (record.method.equals("HEAD", true)) {
                exchange.responseHeaders.set("Content-Length", htmlBody.size.toString())
                exchange.sendResponseHeaders(200, -1)
            } else {
                exchange.sendResponseHeaders(200, htmlBody.size.toLong())
                exchange.responseBody.write(htmlBody)
                exchange.responseBody.flush()
            }
        }
        val valid = fastSource(bytes, etag = "\"valid\"", supportRange = true, firstByteDelayMs = 120L)
        val (repo, _) = repository("throughput-html")
        val descriptor = ModelDescriptor(
            id = "org.example/html-guard",
            version = "1.0",
            fileName = "model.litertlm",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
            sources = listOf(
                ModelSource(html.url, domestic = true),
                ModelSource(valid.url, domestic = true),
            ),
        )
        val started = System.nanoTime()
        val installed = ModelDownloader(repo).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        assertTrue("应探测过 HTML 假源", html.recorded.isNotEmpty())
        assertEquals(
            "HTML 200 页面必须在测速阶段被识别并跳过，不能被当作模型发起完整下载",
            0,
            htmlFullDownloadAttempts.get(),
        )
        assertTrue(
            "拒绝 HTML 假源并切换真实源应在 5 秒预算内完成，实际 ${elapsedMs}ms",
            elapsedMs < 5_000L,
        )
    }

    @Test
    fun sameSizeWrongHashSourceIsDiscardedAndNextSourceIsDownloaded() {
        val bytes = modelBytes(1024 * 1024, seed = 61)
        val wrongBytes = ByteArray(bytes.size) { (bytes[it].toInt() xor 0x5A).toByte() }
        assertEquals(bytes.size, wrongBytes.size)
        val wrongFullGets = AtomicInteger(0)
        val goodFullGets = AtomicInteger(0)
        val wrong = server { exchange, record ->
            if (record.method.equals("GET", true) && record.range == null) {
                wrongFullGets.incrementAndGet()
            }
            val payload = prepareResponse(exchange, record, wrongBytes, "\"wrong\"", supportRange = true)
            if (payload != null && payload.isNotEmpty()) {
                exchange.responseBody.write(payload)
                exchange.responseBody.flush()
            }
        }
        val good = server { exchange, record ->
            if (record.method.equals("GET", true) && record.range == null) {
                goodFullGets.incrementAndGet()
            }
            Thread.sleep(140L)
            val payload = prepareResponse(exchange, record, bytes, "\"good\"", supportRange = true)
            if (payload != null && payload.isNotEmpty()) {
                exchange.responseBody.write(payload)
                exchange.responseBody.flush()
            }
        }
        val (repo, base) = repository("throughput-wrong-hash")
        val descriptor = ModelDescriptor(
            id = "org.example/wrong-hash",
            version = "3.0",
            fileName = "weights.bin",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
            sources = listOf(
                // A 更快且吞吐也高，但载荷是同大小错误摘要；必须校验失败后切 B。
                ModelSource(wrong.url, domestic = true),
                ModelSource(good.url, domestic = true),
            ),
        )
        val started = System.nanoTime()
        val installed = ModelDownloader(repo).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        assertTrue("应先实际尝试了错误源 A 的完整下载（实际 ${wrongFullGets.get()} 次）", wrongFullGets.get() >= 1)
        assertTrue("同大小错误哈希后应切换源 B 完成下载（实际 ${goodFullGets.get()} 次）", goodFullGets.get() >= 1)
        assertTrue(
            "成功切换后缓存不得残留失败源的 .part 分片",
            File(base, "cache").walkTopDown().none { it.isFile && it.name.endsWith(".part") },
        )
        assertTrue(
            "校验失败切换源应在 5 秒预算内完成，实际 ${elapsedMs}ms",
            elapsedMs < 5_000L,
        )
    }

    private companion object {
        const val SLOW_BUDGET_MS = 900L
        const val SLOW_BYTE_INTERVAL_MS = 20L
    }
}
