package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.djasdh.hermes_go.offline.media.ResourceLookup
import io.github.djasdh.hermes_go.offline.media.ResourceObservation
import io.github.djasdh.hermes_go.offline.media.ResourceObservationState
import io.github.djasdh.hermes_go.offline.media.ResourceSourceTypes
import io.github.djasdh.hermes_go.offline.notifications.NotificationArgumentException
import io.github.djasdh.hermes_go.offline.notifications.NotificationData
import io.github.djasdh.hermes_go.offline.notifications.NotificationException
import io.github.djasdh.hermes_go.offline.notifications.NotificationFilter
import io.github.djasdh.hermes_go.offline.notifications.NotificationHistoryStore
import io.github.djasdh.hermes_go.offline.notifications.NotificationPage
import io.github.djasdh.hermes_go.offline.notifications.NotificationPermissionException
import io.github.djasdh.hermes_go.offline.notifications.NotificationQuery
import io.github.djasdh.hermes_go.offline.notifications.NotificationRecord
import io.github.djasdh.hermes_go.offline.notifications.NotificationSort
import io.github.djasdh.hermes_go.offline.notifications.NotificationSqlFilter
import io.github.djasdh.hermes_go.offline.notifications.NotificationStates
import io.github.djasdh.hermes_go.offline.notifications.NotificationStats
import io.github.djasdh.hermes_go.offline.notifications.NotificationSystem
import io.github.djasdh.hermes_go.offline.vectors.VectorException
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorStore

/** 引用的通知历史记录不存在（已永久删除或从未存在）。 */
class NotificationNotFoundException(message: String) : NotificationException(message)

/** 调用方携带的版本与当前记录不一致，属于过期快照引用。 */
class NotificationStaleReferenceException(message: String) : NotificationException(message)

/** 通知监听服务尚未连接，当前无法读取系统活动通知。 */
class NotificationUnavailableException(message: String) : NotificationException(message)

/** 历史记录已经删除，但清理对应 M03 向量失败；调用方需按“部分完成”处理。 */
class NotificationVectorCleanupException(
    message: String,
    cause: Throwable? = null,
) : NotificationException(message, cause)

/** 通知组 action 的公开常量与引用约定，供工具声明、资源校验和向量维护复用。 */
object NotificationActionContract {
    const val GROUP = "notifications"
    const val RESOURCE_KIND = "notification"
    const val DATABASE_NAME = "phone-notifications.db"
    const val VECTOR_DATABASE_NAME = "phone-vectors.db"
    const val VECTOR_SOURCE_TYPE = "notification"
    const val DEFAULT_PAGE_LIMIT = 50
    const val MAX_PAGE_LIMIT = 500

    val ACTIONS: List<String> = listOf("status", "active", "list", "get", "delete", "prune", "stats")

    /** 通知记录的服务端版本；更新、划掉或状态变化都会得到新版本。 */
    fun versionOf(record: NotificationRecord): String =
        "${record.updatedAt}:${record.updateCount}:${record.state}"

    /** 通知向量按 history recordId（即资源 ref）关联，来源类型固定为 notification。 */
    fun vectorSourceId(record: NotificationRecord): String = record.recordId
}

/**
 * 供 M10 资源校验器显式传入的通知历史回查函数。
 *
 * 通知历史不是系统 ContentProvider 数据，AndroidResourceProber 对 notification 返回 UNKNOWN；
 * 需要校验通知引用时把它传给 androidResourceValidator(externalLookup = ...)。
 */
fun notificationResourceLookup(context: Context): ResourceLookup {
    val appContext = context.applicationContext
    val gateway = AndroidNotificationHistoryGateway(appContext)
    return ResourceLookup { input ->
        if (input.sourceType != ResourceSourceTypes.NOTIFICATION &&
            input.sourceType != NotificationActionContract.RESOURCE_KIND
        ) {
            null
        } else {
            val record = gateway.get(input.sourceId)
            if (record == null) {
                ResourceObservation(ResourceObservationState.NOT_FOUND, readable = false)
            } else {
                ResourceObservation(
                    state = ResourceObservationState.PRESENT,
                    modifiedAt = record.updatedAt,
                    version = NotificationActionContract.versionOf(record),
                    readable = true,
                )
            }
        }
    }
}

