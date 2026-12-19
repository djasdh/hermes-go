package io.github.djasdh.hermes_go.offline.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G 组纯逻辑契约：存储分类、占用统计与清理白名单；遵循 Flutter 侧冻结的
 * models / vectors / notifications / annotations / cache 分类及清理隔离。
 */
class PermissionStorageStoreTest {
    private val modelPath = "files/models/embeddinggemma-2-740m-litert-lm.litertlm"
    private val visionPath = "files/models/vision/qwen3-vl-2b.litertlm"
    private val vectorsDb = "databases/phone-vectors.db"
    private val vectorsWal = "databases/phone-vectors.db-wal"
    private val searchIndex = "databases/phone-search-index.json"
    private val notificationsDb = "databases/phone-notifications.db"
    private val notificationsWal = "databases/phone-notifications.db-wal"
    private val annotationsPath = "files/offline/annotations.json"
    private val cacheFrame = "cache/vision/frames.bin"
    private val cacheThumb = "cache/thumbs/1.webp"

    private fun entry(path: String, bytes: Long): Map<String, Any?> = mapOf("path" to path, "bytes" to bytes)

    private fun list(value: Any?, label: String): List<String> {
        val raw = value as? List<*> ?: throw AssertionError("$label 应为 List")
        return raw.map { it as? String ?: throw AssertionError("$label 只应包含路径字符串") }
    }

    private fun bytes(value: Any?, label: String): Long =
        (value as? Number)?.toLong() ?: throw AssertionError("$label 应为数值字节数")

    private fun statsItems(stats: Map<String, Any?>): List<Map<String, Any?>> {
        val raw = stats["items"] as? List<*> ?: throw AssertionError("stats 应包含 items 列表")
        return raw.map { item ->
            val map = item as? Map<*, *> ?: throw AssertionError("stats item 应为 Map")
            map.entries.associate { (key, value) -> key as String to value }
        }
    }

    @Test
    fun categoriesAndClassificationFollowFlutterContractAndRejectEscapes() {
        assertEquals(
            listOf("models", "vectors", "notifications", "annotations", "cache"),
            PermissionStorageReflection.categoryIds(),
        )

        assertTrue(PermissionStorageReflection.isClearable("notifications"))
        assertTrue(PermissionStorageReflection.isClearable("annotations"))
        assertTrue(PermissionStorageReflection.isClearable("cache"))
        assertFalse(PermissionStorageReflection.isClearable("models"))
        assertFalse(PermissionStorageReflection.isClearable("vectors"))
        assertFalse(PermissionStorageReflection.isClearable("unknown"))

        assertEquals("models", PermissionStorageReflection.classify(modelPath))
        assertEquals("models", PermissionStorageReflection.classify(visionPath))
        assertEquals("vectors", PermissionStorageReflection.classify(vectorsDb))
        assertEquals("vectors", PermissionStorageReflection.classify(vectorsWal))
        assertEquals("vectors", PermissionStorageReflection.classify("databases/phone-vectors.db-shm"))
        assertEquals("vectors", PermissionStorageReflection.classify("databases/phone-vectors.db-journal"))
        assertEquals("vectors", PermissionStorageReflection.classify(searchIndex))
        assertEquals("notifications", PermissionStorageReflection.classify(notificationsDb))
        assertEquals("notifications", PermissionStorageReflection.classify(notificationsWal))
        assertEquals("notifications", PermissionStorageReflection.classify("databases/phone-notifications.db-shm"))
        assertEquals("annotations", PermissionStorageReflection.classify(annotationsPath))
        assertEquals("cache", PermissionStorageReflection.classify(cacheFrame))
        assertEquals("cache", PermissionStorageReflection.classify(cacheThumb))

        for (path in listOf(
            "",
            " ",
            "shared_prefs/hermes.xml",
            "files/offline/other.json",
            "files/unknown.bin",
            "/files/models/embeddinggemma-2-740m-litert-lm.litertlm",
            "/data/user/0/io.github.djasdh.hermes_go/databases/phone-vectors.db",
            "../shared_prefs/hermes.xml",
            "files/models/../offline/annotations.json",
            "files/models/../../shared_prefs/hermes.xml",
            "cache/../databases/phone-vectors.db",
            "cache/../../files/models/embeddinggemma-2-740m-litert-lm.litertlm",
            "databases/../files/models/embeddinggemma-2-740m-litert-lm.litertlm",
            "cachex/foo.bin",
            "files/models-old/x.litertlm",
        )) {
            assertNull("越界或非托管路径必须拒绝分类：$path", PermissionStorageReflection.classify(path))
        }
    }

