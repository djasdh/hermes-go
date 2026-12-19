package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.media.MediaNotFoundException
import io.github.djasdh.hermes_go.offline.media.MediaPermissionDeniedException
import io.github.djasdh.hermes_go.offline.media.MediaStoreAudioSourceAdapter
import io.github.djasdh.hermes_go.offline.media.ResourceStatus
import io.github.djasdh.hermes_go.offline.media.StandaloneAudioSourceAdapter
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import io.github.djasdh.hermes_go.phone.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.Locale

private const val DEFAULT_AUTO_INDEX_LIMIT = 16
private const val DEFAULT_PAGE_LIMIT = 20
private const val MAX_PAGE_LIMIT = 100
private const val DEFAULT_SYNC_BATCH = 16
private const val MAX_SYNC_BATCH = 200
private const val MAX_SEARCH_OFFSET = 1_000_000
private const val PAGE_REQUEST_CAP = 50
private const val MAX_AUDIO_RANGE_MS = 120_000L
private const val STATE_READ_LIMIT_BYTES = 16L * 1024L * 1024L

private val ALL_SOURCES = listOf(
    "image", "video", "audio", "contact", "calendar", "notification", "annotation",
)
private val INDEXABLE_SOURCES = listOf(
    "image", "video", "audio", "contact", "calendar", "notification",
)
private val SOURCE_ALIASES = mapOf(
    "image" to "image",
    "images" to "image",
    "photo" to "image",
    "photos" to "image",
    "video" to "video",
    "videos" to "video",
    "audio" to "audio",
    "contact" to "contact",
    "contacts" to "contact",
    "calendar" to "calendar",
    "event" to "calendar",
    "events" to "calendar",
    "notification" to "notification",
    "notifications" to "notification",
    "annotation" to "annotation",
    "annotations" to "annotation",
)
private val MODALITY_ALIASES = mapOf(
    "image" to "image",
    "images" to "image",
    "photo" to "image",
    "photos" to "image",
    "visual" to "image",
    "video" to "video",
    "videos" to "video",
    "audio" to "audio",
    "sound" to "audio",
    "text" to "text",
)
private val KNOWN_RESOURCE_KINDS = setOf(
    "image", "video", "audio", "contact", "calendar", "event", "notification",
    "annotation", "document", "local_file", "file", "embedding", "text",
)
private val CONFIRMED_INVALID_CODES = setOf(
    ResourceStatus.NOT_FOUND,
    ResourceStatus.DELETED,
    ResourceStatus.TRASHED,
    ResourceStatus.CHANGED,
    ResourceStatus.INVALID_URI,
    ResourceStatus.INVALID_RANGE,
    "GONE",
    "STALE",
    "MISSING",
)
private val PERMISSION_CODES = setOf(
    ResourceStatus.PERMISSION_DENIED,
    "DENIED",
    "PERMISSION",
    "UNAUTHORIZED",
    "FORBIDDEN",
    "PERMISSION_REQUIRED",
    "NO_PERMISSION",
)

/** 最小向量索引边界：生产实现直接包 M03 的 [VectorStore]，测试可注入无原生库替身。 */
internal interface SearchIndex {
    fun upsertBatch(records: List<VectorRecord>)
    fun search(query: VectorQuery): List<VectorHit>
    fun get(id: String): VectorRecord?
    fun delete(id: String): Boolean
    fun deleteByFilter(filter: VectorFilter): Long
    fun count(filter: VectorFilter? = null): Long
}

/** 搜索索引进度与引用元数据存储；不保存正文、媒体、向量或模型状态。 */
internal interface SearchStateStore {
    fun load(): SearchState
    fun save(state: SearchState)
}

internal class IndexedEntry(
    var kind: String = "",
    var ref: String = "",
    var version: String? = null,
    var recordIds: MutableList<String> = mutableListOf(),
    var scanId: Long = 0L,
    var updatedAt: Long = 0L,
    var fingerprint: String? = null,
    var spaceId: String? = null,
)

internal class SourceProgress(
    var scope: String = "all",
    var cursor: String? = null,
    var initialized: Boolean = false,
    var enumerationDone: Boolean = false,
    var scanId: Long = 0L,
    var failures: Int = 0,
    var lastError: String? = null,
    var lastErrorCode: String? = null,
    var permission: String? = null,
    var permissionFromSearch: Boolean = false,
    var entries: MutableMap<String, IndexedEntry> = linkedMapOf(),
    var spaceId: String? = null,
    var enabled: Boolean = true,
    var itemIndex: Int = 0,
    var childCursor: String? = null,
    var childIndex: Int = 0,
    var childRangeStartMs: Long? = null,
)

internal class SearchState(
    var version: Int = 2,
    val sources: MutableMap<String, SourceProgress> = linkedMapOf(),
)

internal class FileSearchStateStore(private val file: File) : SearchStateStore {
    constructor(path: String) : this(File(path))

    @Synchronized
    override fun load(): SearchState {
        if (!file.exists()) return SearchState()
        if (file.length() > STATE_READ_LIMIT_BYTES) return SearchState()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return SearchState()
        }
        val parsed = try {
            Json.parse(text)
        } catch (_: Exception) {
            return SearchState()
        }
        return decodeState(parsed)
    }

    @Synchronized
    override fun save(state: SearchState) {
        val target = file.absoluteFile
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("无法创建搜索索引状态目录：${parent.path}")
        }
        val temp = File(parent, target.name + ".tmp")
        temp.writeText(Json.write(encodeState(state)), Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun encodeState(state: SearchState): Map<String, Any?> = linkedMapOf(
        "version" to state.version,
        "sources" to state.sources.mapValues { (_, progress) ->
            linkedMapOf<String, Any?>(
                "scope" to progress.scope,
                "cursor" to progress.cursor,
                "initialized" to progress.initialized,
                "enumeration_done" to progress.enumerationDone,
                "scan_id" to progress.scanId,
                "failures" to progress.failures,
                "last_error" to progress.lastError,
                "last_error_code" to progress.lastErrorCode,
                "permission" to progress.permission,
                "permission_from_search" to progress.permissionFromSearch,
                "space_id" to progress.spaceId,
                "enabled" to progress.enabled,
                "item_index" to progress.itemIndex,
                "child_cursor" to progress.childCursor,
                "child_index" to progress.childIndex,
                "child_range_start_ms" to progress.childRangeStartMs,
                "entries" to progress.entries.mapValues { (_, entry) ->
                    linkedMapOf<String, Any?>(
                        "kind" to entry.kind,
                        "ref" to entry.ref,
                        "version" to entry.version,
                        "record_ids" to entry.recordIds.toList(),
                        "scan_id" to entry.scanId,
                        "updated_at" to entry.updatedAt,
                        "fingerprint" to entry.fingerprint,
                        "space_id" to entry.spaceId,
                    )
                },
            )
        },
    )

    private fun decodeState(value: Any?): SearchState {
        val root = value as? Map<*, *> ?: return SearchState()
        val state = SearchState(version = (root["version"] as? Number)?.toInt() ?: 1)
        val rawSources = root["sources"] as? Map<*, *> ?: return state
        for ((rawSource, rawProgress) in rawSources) {
            val source = rawSource as? String ?: continue
            val map = rawProgress as? Map<*, *> ?: continue
            val progress = SourceProgress(
                scope = map["scope"] as? String ?: "all",
                cursor = map["cursor"] as? String,
                initialized = map["initialized"] as? Boolean ?: false,
                enumerationDone = map["enumeration_done"] as? Boolean ?: false,
                scanId = (map["scan_id"] as? Number)?.toLong() ?: 0L,
                failures = (map["failures"] as? Number)?.toInt() ?: 0,
                lastError = map["last_error"] as? String,
                lastErrorCode = map["last_error_code"] as? String,
                permission = map["permission"] as? String,
                permissionFromSearch = map["permission_from_search"] as? Boolean ?: false,
                spaceId = map["space_id"] as? String,
                enabled = map["enabled"] as? Boolean ?: true,
                itemIndex = (map["item_index"] as? Number)?.toInt() ?: 0,
                childCursor = map["child_cursor"] as? String,
                childIndex = (map["child_index"] as? Number)?.toInt() ?: 0,
                childRangeStartMs = (map["child_range_start_ms"] as? Number)?.toLong(),
            )
            val rawEntries = map["entries"] as? Map<*, *>
            if (rawEntries != null) {
                for ((rawKey, rawEntry) in rawEntries) {
                    val key = rawKey as? String ?: continue
                    val entryMap = rawEntry as? Map<*, *> ?: continue
                    val kind = entryMap["kind"] as? String ?: continue
                    val ref = entryMap["ref"] as? String ?: continue
                    val recordIds = (entryMap["record_ids"] as? List<*>)
                        ?.mapNotNull { it as? String }
                        ?.toMutableList()
                        ?: mutableListOf()
                    progress.entries[key] = IndexedEntry(
                        kind = kind,
                        ref = ref,
                        version = entryMap["version"] as? String,
                        recordIds = recordIds,
                        scanId = (entryMap["scan_id"] as? Number)?.toLong() ?: 0L,
                        updatedAt = (entryMap["updated_at"] as? Number)?.toLong() ?: 0L,
                        fingerprint = entryMap["fingerprint"] as? String,
                        spaceId = entryMap["space_id"] as? String,
                    )
                }
            }
            state.sources[source] = progress
        }
        return state
    }
}

internal class SearchDependencies(
    val phoneCall: (String, Map<String, Any?>) -> Map<String, Any?>,
    val embed: (Any?) -> VectorRecord,
    val index: SearchIndex,
    val stateStore: SearchStateStore,
    val clock: () -> Long = { System.currentTimeMillis() },
    val isConfirmedInvalid: (Throwable) -> Boolean = { defaultConfirmedInvalid(it) },
    val autoIndexLimit: Int = DEFAULT_AUTO_INDEX_LIMIT,
    val release: () -> Unit = {},
    /** 生产默认查询当前 M01 的空间标识；测试替身缺省时使用惰性空间探测。 */
    val currentSpaceId: (() -> String?)? = null,
    /** 独立 MediaStore.Audio 来源；缺省时 audio 来源保持旧的视频音轨模式。 */
    val standaloneAudio: StandaloneAudioSourceAdapter? = null,
)

internal class VectorStoreSearchIndex(private val store: VectorStore) : SearchIndex {
    override fun upsertBatch(records: List<VectorRecord>) = store.upsertBatch(records)
    override fun search(query: VectorQuery): List<VectorHit> = store.search(query)
    override fun get(id: String): VectorRecord? = store.get(id)
    override fun delete(id: String): Boolean = store.delete(id)
    override fun deleteByFilter(filter: VectorFilter): Long = store.deleteByFilter(filter)
    override fun count(filter: VectorFilter?): Long = store.count(filter)
}

