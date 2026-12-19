package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.models.EmbeddingModelInfo
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.MemeModelInfo
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionOptions
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionResult
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStats
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 模型运行时租约回归测试：
 * 1. 分组动作 `VectorActionCore.call("embedding", ...)` 不得递归重入同一个 engineLease；
 * 2. 同一视觉模型换参数时，旧空闲大模型必须在装载新配置前释放，不能同时缓存多份；
 * 3. trim、exclusive 与并发 acquire/release 的生命周期边界。
 */
class RuntimeLeaseRegressionTest {
    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun releaseIdleRuntimes() {
        OfflineRuntimes.trim()
    }

    private fun visionPath(name: String): String =
        File(temp.root, "$name.litertlm").absolutePath

    // ---------------------------------------------------------------------
    // VectorActionCore：单次操作只允许持有一个 engineLease
    // ---------------------------------------------------------------------

    private class RejectingLeaseProbe(private val engine: EmbeddingEngine) {
        val acquired = AtomicInteger()
        val closed = AtomicInteger()
        val reentrantAttempts = AtomicInteger()
        private val held = ThreadLocal<Boolean>()

        val provider: () -> EmbeddingEngineLease = {
            if (held.get() == true) {
                reentrantAttempts.incrementAndGet()
                // 真实独占替换会等待当前线程自己持有的租约释放，从而死锁；这里确定性拒绝。
                throw IllegalStateException("同线程重入模型租约：独占替换会等待自身而死锁")
            }
            held.set(true)
            acquired.incrementAndGet()
            val leaseClosed = AtomicBoolean(false)
            object : EmbeddingEngineLease {
                override val engine: EmbeddingEngine get() = this@RejectingLeaseProbe.engine

                override fun close() {
                    if (leaseClosed.compareAndSet(false, true)) {
                        closed.incrementAndGet()
                        held.set(false)
                    }
                }
            }
        }
    }

    private class StubEmbeddingEngine : EmbeddingEngine {
        override fun info(): EmbeddingEngineInfo = EmbeddingEngineInfo(
            info = EmbeddingModelInfo(
                modelId = "lease-test-model",
                modelVersion = "v1",
                modalities = listOf("text", "image", "audio"),
                supportedDimensions = listOf(2),
                maxTextTokens = 128,
                maxAudioDurationMs = 30_000L,
                backend = "CPU",
                fileSize = 1024L,
            ),
            spaceId = "space-lease-test",
            dimensions = 2,
            normalized = true,
            modelPath = "fixed-lease-test-model",
        )

        override fun embedText(text: String): io.github.djasdh.hermes_go.offline.models.EmbeddingResult =
            throw UnsupportedOperationException()

        override fun embedImage(input: ImageInput): io.github.djasdh.hermes_go.offline.models.EmbeddingResult =
            throw UnsupportedOperationException()

        override fun embedAudio(input: io.github.djasdh.hermes_go.offline.models.AudioInput): io.github.djasdh.hermes_go.offline.models.EmbeddingResult =
            throw UnsupportedOperationException()

        override fun close() = Unit
    }

    private class StubVectorRepository : VectorRepository {
        override fun upsert(record: VectorRecord) = Unit
        override fun upsertBatch(records: List<VectorRecord>) = Unit
        override fun get(id: String): VectorRecord? = null
        override fun search(query: VectorQuery): List<VectorHit> = emptyList()
        override fun delete(id: String): Boolean = false
        override fun deleteByFilter(filter: VectorFilter): Long = 0L
        override fun count(filter: VectorFilter?): Long = 0L
        override fun getStats(): VectorStats = VectorStats(0L, 0L, 0L, emptyList())
        override fun clear() = Unit
    }

    private class StubEmbeddingCatalog : EmbeddingCatalog {
        override fun save(record: EmbeddingObjectRecord) = Unit
        override fun get(ref: String): EmbeddingObjectRecord? = null
        override fun delete(ref: String): Boolean = false
        override fun deleteExpired(now: Long): Int = 0
    }

    private class StubMediaInputSource : MediaInputSource {
        override fun image(resource: Any?): ImageInput = throw UnsupportedOperationException()
        override fun audio(resource: Any?): io.github.djasdh.hermes_go.offline.models.AudioInput =
            throw UnsupportedOperationException()
    }

    private fun coreWithLease(
        engine: EmbeddingEngine,
        probe: RejectingLeaseProbe,
    ): VectorActionCore = VectorActionCore(
        repository = StubVectorRepository(),
        catalog = StubEmbeddingCatalog(),
        media = StubMediaInputSource(),
        engine = engine,
        engineLease = probe.provider,
    )

    @Test
    fun groupedEmbeddingInfoAcquiresEngineLeaseOnlyOnce() {
        val engine = StubEmbeddingEngine()
        val probe = RejectingLeaseProbe(engine)
        val core = coreWithLease(engine, probe)

        // 回归：grouped call 内部递归 call("embedding.info") 曾二次进入 withEngineLease。
        val result = core.call("embedding", mapOf("action" to "info"))

        assertEquals("lease-test-model", result["model_id"])
        assertEquals("space-lease-test", result["space_id"])
        assertEquals("单次 embedding.info 只能获取一次引擎租约", 1, probe.acquired.get())
        assertEquals("同线程重入必须为 0（否则独占替换死锁）", 0, probe.reentrantAttempts.get())
        assertEquals("租约必须在操作结束时关闭一次", 1, probe.closed.get())
    }

