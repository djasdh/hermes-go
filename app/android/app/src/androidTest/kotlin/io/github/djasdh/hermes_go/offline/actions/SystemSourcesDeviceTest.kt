package io.github.djasdh.hermes_go.offline.actions

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.test.InstrumentationTestCase

/** 仅在隔离设备使用。写入时借用测试权限，读取始终使用应用本身的授权。 */
@Suppress("DEPRECATION")
class SystemSourcesDeviceTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private fun call(name: String, action: String, vararg args: Pair<String, Any?>) =
        PhoneActions.call(context, name, mapOf("action" to action, *args))

    fun testCalendarToAttendee() {
        val token = "phone-${System.nanoTime()}"
        val email = "$token@example.invalid"
        val resolver = context.contentResolver
        val automation = instrumentation.uiAutomation
        fun <T> write(block: () -> T): T {
            automation.adoptShellPermissionIdentity(Manifest.permission.WRITE_CALENDAR)
            return try { block() } finally { automation.dropShellPermissionIdentity() }
        }
        val uri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, token)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val calendar = write { checkNotNull(resolver.insert(uri, ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, token)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, token)
            put(Calendars.CALENDAR_DISPLAY_NAME, token)
            put(Calendars.OWNER_ACCOUNT, token)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
        })) }
        val id = ContentUris.parseId(calendar)
        val start = 1797667200000L
        try {
            write {
                val event = checkNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
                    put(Events.CALENDAR_ID, id)
                    put(Events.TITLE, token)
                    put(Events.DTSTART, start)
                    put(Events.DTEND, start + 3600000L)
                    put(Events.EVENT_TIMEZONE, "UTC")
                }))
                checkNotNull(resolver.insert(Attendees.CONTENT_URI, ContentValues().apply {
                    put(Attendees.EVENT_ID, ContentUris.parseId(event))
                    put(Attendees.ATTENDEE_EMAIL, email)
                    put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
                    put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
                    put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_ACCEPTED)
                }))
            }
            val page = call("calendar_list", "events", "from_time" to start, "to_time" to start + 7200000L,
                "calendar_ids" to listOf(id))
            val event = (page["items"] as List<*>).single() as Map<*, *>
            assertEquals(token, event["title"])
            val guests = call("calendar_list", "attendees", "resource" to event["resource"])
            assertTrue((guests["items"] as List<*>).any { (it as Map<*, *>)["email"] == email })
        } finally {
            write { assertEquals(1, resolver.delete(ContentUris.withAppendedId(uri, id), null, null)) }
        }
    }

    fun testLiveNotificationHistory() {
        val token = "phone-${System.nanoTime()}"
        val manager = context.getSystemService(NotificationManager::class.java)
        fun await(check: () -> Boolean) {
            repeat(100) { if (check()) return else Thread.sleep(100) }
            fail("未收到预期通知回调")
        }
        fun rows() = (call("notifications", "list", "keyword" to token)["items"] as List<*>).filterIsInstance<Map<*, *>>()
        await { call("notifications", "status")["connected"] == true }
        manager.createNotificationChannel(NotificationChannel(token, token, NotificationManager.IMPORTANCE_LOW))
        fun post(text: String) = manager.notify(token, 1, Notification.Builder(context, token)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(token).setContentText(text).build())
        try {
            post("第一条")
            await { rows().singleOrNull()?.get("text") == "第一条" }
            val first = rows().single()
            post("第二条")
            await { rows().singleOrNull()?.get("text") == "第二条" }
            assertEquals(first["ref"], rows().single()["ref"])
            assertFalse(first["version"] == rows().single()["version"])
            manager.cancel(token, 1)
            await { rows().singleOrNull()?.get("state") == "removed" }
            assertEquals("第二条", rows().single()["text"])
        } finally {
            manager.cancel(token, 1)
            manager.deleteNotificationChannel(token)
            rows().forEach { call("notifications", "delete", "resource" to it["ref"]) }
        }
        assertTrue(rows().isEmpty())
    }
}
