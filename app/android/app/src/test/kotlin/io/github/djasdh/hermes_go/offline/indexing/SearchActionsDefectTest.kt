package io.github.djasdh.hermes_go.offline.indexing

import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 针对现有 `SearchActions` 的真实缺陷红测（不走新契约适配器，直接调用生产实现）。
 * 这些用例在基线上应当失败，修复 SearchActions 后转绿。
 */
class SearchActionsDefectTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun world(block: IndexWorld.() -> Unit = {}): IndexWorld =
        IndexWorld(temp.newFolder()).apply(block)

    @Suppress("UNCHECKED_CAST")
    private fun sourceCoverage(result: Map<String, Any?>, source: String): Map<String, Any?> {
        val coverage = result["coverage"] as Map<String, Any?>
        val sources = coverage["sources"] as Map<String, Map<String, Any?>>
        return sources.getValue(source)
    }

    private fun sync(
        actions: io.github.djasdh.hermes_go.offline.actions.SearchActions,
        vararg sources: String,
        batchSize: Int = 10,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = actions.call(
        "vectors",
        mapOf(
            "action" to "sync",
            "sources" to sources.toList(),
            "batch_size" to batchSize,
        ) + extra,
    )

    @Test
    fun syncReembedsAndIsolatesWhenEmbeddingModelSpaceChanges() {
        val world = world {
            addImage("image:1", vector = floatArrayOf(1f, 0f), version = "v1")
            addImage("image:2", vector = floatArrayOf(0f, 1f), version = "v1")
        }
        val actions = world.actions()
        sync(actions, "image", batchSize = 10)
        assertEquals(2, world.embedCount)
        assertEquals(setOf("space-v1"), world.index.recordsOf("image").map { it.spaceId }.toSet())

        world.currentSpaceId = "space-v2"
        world.currentModelVersion = "model-v2"
        // 内容版本不变，但嵌入模型空间已变；旧向量空间不能继续冒充当前模型索引。
        val result = sync(actions, "image", batchSize = 10)
        assertEquals(true, result["done"])

        assertEquals(
            "模型空间变化后旧空间向量必须被替换，不能与当前模型混用",
            setOf("space-v2"),
            world.index.recordsOf("image").map { it.spaceId }.toSet(),
        )
        assertEquals("新模型空间下必须重新嵌入", 4, world.embedCount)
        assertEquals(2, world.index.recordsOf("image").size)
    }

    @Test
    fun permissionRecoveryClearsStalePartialCoverage() {
        val world = world {
            addImage("image:1", vector = floatArrayOf(1f, 0f), version = "v1")
            vectorsByText["猫"] = floatArrayOf(1f, 0f)
        }
        val actions = world.actions()
        sync(actions, "image", batchSize = 10)
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))

        world.resolveErrors["image:1"] = PhoneActionException("PERMISSION_DENIED", "无权限")
        val denied = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "min_score" to 0.9, "limit" to 5),
        )
        val deniedCoverage = sourceCoverage(denied, "image")
        assertEquals("权限不足不能删除向量", 1L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        assertFalse(deniedCoverage["complete"] as Boolean)
        assertEquals("partial", deniedCoverage["permission"])

        world.resolveErrors.remove("image:1")
        val restored = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "min_score" to 0.9, "limit" to 5),
        )
        @Suppress("UNCHECKED_CAST")
        val items = restored["items"] as List<Map<String, Any?>>
        assertEquals(listOf("image:1"), items.map { it["ref"] })
        val restoredCoverage = sourceCoverage(restored, "image")
        assertEquals("权限恢复后覆盖应恢复完整", true, restoredCoverage["complete"])
        assertEquals("complete", restoredCoverage["status"])
        assertNull("权限恢复后不应残留 permission=partial", restoredCoverage["permission"])
    }

    @Test
    fun videoFramePaginationNextCursorIsNotIgnored() {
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
        val actions = world.actions()
        val result = sync(actions, "video", batchSize = 10)
        assertEquals(true, result["done"])
        assertEquals(
            "视频帧接口的 next_cursor 后续分页必须被继续索引",
            4L,
            world.index.count(VectorFilter(sourceTypes = listOf("video"))),
        )
    }

    @Test
    fun syncBatchBudgetCountsEmbeddingShardsNotMediaItems() {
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
        val actions = world.actions()
        val result = sync(actions, "video", batchSize = 1)
        assertEquals("batch_size=1 时单步最多嵌入 1 个分片", 1, world.embedCount)
        assertEquals(false, result["done"])
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("video"))))
    }

    @Test
    fun versionlessUnchangedItemsAreReembeddedEverySync() {
        val world = world {
            addImage("image:1", version = null, extra = mapOf("modified_at" to 100L))
            addImage("image:2", version = null, extra = mapOf("modified_at" to 100L))
        }
        val actions = world.actions()
        sync(actions, "image", batchSize = 10)
        assertEquals(2, world.embedCount)
        val refresh = sync(actions, "image", batchSize = 10)
        assertEquals(true, refresh["done"])
        assertEquals("版本缺失且内容未变化时也不应重复嵌入", 2, world.embedCount)
    }

    @Test
    fun videoScopeChangeRemovesEntriesFromPreviousScope() {
        val world = world {
            addVideo(
                "video:1",
                version = "v1",
                pages = listOf(listOf(addFrame("frame:old", 0L))),
                intervalMs = 1_000L,
            )
            framePagesByInterval["video:1@500"] = listOf(listOf(addFrame("frame:new", 500L)))
            addResource("image", "frame:old", "v1")
            addResource("image", "frame:new", "v1")
        }
        val actions = world.actions()
        sync(actions, "video", batchSize = 10, extra = mapOf("interval_ms" to 1_000L))
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("video"))))

        val rebuilt = sync(actions, "video", batchSize = 10, extra = mapOf("interval_ms" to 500L))
        assertEquals(true, rebuilt["done"])
        assertEquals(
            "视频抽帧间隔 scope 变化应重建该来源，清掉旧 scope 的过期条目",
            1L,
            world.index.count(VectorFilter(sourceTypes = listOf("video"))),
        )
        assertEquals(
            listOf("frame:new"),
            world.index.recordsOf("video").map { it.sourceId },
        )
    }

    @Test
    fun foregroundSearchDoesNotBlockBehindBackgroundSyncLock() {
        val world = world {
            addImage("image:1", version = "v1")
            addImage("image:2", version = "v1")
            vectorsByText["猫"] = floatArrayOf(1f, 0f)
        }
        val embedStarted = CountDownLatch(1)
        val releaseBackground = CountDownLatch(1)
        var blockFirst = true
        world.embedHook = { input ->
            if (blockFirst && input is Map<*, *> && input["ref"] == "image:1") {
                embedStarted.countDown()
                releaseBackground.await(5, TimeUnit.SECONDS)
            }
        }
        val actions = world.actions()
        val pool = Executors.newFixedThreadPool(2)
        val background = pool.submit<Map<String, Any?>> {
            actions.call(
                "vectors",
                mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
            )
        }
        try {
            assertTrue("后台嵌入应已开始", embedStarted.await(3, TimeUnit.SECONDS))
            val foreground = pool.submit<Map<String, Any?>> {
                actions.call(
                    "search",
                    mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 5),
                )
            }
            val result = try {
                foreground.get(400, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                throw AssertionError("前台查询被后台索引的全局锁阻塞，未能优先返回")
            }
            assertTrue(result.containsKey("items"))
        } finally {
            releaseBackground.countDown()
            runCatching { background.get(5, TimeUnit.SECONDS) }
            pool.shutdownNow()
        }
    }
}
