package io.github.djasdh.hermes_go.offline.indexing

import io.github.djasdh.hermes_go.offline.actions.FileSearchStateStore
import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.actions.SearchActions
import io.github.djasdh.hermes_go.offline.actions.SearchDependencies
import io.github.djasdh.hermes_go.offline.actions.SearchIndex
import io.github.djasdh.hermes_go.offline.actions.SearchState
import io.github.djasdh.hermes_go.offline.actions.SearchStateStore
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorFilterMatcher
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorSearchEngine
import java.io.File

/** 模拟进程在持久化中途被杀：Error 不被 SearchActions 的 Exception 分支吞掉。 */
internal class SimulatedProcessDeath : Error("模拟进程死亡")

internal class InMemorySearchIndex : SearchIndex {
    val records = linkedMapOf<String, VectorRecord>()
    var upsertCalls = 0

    override fun upsertBatch(records: List<VectorRecord>) {
        if (records.isEmpty()) return
        upsertCalls++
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

    fun recordsOf(sourceType: String): List<VectorRecord> =
        records.values.filter { it.sourceType == sourceType }
}

/**
 * 为 `offline.indexing` 契约测试提供可控的 Android 无关替身：
 * 来源分页（含视频帧分片分页）、资源回查、模型空间与嵌入计数、持久化文件。
 */
internal class IndexWorld(root: File) {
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
    /** 按 "ref@interval_ms" 定向返回的分页帧；未命中时回落到 [framePages] 的 ref。 */
    val framePagesByInterval = mutableMapOf<String, List<List<Map<String, Any?>>>>()
    val framePages = mutableMapOf<String, List<List<Map<String, Any?>>>>()
    val segmentPages = mutableMapOf<String, List<List<Map<String, Any?>>>>()
    val embedInputs = mutableListOf<Any?>()
    var embedHook: (Any?) -> Unit = {}
    val index = InMemorySearchIndex()
    val stateFile = File(root, "phone-search-index.json")
    var clockNow = 1_000_000L
    var currentSpaceId = "space-v1"
    var currentModelVersion = "model-v1"
    val dataRoot: File = root

    val embedCount: Int get() = embedInputs.size

    fun actions(
        stateStore: SearchStateStore = FileSearchStateStore(stateFile),
        autoIndexLimit: Int = 0,
    ): SearchActions = SearchActions(
        SearchDependencies(
            phoneCall = ::phoneCall,
            embed = ::embed,
            index = index,
            stateStore = stateStore,
            clock = { clockNow },
            autoIndexLimit = autoIndexLimit,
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
        vector: FloatArray = floatArrayOf(1f, 0f),
        version: String? = "v1",
        extra: Map<String, Any?> = emptyMap(),
    ) {
        vectorsByRef[ref] = vector
        if (version != null) vectorsByRefVersion["$ref@$version"] = vector
        val item = linkedMapOf<String, Any?>(
            "kind" to "image",
            "ref" to ref,
            "version" to version,
        ).apply { putAll(extra) }
        images += item
        addResource("image", ref, version, extra)
    }

    fun updateImageVersion(ref: String, version: String?, vector: FloatArray) {
        vectorsByRef[ref] = vector
        if (version != null) vectorsByRefVersion["$ref@$version"] = vector
        images.first { it["ref"] == ref }["version"] = version
        resources.getValue(ref)["version"] = version
    }

    fun addContact(
        ref: String,
        version: String? = "c1",
        name: String = "张三",
        extra: Map<String, Any?> = emptyMap(),
    ) {
        val item = linkedMapOf<String, Any?>(
            "kind" to "contact",
            "ref" to ref,
            "version" to version,
            "display_name" to name,
        ).apply { putAll(extra) }
        contacts += item
        addResource("contact", ref, version, extra)
        vectorsByText[name] = floatArrayOf(0.6f, 0.8f)
    }

    fun addVideo(
        ref: String,
        version: String? = "v1",
        pages: List<List<Map<String, Any?>>> = emptyList(),
        intervalMs: Long? = null,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        val item = linkedMapOf<String, Any?>(
            "kind" to "video",
            "ref" to ref,
            "version" to version,
        ).apply { putAll(extra) }
        videos += item
        addResource("video", ref, version, extra)
        if (pages.isNotEmpty()) {
            if (intervalMs != null) framePagesByInterval["$ref@$intervalMs"] = pages
            else framePages[ref] = pages
        }
    }

    fun addFrame(
        ref: String,
        timestampMs: Long,
        version: String? = "v1",
        kind: String = "image",
    ): Map<String, Any?> = linkedMapOf(
        "kind" to kind,
        "ref" to ref,
        "version" to version,
        "timestamp_ms" to timestampMs,
    )

    fun embed(input: Any?): VectorRecord {
        embedHook(input)
        embedInputs += input
        val now = clockNow
        val space = currentSpaceId
        return when (input) {
            is String -> VectorRecord(
                id = "embed-text-${embedInputs.size}",
                spaceId = space,
                sourceType = "text",
                sourceId = "",
                modality = "text",
                vector = vectorsByText[input] ?: floatArrayOf(0.6f, 0.8f),
                createdAt = now,
                updatedAt = now,
            )

            is Map<*, *> -> {
                val kind = input["kind"] as? String ?: "text"
                val ref = input["ref"] as String
                val version = input["version"] as? String
                val vector = vectorsByRefVersion["$ref@${version ?: ""}"]
                    ?: vectorsByRef[ref]
                    ?: floatArrayOf(0f, 1f)
                VectorRecord(
                    id = "embed-ref-${embedInputs.size}",
                    spaceId = space,
                    sourceType = kind,
                    sourceId = ref,
                    modality = when (kind) {
                        "image" -> "image"
                        "audio" -> "audio"
                        "video" -> "image"
                        else -> "text"
                    },
                    vector = vector,
                    sourceVersion = version,
                    createdAt = now,
                    updatedAt = now,
                )
            }

            else -> throw IllegalArgumentException("不支持的嵌入输入：$input")
        }
    }

    fun phoneCall(name: String, args: Map<String, Any?>): Map<String, Any?> {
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
                val interval = (args["interval_ms"] as? Number)?.toLong()
                val pages = (interval?.let { framePagesByInterval["$ref@$it"] } ?: framePages[ref])
                    ?: emptyList()
                val index = parsePageCursor(args["cursor"] as? String, "f:") ?: 0
                if (index !in pages.indices) {
                    linkedMapOf("items" to emptyList<Any>(), "next_cursor" to null)
                } else {
                    val next = if (index + 1 < pages.size) "f:${index + 1}" else null
                    linkedMapOf("items" to pages[index], "next_cursor" to next)
                }
            }

            "audio" -> {
                val resource = args["resource"] as Map<*, *>
                val ref = resource["ref"].toString()
                val pages = segmentPages[ref] ?: emptyList()
                val index = parsePageCursor(args["cursor"] as? String, "a:") ?: 0
                if (index !in pages.indices) {
                    linkedMapOf("items" to emptyList<Any>(), "next_cursor" to null)
                } else {
                    val next = if (index + 1 < pages.size) "a:${index + 1}" else null
                    linkedMapOf("items" to pages[index], "next_cursor" to next)
                }
            }

            "contacts" -> paginate(contacts, args, "c")
            "notifications" -> paginate(notifications, args, "n")
            "calendar_list" -> linkedMapOf("items" to events.toList(), "next_cursor" to null)
            "resources" -> {
                val resource = args["resource"] as Map<*, *>
                val ref = resource["ref"] as String
                resolveErrors[ref]?.let { throw it }
                val found = resources[ref]
                    ?: throw PhoneActionException("NOT_FOUND", "资源不存在：$ref")
                LinkedHashMap(found)
            }

            else -> throw IllegalArgumentException("未知调用：$name")
        }
    }