internal interface NotificationHistoryGateway {
    fun saveOrUpdate(notification: NotificationData, timestamp: Long): NotificationRecord
    fun markRemoved(notificationKey: String, timestamp: Long): Boolean
    fun get(recordId: String): NotificationRecord?
    fun query(query: NotificationQuery): NotificationPage
    fun delete(recordId: String): Boolean
    fun deleteMatching(filter: NotificationFilter?, cutoffTime: Long?, deleteAll: Boolean): List<String>
    fun getStats(): NotificationStats
    fun findActiveByKeys(keys: Collection<String>): Map<String, NotificationRecord>
}

internal interface NotificationVectorCleaner {
    fun deleteBySourceIds(sourceIds: Collection<String>): Long
}

internal interface NotificationActionEnvironment {
    val hasAccess: Boolean
    val isConnected: Boolean
    val coverage: NotificationCoverageState
    fun activeNotifications(): List<NotificationData>
    val history: NotificationHistoryGateway
    val vectors: NotificationVectorCleaner
    fun now(): Long
}

/**
 * notifications 组的原生 action 入口。
 *
 * 所有方法保持无状态：每次调用按需打开私有历史库与向量库，使用后立即关闭。
 * 输入使用 snake_case，时间单位为 Unix 毫秒；单个资源直接返回 Map，分页返回
 * `{items, next_cursor}`。错误通过异常类型交给原生分发层统一映射。
 */
