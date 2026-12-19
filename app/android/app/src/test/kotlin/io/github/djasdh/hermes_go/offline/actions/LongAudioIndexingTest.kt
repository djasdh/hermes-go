package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.media.MediaAccess
import io.github.djasdh.hermes_go.offline.media.MediaAccessRules
import io.github.djasdh.hermes_go.offline.media.MediaKind
import io.github.djasdh.hermes_go.offline.media.MediaPermissionNames
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorFilterMatcher
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorSearchEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 独立音频来源的内部适配器冻结契约。
 *
 * 当前 `SearchActions` 的 `audio` 来源只读取视频音轨（`media.list types=["video"]`），
 * 不能覆盖 MediaStore.Audio 的独立音频。生产实现应使用真实的 Android MediaStore.Audio
 * （content://media/.../audio/media 等内部查询/权限/回查），不要修改现有 Python
 * `media.list` 的 image/video 模式；建议生产类：
 * `io.github.djasdh.hermes_go.offline.media.MediaStoreAudioSourceAdapter`。
 *
 * - 权限必须使用 `MediaAccessRules.audioGranted`（Android 13+ 为 READ_MEDIA_AUDIO），
 *   与 READ_MEDIA_VIDEO/READ_MEDIA_IMAGES 完全独立；
 * - 每次搜索命中都必须按引用回查来源当前版本/权限，不能只信任索引里的旧元数据；
 * - 权限不足返回 PERMISSION_DENIED，已删除/版本变化返回可区分错误，由上层跳过或清理。
 */
internal data class StandaloneAudioPage(
    val items: List<Map<String, Any?>>,
    val nextCursor: String?,
)

internal interface StandaloneAudioSourceAdapter {
    fun audioGranted(sdkInt: Int, hasPermission: (String) -> Boolean): Boolean
    fun listPage(cursor: String?, limit: Int): StandaloneAudioPage
    fun resolve(ref: String, version: String?): Map<String, Any?>
}

class LongAudioIndexingTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class InMemoryIndex : SearchIndex {
        val records = linkedMapOf<String, VectorRecord>()

