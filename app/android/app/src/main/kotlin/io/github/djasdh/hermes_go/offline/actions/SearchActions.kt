package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.media.ResourceStatus
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import io.github.djasdh.hermes_go.phone.Json
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    var entries: MutableMap<String, IndexedEntry> = linkedMapOf(),
)

internal class SearchState(
    var version: Int = 1,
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
                "entries" to progress.entries.mapValues { (_, entry) ->
                    linkedMapOf<String, Any?>(
                        "kind" to entry.kind,
                        "ref" to entry.ref,
                        "version" to entry.version,
                        "record_ids" to entry.recordIds.toList(),
                        "scan_id" to entry.scanId,
                        "updated_at" to entry.updatedAt,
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

    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = when (name) {
        "search" -> search(args)
        "vectors" -> vectors(args)
        else -> throw IllegalArgumentException("不支持的操作：$name")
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
        val queryVector = resolveQueryVector(rawQuery)
        val requestedSources = sources ?: ALL_SOURCES
        val state = loadState()
        val stats = RunStats()
        try {
            val autoTargets = if (sources == null) {
                INDEXABLE_SOURCES
            } else {
                sources.filter { it in INDEXABLE_SOURCES }
            }
            var autoRemaining = deps.autoIndexLimit
            if (autoRemaining > 0) {
                for (source in autoTargets) {
                    if (autoRemaining <= 0) break
                    val scope = scopeFor(source, args)
                    val progress = state.sources.getOrPut(source) { SourceProgress() }
                    resetIfScopeChanged(progress, scope)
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
            return linkedMapOf(
                "items" to page.first,
                "next_cursor" to page.second,
                "coverage" to coverage,
            )
        } finally {
            deps.stateStore.save(state)
        }
    }

    private fun vectors(args: Map<String, Any?>): Map<String, Any?> {
        val action = args["action"] as? String ?: throw IllegalArgumentException("vectors 需要 action")
        if (action != "sync") throw IllegalArgumentException("不支持的 vectors action：$action")
        validateSyncCursor(args["cursor"])
        val sources = parseSources(args["sources"]) ?: INDEXABLE_SOURCES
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
        try {
            val scopes = sources.associateWith { scopeFor(it, args) }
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
                if (remaining <= 0) break
                val scope = scopes.getValue(source)
                val progress = state.sources.getOrPut(source) { SourceProgress() }
                resetIfScopeChanged(progress, scope)
                if (allDone) {
                    startFresh(progress, scope)
                } else if (!progress.initialized) {
                    startFresh(progress, scope)
                } else if (progress.enumerationDone) {
                    // 本轮扫描已完成；等待其它来源也完成后再统一开始下一轮刷新。
                    continue
                }
                remaining = processSource(source, progress, remaining, args, state, stats)
            }
            val coverage = buildCoverage(sources, state, stats)
            val complete = coverage["complete"] == true
            val nextCursor = if (complete) null else encodeSyncCursor(sources, state)
            return linkedMapOf(
                "action" to "sync",
                "sources" to sources,
                "done" to complete,
                "next_cursor" to nextCursor,
                "coverage" to coverage,
                "stats" to stats.summary(),
            )
        } finally {
            deps.stateStore.save(state)
        }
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
                }
            }
        }
        return state
    }

    private fun resetIfScopeChanged(progress: SourceProgress, scope: String) {
        if (progress.scope == scope) return
        progress.scope = scope
        progress.initialized = false
        progress.enumerationDone = false
        progress.cursor = null
        progress.scanId = (progress.scanId + 1).coerceAtLeast(1L)
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        progress.permission = null
    }

    private fun startFresh(progress: SourceProgress, scope: String) {
        progress.scope = scope
        progress.cursor = null
        progress.enumerationDone = false
        progress.initialized = true
        progress.scanId = (progress.scanId + 1).coerceAtLeast(1L)
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        progress.permission = null
    }

    private fun processSource(
        source: String,
        progress: SourceProgress,
        budget: Int,
        args: Map<String, Any?>,
        state: SearchState,
        stats: RunStats,
    ): Int {
        // 新一轮调用继续/重试时先清掉上一轮遗留的瞬时错误；枚举或嵌入失败会在本轮重新记录。
        progress.failures = 0
        progress.lastError = null
        progress.lastErrorCode = null
        if (progress.permission == "denied") progress.permission = null
        var remaining = budget
        var emptyPages = 0
        while (remaining > 0 && !progress.enumerationDone) {
            val requestLimit = minOf(remaining, PAGE_REQUEST_CAP).coerceAtLeast(1)
            val page = try {
                fetchSourcePage(source, progress.cursor, requestLimit, args)
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
                deps.stateStore.save(state)
                return remaining
            }
            page.permission?.let { progress.permission = it.lowercase(Locale.ROOT) }
            val pageItems = page.items
            if (pageItems.isEmpty()) {
                val next = page.nextCursor
                if (next == null) {
                    progress.cursor = null
                    progress.enumerationDone = true
                    finishScanCleanup(source, progress, state, stats)
                    deps.stateStore.save(state)
                    break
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
                deps.stateStore.save(state)
                continue
            }
            var index = 0
            while (index < pageItems.size && remaining > 0) {
                val item = pageItems[index]
                remaining--
                stats[source].consumed++
                try {
                    processItem(source, item, progress, args, state, stats)
                } catch (e: Exception) {
                    recordFailure(progress, e, stats, source)
                }
                index++
            }
            if (index >= pageItems.size) {
                progress.cursor = page.nextCursor
                if (page.nextCursor == null) {
                    progress.enumerationDone = true
                    finishScanCleanup(source, progress, state, stats)
                }
            }
            deps.stateStore.save(state)
            if (progress.enumerationDone) break
        }
        deps.stateStore.save(state)
        return remaining
    }

    private fun processItem(
        source: String,
        item: Map<String, Any?>,
        progress: SourceProgress,
        args: Map<String, Any?>,
        state: SearchState,
        stats: RunStats,
    ) {
        val units = try {
            unitsFor(source, item, args)
        } catch (e: Exception) {
            recordFailure(progress, e, stats, source)
            return
        }
        val sourceStats = stats[source]
        for (unit in units) {
            val existing = progress.entries[unit.key]
            if (existing != null &&
                unit.version != null &&
                existing.version == unit.version &&
                existing.kind == unit.kind &&
                existing.ref == unit.ref
            ) {
                existing.scanId = progress.scanId
                existing.updatedAt = deps.clock()
                sourceStats.skipped++
                continue
            }
            val replaced = existing != null
            if (existing != null) {
                val deleted = deleteEntryRecords(existing)
                progress.entries.remove(unit.key)
                if (deleted > 0) sourceStats.removed += deleted
            }
            if (unit.textual && unit.input == null) {
                // 空正文来源明确跳过，并记录版本避免重复尝试；不保存正文。
                progress.entries[unit.key] = IndexedEntry(
                    kind = unit.kind,
                    ref = unit.ref,
                    version = unit.version,
                    recordIds = mutableListOf(),
                    scanId = progress.scanId,
                    updatedAt = deps.clock(),
                )
                sourceStats.skipped++
                continue
            }
            try {
                val rawRecord = deps.embed(unit.input)
                val modality = rawRecord.modality.trim().takeIf { it.isNotEmpty() }
                    ?: unit.defaultModality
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
                )
                if (replaced) sourceStats.updated++ else sourceStats.indexed++
            } catch (e: Exception) {
                recordFailure(progress, e, stats, source)
            }
        }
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
                    if (code != null && isPermissionCode(code)) progress.permission = "partial"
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

            "video", "audio" -> {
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

    private fun unitsFor(
        source: String,
        item: Map<String, Any?>,
        args: Map<String, Any?>,
    ): List<IndexUnit> {
        val itemKind = firstNonBlank(item, "kind")
        val itemRef = when (source) {
            "image", "video", "audio" -> firstNonBlank(item, "ref", "source_id", "sourceId", "id")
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
        return when (source) {
            "image" -> listOf(
                IndexUnit(
                    key = itemRef,
                    kind = kind,
                    ref = itemRef,
                    version = version,
                    defaultModality = "image",
                    sourceTime = sourceTime,
                    startMs = itemLong(item, "start_ms", "startMs"),
                    endMs = itemLong(item, "end_ms", "endMs"),
                    input = resourceInput(kind, itemRef, version),
                ),
            )

            "video" -> {
                val frameArgs = linkedMapOf<String, Any?>(
                    "action" to "frames",
                    "resource" to resourceInput(kind, itemRef, version),
                    "interval_ms" to (
                        itemLong(args, "interval_ms", "intervalMs")?.coerceAtLeast(1L) ?: 1_000L
                        ),
                    "limit" to (
                        itemLong(args, "frames_limit", "framesLimit")?.toInt()?.coerceAtLeast(1) ?: 4
                        ),
                )
                val result = deps.phoneCall("video", frameArgs)
                val frameItems = extractItems(result, listOf("items", "frames"))
                frameItems.mapIndexed { index, frame ->
                    val frameKind = firstNonBlank(frame, "kind") ?: "image"
                    val frameRef = firstNonBlank(frame, "ref", "source_id", "sourceId", "id")
                        ?: itemRef
                    val frameVersion = firstNonBlank(
                        frame, "version", "source_version", "sourceVersion",
                    ) ?: version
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
                    )
                }
            }

            "audio" -> {
                val segmentArgs = linkedMapOf<String, Any?>(
                    "action" to "segments",
                    "resource" to resourceInput(kind, itemRef, version),
                    "duration_ms" to (itemLong(args, "duration_ms", "durationMs")
                        ?.coerceAtLeast(1L) ?: 30_000L),
                    "limit" to (itemLong(args, "segments_limit", "segmentsLimit")
                        ?.toInt()?.coerceAtLeast(1) ?: 4),
                )
                val result = deps.phoneCall("audio", segmentArgs)
                val segmentItems = extractItems(result, listOf("items", "segments"))
                segmentItems.mapIndexed { index, segment ->
                    val segmentKind = firstNonBlank(segment, "kind") ?: "audio"
                    val segmentRef = firstNonBlank(
                        segment, "ref", "source_id", "sourceId", "id",
                    ) ?: itemRef
                    val segmentVersion = firstNonBlank(
                        segment, "version", "source_version", "sourceVersion",
                    ) ?: version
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
                    )
                }
            }

            "contact", "calendar", "notification" -> {
                val text = extractText(source, item)
                listOf(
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
            "start_time", "startTime", "begin_time", "beginTime",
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
    ): Pair<List<Map<String, Any?>>, String?> {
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
        val invalidRefs = LinkedHashMap<String, String>()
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
                val kind = entry?.kind ?: inferResourceKind(hit.sourceType, ref)
                val version = entry?.version
                val resolved = try {
                    resolveResource(kind, ref, version)
                } catch (e: Exception) {
                    if (deps.isConfirmedInvalid(e)) {
                        invalidRefs.putIfAbsent(ref, hit.sourceType)
                    }
                    stats[hit.sourceType].skipped++
                    continue
                }
                val resolvedVersion = resolved["version"] as? String
                if (version != null && resolvedVersion != null && version != resolvedVersion) {
                    invalidRefs.putIfAbsent(ref, hit.sourceType)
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
            searchTopK += step
        }
        for ((ref, sourceType) in invalidRefs) {
            val deleted = try {
                deps.index.deleteByFilter(VectorFilter(sourceIds = listOf(ref)))
            } catch (_: Exception) {
                0L
            }
            removeStateEntriesByRef(state, ref)
            if (deleted > 0) stats[sourceType].removed += deleted.toInt()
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
        return pageItems to nextCursor
    }

    private fun removeStateEntriesByRef(state: SearchState, ref: String): Int {
        var removed = 0
        for (progress in state.sources.values) {
            val iterator = progress.entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.ref == ref) {
                    iterator.remove()
                    removed++
                }
            }
            if (removed > 0 && progress.initialized) progress.enumerationDone = false
        }
        return removed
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
                if (kind == "embedding") {
                    val id = firstNonBlank(map, "id", "ref")
                        ?: throw IllegalArgumentException("查询向量对象缺少 id 或 ref")
                    val record = deps.index.get(id)
                        ?: throw IllegalArgumentException("未找到查询向量：$id")
                    return QueryVector(requireSpaceId(record.spaceId), record.vector)
                }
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
    )

    private class SourceStats {
        var indexed: Int = 0
        var updated: Int = 0
        var removed: Int = 0
        var skipped: Int = 0
        var failed: Int = 0
        var consumed: Int = 0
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
    val vectorActions = lazy { ReflectionBridge.newVectorActions(context) }
    return SearchDependencies(
        phoneCall = { name, args -> ReflectionBridge.callPhone(context, name, args) },
        embed = { input -> vectorActions.value.embed(input) },
        index = VectorStoreSearchIndex(store),
        stateStore = FileSearchStateStore(stateFile),
        clock = { System.currentTimeMillis() },
    )
}

private data class PhoneCallTarget(val method: Method, val receiver: Any?)

private class ReflectedVectorActions(
    private val method: Method,
    private val instance: Any,
) {
    fun embed(input: Any?): VectorRecord {
        val result = try {
            method.invoke(instance, input)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
        return result as? VectorRecord
            ?: throw IllegalStateException("VectorActions.embed 未返回 VectorRecord")
    }
}

private object ReflectionBridge {
    private val phoneTarget: PhoneCallTarget by lazy { resolvePhoneTarget() }
    private val vectorConstructor: Constructor<*> by lazy { resolveVectorConstructor() }
    private val vectorEmbedMethod: Method by lazy { resolveVectorEmbedMethod() }

    fun callPhone(
        context: Context,
        name: String,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val target = phoneTarget
        val result = try {
            if (target.receiver == null) {
                target.method.invoke(null, context, name, args)
            } else {
                target.method.invoke(target.receiver, context, name, args)
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
        @Suppress("UNCHECKED_CAST")
        return result as? Map<String, Any?>
            ?: throw IllegalStateException("PhoneActions.call 未返回字典")
    }

    fun newVectorActions(context: Context): ReflectedVectorActions {
        val instance = try {
            vectorConstructor.newInstance(context)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
        return ReflectedVectorActions(vectorEmbedMethod, instance)
    }

    private fun resolvePhoneTarget(): PhoneCallTarget {
        val type = try {
            Class.forName("io.github.djasdh.hermes_go.offline.actions.PhoneActions")
        } catch (e: ClassNotFoundException) {
            throw IllegalStateException("缺少统一 PhoneActions 实现", e)
        }
        fun matches(method: Method): Boolean =
            method.name == "call" &&
                method.parameterCount == 3 &&
                method.parameterTypes[0].name == "android.content.Context" &&
                method.parameterTypes[1] == String::class.java &&
                Map::class.java.isAssignableFrom(method.parameterTypes[2])

        val direct = type.methods.firstOrNull(::matches)
        if (direct != null) {
            direct.isAccessible = true
            if (Modifier.isStatic(direct.modifiers)) return PhoneCallTarget(direct, null)
            val instance = runCatching { type.getField("INSTANCE").get(null) }.getOrNull()
                ?: throw IllegalStateException("PhoneActions 不是可调用对象")
            return PhoneCallTarget(direct, instance)
        }
        val companion = runCatching { type.getField("Companion").get(null) }.getOrNull()
            ?: throw IllegalStateException("未找到 PhoneActions.call(Context, String, Map)")
        val companionMethod = companion.javaClass.methods.firstOrNull(::matches)
            ?: throw IllegalStateException("未找到 PhoneActions.call(Context, String, Map)")
        companionMethod.isAccessible = true
        return PhoneCallTarget(
            companionMethod,
            if (Modifier.isStatic(companionMethod.modifiers)) null else companion,
        )
    }

    private fun resolveVectorConstructor(): Constructor<*> {
        val type = try {
            Class.forName("io.github.djasdh.hermes_go.offline.actions.VectorActions")
        } catch (e: ClassNotFoundException) {
            throw IllegalStateException("缺少 VectorActions 实现", e)
        }
        val constructor = type.constructors.firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0].name == "android.content.Context"
        } ?: type.declaredConstructors.firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0].name == "android.content.Context"
        } ?: throw IllegalStateException("VectorActions 缺少 Context 构造函数")
        constructor.isAccessible = true
        return constructor
    }

    private fun resolveVectorEmbedMethod(): Method {
        val type = try {
            Class.forName("io.github.djasdh.hermes_go.offline.actions.VectorActions")
        } catch (e: ClassNotFoundException) {
            throw IllegalStateException("缺少 VectorActions 实现", e)
        }
        val method = type.methods.firstOrNull {
            it.name == "embed" && it.parameterCount == 1
        } ?: type.declaredMethods.firstOrNull {
            it.name == "embed" && it.parameterCount == 1
        } ?: throw IllegalStateException("VectorActions 缺少 embed(input)")
        method.isAccessible = true
        return method
    }
}

private fun normalizeCode(raw: String): String =
    raw.trim().uppercase(Locale.ROOT).replace('-', '_').replace(' ', '_')

private fun extractErrorCode(error: Throwable): String? {
    for (name in listOf("getCode", "getStatus", "getErrorCode", "getReason")) {
        val method = error.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        } ?: continue
        val value = runCatching { method.invoke(error) }.getOrNull()
        when (value) {
            is String -> if (value.isNotBlank()) return normalizeCode(value)
            is Enum<*> -> return normalizeCode(value.name)
        }
    }
    for (field in error.javaClass.fields) {
        if (field.name != "code" && field.name != "status") continue
        val value = runCatching { field.get(error) }.getOrNull()
        when (value) {
            is String -> if (value.isNotBlank()) return normalizeCode(value)
            is Enum<*> -> return normalizeCode(value.name)
        }
    }
    val message = error.message?.uppercase(Locale.ROOT).orEmpty()
    for (token in listOf(
        "PERMISSION_DENIED", "PERMISSION DENIED", "NOT_FOUND", "NOT FOUND",
        "DELETED", "TRASHED", "CHANGED", "INVALID_URI", "INVALID_RANGE",
        "UNAVAILABLE", "DENIED", "PERMISSION", "UNAUTHORIZED", "FORBIDDEN",
        "GONE", "STALE",
    )) {
        if (message.contains(token)) return normalizeCode(token)
    }
    val className = error.javaClass.simpleName.uppercase(Locale.ROOT)
    for (token in listOf(
        "NOTFOUND", "PERMISSION", "DENIED", "UNAVAILABLE", "DELETED", "TRASHED",
    )) {
        if (className.contains(token)) return normalizeCode(token)
    }
    return null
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
