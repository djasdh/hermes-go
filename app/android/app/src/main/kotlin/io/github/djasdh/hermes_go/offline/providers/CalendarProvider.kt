package io.github.djasdh.hermes_go.offline.providers

import android.provider.CalendarContract
import java.io.Closeable

/** 日历能力的失败分类；调用方可据此区分权限、无记录、参数错误与提供程序不可用。 */
enum class CalendarErrorCode {
    PERMISSION_DENIED,
    NOT_FOUND,
    INVALID_ARGUMENT,
    UNAVAILABLE,
    PROVIDER_ERROR,
}

/** 日历调用结果。所有方法均无状态，不保留游标或缓存。 */
sealed interface CalendarResult<out T> {
    data class Success<T>(val value: T) : CalendarResult<T>
    data class Failure(val code: CalendarErrorCode, val message: String) : CalendarResult<Nothing>
}

/** 系统日历条目。 */
data class CalendarInfo(
    val id: Long,
    val displayName: String,
    val accountName: String?,
    val accountType: String?,
    val timeZone: String?,
    val visible: Boolean,
    val color: Int?,
)

/** 事件查询条件；时间范围为 Unix 毫秒左闭右开区间。 */
data class CalendarQuery(
    val fromTime: Long,
    val toTime: Long,
    val calendarIds: List<Long>? = null,
    val keyword: String? = null,
    val includeAllDay: Boolean = true,
    val includeCanceled: Boolean = false,
    val visibleOnly: Boolean = true,
    val limit: Int? = null,
)

/** 事件本身（未按重复规则展开）。 */
data class CalendarEvent(
    val eventId: Long,
    val calendarId: Long,
    val title: String?,
    val description: String?,
    val location: String?,
    val timeZone: String?,
    val status: String?,
    val allDay: Boolean,
    val startTime: Long,
    val endTime: Long?,
    val duration: String?,
    val recurrenceRule: String?,
    val organizer: String?,
)

/** 重复事件展开后的单个实例。全天事件时间按 Android 日历提供程序的 UTC 日期毫秒返回。 */
data class CalendarEventInstance(
    val eventId: Long,
    val calendarId: Long,
    val title: String?,
    val description: String?,
    val location: String?,
    val timeZone: String?,
    val status: String?,
    val allDay: Boolean,
    val beginTime: Long,
    val endTime: Long,
)

/** 事件提醒。 */
data class CalendarReminder(
    val minutes: Int,
    val method: String,
)

/** 事件参与者。 */
data class CalendarAttendee(
    val name: String?,
    val email: String?,
    val relationship: String?,
    val responseStatus: String?,
)

/** 单次查询返回的行游标抽象；Android 实现包装真实 ContentResolver 的 Cursor，测试可直接构造假行。 */
interface CalendarRowCursor : Closeable {
    fun moveToNext(): Boolean
    fun isNull(column: String): Boolean
    fun getString(column: String): String?
    fun getLong(column: String): Long
    fun getInt(column: String): Int
}

/** 日历提供程序访问边界。由调用方显式提供，模块内部不持有全局连接或缓存。 */
interface CalendarContentGateway {
    fun hasPermission(): Boolean

    fun queryCalendars(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): CalendarRowCursor?

    fun queryInstances(
        fromTime: Long,
        toTime: Long,
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): CalendarRowCursor?

    fun queryEvent(eventId: Long, projection: List<String>): CalendarRowCursor?

    fun queryReminders(eventId: Long, projection: List<String>): CalendarRowCursor?

    fun queryAttendees(eventId: Long, projection: List<String>): CalendarRowCursor?
}

/**
 * M07 日历读取模块。
 *
 * 仅通过调用方提供的 [gateway] 访问系统日历；每次调用独立完成查询并在返回前关闭游标。
 * 重复事件通过 Instances 展开，全天事件沿用提供程序的 UTC 日期表示。
 */
class CalendarProvider(private val gateway: CalendarContentGateway) {

    fun hasPermission(): Boolean = try {
        gateway.hasPermission()
    } catch (_: SecurityException) {
        false
    }