/**
 * 手机统一语义搜索与可恢复增量索引（H 组）。
 *
 * 生产构造 `SearchActions(context)` 直接使用 `phone-vectors.db` 的 M03 向量库，
 * 并通过协作者提供的 `PhoneActions.call(context, name, args)` 与
 * `VectorActions(context).embed(input)` 契约访问来源、回查和嵌入。
 * 内部构造用于白盒测试注入替身，不申请额外全局状态。
 */
class SearchActions internal constructor(private val deps: SearchDependencies) {
    constructor(context: Context) : this(defaultDependencies(context))

    private val controlLock = Any()

    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = try {
        when (name) {
            "search" -> search(args)
            "vectors" -> vectors(args)
            else -> throw IllegalArgumentException("不支持的操作：$name")
        }
    } finally {
        deps.release()
    }

    /** 后台调度组入口：规范化并校验来源列表。 */
    internal fun normalizeIndexSources(sources: List<String>): List<String> =
        parseSources(sources) ?: INDEXABLE_SOURCES

    /** 后台调度组入口：只返回当前启用的受管来源。 */
    internal fun enabledIndexSources(managed: List<String>): List<String> {
        val state = deps.stateStore.load()
        return managed.filter { state.sources[it]?.enabled != false }
    }

    internal fun setIndexSourceEnabled(source: String, enabled: Boolean) {
        val canonical = parseSources(listOf(source))?.firstOrNull()
            ?: throw IllegalArgumentException("不支持的来源：$source")
        synchronized(controlLock) {
            val state = deps.stateStore.load()
            val progress = state.sources.getOrPut(canonical) { SourceProgress() }
            progress.enabled = enabled
            deps.stateStore.save(state)
        }
    }

    internal fun rebuildIndexSource(source: String) {
        val canonical = parseSources(listOf(source))?.firstOrNull()
            ?: throw IllegalArgumentException("不支持的来源：$source")
        synchronized(controlLock) {
            val state = deps.stateStore.load()
            val progress = state.sources.getOrPut(canonical) { SourceProgress() }
            purgeProgressEntries(progress)
            progress.initialized = false
            progress.enumerationDone = false
            progress.cursor = null
            progress.itemIndex = 0
            resetChild(progress)
            progress.scanId = (progress.scanId + 1).coerceAtLeast(1L)
            progress.failures = 0
            progress.lastError = null
            progress.lastErrorCode = null
            progress.permission = null
            progress.permissionFromSearch = false
            progress.spaceId = null
            deps.stateStore.save(state)
        }
    }

    /** 只清理指定系统来源的索引记录与扫描状态，不动其它来源或自定义集合。 */
    internal fun clearIndexSources(sources: List<String>) {
        val canonical = parseSources(sources) ?: INDEXABLE_SOURCES
        synchronized(controlLock) {
            val state = deps.stateStore.load()
            var changed = false
            for (source in canonical) {
                val progress = state.sources[source] ?: continue
                purgeProgressEntries(progress)
                val enabled = progress.enabled
                val fresh = SourceProgress(enabled = enabled)
                fresh.scope = progress.scope
                state.sources[source] = fresh
                changed = true
            }
            if (changed) deps.stateStore.save(state)
        }
    }

    internal fun indexCoverageFor(sources: List<String>): Map<String, Map<String, Any?>> {
        val state = deps.stateStore.load()
        val coverage = buildCoverage(sources, state, RunStats())
        @Suppress("UNCHECKED_CAST")
        return (coverage["sources"] as? Map<String, Map<String, Any?>>) ?: emptyMap()
    }

    internal fun syncIndexBackground(sources: List<String>, maxShards: Int): Map<String, Any?> = try {
        syncInternal(
            mapOf(
                "action" to "sync",
                "sources" to sources,
                "batch_size" to maxShards,
            ),
        )
    } finally {
        deps.release()
    }

    private fun search(args: Map<String, Any?>): Map<String, Any?> {
        val rawQuery = args["query"] ?: throw IllegalArgumentException("缺少 query")
        if (rawQuery is String && rawQuery.trim().isEmpty()) {
            throw IllegalArgumentException("query 不能为空白")
        }
        val sources = parseSources(args["sources"])
        val modalities = parseModalities(args["modalities"])
        val limit = intValue(args["limit"], "limit", DEFAULT_PAGE_LIMIT, 1, MAX_PAGE_LIMIT)
        val minScore = floatValue(firstArg(args, "min_score", "minScore"), "min_score")
        val excludeIds = parseStringList(
            firstArg(args, "exclude_ids", "excludeIds"),
            "exclude_ids",
            allowSingle = true,
        ).orEmpty()
        val fromTime = longValue(firstArg(args, "from_time", "fromTime"), "from_time")
        val toTime = longValue(firstArg(args, "to_time", "toTime"), "to_time")
        if (fromTime != null && toTime != null && fromTime > toTime) {
            throw IllegalArgumentException("from_time 不能晚于 to_time")
        }
        val offset = parseSearchCursor(args["cursor"])
        if (sources != null && rawQuery is String && deps.autoIndexLimit == 0) {
            val deniedOnly = tryPermissionDeniedPreflight(sources, args)
            if (deniedOnly != null) return deniedOnly
        }
        val queryVector = resolveQueryVector(if (rawQuery is List<*>) {
            mapOf("values" to rawQuery, "space_id" to args["space_id"])
        } else rawQuery)
        require(!queryVector.spaceId.startsWith(CUSTOM_COLLECTION_PREFIX)) { "自定义集合请使用 vectors.search" }
        require(args["space_id"] == null || args["space_id"] == queryVector.spaceId) { "向量空间不匹配" }
        val requestedSources = sources ?: ALL_SOURCES
        val state = loadState()
        val stats = RunStats()
        val autoTargets = if (sources == null) {
            INDEXABLE_SOURCES
        } else {
            sources.filter { it in INDEXABLE_SOURCES }
        }
        var autoRemaining = deps.autoIndexLimit
        if (autoRemaining > 0) {
            for (source in autoTargets) {
                if (autoRemaining <= 0) break
                val progress = state.sources.getOrPut(source) { SourceProgress() }
                if (!progress.enabled) continue
                val scope = scopeFor(source, args)
                resetIfScopeChanged(source, progress, scope, stats)
                // 只在来源从未初始化时做首次有限建库；后续由显式 vectors.sync 恢复。
                if (progress.initialized) continue
                startFresh(progress, scope)
                autoRemaining = processSource(source, progress, autoRemaining, args, state, stats)
            }
        }
        val page = executeSearch(
            queryVector = queryVector,
            sources = sources,
            modalities = modalities,
            limit = limit,
            offset = offset,
            minScore = minScore,
            excludeIds = excludeIds,
            fromTime = fromTime,
            toTime = toTime,
            state = state,
            stats = stats,
        )
        val coverage = buildCoverage(requestedSources, state, stats)
        if (page.stateChanged) deps.stateStore.save(state)
        return linkedMapOf(
            "items" to page.items,
            "next_cursor" to page.nextCursor,
            "coverage" to coverage,
        )
    }

    private fun vectors(args: Map<String, Any?>): Map<String, Any?> = syncInternal(args)

    private fun syncInternal(args: Map<String, Any?>): Map<String, Any?> {
        val action = args["action"] as? String ?: throw IllegalArgumentException("vectors 需要 action")
        if (action != "sync") throw IllegalArgumentException("不支持的 vectors action：$action")
        validateSyncCursor(args["cursor"])
        val sources = parseSources(args["sources"]) ?: INDEXABLE_SOURCES
        val from = longValue(args["from_time"], "from_time")
        val to = longValue(args["to_time"], "to_time")
        require(from == null || to == null || from <= to) { "时间范围无效" }
        parseModalities(args["modalities"])
        val batchLimit = intValue(
            firstArg(args, "batch_size", "batchSize") ?: args["limit"],
            "batch_size",
            DEFAULT_SYNC_BATCH,
            1,
            MAX_SYNC_BATCH,
        )
        // 预先校验日历范围参数，避免处理一半其它来源后才失败。
        if ("calendar" in sources) calendarRange(args)
        val state = loadState()
        val stats = RunStats()
        val scopeSuffix = listOfNotNull(from?.let { "from=$it" }, to?.let { "to=$it" },
            args["modalities"]?.let { "modalities=$it" }).joinToString(";")
        val scopes = sources.associateWith { scopeFor(it, args) + scopeSuffix }
        val allDone = sources.all { source ->
            if (source == "annotation") return@all true
            val progress = state.sources[source]
            progress != null &&
                progress.initialized &&
                progress.enumerationDone &&
                progress.scope == scopes.getValue(source)
        }
        var remaining = batchLimit
        for (source in sources) {
            if (source == "annotation") continue
            val scope = scopes.getValue(source)
            val progress = state.sources.getOrPut(source) { SourceProgress() }
            resetIfScopeChanged(source, progress, scope, stats)
            var startedFresh = false
            if (allDone) {
                startFresh(progress, scope)
                startedFresh = true
            } else if (!progress.initialized) {
                startFresh(progress, scope)
                startedFresh = true
            } else if (progress.enumerationDone) {
                // 本轮扫描已完成；等待其它来源也完成后再统一开始下一轮刷新。
                continue
            }
            val provider = deps.currentSpaceId
            if (startedFresh && provider != null) {
                val current = runCatching { provider() }.getOrNull()?.takeIf { it.isNotBlank() }
                if (current != null && progress.spaceId != null && progress.spaceId != current) {
                    applySpaceChange(state, source, progress, current, stats)
                }
            }
            val probeFirstVersioned = startedFresh &&
                provider == null &&
                deps.autoIndexLimit == 0 &&
                progress.entries.isNotEmpty()
            remaining = processSource(
                source,
                progress,
                remaining,
                args,
                state,
                stats,
                probeFirstVersioned,
            )
        }
        val coverage = buildCoverage(sources, state, stats)
        val complete = coverage["complete"] == true
        val nextCursor = if (complete) null else encodeSyncCursor(sources, state)
        deps.stateStore.save(state)
        return linkedMapOf(
            "action" to "sync",
            "sources" to sources,
            "done" to complete,
            "next_cursor" to nextCursor,
            "coverage" to coverage,
            "stats" to stats.summary(),
        )
    }

    private fun loadState(): SearchState {
        val state = deps.stateStore.load()
        val hasEntries = state.sources.values.any { progress ->
            progress.entries.values.any { it.recordIds.isNotEmpty() }
        }
        if (hasEntries) {
            val count = runCatching { deps.index.count(null) }.getOrNull()
            if (count == 0L) {
                // 向量库被外部清空后丢弃陈旧进度，允许首次 search 或 sync 重建。
                for (progress in state.sources.values) {
                    progress.entries.clear()
                    progress.initialized = false
                    progress.cursor = null
                    progress.enumerationDone = false
                    progress.scanId = 0L
                    progress.failures = 0
                    progress.lastError = null
                    progress.lastErrorCode = null
                    progress.permission = null
                    progress.permissionFromSearch = false
                    progress.spaceId = null
                    progress.itemIndex = 0
                    resetChild(progress)
                }
            }
        }
        return state
    }

