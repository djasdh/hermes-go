package io.github.djasdh.hermes_go.offline.notifications

/**
 * 通知监听与历史（M09）的数据契约与校验。
 *
 * 该文件只包含纯 Kotlin 类型，不持有任何全局状态，也不依赖 Android 框架类，
 * 便于在普通 JVM 单测中验证参数校验、事件构造与过滤规则。
 */

/** 通知历史相关错误的公共基类，便于调用方与系统异常区分。 */
open class NotificationException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 未授予通知监听权限（与“没有记录”“记录为空”区分）。 */
class NotificationPermissionException(message: String) : NotificationException(message)

/** 参数非法（与空结果、解码失败区分）。 */
class NotificationArgumentException(message: String) : IllegalArgumentException(message)

/** 读取数据库中的通知记录时发现存储内容损坏，无法解码。 */
class NotificationDecodeException(message: String, cause: Throwable? = null) : NotificationException(message, cause)

/** 系统回调事件类型常量。 */
object NotificationEventTypes {
    const val POSTED = "posted"
    const val REMOVED = "removed"
    const val CONNECTED = "connected"
    const val DISCONNECTED = "disconnected"

    val ALL: List<String> = listOf(POSTED, REMOVED, CONNECTED, DISCONNECTED)
}

/** 历史记录状态常量：活动通知保持 active，被划掉/移除后变为 removed。 */
object NotificationStates {
    const val ACTIVE = "active"
    const val REMOVED = "removed"

    val ALL: List<String> = listOf(ACTIVE, REMOVED)
}

/** 查询排序常量。按最近出现时间排序，时间相同时以 recordId 升序保证分页稳定。 */
object NotificationSort {
    const val NEWEST = "newest"
    const val OLDEST = "oldest"

    val ALL: List<String> = listOf(NEWEST, OLDEST)

    internal fun requireValid(sort: String) {
        if (sort !in ALL) {
            throw NotificationArgumentException("不支持的排序方式：$sort，仅支持 $NEWEST 或 $OLDEST")
        }
    }
}

/** 单条通知的可持久化字段。只包含监听服务实际收到的内容，不包含附件与操作凭据。 */
data class NotificationData(
    val key: String,
    val packageName: String,
    val notificationId: Int,
    val postTime: Long,
    val appName: String? = null,
    val tag: String? = null,
    val channelId: String? = null,
    val category: String? = null,
    val groupKey: String? = null,
    val title: String? = null,
    val text: String? = null,
    val bigText: String? = null,
    val subText: String? = null,
    val textLines: List<String> = emptyList(),
    val whenTime: Long? = null,
    val ongoing: Boolean = false,
    val groupSummary: Boolean = false,
) {
    init {
        validateNotificationData(this)
    }
}

/** 系统通知事件（已由回调转换为纯数据）。 */
data class NotificationEvent(
    val type: String,
    val timestamp: Long,
    val notification: NotificationData? = null,
    val notificationKey: String? = null,
    val removalReason: Int? = null,
) {
    init {
        validateEvent(this)
    }
}

/** 供系统回调转换和调用方构造事件使用的工厂，保证字段组合符合契约。 */
object NotificationEvents {
    fun posted(notification: NotificationData, timestamp: Long): NotificationEvent =
        NotificationEvent(
            type = NotificationEventTypes.POSTED,
            timestamp = timestamp,
            notification = notification,
            notificationKey = notification.key,
            removalReason = null,
        )

    fun removed(
        notificationKey: String,
        timestamp: Long,
        removalReason: Int? = null,
        notification: NotificationData? = null,
    ): NotificationEvent =
        NotificationEvent(
            type = NotificationEventTypes.REMOVED,
            timestamp = timestamp,
            notification = notification,
            notificationKey = notificationKey,
            removalReason = removalReason,
        )

    fun connected(timestamp: Long): NotificationEvent =
        NotificationEvent(type = NotificationEventTypes.CONNECTED, timestamp = timestamp)

    fun disconnected(timestamp: Long): NotificationEvent =
        NotificationEvent(type = NotificationEventTypes.DISCONNECTED, timestamp = timestamp)
}

/** 通知历史记录。firstSeenAt 为首次记录时间，lastSeenAt/updatedAt 随活动通知更新刷新。 */
data class NotificationRecord(
    val recordId: String,
    val notification: NotificationData,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
    val updatedAt: Long,
    val removedAt: Long? = null,
    val updateCount: Int = 1,
    val state: String = NotificationStates.ACTIVE,
) {
    init {
        if (recordId.isBlank()) throw NotificationArgumentException("recordId 不能为空")
        NotificationValidation.requireNonNegative(firstSeenAt, "firstSeenAt")
        NotificationValidation.requireNonNegative(lastSeenAt, "lastSeenAt")
        NotificationValidation.requireNonNegative(updatedAt, "updatedAt")
        if (removedAt != null) {
            NotificationValidation.requireNonNegative(removedAt, "removedAt")
        }
        if (updateCount < 1) throw NotificationArgumentException("updateCount 必须大于等于 1")
        if (state !in NotificationStates.ALL) {
            throw NotificationArgumentException("不支持的通知状态：$state")
        }
    }
}