    fun listCalendars(): CalendarResult<List<CalendarInfo>> = guardCalendar {
        if (!gateway.hasPermission()) return@guardCalendar permissionDenied()
        val cursor = gateway.queryCalendars(
            projection = CALENDAR_PROJECTION,
            selection = null,
            args = null,
            sort = "${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} ASC, ${CalendarContract.Calendars._ID} ASC",
        ) ?: throw CalendarGatewayUnavailable()
        val result = ArrayList<CalendarInfo>()
        cursor.use {
            while (it.moveToNext()) {
                val color = if (it.isNull(CalendarContract.Calendars.CALENDAR_COLOR)) {
                    null
                } else {
                    it.getLong(CalendarContract.Calendars.CALENDAR_COLOR).toInt()
                }
                result += CalendarInfo(
                    id = it.getLong(CalendarContract.Calendars._ID),
                    displayName = it.getString(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME).orEmpty(),
                    accountName = it.getStringOrNull(CalendarContract.Calendars.ACCOUNT_NAME),
                    accountType = it.getStringOrNull(CalendarContract.Calendars.ACCOUNT_TYPE),
                    timeZone = it.getStringOrNull(CalendarContract.Calendars.CALENDAR_TIME_ZONE),
                    visible = it.getInt(CalendarContract.Calendars.VISIBLE) != 0,
                    color = color,
                )
            }
        }
        CalendarResult.Success(result)
    }

    fun queryEvents(query: CalendarQuery): CalendarResult<List<CalendarEventInstance>> = guardCalendar {
        if (query.fromTime >= query.toTime) {
            return@guardCalendar invalidArgument("fromTime 必须小于 toTime")
        }
        if (query.limit != null && query.limit <= 0) {
            return@guardCalendar invalidArgument("limit 必须为正整数")
        }
        if (query.calendarIds != null && query.calendarIds.any { it < 0 }) {
            return@guardCalendar invalidArgument("calendarIds 不能包含负数")
        }
        if (!gateway.hasPermission()) return@guardCalendar permissionDenied()
        if (query.calendarIds != null && query.calendarIds.isEmpty()) {
            return@guardCalendar CalendarResult.Success(emptyList())
        }

        val selection = StringBuilder()
        val args = ArrayList<String>()
        fun addClause(clause: String) {
            if (selection.isNotEmpty()) selection.append(" AND ")
            selection.append(clause)
        }

        // 事件与查询区间有交集才返回：结束时间必须晚于起点，开始时间必须早于终点（左闭右开）。
        addClause("${CalendarContract.Instances.BEGIN} < ?")
        args += query.toTime.toString()
        addClause("${CalendarContract.Instances.END} > ?")
        args += query.fromTime.toString()

        if (query.visibleOnly) {
            addClause("${CalendarContract.Instances.VISIBLE} = 1")
        }
        if (!query.includeAllDay) {
            addClause("${CalendarContract.Instances.ALL_DAY} = 0")
        }
        if (!query.includeCanceled) {
            addClause(
                "(${CalendarContract.Instances.STATUS} IS NULL OR " +
                    "${CalendarContract.Instances.STATUS} != ?)"
            )
            args += CalendarContract.Events.STATUS_CANCELED.toString()
        }
        query.calendarIds?.let { ids ->
            val placeholders = ids.joinToString(",") { "?" }
            addClause("${CalendarContract.Instances.CALENDAR_ID} IN ($placeholders)")
            ids.forEach { args += it.toString() }
        }
        val keyword = query.keyword?.trim().orEmpty()
        if (keyword.isNotEmpty()) {
            val pattern = likePattern(keyword)
            addClause(
                "(${CalendarContract.Instances.TITLE} LIKE ? ESCAPE '\\' OR " +
                    "${CalendarContract.Instances.DESCRIPTION} LIKE ? ESCAPE '\\' OR " +
                    "${CalendarContract.Instances.EVENT_LOCATION} LIKE ? ESCAPE '\\')"
            )
            repeat(3) { args += pattern }
        }

        val cursor = gateway.queryInstances(
            fromTime = query.fromTime,
            toTime = query.toTime,
            projection = INSTANCE_PROJECTION,
            selection = selection.toString(),
            args = args,
            sort = "${CalendarContract.Instances.BEGIN} ASC, ${CalendarContract.Instances.EVENT_ID} ASC",
        ) ?: throw CalendarGatewayUnavailable()

        val result = ArrayList<CalendarEventInstance>()
        cursor.use {
            while (it.moveToNext()) {
                if (query.limit != null && result.size >= query.limit) break
                result += CalendarEventInstance(
                    eventId = it.getLong(CalendarContract.Instances.EVENT_ID),
                    calendarId = it.getLong(CalendarContract.Instances.CALENDAR_ID),
                    title = it.getStringOrNull(CalendarContract.Instances.TITLE),
                    description = it.getStringOrNull(CalendarContract.Instances.DESCRIPTION),
                    location = it.getStringOrNull(CalendarContract.Instances.EVENT_LOCATION),
                    timeZone = it.getStringOrNull(CalendarContract.Instances.EVENT_TIMEZONE),
                    status = eventStatus(it),
                    allDay = it.getInt(CalendarContract.Instances.ALL_DAY) != 0,
                    beginTime = it.getLong(CalendarContract.Instances.BEGIN),
                    endTime = it.getLong(CalendarContract.Instances.END),
                )
            }
        }
        CalendarResult.Success(result)
    }