    private fun purgeProgressEntries(progress: SourceProgress): Int {
        var deleted = 0
        for (entry in progress.entries.values) {
            val count = deleteEntryRecords(entry)
            deleted += count
        }
        progress.entries.clear()
        return deleted
    }

    private fun resetChild(progress: SourceProgress) {
        progress.childCursor = null
        progress.childIndex = 0
        progress.childRangeStartMs = null
    }

    private fun resetIfScopeChanged(
        source: String,
        progress: SourceProgress,
        scope: String,
        stats: RunStats,
    ) {
        if (progress.scope == scope) return
        val deleted = purgeProgressEntries(progress)
        if (deleted > 0) stats[source].removed += deleted
        progress.scope = scope
        progress.initialized = false
        progress.enumerationDone = false
        progress.cursor = null
        progress.itemIndex = 0
        resetChild(progress)
        progress.scanId = (progress.scanId + 1).coerceAtLeast(1L)
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        progress.permission = null
        progress.permissionFromSearch = false
        progress.spaceId = null
    }

    private fun startFresh(progress: SourceProgress, scope: String) {
        progress.scope = scope
        progress.cursor = null
        progress.enumerationDone = false
        progress.initialized = true
        progress.itemIndex = 0
        resetChild(progress)
        progress.scanId = (progress.scanId + 1).coerceAtLeast(1L)
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        progress.permission = null
        progress.permissionFromSearch = false
    }

    private fun applySpaceChange(
        state: SearchState,
        source: String,
        progress: SourceProgress,
        newSpace: String,
        stats: RunStats,
    ) {
        for ((otherSource, other) in state.sources.toList()) {
            val otherSpace = other.spaceId
                ?: other.entries.values.asSequence().mapNotNull { it.spaceId }.firstOrNull()
            val mismatch = otherSpace != null && otherSpace != newSpace
            if (other !== progress && !mismatch) continue
            val deleted = purgeProgressEntries(other)
            if (deleted > 0) stats[otherSource].removed += deleted
            other.cursor = null
            other.enumerationDone = false
            other.itemIndex = 0
            resetChild(other)
            other.scanId = (other.scanId + 1).coerceAtLeast(1L)
            other.failures = 0
            other.lastError = null
            other.lastErrorCode = null
            other.permission = null
            other.permissionFromSearch = false
            if (other === progress) {
                other.initialized = true
                other.spaceId = newSpace
            } else {
                other.initialized = false
                other.spaceId = null
            }
        }
        progress.initialized = true
        progress.spaceId = newSpace
    }

    private fun processSource(
        source: String,
        progress: SourceProgress,
        budget: Int,
        args: Map<String, Any?>,
        state: SearchState,
        stats: RunStats,
        probeFirstVersioned: Boolean = false,
    ): Int {
        // 新一轮调用继续/重试时先清掉上一轮遗留的瞬时错误；枚举或嵌入失败会在本轮重新记录。
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        if (progress.permission != null) {
            progress.permission = null
            progress.permissionFromSearch = false
        }
        var remaining = budget
        var emptyPages = 0
        var probePending = probeFirstVersioned
        var probeCandidate: IndexUnit? = null
        scan@ while (!progress.enumerationDone) {
            val page = try {
                fetchSourcePage(source, progress.cursor, PAGE_REQUEST_CAP, args)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                deps.stateStore.save(state)
                return remaining
            }
            page.permission?.let {
                progress.permission = it.lowercase(Locale.ROOT)
                progress.permissionFromSearch = false
            }
            val pageItems = page.items
            if (pageItems.isEmpty()) {
                val next = page.nextCursor
                if (next == null) {
                    if (probePending && probeCandidate != null && remaining > 0) {
                        val probeShard = processUnitShard(
                            source, probeCandidate, progress, state, stats, forceProbe = true,
                        )
                        if (probeShard.consumed > 0) remaining -= probeShard.consumed
                        probePending = false
                        probeCandidate = null
                        if (probeShard.restartedScan) {
                            progress.cursor = null
                            progress.itemIndex = 0
                            resetChild(progress)
                            deps.stateStore.save(state)
                            if (remaining > 0) continue@scan else break@scan
                        }
                    }
                    progress.cursor = null
                    progress.itemIndex = 0
                    resetChild(progress)
                    progress.enumerationDone = true
                    finishScanCleanup(source, progress, state, stats)
                    deps.stateStore.save(state)
                    break@scan
                }
                if (next == progress.cursor || ++emptyPages > 100) {
                    recordFailure(
                        progress,
                        IllegalArgumentException("来源游标没有前进"),
                        stats,
                        source,
                    )
                    deps.stateStore.save(state)
                    return remaining
                }
                progress.cursor = next
                progress.itemIndex = 0
                resetChild(progress)
                deps.stateStore.save(state)
                continue@scan
            }
            if (progress.itemIndex >= pageItems.size) {
                progress.cursor = page.nextCursor
                progress.itemIndex = 0
                resetChild(progress)
                if (page.nextCursor == null) {
                    progress.enumerationDone = true
                    finishScanCleanup(source, progress, state, stats)
                }
                deps.stateStore.save(state)
                if (progress.enumerationDone) break@scan
                continue@scan
            }
            var restartScan = false
            itemLoop@ while (progress.itemIndex < pageItems.size) {
                val beforeIndex = progress.itemIndex
                val item = pageItems[progress.itemIndex]
                stats[source].consumed++
                val outcome = processItemIncremental(
                    source,
                    item,
                    progress,
                    args,
                    state,
                    stats,
                    remaining,
                    probePending,
                )
                if (outcome.probeAttempted) probePending = false
                if (outcome.probeCandidate != null && probeCandidate == null) {
                    probeCandidate = outcome.probeCandidate
                }
                if (outcome.consumed > 0) {
                    remaining -= outcome.consumed
                    probePending = false
                    probeCandidate = null
                }
                if (outcome.stopSource) break@itemLoop
                if (outcome.restartedScan) {
                    restartScan = true
                    break@itemLoop
                }
                if (remaining <= 0) {
                    if (outcome.consumed > 0 || progress.itemIndex == beforeIndex) {
                        break@itemLoop
                    }
                }
            }
            if (restartScan) {
                if (remaining <= 0) break@scan
                continue@scan
            }
            if (progress.itemIndex >= pageItems.size) {
                progress.cursor = page.nextCursor
                progress.itemIndex = 0
                resetChild(progress)
                if (page.nextCursor == null) {
                    if (probePending && probeCandidate != null && remaining > 0) {
                        val probeShard = processUnitShard(
                            source, probeCandidate, progress, state, stats, forceProbe = true,
                        )
                        if (probeShard.consumed > 0) remaining -= probeShard.consumed
                        probePending = false
                        probeCandidate = null
                        if (probeShard.restartedScan) {
                            progress.cursor = null
                            progress.itemIndex = 0
                            resetChild(progress)
                            deps.stateStore.save(state)
                            if (remaining > 0) continue@scan else break@scan
                        }
                    }
                    progress.enumerationDone = true
                    finishScanCleanup(source, progress, state, stats)
                }
                deps.stateStore.save(state)
                if (progress.enumerationDone) break@scan
            } else {
                break@scan
            }
        }
        deps.stateStore.save(state)
        return remaining
    }