        override fun upsertBatch(records: List<VectorRecord>) {
            if (records.isEmpty()) return
            records.forEach { record -> this.records[record.id] = record }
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

    /**
     * JVM 替身：视频元数据 + `audio.segments` 行为严格模拟真实 M06/Android 约束：
     * 单次区间 [start_ms,end_ms) 不超过 120s；start_ms 为 Python audio.segments 必需参数。
     */
    private class AudioWorld(root: File) {
        val videos = mutableListOf<MutableMap<String, Any?>>()
        val resources = linkedMapOf<String, MutableMap<String, Any?>>()
        val resolveErrors = linkedMapOf<String, Throwable>()
        val mediaCalls = mutableListOf<Map<String, Any?>>()
        val audioCalls = mutableListOf<Map<String, Any?>>()
        val resourceCalls = mutableListOf<Map<String, Any?>>()
        val embedInputs = mutableListOf<Any?>()
        val index = InMemoryIndex()
        val stateFile = File(root, "phone-search-index.json")
        var failAudioRange: Pair<Long, Long>? = null
        var failAudioOnce = true

        fun addVideo(ref: String, durationMs: Long, version: String = "v1") {
            val item = linkedMapOf<String, Any?>(
                "kind" to "video",
                "ref" to ref,
                "version" to version,
                "duration_ms" to durationMs,
                "display_name" to "$ref.mp4",
            )
            videos += item
            resources[ref] = linkedMapOf(
                "kind" to "video",
                "ref" to ref,
                "version" to version,
                "duration_ms" to durationMs,
            )
        }

        fun actions(autoIndexLimit: Int = 0): SearchActions = SearchActions(
            SearchDependencies(
                phoneCall = ::phoneCall,
                embed = ::embed,
                index = index,
                stateStore = FileSearchStateStore(stateFile),
                clock = { 1_000_000L },
                autoIndexLimit = autoIndexLimit,
            ),
        )

        fun embed(input: Any?): VectorRecord {
            embedInputs += input
            val now = 1_000_000L
            return when (input) {
                is String -> VectorRecord(
                    id = "embed-text-${embedInputs.size}",
                    spaceId = "space-v1",
                    sourceType = "text",
                    sourceId = "",
                    modality = "text",
                    vector = floatArrayOf(1f, 0f),
                    createdAt = now,
                    updatedAt = now,
                )

                is Map<*, *> -> {
                    val kind = input["kind"] as? String ?: "audio"
                    val ref = input["ref"] as String
                    val version = input["version"] as? String
                    VectorRecord(
                        id = "embed-${embedInputs.size}",
                        spaceId = "space-v1",
                        sourceType = kind,
                        sourceId = ref,
                        modality = if (kind == "audio") "audio" else "image",
                        vector = floatArrayOf(1f, 0f),
                        sourceVersion = version,
                        createdAt = now,
                        updatedAt = now,
                    )
                }

                else -> throw IllegalArgumentException("不支持的嵌入输入：$input")
            }
        }

        fun phoneCall(name: String, args: Map<String, Any?>): Map<String, Any?> {
            val snapshot = LinkedHashMap<String, Any?>(args)
            return when (name) {
                "media" -> {
                    mediaCalls += snapshot
                    val types = (args["types"] as? List<*>)?.map { it.toString() }.orEmpty()
                    if ("video" !in types) {
                        throw PhoneActionException("INVALID_ARGUMENT", "当前 media.list 仅支持 image/video：$types")
                    }
                    val limit = (args["limit"] as? Number)?.toInt() ?: 50
                    val cursor = args["cursor"] as? String
                    val offset = cursor?.removePrefix("m:")?.toIntOrNull() ?: 0
                    val end = minOf(videos.size, offset + limit)
                    val next = if (end < videos.size) "m:$end" else null
                    linkedMapOf(
                        "items" to videos.subList(offset.coerceAtMost(videos.size), end).map { LinkedHashMap(it) },
                        "next_cursor" to next,
                        "permission" to "full",
                    )
                }

                "audio" -> {
                    audioCalls += snapshot
                    if (args["action"] != "segments") {
                        throw PhoneActionException("INVALID_ARGUMENT", "未知 audio 操作：${args["action"]}")
                    }
                    val resource = args["resource"] as? Map<*, *>
                        ?: throw PhoneActionException("INVALID_ARGUMENT", "缺少 resource")
                    val videoRef = resource["ref"] as String
                    val duration = (resources[videoRef]?.get("duration_ms") as? Number)?.toLong()
                        ?: throw PhoneActionException("NOT_FOUND", "视频不存在：$videoRef")
                    val startMs = (args["start_ms"] as? Number)?.toLong() ?: 0L
                    val endMs = (args["end_ms"] as? Number)?.toLong() ?: duration
                    if (endMs <= startMs) {
                        throw PhoneActionException("INVALID_ARGUMENT", "end_ms 必须大于 start_ms")
                    }
                    if (endMs - startMs > MAX_AUDIO_RANGE_MS) {
                        throw PhoneActionException(
                            "INVALID_ARGUMENT",
                            "音频区间超过最大时长 $MAX_AUDIO_RANGE_MS 毫秒：$startMs..$endMs",
                        )
                    }
                    if (endMs > duration) {
                        throw PhoneActionException("INVALID_ARGUMENT", "音频区间超出视频时长：$startMs..$endMs")
                    }
                    failAudioRange?.let { (failStart, failEnd) ->
                        if (failAudioOnce && startMs == failStart && endMs == failEnd) {
                            failAudioOnce = false
                            throw PhoneActionException("UNAVAILABLE", "临时无法读取该音频区间")
                        }
                    }
                    val chunkMs = (args["chunk_duration_ms"] as? Number)?.toLong()
                        ?: (args["duration_ms"] as? Number)?.toLong()
                        ?: 30_000L
                    val limit = (args["limit"] as? Number)?.toInt() ?: 50
                    val rangeEnd = minOf(endMs, duration)
                    val all = ArrayList<Map<String, Any?>>()
                    var cursorMs = startMs
                    while (cursorMs < rangeEnd) {
                        val segEnd = minOf(cursorMs + chunkMs, rangeEnd)
                        val ref = "aseg:media-audio-$cursorMs-$segEnd"
                        val segment = linkedMapOf<String, Any?>(
                            "kind" to "audio",
                            "ref" to ref,
                            "version" to "v1",
                            "start_ms" to cursorMs,
                            "end_ms" to segEnd,
                            "track_index" to 0,
                            "sample_rate" to 16_000,
                            "channels" to 1,
                            "encoding" to "PCM_S16LE",
                            "sample_count" to (segEnd - cursorMs) * 16L,
                            "is_last" to (segEnd == duration),
                        )
                        resources.putIfAbsent(
                            ref,
                            linkedMapOf(
                                "kind" to "audio",
                                "ref" to ref,
                                "version" to "v1",
                                "start_ms" to cursorMs,
                                "end_ms" to segEnd,
                                "source_ref" to videoRef,
                                "source_version" to "v1",
                            ),
                        )
                        all += segment
                        cursorMs = segEnd
                    }
                    val cursor = args["cursor"] as? String
                    val offset = cursor?.removePrefix("a:")?.toIntOrNull() ?: 0
                    val from = offset.coerceAtMost(all.size)
                    val to = minOf(all.size, from + limit)
                    val next = if (to < all.size) "a:$to" else null
                    linkedMapOf("items" to all.subList(from, to), "next_cursor" to next)
                }

                "resources" -> {
                    resourceCalls += snapshot
                    val resource = args["resource"] as? Map<*, *>
                        ?: throw PhoneActionException("INVALID_ARGUMENT", "缺少 resource")
                    val ref = resource["ref"] as? String
                        ?: throw PhoneActionException("INVALID_ARGUMENT", "缺少 ref")
                    resolveErrors[ref]?.let { throw it }
                    val found = resources[ref]
                        ?: throw PhoneActionException("NOT_FOUND", "资源不存在：$ref")
                    LinkedHashMap(found)
                }

                else -> throw IllegalArgumentException("未知调用：$name")
            }
        }
    }

    private fun audioRecords(world: AudioWorld): List<VectorRecord> =
        world.index.records.values
            .filter { it.sourceType == "audio" }
            .sortedBy { it.startMs ?: -1L }

    private fun assertBoundedContiguousAudioRanges(
        calls: List<Map<String, Any?>>,
        expectedDurationMs: Long,
    ) {
        assertTrue("音频索引必须发生分段请求", calls.isNotEmpty())
        val ranges = calls.map { call ->
            assertTrue(
                "audio.segments 必须显式携带真实 start_ms（Python audio.segments 必填）：$call",
                call.containsKey("start_ms"),
            )
            val start = (call["start_ms"] as? Number)?.toLong()
                ?: throw AssertionError("start_ms 必须是数值：$call")
            val end = (call["end_ms"] as? Number)?.toLong()
                ?: throw AssertionError("end_ms 必须是数值：$call")
            assertTrue(
                "单次音频区间必须在 1..120000ms，实际 $start..$end",
                end > start && end - start <= MAX_AUDIO_RANGE_MS,
            )
            assertTrue(
                "音频区间超出视频时长：$start..$end > $expectedDurationMs",
                start >= 0 && end <= expectedDurationMs,
            )
            start to end
        }.sortedBy { it.first }

        assertEquals("首批音频必须从 0ms 开始", 0L, ranges.first().first)
        var coveredUntil = 0L
        for ((start, end) in ranges) {
            assertTrue("音频区间之间不能留空洞：$ranges", start <= coveredUntil)
            coveredUntil = maxOf(coveredUntil, end)
        }
        assertEquals("区间请求必须覆盖完整 5 分钟视频", expectedDurationMs, coveredUntil)
    }

    @Test
    fun fiveMinuteVideoAudioIsCoveredByBounded120sRanges() {
        val world = AudioWorld(temp.newFolder())
        world.addVideo("video:1", durationMs = 300_000L)
        val actions = world.actions()

        val result = actions.call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("audio"), "batch_size" to 20),
        )

