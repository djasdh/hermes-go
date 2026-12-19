package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelDownloaderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val servers = mutableListOf<LocalHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun localServer(handler: (TestHttpExchange, RecordedRequest) -> Unit): LocalHttpServer =
        LocalHttpServer(handler = handler).also { servers += it }

    private fun repo(name: String): Pair<RepositoryFixture, File> {
        val base = File(temp.root, name)
        return RepositoryFixture(File(base, "models"), File(base, "cache")) to base
    }

    private fun fastPolicy(
        probeWindowMs: Long = 2_000L,
        maxConcurrentProbes: Int = 2,
        connectTimeoutMs: Int = 1_500,
        readTimeoutMs: Int = 1_500,
    ): DownloadPolicyFixture = DownloadPolicyFixture(
        probeWindowMs = probeWindowMs,
        maxConcurrentProbes = maxConcurrentProbes,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
    )

    @Test
    fun defaultsUseFiveSecondProbeWindowAndCapParallelProbes() {
        val defaultPolicy = ManagementBridge.defaultDownloadPolicy()
        assertEquals(
            5_000L,
            (ManagementBridge.call(defaultPolicy, "getProbeWindowMs") as Number).toLong(),
        )
        assertEquals(
            2,
            (ManagementBridge.call(defaultPolicy, "getMaxConcurrentProbes") as Number).toInt(),
        )

        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val delays = listOf(300L, 260L, 40L, 110L)
        val probeServers = delays.map { delay ->
            localServer { exchange, _ ->
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    Thread.sleep(delay)
                    exchange.sendResponseHeaders(200, -1)
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val (repository, _) = repo("parallel-probes")
        val downloader = DownloaderFixture(
            repository,
            fastPolicy(probeWindowMs = 4_000L, maxConcurrentProbes = 2),
        )
        val started = System.nanoTime()
        val selected = downloader.selectSource(
            probeServers.mapIndexed { index, server ->
                SourceFixture(server.url, domestic = false)
            },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertEquals("应按单次探测响应延迟选择最快的源", probeServers[2].url, selected.url)
        assertFalse(selected.domestic)
        assertEquals("两个探测应并行在途（并行测速）", 2, maxActive.get())
        assertTrue("并发探测不得超过 maxConcurrentProbes=2，实际 ${maxActive.get()}", maxActive.get() <= 2)
        assertEquals("四个源都应被探测", 4, probeServers.sumOf { it.requestCount() })
        assertTrue("并行探测应在窗口内完成，实际耗时 ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun selectPrefersResponsiveDomesticSourceAndFallsBackWhenDomesticUnavailable() {
        val domesticHealthy = AtomicBoolean(true)
        val domestic = localServer { exchange, _ ->
            if (!domesticHealthy.get()) {
                exchange.sendResponseHeaders(503, -1)
            } else {
                Thread.sleep(120)
                exchange.sendResponseHeaders(200, -1)
            }
        }
        val overseas = localServer { exchange, _ ->
            Thread.sleep(5)
            exchange.sendResponseHeaders(200, -1)
        }
        val (repository, _) = repo("domestic-preference")
        val downloader = DownloaderFixture(repository, fastPolicy())
        val domesticSource = SourceFixture(domestic.url, domestic = true)
        val overseasSource = SourceFixture(overseas.url, domestic = false)

        val preferred = downloader.selectSource(listOf(overseasSource, domesticSource))
        assertEquals("国内源可响应时即使更慢也应优先", domestic.url, preferred.url)
        assertTrue(preferred.domestic)

        domesticHealthy.set(false)
        val fallback = downloader.selectSource(listOf(overseasSource, domesticSource))
        assertEquals("国内源不可响应时应回退到可响应的海外源", overseas.url, fallback.url)
        assertFalse(fallback.domestic)
    }

    @Test
    fun probesStopAtConfiguredWindowAndReportNoSourceWhenAllFail() {
        val hanging = localServer { _, _ ->
            Thread.sleep(5_000)
        }
        val responsive = localServer { exchange, _ ->
            Thread.sleep(20)
            exchange.sendResponseHeaders(200, -1)
        }
        val (repository, _) = repo("probe-window")
        val downloader = DownloaderFixture(
            repository,
            fastPolicy(probeWindowMs = 350L, maxConcurrentProbes = 2, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
        )
        val started = System.nanoTime()
        val selected = downloader.selectSource(
            listOf(SourceFixture(hanging.url, domestic = true), SourceFixture(responsive.url, domestic = false)),
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertEquals(responsive.url, selected.url)
        assertTrue("悬挂源必须在探测窗口附近结束，实际 ${elapsedMs}ms", elapsedMs < 1_500L)

        val (allFailRepo, _) = repo("probe-no-source")
        val allFail = DownloaderFixture(
            allFailRepo,
            fastPolicy(probeWindowMs = 250L, maxConcurrentProbes = 2, connectTimeoutMs = 2_000, readTimeoutMs = 2_000),
        )
        val noSourceStarted = System.nanoTime()
        expectManagementError("NO_SOURCE_AVAILABLE") {
            allFail.selectSource(listOf(SourceFixture(hanging.url, domestic = false)))
        }
        val noSourceElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - noSourceStarted)
        assertTrue("全部无响应时应在窗口附近报错，实际 ${noSourceElapsed}ms", noSourceElapsed < 1_500L)
    }

    @Test
    fun downloadSelectsDomesticSourceImportsVerifiedFileAndSkipsInstalledModel() {
        val bytes = "downloaded-model-payload-v2".toByteArray()
        val etag = "\"download-v2\""
        val fullGets = AtomicInteger(0)
        fun artifactServer(): LocalHttpServer = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", etag)
                    exchange.sendResponseHeaders(200, -1)
                }
                record.range == "bytes=0-0" -> exchange.respondArtifact(record, bytes, etag)
                else -> {
                    fullGets.incrementAndGet()
                    exchange.respondArtifact(record, bytes, etag)
                }
            }
        }
        val domestic = artifactServer()
        val overseas = artifactServer()
        val (repository, base) = repo("download-selection")
        val descriptor = DescriptorFixture(
            id = "org.example/embed",
            version = "2.0.0",
            fileName = "model.litertlm",
            bytes = bytes,
            sources = listOf(
                SourceFixture(overseas.url, domestic = false),
                SourceFixture(domestic.url, domestic = true),
            ),
        )
        val policy = fastPolicy()
        val downloader = DownloaderFixture(repository, policy)
        val installed = downloader.download(descriptor)

        assertEquals(repository.modelFile(descriptor), installed.file)
        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertEquals("应只从选中的国内源下载一次完整模型", 1, fullGets.get())
        assertTrue(
            "完整下载请求应由国内源处理",
            domestic.recorded.any { it.method.equals("GET", true) && it.range != "bytes=0-0" },
        )
        assertTrue(
            "海外源应只收到探测请求而不是完整下载",
            overseas.recorded.none { it.method.equals("GET", true) && it.range != "bytes=0-0" },
        )

        val freshRepository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val recognized = freshRepository.installed(descriptor)
        assertNotNull("新仓库实例应识别已下载并导入的模型", recognized)
        assertEquals(installed.file, recognized!!.file)
        assertEquals(installed.sha256, recognized.sha256)

        val requestsBefore = domestic.requestCount() + overseas.requestCount()
        val second = DownloaderFixture(freshRepository, policy).download(descriptor)
        assertEquals(installed.file, second.file)
        assertEquals(
            "已安装模型再次 download 不应再探测或访问网络",
            requestsBefore,
            domestic.requestCount() + overseas.requestCount(),
        )

        // 本地下载之外的导入路径：importVerified 同样写入仓库并可由新实例识别。
        val localBytes = "locally-imported-model".toByteArray()
        val localDescriptor = DescriptorFixture("org.example/local", "1", "local.bin", localBytes)
        val source = File(base, "local-import.bin").apply { parentFile!!.mkdirs(); writeBytes(localBytes) }
        val imported = freshRepository.importVerified(localDescriptor, source)
        assertArrayEquals(localBytes, imported.file.readBytes())
        assertNotNull(freshRepository.installed(localDescriptor))
    }

    @Test
    fun interruptedDownloadResumesWithRange206AcrossFreshInstances() {
        val bytes = "RESUME-206-MODEL-DATA".toByteArray()
        val etag = "\"resume-v1\""
        val abortFirstDownload = AtomicBoolean(true)
        val server = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", etag)
                    exchange.sendResponseHeaders(200, -1)
                }
                record.range == "bytes=0-0" -> exchange.respondArtifact(record, bytes, etag)
                record.method.equals("GET", true) && abortFirstDownload.getAndSet(false) ->
                    exchange.respondArtifact(record, bytes, etag, abortAfterBytes = 5)
                else -> exchange.respondArtifact(record, bytes, etag)
            }
        }
        val (repository, base) = repo("resume-206")
        val descriptor = DescriptorFixture(
            id = "org.example/resume",
            version = "1",
            fileName = "model.litertlm",
            bytes = bytes,
            sources = listOf(SourceFixture(server.url, domestic = true)),
        )
        val policy = fastPolicy()
        val first = DownloaderFixture(repository, policy)
        expectManagementError("DOWNLOAD_FAILED") {
            first.download(descriptor)
        }
        assertNull("中断的下载不得被识别为已安装模型", repository.installed(descriptor))
        assertFalse("中断的下载不得写出最终模型路径", repository.modelFile(descriptor).exists())
        val cacheDir = File(base, "cache")
        assertTrue(
            "中断后应在 cacheDir 保留已落盘分片（5 字节）",
            cacheDir.walkTopDown().any { it.isFile && it.length() == 5L },
        )
        assertFalse(
            "中断后模型目录不得出现分片文件",
            File(base, "models").walkTopDown().any { it.isFile && it.name.endsWith(".part") },
        )

        val freshRepository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val second = DownloaderFixture(freshRepository, policy)
        val installed = second.download(descriptor)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertEquals(bytes.size.toLong(), installed.file.length())
        val downloadRequests = server.recorded.filter {
            it.method.equals("GET", true) && it.range != "bytes=0-0"
        }
        assertTrue(
            "新 downloader 实例应携带 Range: bytes=5- 续传，实际请求 ${downloadRequests.map { it.range }}",
            downloadRequests.any { it.range == "bytes=5-" },
        )
        assertNotNull(freshRepository.installed(descriptor))
        assertFalse(
            "成功后模型目录不得残留分片",
            File(base, "models").walkTopDown().any { it.isFile && it.name.endsWith(".part") },
        )
    }

    @Test
    fun serverIgnoringRangeWith200RestartsFromZeroInsteadOfAppending() {
        val bytes = "RANGE-IGNORED-200-MODEL".toByteArray()
        val etag = "\"range-200\""
        val abortFirstDownload = AtomicBoolean(true)
        val server = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", etag)
                    exchange.sendResponseHeaders(200, -1)
                }
                record.range == "bytes=0-0" -> exchange.respondArtifact(record, bytes, etag)
                record.method.equals("GET", true) && abortFirstDownload.getAndSet(false) ->
                    exchange.respondArtifact(record, bytes, etag, supportRange = false, abortAfterBytes = 4)
                else -> exchange.respondArtifact(record, bytes, etag, supportRange = false)
            }
        }
        val (repository, base) = repo("resume-200")
        val descriptor = DescriptorFixture(
            id = "org.example/range200",
            version = "1",
            fileName = "model.litertlm",
            bytes = bytes,
            sources = listOf(SourceFixture(server.url, domestic = false)),
        )
        val policy = fastPolicy()
        expectManagementError("DOWNLOAD_FAILED") {
            DownloaderFixture(repository, policy).download(descriptor)
        }
        assertTrue(
            "中断后应保留分片",
            File(base, "cache").walkTopDown().any { it.isFile && it.length() == 4L },
        )

        val freshRepository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val installed = DownloaderFixture(freshRepository, policy).download(descriptor)

        assertArrayEquals(bytes, installed.file.readBytes())
        assertEquals(descriptor.sha256, installed.sha256)
        assertTrue(
            "重试应发送 Range: bytes=4-",
            server.recorded.any { it.method.equals("GET", true) && it.range == "bytes=4-" },
        )
        assertFalse(
            "收到 200 全量响应后不得把旧分片与新内容拼接",
            installed.file.readBytes().size != bytes.size,
        )
        assertNotNull(freshRepository.installed(descriptor))
    }

    @Test
    fun changedRemoteArtifactInvalidatesOldPartialAndInstallsNewDescriptorVersion() {
        val oldBytes = "OLD-MODEL-CONTENT-01".toByteArray()
        val newBytes = "NEW-MODEL-CONTENT-02".toByteArray()
        assertEquals("测试需要同长度不同内容，才能确认不是按大小误判", oldBytes.size, newBytes.size)
        val oldEtag = "\"artifact-v1\""
        val newEtag = "\"artifact-v2\""
        val phase = AtomicInteger(0)
        val server = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", if (phase.get() == 0) oldEtag else newEtag)
                    exchange.sendResponseHeaders(200, -1)
                }
                phase.get() == 0 && record.range == "bytes=0-0" ->
                    exchange.respondArtifact(record, oldBytes, oldEtag)
                phase.get() == 0 -> {
                    phase.set(1)
                    exchange.respondArtifact(record, oldBytes, oldEtag, abortAfterBytes = 6)
                }
                else -> exchange.respondArtifact(record, newBytes, newEtag)
            }
        }
        val (repository, base) = repo("changed-remote")
        val source = SourceFixture(server.url, domestic = true)
        val oldDescriptor = DescriptorFixture(
            "org.example/changed",
            "1",
            "model.litertlm",
            oldBytes,
            sources = listOf(source),
        )
        val newDescriptor = DescriptorFixture(
            "org.example/changed",
            "1",
            "model.litertlm",
            newBytes,
            sources = listOf(source),
        )
        val policy = fastPolicy()
        expectManagementError("DOWNLOAD_FAILED") {
            DownloaderFixture(repository, policy).download(oldDescriptor)
        }
        assertNull(repository.installed(oldDescriptor))
        assertTrue(
            "旧版本中断后应保留分片",
            File(base, "cache").walkTopDown().any { it.isFile && it.length() == 6L },
        )

        val freshRepository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val installed = DownloaderFixture(freshRepository, policy).download(newDescriptor)

        assertArrayEquals("远端文件变化后必须得到完整新内容而非旧分片拼接", newBytes, installed.file.readBytes())
        assertEquals(newDescriptor.sha256, installed.sha256)
        assertNotNull(freshRepository.installed(newDescriptor))
        assertNull(freshRepository.installed(oldDescriptor))
        val fullGets = server.recorded.count {
            it.method.equals("GET", true) && it.range != "bytes=0-0"
        }
        assertTrue("文件变化后应放弃旧分片并重新获取新文件，实际下载请求 $fullGets", fullGets >= 2)
    }

    @Test
    fun checksumMismatchOnDownloadedBodyDoesNotInstallOrOverwriteExistingModel() {
        val existingBytes = "GOOD-EXISTING-MODEL".toByteArray()
        val (repository, base) = repo("download-checksum")
        val existingDescriptor = DescriptorFixture(
            id = "org.example/checksum",
            version = "1",
            fileName = "weights.bin",
            bytes = existingBytes,
        )
        val existingSource = File(base, "existing.src").apply { parentFile!!.mkdirs(); writeBytes(existingBytes) }
        repository.importVerified(existingDescriptor, existingSource)
        val target = repository.modelFile(existingDescriptor)

        val expectedBytes = "EXPECTED-NEW-MODEL-TARGET".toByteArray()
        val corruptBytes = ByteArray(expectedBytes.size) { (expectedBytes[it].toInt() xor 0x5A).toByte() }
        val etag = "\"corrupt\""
        val server = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", etag)
                    exchange.sendResponseHeaders(200, -1)
                }
                else -> exchange.respondArtifact(record, corruptBytes, etag)
            }
        }
        val badDescriptor = DescriptorFixture(
            id = "org.example/checksum",
            version = "1",
            fileName = "weights.bin",
            bytes = expectedBytes,
            sources = listOf(SourceFixture(server.url, domestic = true)),
        )
        expectManagementError("CHECKSUM_MISMATCH") {
            DownloaderFixture(repository, fastPolicy()).download(badDescriptor)
        }
        assertArrayEquals("摘要不符的下载不得覆盖已安装模型", existingBytes, target.readBytes())
        assertNotNull(repository.installed(existingDescriptor))
        assertNull(repository.installed(badDescriptor))
    }

    @Test
    fun cachePartialIsIsolatedByModelVersionAndIdentity() {
        val bytesA = "MODEL-A-CONTENT-0001".toByteArray()
        val etagA = "\"A\""
        val serverA = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", etagA)
                    exchange.sendResponseHeaders(200, -1)
                }
                record.range == "bytes=0-0" -> exchange.respondArtifact(record, bytesA, etagA)
                else -> exchange.respondArtifact(record, bytesA, etagA, abortAfterBytes = 4)
            }
        }
        val policy = fastPolicy()
        val descriptorAV1 = DescriptorFixture(
            "org.example/a",
            "1",
            "weights.bin",
            bytesA,
            sources = listOf(SourceFixture(serverA.url, domestic = true)),
        )
        val (firstRepository, base) = repo("cache-isolation")
        expectManagementError("DOWNLOAD_FAILED") {
            DownloaderFixture(firstRepository, policy).download(descriptorAV1)
        }
        assertTrue(
            "模型 A v1 的中断分片应落在 cacheDir",
            File(base, "cache").walkTopDown().any { it.isFile && it.length() == 4L },
        )
        assertFalse(firstRepository.modelFile(descriptorAV1).exists())

        fun healthyServer(payload: ByteArray): LocalHttpServer = localServer { exchange, record ->
            when {
                record.method.equals("HEAD", true) -> {
                    exchange.responseHeaders.set("ETag", "\"ok\"")
                    exchange.sendResponseHeaders(200, -1)
                }
                else -> exchange.respondArtifact(record, payload, "\"ok\"")
            }
        }
        val bytesAV2 = "MODEL-A-VERSION-0002".toByteArray()
        val bytesB = "MODEL-B-CONTENT-0003".toByteArray()
        val serverAV2 = healthyServer(bytesAV2)
        val serverB = healthyServer(bytesB)
        val descriptorAV2 = DescriptorFixture(
            "org.example/a",
            "2",
            "weights.bin",
            bytesAV2,
            sources = listOf(SourceFixture(serverAV2.url)),
        )
        val descriptorB = DescriptorFixture(
            "org.example/b",
            "1",
            "weights.bin",
            bytesB,
            sources = listOf(SourceFixture(serverB.url)),
        )
        val freshRepository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val downloader = DownloaderFixture(freshRepository, policy)

        val installedAV2 = downloader.download(descriptorAV2)
        assertArrayEquals(bytesAV2, installedAV2.file.readBytes())
        assertTrue(
            "同模型不同版本不得复用 A v1 分片或发送 Range",
            serverAV2.recorded.none {
                it.method.equals("GET", true) && it.range != "bytes=0-0" && it.range != null
            },
        )
        assertNotNull(freshRepository.installed(descriptorAV2))

        val installedB = downloader.download(descriptorB)
        assertArrayEquals(bytesB, installedB.file.readBytes())
        assertTrue(
            "同版本不同模型不得复用 A v1 分片或发送 Range",
            serverB.recorded.none {
                it.method.equals("GET", true) && it.range != "bytes=0-0" && it.range != null
            },
        )
        assertNotNull(freshRepository.installed(descriptorB))
        assertNull(freshRepository.installed(descriptorAV1))
        assertNotEquals(installedAV2.file, installedB.file)
    }
}