    private fun processItemIncremental(
        source: String,
        item: Map<String, Any?>,
        progress: SourceProgress,
        args: Map<String, Any?>,
        state: SearchState,
        stats: RunStats,
        budget: Int,
        probePending: Boolean,
    ): ItemOutcome {
        if (isItemFilteredOut(source, item, args)) {
            stats[source].skipped++
            progress.itemIndex += 1
            resetChild(progress)
            deps.stateStore.save(state)
            return ItemOutcome(0, false, false)
        }
        if (source != "video" && source != "audio") {
            if (budget <= 0) return ItemOutcome(0, false, false)
            val unit = try {
                simpleUnitFor(source, item)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                progress.itemIndex += 1
                resetChild(progress)
                deps.stateStore.save(state)
                return ItemOutcome(0, false, false)
            }
            val shard = processUnitShard(source, unit, progress, state, stats, forceProbe = false)
            if (shard.restartedScan) {
                progress.cursor = null
                progress.itemIndex = 0
                resetChild(progress)
                deps.stateStore.save(state)
                return ItemOutcome(shard.consumed, true, shard.probeAttempted)
            }
            progress.itemIndex += 1
            resetChild(progress)
            deps.stateStore.save(state)
            return ItemOutcome(
                shard.consumed,
                false,
                shard.probeAttempted,
                shard.probeCandidate,
            )
        }

        var consumed = 0
        var probeUsed = false
        var candidate: IndexUnit? = null
        var remaining = budget
        var emptyPages = 0
        while (true) {
            if (source == "audio") {
                val duration = itemLong(item, "duration_ms", "durationMs")?.takeIf { it > 0L }
                if (duration != null && (progress.childRangeStartMs ?: 0L) >= duration) {
                    progress.itemIndex += 1
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, false, probeUsed, candidate)
                }
            }
            val child = try {
                fetchChildPage(source, item, progress, args)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                deps.stateStore.save(state)
                if (source == "audio") {
                    return ItemOutcome(consumed, false, probeUsed, candidate, stopSource = true)
                }
                progress.itemIndex += 1
                resetChild(progress)
                deps.stateStore.save(state)
                return ItemOutcome(consumed, false, probeUsed, candidate)
            }
            child.permission?.let {
                progress.permission = it.lowercase(Locale.ROOT)
                progress.permissionFromSearch = false
            }
            val units = try {
                buildChildUnits(source, item, child.items)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                deps.stateStore.save(state)
                if (source == "audio") {
                    return ItemOutcome(consumed, false, probeUsed, candidate, stopSource = true)
                }
                progress.itemIndex += 1
                resetChild(progress)
                deps.stateStore.save(state)
                return ItemOutcome(consumed, false, probeUsed, candidate)
            }
            if (units.isEmpty()) {
                val next = child.nextCursor
                if (next == null) {
                    progress.itemIndex += 1
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, false, probeUsed, candidate)
                }
                if (next == progress.childCursor || ++emptyPages > 100) {
                    recordFailure(
                        progress,
                        IllegalArgumentException("子来源游标没有前进"),
                        stats,
                        source,
                    )
                    progress.itemIndex += 1
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, false, probeUsed, candidate)
                }
                progress.childCursor = next
                progress.childIndex = 0
                deps.stateStore.save(state)
                continue
            }
            if (progress.childIndex >= units.size) {
                val next = child.nextCursor
                if (next == null) {
                    progress.itemIndex += 1
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, false, probeUsed, candidate)
                }
                if (next == progress.childCursor || ++emptyPages > 100) {
                    recordFailure(
                        progress,
                        IllegalArgumentException("子来源游标没有前进"),
                        stats,
                        source,
                    )
                    progress.itemIndex += 1
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, false, probeUsed, candidate)
                }
                progress.childCursor = next
                progress.childIndex = 0
                deps.stateStore.save(state)
                continue
            }
            var pageDone = false
            var itemDone = false
            while (progress.childIndex < units.size && remaining > 0) {
                val unit = units[progress.childIndex]
                val shard = processUnitShard(
                    source,
                    unit,
                    progress,
                    state,
                    stats,
                    forceProbe = false,
                )
                if (shard.probeAttempted) probeUsed = true
                if (shard.probeCandidate != null && candidate == null) {
                    candidate = shard.probeCandidate
                }
                consumed += shard.consumed
                remaining -= shard.consumed
                if (shard.consumed > 0) candidate = null
                if (shard.restartedScan) {
                    progress.cursor = null
                    progress.itemIndex = 0
                    resetChild(progress)
                    deps.stateStore.save(state)
                    return ItemOutcome(consumed, true, probeUsed)
                }
                if (progress.childIndex + 1 < units.size) {
                    progress.childIndex += 1
                } else {
                    val next = child.nextCursor
                    if (next != null) {
                        progress.childCursor = next
                        progress.childIndex = 0
                        pageDone = true
                    } else if (source == "audio" && (itemLong(item, "duration_ms", "durationMs") ?: 0L) > 0L) {
                        val duration = itemLong(item, "duration_ms", "durationMs")!!
                        val rangeStart = progress.childRangeStartMs ?: 0L
                        val rangeEnd = minOf(rangeStart + MAX_AUDIO_RANGE_MS, duration)
                        if (rangeEnd < duration) {
                            progress.childRangeStartMs = rangeEnd
                            progress.childCursor = null
                            progress.childIndex = 0
                            pageDone = true
                        } else {
                            progress.itemIndex += 1
                            resetChild(progress)
                            itemDone = true
                        }
                    } else {
                        progress.itemIndex += 1
                        resetChild(progress)
                        itemDone = true
                    }
                }
                deps.stateStore.save(state)
                if (itemDone) return ItemOutcome(consumed, false, probeUsed, candidate)
                if (pageDone) break
            }
            if (itemDone) return ItemOutcome(consumed, false, probeUsed, candidate)
            if (remaining <= 0) return ItemOutcome(consumed, false, probeUsed, candidate)
        }
    }

    private fun isItemFilteredOut(
        source: String,
        item: Map<String, Any?>,
        args: Map<String, Any?>,
    ): Boolean {
        if (args["action"] != "sync") return false
        val from = longValue(args["from_time"], "from_time")
        val to = longValue(args["to_time"], "to_time")
        val time = extractSourceTime(item)
        val modalities = parseModalities(args["modalities"])
        val modality = when (source) {
            "image", "video" -> "image"
            "audio" -> "audio"
            else -> "text"
        }
        return (from != null && (time == null || time < from)) ||
            (to != null && (time == null || time >= to)) ||
            (modalities != null && modality !in modalities && !(source == "video" && "video" in modalities))
    }

    private fun processUnitShard(
        source: String,
        unit: IndexUnit,
        progress: SourceProgress,
        state: SearchState,
        stats: RunStats,
        forceProbe: Boolean,
    ): ShardOutcome {
        val sourceStats = stats[source]
        val existing = progress.entries[unit.key]
        val versionMatches = existing != null && existing.version == unit.version
        val fingerprintMatches = existing != null && (
            existing.fingerprint == unit.fingerprint ||
                (existing.fingerprint == null && unit.version != null)
            )
        val same = existing != null &&
            existing.kind == unit.kind &&
            existing.ref == unit.ref &&
            versionMatches &&
            fingerprintMatches

        if (same && forceProbe && unit.version != null && progress.spaceId != null && existing != null) {
            sourceStats.embedded++
            val rawRecord = try {
                deps.embed(unit.input)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                return ShardOutcome(1, false, true)
            }
            val newSpace = rawRecord.spaceId
            if (newSpace.isNotBlank() && progress.spaceId != null && progress.spaceId != newSpace) {
                applySpaceChange(state, source, progress, newSpace, stats)
                try {
                    commitUnitRecord(source, unit, rawRecord, progress, stats, replaced = false)
                } catch (e: Exception) {
                    recordFailure(progress, e, stats, source)
                }
                return ShardOutcome(1, true, true)
            }
            existing.scanId = progress.scanId
            existing.updatedAt = deps.clock()
            sourceStats.skipped++
            return ShardOutcome(1, false, true)
        }
        if (same && existing != null) {
            existing.scanId = progress.scanId
            existing.updatedAt = deps.clock()
            sourceStats.skipped++
            val candidate = if (!forceProbe && unit.version != null && progress.spaceId != null) unit else null
            return ShardOutcome(0, false, false, candidate)
        }
        if (unit.textual && unit.input == null) {
            if (existing != null) {
                val deleted = deleteEntryRecords(existing)
                progress.entries.remove(unit.key)
                if (deleted > 0) sourceStats.removed += deleted
            }
            progress.entries[unit.key] = IndexedEntry(
                kind = unit.kind,
                ref = unit.ref,
                version = unit.version,
                recordIds = mutableListOf(),
                scanId = progress.scanId,
                updatedAt = deps.clock(),
                fingerprint = unit.fingerprint,
                spaceId = progress.spaceId,
            )
            sourceStats.skipped++
            return ShardOutcome(0, false, false)
        }
        sourceStats.embedded++
        val rawRecord = try {
            deps.embed(unit.input)
        } catch (e: Exception) {
            recordFailure(progress, e, stats, source)
            return ShardOutcome(1, false, true)
        }
        var spaceChanged = false
        if (rawRecord.spaceId.isNotBlank()) {
            if (progress.spaceId == null) {
                progress.spaceId = rawRecord.spaceId
            } else if (progress.spaceId != rawRecord.spaceId) {
                applySpaceChange(state, source, progress, rawRecord.spaceId, stats)
                spaceChanged = true
            }
        }
        var replaced = false
        val currentExisting = progress.entries[unit.key]
        if (!spaceChanged && currentExisting != null) {
            replaced = true
            val deleted = deleteEntryRecords(currentExisting)
            progress.entries.remove(unit.key)
            if (deleted > 0) sourceStats.removed += deleted
        }
        try {
            commitUnitRecord(source, unit, rawRecord, progress, stats, replaced)
        } catch (e: Exception) {
            recordFailure(progress, e, stats, source)
            return ShardOutcome(1, spaceChanged, true)
        }
        return ShardOutcome(1, spaceChanged, true)
    }

    private fun commitUnitRecord(
        source: String,
        unit: IndexUnit,
        rawRecord: VectorRecord,
        progress: SourceProgress,
        stats: RunStats,
        replaced: Boolean,
    ) {
        val modality = rawRecord.modality.trim().takeIf { it.isNotEmpty() } ?: unit.defaultModality
        val startMs = unit.startMs ?: rawRecord.startMs
        val endMs = unit.endMs ?: rawRecord.endMs
        if (startMs != null && endMs != null && endMs < startMs) {
            throw IllegalArgumentException("片段结束时间不能早于开始时间")
        }
        val sourceTime = unit.sourceTime ?: rawRecord.sourceTime
        val now = deps.clock()
        val recordId = buildRecordId(
            source = source,
            unitKey = unit.key,
            modality = modality,
            startMs = startMs,
            endMs = endMs,
            spaceId = rawRecord.spaceId,
        )
        val record = rawRecord.copy(
            id = recordId,
            sourceType = source,
            sourceId = unit.ref,
            modality = modality,
            startMs = startMs,
            endMs = endMs,
            sourceTime = sourceTime,
            sourceVersion = unit.version ?: rawRecord.sourceVersion,
            createdAt = rawRecord.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now,
        )
        deps.index.upsertBatch(listOf(record))
        progress.entries[unit.key] = IndexedEntry(
            kind = unit.kind,
            ref = unit.ref,
            version = unit.version,
            recordIds = mutableListOf(recordId),
            scanId = progress.scanId,
            updatedAt = now,
            fingerprint = unit.fingerprint,
            spaceId = rawRecord.spaceId,
        )
        if (replaced) stats[source].updated++ else stats[source].indexed++
    }

    private fun finishScanCleanup(
        source: String,
        progress: SourceProgress,
        state: SearchState,
        stats: RunStats,
    ) {
        val currentScan = progress.scanId
        val unseenKeys = progress.entries.entries
            .filter { it.value.scanId != currentScan }
            .map { it.key }
        for (key in unseenKeys) {
            val entry = progress.entries[key] ?: continue
            val resolved = try {
                resolveResource(entry.kind, entry.ref, entry.version)
            } catch (e: Exception) {
                val code = extractErrorCode(e)
                if (deps.isConfirmedInvalid(e)) {
                    val deleted = deleteEntryRecords(entry)
                    progress.entries.remove(key)
                    if (deleted > 0) stats[source].removed += deleted
                } else {
                    if (code != null && isPermissionCode(code)) {
                        progress.permission = "partial"
                        progress.permissionFromSearch = false
                    }
                    stats[source].skipped++
                }
                continue
            }
            val resolvedVersion = resolved["version"] as? String
            if (entry.version != null &&
                resolvedVersion != null &&
                entry.version != resolvedVersion
            ) {
                val deleted = deleteEntryRecords(entry)
                progress.entries.remove(key)
                if (deleted > 0) stats[source].removed += deleted
            } else {
                entry.scanId = currentScan
                entry.updatedAt = deps.clock()
            }
        }
        deps.stateStore.save(state)
    }

    private fun deleteEntryRecords(entry: IndexedEntry): Int {
        var deleted = 0
        for (id in entry.recordIds) {
            if (deps.index.delete(id)) deleted++
        }
        entry.recordIds.clear()
        return deleted
    }

    private fun fetchSourcePage(
        source: String,
        cursor: String?,
        limit: Int,
        args: Map<String, Any?>,
    ): SourcePage {
        val callArgs = linkedMapOf<String, Any?>("action" to "list", "limit" to limit)
        if (cursor != null) callArgs["cursor"] = cursor
        val result: Map<String, Any?> = when (source) {
            "image" -> {
                callArgs["types"] = listOf("image")
                deps.phoneCall("media", callArgs)
            }

            "video" -> {
                callArgs["types"] = listOf("video")
                deps.phoneCall("media", callArgs)
            }

            "audio" -> {
                if (deps.standaloneAudio != null) {
                    return fetchCompositeAudioPage(cursor, limit, args)
                }
                callArgs["types"] = listOf("video")
                deps.phoneCall("media", callArgs)
            }

            "contact" -> deps.phoneCall("contacts", callArgs)
            "notification" -> deps.phoneCall("notifications", callArgs)
            "calendar" -> {
                val (startDate, endDate) = calendarRange(args)
                val eventArgs = linkedMapOf<String, Any?>(
                    "action" to "events",
                    "start_date" to startDate,
                    "end_date" to endDate,
                    "limit" to limit,
                )
                if (cursor != null) eventArgs["cursor"] = cursor
                deps.phoneCall("calendar_list", eventArgs)
            }

            else -> throw IllegalArgumentException("不支持的索引来源：$source")
        }
        val preferred = when (source) {
            "calendar" -> listOf("items", "events")
            "notification" -> listOf("items", "notifications")
            "contact" -> listOf("items", "contacts")
            else -> listOf("items")
        }
        val items = extractItems(result, preferred)
        val nextCursor = nextCursorOf(result)
        val permission = (result["permission"] ?: result["access"] ?: result["access_status"])
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        return SourcePage(items, nextCursor, permission)
    }

    private fun fetchVideoAudioPage(cursor: String?, limit: Int, args: Map<String, Any?>): SourcePage {
        val callArgs = linkedMapOf<String, Any?>(
            "action" to "list",
            "limit" to limit,
            "types" to listOf("video"),
        )
        if (cursor != null) callArgs["cursor"] = cursor
        val result = deps.phoneCall("media", callArgs)
        val items = extractItems(result, listOf("items"))
        val nextCursor = nextCursorOf(result)
        val permission = (result["permission"] ?: result["access"] ?: result["access_status"])
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        return SourcePage(items, nextCursor, permission)
    }

    private fun fetchCompositeAudioPage(
        cursor: String?,
        limit: Int,
        args: Map<String, Any?>,
    ): SourcePage {
        val state = decodeAudioCompositeCursor(cursor)
        var videoCursor = state.videoCursor
        var videoDone = state.videoDone
        var standaloneCursor = state.standaloneCursor
        var standaloneDone = state.standaloneDone
        var accessible = state.accessible
        val items = ArrayList<Map<String, Any?>>()
        var permission: String? = null
        var permissionError: Exception? = null
        if (!videoDone) {
            try {
                val page = fetchVideoAudioPage(videoCursor, limit, args)
                items += page.items
                accessible = true
                page.permission?.let { permission = it }
                videoCursor = page.nextCursor
                if (videoCursor == null) videoDone = true
            } catch (e: Exception) {
                if (isPermissionError(e)) {
                    videoDone = true
                    videoCursor = null
                    permissionError = e
                } else {
                    throw e
                }
            }
        }
        if (!standaloneDone) {
            try {
                val page = deps.standaloneAudio!!.listPage(standaloneCursor, limit)
                items += page.items
                accessible = true
                standaloneCursor = page.nextCursor
                if (standaloneCursor == null) standaloneDone = true
            } catch (e: Exception) {
                if (isPermissionError(e)) {
                    standaloneDone = true
                    standaloneCursor = null
                    permissionError = e
                } else {
                    throw e
                }
            }
        }
        if (!accessible && videoDone && standaloneDone && permissionError != null) {
            throw permissionError
        }
        val next = if (videoDone && standaloneDone) {
            null
        } else {
            encodeAudioCompositeCursor(
                AudioCompositeCursor(
                    videoCursor = if (videoDone) null else videoCursor,
                    videoDone = videoDone,
                    standaloneCursor = if (standaloneDone) null else standaloneCursor,
                    standaloneDone = standaloneDone,
                    accessible = accessible,
                ),
            )
        }
        return SourcePage(items, next, permission)
    }

    private fun encodeAudioCompositeCursor(state: AudioCompositeCursor): String {
        val payload = linkedMapOf<String, Any?>(
            "v" to 1,
            "vc" to state.videoCursor,
            "vd" to state.videoDone,
            "sc" to state.standaloneCursor,
            "sd" to state.standaloneDone,
            "ok" to state.accessible,
        )
        val bytes = Json.write(payload).toByteArray(Charsets.UTF_8)
        return "audio2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun decodeAudioCompositeCursor(cursor: String?): AudioCompositeCursor {
        if (cursor == null) return AudioCompositeCursor()
        if (!cursor.startsWith("audio2:")) throw IllegalArgumentException("无效的音频游标")
        val payload = cursor.removePrefix("audio2:")
        val bytes = try {
            Base64.getUrlDecoder().decode(payload)
        } catch (_: Exception) {
            throw IllegalArgumentException("无效的音频游标")
        }
        val decoded = try {
            Json.parse(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IllegalArgumentException("无效的音频游标")
        }
        val map = decoded as? Map<*, *> ?: throw IllegalArgumentException("无效的音频游标")
        if ((map["v"] as? Number)?.toInt() != 1) throw IllegalArgumentException("无效的音频游标")
        return AudioCompositeCursor(
            videoCursor = map["vc"] as? String,
            videoDone = map["vd"] as? Boolean ?: false,
            standaloneCursor = map["sc"] as? String,
            standaloneDone = map["sd"] as? Boolean ?: false,
            accessible = map["ok"] as? Boolean ?: false,
        )
    }

    private fun isPermissionError(error: Throwable): Boolean {
        if (error is SecurityException || error is MediaPermissionDeniedException) return true
        val code = extractErrorCode(error) ?: return false
        return isPermissionCode(code)
    }

    private fun simpleUnitFor(source: String, item: Map<String, Any?>): IndexUnit {
        val itemKind = firstNonBlank(item, "kind")
        val itemRef = when (source) {
            "image" -> firstNonBlank(item, "ref", "source_id", "sourceId", "id")
            "contact" -> firstNonBlank(
                item, "ref", "source_id", "sourceId", "lookup_key", "lookupKey", "id",
            )

            "notification" -> firstNonBlank(
                item, "ref", "source_id", "sourceId", "record_id", "recordId", "id",
            )

            "calendar" -> firstNonBlank(
                item, "ref", "source_id", "sourceId", "instance_ref", "event_ref",
                "event_id", "eventId", "id",
            )

            else -> firstNonBlank(item, "ref", "source_id", "sourceId", "id")
        } ?: throw IllegalArgumentException("来源条目缺少引用 ref")
        val version = firstNonBlank(item, "version", "source_version", "sourceVersion")
        val kind = itemKind ?: inferResourceKind(source, itemRef)
        val sourceTime = extractSourceTime(item)
        val fingerprint = contentFingerprint(mapOf("item" to item))
        return when (source) {
            "image" -> IndexUnit(
                key = itemRef,
                kind = kind,
                ref = itemRef,
                version = version,
                defaultModality = "image",
                sourceTime = sourceTime,
                startMs = itemLong(item, "start_ms", "startMs"),
                endMs = itemLong(item, "end_ms", "endMs"),
                input = resourceInput(kind, itemRef, version),
                fingerprint = fingerprint,
            )

            "contact", "calendar", "notification" -> {
                val text = extractText(source, item)
                IndexUnit(
                    key = itemRef,
                    kind = kind,
                    ref = itemRef,
                    version = version,
                    defaultModality = "text",
                    sourceTime = sourceTime,
                    startMs = null,
                    endMs = null,
                    input = text.takeIf { it.isNotBlank() },
                    textual = true,
                    fingerprint = fingerprint,
                )
            }

            else -> throw IllegalArgumentException("不支持的索引来源：$source")
        }
    }

    private fun fetchChildPage(
        source: String,
        item: Map<String, Any?>,
        progress: SourceProgress,
        args: Map<String, Any?>,
    ): SourcePage {
        val itemKind = firstNonBlank(item, "kind")
        val itemRef = firstNonBlank(item, "ref", "source_id", "sourceId", "id")
            ?: throw IllegalArgumentException("来源条目缺少引用 ref")
        val version = firstNonBlank(item, "version", "source_version", "sourceVersion")
        val kind = itemKind ?: inferResourceKind(source, itemRef)
        val result: Map<String, Any?> = when (source) {
            "video" -> {
                val callArgs = linkedMapOf<String, Any?>(
                    "action" to "frames",
                    "resource" to resourceInput(kind, itemRef, version),
                    "interval_ms" to (
                        itemLong(args, "interval_ms", "intervalMs")?.coerceAtLeast(1L) ?: 1_000L
                        ),
                    "limit" to (
                        itemLong(args, "frames_limit", "framesLimit")?.toInt()?.coerceAtLeast(1) ?: 4
                        ),
                )
                progress.childCursor?.let { callArgs["cursor"] = it }
                deps.phoneCall("video", callArgs)
            }

            "audio" -> {
                val callArgs = linkedMapOf<String, Any?>(
                    "action" to "segments",
                    "resource" to resourceInput(kind, itemRef, version),
                    "duration_ms" to (itemLong(args, "duration_ms", "durationMs")
                        ?.coerceAtLeast(1L) ?: 30_000L),
                    "limit" to (itemLong(args, "segments_limit", "segmentsLimit")
                        ?.toInt()?.coerceAtLeast(1) ?: 4),
                )
                callArgs["chunk_duration_ms"] = callArgs["duration_ms"]
                val rangeStart = (progress.childRangeStartMs ?: 0L).coerceAtLeast(0L)
                callArgs["start_ms"] = rangeStart
                val duration = itemLong(item, "duration_ms", "durationMs")?.takeIf { it > 0L }
                if (duration != null) {
                    callArgs["end_ms"] = minOf(rangeStart + MAX_AUDIO_RANGE_MS, duration)
                }
                progress.childCursor?.let { callArgs["cursor"] = it }
                deps.phoneCall("audio", callArgs)
            }

            else -> throw IllegalArgumentException("不支持的索引来源：$source")
        }
        val preferred = if (source == "video") listOf("items", "frames") else listOf("items", "segments")
        val items = extractItems(result, preferred)
        val nextCursor = nextCursorOf(result)
        val permission = (result["permission"] ?: result["access"] ?: result["access_status"])
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        return SourcePage(items, nextCursor, permission)
    }

    private fun buildChildUnits(
        source: String,
        item: Map<String, Any?>,
        children: List<Map<String, Any?>>,
    ): List<IndexUnit> {
        val itemKind = firstNonBlank(item, "kind")
        val itemRef = firstNonBlank(item, "ref", "source_id", "sourceId", "id")
            ?: throw IllegalArgumentException("来源条目缺少引用 ref")
        val itemVersion = firstNonBlank(item, "version", "source_version", "sourceVersion")
        val sourceTime = extractSourceTime(item)
        val parentFingerprint = contentFingerprint(mapOf("item" to item))
        return when (source) {
            "video" -> children.mapIndexed { index, frame ->
                val frameKind = firstNonBlank(frame, "kind") ?: "image"
                val frameRef = firstNonBlank(frame, "ref", "source_id", "sourceId", "id")
                    ?: itemRef
                val frameVersion = firstNonBlank(
                    frame, "version", "source_version", "sourceVersion",
                ) ?: itemVersion
                val timestamp = itemLong(
                    frame, "timestamp_ms", "timestampMs", "position_ms", "positionMs",
                    "start_ms", "startMs",
                )
                val startMs = timestamp ?: itemLong(frame, "start_ms", "startMs")
                val endMs = itemLong(frame, "end_ms", "endMs")
                val frameSourceTime = extractSourceTime(frame) ?: sourceTime
                IndexUnit(
                    key = "frame:$frameRef@${startMs ?: "na"}#$index",
                    kind = frameKind,
                    ref = frameRef,
                    version = frameVersion,
                    defaultModality = if (frameKind == "audio") "audio" else "image",
                    sourceTime = frameSourceTime,
                    startMs = startMs,
                    endMs = endMs,
                    input = resourceInput(frameKind, frameRef, frameVersion),
                    fingerprint = contentFingerprint(
                        mapOf("parent" to parentFingerprint, "unit" to frame, "start" to startMs, "end" to endMs),
                    ),
                )
            }

            "audio" -> children.mapIndexed { index, segment ->
                val segmentKind = firstNonBlank(segment, "kind") ?: "audio"
                val segmentRef = firstNonBlank(
                    segment, "ref", "source_id", "sourceId", "id",
                ) ?: itemRef
                val segmentVersion = firstNonBlank(
                    segment, "version", "source_version", "sourceVersion",
                ) ?: itemVersion
                val startMs = itemLong(segment, "start_ms", "startMs")
                val endMs = itemLong(segment, "end_ms", "endMs")
                val segmentSourceTime = extractSourceTime(segment) ?: sourceTime
                IndexUnit(
                    key = "seg:$segmentRef@${startMs ?: "na"}-${endMs ?: "na"}#$index",
                    kind = segmentKind,
                    ref = segmentRef,
                    version = segmentVersion,
                    defaultModality = "audio",
                    sourceTime = segmentSourceTime,
                    startMs = startMs,
                    endMs = endMs,
                    input = resourceInput(segmentKind, segmentRef, segmentVersion),
                    fingerprint = contentFingerprint(
                        mapOf("parent" to parentFingerprint, "unit" to segment, "start" to startMs, "end" to endMs),
                    ),
                )
            }

            else -> throw IllegalArgumentException("不支持的索引来源：$source")
        }
    }

    private fun extractText(source: String, item: Map<String, Any?>): String {
        val keys = when (source) {
            "notification" -> listOf(
                "title", "text", "big_text", "bigText", "sub_text", "subText",
                "text_lines", "textLines",
            )

            "calendar" -> listOf("title", "location", "description")
            "contact" -> listOf(
                "display_name", "displayName", "name", "company", "organization",
                "job_title", "jobTitle", "title", "notes", "emails", "phones",
            )

            else -> listOf("text", "title", "display_name", "name", "description")
        }
        val parts = LinkedHashSet<String>()
        for (key in keys) collectTextValues(item[key], parts)
        return parts.joinToString("\n")
    }

    private fun collectTextValues(value: Any?, out: MutableSet<String>) {
        when (value) {
            is String -> value.trim().takeIf { it.isNotEmpty() }?.let(out::add)
            is Iterable<*> -> value.forEach { collectTextValues(it, out) }
            is Array<*> -> value.forEach { collectTextValues(it, out) }
            is Map<*, *> -> value.values.forEach { collectTextValues(it, out) }
        }
    }

    private fun extractSourceTime(item: Map<String, Any?>): Long? {
        for (key in listOf(
            "source_time", "sourceTime", "taken_at", "takenAt", "post_time", "postTime",
            "start_time", "startTime", "begin_time", "beginTime", "begin_ms",
            "modified_at", "modifiedAt", "updated_at", "updatedAt",
        )) {
            val value = item[key] ?: continue
            val parsed = try {
                longValue(value, key)
            } catch (_: IllegalArgumentException) {
                null
            } ?: continue
            return parsed
        }
        return null
    }

    private fun tryPermissionDeniedPreflight(
        sources: List<String>,
        args: Map<String, Any?>,
    ): Map<String, Any?>? {
        val state = loadState()
        val candidates = ArrayList<Triple<String, IndexedEntry, SourceProgress>>()
        for (source in sources) {
            val progress = state.sources[source] ?: continue
            for (entry in progress.entries.values) {
                if (entry.recordIds.isNotEmpty()) candidates += Triple(source, entry, progress)
            }
        }
        if (candidates.isEmpty()) return null
        val deniedBySource = HashSet<String>()
        for ((source, entry, _) in candidates) {
            try {
                resolveResource(entry.kind, entry.ref, entry.version)
                return null
            } catch (e: Exception) {
                val code = extractErrorCode(e)
                if (code == null || !isPermissionCode(code)) return null
                deniedBySource += source
            }
        }
        for (source in deniedBySource) {
            val progress = state.sources[source] ?: continue
            progress.permission = "partial"
            progress.permissionFromSearch = true
        }
        deps.stateStore.save(state)
        val stats = RunStats()
        val coverage = buildCoverage(sources, state, stats)
        return linkedMapOf(
            "items" to emptyList<Map<String, Any?>>(),
            "next_cursor" to null,
            "coverage" to coverage,
        )
    }

    private fun executeSearch(
        queryVector: QueryVector,
        sources: List<String>?,
        modalities: List<String>?,
        limit: Int,
        offset: Int,
        minScore: Float?,
        excludeIds: List<String>,
        fromTime: Long?,
        toTime: Long?,
        state: SearchState,
        stats: RunStats,
    ): SearchPage {
        val filter = VectorFilter(
            sourceTypes = sources,
            modalities = modalities,
            fromTime = fromTime,
            toTime = toTime,
        )
        val excludeSet = excludeIds.toHashSet()
        val target = offset + limit + 1
        val accepted = ArrayList<Map<String, Any?>>()
        val processedIds = HashSet<String>()
        val invalidHits = mutableListOf<VectorHit>()
        val permissionDeniedSources = HashSet<String>()
        var stateChanged = false
        val entryByRecordId = HashMap<String, IndexedEntry>()
        for (progress in state.sources.values) {
            for (entry in progress.entries.values) {
                for (id in entry.recordIds) entryByRecordId[id] = entry
            }
        }
        var searchTopK = target.coerceAtLeast(1)
        while (true) {
            val query = VectorQuery(
                vector = queryVector.vector,
                spaceId = queryVector.spaceId,
                topK = searchTopK,
                minScore = minScore,
                excludeIds = excludeIds,
                filter = filter,
            )
            val hits = deps.index.search(query)
            for (hit in hits) {
                if (accepted.size >= target) break
                if (!processedIds.add(hit.id)) continue
                val entry = entryByRecordId[hit.id]
                val ref = hit.sourceId.takeIf { it.isNotBlank() } ?: entry?.ref ?: continue
                if (hit.id in excludeSet || ref in excludeSet || (entry?.ref != null && entry.ref in excludeSet)) {
                    stats[hit.sourceType].skipped++
                    continue
                }
                val kind = entry?.kind ?: sourceKind(hit.sourceType, ref)
                val version = hit.sourceVersion ?: entry?.version
                val resolved = try {
                    resolveResource(kind, ref, version)
                } catch (e: Exception) {
                    if (deps.isConfirmedInvalid(e)) {
                        invalidHits.add(hit)
                    } else {
                        val code = extractErrorCode(e)
                        if (code != null && isPermissionCode(code)) {
                            permissionDeniedSources += hit.sourceType
                            state.sources[hit.sourceType]?.let { progress ->
                                if (progress.permission != "partial" || !progress.permissionFromSearch) {
                                    progress.permission = "partial"
                                    progress.permissionFromSearch = true
                                    stateChanged = true
                                }
                            }
                        }
                    }
                    stats[hit.sourceType].skipped++
                    continue
                }
                val resolvedVersion = resolved["version"] as? String
                if (version != null && resolvedVersion != null && version != resolvedVersion) {
                    invalidHits.add(hit)
                    stats[hit.sourceType].skipped++
                    continue
                }
                val item = LinkedHashMap<String, Any?>()
                item.putAll(resolved)
                if (item["kind"] == null) item["kind"] = kind
                if (item["ref"] == null) item["ref"] = ref
                if (!item.containsKey("version") && version != null) item["version"] = version
                item["score"] = hit.score
                item["match_modality"] = hit.modality
                hit.sourceTime?.let { item["source_time"] = it }
                hit.startMs?.let { item["start_ms"] = it }
                hit.endMs?.let { item["end_ms"] = it }
                accepted.add(item)
            }
            if (accepted.size >= target) break
            if (hits.size < searchTopK) break
            val step = maxOf(limit, 1)
            if (searchTopK > Int.MAX_VALUE - step) break
            searchTopK = (searchTopK.toLong() * 2).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        for (hit in invalidHits) {
            if (deps.index.delete(hit.id)) stats[hit.sourceType].removed++
            val progress = state.sources[hit.sourceType] ?: continue
            progress.entries.entries.removeAll { hit.id in it.value.recordIds }
            progress.enumerationDone = false
            stateChanged = true
        }
        val requestedSources = sources ?: ALL_SOURCES
        for (source in requestedSources) {
            val progress = state.sources[source] ?: continue
            if (source in permissionDeniedSources) {
                if (progress.permission != "partial" || !progress.permissionFromSearch) {
                    progress.permission = "partial"
                    progress.permissionFromSearch = true
                    stateChanged = true
                }
            } else if (progress.permissionFromSearch) {
                progress.permission = null
                progress.permissionFromSearch = false
                stateChanged = true
            }
        }
        val pageItems = when {
            offset >= accepted.size -> emptyList()
            else -> {
                val end = minOf(accepted.size, offset + limit)
                accepted.subList(offset, end).toList()
            }
        }
        val hasMore = accepted.size > offset + limit
        val nextCursor = if (hasMore) "search:${offset + limit}" else null
        return SearchPage(pageItems, nextCursor, stateChanged)
    }

    private fun buildCoverage(
        sources: List<String>,
        state: SearchState,
        stats: RunStats,
    ): Map<String, Any?> {
        val perSource = linkedMapOf<String, Any?>()
        val errors = ArrayList<Map<String, Any?>>()
        for (source in sources) {
            val sourceStats = stats.peek(source)
            if (source == "annotation") {
                val count = runCatching {
                    deps.index.count(VectorFilter(sourceTypes = listOf("annotation")))
                }.getOrDefault(0L)
                perSource[source] = linkedMapOf<String, Any?>(
                    "status" to "complete",
                    "complete" to true,
                    "partial" to false,
                    "indexed" to count.toInt(),
                    "records" to count.toInt(),
                    "failures" to 0,
                    "done" to true,
                    "error" to null,
                    "permission" to null,
                    "indexed_now" to 0,
                    "updated" to 0,
                    "removed" to sourceStats.removed,
                    "skipped" to sourceStats.skipped,
                    "failed" to sourceStats.failed,
                )
                continue
            }
            val progress = state.sources[source]
            if (progress == null || !progress.initialized) {
                perSource[source] = linkedMapOf<String, Any?>(
                    "status" to "unindexed",
                    "complete" to false,
                    "partial" to true,
                    "indexed" to 0,
                    "records" to 0,
                    "failures" to 0,
                    "done" to false,
                    "error" to null,
                    "permission" to null,
                    "indexed_now" to 0,
                    "updated" to 0,
                    "removed" to sourceStats.removed,
                    "skipped" to sourceStats.skipped,
                    "failed" to sourceStats.failed,
                )
                continue
            }
            val errorCode = progress.lastErrorCode
            val permissionDenied = errorCode != null && isPermissionCode(errorCode) ||
                progress.permission == "denied"
            val partialPermission = progress.permission == "partial"
            val complete = progress.enumerationDone &&
                progress.failures == 0 &&
                errorCode == null &&
                !partialPermission &&
                !permissionDenied
            val status = when {
                permissionDenied -> "permission_denied"
                partialPermission -> "partial"
                errorCode != null && !progress.enumerationDone -> "error"
                !progress.enumerationDone || !complete -> "partial"
                else -> "complete"
            }
            val errorMap = progress.lastError?.let {
                linkedMapOf<String, Any?>(
                    "code" to (errorCode ?: "ERROR"),
                    "message" to it,
                )
            }
            val records = progress.entries.values.sumOf { it.recordIds.size }
            val indexed = progress.entries.values.count { it.recordIds.isNotEmpty() }
            perSource[source] = linkedMapOf<String, Any?>(
                "status" to status,
                "complete" to complete,
                "partial" to !complete,
                "indexed" to indexed,
                "records" to records,
                "failures" to progress.failures,
                "done" to progress.enumerationDone,
                "error" to errorMap,
                "permission" to progress.permission,
                "indexed_now" to (sourceStats.indexed + sourceStats.updated),
                "updated" to sourceStats.updated,
                "removed" to sourceStats.removed,
                "skipped" to sourceStats.skipped,
                "failed" to sourceStats.failed,
            )
            if (errorMap != null) {
                errors += linkedMapOf(
                    "source" to source,
                    "code" to errorMap["code"],
                    "message" to errorMap["message"],
                )
            }
        }
        val allComplete = perSource.values.all { (it as Map<*, *>)["complete"] == true }
        return linkedMapOf(
            "complete" to allComplete,
            "partial" to !allComplete,
            "sources" to perSource,
            "errors" to errors,
        )
    }

    private fun resolveQueryVector(raw: Any?): QueryVector {
        return when (raw) {
            is String -> {
                val text = raw.trim()
                if (text.isEmpty()) throw IllegalArgumentException("query 不能为空白")
                val record = deps.embed(text)
                QueryVector(requireSpaceId(record.spaceId), record.vector)
            }

            is Map<*, *> -> {
                val map = stringKeyMap(raw)
                val vectorValue = map["vector"] ?: map["values"] ?: map["embedding"]
                if (vectorValue != null) {
                    val spaceId = firstNonBlank(map, "space_id", "spaceId", "space")
                        ?: throw IllegalArgumentException("查询向量缺少 space_id")
                    val vector = toFloatArray(vectorValue)
                        ?: throw IllegalArgumentException("查询向量格式无效")
                    return QueryVector(spaceId, vector)
                }
                val kind = firstNonBlank(map, "kind")
                val ref = firstNonBlank(map, "ref", "source_id", "sourceId", "id")
                    ?: throw IllegalArgumentException("不支持的查询对象")
                val effectiveKind = kind ?: inferResourceKind("", ref)
                val version = firstNonBlank(map, "version", "source_version", "sourceVersion")
                val record = deps.embed(resourceInput(effectiveKind, ref, version))
                QueryVector(requireSpaceId(record.spaceId), record.vector)
            }

            else -> throw IllegalArgumentException("query 必须是文本、资源对象或向量对象")
        }
    }

    private fun resolveResource(kind: String, ref: String, version: String?): Map<String, Any?> {
        val resource = resourceInput(kind, ref, version)
        return deps.phoneCall(
            "resources",
            linkedMapOf("action" to "resolve", "resource" to resource),
        )
    }

    private fun calendarRange(args: Map<String, Any?>): Pair<String, String> {
        val start = firstNonBlank(args, "start_date", "startDate") ?: defaultCalendarStart()
        val end = firstNonBlank(args, "end_date", "endDate") ?: defaultCalendarEnd(start)
        return start to end
    }

    private fun defaultCalendarStart(): String =
        Instant.ofEpochMilli(deps.clock()).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    private fun defaultCalendarEnd(start: String): String = try {
        java.time.LocalDate.parse(start).plusDays(1).toString()
    } catch (_: Exception) {
        Instant.ofEpochMilli(deps.clock()).atZone(ZoneId.systemDefault()).toLocalDate()
            .plusDays(1).toString()
    }

    private fun scopeFor(source: String, args: Map<String, Any?>): String = when (source) {
        "calendar" -> {
            val range = calendarRange(args)
            "calendar:${range.first}:${range.second}"
        }

        "video" -> {
            val interval = itemLong(args, "interval_ms", "intervalMs")?.coerceAtLeast(1L) ?: 1_000L
            val frames = itemLong(args, "frames_limit", "framesLimit")?.toInt()?.coerceAtLeast(1) ?: 4
            "video:$interval:$frames"
        }

        "audio" -> {
            val duration = itemLong(args, "duration_ms", "durationMs")?.coerceAtLeast(1L) ?: 30_000L
            val segments = itemLong(args, "segments_limit", "segmentsLimit")
                ?.toInt()?.coerceAtLeast(1) ?: 4
            "audio:$duration:$segments"
        }

        else -> "all"
    }

    private fun parseSources(value: Any?): List<String>? {
        val raw = parseStringList(value, "sources", allowSingle = true) ?: return null
        val result = LinkedHashSet<String>()
        for (entry in raw) {
            val key = entry.trim().lowercase(Locale.ROOT)
            if (key == "media") {
                result.addAll(listOf("image", "video", "audio"))
                continue
            }
            val canonical = SOURCE_ALIASES[key]
                ?: throw IllegalArgumentException("不支持的来源：${entry}")
            result += canonical
        }
        return result.toList()
    }

    private fun parseModalities(value: Any?): List<String>? {
        val raw = parseStringList(value, "modalities", allowSingle = true) ?: return null
        return raw.map { entry ->
            val key = entry.trim().lowercase(Locale.ROOT)
            if (key.isEmpty()) throw IllegalArgumentException("modalities 不能包含空白值")
            MODALITY_ALIASES[key] ?: key
        }
    }

    private fun parseStringList(
        value: Any?,
        field: String,
        allowSingle: Boolean,
    ): List<String>? {
        if (value == null) return null
        val result = ArrayList<String>()
        when (value) {
            is String -> {
                if (!allowSingle) throw IllegalArgumentException("$field 必须是字符串列表")
                val trimmed = value.trim()
                if (trimmed.isEmpty()) throw IllegalArgumentException("$field 不能为空白")
                result += trimmed
            }

            is Iterable<*> -> for (entry in value) {
                val text = entry as? String
                    ?: throw IllegalArgumentException("$field 只能包含字符串")
                if (text.isBlank()) throw IllegalArgumentException("$field 不能包含空白值")
                result += text
            }

            is Array<*> -> for (entry in value) {
                val text = entry as? String
                    ?: throw IllegalArgumentException("$field 只能包含字符串")
                if (text.isBlank()) throw IllegalArgumentException("$field 不能包含空白值")
                result += text
            }

            else -> throw IllegalArgumentException("$field 必须是字符串列表")
        }
        return result
    }

    private fun intValue(
        value: Any?,
        field: String,
        default: Int,
        min: Int,
        max: Int,
    ): Int {
        if (value == null) return default
        val number = when (value) {
            is Number -> {
                if (value is Double && !value.isFinite()) {
                    throw IllegalArgumentException("$field 必须是整数")
                }
                value.toDouble()
            }

            is String -> value.trim().toDoubleOrNull()
                ?: throw IllegalArgumentException("$field 必须是整数")

            else -> throw IllegalArgumentException("$field 必须是整数")
        }
        if (!number.isFinite() || number != Math.rint(number)) {
            throw IllegalArgumentException("$field 必须是整数")
        }
        val int = number.toLong()
        if (int < min || int > max) {
            throw IllegalArgumentException("$field 必须在 $min..$max 之间")
        }
        return int.toInt()
    }

    private fun longValue(value: Any?, field: String): Long? {
        if (value == null) return null
        return when (value) {
            is Number -> {
                if (value is Double && !value.isFinite()) {
                    throw IllegalArgumentException("$field 必须是有限数值")
                }
                if (value is Float && !value.isFinite()) {
                    throw IllegalArgumentException("$field 必须是有限数值")
                }
                value.toLong()
            }

            is String -> value.trim().toLongOrNull()
                ?: throw IllegalArgumentException("$field 必须是整数毫秒")

            else -> throw IllegalArgumentException("$field 必须是整数毫秒")
        }
    }

    private fun floatValue(value: Any?, field: String): Float? {
        if (value == null) return null
        val number = when (value) {
            is Number -> value.toFloat()
            is String -> value.trim().toFloatOrNull()
                ?: throw IllegalArgumentException("$field 必须是有限数值")

            else -> throw IllegalArgumentException("$field 必须是有限数值")
        }
        if (!number.isFinite()) throw IllegalArgumentException("$field 必须是有限数值")
        return number
    }

    private fun parseSearchCursor(value: Any?): Int {
        if (value == null) return 0
        val text = value as? String ?: throw IllegalArgumentException("cursor 必须是字符串")
        if (!text.startsWith("search:")) throw IllegalArgumentException("cursor 无效")
        val raw = text.removePrefix("search:")
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
            throw IllegalArgumentException("cursor 无效")
        }
        val offset = raw.toIntOrNull() ?: throw IllegalArgumentException("cursor 无效")
        if (offset < 0 || offset > MAX_SEARCH_OFFSET) {
            throw IllegalArgumentException("cursor 超出范围")
        }
        return offset
    }

    private fun validateSyncCursor(value: Any?) {
        if (value == null) return
        val text = value as? String ?: throw IllegalArgumentException("cursor 必须是字符串")
        if (!text.startsWith("sync:")) throw IllegalArgumentException("cursor 无效")
        val payload = text.removePrefix("sync:")
        if (payload.isEmpty()) throw IllegalArgumentException("cursor 无效")
        val bytes = try {
            Base64.getUrlDecoder().decode(payload)
        } catch (_: Exception) {
            throw IllegalArgumentException("cursor 无效")
        }
        val decoded = try {
            Json.parse(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IllegalArgumentException("cursor 无效")
        }
        val map = decoded as? Map<*, *> ?: throw IllegalArgumentException("cursor 无效")
        if ((map["v"] as? Number)?.toInt() != 1) throw IllegalArgumentException("cursor 版本不支持")
    }

    private fun encodeSyncCursor(sources: List<String>, state: SearchState): String {
        val payload = linkedMapOf<String, Any?>(
            "v" to 1,
            "sources" to sources.filter { it != "annotation" }.associateWith { source ->
                val progress = state.sources[source]
                linkedMapOf<String, Any?>(
                    "cursor" to progress?.cursor,
                    "done" to (progress?.enumerationDone == true),
                    "initialized" to (progress?.initialized == true),
                )
            },
        )
        val bytes = Json.write(payload).toByteArray(Charsets.UTF_8)
        return "sync:" + Base64.getUrlEncoder().encodeToString(bytes)
    }

    private data class QueryVector(val spaceId: String, val vector: FloatArray)

    private data class AudioCompositeCursor(
        val videoCursor: String? = null,
        val videoDone: Boolean = false,
        val standaloneCursor: String? = null,
        val standaloneDone: Boolean = false,
        val accessible: Boolean = false,
    )

    private data class SearchPage(
        val items: List<Map<String, Any?>>,
        val nextCursor: String?,
        val stateChanged: Boolean,
    )

    private data class SourcePage(
        val items: List<Map<String, Any?>>,
        val nextCursor: String?,
        val permission: String?,
    )

    private data class IndexUnit(
        val key: String,
        val kind: String,
        val ref: String,
        val version: String?,
        val defaultModality: String,
        val sourceTime: Long?,
        val startMs: Long?,
        val endMs: Long?,
        val input: Any?,
        val textual: Boolean = false,
        val fingerprint: String = "",
    )

    private data class ShardOutcome(
        val consumed: Int,
        val restartedScan: Boolean,
        val probeAttempted: Boolean,
        val probeCandidate: IndexUnit? = null,
    )

    private data class ItemOutcome(
        val consumed: Int,
        val restartedScan: Boolean,
        val probeAttempted: Boolean,
        val probeCandidate: IndexUnit? = null,
        val stopSource: Boolean = false,
    )

    private class SourceStats {
        var indexed: Int = 0
        var updated: Int = 0
        var removed: Int = 0
        var skipped: Int = 0
        var failed: Int = 0
        var consumed: Int = 0
        var embedded: Int = 0
    }

    private class RunStats {
        private val bySource = linkedMapOf<String, SourceStats>()

        operator fun get(source: String): SourceStats =
            bySource.getOrPut(source) { SourceStats() }

        fun peek(source: String): SourceStats = bySource[source] ?: SourceStats()

        fun summary(): Map<String, Any?> = linkedMapOf(
            "indexed" to bySource.values.sumOf { it.indexed },
            "updated" to bySource.values.sumOf { it.updated },
            "removed" to bySource.values.sumOf { it.removed },
            "skipped" to bySource.values.sumOf { it.skipped },
            "failed" to bySource.values.sumOf { it.failed },
            "consumed" to bySource.values.sumOf { it.consumed },
            "embedded" to bySource.values.sumOf { it.embedded },
        )
    }

    private fun recordFailure(
        progress: SourceProgress,
        error: Throwable,
        stats: RunStats,
        source: String,
    ) {
        stats[source].failed++
        progress.failures++
        progress.lastError = (error.message ?: error.javaClass.simpleName).take(200)
        val code = extractErrorCode(error)
        progress.lastErrorCode = code ?: "ERROR"
        if (code != null && isPermissionCode(code)) {
            progress.permission = "denied"
            progress.permissionFromSearch = false
        }
    }

    private fun fetchItemMap(value: Any?): Map<String, Any?>? =
        (value as? Map<*, *>)?.let(::stringKeyMap)

    private fun extractItems(
        result: Map<String, Any?>,
        preferred: List<String>,
    ): List<Map<String, Any?>> {
        val keys = (preferred + listOf("items", "events", "frames", "segments", "notifications", "contacts"))
            .distinct()
        for (key in keys) {
            if (!result.containsKey(key)) continue
            val raw = result[key]
            if (raw == null) continue
            val list = raw as? List<*> ?: throw IllegalArgumentException("$key 必须是列表")
            return list.mapNotNull(::fetchItemMap)
        }
        return emptyList()
    }

    private fun nextCursorOf(result: Map<String, Any?>): String? {
        val raw = result["next_cursor"] ?: result["nextCursor"]
        return (raw as? String)?.takeIf { it.isNotBlank() }
    }

    private fun stringKeyMap(map: Map<*, *>): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>(map.size)
        for ((key, value) in map) {
            if (key != null) result[key.toString()] = value
        }
        return result
    }

    private fun resourceInput(
        kind: String,
        ref: String,
        version: String?,
    ): Map<String, Any?> = linkedMapOf(
        "kind" to kind,
        "ref" to ref,
        "version" to version,
    )

    private fun buildRecordId(
        source: String,
        unitKey: String,
        modality: String,
        startMs: Long?,
        endMs: Long?,
        spaceId: String,
    ): String = listOf(
        source, unitKey, modality, startMs ?: "", endMs ?: "", spaceId,
    ).joinToString("|")

    private fun inferResourceKind(sourceType: String, ref: String): String {
        when (ref.substringBefore(':')) {
            "frame", "thumb", "contact-photo" -> return "image"
            "aseg" -> return "audio"
            "vseg" -> return "video"
            "event" -> return "event"
        }
        if (sourceType != "annotation" && sourceType in KNOWN_RESOURCE_KINDS) return sourceType
        val prefix = ref.substringBefore(':').takeIf { ':' in ref && it.isNotBlank() }
        if (prefix != null && prefix in KNOWN_RESOURCE_KINDS) return prefix
        return sourceType.takeIf { it.isNotBlank() } ?: "resource"
    }

    private fun itemLong(item: Map<String, Any?>, vararg keys: String): Long? {
        for (key in keys) {
            val value = item[key] ?: continue
            return longValue(value, key)
        }
        return null
    }

    private fun firstNonBlank(item: Map<String, Any?>, vararg keys: String): String? {
        for (key in keys) {
            val value = item[key] ?: continue
            val text = when (value) {
                is String -> value.trim()
                is Number -> value.toString()
                else -> null
            }
            if (!text.isNullOrEmpty()) return text
        }
        return null
    }

    private fun firstArg(args: Map<String, Any?>, vararg keys: String): Any? {
        for (key in keys) {
            if (args.containsKey(key) && args[key] != null) return args[key]
        }
        return null
    }

    private fun contentFingerprint(value: Any?): String {
        val material = StringBuilder().also { appendCanonical(it, value) }.toString()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(32)
        for (i in 0 until minOf(16, digest.size)) {
            val byte = digest[i].toInt() and 0xff
            out.append("0123456789abcdef"[byte ushr 4])
            out.append("0123456789abcdef"[byte and 0x0f])
        }
        return out.toString()
    }

    private fun appendCanonical(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Number -> {
                val d = value.toDouble()
                if (d.isFinite() && d == Math.rint(d) && kotlin.math.abs(d) < 1e15) {
                    out.append(d.toLong())
                } else {
                    out.append(value.toString())
                }
            }

            is String -> out.append(Json.write(value))
            is Map<*, *> -> {
                out.append('{')
                val entries = value.entries
                    .map { (key, entryValue) -> (key?.toString() ?: "") to entryValue }
                    .sortedBy { it.first }
                entries.forEachIndexed { index, (key, entryValue) ->
                    if (index > 0) out.append(',')
                    out.append(Json.write(key))
                    out.append(':')
                    appendCanonical(out, entryValue)
                }
                out.append('}')
            }

            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { index, entry ->
                    if (index > 0) out.append(',')
                    appendCanonical(out, entry)
                }
                out.append(']')
            }

            is Array<*> -> {
                out.append('[')
                value.forEachIndexed { index, entry ->
                    if (index > 0) out.append(',')
                    appendCanonical(out, entry)
                }
                out.append(']')
            }

            else -> out.append(Json.write(value.toString()))
        }
    }

    private fun requireSpaceId(spaceId: String): String {
        if (spaceId.isBlank()) throw IllegalArgumentException("嵌入结果缺少向量空间标识")
        return spaceId
    }
}

