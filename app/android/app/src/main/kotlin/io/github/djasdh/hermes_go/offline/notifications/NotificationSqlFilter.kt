package io.github.djasdh.hermes_go.offline.notifications

import java.util.Locale

/** 参数化 SQL WHERE 片段与绑定参数。 */
internal data class NotificationSqlClause(
    val sql: String,
    val args: Array<String>,
)

/**
 * 将 [NotificationFilter] 转换为固定的参数化 SQL 条件。
 *
 * 所有动态值都走绑定参数，表名和列名只来自本文件的常量；
 * 列表为空时使用恒假条件，表示显式传入空集合不匹配任何记录。
 */
internal object NotificationSqlFilter {
    const val TABLE = "notification_history"

    const val COL_RECORD_ID = "record_id"
    const val COL_NOTIFICATION_KEY = "notification_key"
    const val COL_PACKAGE_NAME = "package_name"
    const val COL_NOTIFICATION_ID = "notification_id"
    const val COL_APP_NAME = "app_name"
    const val COL_TAG = "tag"
    const val COL_CHANNEL_ID = "channel_id"
    const val COL_CATEGORY = "category"
    const val COL_GROUP_KEY = "group_key"
    const val COL_TITLE = "title"
    const val COL_TEXT = "text"
    const val COL_BIG_TEXT = "big_text"
    const val COL_SUB_TEXT = "sub_text"
    const val COL_TEXT_LINES = "text_lines"
    const val COL_POST_TIME = "post_time"
    const val COL_WHEN_TIME = "when_time"
    const val COL_ONGOING = "ongoing"
    const val COL_GROUP_SUMMARY = "group_summary"
    const val COL_SEARCH_TEXT = "search_text"
    const val COL_FIRST_SEEN_AT = "first_seen_at"
    const val COL_LAST_SEEN_AT = "last_seen_at"
    const val COL_UPDATED_AT = "updated_at"
    const val COL_REMOVED_AT = "removed_at"
    const val COL_UPDATE_COUNT = "update_count"
    const val COL_STATE = "state"

    val COLUMNS: Array<String> = arrayOf(
        COL_RECORD_ID,
        COL_NOTIFICATION_KEY,
        COL_PACKAGE_NAME,
        COL_NOTIFICATION_ID,
        COL_APP_NAME,
        COL_TAG,
        COL_CHANNEL_ID,
        COL_CATEGORY,
        COL_GROUP_KEY,
        COL_TITLE,
        COL_TEXT,
        COL_BIG_TEXT,
        COL_SUB_TEXT,
        COL_TEXT_LINES,
        COL_POST_TIME,
        COL_WHEN_TIME,
        COL_ONGOING,
        COL_GROUP_SUMMARY,
        COL_SEARCH_TEXT,
        COL_FIRST_SEEN_AT,
        COL_LAST_SEEN_AT,
        COL_UPDATED_AT,
        COL_REMOVED_AT,
        COL_UPDATE_COUNT,
        COL_STATE,
    )

    fun build(filter: NotificationFilter?): NotificationSqlClause {
        if (filter == null) return NotificationSqlClause("1", emptyArray())
        validateFilter(filter)
        val conditions = ArrayList<String>()
        val args = ArrayList<String>()

        addInClause(conditions, args, COL_PACKAGE_NAME, filter.packageNames)
        addInClause(conditions, args, COL_CHANNEL_ID, filter.channelIds)
        addInClause(conditions, args, COL_CATEGORY, filter.categories)
        addInClause(conditions, args, COL_STATE, filter.states)

        filter.fromTime?.let { from ->
            conditions.add("$COL_POST_TIME >= ?")
            args.add(from.toString())
        }
        filter.toTime?.let { to ->
            conditions.add("$COL_POST_TIME < ?")
            args.add(to.toString())
        }
        val keyword = filter.keyword?.trim().orEmpty()
        if (keyword.isNotEmpty()) {
            conditions.add("$COL_SEARCH_TEXT LIKE ? ESCAPE '\\'")
            args.add("%${escapeLike(keyword.lowercase(Locale.ROOT))}%")
        }
        if (!filter.includeOngoing) {
            conditions.add("$COL_ONGOING = 0")
        }
        if (!filter.includeGroupSummary) {
            conditions.add("$COL_GROUP_SUMMARY = 0")
        }
        val sql = if (conditions.isEmpty()) "1" else conditions.joinToString(" AND ")
        return NotificationSqlClause(sql, args.toTypedArray())
    }

    internal fun escapeLike(value: String): String {
        val out = StringBuilder(value.length)
        for (c in value) {
            if (c == '\\' || c == '%' || c == '_') out.append('\\')
            out.append(c)
        }
        return out.toString()
    }

    private fun addInClause(
        conditions: MutableList<String>,
        args: MutableList<String>,
        column: String,
        values: List<String>?,
    ) {
        if (values == null) return
        if (values.isEmpty()) {
            conditions.add("0")
            return
        }
        val placeholders = values.joinToString(", ") { "?" }
        conditions.add("$column IN ($placeholders)")
        args.addAll(values)
    }
}