    @Test
    fun groupedVectorsActionAlsoAcquiresEngineLeaseOnlyOnce() {
        val engine = StubEmbeddingEngine()
        val probe = RejectingLeaseProbe(engine)
        val core = coreWithLease(engine, probe)

        val result = core.call("vectors", mapOf("action" to "count"))

        assertEquals(0L, result["value"])
        assertEquals("分组 vectors 动作同样只能租一次", 1, probe.acquired.get())
        assertEquals(0, probe.reentrantAttempts.get())
        assertEquals(1, probe.closed.get())
    }

    // ---------------------------------------------------------------------
    // OfflineRuntimes.acquireVision：模型句柄复用/释放/trim/独占/并发
    // ---------------------------------------------------------------------

    private class VisionOpenTracker {
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val live = AtomicInteger()
        val parameters = CopyOnWriteArrayList<Triple<String, Int?, Int?>>()
        val sessions = CopyOnWriteArrayList<TrackedVisionSession>()

        val opener = VisionModelOpener { path, threads, maxOutputTokens ->
            parameters += Triple(path, threads, maxOutputTokens)
            opened.incrementAndGet()
            live.incrementAndGet()
            TrackedVisionSession(path, threads, maxOutputTokens, this).also { sessions += it }
        }

        fun onClosed() {
            closed.incrementAndGet()
            live.decrementAndGet()
        }
    }

    private class TrackedVisionSession(
        val path: String,
        val threads: Int?,
        val maxOutputTokens: Int?,
        private val tracker: VisionOpenTracker,
    ) : VisionModelSession {
        val closeCalls = AtomicInteger()
        private val closeOnce = AtomicBoolean(false)

        override val info: MemeModelInfo = MemeModelInfo(
            modelId = "vision-lease-test",
            version = "1.0",
            backend = "CPU",
            fileSize = 2_480_000_000L,
            capabilities = listOf("image", "text"),
        )

        override fun recognize(
            input: ImageInput,
            options: MemeRecognitionOptions,
        ): MemeRecognitionResult = throw UnsupportedOperationException()

        override fun close() {
            if (closeOnce.compareAndSet(false, true)) {
                closeCalls.incrementAndGet()
                tracker.onClosed()
            }
        }
    }

