package io.github.djasdh.hermes_go.offline.notifications

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/**
 * 通知历史的无状态 SQLite 存取。
 *
 * 数据库由调用方显式打开并传入，本类不缓存连接、不保存内存记录、不提供单例；
 * 所有业务数据都落在调用方指定的私有 SQLite 数据库中，调用方负责数据库的关闭与备份策略。
 *
 * 语义约定：
 * - 活动键（notification.key）去重：同一活动通知更新时替换内容并递增 updateCount；
 * - markRemoved 只把当前活动记录标为 removed，保留记录；同一键再次发布时新建记录；
 * - 所有时间均为 Unix 毫秒，查询时间区间对 notification.postTime 左闭右开。
 */
class NotificationHistoryStore(private val database: SQLiteDatabase) {

    init {
        createSchemaIfNeeded()
    }

    private fun createSchemaIfNeeded() {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ${NotificationSqlFilter.TABLE} (
                ${NotificationSqlFilter.COL_RECORD_ID} TEXT PRIMARY KEY NOT NULL,
                ${NotificationSqlFilter.COL_NOTIFICATION_KEY} TEXT NOT NULL,
                ${NotificationSqlFilter.COL_PACKAGE_NAME} TEXT NOT NULL,
                ${NotificationSqlFilter.COL_NOTIFICATION_ID} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_APP_NAME} TEXT,
                ${NotificationSqlFilter.COL_TAG} TEXT,
                ${NotificationSqlFilter.COL_CHANNEL_ID} TEXT,
                ${NotificationSqlFilter.COL_CATEGORY} TEXT,
                ${NotificationSqlFilter.COL_GROUP_KEY} TEXT,
                ${NotificationSqlFilter.COL_TITLE} TEXT,
                ${NotificationSqlFilter.COL_TEXT} TEXT,
                ${NotificationSqlFilter.COL_BIG_TEXT} TEXT,
                ${NotificationSqlFilter.COL_SUB_TEXT} TEXT,
                ${NotificationSqlFilter.COL_TEXT_LINES} TEXT NOT NULL,
                ${NotificationSqlFilter.COL_POST_TIME} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_WHEN_TIME} INTEGER,
                ${NotificationSqlFilter.COL_ONGOING} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_GROUP_SUMMARY} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_SEARCH_TEXT} TEXT NOT NULL,
                ${NotificationSqlFilter.COL_FIRST_SEEN_AT} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_LAST_SEEN_AT} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_UPDATED_AT} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_REMOVED_AT} INTEGER,
                ${NotificationSqlFilter.COL_UPDATE_COUNT} INTEGER NOT NULL,
                ${NotificationSqlFilter.COL_STATE} TEXT NOT NULL
            )
            """.trimIndent(),
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_notification_history_last_seen " +
                "ON ${NotificationSqlFilter.TABLE}(${NotificationSqlFilter.COL_LAST_SEEN_AT}, ${NotificationSqlFilter.COL_RECORD_ID})",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_notification_history_package " +
                "ON ${NotificationSqlFilter.TABLE}(${NotificationSqlFilter.COL_PACKAGE_NAME})",
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_notification_history_post_time " +
                "ON ${NotificationSqlFilter.TABLE}(${NotificationSqlFilter.COL_POST_TIME})",
        )
        // 同一活动键最多只能有一条 active 记录；removed 记录允许保留多个历史版本。
        database.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_notification_history_active_key " +
                "ON ${NotificationSqlFilter.TABLE}(${NotificationSqlFilter.COL_NOTIFICATION_KEY}) " +
                "WHERE ${NotificationSqlFilter.COL_STATE} = '${NotificationStates.ACTIVE}'",
        )
    }

    /**
     * 保存或更新一条通知。
     *
     * 若存在相同 key 的活动记录则原地替换通知内容并刷新 lastSeenAt/updatedAt/updateCount；
     * 若只有已移除的旧记录或没有记录，则新建一条 active 记录。
     */
    fun saveOrUpdate(notification: NotificationData, timestamp: Long): NotificationRecord {
        validateNotificationData(notification)
        NotificationValidation.requireNonNegative(timestamp, "timestamp")
        return inTransaction {
            val existing = findActiveByKey(notification.key)
            if (existing != null) {
                val updated = existing.copy(
                    notification = notification,
                    lastSeenAt = timestamp,
                    updatedAt = timestamp,
                    removedAt = null,
                    updateCount = existing.updateCount + 1,
                    state = NotificationStates.ACTIVE,
                )
                val values = notificationContentValues(notification).apply {
                    put(NotificationSqlFilter.COL_LAST_SEEN_AT, updated.lastSeenAt)
                    put(NotificationSqlFilter.COL_UPDATED_AT, updated.updatedAt)
                    putNull(NotificationSqlFilter.COL_REMOVED_AT)
                    put(NotificationSqlFilter.COL_UPDATE_COUNT, updated.updateCount)
                    put(NotificationSqlFilter.COL_STATE, updated.state)
                }
                database.update(
                    NotificationSqlFilter.TABLE,
                    values,
                    "${NotificationSqlFilter.COL_RECORD_ID} = ?",
                    arrayOf(existing.recordId),
                )
                updated
            } else {
                val created = NotificationRecord(
                    recordId = UUID.randomUUID().toString(),
                    notification = notification,
                    firstSeenAt = timestamp,
                    lastSeenAt = timestamp,
                    updatedAt = timestamp,
                    removedAt = null,
                    updateCount = 1,
                    state = NotificationStates.ACTIVE,
                )
                val values = notificationContentValues(notification).apply {
                    put(NotificationSqlFilter.COL_RECORD_ID, created.recordId)
                    put(NotificationSqlFilter.COL_FIRST_SEEN_AT, created.firstSeenAt)
                    put(NotificationSqlFilter.COL_LAST_SEEN_AT, created.lastSeenAt)
                    put(NotificationSqlFilter.COL_UPDATED_AT, created.updatedAt)
                    putNull(NotificationSqlFilter.COL_REMOVED_AT)
                    put(NotificationSqlFilter.COL_UPDATE_COUNT, created.updateCount)
                    put(NotificationSqlFilter.COL_STATE, created.state)
                }
                database.insertOrThrow(NotificationSqlFilter.TABLE, null, values)
                created
            }
        }
    }

    /** 事件重载：仅接受 posted 事件。 */
    fun saveOrUpdate(event: NotificationEvent): NotificationRecord {
        if (event.type != NotificationEventTypes.POSTED) {
            throw NotificationArgumentException("saveOrUpdate(event) 仅接受 posted 事件，实际为 ${event.type}")
        }
        val data = event.notification
            ?: throw NotificationArgumentException("posted 事件缺少 notification")
        return saveOrUpdate(data, event.timestamp)
    }

    /**
     * 将指定活动键的当前活动记录标为 removed，并保留记录内容。
     *
     * 返回 true 表示找到了活动记录并完成标记；返回 false 表示没有对应活动记录（可区分无记录）。
     */
    fun markRemoved(notificationKey: String, removedAt: Long): Boolean {
        NotificationValidation.requireNonBlank(notificationKey, "notificationKey")
        NotificationValidation.requireNonNegative(removedAt, "removedAt")
        return inTransaction {
            val existing = findActiveByKey(notificationKey)
            if (existing == null) {
                false
            } else {
                val values = ContentValues().apply {
                    put(NotificationSqlFilter.COL_STATE, NotificationStates.REMOVED)
                    put(NotificationSqlFilter.COL_REMOVED_AT, removedAt)
                    put(NotificationSqlFilter.COL_UPDATED_AT, removedAt)
                }
                database.update(
                    NotificationSqlFilter.TABLE,
                    values,
                    "${NotificationSqlFilter.COL_RECORD_ID} = ? AND ${NotificationSqlFilter.COL_STATE} = ?",
                    arrayOf(existing.recordId, NotificationStates.ACTIVE),
                ) > 0
            }
        }
    }

    /** 事件重载：仅接受 removed 事件。 */
    fun markRemoved(event: NotificationEvent): Boolean {
        if (event.type != NotificationEventTypes.REMOVED) {
            throw NotificationArgumentException("markRemoved(event) 仅接受 removed 事件，实际为 ${event.type}")
        }
        val key = event.notificationKey
            ?: throw NotificationArgumentException("removed 事件缺少 notificationKey")
        return markRemoved(key, event.timestamp)
    }

    /** 按 recordId 读取单条记录；没有记录时返回 null（与参数错误、解码失败区分）。 */
    fun get(recordId: String): NotificationRecord? {
        NotificationValidation.requireNonBlank(recordId, "recordId")
        val sql = "SELECT ${columnList()} FROM ${NotificationSqlFilter.TABLE} " +
            "WHERE ${NotificationSqlFilter.COL_RECORD_ID} = ? LIMIT 1"
        return database.rawQuery(sql, arrayOf(recordId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.readRecord() else null
        }
    }

    /** 分页查询通知历史，排序与游标绑定；cursor 为 null 表示第一页。 */
    fun query(query: NotificationQuery): NotificationPage {
        val filterClause = NotificationSqlFilter.build(query.filter)
        val cursorPosition = query.cursor?.let { NotificationCursors.decode(it, query.sort) }
        val conditions = ArrayList<String>()
        val args = ArrayList<String>()
        conditions.add("(${filterClause.sql})")
        args.addAll(filterClause.args)

        if (cursorPosition != null) {
            val timeComparison = if (query.sort == NotificationSort.NEWEST) "<" else ">"
            conditions.add(
                "(${NotificationSqlFilter.COL_LAST_SEEN_AT} $timeComparison ? " +
                    "OR (${NotificationSqlFilter.COL_LAST_SEEN_AT} = ? " +
                    "AND ${NotificationSqlFilter.COL_RECORD_ID} > ?))",
            )
            args.add(cursorPosition.lastSeenAt.toString())
            args.add(cursorPosition.lastSeenAt.toString())
            args.add(cursorPosition.recordId)
        }

        val order = if (query.sort == NotificationSort.NEWEST) {
            "${NotificationSqlFilter.COL_LAST_SEEN_AT} DESC, ${NotificationSqlFilter.COL_RECORD_ID} ASC"
        } else {
            "${NotificationSqlFilter.COL_LAST_SEEN_AT} ASC, ${NotificationSqlFilter.COL_RECORD_ID} ASC"
        }
        val sql = "SELECT ${columnList()} FROM ${NotificationSqlFilter.TABLE} " +
            "WHERE ${conditions.joinToString(" AND ")} ORDER BY $order LIMIT ${query.limit + 1}"

        database.rawQuery(sql, args.toTypedArray()).use { cursor ->
            val fetched = ArrayList<NotificationRecord>()
            while (cursor.moveToNext()) {
                fetched.add(cursor.readRecord())
            }
            val hasMore = fetched.size > query.limit
            val items = if (hasMore) fetched.subList(0, query.limit).toList() else fetched.toList()
            val nextCursor = if (hasMore) {
                val last = items.last()
                NotificationCursors.encode(query.sort, last.lastSeenAt, last.recordId)
            } else {
                null
            }
            return NotificationPage(items = items, nextCursor = nextCursor, hasMore = hasMore)
        }
    }

    /** 单条删除；返回是否删除了记录。 */
    fun delete(recordId: String): Boolean {
        NotificationValidation.requireNonBlank(recordId, "recordId")
        return database.delete(
            NotificationSqlFilter.TABLE,
            "${NotificationSqlFilter.COL_RECORD_ID} = ?",
            arrayOf(recordId),
        ) > 0
    }

    /** 按过滤条件批量删除，返回删除条数。 */
    fun deleteByFilter(filter: NotificationFilter): Int {
        val clause = NotificationSqlFilter.build(filter)
        return database.delete(NotificationSqlFilter.TABLE, clause.sql, clause.args)
    }

    /** 清理 lastSeenAt 早于 cutoffTime 的记录，返回删除条数。 */
    fun prune(cutoffTime: Long): Int {
        NotificationValidation.requireNonNegative(cutoffTime, "cutoffTime")
        return database.delete(
            NotificationSqlFilter.TABLE,
            "${NotificationSqlFilter.COL_LAST_SEEN_AT} < ?",
            arrayOf(cutoffTime.toString()),
        )
    }

    /** 统计记录数；filter 为 null 时统计全部。 */
    fun count(filter: NotificationFilter? = null): Long {
        val clause = NotificationSqlFilter.build(filter)
        val sql = "SELECT COUNT(*) FROM ${NotificationSqlFilter.TABLE} WHERE ${clause.sql}"
        return database.rawQuery(sql, clause.args).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    /**
     * 统计历史规模。
     *
     * storageBytes 取当前数据库的 PRAGMA page_count × page_size（包含同库其他表）；
     * oldestTime 为最早 firstSeenAt，newestTime 为最新 lastSeenAt，无记录时均为 null。
     */
    fun getStats(): NotificationStats {
        val recordCount = count(null)
        val packageCount = scalarLong(
            "SELECT COUNT(DISTINCT ${NotificationSqlFilter.COL_PACKAGE_NAME}) FROM ${NotificationSqlFilter.TABLE}",
        )
        var oldestTime: Long? = null
        var newestTime: Long? = null
        val boundsSql = "SELECT MIN(${NotificationSqlFilter.COL_FIRST_SEEN_AT}), " +
            "MAX(${NotificationSqlFilter.COL_LAST_SEEN_AT}) FROM ${NotificationSqlFilter.TABLE}"
        database.rawQuery(boundsSql, null).use { cursor ->
            if (cursor.moveToFirst()) {
                if (!cursor.isNull(0)) oldestTime = cursor.getLong(0)
                if (!cursor.isNull(1)) newestTime = cursor.getLong(1)
            }
        }
        return NotificationStats(
            recordCount = recordCount,
            packageCount = packageCount,
            storageBytes = databaseStorageBytes(),
            oldestTime = oldestTime,
            newestTime = newestTime,
        )
    }

    /** 清空全部通知历史，返回删除条数。 */
    fun clear(): Int = database.delete(NotificationSqlFilter.TABLE, null, null)

    private fun findActiveByKey(notificationKey: String): NotificationRecord? {
        val sql = "SELECT ${columnList()} FROM ${NotificationSqlFilter.TABLE} " +
            "WHERE ${NotificationSqlFilter.COL_NOTIFICATION_KEY} = ? AND ${NotificationSqlFilter.COL_STATE} = ? " +
            "ORDER BY ${NotificationSqlFilter.COL_LAST_SEEN_AT} DESC, ${NotificationSqlFilter.COL_RECORD_ID} ASC LIMIT 1"
        return database.rawQuery(
            sql,
            arrayOf(notificationKey, NotificationStates.ACTIVE),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.readRecord() else null
        }
    }

    private fun scalarLong(sql: String): Long =
        database.rawQuery(sql, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }

    private fun databaseStorageBytes(): Long {
        var pages = 0L
        var pageSize = 0L
        database.rawQuery("PRAGMA page_count", null).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) pages = cursor.getLong(0)
        }
        database.rawQuery("PRAGMA page_size", null).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) pageSize = cursor.getLong(0)
        }
        return pages * pageSize
    }

    private fun columnList(): String = NotificationSqlFilter.COLUMNS.joinToString(", ")

    private fun Cursor.readRecord(): NotificationRecord {
        val recordId = requireString(NotificationSqlFilter.COL_RECORD_ID)
        val notification = try {
            NotificationData(
                key = requireString(NotificationSqlFilter.COL_NOTIFICATION_KEY),
                packageName = requireString(NotificationSqlFilter.COL_PACKAGE_NAME),
                notificationId = int(NotificationSqlFilter.COL_NOTIFICATION_ID),
                postTime = long(NotificationSqlFilter.COL_POST_TIME),
                appName = nullableString(NotificationSqlFilter.COL_APP_NAME),
                tag = nullableString(NotificationSqlFilter.COL_TAG),
                channelId = nullableString(NotificationSqlFilter.COL_CHANNEL_ID),
                category = nullableString(NotificationSqlFilter.COL_CATEGORY),
                groupKey = nullableString(NotificationSqlFilter.COL_GROUP_KEY),
                title = nullableString(NotificationSqlFilter.COL_TITLE),
                text = nullableString(NotificationSqlFilter.COL_TEXT),
                bigText = nullableString(NotificationSqlFilter.COL_BIG_TEXT),
                subText = nullableString(NotificationSqlFilter.COL_SUB_TEXT),
                textLines = NotificationTextLinesCodec.decode(requireString(NotificationSqlFilter.COL_TEXT_LINES)),
                whenTime = nullableLong(NotificationSqlFilter.COL_WHEN_TIME),
                ongoing = int(NotificationSqlFilter.COL_ONGOING) != 0,
                groupSummary = int(NotificationSqlFilter.COL_GROUP_SUMMARY) != 0,
            )
        } catch (e: NotificationArgumentException) {
            throw NotificationDecodeException("数据库中的通知字段无效：${e.message}", e)
        }
        return try {
            NotificationRecord(
                recordId = recordId,
                notification = notification,
                firstSeenAt = long(NotificationSqlFilter.COL_FIRST_SEEN_AT),
                lastSeenAt = long(NotificationSqlFilter.COL_LAST_SEEN_AT),
                updatedAt = long(NotificationSqlFilter.COL_UPDATED_AT),
                removedAt = nullableLong(NotificationSqlFilter.COL_REMOVED_AT),
                updateCount = int(NotificationSqlFilter.COL_UPDATE_COUNT),
                state = requireString(NotificationSqlFilter.COL_STATE),
            )
        } catch (e: NotificationArgumentException) {
            throw NotificationDecodeException("数据库中的通知记录字段无效：${e.message}", e)
        }
    }

    private fun Cursor.index(column: String): Int = getColumnIndexOrThrow(column)

    private fun Cursor.requireString(column: String): String =
        getString(index(column)) ?: throw NotificationDecodeException("字段 $column 不应为空")

    private fun Cursor.nullableString(column: String): String? {
        val i = index(column)
        return if (isNull(i)) null else getString(i)
    }

    private fun Cursor.int(column: String): Int = getInt(index(column))

    private fun Cursor.long(column: String): Long = getLong(index(column))

    private fun Cursor.nullableLong(column: String): Long? {
        val i = index(column)
        return if (isNull(i)) null else getLong(i)
    }

    private fun notificationContentValues(notification: NotificationData): ContentValues =
        ContentValues().apply {
            put(NotificationSqlFilter.COL_NOTIFICATION_KEY, notification.key)
            put(NotificationSqlFilter.COL_PACKAGE_NAME, notification.packageName)
            put(NotificationSqlFilter.COL_NOTIFICATION_ID, notification.notificationId)
            putNullableString(NotificationSqlFilter.COL_APP_NAME, notification.appName)
            putNullableString(NotificationSqlFilter.COL_TAG, notification.tag)
            putNullableString(NotificationSqlFilter.COL_CHANNEL_ID, notification.channelId)
            putNullableString(NotificationSqlFilter.COL_CATEGORY, notification.category)
            putNullableString(NotificationSqlFilter.COL_GROUP_KEY, notification.groupKey)
            putNullableString(NotificationSqlFilter.COL_TITLE, notification.title)
            putNullableString(NotificationSqlFilter.COL_TEXT, notification.text)
            putNullableString(NotificationSqlFilter.COL_BIG_TEXT, notification.bigText)
            putNullableString(NotificationSqlFilter.COL_SUB_TEXT, notification.subText)
            put(NotificationSqlFilter.COL_TEXT_LINES, NotificationTextLinesCodec.encode(notification.textLines))
            put(NotificationSqlFilter.COL_POST_TIME, notification.postTime)
            val whenTime = notification.whenTime
            if (whenTime == null) putNull(NotificationSqlFilter.COL_WHEN_TIME) else put(NotificationSqlFilter.COL_WHEN_TIME, whenTime)
            put(NotificationSqlFilter.COL_ONGOING, if (notification.ongoing) 1 else 0)
            put(NotificationSqlFilter.COL_GROUP_SUMMARY, if (notification.groupSummary) 1 else 0)
            put(NotificationSqlFilter.COL_SEARCH_TEXT, NotificationSearchText.build(notification))
        }

    private fun ContentValues.putNullableString(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private inline fun <T> inTransaction(block: () -> T): T {
        database.beginTransaction()
        try {
            val result = block()
            database.setTransactionSuccessful()
            return result
        } finally {
            database.endTransaction()
        }
    }
}
