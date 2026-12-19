package io.github.djasdh.hermes_go.offline.indexing

import io.github.djasdh.hermes_go.offline.actions.FileSearchStateStore
import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorSearchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 后台增量索引冻结契约测试（覆盖调度条件、恢复、去重、模型空间、来源控制与重建）。
 * 基线经 [BackgroundIndexingSessions] 适配到现有 SearchActions，因此全部以失败形式呈现，
 * 直到实现符合 [BackgroundIndexingSession] 语义。
 */
class BackgroundIndexingContractTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val ok = DeviceConditions(charging = true, batteryLow = false, thermalStatus = 0)
    private val budget = StepBudget(16)

    private fun world(block: IndexWorld.() -> Unit = {}): IndexWorld =
        IndexWorld(temp.newFolder()).apply(block)

    @Test
    fun perShardCheckpointSurvivesProcessDeathWithoutReembeddingCommittedShards() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
            addImage("image:3", version = "v1")
        }
        val crashingStore = CrashAtSecondEntryStore(FileSearchStateStore(world.stateFile))
        val first = BackgroundIndexingSessions.open(world, crashingStore)
        assertThrows(SimulatedProcessDeath::class.java) {
            first.step(ok, StepBudget(10))
        }
        first.close()

        // 新进程从磁盘持久化状态恢复。
        val second = BackgroundIndexingSessions.open(world)
        val report = second.step(ok, StepBudget(10))
        second.close()

        assertTrue("恢复后应完成剩余分片", report.done)
        assertEquals(3, world.index.recordsOf("image").size)
        // 第一进程已提交 1 个分片并嵌入 1 个后，在第二个分片保存时死亡；恢复只应补 2 个。
        // 基线整页结束才保存且保存即死亡，会 3+3 重复嵌入全部条目。
        assertEquals("进程恢复不应重复嵌入已提交分片", 4, world.embedCount)
    }

    @Test
    fun versionlessUnchangedItemsAreDedupedByContentFingerprint() {
        val world = world {
            addImage("image:1", version = null, extra = mapOf("modified_at" to 100L, "display_name" to "a"))
            addImage("image:2", version = null, extra = mapOf("modified_at" to 100L, "display_name" to "b"))
        }
        val session = BackgroundIndexingSessions.open(world)
        val first = session.step(ok, budget)
        assertEquals(2, first.embedded)
        assertEquals(2, world.embedCount)

        val unchanged = session.step(ok, budget)
        assertEquals("无版本但内容指纹未变化时不应重复嵌入", 0, unchanged.embedded)
        assertEquals(2, world.embedCount)

        world.images.first()["modified_at"] = 200L
        val changed = session.step(ok, budget)
        assertEquals("只有变化条目应重新嵌入", 1, changed.embedded)
        assertEquals(3, world.embedCount)
        assertEquals(2, world.index.recordsOf("image").size)
        session.close()
    }

    @Test
    fun permissionDeniedKeepsVectorsWithoutStalePartialCoverageAfterGrant() {
        val world = world {
            addImage("image:1", vector = floatArrayOf(1f, 0f), version = "v1")
            addImage("image:2", vector = floatArrayOf(1f, 0f), version = "v1")
            vectorsByText["猫"] = floatArrayOf(1f, 0f)
        }
        val session = BackgroundIndexingSessions.open(world)
        val first = session.step(ok, StepBudget(1))
        assertEquals(1, first.embedded)
        assertEquals(1, world.index.recordsOf("image").size)

        // 前台查询命中回源权限不足：只跳过并标记，不删除已有向量。
        world.resolveErrors["image:1"] = PhoneActionException("PERMISSION_DENIED", "无权限")
        val deniedSearch = world.actions().call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "min_score" to 0.9, "limit" to 5),
        )
        @Suppress("UNCHECKED_CAST")
        val deniedCoverage = (deniedSearch["coverage"] as Map<String, Any?>)["sources"]
            as Map<String, Map<String, Any?>>
        assertEquals("权限不足不得删除已有向量", 1, world.index.recordsOf("image").size)
        assertEquals(false, deniedCoverage.getValue("image")["complete"])

        world.resolveErrors.remove("image:1")
        val restored = session.step(ok, StepBudget(10))
        val restoredCoverage = restored.coverage.getValue("image")
        assertEquals("权限恢复后覆盖应完整", true, restoredCoverage["complete"])
        assertEquals("complete", restoredCoverage["status"])
        assertNull("权限恢复后不应残留 partial 权限状态", restoredCoverage["permission"])
        assertEquals(2, world.index.recordsOf("image").size)
        assertEquals(2, world.embedCount)
        session.close()
    }

    @Test
    fun modelSpaceChangeIsolatesAndRebuildsVectors() {
        val world = world {
            addImage("image:1", vector = floatArrayOf(1f, 0f), version = "v1")
            addImage("image:2", vector = floatArrayOf(0f, 1f), version = "v1")
            vectorsByText["猫"] = floatArrayOf(1f, 0f)
        }
        val session = BackgroundIndexingSessions.open(world)
        session.step(ok, budget)
        assertEquals(setOf("space-v1"), world.index.recordsOf("image").map { it.spaceId }.toSet())

        world.currentSpaceId = "space-v2"
        world.currentModelVersion = "model-v2"
        val rebuilt = session.step(ok, budget)
        assertEquals(true, rebuilt.done)
        assertEquals(4, world.embedCount)
        val spaces = world.index.recordsOf("image").map { it.spaceId }.toSet()
        assertEquals("模型空间切换后只能保留新空间向量", setOf("space-v2"), spaces)
        assertEquals(2, world.index.recordsOf("image").size)

        val hits = VectorSearchEngine.search(
            world.index.recordsOf("image"),
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-v2",
                topK = 5,
                minScore = 0.9f,
            ),
        )
        assertEquals(listOf("image:1"), hits.map { it.sourceId })
        session.close()
    }

    @Test
    fun foregroundPausesBackgroundIndexingAndResumesFromCheckpoint() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
        }
        val session = BackgroundIndexingSessions.open(world)
        val first = session.step(ok, StepBudget(1))
        assertEquals(1, first.embedded)
        assertEquals(1, world.index.recordsOf("image").size)

        session.setForeground(true)
        val paused = session.step(ok, StepBudget(1))
        assertEquals("前台活跃时后台索引必须让路", IndexPauseReason.FOREGROUND, paused.pauseReason)
        assertEquals(0, paused.embedded)
        assertEquals(1, world.embedCount)
        assertEquals(1, world.index.recordsOf("image").size)
        assertFalse(paused.done)

        session.setForeground(false)
        val resumed = session.step(ok, StepBudget(4))
        assertNull(resumed.pauseReason)
        assertTrue(resumed.done)
        assertEquals("恢复后不应重复嵌入第一片", 2, world.embedCount)
        assertEquals(2, world.index.recordsOf("image").size)
        session.close()
    }

    @Test
    fun chargingConstraintPausesWithoutIndexingUntilChargingResumes() {
        val world = world { addImage("image:1", version = "v1") }
        val session = BackgroundIndexingSessions.open(world)
        val paused = session.step(
            DeviceConditions(charging = false, batteryLow = false, thermalStatus = 0),
            budget,
        )
        assertEquals(IndexPauseReason.NOT_CHARGING, paused.pauseReason)
        assertEquals(0, paused.embedded)
        assertEquals(0, world.embedCount)
        assertEquals(0, world.index.recordsOf("image").size)

        val resumed = session.step(
            DeviceConditions(charging = true, batteryLow = false, thermalStatus = 0),
            budget,
        )
        assertNull(resumed.pauseReason)
        assertTrue(resumed.done)
        assertEquals(1, world.embedCount)
        session.close()
    }

    @Test
    fun lowBatteryPausesBackgroundIndexing() {
        val world = world { addImage("image:1", version = "v1") }
        val session = BackgroundIndexingSessions.open(world)
        val paused = session.step(
            DeviceConditions(charging = true, batteryLow = true, thermalStatus = 0),
            budget,
        )
        assertEquals(IndexPauseReason.BATTERY_LOW, paused.pauseReason)
        assertEquals(0, paused.embedded)
        assertEquals(0, world.embedCount)
        assertEquals(0, world.index.recordsOf("image").size)
        session.close()
    }

    @Test
    fun thermalModerateAndUnknownPauseAndCoolingResumesFromCheckpoint() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
            addImage("image:3", version = "v1")
        }
        val session = BackgroundIndexingSessions.open(world)
        session.step(ok, StepBudget(1))
        assertEquals(1, world.embedCount)

        val moderate = session.step(
            DeviceConditions(charging = true, batteryLow = false, thermalStatus = 2),
            StepBudget(1),
        )
        assertEquals(IndexPauseReason.THERMAL, moderate.pauseReason)
        assertEquals(0, moderate.embedded)
        assertEquals(1, world.embedCount)

        val unknown = session.step(
            DeviceConditions(charging = true, batteryLow = false, thermalStatus = 99),
            StepBudget(1),
        )
        assertEquals(IndexPauseReason.THERMAL, unknown.pauseReason)
        assertEquals(0, unknown.embedded)
        assertEquals(1, world.embedCount)

        val light = session.step(
            DeviceConditions(charging = true, batteryLow = false, thermalStatus = 1),
            StepBudget(10),
        )
        assertNull(light.pauseReason)
        assertTrue(light.done)
        assertEquals("冷却恢复应继续剩余分片且不重复第一片", 3, world.embedCount)
        assertEquals(3, world.index.recordsOf("image").size)
        session.close()
    }

    @Test
    fun disabledSourceIsNotIndexedAndItsExistingVectorsAreKept() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
            addContact("contact:1", version = "c1", name = "张三")
        }
        val session = BackgroundIndexingSessions.open(world)
        session.step(ok, budget)
        assertEquals(2, world.index.recordsOf("image").size)
        assertEquals(1, world.index.recordsOf("contact").size)
        val before = world.embedCount

        world.addImage("image:3", version = "v1")
        world.addContact("contact:2", version = "c1", name = "李四")
        session.setSourceEnabled("image", false)
        val report = session.step(ok, budget)

        assertEquals("停用来源不应产生新的嵌入", 1, report.embedded)
        assertEquals(before + 1, world.embedCount)
        assertEquals(
            "停用来源不应读取/索引新条目，也不应删除旧向量",
            listOf("image:1", "image:2"),
            world.index.recordsOf("image").map { it.sourceId }.sorted(),
        )
        assertEquals(
            listOf("contact:1", "contact:2"),
            world.index.recordsOf("contact").map { it.sourceId }.sorted(),
        )
        session.close()
    }

    @Test
    fun rebuildReindexesOnlyRequestedSourceWithoutReembeddingOtherSources() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
            addContact("contact:1", version = "c1", name = "张三")
        }
        val session = BackgroundIndexingSessions.open(world)
        session.step(ok, budget)
        val initialEmbeds = world.embedCount
        assertEquals(3, initialEmbeds)

        world.addImage("image:3", version = "v1")
        val contactEmbedsBefore = world.embedInputs.count { it is String }
        session.requestRebuild("image")
        val rebuilt = session.step(ok, budget)

        assertEquals("重建来源应重新嵌入该来源全部当前条目", 3, rebuilt.embedded)
        assertEquals(initialEmbeds + 3, world.embedCount)
        assertEquals("其它来源不应被重建重复嵌入", contactEmbedsBefore, world.embedInputs.count { it is String })
        assertEquals(
            listOf("image:1", "image:2", "image:3"),
            world.index.recordsOf("image").map { it.sourceId }.sorted(),
        )
        assertEquals(1, world.index.recordsOf("contact").size)
        session.close()
    }

    @Test
    fun videoFramePaginationIsFullyIndexedWithShardCheckpoint() {
        val world = world {
            addVideo(
                "video:1",
                version = "v1",
                pages = listOf(
                    listOf(addFrame("frame:a", 0L), addFrame("frame:b", 1_000L)),
                    listOf(addFrame("frame:c", 2_000L), addFrame("frame:d", 3_000L)),
                ),
            )
        }
        val session = BackgroundIndexingSessions.open(world)
        var steps = 0
        var done = false
        while (!done && steps < 6) {
            val report = session.step(ok, StepBudget(2))
            assertTrue("单步嵌入数不得超过分片预算", report.embedded <= 2)
            done = report.done
            steps++
        }
        assertTrue("分片应在有限步内完成", done)
        assertEquals("视频帧后续分页不能丢失", 4, world.index.recordsOf("video").size)
        assertEquals("分片恢复不应重复嵌入", 4, world.embedCount)
        session.close()
    }

    @Test
    fun stepBudgetLimitsShardsRatherThanMediaItemsAndPersistsAcrossRestart() {
        val world = world {
            addVideo(
                "video:1",
                version = "v1",
                pages = listOf(
                    listOf(
                        addFrame("frame:a", 0L),
                        addFrame("frame:b", 1_000L),
                        addFrame("frame:c", 2_000L),
                        addFrame("frame:d", 3_000L),
                    ),
                ),
            )
        }
        val first = BackgroundIndexingSessions.open(world)
        val report = first.step(ok, StepBudget(1))
        first.close()
        assertEquals("batch_size 应限制分片数而不是把一个视频的全部帧一次嵌入", 1, report.embedded)
        assertEquals(1, world.embedCount)
        assertFalse(report.done)

        var done = false
        var guard = 0
        while (!done && guard < 5) {
            val next = BackgroundIndexingSessions.open(world)
            val step = next.step(ok, StepBudget(1))
            next.close()
            assertEquals(1, step.embedded)
            done = step.done
            guard++
        }
        assertTrue(done)
        assertEquals(4, world.index.recordsOf("video").size)
        assertEquals("跨进程恢复每片只嵌入一次", 4, world.embedCount)
    }
}
