package io.github.djasdh.hermes_go.offline.providers

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract

/**
 * 真实 Android 日历提供程序适配器：使用 Context 的 ContentResolver 查询 CalendarContract。
 * 每次调用独立查询并返回包装后的游标，不保存连接或查询结果。
 */
class AndroidCalendarGateway(context: Context) : CalendarContentGateway {
    private val appContext = context.applicationContext ?: context
    private val resolver = appContext.contentResolver

    override fun hasPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override fun queryCalendars(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): CalendarRowCursor? = query(
        CalendarContract.Calendars.CONTENT_URI,
        projection,
        selection,
        args,
        sort,
    )

    override fun queryInstances(
        fromTime: Long,
        toTime: Long,
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): CalendarRowCursor? {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, fromTime)
            ContentUris.appendId(this, toTime)
        }.build()
        return query(uri, projection, selection, args, sort)
    }

    override fun queryEvent(eventId: Long, projection: List<String>): CalendarRowCursor? = query(
        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
        projection,
        null,
        null,
        null,
    )

    override fun queryReminders(eventId: Long, projection: List<String>): CalendarRowCursor? =
        CalendarContract.Reminders.query(resolver, eventId, projection.toTypedArray())
            ?.let(::AndroidCalendarRowCursor)

    override fun queryAttendees(eventId: Long, projection: List<String>): CalendarRowCursor? =
        CalendarContract.Attendees.query(resolver, eventId, projection.toTypedArray())
            ?.let(::AndroidCalendarRowCursor)

    private fun query(
        uri: Uri,
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): CalendarRowCursor? = resolver.query(
        uri,
        projection.toTypedArray(),
        selection,
        args?.toTypedArray(),
        sort,
    )?.let(::AndroidCalendarRowCursor)
}

/** 将 Android Cursor 包装为模块内部的行游标；关闭由调用方负责。 */
private class AndroidCalendarRowCursor(private val cursor: Cursor) : CalendarRowCursor {
    override fun moveToNext(): Boolean = cursor.moveToNext()

    override fun isNull(column: String): Boolean = cursor.isNull(index(column))

    override fun getString(column: String): String? =
        if (cursor.isNull(index(column))) null else cursor.getString(index(column))

    override fun getLong(column: String): Long = cursor.getLong(index(column))

    override fun getInt(column: String): Int = cursor.getInt(index(column))

    override fun close() = cursor.close()

    private fun index(column: String): Int = cursor.getColumnIndexOrThrow(column)
}
