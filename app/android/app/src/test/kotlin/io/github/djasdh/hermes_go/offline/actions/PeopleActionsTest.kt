package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.providers.CalendarContentGateway
import io.github.djasdh.hermes_go.offline.providers.CalendarRowCursor
import io.github.djasdh.hermes_go.offline.providers.ContactsContentGateway
import io.github.djasdh.hermes_go.offline.providers.ContactsRowCursor
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.ZoneId
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeopleActionsTest {
    private class FakeCalendarCursor(private val rows: List<Map<String, Any?>>) : CalendarRowCursor {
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

    private class FakeCalendarGateway : CalendarContentGateway {
        var permitted = true
        var instanceRows: List<Map<String, Any?>>? = emptyList()
        var eventRows: List<Map<String, Any?>>? = emptyList()
        var reminderRows: List<Map<String, Any?>>? = emptyList()
        var attendeeRows: List<Map<String, Any?>>? = emptyList()
        var lastFromTime: Long? = null
        var lastToTime: Long? = null
        var lastSelection: String? = null
        var lastArgs: List<String>? = null
        var queryCount = 0

        override fun hasPermission(): Boolean = permitted

        override fun queryCalendars(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): CalendarRowCursor? = FakeCalendarCursor(emptyList())

        override fun queryInstances(
            fromTime: Long,
            toTime: Long,
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): CalendarRowCursor? {
            queryCount++
            lastFromTime = fromTime
            lastToTime = toTime
            lastSelection = selection
            lastArgs = args
            return instanceRows?.let(::FakeCalendarCursor)
        }

        override fun queryEvent(eventId: Long, projection: List<String>): CalendarRowCursor? =
            eventRows?.let(::FakeCalendarCursor)

        override fun queryReminders(eventId: Long, projection: List<String>): CalendarRowCursor? =
            reminderRows?.let(::FakeCalendarCursor)

        override fun queryAttendees(eventId: Long, projection: List<String>): CalendarRowCursor? =
            attendeeRows?.let(::FakeCalendarCursor)
    }

    private class FakeContactsCursor(private val rows: List<Map<String, Any?>>) : ContactsRowCursor {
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

    private class FakeContactsGateway : ContactsContentGateway {
        var permitted = true
        var contactsResponder: (String?, List<String>?, String?) -> List<Map<String, Any?>>? =
            { _, _, _ -> emptyList() }
        var dataResponder: (String?, List<String>?, String?) -> List<Map<String, Any?>>? =
            { _, _, _ -> emptyList() }
        var phoneResponder: (String) -> List<Map<String, Any?>>? = { emptyList() }
        var lookupResponder: (String) -> List<Map<String, Any?>>? = { emptyList() }
        var photoResponder: (String) -> InputStream? = { null }
        var lastPhone: String? = null
        val lookedUpKeys = mutableListOf<String>()
        var lastContactsSelection: String? = null
        var lastContactsArgs: List<String>? = null
        var lastDataSelection: String? = null
        var lastDataArgs: List<String>? = null

        override fun hasPermission(): Boolean = permitted

        override fun queryContacts(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): ContactsRowCursor? {
            lastContactsSelection = selection
            lastContactsArgs = args
            return contactsResponder(selection, args, sort)?.let(::FakeContactsCursor)
        }

        override fun queryData(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): ContactsRowCursor? {
            lastDataSelection = selection
            lastDataArgs = args
            return dataResponder(selection, args, sort)?.let(::FakeContactsCursor)
        }

        override fun queryPhoneMatches(
            phone: String,
            projection: List<String>,
        ): ContactsRowCursor? {
            lastPhone = phone
            return phoneResponder(phone)?.let(::FakeContactsCursor)
        }

        override fun lookupContact(lookupKey: String, projection: List<String>): ContactsRowCursor? {
            lookedUpKeys += lookupKey
            return lookupResponder(lookupKey)?.let(::FakeContactsCursor)
        }

        override fun openPhoto(lookupKey: String): InputStream? = photoResponder(lookupKey)
    }

    private fun summaryRow(
        id: Long,
        lookupKey: String,
        name: String?,
        photo: String? = null,
        hasPhone: Int = 1,
        starred: Int = 0,
        updatedAt: Long? = 1_700_000_000_000L,
    ): Map<String, Any?> = mapOf(
        "_id" to id,
        "lookup" to lookupKey,
        "display_name" to name,
        "photo_uri" to photo,
        "has_phone_number" to hasPhone,
        "starred" to starred,
        "contact_last_updated_timestamp" to updatedAt,
    )

    private fun instanceRow(
        eventId: Long,
        calendarId: Long,
        title: String?,
        begin: Long,
        end: Long,
        allDay: Int = 0,
        status: Int? = 1,
        description: String? = null,
        location: String? = null,
        zone: String? = "Asia/Shanghai",
    ): Map<String, Any?> = mapOf(
        "event_id" to eventId,
        "calendar_id" to calendarId,
        "title" to title,
        "description" to description,
        "eventLocation" to location,
        "eventTimezone" to zone,
        "eventStatus" to status,
        "allDay" to allDay,
        "begin" to begin,
        "end" to end,
    )

    private fun eventRow(
        eventId: Long,
        calendarId: Long,
        title: String?,
        start: Long,
        end: Long?,
        allDay: Int = 0,
        rrule: String? = null,
        organizer: String? = null,
        description: String? = null,
        location: String? = null,
    ): Map<String, Any?> = mapOf(
        "_id" to eventId,
        "calendar_id" to calendarId,
        "title" to title,
        "description" to description,
        "eventLocation" to location,
        "eventTimezone" to "Asia/Shanghai",
        "eventStatus" to 1,
        "allDay" to allDay,
        "dtstart" to start,
        "dtend" to end,
        "duration" to null,
        "rrule" to rrule,
        "organizer" to organizer,
    )

    private fun people(
        calendar: FakeCalendarGateway = FakeCalendarGateway(),
        contacts: FakeContactsGateway = FakeContactsGateway(),
    ): PeopleActions = PeopleActions(
        calendarGateway = calendar,
        contactsGateway = contacts,
        zoneId = ZoneId.of("Asia/Shanghai"),
        clock = { 1_700_000_100_000L },
    )

    private fun resource(item: Map<*, *>): Map<*, *> = item["resource"] as Map<*, *>

    @Test
    fun calendarEventsPaginateAndDistinguishRecurringInstances() {
        val begin1 = 1_797_609_600_000L // 2026-12-19T00:00:00+08:00
        val begin2 = begin1 + 12 * 3_600_000L
        val calendar = FakeCalendarGateway().apply {
            instanceRows = listOf(
                instanceRow(42L, 7L, "项目评审", begin1 - 24 * 3_600_000L, begin1 - 23 * 3_600_000L),
                instanceRow(42L, 7L, "项目评审", begin1, begin1 + 3_600_000L),
                instanceRow(42L, 7L, "项目评审", begin2, begin2 + 3_600_000L),
            )
        }
        val actions = people(calendar)

        val page = actions.call(
            "calendar_list",
            mapOf(
                "action" to "events",
                "start_date" to "2026-12-19",
                "end_date" to "2026-12-20",
                "limit" to 1,
            ),
        )
        assertEquals(setOf("items", "next_cursor"), page.keys)
        val items = page["items"] as List<*>
        assertEquals(1, items.size)
        assertEquals("offset:1", page["next_cursor"])
        val first = items[0] as Map<*, *>
        assertEquals("resource", first.keys.first())
        val firstResource = resource(first)
        assertEquals("event", firstResource["kind"])
        assertEquals("event:42:$begin1", firstResource["ref"])
        assertNotNull(firstResource["version"])
        assertEquals(42L, first["event_id"])
        assertEquals(7L, first["calendar_id"])
        assertEquals("项目评审", first["title"])
        assertEquals(false, first["all_day"])
        assertEquals("confirmed", first["status"])
        assertEquals(begin1, first["begin_ms"])
        assertEquals(begin1 + 3_600_000L, first["end_ms"])
        assertFalse(first.containsKey("eventLocation"))

        val secondPage = actions.call(
            "calendar_list",
            mapOf(
                "action" to "events",
                "start_date" to "2026-12-19",
                "end_date" to "2026-12-20",
                "limit" to 1,
                "cursor" to "offset:1",
            ),
        )
        val second = (secondPage["items"] as List<*>)[0] as Map<*, *>
        assertEquals("event:42:$begin2", resource(second)["ref"])
        assertNull(secondPage["next_cursor"])

        // 同一重复事件的两次实例引用和版本都不同，但各自稳定。
        val again = actions.call(
            "calendar_list",
            mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20"),
        )
        val againFirst = (again["items"] as List<*>)[0] as Map<*, *>
        assertEquals(resource(first), resource(againFirst))
        assertTrue(resource(second)["version"] != firstResource["version"])
    }

    @Test
    fun calendarEventsUseLocalDateBoundsAndRejectInvalidArguments() {
        val calendar = FakeCalendarGateway()
        val actions = people(calendar)

        val page = actions.call(
            "calendar_list",
            mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20"),
        )
        assertTrue((page["items"] as List<*>).isEmpty())
        // 查询范围覆盖上海本地日界与 UTC 全天日界，避免漏掉全天事件。
        assertEquals(1_797_609_600_000L, calendar.lastFromTime)
        assertEquals(1_797_724_800_000L, calendar.lastToTime)

        val timeMode = actions.call(
            "calendar_list",
            mapOf(
                "action" to "events",
                "from_time" to 1000L,
                "to_time" to 2000L,
                "keyword" to "评审",
                "include_all_day" to false,
                "include_canceled" to true,
            ),
        )
        assertTrue((timeMode["items"] as List<*>).isEmpty())
        assertEquals(1000L, calendar.lastFromTime)
        assertEquals(2000L, calendar.lastToTime)
        assertTrue(calendar.lastSelection.orEmpty().contains("allDay = 0"))
        assertFalse(calendar.lastSelection.orEmpty().contains("eventStatus != ?"))

        for (bad in listOf(
            mapOf("action" to "events", "start_date" to "2026-12-20", "end_date" to "2026-12-19"),
            mapOf("action" to "events", "start_date" to "2026-02-30", "end_date" to "2026-03-02"),
            mapOf("action" to "events", "start_date" to "2026-12-19"),
            mapOf("action" to "events", "from_time" to 10L, "to_time" to 10L),
            mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20", "from_time" to 1L),
            mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20", "limit" to 0),
        )) {
            assertError("INVALID_ARGUMENT") { actions.call("calendar_list", bad) }
        }
    }

    @Test
    fun calendarGetAttendeesAndRemindersResolveStableReferences() {
        val begin = 1_797_609_600_000L
        val eventEnd = begin + 3_600_000L
        val calendar = FakeCalendarGateway().apply {
            instanceRows = listOf(instanceRow(42L, 7L, "项目评审", begin, eventEnd))
            eventRows = listOf(
                eventRow(
                    eventId = 42L,
                    calendarId = 7L,
                    title = "项目评审",
                    start = begin,
                    end = eventEnd,
                    rrule = "FREQ=DAILY;COUNT=2",
                    organizer = "owner@example.org",
                ),
            )
            attendeeRows = listOf(
                mapOf(
                    "attendeeName" to "张三",
                    "attendeeEmail" to "a@example.org",
                    "attendeeRelationship" to 2,
                    "attendeeStatus" to 1,
                ),
                mapOf(
                    "attendeeName" to null,
                    "attendeeEmail" to "shared@example.org",
                    "attendeeRelationship" to 0,
                    "attendeeStatus" to 2,
                ),
            )
            reminderRows = listOf(
                mapOf("minutes" to 10, "method" to 1),
                mapOf("minutes" to 5, "method" to 0),
            )
        }
        val actions = people(calendar)
        val events = actions.call(
            "calendar_list",
            mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20"),
        )
        val eventRef = resource((events["items"] as List<*>)[0] as Map<*, *>)

        val detail = actions.call("calendar_list", mapOf("action" to "get", "resource" to eventRef))
        assertEquals("resource", detail.keys.first())
        assertEquals(eventRef, detail["resource"])
        assertEquals("项目评审", detail["title"])
        assertEquals(begin, detail["begin_ms"])
        assertEquals(eventEnd, detail["end_ms"])
        assertEquals(begin, detail["series_start_ms"])
        assertEquals("FREQ=DAILY;COUNT=2", detail["recurrence_rule"])
        assertEquals("owner@example.org", detail["organizer"])

        val attendees = actions.call("calendar_list", mapOf("action" to "attendees", "resource" to eventRef))
        val attendeeItems = attendees["items"] as List<*>
        assertEquals(2, attendeeItems.size)
        val firstGuest = attendeeItems[0] as Map<*, *>
        assertEquals("resource", firstGuest.keys.first())
        assertEquals("张三", firstGuest["name"])
        assertEquals("a@example.org", firstGuest["email"])
        assertEquals("organizer", firstGuest["relationship"])
        assertEquals("accepted", firstGuest["response_status"])
        assertEquals("attendee", resource(firstGuest)["kind"])
        assertNotNull(resource(firstGuest)["version"])
        assertNull((attendeeItems[1] as Map<*, *>)["name"])
        assertNull(attendees["next_cursor"])

        val reminders = actions.call("calendar_list", mapOf("action" to "reminders", "resource" to eventRef))
        val reminderItems = reminders["items"] as List<*>
        assertEquals(2, reminderItems.size)
        val firstReminder = reminderItems[0] as Map<*, *>
        assertEquals("resource", firstReminder.keys.first())
        assertEquals(5, firstReminder["minutes"])
        assertEquals("default", firstReminder["method"])

        // 字符串形式引用也接受，并且版本校验能发现资源变化。
        val byString = actions.call("calendar_list", mapOf("action" to "get", "resource" to eventRef["ref"]))
        assertEquals(detail["resource"], byString["resource"])
        assertError("CHANGED") {
            actions.call(
                "calendar_list",
                mapOf("action" to "get", "resource" to eventRef + ("version" to "stale")),
            )
        }
        calendar.instanceRows = listOf(instanceRow(42L, 7L, "已改标题", begin, eventEnd))
        assertError("CHANGED") {
            actions.call("calendar_list", mapOf("action" to "get", "resource" to eventRef))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call(
                "calendar_list",
                mapOf("action" to "get", "resource" to mapOf("kind" to "contact", "ref" to "LK1")),
            )
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("calendar_list", mapOf("action" to "get", "resource" to "event:not-a-number"))
        }
    }

    @Test
    fun calendarPermissionAndProviderFailuresAreDistinguishable() {
        val denied = FakeCalendarGateway().apply { permitted = false }
        assertError("PERMISSION_DENIED") {
            people(calendar = denied).call(
                "calendar_list",
                mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20"),
            )
        }
        val missing = FakeCalendarGateway().apply { eventRows = emptyList() }
        assertError("NOT_FOUND") {
            people(calendar = missing).call(
                "calendar_list",
                mapOf(
                    "action" to "get",
                    "resource" to mapOf("kind" to "event", "ref" to "event:99:1000"),
                ),
            )
        }
        val unavailable = FakeCalendarGateway().apply { eventRows = null; instanceRows = null }
        assertError("UNAVAILABLE") {
            people(calendar = unavailable).call(
                "calendar_list",
                mapOf("action" to "events", "start_date" to "2026-12-19", "end_date" to "2026-12-20"),
            )
        }
        assertError("INVALID_ARGUMENT") {
            people().call("calendar_list", mapOf("action" to "unknown"))
        }
        assertError("INVALID_ARGUMENT") {
            people().call("calendar_list", mapOf("start_date" to "2026-12-19", "end_date" to "2026-12-20"))
        }
    }

    @Test
    fun contactsListGetFindAndPhotoUseStableLookupReferences() {
        val emailType = "vnd.android.cursor.item/email_v2"
        val phoneType = "vnd.android.cursor.item/phone_v2"
        val nameType = "vnd.android.cursor.item/name"
        val contacts = FakeContactsGateway().apply {
            contactsResponder = { selection, args, _ ->
                when {
                    selection == "_id IN (?)" && args == listOf("1") -> listOf(
                        summaryRow(1L, "LK1", "张三", updatedAt = 1234L),
                    )
                    selection == null -> listOf(
                        summaryRow(1L, "LK1", "张三", "content://photo/1", 1, 1, 1234L),
                        summaryRow(2L, "LK2", "李四", null, 0, 0, null),
                    )
                    else -> emptyList()
                }
            }
            lookupResponder = { key ->
                if (key == "LK1") listOf(summaryRow(1L, "LK1", "张三", "content://photo/1", 1, 0, 1234L))
                else emptyList()
            }
            dataResponder = { selection, args, _ ->
                when {
                    selection == "contact_id = ?" && args == listOf("1") -> listOf(
                        mapOf("_id" to 1L, "mimetype" to nameType, "data1" to null, "data2" to "三", "data3" to "张"),
                        mapOf(
                            "_id" to 2L, "mimetype" to phoneType, "data1" to "13800000001",
                            "data2" to 2, "data4" to "+8613800000001", "is_primary" to 1,
                        ),
                        mapOf(
                            "_id" to 3L, "mimetype" to emailType, "data1" to "a@example.org",
                            "data2" to 2, "is_primary" to 1,
                        ),
                    )
                    selection == "mimetype = ? AND data1 = ? COLLATE NOCASE" &&
                        args == listOf(emailType, "a@example.org") -> listOf(mapOf("contact_id" to 1L))
                    selection == "mimetype = ? AND data1 = ? COLLATE NOCASE" &&
                        args == listOf(emailType, "shared@example.org") -> listOf(mapOf("contact_id" to 2L))
                    else -> emptyList()
                }
            }
            phoneResponder = { phone ->
                if (phone == "13800000001") listOf(mapOf("contact_id" to 1L)) else emptyList()
            }
            photoResponder = { key ->
                if (key == "LK1") ByteArrayInputStream(PNG_BYTES) else null
            }
        }
        val actions = people(contacts = contacts)

        val page = actions.call("contacts", mapOf("action" to "list", "limit" to 2))
        assertEquals(setOf("items", "next_cursor"), page.keys)
        val summaries = page["items"] as List<*>
        assertEquals(2, summaries.size)
        val first = summaries[0] as Map<*, *>
        assertEquals("resource", first.keys.first())
        val firstResource = resource(first)
        assertEquals("contact", firstResource["kind"])
        assertEquals("LK1", firstResource["ref"])
        assertEquals("1234:1:LK1", firstResource["version"])
        assertEquals(1L, first["id"])
        assertEquals("LK1", first["lookup_key"])
        assertEquals("张三", first["display_name"])
        assertEquals("content://photo/1", first["photo_uri"])
        assertEquals(true, first["has_phone"])
        assertEquals(true, first["starred"])
        assertEquals(1234L, first["updated_at"])
        assertNull(page["next_cursor"])

        val detail = actions.call("contacts", mapOf("action" to "get", "resource" to firstResource))
        assertEquals("resource", detail.keys.first())
        assertEquals("张三", detail["display_name"])
        assertEquals("三", detail["given_name"])
        assertEquals("张", detail["family_name"])
        val phones = detail["phones"] as List<*>
        assertEquals(1, phones.size)
        val phone = phones[0] as Map<*, *>
        assertEquals("13800000001", phone["number"])
        assertEquals("+8613800000001", phone["normalized_number"])
        assertEquals("mobile", phone["label"])
        assertEquals(true, phone["primary"])
        val emails = detail["emails"] as List<*>
        assertEquals("a@example.org", (emails[0] as Map<*, *>)["address"])
        assertEquals("work", (emails[0] as Map<*, *>)["label"])

        val byEmail = actions.call("contacts", mapOf("action" to "find_by_email", "email" to "a@example.org"))
        val byEmailItem = (byEmail["items"] as List<*>)[0] as Map<*, *>
        assertEquals("LK1", resource(byEmailItem)["ref"])
        assertEquals("13800000001", ((byEmailItem["phones"] as List<*>)[0] as Map<*, *>)["number"])
        assertEquals("a@example.org", ((byEmailItem["emails"] as List<*>)[0] as Map<*, *>)["address"])
        val byPhone = actions.call("contacts", mapOf("action" to "find_by_phone", "phone" to " 13800000001 "))
        val byPhoneItem = (byPhone["items"] as List<*>)[0] as Map<*, *>
        assertEquals("LK1", resource(byPhoneItem)["ref"])
        assertEquals("13800000001", ((byPhoneItem["phones"] as List<*>)[0] as Map<*, *>)["number"])
        assertEquals("13800000001", contacts.lastPhone)
        assertNull(byEmail["next_cursor"])

        val photo = actions.call("contacts", mapOf("action" to "photo", "resource" to firstResource))
        assertEquals("resource", photo.keys.first())
        val photoResource = resource(photo)
        assertEquals("image", photoResource["kind"])
        assertEquals("contact-photo:LK1", photoResource["ref"])
        assertTrue(photoResource["version"].toString().startsWith("sha256:"))
        assertEquals("image/png", photo["mime_type"])
        assertEquals("base64", photo["encoding"])
        assertTrue(java.util.Arrays.equals(PNG_BYTES, Base64.getDecoder().decode(photo["data"] as String)))

        val image = actions.image(photoResource)
        assertEquals("image/png", image.mimeType)
        assertTrue(java.util.Arrays.equals(PNG_BYTES, image.data))
        val imageByString = actions.image("contact-photo:LK1")
        assertEquals("image/png", imageByString.mimeType)
        assertTrue(java.util.Arrays.equals(PNG_BYTES, imageByString.data))
        assertError("CHANGED") {
            actions.image(photoResource + ("version" to "sha256:stale"))
        }
        assertError("INVALID_ARGUMENT") {
            actions.image("image:1")
        }
        assertError("INVALID_ARGUMENT") {
            actions.image(mapOf("kind" to "event", "ref" to "event:1:2"))
        }
        assertError("INVALID_ARGUMENT") {
            actions.image(mapOf("kind" to "image", "ref" to "contact-photo:"))
        }

        assertError("CHANGED") {
            actions.call(
                "contacts",
                mapOf("action" to "get", "resource" to firstResource + ("version" to "1:1:LK1")),
            )
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "get", "resource" to mapOf("kind" to "event", "ref" to "event:1:2")))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "list", "limit" to 0))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "find_by_email", "email" to " "))
        }
    }

    @Test
    fun findPaginationFetchesDetailsOnlyForCurrentPage() {
        val emailType = "vnd.android.cursor.item/email_v2"
        val phoneType = "vnd.android.cursor.item/phone_v2"
        val names = mapOf(1L to "张三", 2L to "李四", 3L to "王五")
        val contacts = FakeContactsGateway().apply {
            dataResponder = { selection, args, _ ->
                when {
                    selection == "mimetype = ? AND data1 = ? COLLATE NOCASE" &&
                        args == listOf(emailType, "many@example.org") -> listOf(
                            mapOf("contact_id" to 1L),
                            mapOf("contact_id" to 2L),
                            mapOf("contact_id" to 3L),
                        )
                    selection == "contact_id = ?" -> {
                        val id = args?.getOrNull(0)?.toLongOrNull()
                        if (id == null) emptyList() else listOf(
                            mapOf(
                                "_id" to id,
                                "mimetype" to phoneType,
                                "data1" to "100$id",
                                "data2" to 2,
                                "is_primary" to 1,
                            ),
                        )
                    }
                    else -> emptyList()
                }
            }
            contactsResponder = { selection, args, _ ->
                if (selection.orEmpty().startsWith("_id IN")) {
                    args.orEmpty().mapNotNull { raw ->
                        val id = raw.toLongOrNull() ?: return@mapNotNull null
                        summaryRow(id, "LK$id", names[id], updatedAt = 1000L)
                    }
                } else emptyList()
            }
            lookupResponder = { key ->
                val id = key.removePrefix("LK").toLongOrNull()
                if (id != null && names.containsKey(id)) {
                    listOf(summaryRow(id, key, names[id], updatedAt = 1000L))
                } else emptyList()
            }
        }
        val actions = people(contacts = contacts)

        val first = actions.call(
            "contacts",
            mapOf("action" to "find_by_email", "email" to "many@example.org", "limit" to 1),
        )
        val firstItems = first["items"] as List<*>
        assertEquals(1, firstItems.size)
        assertEquals("offset:1", first["next_cursor"])
        val firstItem = firstItems[0] as Map<*, *>
        assertEquals("张三", firstItem["display_name"])
        assertEquals("1001", ((firstItem["phones"] as List<*>)[0] as Map<*, *>)["number"])
        // 仅当前页的联系人被回查详情，后两条匹配项不触发详情读取。
        assertEquals(listOf("LK1"), contacts.lookedUpKeys)

        val second = actions.call(
            "contacts",
            mapOf(
                "action" to "find_by_email",
                "email" to "many@example.org",
                "limit" to 1,
                "cursor" to first["next_cursor"],
            ),
        )
        val secondItem = (second["items"] as List<*>)[0] as Map<*, *>
        assertEquals("李四", secondItem["display_name"])
        assertEquals("1002", ((secondItem["phones"] as List<*>)[0] as Map<*, *>)["number"])
        assertEquals("offset:2", second["next_cursor"])
        assertEquals(listOf("LK1", "LK2"), contacts.lookedUpKeys)

        // 即使已翻到第一页之后，也只会对本次页内项执行 get（lookup + data）。
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "find_by_email", "email" to "many@example.org", "cursor" to "bad"))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "find_by_email", "email" to "many@example.org", "limit" to 0))
        }
    }

    @Test
    fun imageReadsJpegPhotoAndReportsMissingOrUnsupported() {
        val contacts = FakeContactsGateway().apply {
            lookupResponder = { key ->
                if (key == "LK1") listOf(summaryRow(1L, "LK1", "张三")) else emptyList()
            }
            photoResponder = { key -> if (key == "LK1") ByteArrayInputStream(JPEG_BYTES) else null }
        }
        val actions = people(contacts = contacts)
        val image = actions.image("contact-photo:LK1")
        assertEquals("image/jpeg", image.mimeType)
        assertTrue(java.util.Arrays.equals(JPEG_BYTES, image.data))

        contacts.photoResponder = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        assertError("DECODE_FAILED") { actions.image("contact-photo:LK1") }

        contacts.photoResponder = { null }
        assertError("NOT_FOUND") { actions.image("contact-photo:LK1") }
        assertError("NOT_FOUND") { actions.image("contact-photo:LK-missing") }

        contacts.permitted = false
        assertError("PERMISSION_DENIED") { actions.image("contact-photo:LK1") }
    }

    @Test
    fun contactsPaginationCursorPermutationAndErrors() {
        val contacts = FakeContactsGateway().apply {
            contactsResponder = { selection, _, _ ->
                if (selection == null) listOf(
                    summaryRow(1L, "LK1", "张三"),
                    summaryRow(2L, "LK2", "李四"),
                    summaryRow(3L, "LK3", "王五"),
                ) else emptyList()
            }
            dataResponder = { selection, _, _ ->
                if (selection == "contact_id = ?") listOf(
                    mapOf("_id" to 1L, "mimetype" to "vnd.android.cursor.item/name", "data2" to "三", "data3" to "张"),
                ) else emptyList()
            }
            lookupResponder = { key ->
                if (key == "LK1") listOf(summaryRow(1L, "LK1", "张三")) else emptyList()
            }
        }
        val actions = people(contacts = contacts)
        val first = actions.call("contacts", mapOf("action" to "list", "limit" to 2))
        assertEquals(2, (first["items"] as List<*>).size)
        assertEquals("offset:2", first["next_cursor"])
        val second = actions.call(
            "contacts",
            mapOf("action" to "list", "limit" to 2, "cursor" to first["next_cursor"]),
        )
        assertEquals(1, (second["items"] as List<*>).size)
        assertNull(second["next_cursor"])

        // 邮箱精确查找由 M08 使用 NO COLLATE 大小写不敏感匹配并保留共享邮箱多条结果。
        val sharedContacts = FakeContactsGateway().apply {
            dataResponder = { selection, args, _ ->
                when {
                    selection == "mimetype = ? AND data1 = ? COLLATE NOCASE" &&
                        args == listOf("vnd.android.cursor.item/email_v2", "shared@example.org") -> listOf(
                            mapOf("contact_id" to 2L),
                            mapOf("contact_id" to 3L),
                        )
                    selection == "contact_id = ?" -> {
                        val id = args?.getOrNull(0)
                        listOf(
                            mapOf(
                                "_id" to (id?.toLongOrNull() ?: 0L),
                                "mimetype" to "vnd.android.cursor.item/phone_v2",
                                "data1" to "200$id",
                                "data2" to 2,
                                "is_primary" to 1,
                            ),
                        )
                    }
                    else -> emptyList()
                }
            }
            contactsResponder = { selection, args, _ ->
                if (selection == "_id IN (?,?)" && args == listOf("2", "3")) {
                    listOf(summaryRow(2L, "LK2", "李四"), summaryRow(3L, "LK3", "王五"))
                } else emptyList()
            }
            lookupResponder = { key ->
                when (key) {
                    "LK2" -> listOf(summaryRow(2L, "LK2", "李四"))
                    "LK3" -> listOf(summaryRow(3L, "LK3", "王五"))
                    else -> emptyList()
                }
            }
        }
        val shared = people(contacts = sharedContacts).call(
            "contacts",
            mapOf("action" to "find_by_email", "email" to "shared@example.org"),
        )
        assertEquals(2, (shared["items"] as List<*>).size)
        assertEquals(listOf("LK2", "LK3"), (shared["items"] as List<*>).map { resource(it as Map<*, *>)["ref"] })
        assertEquals(
            listOf("2002", "2003"),
            (shared["items"] as List<*>).map {
                (((it as Map<*, *>)["phones"] as List<*>)[0] as Map<*, *>)["number"]
            },
        )

        contacts.permitted = false
        for (args in listOf(
            mapOf("action" to "list", "limit" to 5),
            mapOf("action" to "get", "resource" to "LK1"),
            mapOf("action" to "find_by_phone", "phone" to "13800000001"),
            mapOf("action" to "photo", "resource" to "LK1"),
        )) {
            assertError("PERMISSION_DENIED") { actions.call("contacts", args) }
        }
        contacts.permitted = true
        assertError("NOT_FOUND") {
            actions.call("contacts", mapOf("action" to "get", "resource" to "LK-missing"))
        }
        assertError("NOT_FOUND") {
            actions.call("contacts", mapOf("action" to "photo", "resource" to "LK1"))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("contacts", mapOf("action" to "unknown"))
        }
        assertError("INVALID_ARGUMENT") {
            actions.call("other", mapOf("action" to "list"))
        }
    }

    private fun assertError(code: String, block: () -> Unit) {
        val error = try {
            block()
            null
        } catch (e: PhoneActionException) {
            e
        }
        assertNotNull("期望 PhoneActionException($code)", error)
        assertEquals(code, error!!.code)
    }

    companion object {
        private val PNG_BYTES = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
        private val JPEG_BYTES = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00,
        )
    }
}
