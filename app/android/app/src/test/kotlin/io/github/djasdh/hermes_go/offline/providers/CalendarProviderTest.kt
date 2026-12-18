package io.github.djasdh.hermes_go.offline.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarProviderTest {
    private class FakeCursor(private val rows: List<Map<String, Any?>>) : CalendarRowCursor {
        private var index = -1
        var closed = false

        override fun moveToNext(): Boolean {
            index++
            return index < rows.size
        }

        override fun isNull(column: String): Boolean = rows[index][column] == null
        override fun getString(column: String): String? = rows[index][column] as? String
        override fun getLong(column: String): Long = (rows[index][column] as? Number)?.toLong() ?: 0L
        override fun getInt(column: String): Int = (rows[index][column] as? Number)?.toInt() ?: 0
        override fun close() {
            closed = true
        }
    }

    private class FakeGateway : CalendarContentGateway {
        var permitted = true
        var calendarRows: List<Map<String, Any?>>? = emptyList()
        var instanceRows: List<Map<String, Any?>>? = emptyList()
        var eventRows: List<Map<String, Any?>>? = emptyList()
        var reminderRows: List<Map<String, Any?>>? = emptyList()
        var attendeeRows: List<Map<String, Any?>>? = emptyList()
        var failInstances: RuntimeException? = null
        var permissionFailure: RuntimeException? = null
        var lastCursor: FakeCursor? = null
        var instanceQueryCount = 0
        var lastSelection: String? = null
        var lastArgs: List<String>? = null
        var lastSort: String? = null
        var lastProjection: List<String>? = null

        override fun hasPermission(): Boolean {
            permissionFailure?.let { throw it }
            return permitted
        }

        private fun cursorOrNull(rows: List<Map<String, Any?>>?): CalendarRowCursor? {
            val cursor = rows?.let(::FakeCursor) ?: return null
            lastCursor = cursor
            return cursor
        }

        override fun queryCalendars(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): CalendarRowCursor? = cursorOrNull(calendarRows)

        override fun queryInstances(
            fromTime: Long,
            toTime: Long,
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): CalendarRowCursor? {
            instanceQueryCount++
            lastSelection = selection
            lastArgs = args
            lastSort = sort
            lastProjection = projection
            failInstances?.let { throw it }
            return cursorOrNull(instanceRows)
        }

        override fun queryEvent(eventId: Long, projection: List<String>): CalendarRowCursor? =
            cursorOrNull(eventRows)

        override fun queryReminders(eventId: Long, projection: List<String>): CalendarRowCursor? =
            cursorOrNull(reminderRows)

        override fun queryAttendees(eventId: Long, projection: List<String>): CalendarRowCursor? =
            cursorOrNull(attendeeRows)
    }

    @Test
    fun listCalendarsMapsFieldsAndClosesCursor() {
        val gateway = FakeGateway().apply {
            calendarRows = listOf(
                mapOf(
                    "_id" to 3L,
                    "calendar_displayName" to "工作日历",
                    "account_name" to "me@example.com",
                    "account_type" to "com.android.exchange",
                    "calendar_timezone" to "Asia/Shanghai",
                    "visible" to 1,
                    "calendar_color" to 0xFF3366,
                ),
                mapOf(
                    "_id" to 4L,
                    "calendar_displayName" to "节假日",
                    "account_name" to null,
                    "account_type" to null,
                    "calendar_timezone" to null,
                    "visible" to 0,
                    "calendar_color" to null,
                ),
            )
        }
        val result = CalendarProvider(gateway).listCalendars()
        val calendars = (result as CalendarResult.Success).value
        assertEquals(2, calendars.size)
        assertEquals(
            CalendarInfo(3L, "工作日历", "me@example.com", "com.android.exchange", "Asia/Shanghai", true, 0xFF3366),
            calendars[0],
        )
        assertEquals(CalendarInfo(4L, "节假日", null, null, null, false, null), calendars[1])
        assertTrue(gateway.lastCursor!!.closed)
    }

    @Test
    fun queryEventsBuildsFiltersMapsInstancesAndHonorsLimit() {
        val gateway = FakeGateway().apply {
            instanceRows = listOf(
                mapOf(
                    "event_id" to 11L,
                    "calendar_id" to 7L,
                    "title" to "评审",
                    "description" to null,
                    "eventLocation" to "三号会议室",
                    "eventTimezone" to "Asia/Shanghai",
                    "eventStatus" to 1,
                    "allDay" to 0,
                    "begin" to 120L,
                    "end" to 180L,
                ),
                mapOf(
                    "event_id" to 12L,
                    "calendar_id" to 8L,
                    "title" to "休假",
                    "description" to "全天",
                    "eventLocation" to null,
                    "eventTimezone" to "UTC",
                    "eventStatus" to null,
                    "allDay" to 1,
                    "begin" to 1704067200000L,
                    "end" to 1704153600000L,
                ),
                mapOf(
                    "event_id" to 13L,
                    "calendar_id" to 8L,
                    "title" to "超出 limit",
                    "description" to null,
                    "eventLocation" to null,
                    "eventTimezone" to null,
                    "eventStatus" to 1,
                    "allDay" to 0,
                    "begin" to 150L,
                    "end" to 160L,
                ),
            )
        }
        val query = CalendarQuery(
            fromTime = 100L,
            toTime = 200L,
            calendarIds = listOf(7L, 8L),
            keyword = " 50%_x ",
            includeAllDay = false,
            includeCanceled = false,
            visibleOnly = true,
            limit = 2,
        )
        val result = CalendarProvider(gateway).queryEvents(query) as CalendarResult.Success
        assertEquals(2, result.value.size)

        val selection = gateway.lastSelection.orEmpty()
        assertTrue(selection.contains("begin < ?"))
        assertTrue(selection.contains("end > ?"))
        assertTrue(selection.contains("visible = 1"))
        assertTrue(selection.contains("allDay = 0"))
        assertTrue(selection.contains("eventStatus != ?"))
        assertTrue(selection.contains("calendar_id IN (?,?)"))
        assertTrue(selection.contains("title LIKE ? ESCAPE '\\'"))
        assertTrue(selection.contains("description LIKE ? ESCAPE '\\'"))
        assertTrue(selection.contains("eventLocation LIKE ? ESCAPE '\\'"))
        assertEquals(
            listOf("200", "100", "2", "7", "8", "%50\\%\\_x%", "%50\\%\\_x%", "%50\\%\\_x%"),
            gateway.lastArgs,
        )
        assertTrue(gateway.lastSort.orEmpty().contains("begin ASC"))

        val first = result.value[0]
        assertEquals(11L, first.eventId)
        assertEquals(7L, first.calendarId)
        assertEquals("评审", first.title)
        assertNull(first.description)
        assertEquals("三号会议室", first.location)
        assertEquals("confirmed", first.status)
        assertFalse(first.allDay)
        assertEquals(120L, first.beginTime)
        assertEquals(180L, first.endTime)

        val allDay = result.value[1]
        assertTrue(allDay.allDay)
        assertEquals(1704067200000L, allDay.beginTime)
        assertEquals(1704153600000L, allDay.endTime)
        assertNull(allDay.status)
        assertTrue(gateway.lastCursor!!.closed)
    }

    @Test
    fun emptyCalendarFilterReturnsEmptyWithoutQueryingProvider() {
        val gateway = FakeGateway()
        val result = CalendarProvider(gateway).queryEvents(
            CalendarQuery(fromTime = 1L, toTime = 2L, calendarIds = emptyList())
        )
        assertTrue(result is CalendarResult.Success)
        assertTrue((result as CalendarResult.Success).value.isEmpty())
        assertEquals(0, gateway.instanceQueryCount)
    }

    @Test
    fun getEventRemindersAndAttendeesMapFields() {
        val gateway = FakeGateway().apply {
            eventRows = listOf(
                mapOf(
                    "_id" to 42L,
                    "calendar_id" to 7L,
                    "title" to "周会",
                    "description" to "讨论离线检索",
                    "eventLocation" to "线上",
                    "eventTimezone" to "Asia/Shanghai",
                    "eventStatus" to 1,
                    "allDay" to 0,
                    "dtstart" to 1000L,
                    "dtend" to null,
                    "duration" to "P1H",
                    "rrule" to "FREQ=WEEKLY;COUNT=3",
                    "organizer" to "boss@example.com",
                )
            )
            reminderRows = listOf(
                mapOf("minutes" to 10, "method" to 1),
                mapOf("minutes" to 5, "method" to 0),
                mapOf("minutes" to 15, "method" to 2),
            )
            attendeeRows = listOf(
                mapOf(
                    "attendeeName" to "张三",
                    "attendeeEmail" to "zhang@example.com",
                    "attendeeRelationship" to 2,
                    "attendeeStatus" to 1,
                ),
                mapOf(
                    "attendeeName" to null,
                    "attendeeEmail" to "li@example.com",
                    "attendeeRelationship" to 0,
                    "attendeeStatus" to 2,
                ),
                mapOf(
                    "attendeeName" to "王五",
                    "attendeeEmail" to null,
                    "attendeeRelationship" to null,
                    "attendeeStatus" to null,
                ),
            )
        }
        val provider = CalendarProvider(gateway)

        val event = (provider.getEvent(42L) as CalendarResult.Success).value
        assertEquals(42L, event.eventId)
        assertEquals("P1H", event.duration)
        assertEquals("FREQ=WEEKLY;COUNT=3", event.recurrenceRule)
        assertEquals("boss@example.com", event.organizer)
        assertNull(event.endTime)
        assertEquals(1000L, event.startTime)

        val reminders = (provider.getReminders(42L) as CalendarResult.Success).value
        assertEquals(
            listOf(
                CalendarReminder(5, "default"),
                CalendarReminder(10, "alert"),
                CalendarReminder(15, "email"),
            ),
            reminders,
        )

        val attendees = (provider.getAttendees(42L) as CalendarResult.Success).value
        assertEquals(
            CalendarAttendee("张三", "zhang@example.com", "organizer", "accepted"),
            attendees[0],
        )
        assertEquals(
            CalendarAttendee(null, "li@example.com", "none", "declined"),
            attendees[1],
        )
        assertEquals(CalendarAttendee("王五", null, null, null), attendees[2])
    }

    @Test
    fun failuresAreDistinguishable() {
        val denied = FakeGateway().apply { permitted = false }
        assertEquals(
            CalendarErrorCode.PERMISSION_DENIED,
            (CalendarProvider(denied).listCalendars() as CalendarResult.Failure).code,
        )
        assertEquals(
            CalendarErrorCode.PERMISSION_DENIED,
            (CalendarProvider(denied).getEvent(1L) as CalendarResult.Failure).code,
        )

        val provider = CalendarProvider(FakeGateway())
        assertEquals(
            CalendarErrorCode.INVALID_ARGUMENT,
            (provider.queryEvents(CalendarQuery(fromTime = 10L, toTime = 10L)) as CalendarResult.Failure).code,
        )
        assertEquals(
            CalendarErrorCode.INVALID_ARGUMENT,
            (provider.queryEvents(CalendarQuery(fromTime = 1L, toTime = 2L, limit = 0)) as CalendarResult.Failure).code,
        )
        assertEquals(
            CalendarErrorCode.INVALID_ARGUMENT,
            (provider.getEvent(0L) as CalendarResult.Failure).code,
        )
        assertEquals(
            CalendarErrorCode.INVALID_ARGUMENT,
            (provider.getReminders(-1L) as CalendarResult.Failure).code,
        )

        val missing = FakeGateway().apply { eventRows = emptyList() }
        assertEquals(
            CalendarErrorCode.NOT_FOUND,
            (CalendarProvider(missing).getEvent(9L) as CalendarResult.Failure).code,
        )

        val unavailable = FakeGateway().apply { instanceRows = null }
        assertEquals(
            CalendarErrorCode.UNAVAILABLE,
            (CalendarProvider(unavailable).queryEvents(CalendarQuery(1L, 2L)) as CalendarResult.Failure).code,
        )

        val forbidden = FakeGateway().apply { failInstances = SecurityException("denied") }
        assertEquals(
            CalendarErrorCode.PERMISSION_DENIED,
            (CalendarProvider(forbidden).queryEvents(CalendarQuery(1L, 2L)) as CalendarResult.Failure).code,
        )

        val broken = FakeGateway().apply { failInstances = IllegalStateException("provider broke") }
        assertEquals(
            CalendarErrorCode.PROVIDER_ERROR,
            (CalendarProvider(broken).queryEvents(CalendarQuery(1L, 2L)) as CalendarResult.Failure).code,
        )
    }

    @Test
    fun hasPermissionReturnsFalseOnSecurityException() {
        val gateway = FakeGateway().apply { permissionFailure = SecurityException("denied") }
        val provider = CalendarProvider(gateway)
        assertFalse(provider.hasPermission())
        assertEquals(
            CalendarErrorCode.PERMISSION_DENIED,
            (provider.listCalendars() as CalendarResult.Failure).code,
        )
    }
}