/**
 * 历史查询过滤条件。
 *
 * - 列表字段为 null 表示不限制；显式空列表表示没有任何记录能匹配。
 * - fromTime/toTime 针对 notification.postTime，区间左闭右开 [fromTime, toTime)。
 * - keyword 不区分大小写，匹配标题、正文、大文本、副标题与多行文本。
 * - includeOngoing/includeGroupSummary 为 false 时排除对应通知。
 */
data class NotificationFilter(
    val packageNames: List<String>? = null,
    val channelIds: List<String>? = null,
    val categories: List<String>? = null,
    val states: List<String>? = null,
    val fromTime: Long? = null,
    val toTime: Long? = null,
    val keyword: String? = null,
    val includeOngoing: Boolean = true,
    val includeGroupSummary: Boolean = true,
) {
    init {
        validateFilter(this)
    }
}

/** 分页查询参数。limit 必须在 1..NotificationValidation.MAX_QUERY_LIMIT 之间。 */
data class NotificationQuery(
    val limit: Int,
    val cursor: String? = null,
    val sort: String = NotificationSort.NEWEST,
    val filter: NotificationFilter? = null,
) {
    init {
        if (limit !in 1..NotificationValidation.MAX_QUERY_LIMIT) {
            throw NotificationArgumentException(
                "limit 必须在 1..${NotificationValidation.MAX_QUERY_LIMIT} 之间，实际为 $limit",
            )
        }
        NotificationSort.requireValid(sort)
        if (cursor != null && cursor.isBlank()) {
            throw NotificationArgumentException("cursor 不能是空白字符串")
        }
    }
}

/** 查询结果页，字段与 M04 分页约定一致。 */
data class NotificationPage(
    val items: List<NotificationRecord>,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
)

/** 通知历史统计信息。oldestTime/newestTime 无记录时为 null。 */
data class NotificationStats(
    val recordCount: Long,
    val packageCount: Long,
    val storageBytes: Long,
    val oldestTime: Long?,
    val newestTime: Long?,
)

internal object NotificationValidation {
    const val MAX_QUERY_LIMIT = 500

    fun requireNonNegative(value: Long, name: String) {
        if (value < 0L) throw NotificationArgumentException("$name 不能为负数：$value")
    }

    fun requireNonBlank(value: String, name: String) {
        if (value.isBlank()) throw NotificationArgumentException("$name 不能为空")
    }
}

internal fun validateNotificationData(data: NotificationData) {
    NotificationValidation.requireNonBlank(data.key, "notification.key")
    NotificationValidation.requireNonBlank(data.packageName, "notification.packageName")
    NotificationValidation.requireNonNegative(data.postTime, "notification.postTime")
    data.whenTime?.let { NotificationValidation.requireNonNegative(it, "notification.whenTime") }
}

internal fun validateEvent(event: NotificationEvent) {
    NotificationValidation.requireNonNegative(event.timestamp, "event.timestamp")
    if (event.type !in NotificationEventTypes.ALL) {
        throw NotificationArgumentException("不支持的通知事件类型：${event.type}")
    }
    when (event.type) {
        NotificationEventTypes.POSTED -> {
            val data = event.notification
                ?: throw NotificationArgumentException("posted 事件必须携带 notification")
            if (event.notificationKey != data.key) {
                throw NotificationArgumentException("posted 事件的 notificationKey 必须等于 notification.key")
            }
        }
        NotificationEventTypes.REMOVED -> {
            val key = event.notificationKey
            if (key.isNullOrBlank()) {
                throw NotificationArgumentException("removed 事件必须携带 notificationKey")
            }
            if (event.notification != null && event.notification.key != key) {
                throw NotificationArgumentException("removed 事件的 notification.key 与 notificationKey 不一致")
            }
        }
        NotificationEventTypes.CONNECTED,
        NotificationEventTypes.DISCONNECTED,
        -> {
            if (event.notification != null || event.notificationKey != null) {
                throw NotificationArgumentException("${event.type} 事件不应携带通知内容或 notificationKey")
            }
        }
    }
}

internal fun validateFilter(filter: NotificationFilter) {
    filter.fromTime?.let { NotificationValidation.requireNonNegative(it, "fromTime") }
    filter.toTime?.let { NotificationValidation.requireNonNegative(it, "toTime") }
    if (filter.fromTime != null && filter.toTime != null && filter.fromTime > filter.toTime) {
        throw NotificationArgumentException("fromTime 不能晚于 toTime")
    }
    validateStringList(filter.packageNames, "packageNames")
    validateStringList(filter.channelIds, "channelIds")
    validateStringList(filter.categories, "categories")
    validateStringList(filter.states, "states")
    filter.states?.forEach { state ->
        if (state !in NotificationStates.ALL) {
            throw NotificationArgumentException("不支持的通知状态：$state")
        }
    }
}

private fun validateStringList(values: List<String>?, name: String) {
    values?.forEach { value ->
        if (value.isBlank()) throw NotificationArgumentException("$name 不能包含空白值")
    }
}