    @Test
    fun storageStatsAggregateOnlyManagedIsolatedCategories() {
        val entries = listOf(
            entry(modelPath, 734003200L),
            entry(visionPath, 1000000000L),
            entry(vectorsDb, 33554432L),
            entry(vectorsWal, 1048576L),
            entry(searchIndex, 4096L),
            entry(notificationsDb, 4194304L),
            entry(notificationsWal, 524288L),
            entry(annotationsPath, 2097152L),
            entry(cacheFrame, 8388608L),
            entry(cacheThumb, 2097152L),
            // 越界/非托管内容不得被计入离线存储总量。
            entry("shared_prefs/hermes.xml", 999999L),
            entry("../shared_prefs/hermes.xml", 888888L),
            entry("/data/user/0/io.github.djasdh.hermes_go/cache/outside.bin", 777777L),
        )

        val stats = PermissionStorageReflection.stats(entries)
        assertEquals(setOf("items", "totalBytes"), stats.keys)
        val items = statsItems(stats)
        assertEquals(
            listOf("models", "vectors", "notifications", "annotations", "cache"),
            items.map { it["id"] },
        )
        for (item in items) {
            assertEquals(setOf("id", "bytes", "clearable"), item.keys)
        }

        val byId = items.associateBy { it["id"] as String }
        assertEquals(1734003200L, bytes(byId.getValue("models")["bytes"], "models"))
        assertEquals(34607104L, bytes(byId.getValue("vectors")["bytes"], "vectors"))
        assertEquals(4718592L, bytes(byId.getValue("notifications")["bytes"], "notifications"))
        assertEquals(2097152L, bytes(byId.getValue("annotations")["bytes"], "annotations"))
        assertEquals(10485760L, bytes(byId.getValue("cache")["bytes"], "cache"))

        assertEquals(false, byId.getValue("models")["clearable"])
        assertEquals(false, byId.getValue("vectors")["clearable"])
        assertEquals(true, byId.getValue("notifications")["clearable"])
        assertEquals(true, byId.getValue("annotations")["clearable"])
        assertEquals(true, byId.getValue("cache")["clearable"])

        val expectedTotal = 1734003200L + 34607104L + 4718592L + 2097152L + 10485760L
        assertEquals(expectedTotal, bytes(stats["totalBytes"], "totalBytes"))
    }

    @Test
    fun clearPlansAreWhitelistedAndNeverDeleteWeightsOrCustomVectorStore() {
        val entries = listOf(
            entry(modelPath, 734003200L),
            entry(visionPath, 1000000000L),
            entry(vectorsDb, 33554432L),
            entry(vectorsWal, 1048576L),
            entry(notificationsDb, 4194304L),
            entry(notificationsWal, 524288L),
            entry(annotationsPath, 2097152L),
            entry(cacheFrame, 8388608L),
            entry(cacheThumb, 2097152L),
            // 攻击性路径混入输入，也不得进入任何清理计划。
            entry("cache/../databases/phone-vectors.db", 123L),
            entry("files/models/../offline/annotations.json", 456L),
            entry("../shared_prefs/hermes.xml", 789L),
            entry("/data/user/0/io.github.djasdh.hermes_go/files/models/x.litertlm", 321L),
        )

        val notifications = PermissionStorageReflection.planClear("notifications", entries)
        assertEquals(setOf("allowed", "category", "paths", "bytes", "reason"), notifications.keys)
        assertEquals(true, notifications["allowed"])
        assertEquals("notifications", notifications["category"])
        assertEquals(listOf(notificationsDb, notificationsWal), list(notifications["paths"], "notifications.paths"))
        assertEquals(4718592L, bytes(notifications["bytes"], "notifications.bytes"))
        assertNull(notifications["reason"])

        val annotations = PermissionStorageReflection.planClear("annotations", entries)
        assertEquals(true, annotations["allowed"])
        assertEquals(listOf(annotationsPath), list(annotations["paths"], "annotations.paths"))
        assertEquals(2097152L, bytes(annotations["bytes"], "annotations.bytes"))

        val cache = PermissionStorageReflection.planClear("cache", entries)
        assertEquals(true, cache["allowed"])
        assertEquals(listOf(cacheFrame, cacheThumb), list(cache["paths"], "cache.paths"))
        assertEquals(10485760L, bytes(cache["bytes"], "cache.bytes"))

        // models 与 vectors（内含系统向量和自定义集合）都不能由 storage.clear 清理。
        for (protected in listOf("models", "vectors")) {
            val blocked = PermissionStorageReflection.planClear(protected, entries)
            assertEquals(false, blocked["allowed"])
            assertEquals(protected, blocked["category"])
            assertEquals(emptyList<String>(), list(blocked["paths"], "$protected.paths"))
            assertEquals(0L, bytes(blocked["bytes"], "$protected.bytes"))
            assertEquals("NOT_CLEARABLE", blocked["reason"])
        }

        val unknown = PermissionStorageReflection.planClear("shared_prefs", entries)
        assertEquals(false, unknown["allowed"])
        assertEquals("shared_prefs", unknown["category"])
        assertEquals(emptyList<String>(), list(unknown["paths"], "unknown.paths"))
        assertEquals(0L, bytes(unknown["bytes"], "unknown.bytes"))
        assertEquals("UNKNOWN_CATEGORY", unknown["reason"])

        // 明确检查：任何允许的清理计划都不得触碰模型权重、向量库/自定义向量或越界文件。
        val protectedPaths = setOf(
            modelPath,
            visionPath,
            vectorsDb,
            vectorsWal,
            "cache/../databases/phone-vectors.db",
            "files/models/../offline/annotations.json",
            "../shared_prefs/hermes.xml",
            "/data/user/0/io.github.djasdh.hermes_go/files/models/x.litertlm",
        )
        for (category in listOf("notifications", "annotations", "cache")) {
            val plan = PermissionStorageReflection.planClear(category, entries)
            val planned = list(plan["paths"], "$category.paths").toSet()
            assertTrue("$category 清理计划误删受保护路径：$planned", planned.intersect(protectedPaths).isEmpty())
        }
    }
}