private fun defaultDependencies(context: Context): SearchDependencies {
    val databaseFile = context.getDatabasePath("phone-vectors.db")
    val stateFile = File(
        databaseFile.absoluteFile.parentFile ?: File("."),
        "phone-search-index.json",
    )
    val store = VectorStore(databaseFile)
    val vectorActions = VectorActions(context)
    val standaloneAudio = MediaStoreAudioSourceAdapter(context)
    val spaceProvider = {
        runCatching {
            vectorActions.call("embedding", mapOf("action" to "info"))["space_id"] as? String
        }.getOrNull()
    }
    return SearchDependencies(
        phoneCall = { name, args -> PhoneActions.call(context, name, args) },
        embed = vectorActions::embed,
        release = vectorActions::close,
        index = VectorStoreSearchIndex(store),
        stateStore = FileSearchStateStore(stateFile),
        clock = { System.currentTimeMillis() },
        currentSpaceId = spaceProvider,
        standaloneAudio = standaloneAudio,
    )
}

private fun normalizeCode(raw: String): String =
    raw.trim().uppercase(Locale.ROOT).replace('-', '_').replace(' ', '_')

private fun extractErrorCode(error: Throwable): String? = when (error) {
    is PhoneActionException -> error.code
    is VectorActionException -> error.code
    is SecurityException -> "PERMISSION_DENIED"
    is MediaPermissionDeniedException -> "PERMISSION_DENIED"
    is MediaNotFoundException -> "NOT_FOUND"
    is MediaStaleException -> "CHANGED"
    else -> null
}

private fun isPermissionCode(code: String): Boolean {
    val normalized = normalizeCode(code)
    return normalized in PERMISSION_CODES ||
        normalized.startsWith("PERMISSION_") ||
        normalized.contains("DENIED")
}

private fun defaultConfirmedInvalid(error: Throwable): Boolean {
    val code = extractErrorCode(error)?.let(::normalizeCode) ?: return false
    return code in CONFIRMED_INVALID_CODES
}

private fun toFloatArray(value: Any?): FloatArray? {
    val numbers: List<Any?> = when (value) {
        is FloatArray -> return value
        is DoubleArray -> return FloatArray(value.size) { value[it].toFloat() }
        is Array<*> -> value.toList()
        is Iterable<*> -> value.toList()
        else -> return null
    }
    val result = FloatArray(numbers.size)
    for ((index, raw) in numbers.withIndex()) {
        val number = (raw as? Number)?.toFloat() ?: return null
        if (!number.isFinite()) return null
        result[index] = number
    }
    return result
}