class NotificationActions private constructor(
    private val context: Context?,
    private val injectedEnvironment: NotificationActionEnvironment?,
) {
    constructor(context: Context) : this(context, null)

    internal constructor(environment: NotificationActionEnvironment) : this(null, environment)

    private val environment: NotificationActionEnvironment by lazy(LazyThreadSafetyMode.NONE) {
        injectedEnvironment ?: AndroidNotificationActionEnvironment(
            requireNotNull(context) { "缺少 Android Context，无法创建通知 action 环境" },
        )
    }

    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> {
        return when (normalizeActionName(name)) {
            "status" -> status()
            "active" -> active(args)
            "list" -> list(args)
            "get" -> get(args)
            "delete" -> delete(args)
            "prune" -> prune(args)
            "stats" -> stats()
            else -> throw NotificationArgumentException(
                "未知通知动作：$name；支持 ${NotificationActionContract.ACTIONS.joinToString("/")}",
            )
        }
    }

    private fun status(): Map<String, Any?> {
        val env = environment
        val hasAccess = env.hasAccess
        val connected = env.isConnected
        val coverage = env.coverage
        return linkedMapOf(
            "group" to NotificationActionContract.GROUP,
            "permission" to if (hasAccess) "granted" else "denied",
            "has_access" to hasAccess,
            "connected" to connected,
            "recording" to (hasAccess && connected),
            "coverage" to coverage.toMap(),
        )
    }

    private fun active(args: Map<String, Any?>): Map<String, Any?> {
        val env = environment
        if (!env.hasAccess) {
            throw NotificationPermissionException("未授予通知监听权限")
        }
        if (!env.isConnected) {
            throw NotificationUnavailableException("通知监听服务未连接")
        }
        val flat = flattenArgs(args)
        val packageNames = findValue(flat, *PACKAGE_NAMES_KEYS)?.let {
            parseStringList(it, "package_names")!!.toSet()
        }
        val limit = parseLimit(flat, NotificationActionContract.MAX_PAGE_LIMIT)
        val active = env.activeNotifications().let { list ->
            if (packageNames == null) list else list.filter { it.packageName in packageNames }
        }
        val records = env.history.findActiveByKeys(active.map { it.key })
        // 删除历史后不因系统仍显示该通知而复活记录；活动列表只返回仍保存在历史中的对象。
        val items = active.asSequence()
            .mapNotNull { records[it.key] }
            .take(limit)
            .map { snapshot(it, args) }
            .toList()
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun list(args: Map<String, Any?>): Map<String, Any?> {
        val flat = flattenArgs(args)
        val query = NotificationQuery(
            limit = parseLimit(flat, NotificationActionContract.DEFAULT_PAGE_LIMIT),
            cursor = optionalString(flat, "cursor"),
            sort = optionalString(flat, "sort") ?: NotificationSort.NEWEST,
            filter = buildFilter(flat),
        )
        val page = environment.history.query(query)
        return linkedMapOf(
            "items" to page.items.map { snapshot(it, args) },
            "next_cursor" to page.nextCursor,
        )
    }

    private fun get(args: Map<String, Any?>): Map<String, Any?> {
        val reference = parseResource(args)
        val env = environment
        val record = env.history.get(reference.ref)
            ?: throw NotificationNotFoundException("未找到通知记录：${reference.ref}")
        requireVersion(reference, record)
        return snapshot(record, args)
    }

    private fun delete(args: Map<String, Any?>): Map<String, Any?> {
        val reference = parseResource(args)
        val env = environment
        val record = env.history.get(reference.ref)
            ?: throw NotificationNotFoundException("未找到通知记录：${reference.ref}")
        requireVersion(reference, record)
        if (!env.history.delete(reference.ref)) {
            throw NotificationNotFoundException("未找到通知记录：${reference.ref}")
        }
        val vectorsDeleted = cleanupVectors(listOf(reference.ref))
        return linkedMapOf(
            "deleted" to true,
            "ref" to reference.ref,
            "vectors_deleted" to vectorsDeleted,
        )
    }

    private fun prune(args: Map<String, Any?>): Map<String, Any?> {
        val flat = flattenArgs(args)
        val all = findValue(flat, "all", "clear")?.let { parseBoolean(it, "all") } ?: false
        var cutoff = findValue(flat, *CUTOFF_KEYS)?.let { parseLong(it, "cutoff_time") }
        val keepDays = findValue(flat, "keep_days", "keepDays")
        if (keepDays != null) {
            val days = parseLong(keepDays, "keep_days")
            if (days < 0) throw NotificationArgumentException("keep_days 不能为负数")
            val computed = cutoffFromKeepDays(environment.now(), days)
            if (cutoff == null) cutoff = computed
        }
        if (cutoff != null && cutoff < 0L) {
            throw NotificationArgumentException("cutoff_time 不能为负数：$cutoff")
        }
        val hasExplicitFilter = args["filter"] != null || flat.keys.any { it in FILTER_ARG_KEYS }
        val filter = if (hasExplicitFilter) buildFilter(flat) else null
        if (all && (cutoff != null || hasExplicitFilter)) {
            throw NotificationArgumentException("all=true 不能与 cutoff_time 或过滤条件同时使用")
        }
        if (!all && cutoff == null && !hasExplicitFilter) {
            throw NotificationArgumentException("prune 需要 cutoff_time、过滤条件或 all=true")
        }
        val ids = environment.history.deleteMatching(
            filter = if (all) null else filter,
            cutoffTime = cutoff,
            deleteAll = all,
        )
        val vectorsDeleted = cleanupVectors(ids)
        return linkedMapOf(
            "deleted" to ids.size,
            "vectors_deleted" to vectorsDeleted,
        )
    }

    private fun stats(): Map<String, Any?> {
        val stats = environment.history.getStats()
        return linkedMapOf(
            "record_count" to stats.recordCount,
            "package_count" to stats.packageCount,
            "storage_bytes" to stats.storageBytes,
            "oldest_time" to stats.oldestTime,
            "newest_time" to stats.newestTime,
        )
    }

    private fun requireVersion(reference: NotificationResourceRef, record: NotificationRecord) {
        val expected = NotificationActionContract.versionOf(record)
        if (reference.version != null && reference.version != expected) {
            throw NotificationStaleReferenceException(
                "通知引用版本已过期：${reference.ref}（请求版本 ${reference.version}，当前版本 $expected）",
            )
        }
    }

    private fun cleanupVectors(ids: Collection<String>): Long {
        val distinct = ids.filter { it.isNotBlank() }.distinct()
        if (distinct.isEmpty()) return 0L
        return try {
            environment.vectors.deleteBySourceIds(distinct)
        } catch (e: NotificationException) {
            throw e
        } catch (e: VectorException) {
            throw NotificationVectorCleanupException("清理通知向量失败：${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: SecurityException) {
            throw NotificationVectorCleanupException("无权清理通知向量：${e.message ?: "SecurityException"}", e)
        } catch (e: RuntimeException) {
            throw NotificationVectorCleanupException("清理通知向量失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun snapshot(record: NotificationRecord, args: Map<String, Any?>): Map<String, Any?> {
        val n = record.notification
        return linkedMapOf(
            "kind" to NotificationActionContract.RESOURCE_KIND,
            "ref" to record.recordId,
            "version" to NotificationActionContract.versionOf(record),
            "record_id" to record.recordId,
            "state" to record.state,
            "package_name" to n.packageName,
            "notification_id" to n.notificationId,
            "app_name" to n.appName,
            "tag" to n.tag,
            "channel_id" to n.channelId,
            "category" to n.category,
            "group_key" to n.groupKey,
            "title" to n.title,
            "text" to n.text,
            "big_text" to n.bigText,
            "sub_text" to n.subText,
            "text_lines" to n.textLines,
            "post_time" to n.postTime,
            "when_time" to n.whenTime,
            "ongoing" to n.ongoing,
            "group_summary" to n.groupSummary,
            "first_seen_at" to record.firstSeenAt,
            "last_seen_at" to record.lastSeenAt,
            "updated_at" to record.updatedAt,
            "removed_at" to record.removedAt,
            "update_count" to record.updateCount,
        ).apply {
            if (args["include_content"] == false) {
                keys.removeAll(setOf("title", "text", "big_text", "sub_text", "text_lines"))
            }
        }
    }
}

internal class AndroidNotificationActionEnvironment(context: Context) : NotificationActionEnvironment {
    private val appContext: Context = context.applicationContext
    private val coverageStore by lazy { NotificationCoverageStore(appContext) }

    override val hasAccess: Boolean
        get() = NotificationSystem.hasAccess(appContext)
    override val isConnected: Boolean
        get() = PhoneNotificationListener.isConnected()
    override val coverage: NotificationCoverageState
        get() = coverageStore.read()
    override val history: NotificationHistoryGateway = AndroidNotificationHistoryGateway(appContext)
    override val vectors: NotificationVectorCleaner = AndroidNotificationVectorCleaner(appContext)

    override fun activeNotifications(): List<NotificationData> =
        PhoneNotificationListener.activeNotifications(appContext)

    override fun now(): Long = System.currentTimeMillis()
}

internal class AndroidNotificationHistoryGateway(context: Context) : NotificationHistoryGateway {
    private val appContext: Context = context.applicationContext

    private fun <T> withStore(block: (SQLiteDatabase, NotificationHistoryStore) -> T): T =
        synchronized(DATABASE_LOCK) {
            val database = appContext.openOrCreateDatabase(
                NotificationActionContract.DATABASE_NAME,
                Context.MODE_PRIVATE,
                null,
            )
            try {
                block(database, NotificationHistoryStore(database))
            } finally {
                database.close()
            }
        }

    override fun saveOrUpdate(notification: NotificationData, timestamp: Long): NotificationRecord =
        withStore { _, store -> store.saveOrUpdate(notification, timestamp) }

    override fun markRemoved(notificationKey: String, timestamp: Long): Boolean =
        withStore { _, store -> store.markRemoved(notificationKey, timestamp) }

    override fun get(recordId: String): NotificationRecord? =
        withStore { _, store -> store.get(recordId) }

    override fun query(query: NotificationQuery): NotificationPage =
        withStore { _, store -> store.query(query) }

    override fun delete(recordId: String): Boolean =
        withStore { _, store -> store.delete(recordId) }

    override fun deleteMatching(
        filter: NotificationFilter?,
        cutoffTime: Long?,
        deleteAll: Boolean,
    ): List<String> = withStore { database, _ ->
        val conditionParts = ArrayList<String>()
        val conditionArgs = ArrayList<String>()
        if (!deleteAll) {
            val clause = NotificationSqlFilter.build(filter)
            conditionParts.add("(${clause.sql})")
            conditionArgs.addAll(clause.args)
            if (cutoffTime != null) {
                conditionParts.add("${NotificationSqlFilter.COL_LAST_SEEN_AT} < ?")
                conditionArgs.add(cutoffTime.toString())
            }
        }
        val where = if (deleteAll) null else conditionParts.joinToString(" AND ")
        val sqlArgs: Array<String> = if (deleteAll) emptyArray() else conditionArgs.toTypedArray()
        database.beginTransaction()
        try {
            val ids = ArrayList<String>()
            val sql = "SELECT ${NotificationSqlFilter.COL_RECORD_ID} FROM ${NotificationSqlFilter.TABLE}" +
                if (where != null) " WHERE $where" else ""
            database.rawQuery(sql, sqlArgs).use { cursor ->
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) ids.add(cursor.getString(0))
                }
            }
            if (where == null) {
                database.delete(NotificationSqlFilter.TABLE, null, null)
            } else {
                database.delete(NotificationSqlFilter.TABLE, where, sqlArgs)
            }
            database.setTransactionSuccessful()
            ids
        } finally {
            database.endTransaction()
        }
    }

    override fun getStats(): NotificationStats =
        withStore { _, store -> store.getStats() }

    override fun findActiveByKeys(keys: Collection<String>): Map<String, NotificationRecord> {
        val distinct = keys.filter { it.isNotBlank() }.distinct()
        if (distinct.isEmpty()) return emptyMap()
        return withStore { database, store ->
            val result = LinkedHashMap<String, NotificationRecord>()
            for (chunk in distinct.chunked(MAX_IN_CLAUSE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val sql = "SELECT ${NotificationSqlFilter.COL_RECORD_ID} FROM ${NotificationSqlFilter.TABLE} " +
                    "WHERE ${NotificationSqlFilter.COL_STATE} = ? " +
                    "AND ${NotificationSqlFilter.COL_NOTIFICATION_KEY} IN ($placeholders)"
                val args = arrayOf<String>(NotificationStates.ACTIVE) + chunk.toTypedArray()
                database.rawQuery(sql, args).use { cursor ->
                    while (cursor.moveToNext()) {
                        val record = store.get(cursor.getString(0))
                        if (record != null && record.state == NotificationStates.ACTIVE) {
                            result.putIfAbsent(record.notification.key, record)
                        }
                    }
                }
            }
            result
        }
    }

    private companion object {
        private val DATABASE_LOCK = Any()
        private const val MAX_IN_CLAUSE = 500
    }
}

internal class AndroidNotificationVectorCleaner(context: Context) : NotificationVectorCleaner {
    private val appContext: Context = context.applicationContext

    override fun deleteBySourceIds(sourceIds: Collection<String>): Long {
        val ids = sourceIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return 0L
        val databaseFile = appContext.getDatabasePath(NotificationActionContract.VECTOR_DATABASE_NAME)
        if (!databaseFile.exists()) return 0L
        return try {
            VectorStore(databaseFile).deleteByFilter(
                VectorFilter(
                    sourceTypes = listOf(NotificationActionContract.VECTOR_SOURCE_TYPE),
                    sourceIds = ids,
                ),
            )
        } catch (e: VectorException) {
            throw NotificationVectorCleanupException("清理通知向量失败：${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: SecurityException) {
            throw NotificationVectorCleanupException("无权清理通知向量：${e.message ?: "SecurityException"}", e)
        } catch (e: RuntimeException) {
            throw NotificationVectorCleanupException("清理通知向量失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }
}

private data class NotificationResourceRef(
    val ref: String,
    val version: String?,
)

private fun normalizeActionName(name: String): String {
    val trimmed = name.trim()
    val prefixes = listOf(
        "notifications.",
        "phone_notifications.",
        "notifications_",
        "phone_notifications_",
    )
    for (prefix in prefixes) {
        if (trimmed.startsWith(prefix)) {
            return trimmed.removePrefix(prefix).trim()
        }
    }
    return trimmed
}

private fun parseResource(args: Map<String, Any?>): NotificationResourceRef {
    val raw = args["resource"] ?: args["record_id"] ?: args["recordId"]
        ?: throw NotificationArgumentException("缺少 resource 参数")
    return when (raw) {
        is String -> NotificationResourceRef(normalizeRef(raw), null)
        is Map<*, *> -> {
            val kind = raw["kind"]
            if (kind != null) {
                if (kind !is String) {
                    throw NotificationArgumentException("resource.kind 必须是字符串")
                }
                if (kind != NotificationActionContract.RESOURCE_KIND) {
                    throw NotificationArgumentException(
                        "resource.kind 必须是 ${NotificationActionContract.RESOURCE_KIND}，实际为 $kind",
                    )
                }
            }
            val rawRef = raw["ref"] ?: raw["record_id"]
                ?: throw NotificationArgumentException("resource 缺少 ref")
            if (rawRef !is String) {
                throw NotificationArgumentException("resource.ref 必须是字符串")
            }
            val rawVersion = raw["version"]
            val version = when (rawVersion) {
                null -> null
                is String -> rawVersion.trim().takeIf { it.isNotEmpty() }
                else -> throw NotificationArgumentException("resource.version 必须是字符串")
            }
            NotificationResourceRef(normalizeRef(rawRef), version)
        }
        else -> throw NotificationArgumentException("resource 必须是字符串或 {kind, ref, version} 对象")
    }
}

private fun normalizeRef(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) throw NotificationArgumentException("resource.ref 不能为空")
    val ref = if (trimmed.startsWith("${NotificationActionContract.RESOURCE_KIND}:")) {
        trimmed.removePrefix("${NotificationActionContract.RESOURCE_KIND}:")
    } else {
        trimmed
    }
    if (ref.isBlank()) throw NotificationArgumentException("resource.ref 不能为空")
    return ref
}

private fun flattenArgs(args: Map<String, Any?>): Map<String, Any?> {
    val result = LinkedHashMap<String, Any?>()
    val nested = args["filter"]
    if (nested != null) {
        if (nested !is Map<*, *>) {
            throw NotificationArgumentException("filter 必须是对象")
        }
        for ((key, value) in nested) {
            if (key !is String) throw NotificationArgumentException("filter 的键必须是字符串")
            result[key] = value
        }
    }
    for ((key, value) in args) {
        if (key != "filter") result[key] = value
    }
    return result
}

private fun findValue(args: Map<String, Any?>, vararg names: String): Any? {
    for (name in names) {
        if (args.containsKey(name)) {
            val value = args[name]
            if (value != null) return value
        }
    }
    return null
}

private fun optionalString(args: Map<String, Any?>, vararg names: String): String? {
    val value = findValue(args, *names) ?: return null
    if (value !is String) throw NotificationArgumentException("${names.first()} 必须是字符串")
    return value
}

private fun parseLong(value: Any?, label: String): Long = when (value) {
    is Byte, is Short, is Int, is Long -> (value as Number).toLong()
    is Float, is Double -> {
        val number = (value as Number).toDouble()
        if (!number.isFinite() || number % 1.0 != 0.0 ||
            number < Long.MIN_VALUE.toDouble() || number > Long.MAX_VALUE.toDouble()
        ) {
            throw NotificationArgumentException("$label 必须是整数")
        }
        number.toLong()
    }
    is String -> value.trim().toLongOrNull()
        ?: throw NotificationArgumentException("$label 必须是整数")
    else -> throw NotificationArgumentException("$label 必须是整数")
}

private fun parseInt(value: Any?, label: String): Int {
    val parsed = parseLong(value, label)
    if (parsed < Int.MIN_VALUE.toLong() || parsed > Int.MAX_VALUE.toLong()) {
        throw NotificationArgumentException("$label 超出整数范围：$parsed")
    }
    return parsed.toInt()
}

private fun parseBoolean(value: Any?, label: String): Boolean = when (value) {
    is Boolean -> value
    is String -> when (value.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> throw NotificationArgumentException("$label 必须是布尔值")
    }
    else -> throw NotificationArgumentException("$label 必须是布尔值")
}

private fun parseStringList(value: Any?, label: String): List<String>? {
    if (value == null) return null
    return when (value) {
        is String -> listOf(value)
        is Iterable<*> -> value.map { item ->
            if (item is String) item else throw NotificationArgumentException("$label 必须是字符串列表")
        }
        is Array<*> -> value.map { item ->
            if (item is String) item else throw NotificationArgumentException("$label 必须是字符串列表")
        }
        else -> throw NotificationArgumentException("$label 必须是字符串列表")
    }
}

private fun parseLimit(args: Map<String, Any?>, default: Int): Int {
    val value = findValue(args, "limit") ?: return default
    val limit = parseInt(value, "limit")
    if (limit !in 1..NotificationActionContract.MAX_PAGE_LIMIT) {
        throw NotificationArgumentException(
            "limit 必须在 1..${NotificationActionContract.MAX_PAGE_LIMIT} 之间，实际为 $limit",
        )
    }
    return limit
}

private fun buildFilter(flat: Map<String, Any?>): NotificationFilter {
    val packages = findValue(flat, *PACKAGE_NAMES_KEYS)?.let { parseStringList(it, "package_names") }
    val channels = findValue(flat, *CHANNEL_IDS_KEYS)?.let { parseStringList(it, "channel_ids") }
    val categories = findValue(flat, *CATEGORIES_KEYS)?.let { parseStringList(it, "categories") }
    val states = findValue(flat, *STATES_KEYS)?.let { parseStringList(it, "states") }
    val from = findValue(flat, *FROM_TIME_KEYS)?.let { parseLong(it, "from_time") }
    val to = findValue(flat, *TO_TIME_KEYS)?.let { parseLong(it, "to_time") }
    val keyword = findValue(flat, *KEYWORD_KEYS)?.let {
        if (it is String) it else throw NotificationArgumentException("keyword 必须是字符串")
    }
    val includeOngoing = findValue(flat, *INCLUDE_ONGOING_KEYS)?.let {
        parseBoolean(it, "include_ongoing")
    } ?: true
    val includeGroupSummary = findValue(flat, *INCLUDE_GROUP_SUMMARY_KEYS)?.let {
        parseBoolean(it, "include_group_summary")
    } ?: true
    return NotificationFilter(
        packageNames = packages,
        channelIds = channels,
        categories = categories,
        states = states,
        fromTime = from,
        toTime = to,
        keyword = keyword,
        includeOngoing = includeOngoing,
        includeGroupSummary = includeGroupSummary,
    )
}

private fun cutoffFromKeepDays(now: Long, days: Long): Long {
    val millisPerDay = 86_400_000L
    if (days > Long.MAX_VALUE / millisPerDay) {
        throw NotificationArgumentException("keep_days 过大：$days")
    }
    val offset = days * millisPerDay
    val cutoff = try {
        Math.subtractExact(now, offset)
    } catch (_: ArithmeticException) {
        throw NotificationArgumentException("keep_days 与当前时间组合溢出")
    }
    return cutoff
}

private val PACKAGE_NAMES_KEYS = arrayOf("package_names", "packageNames", "packages", "package_name", "package")
private val CHANNEL_IDS_KEYS = arrayOf("channel_ids", "channelIds", "channels", "channel_id", "channel")
private val CATEGORIES_KEYS = arrayOf("categories", "category")
private val STATES_KEYS = arrayOf("states", "state")
private val FROM_TIME_KEYS = arrayOf("from_time", "fromTime", "from_ms", "start_time", "startTime")
private val TO_TIME_KEYS = arrayOf("to_time", "toTime", "to_ms", "end_time", "endTime")
private val KEYWORD_KEYS = arrayOf("keyword", "query", "search")
private val INCLUDE_ONGOING_KEYS = arrayOf("include_ongoing", "includeOngoing")
private val INCLUDE_GROUP_SUMMARY_KEYS = arrayOf("include_group_summary", "includeGroupSummary")
private val CUTOFF_KEYS = arrayOf(
    "cutoff_time",
    "before_time",
    "older_than",
    "older_than_ms",
    "before",
    "cutoff_ms",
    "before_ms",
)

private val FILTER_ARG_KEYS: Set<String> = (
    PACKAGE_NAMES_KEYS.toList() +
        CHANNEL_IDS_KEYS.toList() +
        CATEGORIES_KEYS.toList() +
        STATES_KEYS.toList() +
        FROM_TIME_KEYS.toList() +
        TO_TIME_KEYS.toList() +
        KEYWORD_KEYS.toList() +
        INCLUDE_ONGOING_KEYS.toList() +
        INCLUDE_GROUP_SUMMARY_KEYS.toList()
    ).toSet()