    @Test
    fun differentVisionParametersReleaseIdleOldModelInsteadOfCachingTwoLargeEngines() {
        val path = visionPath("vision-params")
        val tracker = VisionOpenTracker()

        val first = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
        val firstSession = tracker.sessions.single()
        try {
            assertEquals(1, tracker.opened.get())
            assertEquals(1, tracker.live.get())
            first.close()
            // 空闲缓存允许保留单个模型，直到换参数、trim 或超时。
            assertEquals(1, tracker.live.get())
            assertEquals(0, tracker.closed.get())

            val same = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
            try {
                assertSame("同路径同参数应复用已加载的视觉模型", firstSession, same.value)
                assertEquals(1, tracker.opened.get())
                assertEquals(1, tracker.live.get())
            } finally {
                same.close()
            }

            val second = OfflineRuntimes.acquireVision(path, threads = 2, maxOutputTokens = 512, opener = tracker.opener)
            try {
                assertEquals(2, tracker.opened.get())
                assertEquals(Triple(path, 2, 512), tracker.parameters.last())
                // 不能同时缓存两个 2.48GB 引擎：装载新参数前必须释放旧空闲会话。
                assertEquals("换参数时旧空闲大模型必须释放", 1, tracker.live.get())
                assertEquals(1, tracker.closed.get())
                assertEquals(1, firstSession.closeCalls.get())
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun trimClosesIdleVisionSessionOnlyAfterActiveLeasesEnd() {
        val path = visionPath("vision-trim")
        val tracker = VisionOpenTracker()

        val active1 = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
        val active2 = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
        val session = tracker.sessions.single()
        try {
            assertSame(active1.value, active2.value)
            OfflineRuntimes.trim()
            assertEquals("有活跃租约时 trim 不得中途卸载", 0, tracker.closed.get())
            assertEquals(1, tracker.live.get())

            active1.close()
            assertEquals("仍有第二个活跃租约时不得卸载", 0, tracker.closed.get())
            assertEquals(1, tracker.live.get())

            active2.close()
            assertEquals("trim 标记的会话在最后一个租约结束后立即卸载", 1, tracker.closed.get())
            assertEquals(0, tracker.live.get())
            assertEquals(1, session.closeCalls.get())
        } finally {
            active1.close()
            active2.close()
        }

        val idle = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
        try {
            assertEquals(2, tracker.opened.get())
            assertEquals(1, tracker.live.get())
        } finally {
            idle.close()
        }
        // 空闲缓存存在时 trim 必须立即清理。
        assertEquals(1, tracker.live.get())
        OfflineRuntimes.trim()
        assertEquals(2, tracker.closed.get())
        assertEquals(0, tracker.live.get())
    }

    @Test
    fun exclusiveWaitsForActiveLeaseAndBlocksLoadsUntilFinished() {
        val path = visionPath("vision-exclusive")
        val tracker = VisionOpenTracker()
        val lease = OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
        val oldSession = tracker.sessions.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<Throwable>()
        val pool = Executors.newFixedThreadPool(2)

        val exclusive = pool.submit {
            try {
                OfflineRuntimes.exclusive(OfflineRuntimes.VISION) {
                    entered.countDown()
                    assertTrue("独占块应等待测试释放", release.await(5, TimeUnit.SECONDS))
                    var rejectedSameThread = false
                    try {
                        OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
                    } catch (_: IllegalStateException) {
                        rejectedSameThread = true
                    }
                    assertTrue("独占期间同线程获取应被拒绝", rejectedSameThread)
                }
            } catch (error: Throwable) {
                errors += error
            }
        }
        var waiter: java.util.concurrent.Future<RuntimeLease<VisionModelSession>>? = null
        try {
            assertFalse("活跃租约未释放时 exclusive 不得进入", entered.await(200, TimeUnit.MILLISECONDS))
            assertEquals(0, tracker.closed.get())

            lease.close()
            assertTrue("释放最后一个租约后 exclusive 应进入", entered.await(3, TimeUnit.SECONDS))
            assertEquals("独占进入时应先卸载旧空闲/活跃结束后的模型", 1, tracker.closed.get())
            assertEquals(0, tracker.live.get())
            assertEquals(1, oldSession.closeCalls.get())

            waiter = pool.submit<RuntimeLease<VisionModelSession>> {
                OfflineRuntimes.acquireVision(path, threads = 4, maxOutputTokens = 1024, opener = tracker.opener)
            }
            var completedDuringExclusive = false
            try {
                waiter.get(200, TimeUnit.MILLISECONDS)
                completedDuringExclusive = true
            } catch (_: TimeoutException) {
                // 预期：独占期间阻塞。
            }
            assertFalse("独占块执行期间新的 acquire 必须阻塞", completedDuringExclusive)
            assertEquals(1, tracker.opened.get())

            release.countDown()
            exclusive.get(5, TimeUnit.SECONDS)
            assertTrue("exclusive 结束时不应有错误", errors.isEmpty())
            val resumed = waiter.get(5, TimeUnit.SECONDS)
            try {
                assertEquals("独占结束后按需重新装载一次", 2, tracker.opened.get())
                assertEquals(1, tracker.live.get())
                assertTrue(resumed.value !== oldSession)
            } finally {
                resumed.close()
            }
        } finally {
            release.countDown()
            lease.close()
            waiter?.let { future ->
                runCatching {
                    val resumed = future.get(5, TimeUnit.SECONDS)
                    resumed.close()
                }
            }
            runCatching { exclusive.get(5, TimeUnit.SECONDS) }
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentAcquiresOfSameVisionModelLoadOnceAndCloseOnlyAfterLastLease() {
        val path = visionPath("vision-concurrent")
        val tracker = VisionOpenTracker()
        val workers = 4
        val ready = CountDownLatch(workers)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(workers)
        val futures = (1..workers).map {
            pool.submit<Pair<RuntimeLease<VisionModelSession>, VisionModelSession>> {
                val lease = OfflineRuntimes.acquireVision(
                    path,
                    threads = 4,
                    maxOutputTokens = 1024,
                    opener = tracker.opener,
                )
                val session = lease.value
                ready.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } catch (error: Throwable) {
                    lease.close()
                    throw error
                }
                lease to session
            }
        }
        try {
            assertTrue("并发 acquire 应在限定时间内全部进入", ready.await(5, TimeUnit.SECONDS))
            assertEquals("并发同配置只应装载一次", 1, tracker.opened.get())
            assertEquals("并发租约应共享同一活动会话", 1, tracker.live.get())
            assertEquals(0, tracker.closed.get())

            release.countDown()
            val leases = futures.map { it.get(10, TimeUnit.SECONDS) }
            val session = leases.first().second
            assertTrue("并发租约应共享同一会话对象", leases.all { it.second === session })

            leases.dropLast(1).forEach { it.first.close() }
            assertEquals("仍有租约时不得卸载", 0, tracker.closed.get())
            assertEquals(1, tracker.live.get())

            leases.last().first.close()
            assertEquals("最后一个租约关闭后只保留空闲缓存，不立即卸载", 0, tracker.closed.get())
            assertEquals(1, tracker.live.get())
        } finally {
            release.countDown()
            futures.forEach { future ->
                runCatching { future.get(5, TimeUnit.SECONDS).first.close() }
            }
            pool.shutdownNow()
        }
        // 所有租约关闭后只留下一个空闲条目；trim 必须只关闭它一次。
        OfflineRuntimes.trim()
        assertEquals(1, tracker.closed.get())
        assertEquals(0, tracker.live.get())
        assertEquals(1, tracker.sessions.single().closeCalls.get())
    }
}