        assertEquals(true, result["done"])
        assertBoundedContiguousAudioRanges(world.audioCalls, expectedDurationMs = 300_000L)
        val records = audioRecords(world)
        assertEquals("5 分钟按 30s 分块应有 10 条音频向量", 10, records.size)
        assertEquals(List(10) { it * 30_000L }, records.map { it.startMs })
        assertEquals(List(10) { (it + 1) * 30_000L }, records.map { it.endMs })
        assertEquals(
            "各分片只应嵌入一次",
            10,
            world.embedInputs.count { it is Map<*, *> },
        )
    }

    @Test
    fun fiveMinuteVideoAudioResumesFromPersistedCheckpointAcrossFreshInstances() {
        val world = AudioWorld(temp.newFolder())
        world.addVideo("video:1", durationMs = 300_000L)

        val first = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("audio"), "batch_size" to 2),
        )
        assertEquals(false, first["done"])
        assertEquals(2, audioRecords(world).size)
        assertEquals(listOf(0L, 30_000L), audioRecords(world).map { it.startMs })
        assertEquals(2, world.embedInputs.count { it is Map<*, *> })

        var done = false
        var steps = 0
        while (!done && steps < 8) {
            // 每步都新建 SearchActions（类似进程恢复），只共享持久化状态文件与向量库。
            val resumed = world.actions().call(
                "vectors",
                mapOf("action" to "sync", "sources" to listOf("audio"), "batch_size" to 2),
            )
            done = resumed["done"] == true
            steps++
            assertTrue(
                "恢复过程不得重复嵌入同一分片",
                audioRecords(world).size <= world.embedInputs.count { it is Map<*, *> },
            )
        }

        assertTrue("5 分钟音频应在有限步内恢复完成", done)
        assertBoundedContiguousAudioRanges(world.audioCalls, expectedDurationMs = 300_000L)
        val records = audioRecords(world)
        assertEquals(10, records.size)
        assertEquals(List(10) { it * 30_000L }, records.map { it.startMs })
        assertEquals(List(10) { (it + 1) * 30_000L }, records.map { it.endMs })
        assertEquals("跨实例断点恢复不得重复嵌入", 10, world.embedInputs.count { it is Map<*, *> })
    }

    @Test
    fun fiveMinuteVideoAudioResumesAfterTemporaryRangeFailureWithoutSkippingRemainingVideo() {
        val world = AudioWorld(temp.newFolder())
        world.addVideo("video:1", durationMs = 300_000L)
        world.failAudioRange = 120_000L to 240_000L

        val interrupted = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("audio"), "batch_size" to 20),
        )
        assertEquals("区间临时失败时不应报告完成", false, interrupted["done"])
        assertEquals("失败前已完成的 0..120s 应保留", 4, audioRecords(world).size)
        assertEquals(listOf(0L, 30_000L, 60_000L, 90_000L), audioRecords(world).map { it.startMs })
        assertEquals(4, world.embedInputs.count { it is Map<*, *> })

        world.failAudioRange = null
        val resumed = world.actions().call(
            "vectors",
            mapOf("action" to "sync", "sources" to listOf("audio"), "batch_size" to 20),
        )
        assertEquals(true, resumed["done"])
        assertBoundedContiguousAudioRanges(world.audioCalls, expectedDurationMs = 300_000L)
        val records = audioRecords(world)
        assertEquals("临时失败后应继续覆盖剩余音频", 10, records.size)
        assertEquals(List(10) { it * 30_000L }, records.map { it.startMs })
        assertEquals(List(10) { (it + 1) * 30_000L }, records.map { it.endMs })
        assertEquals("恢复不得重做已完成分片", 10, world.embedInputs.count { it is Map<*, *> })
    }

    // ---------------------------------------------------------------------
    // 独立音频：权限与回查
    // ---------------------------------------------------------------------

    @Test
    fun audioPermissionIsIndependentFromVideoAndImagePermission() {
        val audio = MediaPermissionNames.READ_MEDIA_AUDIO
        val video = MediaPermissionNames.READ_MEDIA_VIDEO
        val images = MediaPermissionNames.READ_MEDIA_IMAGES
        val selected = MediaPermissionNames.READ_MEDIA_VISUAL_USER_SELECTED
        val legacy = MediaPermissionNames.READ_EXTERNAL_STORAGE
        fun has(vararg granted: String): (String) -> Boolean =
            { permission -> permission in granted }

        // Android 13+: 音频与视频/图片分属不同运行时权限。
        assertTrue(MediaAccessRules.audioGranted(33, has(audio)))
        assertFalse(MediaAccessRules.audioGranted(33, has(video)))
        assertFalse(MediaAccessRules.audioGranted(33, has(images)))
        assertEquals(MediaAccess.DENIED, MediaAccessRules.resolve(33, has(audio), MediaKind.VIDEO))
        assertEquals(MediaAccess.DENIED, MediaAccessRules.resolve(33, has(audio), MediaKind.IMAGE))
        assertEquals(MediaAccess.FULL, MediaAccessRules.resolve(33, has(video), MediaKind.VIDEO))
        assertFalse("仅获得视频权限不能视为获得音频权限", MediaAccessRules.audioGranted(33, has(video)))
        assertFalse("仅获得图片权限不能视为获得音频权限", MediaAccessRules.audioGranted(33, has(images)))

        // Android 14: 部分视觉授权（READ_MEDIA_VISUAL_USER_SELECTED）只覆盖图片/视频，不覆盖音频。
        assertFalse(MediaAccessRules.audioGranted(34, has(selected)))
        assertFalse(MediaAccessRules.audioGranted(34, has(selected, video)))
        assertEquals(MediaAccess.PARTIAL, MediaAccessRules.resolve(34, has(selected), MediaKind.VIDEO))
        assertEquals(MediaAccess.PARTIAL, MediaAccessRules.resolve(34, has(selected), MediaKind.IMAGE))
        assertTrue(MediaAccessRules.audioGranted(34, has(selected, audio)))

        // Android 12 及以下：两者共享 READ_EXTERNAL_STORAGE，但音频仍不能借用仅限新版本的视频权限。
        assertTrue(MediaAccessRules.audioGranted(32, has(legacy)))
        assertFalse(MediaAccessRules.audioGranted(32, has(video)))
        assertEquals(MediaAccess.FULL, MediaAccessRules.resolve(32, has(legacy), MediaKind.VIDEO))
    }

    @Test
    fun standaloneAudioSearchHitsAreRevalidatedThroughSourceAndRespectPermission() {
        val world = AudioWorld(temp.newFolder())
        val ref = "audio:external_primary:1"
        world.resources[ref] = linkedMapOf(
            "kind" to "audio",
            "ref" to ref,
            "version" to "v1",
            "display_name" to "voice.m4a",
            "duration_ms" to 30_000L,
        )
        // 预先放入一条独立音频索引向量，模拟 MediaStore.Audio 来源已建好的独立音频索引。
        world.index.records["audio-record-1"] = VectorRecord(
            id = "audio-record-1",
            spaceId = "space-v1",
            sourceType = "audio",
            sourceId = ref,
            modality = "audio",
            vector = floatArrayOf(1f, 0f),
            startMs = 0L,
            endMs = 30_000L,
            sourceVersion = "v1",
            createdAt = 10L,
            updatedAt = 10L,
        )
        val actions = world.actions(autoIndexLimit = 0)
        @Suppress("UNCHECKED_CAST")
        fun search(): List<Map<String, Any?>> {
            val result = actions.call(
                "search",
                mapOf(
                    "query" to "猫",
                    "sources" to listOf("audio"),
                    "min_score" to 0.9,
                    "limit" to 5,
                ),
            )
            return result["items"] as List<Map<String, Any?>>
        }

        val first = search()
        assertEquals(listOf(ref), first.map { it["ref"] })
        assertEquals("每次独立音频命中都必须回查资源来源", 1, world.resourceCalls.size)
        @Suppress("UNCHECKED_CAST")
        val resolved = world.resourceCalls.single()["resource"] as Map<String, Any?>
        assertEquals("audio", resolved["kind"])
        assertEquals(ref, resolved["ref"])
        assertEquals("v1", resolved["version"])

        // 权限不足：跳过且不能把独立音频向量当成已删除。
        world.resolveErrors[ref] = PhoneActionException("PERMISSION_DENIED", "没有音频权限")
        val denied = search()
        assertTrue("权限不足应返回空结果", denied.isEmpty())
        assertTrue("权限不足不得删除独立音频向量", world.index.records.containsKey("audio-record-1"))
        assertEquals(2, world.resourceCalls.size)

        world.resolveErrors.remove(ref)
        val restored = search()
        assertEquals(listOf(ref), restored.map { it["ref"] })
        assertEquals(3, world.resourceCalls.size)

        // 版本变化：回查发现旧向量已过期，必须清理且不再返回旧条目。
        world.resources.getValue(ref)["version"] = "v2"
        val stale = search()
        assertTrue("回查发现版本变化后不得返回旧条目", stale.isEmpty())
        assertFalse("版本变化应删除过期独立音频向量", world.index.records.containsKey("audio-record-1"))
        assertEquals(4, world.resourceCalls.size)
    }

    private companion object {
        const val MAX_AUDIO_RANGE_MS = 120_000L
    }
}