    fun getEvent(eventId: Long): CalendarResult<CalendarEvent> = guardCalendar {
        if (eventId <= 0) return@guardCalendar invalidArgument("eventId 必须为正整数")
        if (!gateway.hasPermission()) return@guardCalendar permissionDenied()
        val cursor = gateway.queryEvent(eventId, EVENT_PROJECTION) ?: throw CalendarGatewayUnavailable()
        cursor.use {
            if (!it.moveToNext()) return@guardCalendar notFound("未找到日历事件")
            val event = CalendarEvent(
                eventId = it.getLong(CalendarContract.Events._ID),
                calendarId = it.getLong(CalendarContract.Events.CALENDAR_ID),
                title = it.getStringOrNull(CalendarContract.Events.TITLE),
                description = it.getStringOrNull(CalendarContract.Events.DESCRIPTION),
                location = it.getStringOrNull(CalendarContract.Events.EVENT_LOCATION),
                timeZone = it.getStringOrNull(CalendarContract.Events.EVENT_TIMEZONE),
                status = eventStatus(it),
                allDay = it.getInt(CalendarContract.Events.ALL_DAY) != 0,
                startTime = if (it.isNull(CalendarContract.Events.DTSTART)) {
                    0L
                } else {
                    it.getLong(CalendarContract.Events.DTSTART)
                },
                endTime = it.getLongOrNull(CalendarContract.Events.DTEND),
                duration = it.getStringOrNull(CalendarContract.Events.DURATION),
                recurrenceRule = it.getStringOrNull(CalendarContract.Events.RRULE),
                organizer = it.getStringOrNull(CalendarContract.Events.ORGANIZER),
            )
            CalendarResult.Success(event)
        }
    }

    fun getReminders(eventId: Long): CalendarResult<List<CalendarReminder>> = guardCalendar {
        if (eventId <= 0) return@guardCalendar invalidArgument("eventId 必须为正整数")
        if (!gateway.hasPermission()) return@guardCalendar permissionDenied()
        val cursor = gateway.queryReminders(eventId, REMINDER_PROJECTION) ?: throw CalendarGatewayUnavailable()
        val result = ArrayList<CalendarReminder>()
        cursor.use {
            while (it.moveToNext()) {
                result += CalendarReminder(
                    minutes = it.getInt(CalendarContract.Reminders.MINUTES),
                    method = when (it.getInt(CalendarContract.Reminders.METHOD)) {
                        CalendarContract.Reminders.METHOD_DEFAULT -> "default"
                        CalendarContract.Reminders.METHOD_ALERT -> "alert"
                        CalendarContract.Reminders.METHOD_EMAIL -> "email"
                        CalendarContract.Reminders.METHOD_SMS -> "sms"
                        CalendarContract.Reminders.METHOD_ALARM -> "alarm"
                        else -> "unknown"
                    },
                )
            }
        }
        result.sortWith(compareBy<CalendarReminder> { it.minutes }.thenBy { it.method })
        CalendarResult.Success(result)
    }

    fun getAttendees(eventId: Long): CalendarResult<List<CalendarAttendee>> = guardCalendar {
        if (eventId <= 0) return@guardCalendar invalidArgument("eventId 必须为正整数")
        if (!gateway.hasPermission()) return@guardCalendar permissionDenied()
        val cursor = gateway.queryAttendees(eventId, ATTENDEE_PROJECTION) ?: throw CalendarGatewayUnavailable()
        val result = ArrayList<CalendarAttendee>()
        cursor.use {
            while (it.moveToNext()) {
                result += CalendarAttendee(
                    name = it.getStringOrNull(CalendarContract.Attendees.ATTENDEE_NAME),
                    email = it.getStringOrNull(CalendarContract.Attendees.ATTENDEE_EMAIL),
                    relationship = attendeeRelationship(it),
                    responseStatus = attendeeStatus(it),
                )
            }
        }
        CalendarResult.Success(result)
    }