    private fun parsePageCursor(cursor: String?, prefix: String): Int? {
        if (cursor == null) return null
        if (!cursor.startsWith(prefix)) throw IllegalArgumentException("bad cursor")
        return cursor.removePrefix(prefix).toIntOrNull()
    }

    private fun paginate(
        list: List<MutableMap<String, Any?>>,
        args: Map<String, Any?>,
        prefix: String,
    ): Map<String, Any?> {
        val cursor = args["cursor"] as? String
        val offset = if (cursor == null) 0 else {
            cursor.removePrefix("$prefix:").toIntOrNull()
                ?: throw IllegalArgumentException("bad cursor")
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
}

/**
 * 模拟“中途死亡”的持久化存储：一旦检查点里已出现两个图片条目就终止进程。
 * 基线 SearchActions 只在整页结束时保存，因此第一个保存就死亡且此前一个分片都没落盘；
 * 正确实现按分片提交，至少第一个分片已经落盘。
 */
internal class CrashAtSecondEntryStore(
    private val delegate: SearchStateStore,
) : SearchStateStore {
    override fun load(): SearchState = delegate.load()

    override fun save(state: SearchState) {
        val entries = state.sources["image"]?.entries?.size ?: 0
        if (entries >= 2) throw SimulatedProcessDeath()
        delegate.save(state)
    }
}

/**
 * 冻结契约的生产入口。基线没有后台调度/控制层，适配器只转发到现有 SearchActions 同步：
 * 条件、前台、来源开关与重建均被忽略，因此新需求测试在基线上是红的。
 * 后续生产实现可替换这里返回的会话，而不用改测试断言。
 */
internal object BackgroundIndexingSessions {
    fun open(
        world: IndexWorld,
        stateStore: SearchStateStore = FileSearchStateStore(world.stateFile),
    ): BackgroundIndexingSession = BaselineSearchActionsSession(world, stateStore)
}

private class BaselineSearchActionsSession(
    private val world: IndexWorld,
    stateStore: SearchStateStore,
) : BackgroundIndexingSession {
    private val actions = world.actions(stateStore = stateStore, autoIndexLimit = 0)
    private var lastReport: StepReport = StepReport(
        pauseReason = null,
        done = false,
        embedded = 0,
        nextCursor = null,
        coverage = emptyMap(),
    )

    override fun setForeground(active: Boolean) = Unit

    override fun setSourceEnabled(source: String, enabled: Boolean) = Unit

    override fun requestRebuild(source: String) = Unit

    override fun step(conditions: DeviceConditions, budget: StepBudget): StepReport {
        val before = world.embedCount
        val result = actions.call(
            "vectors",
            mapOf("action" to "sync", "batch_size" to budget.maxShards),
        )
        @Suppress("UNCHECKED_CAST")
        val rawCoverage = result["coverage"] as? Map<String, Any?> ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val sources = rawCoverage["sources"] as? Map<String, Map<String, Any?>> ?: emptyMap()
        lastReport = StepReport(
            pauseReason = null,
            done = result["done"] == true,
            embedded = world.embedCount - before,
            nextCursor = result["next_cursor"] as? String,
            coverage = sources,
        )
        return lastReport
    }
}
