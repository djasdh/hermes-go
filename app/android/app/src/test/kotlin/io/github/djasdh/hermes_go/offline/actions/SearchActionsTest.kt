package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorFilterMatcher
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorSearchEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchActionsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun CodedException(code: String, message: String = code) = PhoneActionException(code, message)

    private class Call(val name: String, val args: Map<String, Any?>)

    private class InMemoryIndex : SearchIndex {
        val records = linkedMapOf<String, VectorRecord>()
        var beforeUpsert: (VectorRecord) -> Unit = {}

        override fun upsertBatch(records: List<VectorRecord>) {
            if (records.isEmpty()) return
            records.forEach { record ->
                beforeUpsert(record)
                this.records[record.id] = record
            }
        }

        override fun search(query: VectorQuery): List<VectorHit> =
            VectorSearchEngine.search(records.values.toList(), query)

        override fun get(id: String): VectorRecord? = records[id]

        override fun delete(id: String): Boolean = records.remove(id) != null

        override fun deleteByFilter(filter: VectorFilter): Long {
            val matched = records.filterValues { VectorFilterMatcher.matches(it, filter) }.keys.toList()
            matched.forEach(records::remove)
            return matched.size.toLong()
        }

        override fun count(filter: VectorFilter?): Long {
            if (filter == null) return records.size.toLong()
            return records.values.count { VectorFilterMatcher.matches(it, filter) }.toLong()
        }
    }

    private inner class World {
        val calls = mutableListOf<Call>()
        val images = mutableListOf<MutableMap<String, Any?>>()
        val videos = mutableListOf<MutableMap<String, Any?>>()
        val contacts = mutableListOf<MutableMap<String, Any?>>()
        val notifications = mutableListOf<MutableMap<String, Any?>>()
        val events = mutableListOf<MutableMap<String, Any?>>()
        val resources = linkedMapOf<String, MutableMap<String, Any?>>()
        val resolveErrors = linkedMapOf<String, Throwable>()
        val pageErrors = linkedMapOf<String, Throwable>()
        val vectorsByRef = mutableMapOf<String, FloatArray>()
        val vectorsByRefVersion = mutableMapOf<String, FloatArray>()
        val vectorsByText = mutableMapOf<String, FloatArray>()
        val frames = mutableMapOf<String, List<MutableMap<String, Any?>>>()
        val segments = mutableMapOf<String, List<MutableMap<String, Any?>>>()
        val embedInputs = mutableListOf<Any?>()
        var embedError: (Any?) -> Throwable? = { null }
        val index = InMemoryIndex()
        val stateFile = File(temp.root, "search-index.json")
        val stateStore = FileSearchStateStore(stateFile)
        var clockNow = 1_000_000L
        var autoIndexLimit = 16
        private val spaceId = "space-a"

        fun actions(autoLimit: Int = autoIndexLimit): SearchActions = SearchActions(
            SearchDependencies(
                phoneCall = ::phoneCall,
                embed = ::embed,
                index = index,
                stateStore = stateStore,
                clock = { clockNow },
                autoIndexLimit = autoLimit,
            ),
        )

        fun addResource(
            kind: String,
            ref: String,
            version: String?,
            extra: Map<String, Any?> = emptyMap(),
        ) {
            resources[ref] = linkedMapOf<String, Any?>(
                "kind" to kind,
                "ref" to ref,
                "version" to version,
            ).apply { putAll(extra) }
        }

        fun addImage(
            ref: String,
            vector: FloatArray,
            version: String = "v1",
            extra: Map<String, Any?> = emptyMap(),
        ) {
            vectorsByRef[ref] = vector
            vectorsByRefVersion["$ref@$version"] = vector
            val item = linkedMapOf<String, Any?>(
                "kind" to "image",
                "ref" to ref,
                "version" to version,
            ).apply { putAll(extra) }
            images += item
            addResource("image", ref, version, extra)
        }

        fun updateImage(ref: String, version: String, vector: FloatArray) {
            vectorsByRefVersion["$ref@$version"] = vector
            images.first { it["ref"] == ref }["version"] = version
            resources.getValue(ref)["version"] = version
        }

        fun addVideo(
            ref: String,
            version: String = "v1",
            extra: Map<String, Any?> = emptyMap(),
            frameItems: List<Map<String, Any?>> = emptyList(),
            segmentItems: List<Map<String, Any?>> = emptyList(),
        ) {
            val item = linkedMapOf<String, Any?>(
                "kind" to "video",
                "ref" to ref,
                "version" to version,
            ).apply { putAll(extra) }
            videos += item
            addResource("video", ref, version, extra)
            frames[ref] = frameItems.map { LinkedHashMap(it) }.toMutableList()
            segments[ref] = segmentItems.map { LinkedHashMap(it) }.toMutableList()
        }

        fun phoneCall(name: String, args: Map<String, Any?>): Map<String, Any?> {
            calls += Call(name, LinkedHashMap(args))
            pageErrors["$name:${args["action"]}"]?.let { throw it }
            return when (name) {
                "media" -> {
                    val types = (args["types"] as? List<*>)?.map { it.toString() }.orEmpty()
                    when {
                        "image" in types -> paginate(images, args, "m")
                        "video" in types -> paginate(videos, args, "m")
                        else -> linkedMapOf("items" to emptyList<Any>(), "next_cursor" to null)
                    }
                }

                "video" -> {
                    val resource = args["resource"] as Map<*, *>
                    val ref = resource["ref"].toString()
                    linkedMapOf("items" to (frames[ref] ?: emptyList()), "next_cursor" to null)
                }

                "audio" -> {
                    val resource = args["resource"] as Map<*, *>
                    val ref = resource["ref"].toString()
                    linkedMapOf("items" to (segments[ref] ?: emptyList()), "next_cursor" to null)
                }

                "contacts" -> paginate(contacts, args, "c")
                "notifications" -> paginate(notifications, args, "n")
                "calendar_list" -> linkedMapOf("items" to events.toList(), "next_cursor" to null)
                "resources" -> {
                    val resource = args["resource"] as Map<*, *>
                    val ref = resource["ref"] as String
                    resolveErrors[ref]?.let { throw it }
                    val found = resources[ref] ?: throw CodedException("NOT_FOUND", "资源不存在：$ref")
                    LinkedHashMap(found)
                }

                else -> throw IllegalArgumentException("未知调用：$name")
            }
        }

        private fun paginate(
            list: List<MutableMap<String, Any?>>,
            args: Map<String, Any?>,
            prefix: String,
        ): Map<String, Any?> {
            val cursor = args["cursor"] as? String
            val offset = if (cursor == null) 0 else {
                val raw = cursor.removePrefix("$prefix:")
                raw.toIntOrNull() ?: throw IllegalArgumentException("bad cursor")
            }
            val limit = (args["limit"] as? Number)?.toInt() ?: 50
            val start = offset.coerceAtMost(list.size)
            val end = minOf(list.size, start + limit)
            val next = if (end < list.size) "$prefix:$end" else null
            return linkedMapOf(
                "items" to list.subList(start, end).map { LinkedHashMap(it) },
                "next_cursor" to next,
                "has_more" to (end < list.size),
            )
        }

        fun embed(input: Any?): VectorRecord {
            embedInputs += input
            embedError(input)?.let { throw it }
            val now = clockNow
            return when (input) {
                is String -> {
                    val vector = vectorsByText[input] ?: when {
                        "猫" in input -> floatArrayOf(1f, 0f)
                        "狗" in input -> floatArrayOf(0f, 1f)
                        else -> floatArrayOf(0.6f, 0.8f)
                    }
                    VectorRecord(
                        id = "embed-text-${embedInputs.size}",
                        spaceId = spaceId,
                        sourceType = "text",
                        sourceId = "",
                        modality = "text",
                        vector = vector,
                        createdAt = now,
                        updatedAt = now,
                    )
                }

                is Map<*, *> -> {
                    val kind = input["kind"] as? String ?: "text"
                    val ref = input["ref"] as String
                    val version = input["version"] as? String
                    val vector = vectorsByRefVersion["$ref@${version ?: ""}"]
                        ?: vectorsByRef[ref]
                        ?: floatArrayOf(0f, 1f)
                    val modality = when (kind) {
                        "image" -> "image"
                        "audio" -> "audio"
                        "video" -> "image"
                        else -> "text"
                    }
                    VectorRecord(
                        id = "embed-ref-${embedInputs.size}",
                        spaceId = spaceId,
                        sourceType = kind,
                        sourceId = ref,
                        modality = modality,
                        vector = vector,
                        sourceVersion = version,
                        createdAt = now,
                        updatedAt = now,
                    )
                }

                else -> throw IllegalArgumentException("不支持的嵌入输入：$input")
            }
        }

        fun mapInputs(): List<Map<*, *>> = embedInputs.filterIsInstance<Map<*, *>>()

        fun stringInputs(): List<String> = embedInputs.filterIsInstance<String>()

        fun imageEmbedCount(): Int = mapInputs().count { it["kind"] == "image" }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sourceCoverage(result: Map<String, Any?>, source: String): Map<String, Any?> {
        val coverage = result["coverage"] as Map<String, Any?>
        val sources = coverage["sources"] as Map<String, Map<String, Any?>>
        return sources.getValue(source)
    }

    @Suppress("UNCHECKED_CAST")
    private fun items(result: Map<String, Any?>): List<Map<String, Any?>> =
        result["items"] as List<Map<String, Any?>>

    @Test
    fun syncHonorsTimeRangeAndMediaAlias() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f))
        world.addImage("image:2", floatArrayOf(0f, 1f))
        world.images.first()["taken_at"] = 10L
        world.images.last()["taken_at"] = 20L
        world.actions().call("vectors", mapOf("action" to "sync", "sources" to listOf("media"),
            "from_time" to 10L, "to_time" to 20L, "modalities" to listOf("image")))
        assertEquals(listOf("image:1"), world.index.records.values.map { it.sourceId })
    }

    @Test
    fun firstSearchBuildsBoundedIndexAndReportsPartialCoverage() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f), extra = mapOf("display_name" to "猫猫"))
        world.addImage("image:2", floatArrayOf(0f, 1f))
        world.addImage("image:3", floatArrayOf(0.6f, 0.8f))
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        val actions = world.actions(autoLimit = 2)

        val first = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 5),
        )
        assertEquals(setOf("items", "next_cursor", "coverage"), first.keys)
        val firstItems = items(first)
        assertEquals(listOf("image:1", "image:2"), firstItems.map { it["ref"] })
        assertEquals("image", firstItems[0]["kind"])
        assertEquals("猫猫", firstItems[0]["display_name"])
        assertEquals("image", firstItems[0]["match_modality"])
        assertTrue((firstItems[0]["score"] as Number).toFloat() > 0.99f)
        assertNull(first["next_cursor"])
        val coverage = sourceCoverage(first, "image")
        assertEquals(false, coverage["complete"])
        assertEquals(true, coverage["partial"])
        assertEquals(2, (coverage["indexed"] as Number).toInt())
        assertEquals(2, (coverage["indexed_now"] as Number).toInt())
        assertEquals(2, world.imageEmbedCount())
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))

        // 首次 search 之后不隐式继续建库；剩余部分由显式 sync 恢复。
        actions.call("search", mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 5))
        assertEquals(2, world.imageEmbedCount())
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))

        val sync = actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 2),
        )
        assertEquals(true, sync["done"])
        assertNull(sync["next_cursor"])
        assertEquals(3, world.imageEmbedCount())
        assertEquals(3L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        val complete = sourceCoverage(sync, "image")
        assertEquals(true, complete["complete"])
        assertEquals(false, complete["partial"])
        assertEquals(3, (complete["indexed"] as Number).toInt())

        val second = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 5),
        )
        assertEquals(listOf("image:1", "image:3", "image:2"), items(second).map { it["ref"] })
        val secondCoverage = sourceCoverage(second, "image")
        assertEquals(true, secondCoverage["complete"])
        assertEquals(false, secondCoverage["partial"])
        assertEquals(3, (secondCoverage["indexed"] as Number).toInt())
    }

    @Test
    fun syncResumesAcrossFreshInstancesAndSkipsUnchangedRefresh() {
        val world = World()
        for (i in 1..5) {
            world.addImage("image:$i", floatArrayOf(1f, i.toFloat() / 10f))
        }

        val first = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 2),
        )
        val firstCursor = first["next_cursor"] as String?
        assertNotNull(firstCursor)
        assertEquals(false, first["done"])
        assertEquals(2, world.imageEmbedCount())
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        val firstCoverage = sourceCoverage(first, "image")
        assertEquals(false, firstCoverage["complete"])
        assertEquals(true, firstCoverage["partial"])

        val second = world.actions().call(
            "vectors",
            mapOf(
                "action" to "sync",
                "sources" to listOf("image"),
                "batch_size" to 2,
                "cursor" to firstCursor,
            ),
        )
        val secondCursor = second["next_cursor"] as String?
        assertNotNull(secondCursor)
        assertEquals(false, second["done"])
        assertEquals(4, world.imageEmbedCount())
        assertEquals(4L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))

        val third = world.actions().call(
            "vectors",
            mapOf(
                "action" to "sync",
                "sources" to listOf("image"),
                "batch_size" to 2,
                "cursor" to secondCursor,
            ),
        )
        assertNull(third["next_cursor"])
        assertEquals(true, third["done"])
        assertEquals(5, world.imageEmbedCount())
        assertEquals(5L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        assertEquals(true, sourceCoverage(third, "image")["complete"])

        // 完成后再次 sync 是新一轮刷新：版本未变时跳过，不重复嵌入。
        val refresh = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(true, refresh["done"])
        assertNull(refresh["next_cursor"])
        assertEquals(5, world.imageEmbedCount())
        assertEquals(5L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
    }

    @Test
    fun syncRetriesInterruptedEmbeddingWithoutDuplicatingPreviousEntries() {
        val world = World()
        for (i in 1..3) {
            world.addImage("image:$i", floatArrayOf(1f, i.toFloat() / 10f))
        }
        var failOnce = true
        world.embedError = { input ->
            if (failOnce && input is Map<*, *> && input["ref"] == "image:2") {
                failOnce = false
                CodedException("MODEL_UNAVAILABLE", "模型暂不可用")
            } else {
                null
            }
        }

        val first = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(false, first["done"])
        assertNotNull(first["next_cursor"])
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        val failedCoverage = sourceCoverage(first, "image")
        assertEquals(1, (failedCoverage["failures"] as Number).toInt())
        assertEquals(false, failedCoverage["complete"])

        val retry = world.actions().call(
            "vectors",
            mapOf(
                "action" to "sync",
                "sources" to listOf("image"),
                "batch_size" to 10,
                "cursor" to first["next_cursor"],
            ),
        )
        assertEquals(true, retry["done"])
        assertNull(retry["next_cursor"])
        assertEquals(3L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        assertEquals(4, world.imageEmbedCount())
        assertEquals(true, sourceCoverage(retry, "image")["complete"])
    }

    @Test
    fun changedVersionInvalidatesOldVectorAndSyncReplacesIt() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f), version = "v1")
        world.addImage("image:2", floatArrayOf(0.6f, 0.8f), version = "v1")
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        world.vectorsByText["狗"] = floatArrayOf(0f, 1f)
        val actions = world.actions()
        actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(2, world.imageEmbedCount())

        world.updateImage("image:1", "v2", floatArrayOf(0f, 1f))
        val stale = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "min_score" to 0.9,
            ),
        )
        assertTrue(items(stale).isEmpty())
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))

        val sync = actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(true, sync["done"])
        assertEquals(3, world.imageEmbedCount())
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        val versions = world.index.records.values
            .filter { it.sourceType == "image" && it.sourceId == "image:1" }
            .map { it.sourceVersion }
        assertEquals(listOf("v2"), versions)
        val dogHits = items(
            actions.call(
                "search",
                mapOf("query" to "狗", "sources" to listOf("image"), "min_score" to 0.9),
            ),
        )
        assertEquals(listOf("image:1"), dogHits.map { it["ref"] })
        val catHits = items(
            actions.call(
                "search",
                mapOf("query" to "猫", "sources" to listOf("image"), "min_score" to 0.9),
            ),
        )
        assertTrue(catHits.isEmpty())
    }

    @Test
    fun invalidHitsAreSkippedBackfilledToKAndOnlyConfirmedDeletionIsCleaned() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f))
        world.addImage("image:2", floatArrayOf(0.9f, 0.43589f))
        world.addImage("image:3", floatArrayOf(0.8f, 0.6f))
        world.addImage("image:4", floatArrayOf(0.6f, 0.8f))
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        val actions = world.actions()
        actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        world.resolveErrors["image:1"] = CodedException("NOT_FOUND")
        world.resolveErrors["image:2"] = CodedException("PERMISSION_DENIED")

        val page = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 2),
        )
        assertEquals(listOf("image:3", "image:4"), items(page).map { it["ref"] })
        assertEquals(3L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        assertNotNull(world.index.records.values.firstOrNull { it.sourceId == "image:2" })
        assertNull(world.index.records.values.firstOrNull { it.sourceId == "image:1" })
        val coverage = sourceCoverage(page, "image")
        assertTrue((coverage["removed"] as Number).toInt() >= 1)

        // 权限恢复后同一记录仍在索引中，可以重新命中；权限不足没有被当成删除。
        world.resolveErrors.remove("image:2")
        val restored = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 3),
        )
        assertEquals(listOf("image:2", "image:3", "image:4"), items(restored).map { it["ref"] })
        assertEquals(3L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
    }

    @Test
    fun completedSyncCleanupRemovesConfirmedDeletedButKeepsPermissionDenied() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f))
        world.addImage("image:2", floatArrayOf(0.8f, 0.6f))
        world.addImage("image:3", floatArrayOf(0.6f, 0.8f))
        val actions = world.actions()
        actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(3, world.imageEmbedCount())

        world.images.removeAll { it["ref"] == "image:1" || it["ref"] == "image:2" }
        world.resolveErrors["image:1"] = CodedException("NOT_FOUND")
        world.resolveErrors["image:2"] = CodedException("PERMISSION_DENIED")
        val sync = actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        assertEquals(2L, world.index.count(VectorFilter(sourceTypes = listOf("image"))))
        assertNull(world.index.records.values.firstOrNull { it.sourceId == "image:1" })
        assertNotNull(world.index.records.values.firstOrNull { it.sourceId == "image:2" })
        assertNotNull(world.index.records.values.firstOrNull { it.sourceId == "image:3" })
        assertEquals(3, world.imageEmbedCount())
        assertTrue(sourceCoverage(sync, "image")["complete"] == false)
    }

    @Test
    fun searchPaginatesWithStableCursorsAndAppliesFiltersAndExclusions() {
        val world = World()
        val vectors = listOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(0.98f, 0.199f),
            floatArrayOf(0.96f, 0.28f),
            floatArrayOf(0.94f, 0.341f),
            floatArrayOf(0.92f, 0.392f),
        )
        for (i in 1..5) {
            world.addImage(
                "image:$i",
                vectors[i - 1],
                extra = mapOf("taken_at" to (i * 1_000L)),
            )
        }
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        val actions = world.actions()
        actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )

        val first = actions.call(
            "search",
            mapOf("query" to "猫", "sources" to listOf("image"), "limit" to 2),
        )
        assertEquals(listOf("image:1", "image:2"), items(first).map { it["ref"] })
        val firstCursor = first["next_cursor"] as String?
        assertNotNull(firstCursor)

        val second = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "limit" to 2,
                "cursor" to firstCursor,
            ),
        )
        assertEquals(listOf("image:3", "image:4"), items(second).map { it["ref"] })
        val secondCursor = second["next_cursor"] as String?
        assertNotNull(secondCursor)

        val third = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "limit" to 2,
                "cursor" to secondCursor,
            ),
        )
        assertEquals(listOf("image:5"), items(third).map { it["ref"] })
        assertNull(third["next_cursor"])

        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "search",
                mapOf("query" to "猫", "sources" to listOf("image"), "cursor" to "not-a-cursor"),
            )
        }

        val excluded = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "exclude_ids" to listOf("image:1"),
                "limit" to 2,
            ),
        )
        assertEquals(listOf("image:2", "image:3"), items(excluded).map { it["ref"] })

        val highScore = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "min_score" to 0.99,
                "limit" to 10,
            ),
        )
        assertEquals(listOf("image:1"), items(highScore).map { it["ref"] })

        val timeRange = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "from_time" to 2_000L,
                "to_time" to 4_000L,
                "limit" to 10,
            ),
        )
        assertEquals(listOf("image:2", "image:3"), items(timeRange).map { it["ref"] })

        val modalityFiltered = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image"),
                "modalities" to listOf("audio"),
                "limit" to 10,
            ),
        )
        assertTrue(items(modalityFiltered).isEmpty())
    }

    @Test
    fun searchAcceptsResourceAndEmbeddingQueryObjects() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f))
        world.addImage("image:2", floatArrayOf(0.99f, 0.141f))
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        val actions = world.actions()
        actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 10),
        )
        world.embedInputs.clear()

        val resourceHit = actions.call(
            "search",
            mapOf(
                "query" to mapOf("kind" to "image", "ref" to "image:1", "version" to "v1"),
                "sources" to listOf("image"),
                "exclude_ids" to listOf("image:1"),
                "limit" to 1,
            ),
        )
        assertEquals(listOf("image:2"), items(resourceHit).map { it["ref"] })
        assertTrue(world.mapInputs().any {
            it["kind"] == "image" && it["ref"] == "image:1" && it["version"] == "v1"
        })

        world.embedInputs.clear()
        val embeddingHit = actions.call(
            "search",
            mapOf(
                "query" to mapOf(
                    "kind" to "embedding",
                    "space_id" to "space-a",
                    "dimensions" to 2,
                    "vector" to listOf(1.0, 0.0),
                ),
                "sources" to listOf("image"),
                "limit" to 1,
            ),
        )
        assertEquals(listOf("image:1"), items(embeddingHit).map { it["ref"] })
        assertTrue(world.embedInputs.isEmpty())
        world.vectorsByRef["emb_query"] = floatArrayOf(1f, 0f)
        val referenced = actions.call("search", mapOf(
            "query" to mapOf("kind" to "embedding", "ref" to "emb_query", "version" to "v2"),
            "sources" to listOf("image"), "limit" to 1,
        ))
        assertEquals("image:1", items(referenced).first()["ref"])
        assertEquals("v2", world.mapInputs().last()["version"])
    }

    @Test
    fun annotationSourceQueriesExternalIndexAndResolvesOriginalResource() {
        val world = World()
        world.addResource("image", "image:1", "v1", mapOf("display_name" to "猫图"))
        world.index.records["ann-1"] = VectorRecord(
            id = "ann-1",
            spaceId = "space-a",
            sourceType = "annotation",
            sourceId = "image:1",
            modality = "text",
            vector = floatArrayOf(1f, 0f),
            sourceVersion = "v1",
            createdAt = 10L,
            updatedAt = 10L,
        )
        world.vectorsByText["测试别名"] = floatArrayOf(1f, 0f)
        val actions = world.actions()

        val hit = actions.call(
            "search",
            mapOf("query" to "测试别名", "sources" to listOf("annotation")),
        )
        val results = items(hit)
        assertEquals(1, results.size)
        assertEquals("image:1", results[0]["ref"])
        assertEquals("image", results[0]["kind"])
        assertEquals("text", results[0]["match_modality"])
        assertEquals("猫图", results[0]["display_name"])
        assertEquals(true, sourceCoverage(hit, "annotation")["complete"])
        // annotation 不由 H 自动建库。
        assertTrue(world.calls.none { it.name == "media" || it.name == "contacts" })

        world.index.delete("ann-1")
        val empty = actions.call(
            "search",
            mapOf("query" to "测试别名", "sources" to listOf("annotation")),
        )
        assertTrue(items(empty).isEmpty())
        assertNull(empty["next_cursor"])
    }

    @Test
    fun sourceErrorsAreIsolatedInCoverage() {
        val world = World()
        world.addImage("image:1", floatArrayOf(1f, 0f))
        world.vectorsByText["猫"] = floatArrayOf(1f, 0f)
        world.pageErrors["contacts:list"] = CodedException("PERMISSION_DENIED")
        val actions = world.actions()

        val page = actions.call(
            "search",
            mapOf(
                "query" to "猫",
                "sources" to listOf("image", "contact"),
                "limit" to 5,
            ),
        )
        assertEquals(listOf("image:1"), items(page).map { it["ref"] })
        val imageCoverage = sourceCoverage(page, "image")
        assertEquals(true, imageCoverage["complete"])
        val contactCoverage = sourceCoverage(page, "contact")
        assertEquals("permission_denied", contactCoverage["status"])
        assertEquals(false, contactCoverage["complete"])
        assertEquals(true, contactCoverage["partial"])
        val top = page["coverage"] as Map<String, Any?>
        assertEquals(false, top["complete"])
        assertEquals(true, top["partial"])
        assertTrue((top["errors"] as List<*>).isNotEmpty())
    }

    @Test
    fun syncUsesSnakeCasePhoneActionsContractsAndStoresOnlyIndexMetadata() {
        val world = World()
        world.addVideo(
            "video:1",
            version = "v1",
            extra = mapOf("taken_at" to 5_000L),
            frameItems = listOf(
                mapOf(
                    "kind" to "image",
                    "ref" to "frame:1",
                    "version" to "v1",
                    "timestamp_ms" to 500L,
                ),
            ),
            segmentItems = listOf(
                mapOf(
                    "kind" to "audio",
                    "ref" to "audio:seg:1",
                    "version" to "v1",
                    "start_ms" to 0L,
                    "end_ms" to 1_000L,
                ),
            ),
        )
        world.vectorsByRef["frame:1"] = floatArrayOf(1f, 0f)
        world.vectorsByRef["audio:seg:1"] = floatArrayOf(0f, 1f)
        world.contacts += linkedMapOf(
            "kind" to "contact",
            "ref" to "contact:1",
            "version" to "c1",
            "display_name" to "张三",
            "company" to "装修公司",
        )
        world.addResource("contact", "contact:1", "c1")
        world.notifications += linkedMapOf(
            "kind" to "notification",
            "ref" to "notification:1",
            "version" to "n1",
            "title" to "订单",
            "text" to "续费提醒",
            "post_time" to 6_000L,
        )
        world.addResource("notification", "notification:1", "n1")
        world.notifications += linkedMapOf(
            "kind" to "notification",
            "ref" to "notification:empty",
            "version" to "n2",
            "title" to "",
            "text" to "",
            "post_time" to 7_000L,
        )
        world.addResource("notification", "notification:empty", "n2")
        world.events += linkedMapOf(
            "kind" to "event",
            "ref" to "event:1",
            "version" to "e1",
            "title" to "设计评审",
            "description" to "会议室",
            "start_time" to 8_000L,
        )
        world.addResource("event", "event:1", "e1")
        world.vectorsByText["张三\n装修公司"] = floatArrayOf(0.6f, 0.8f)
        world.vectorsByText["订单\n续费提醒"] = floatArrayOf(0.8f, 0.6f)
        world.vectorsByText["设计评审\n会议室"] = floatArrayOf(1f, 0f)

        val actions = world.actions()
        val result = actions.call(
            "vectors",
            mapOf(
                "action" to "sync",
                "sources" to listOf("video", "audio", "contact", "calendar", "notification"),
                "batch_size" to 50,
                "start_date" to "2026-12-19",
                "end_date" to "2026-12-20",
            ),
        )
        assertEquals(true, result["done"])
        assertNull(result["next_cursor"])

        val frameCall = world.calls.first { it.name == "video" && it.args["action"] == "frames" }
        val frameResource = frameCall.args["resource"] as Map<*, *>
        assertEquals("video:1", frameResource["ref"])
        assertEquals("video", frameResource["kind"])
        assertEquals("v1", frameResource["version"])
        assertTrue(frameCall.args.containsKey("interval_ms"))
        assertTrue(frameCall.args.containsKey("limit"))

        val audioCall = world.calls.first { it.name == "audio" && it.args["action"] == "segments" }
        val audioResource = audioCall.args["resource"] as Map<*, *>
        assertEquals("video:1", audioResource["ref"])
        assertTrue(audioCall.args.containsKey("duration_ms"))
        assertTrue(audioCall.args.containsKey("limit"))

        val contactsCall = world.calls.first { it.name == "contacts" && it.args["action"] == "list" }
        assertTrue(contactsCall.args.containsKey("limit"))
        val notificationsCall = world.calls.first {
            it.name == "notifications" && it.args["action"] == "list"
        }
        assertTrue(notificationsCall.args.containsKey("limit"))
        val calendarCall = world.calls.first {
            it.name == "calendar_list" && it.args["action"] == "events"
        }
        assertEquals("2026-12-19", calendarCall.args["start_date"])
        assertEquals("2026-12-20", calendarCall.args["end_date"])

        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("video"))))
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("audio"))))
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("contact"))))
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("calendar"))))
        // 空正文通知跳过，不生成向量。
        assertEquals(1L, world.index.count(VectorFilter(sourceTypes = listOf("notification"))))
        val segment = world.index.records.values.first { it.sourceType == "audio" }
        assertEquals(0L, segment.startMs)
        assertEquals(1_000L, segment.endMs)
        assertTrue(world.stringInputs().any { "张三" in it && "装修公司" in it })
        assertTrue(world.stringInputs().any { "续费提醒" in it })
        assertTrue(world.stringInputs().any { "设计评审" in it })

        val stateText = world.stateFile.readText()
        assertFalse(stateText.contains("续费提醒"))
        assertFalse(stateText.contains("张三"))
        assertFalse(stateText.contains("设计评审"))
        assertTrue(stateText.contains("video:1"))
    }

    @Test
    fun malformedArgumentsAndUnknownCallsAreRejected() {
        val world = World()
        val actions = world.actions()
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("unknown", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("search", mapOf("query" to "  "))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("search", mapOf("query" to "猫", "limit" to 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("search", mapOf("query" to "猫", "cursor" to "bogus"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("vectors", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("vectors", mapOf("action" to "bogus"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("vectors", mapOf("action" to "sync", "sources" to listOf("image"), "batch_size" to 0))
        }
    }
}