    private fun eventStatus(row: CalendarRowCursor): String? {
        if (row.isNull(CalendarContract.Events.STATUS)) return null
        return when (row.getInt(CalendarContract.Events.STATUS)) {
            CalendarContract.Events.STATUS_TENTATIVE -> "tentative"
            CalendarContract.Events.STATUS_CONFIRMED -> "confirmed"
            CalendarContract.Events.STATUS_CANCELED -> "canceled"
            else -> null
        }
    }

    private fun attendeeRelationship(row: CalendarRowCursor): String? {
        if (row.isNull(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP)) return null
        return when (row.getInt(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP)) {
            CalendarContract.Attendees.RELATIONSHIP_NONE -> "none"
            CalendarContract.Attendees.RELATIONSHIP_ATTENDEE -> "attendee"
            CalendarContract.Attendees.RELATIONSHIP_ORGANIZER -> "organizer"
            CalendarContract.Attendees.RELATIONSHIP_PERFORMER -> "performer"
            CalendarContract.Attendees.RELATIONSHIP_SPEAKER -> "speaker"
            else -> null
        }
    }

    private fun attendeeStatus(row: CalendarRowCursor): String? {
        if (row.isNull(CalendarContract.Attendees.ATTENDEE_STATUS)) return null
        return when (row.getInt(CalendarContract.Attendees.ATTENDEE_STATUS)) {
            CalendarContract.Attendees.ATTENDEE_STATUS_NONE -> "none"
            CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> "accepted"
            CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> "declined"
            CalendarContract.Attendees.ATTENDEE_STATUS_INVITED -> "invited"
            CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> "tentative"
            else -> null
        }
    }

    private fun CalendarRowCursor.getStringOrNull(column: String): String? =
        if (isNull(column)) null else getString(column)

    private fun CalendarRowCursor.getLongOrNull(column: String): Long? =
        if (isNull(column)) null else getLong(column)

    private inline fun <T> guardCalendar(block: () -> CalendarResult<T>): CalendarResult<T> = try {
        block()
    } catch (_: CalendarGatewayUnavailable) {
        CalendarResult.Failure(CalendarErrorCode.UNAVAILABLE, "日历提供程序当前不可用")
    } catch (_: SecurityException) {
        permissionDenied()
    } catch (e: IllegalArgumentException) {
        invalidArgument(e.message ?: "参数错误")
    } catch (e: Exception) {
        CalendarResult.Failure(CalendarErrorCode.PROVIDER_ERROR, e.message ?: "读取日历时发生错误")
    }

    private fun permissionDenied() = CalendarResult.Failure(
        CalendarErrorCode.PERMISSION_DENIED,
        "没有读取日历的权限",
    )

    private fun invalidArgument(message: String) = CalendarResult.Failure(
        CalendarErrorCode.INVALID_ARGUMENT,
        message,
    )

    private fun notFound(message: String) = CalendarResult.Failure(
        CalendarErrorCode.NOT_FOUND,
        message,
    )

    private class CalendarGatewayUnavailable : Exception()

    companion object {
        private val CALENDAR_PROJECTION = listOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.CALENDAR_TIME_ZONE,
            CalendarContract.Calendars.VISIBLE,
            CalendarContract.Calendars.CALENDAR_COLOR,
        )

        private val INSTANCE_PROJECTION = listOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.EVENT_TIMEZONE,
            CalendarContract.Instances.STATUS,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
        )

        private val EVENT_PROJECTION = listOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.CALENDAR_ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DESCRIPTION,
            CalendarContract.Events.EVENT_LOCATION,
            CalendarContract.Events.EVENT_TIMEZONE,
            CalendarContract.Events.STATUS,
            CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.DURATION,
            CalendarContract.Events.RRULE,
            CalendarContract.Events.ORGANIZER,
        )

        private val REMINDER_PROJECTION = listOf(
            CalendarContract.Reminders.MINUTES,
            CalendarContract.Reminders.METHOD,
        )

        private val ATTENDEE_PROJECTION = listOf(
            CalendarContract.Attendees.ATTENDEE_NAME,
            CalendarContract.Attendees.ATTENDEE_EMAIL,
            CalendarContract.Attendees.ATTENDEE_RELATIONSHIP,
            CalendarContract.Attendees.ATTENDEE_STATUS,
        )

        // LIKE 中的 %、_ 和转义符按字面量匹配，避免用户输入变成通配符。
        private fun likePattern(keyword: String): String = buildString {
            append('%')
            for (c in keyword) {
                if (c == '\\' || c == '%' || c == '_') append('\\')
                append(c)
            }
            append('%')
        }
    }
}
