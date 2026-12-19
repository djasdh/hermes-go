package io.github.djasdh.hermes_go.offline.management

import java.io.File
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
 * `ModelDownloader.download(descriptor)` 在短测速窗口下的源预算与故障切换行为测试。
 *
 * 当前实现先用同一个总 deadline 调用 `probeResponsiveSources` 等待所有源，再用已经到期的
 * 同一 deadline 调用 `probeThroughputGroup`，导致：
 * 1. 一个一直超时的海外源会拖满窗口，使两个已响应的国内源进入吞吐探测时剩余时间为 0 而被丢弃；
 * 2. 唯一国内源在完整下载阶段失败且耗时超过测速窗口后，后续多个可达海外备用源进行吞吐探测时
 *    也拿到过期 deadline 而被放弃。
 *
 * 以下两项均使用本机 LocalHttpServer + 显式短窗口与可区分的响应延迟，确定性复现两类问题。
 */
class ModelDownloadBudgetTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val servers = mutableListOf<LocalHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun localServer(handler: (TestHttpExchange, RecordedRequest) -> Unit): LocalHttpServer =
        LocalHttpServer(handler = handler).also { servers += it }

    private fun repository(name: String): Pair<ModelRepository, File> {
        val base = File(temp.root, name)
        return ModelRepository(File(base, "models"), File(base, "cache")) to base
    }

    private fun modelBytes(size: Int, seed: Int): ByteArray =
        ByteArray(size) { ((it * 37 + seed) and 0xff).toByte() }

    private fun healthySource(
        bytes: ByteArray,
        etag: String,
        delayMs: Long,
    ): LocalHttpServer = localServer { exchange, record ->
        if (delayMs > 0L) Thread.sleep(delayMs)
        exchange.respondArtifact(record, bytes, etag)
    }

    @Test
    fun hangingOverseasSourceMustNotStarveTwoResponsiveDomesticSources() {
        val bytes = modelBytes(192 * 1024, seed = 73)
        val hangingOverseas = localServer { _, _ ->
            Thread.sleep(5_000L)
        }
        // 延迟明显区分，保证吞吐/延迟排序可复现：国内 A 快，国内 B 稍慢但仍是可用源。
        val fastDomestic = healthySource(bytes, etag = "\"domestic-fast\"", delayMs = 20L)
        val slowerDomestic = healthySource(bytes, etag = "\"domestic-slower\"", delayMs = 180L)
        val descriptor = ModelDescriptor(
            id = "org.example/budget-domestic",
            version = "1.0",
            fileName = "model.litertlm",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256Hex(bytes),
            sources = listOf(
                ModelSource(hangingOverseas.url, domestic = false),
                ModelSource(fastDomestic.url, domestic = true),
                ModelSource(slowerDomestic.url, domestic = true),
            ),
        )
        val policy = DownloadPolicy(
            probeWindowMs = 800L,
            maxConcurrentProbes = 3,
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_500,
        )
        val (repo, _) = repository("hanging-overseas")
        val started = System.nanoTime()
        val installed = ModelDownloader(repo, policy).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        assertTrue("两个国内源都应被探测过", fastDomestic.recorded.isNotEmpty() && slowerDomestic.recorded.isNotEmpty())
        assertTrue(
            "应继续使用低延迟国内源完成下载，而不是被悬挂海外源拖到过期后丢弃",
            fastDomestic.recorded.any { it.method.equals("GET", true) && it.range == null },
        )
        assertTrue(
            "短窗口下不得等待悬挂源 5 秒，实际耗时 ${elapsedMs}ms",
            elapsedMs < 4_000L,
        )
    }

    @Test
    fun domesticDownloadFailurePastProbeWindowMustStillUseReachableBackupSources() {
        val bytes = modelBytes(192 * 1024, seed = 97)
        val probeWindowMs = 600L
        val domesticFailureDelayMs = 1_100L
        val domesticFullDownloads = AtomicInteger(0)
        // 唯一国内源：探测立即响应，完整下载阶段延迟超过 probeWindow 后失败（HTTP 503）。
        val domestic = localServer { exchange, record ->
            if (record.method.equals("GET", true) && record.range == null) {
                domesticFullDownloads.incrementAndGet()
                Thread.sleep(domesticFailureDelayMs)
                exchange.sendResponseHeaders(503, -1)
            } else {
                exchange.respondArtifact(record, bytes, "\"domestic-only\"")
            }
        }
        // 两个可达海外备用源，延迟有区分且都远小于短窗口。
        val backupFast = healthySource(bytes, etag = "\"backup-fast\"", delayMs = 25L)
        val backupSlower = healthySource(bytes, etag = "\"backup-slower\"", delayMs = 130L)
        val descriptor = ModelDescriptor(
            id = "org.example/budget-failover",
            version = "1.0",
            fileName = "weights.bin",
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256Hex(bytes),
            sources = listOf(
                ModelSource(domestic.url, domestic = true),
                ModelSource(backupFast.url, domestic = false),
                ModelSource(backupSlower.url, domestic = false),
            ),
        )
        val policy = DownloadPolicy(
            probeWindowMs = probeWindowMs,
            maxConcurrentProbes = 3,
            connectTimeoutMs = 1_000,
            readTimeoutMs = 3_000,
        )
        val (repo, _) = repository("domestic-failure-failover")
        val started = System.nanoTime()
        val installed = ModelDownloader(repo, policy).download(descriptor)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertNotNull(repo.installed(descriptor))
        assertTrue("应先尝试唯一国内源的完整下载", domesticFullDownloads.get() >= 1)
        assertTrue(
            "唯一国内源失败后两个可达备用源都应被探测，实际 backupFast=${backupFast.recorded.size} backupSlower=${backupSlower.recorded.size}",
            backupFast.recorded.isNotEmpty() && backupSlower.recorded.isNotEmpty(),
        )
        assertTrue(
            "备用源之一应完成完整下载",
            (backupFast.recorded + backupSlower.recorded).any {
                it.method.equals("GET", true) && it.range == null
            },
        )
        assertTrue(
            "国内源失败超过测速窗口后仍应完成备用源回退，实际耗时 ${elapsedMs}ms",
            elapsedMs < 5_000L,
        )
    }
}
