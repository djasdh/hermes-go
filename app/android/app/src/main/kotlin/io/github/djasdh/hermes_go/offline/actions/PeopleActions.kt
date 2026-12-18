package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.providers.AndroidCalendarGateway
import io.github.djasdh.hermes_go.offline.providers.AndroidContactsGateway
import io.github.djasdh.hermes_go.offline.providers.CalendarAttendee
import io.github.djasdh.hermes_go.offline.providers.CalendarContentGateway
import io.github.djasdh.hermes_go.offline.providers.CalendarErrorCode
import io.github.djasdh.hermes_go.offline.providers.CalendarEvent
import io.github.djasdh.hermes_go.offline.providers.CalendarEventInstance
import io.github.djasdh.hermes_go.offline.providers.CalendarProvider
import io.github.djasdh.hermes_go.offline.providers.CalendarQuery
import io.github.djasdh.hermes_go.offline.providers.CalendarReminder
import io.github.djasdh.hermes_go.offline.providers.CalendarResult
import io.github.djasdh.hermes_go.offline.providers.ContactDetail
import io.github.djasdh.hermes_go.offline.providers.ContactQuery
import io.github.djasdh.hermes_go.offline.providers.ContactSummary
import io.github.djasdh.hermes_go.offline.providers.ContactsContentGateway
import io.github.djasdh.hermes_go.offline.providers.ContactsErrorCode
import io.github.djasdh.hermes_go.offline.providers.ContactsProvider
import io.github.djasdh.hermes_go.offline.providers.ContactsResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64

/**
 * 日历与联系人组合操作。复用 M07/M08，仅返回可重新解析的资源引用与按需字段。
 *
 * 返回对象统一以 `resource`（`{kind, ref, version}`）为第一个键；分页结果为
 * `{items, next_cursor}`。所有时间值均为 Unix 毫秒；动作由 `calendar_list` 与
 * `contacts` 两个分组名分发。旧 `calendar_list` 无 action 调用不在此处理。
 */
class PeopleActions internal constructor(
    private val calendarGateway: CalendarContentGateway,
    private val contactsGateway: ContactsContentGateway,
    private val zoneId: ZoneId,
    @Suppress("unused") private val clock: () -> Long,
) {
    /** 真实 Android 入口：每次调用独立查询系统提供程序，不保留结果缓存。 */
    constructor(context: Context) : this(
        AndroidCalendarGateway(context),
        AndroidContactsGateway(context),
        ZoneId.systemDefault(),
        { System.currentTimeMillis() },
    )

    /**
     * 主分派入口。仅处理带 action 的 calendar_list 与 contacts；未知动作或参数抛出
     * [PhoneActionException]，错误码与统一错误映射保持一致。
     */
    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = when (name) {
        "calendar_list" -> calendarAction(args)
        "contacts" -> contactsAction(args)
        else -> throw invalidArgument("未知的手机个人数据分组：$name")
    }

    /**
     * 按 `contact-photo:` 引用回查联系人头像并生成 M01 图片输入。
     * 引用版本与当前头像内容不一致时抛出 `CHANGED`，权限和缺失错误保持可区分。
     */
    fun image(resource: Any?): ImageInput {
        val raw = unwrapResource(resource)
        val ref: String
        val expectedVersion: String?
        if (raw is String) {
            ref = raw.trim()
            expectedVersion = null
        } else if (raw is Map<*, *>) {
            val kind = raw["kind"]
            if (kind != null) {
                if (kind !is String) throw invalidArgument("头像资源 kind 必须是字符串")
                if (kind != "image" && kind != "contact_photo") {
                    throw invalidArgument("头像资源类型不匹配：$kind")
                }
            }
            ref = (raw["ref"] as? String)?.trim() ?: throw invalidArgument("头像资源缺少 ref")
            val rawVersion = raw["version"]
            expectedVersion = when (rawVersion) {
                null -> null
                is String -> rawVersion.takeIf { it.isNotBlank() }
                else -> throw invalidArgument("头像资源 version 必须是字符串或 null")
            }
        } else {
            throw invalidArgument("头像引用必须是 contact-photo: 字符串或资源对象")
        }
        if (!ref.startsWith("contact-photo:")) {
            throw invalidArgument("头像引用必须以 contact-photo: 开头")
        }
        val lookupKey = parseContactRef(ref.removePrefix("contact-photo:"))
        val (bytes, mimeType) = loadContactPhoto(lookupKey)
        val actualVersion = "sha256:" + sha256(bytes)
        if (expectedVersion != null && expectedVersion != actualVersion) {
            throw PhoneActionException("CHANGED", "资源版本已变化")
        }
        return ImageInput(data = bytes, mimeType = mimeType)
    }

    /**
     * 供统一资源校验层回查个人数据引用。返回当前规范资源，不返回业务内容。
     * 引用失效、版本变化与权限不足分别抛出结构化的 [PhoneActionException]。
     */
    fun resolveResource(input: Any?): Map<String, Any?> {
        val raw = unwrapResource(input)
        if (raw is String) {
            val text = raw.trim()
            return when {
                text.startsWith("event:") || text.startsWith("calendar:") ->
                    eventResource(resolveEvent(parseResource(input, "event")).instance)
                text.startsWith("contact:") || (':' !in text && !text.startsWith("/") && "://" !in text) ->
                    contactResource(resolveContactDetail(parseResource(input, "contact")).summary)
                else -> throw invalidArgument("无法解析个人数据引用")
            }
        }
        if (raw is Map<*, *>) {
            val kind = raw["kind"] as? String ?: throw invalidArgument("资源缺少 kind")
            return when (kind) {
                "event" -> eventResource(resolveEvent(parseResource(raw, "event")).instance)
                "contact" -> contactResource(resolveContactDetail(parseResource(raw, "contact")).summary)
                else -> throw invalidArgument("不支持的个人数据资源类型：$kind")
            }
        }
        throw invalidArgument("resource 必须是引用字符串或资源对象")
    }

    private fun calendarAction(args: Map<String, Any?>): Map<String, Any?> {
        val action = requireAction(args, "calendar_list")
        return when (action) {
            "events" -> calendarEvents(args)
            "get" -> calendarGet(args)
            "attendees" -> calendarAttendees(args)
            "reminders" -> calendarReminders(args)
            else -> throw invalidArgument("未知的日历操作：$action")
        }
    }

    private fun contactsAction(args: Map<String, Any?>): Map<String, Any?> {
        val action = requireAction(args, "contacts")
        return when (action) {
            "list" -> contactsList(args)
            "get" -> contactsGet(args)
            "find_by_email" -> contactsFindByEmail(args)
            "find_by_phone" -> contactsFindByPhone(args)
            "photo" -> contactsPhoto(args)
            else -> throw invalidArgument("未知的联系人操作：$action")
        }
    }

    // ---- 日历 ----

    private fun calendarEvents(args: Map<String, Any?>): Map<String, Any?> {
        val startDate = optionalString(args, "start_date", allowBlank = false)
        val endDate = optionalString(args, "end_date", allowBlank = false)
        val fromTime = optionalLong(args, "from_time") ?: optionalLong(args, "start_time")
        val toTime = optionalLong(args, "to_time") ?: optionalLong(args, "end_time")
        val hasDate = startDate != null || endDate != null
        val hasTime = fromTime != null || toTime != null
        if (hasDate && hasTime) {
            throw invalidArgument("start_date/end_date 与 from_time/to_time 不能同时提供")
        }
        if (!hasDate && !hasTime) {
            throw invalidArgument("events 需要 start_date/end_date 或 from_time/to_time")
        }

        val queryFrom: Long
        val queryTo: Long
        var localFrom = 0L
        var localTo = 0L
        var utcFrom = 0L
        var utcTo = 0L
        val dateMode = hasDate
        if (dateMode) {
            if (startDate == null || endDate == null) {
                throw invalidArgument("start_date 与 end_date 必须同时提供")
            }
            val start = parseLocalDate(startDate, "start_date")
            val end = parseLocalDate(endDate, "end_date")
            if (!end.isAfter(start)) {
                throw invalidArgument("end_date 必须晚于 start_date")
            }
            localFrom = start.atStartOfDay(zoneId).toInstant().toEpochMilli()
            localTo = end.atStartOfDay(zoneId).toInstant().toEpochMilli()
            utcFrom = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            utcTo = end.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            queryFrom = minOf(localFrom, utcFrom)
            queryTo = maxOf(localTo, utcTo)
        } else {
            if (fromTime == null || toTime == null) {
                throw invalidArgument("from_time 与 to_time 必须同时提供")
            }
            if (fromTime >= toTime) {
                throw invalidArgument("from_time 必须小于 to_time")
            }
            queryFrom = fromTime
            queryTo = toTime
        }

        val calendarIds = optionalLongList(args, "calendar_ids")
        val keyword = optionalString(args, "keyword", allowBlank = true)?.trim()?.takeIf { it.isNotEmpty() }
        val includeAllDay = optionalBoolean(args, "include_all_day") ?: true
        val includeCanceled = optionalBoolean(args, "include_canceled") ?: false
        val visibleOnly = optionalBoolean(args, "visible_only") ?: true
        val limit = optionalInt(args, "limit") ?: DEFAULT_LIMIT
        requireLimit(limit)
        val offset = decodeOffset(optionalString(args, "cursor", allowBlank = false))

        val result = CalendarProvider(calendarGateway).queryEvents(
            CalendarQuery(
                fromTime = queryFrom,
                toTime = queryTo,
                calendarIds = calendarIds,
                keyword = keyword,
                includeAllDay = includeAllDay,
                includeCanceled = includeCanceled,
                visibleOnly = visibleOnly,
                limit = null,
            )
        )
        val instances = when (result) {
            is CalendarResult.Success -> result.value
            is CalendarResult.Failure -> throw calendarError(result.code, result.message)
        }.filter { instance ->
            if (dateMode) {
                if (instance.allDay) {
                    instance.beginTime < utcTo && instance.endTime > utcFrom
                } else {
                    instance.beginTime < localTo && instance.endTime > localFrom
                }
            } else {
                instance.beginTime < queryTo && instance.endTime > queryFrom
            }
        }.sortedWith(
            compareBy<CalendarEventInstance> { it.beginTime }
                .thenBy { it.eventId }
                .thenBy { it.calendarId }
        )

        return paginatePrepared(instances.map(::eventInstanceMap), offset, limit)
    }

    private fun calendarGet(args: Map<String, Any?>): Map<String, Any?> {
        val input = parseResourceArg(args, "event")
        val resolved = resolveEvent(input)
        val instance = resolved.instance
        val detail = resolved.detail
        val resource = eventResource(instance)
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "event_id" to instance.eventId,
            "calendar_id" to instance.calendarId,
            "title" to instance.title,
            "description" to instance.description,
            "location" to instance.location,
            "time_zone" to instance.timeZone,
            "status" to instance.status,
            "all_day" to instance.allDay,
            "begin_ms" to instance.beginTime,
            "end_ms" to instance.endTime,
            "series_start_ms" to detail.startTime,
            "series_end_ms" to detail.endTime,
            "duration" to detail.duration,
            "recurrence_rule" to detail.recurrenceRule,
            "organizer" to detail.organizer,
        )
    }

    private fun calendarAttendees(args: Map<String, Any?>): Map<String, Any?> {
        val input = parseResourceArg(args, "event")
        val resolved = resolveEvent(input)
        val result = CalendarProvider(calendarGateway).getAttendees(resolved.instance.eventId)
        val attendees = when (result) {
            is CalendarResult.Success -> result.value
            is CalendarResult.Failure -> throw calendarError(result.code, result.message)
        }
        val items = attendees.mapIndexed { index, attendee ->
            attendeeMap(resolved.instance, index, attendee)
        }
        return paginateMaps(items, args)
    }

    private fun calendarReminders(args: Map<String, Any?>): Map<String, Any?> {
        val input = parseResourceArg(args, "event")
        val resolved = resolveEvent(input)
        val result = CalendarProvider(calendarGateway).getReminders(resolved.instance.eventId)
        val reminders = when (result) {
            is CalendarResult.Success -> result.value
            is CalendarResult.Failure -> throw calendarError(result.code, result.message)
        }
        val items = reminders.mapIndexed { index, reminder ->
            reminderMap(resolved.instance, index, reminder)
        }
        return paginateMaps(items, args)
    }

    private data class ResolvedEvent(
        val instance: CalendarEventInstance,
        val detail: CalendarEvent,
    )

    private data class ParsedEventRef(
        val eventId: Long,
        val beginMs: Long?,
    )

    private fun parseEventRef(ref: String): ParsedEventRef {
        val body = when {
            ref.startsWith("event:") -> ref.removePrefix("event:")
            ref.startsWith("calendar:") -> ref.removePrefix("calendar:")
            else -> throw invalidArgument("日历引用格式无效：$ref")
        }
        val parts = body.split(':')
        if (parts.size !in 1..2) throw invalidArgument("日历引用格式无效：$ref")
        val eventId = parts[0].toLongOrNull()
            ?: throw invalidArgument("日历引用事件 ID 无效：$ref")
        if (eventId <= 0L) throw invalidArgument("日历引用事件 ID 必须为正整数")
        val begin = if (parts.size == 2) {
            val value = parts[1].toLongOrNull()
                ?: throw invalidArgument("日历引用实例时间无效：$ref")
            if (value < 0L || value == Long.MAX_VALUE) {
                throw invalidArgument("日历引用实例时间无效：$ref")
            }
            value
        } else {
            null
        }
        return ParsedEventRef(eventId, begin)
    }

    private fun resolveEvent(input: ResourceInput): ResolvedEvent {
        val parsed = parseEventRef(input.ref)
        val detail = fetchEvent(parsed.eventId)
        val instance = if (parsed.beginMs != null) {
            findInstance(parsed.eventId, parsed.beginMs)
                ?: throw PhoneActionException("NOT_FOUND", "日历事件实例不存在或已失效")
        } else {
            instanceFromEvent(detail)
        }
        val actualVersion = eventResource(instance)["version"] as String
        verifyVersion(input.version, actualVersion)
        return ResolvedEvent(instance, detail)
    }

    private fun fetchEvent(eventId: Long): CalendarEvent {
        val result = CalendarProvider(calendarGateway).getEvent(eventId)
        return when (result) {
            is CalendarResult.Success -> result.value
            is CalendarResult.Failure -> throw calendarError(result.code, result.message)
        }
    }

    private fun findInstance(eventId: Long, beginMs: Long): CalendarEventInstance? {
        val result = CalendarProvider(calendarGateway).queryEvents(
            CalendarQuery(
                fromTime = beginMs,
                toTime = beginMs + 1L,
                includeCanceled = true,
                includeAllDay = true,
                visibleOnly = false,
                limit = null,
            )
        )
        val instances = when (result) {
            is CalendarResult.Success -> result.value
            is CalendarResult.Failure -> throw calendarError(result.code, result.message)
        }
        return instances.firstOrNull { it.eventId == eventId && it.beginTime == beginMs }
    }

    private fun instanceFromEvent(event: CalendarEvent): CalendarEventInstance = CalendarEventInstance(
        eventId = event.eventId,
        calendarId = event.calendarId,
        title = event.title,
        description = event.description,
        location = event.location,
        timeZone = event.timeZone,
        status = event.status,
        allDay = event.allDay,
        beginTime = event.startTime,
        endTime = event.endTime ?: event.startTime,
    )

    private fun eventInstanceMap(instance: CalendarEventInstance): Map<String, Any?> {
        val resource = eventResource(instance)
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "event_id" to instance.eventId,
            "calendar_id" to instance.calendarId,
            "title" to instance.title,
            "description" to instance.description,
            "location" to instance.location,
            "time_zone" to instance.timeZone,
            "status" to instance.status,
            "all_day" to instance.allDay,
            "begin_ms" to instance.beginTime,
            "end_ms" to instance.endTime,
        )
    }

    private fun eventResource(instance: CalendarEventInstance): Map<String, Any?> = linkedMapOf(
        "kind" to "event",
        "ref" to "event:${instance.eventId}:${instance.beginTime}",
        "version" to "v1:" + sha256(
            listOf(
                "event",
                instance.eventId.toString(),
                instance.calendarId.toString(),
                instance.title,
                instance.description,
                instance.location,
                instance.timeZone,
                instance.status,
                instance.allDay.toString(),
                instance.beginTime.toString(),
                instance.endTime.toString(),
            ).joinToString("\u001f") { it ?: "\u0000" }
        ),
    )

    private fun attendeeMap(
        instance: CalendarEventInstance,
        index: Int,
        attendee: CalendarAttendee,
    ): Map<String, Any?> {
        val version = "v1:" + sha256(
            listOf(
                "attendee",
                instance.eventId.toString(),
                instance.beginTime.toString(),
                attendee.name,
                attendee.email,
                attendee.relationship,
                attendee.responseStatus,
            ).joinToString("\u001f") { it ?: "\u0000" }
        )
        val resource = linkedMapOf<String, Any?>(
            "kind" to "attendee",
            "ref" to "attendee:${instance.eventId}:${instance.beginTime}:$index",
            "version" to version,
        )
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "name" to attendee.name,
            "email" to attendee.email,
            "relationship" to attendee.relationship,
            "response_status" to attendee.responseStatus,
        )
    }

    private fun reminderMap(
        instance: CalendarEventInstance,
        index: Int,
        reminder: CalendarReminder,
    ): Map<String, Any?> {
        val version = "v1:" + sha256(
            "reminder\u001f${instance.eventId}\u001f${instance.beginTime}\u001f${reminder.minutes}\u001f${reminder.method}"
        )
        val resource = linkedMapOf<String, Any?>(
            "kind" to "reminder",
            "ref" to "reminder:${instance.eventId}:${instance.beginTime}:$index",
            "version" to version,
        )
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "minutes" to reminder.minutes,
            "method" to reminder.method,
        )
    }

    // ---- 联系人 ----

    private fun contactsList(args: Map<String, Any?>): Map<String, Any?> {
        val keyword = (optionalString(args, "keyword", allowBlank = true)
            ?: optionalString(args, "query", allowBlank = true))?.trim()?.takeIf { it.isNotEmpty() }
        val organization = optionalString(args, "organization", allowBlank = true)?.trim()?.takeIf { it.isNotEmpty() }
        val cursor = optionalString(args, "cursor", allowBlank = false)
        val hasPhone = optionalBoolean(args, "has_phone")
        val starredOnly = optionalBoolean(args, "starred_only") ?: false
        val modifiedAfter = optionalLong(args, "modified_after")
        val limit = optionalInt(args, "limit") ?: DEFAULT_LIMIT
        requireLimit(limit)

        val result = ContactsProvider(contactsGateway).query(
            ContactQuery(
                keyword = keyword,
                organization = organization,
                cursor = cursor,
                hasPhone = hasPhone,
                starredOnly = starredOnly,
                modifiedAfter = modifiedAfter,
                limit = limit,
            )
        )
        val page = when (result) {
            is ContactsResult.Success -> result.value
            is ContactsResult.Failure -> throw contactsError(result.code, result.message)
        }
        return linkedMapOf(
            "items" to page.items.map(::contactSummaryMap),
            "next_cursor" to page.nextCursor,
        )
    }

    private fun contactsGet(args: Map<String, Any?>): Map<String, Any?> {
        val input = parseResourceArg(args, "contact")
        val detail = resolveContactDetail(input)
        return contactDetailMap(detail)
    }

    private fun contactsFindByEmail(args: Map<String, Any?>): Map<String, Any?> {
        val email = optionalString(args, "email", allowBlank = false)
            ?: throw invalidArgument("find_by_email 需要 email")
        val result = ContactsProvider(contactsGateway).findByEmail(email)
        val summaries = when (result) {
            is ContactsResult.Success -> result.value
            is ContactsResult.Failure -> throw contactsError(result.code, result.message)
        }
        return paginateContactDetails(summaries, args)
    }

    private fun contactsFindByPhone(args: Map<String, Any?>): Map<String, Any?> {
        val phone = optionalString(args, "phone", allowBlank = false)
            ?: throw invalidArgument("find_by_phone 需要 phone")
        val result = ContactsProvider(contactsGateway).findByPhone(phone)
        val summaries = when (result) {
            is ContactsResult.Success -> result.value
            is ContactsResult.Failure -> throw contactsError(result.code, result.message)
        }
        return paginateContactDetails(summaries, args)
    }

    private fun paginateContactDetails(
        summaries: List<ContactSummary>,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val limit = optionalInt(args, "limit") ?: DEFAULT_LIMIT
        requireLimit(limit)
        val offset = decodeOffset(optionalString(args, "cursor", allowBlank = false))
        val page = slicePage(summaries, offset, limit)
        // 先按页截取匹配项，再仅对当前页逐条回查详情并复核版本/权限，避免批量读取未展示联系人。
        val items = page.items.map { summary ->
            val detail = resolveContactDetail(
                ResourceInput("contact", contactRef(summary), contactVersion(summary))
            )
            contactDetailMap(detail)
        }
        return linkedMapOf("items" to items, "next_cursor" to page.nextCursor)
    }

    private fun contactsPhoto(args: Map<String, Any?>): Map<String, Any?> {
        val input = parseResourceArg(args, "contact")
        val detail = resolveContactDetail(input)
        val summary = detail.summary
        val (bytes, mimeType) = loadContactPhoto(contactRef(summary))
        if (bytes.size > 2 * 1024 * 1024) throw invalidArgument("联系人头像超过桥接上限")
        val data = Base64.getEncoder().encodeToString(bytes)
        val resource = linkedMapOf<String, Any?>(
            "kind" to "image",
            "ref" to "contact-photo:${contactRef(summary)}",
            "version" to "sha256:" + sha256(bytes),
        )
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "contact_resource" to contactResource(summary),
            "mime_type" to mimeType,
            "encoding" to "base64",
            "data" to data,
        )
    }

    private fun loadContactPhoto(lookupKey: String): Pair<ByteArray, String> {
        val result = ContactsProvider(contactsGateway).openPhoto(lookupKey)
        val stream = when (result) {
            is ContactsResult.Success -> result.value
            is ContactsResult.Failure -> throw contactsError(result.code, result.message)
        }
        val bytes = try {
            stream.use { readLimited(it, MAX_PHOTO_BYTES) }
        } catch (error: PhoneActionException) {
            throw error
        } catch (_: SecurityException) {
            throw PhoneActionException("PERMISSION_DENIED", "没有读取联系人头像的权限")
        } catch (_: Exception) {
            throw PhoneActionException("UNAVAILABLE", "读取联系人头像失败")
        }
        val mimeType = detectImageMime(bytes)
            ?: throw PhoneActionException("DECODE_FAILED", "联系人头像不是支持的 PNG/JPEG 图片")
        return bytes to mimeType
    }

    private fun resolveContactDetail(input: ResourceInput): ContactDetail {
        val lookupKey = parseContactRef(input.ref)
        val result = ContactsProvider(contactsGateway).get(lookupKey)
        val detail = when (result) {
            is ContactsResult.Success -> result.value
            is ContactsResult.Failure -> throw contactsError(result.code, result.message)
        }
        verifyVersion(input.version, contactVersion(detail.summary))
        return detail
    }

    private fun parseContactRef(ref: String): String {
        val raw = ref.trim()
        val key = if (raw.startsWith("contact:")) raw.removePrefix("contact:") else raw
        if (key.isBlank() || key.startsWith("/") || "://" in key || (":" in key && !raw.startsWith("contact:"))) {
            throw invalidArgument("联系人引用格式无效：$ref")
        }
        return key
    }

    private fun contactRef(summary: ContactSummary): String =
        summary.lookupKey.takeIf { it.isNotBlank() } ?: summary.id.toString()

    private fun contactVersion(summary: ContactSummary): String {
        val lookup = summary.lookupKey.takeIf { it.isNotBlank() } ?: "null"
        return "${summary.updatedAt ?: "null"}:${summary.id}:$lookup"
    }

    private fun contactResource(summary: ContactSummary): Map<String, Any?> = linkedMapOf(
        "kind" to "contact",
        "ref" to contactRef(summary),
        "version" to contactVersion(summary),
    )

    private fun contactSummaryMap(summary: ContactSummary): Map<String, Any?> {
        val resource = contactResource(summary)
        return linkedMapOf(
            "resource" to resource,
            "kind" to resource["kind"],
            "ref" to resource["ref"],
            "version" to resource["version"],
            "id" to summary.id,
            "lookup_key" to summary.lookupKey,
            "display_name" to summary.displayName,
            "photo_uri" to summary.photoUri,
            "has_phone" to summary.hasPhone,
            "starred" to summary.starred,
            "updated_at" to summary.updatedAt,
        )
    }

    private fun contactDetailMap(detail: ContactDetail): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        result.putAll(contactSummaryMap(detail.summary))
        result["given_name"] = detail.givenName
        result["family_name"] = detail.familyName
        result["nickname"] = detail.nickname
        result["birthday"] = detail.birthday
        result["notes"] = detail.notes
        result["websites"] = detail.websites
        result["phones"] = detail.phones.map { phone ->
            linkedMapOf(
                "number" to phone.number,
                "normalized_number" to phone.normalizedNumber,
                "label" to phone.label,
                "primary" to phone.primary,
            )
        }
        result["emails"] = detail.emails.map { email ->
            linkedMapOf(
                "address" to email.address,
                "label" to email.label,
                "primary" to email.primary,
            )
        }
        result["organizations"] = detail.organizations.map { organization ->
            linkedMapOf(
                "company" to organization.company,
                "department" to organization.department,
                "job_title" to organization.jobTitle,
            )
        }
        result["addresses"] = detail.addresses.map { address ->
            linkedMapOf(
                "formatted_address" to address.formattedAddress,
                "label" to address.label,
            )
        }
        return result
    }

    // ---- 引用、分页与错误映射 ----

    private data class ResourceInput(
        val kind: String,
        val ref: String,
        val version: String?,
    )

    private fun parseResourceArg(args: Map<String, Any?>, kind: String): ResourceInput {
        if (!args.containsKey("resource") || args["resource"] == null) {
            throw invalidArgument("需要 resource 引用")
        }
        return parseResource(args["resource"], kind)
    }

    private fun parseResource(input: Any?, expectedKind: String): ResourceInput {
        val raw = unwrapResource(input)
        if (raw is String) {
            val ref = raw.trim()
            if (ref.isBlank()) throw invalidArgument("resource 引用不能为空")
            return ResourceInput(expectedKind, ref, null)
        }
        if (raw is Map<*, *>) {
            val kind = raw["kind"] as? String ?: throw invalidArgument("资源缺少 kind")
            if (kind != expectedKind) {
                throw invalidArgument("资源类型不匹配：需要 $expectedKind，收到 $kind")
            }
            val ref = (raw["ref"] as? String)?.trim()
                ?: throw invalidArgument("资源缺少 ref")
            if (ref.isBlank()) throw invalidArgument("资源 ref 不能为空")
            val rawVersion = raw["version"]
            val version = when (rawVersion) {
                null -> null
                is String -> rawVersion.takeIf { it.isNotBlank() }
                else -> throw invalidArgument("资源 version 必须是字符串或 null")
            }
            return ResourceInput(kind, ref, version)
        }
        throw invalidArgument("resource 必须是引用字符串或资源对象")
    }

    private fun unwrapResource(input: Any?): Any? {
        if (input is Map<*, *> && input["kind"] == null && input["ref"] == null) {
            val nested = input["resource"]
            if (nested is String || nested is Map<*, *>) return nested
        }
        return input
    }

    private fun verifyVersion(expected: String?, actual: String) {
        if (expected != null && expected != actual) {
            throw PhoneActionException("CHANGED", "资源版本已变化")
        }
    }

    private fun paginateMaps(items: List<Map<String, Any?>>, args: Map<String, Any?>): Map<String, Any?> {
        val limit = optionalInt(args, "limit") ?: DEFAULT_LIMIT
        requireLimit(limit)
        val offset = decodeOffset(optionalString(args, "cursor", allowBlank = false))
        return paginatePrepared(items, offset, limit)
    }

    private data class PageSlice<T>(
        val items: List<T>,
        val nextCursor: String?,
    )

    private fun <T> slicePage(items: List<T>, offset: Int, limit: Int): PageSlice<T> {
        if (offset >= items.size) return PageSlice(emptyList(), null)
        val end = minOf(items.size.toLong(), offset.toLong() + limit.toLong()).toInt()
        val nextCursor = if (end < items.size) "offset:$end" else null
        return PageSlice(items.subList(offset, end), nextCursor)
    }

    private fun paginatePrepared(
        items: List<Map<String, Any?>>,
        offset: Int,
        limit: Int,
    ): Map<String, Any?> {
        val page = slicePage(items, offset, limit)
        return linkedMapOf("items" to page.items, "next_cursor" to page.nextCursor)
    }

    private fun decodeOffset(cursor: String?): Int {
        if (cursor == null) return 0
        if (!cursor.startsWith("offset:")) throw invalidArgument("cursor 无效")
        val digits = cursor.removePrefix("offset:")
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) throw invalidArgument("cursor 无效")
        val value = digits.toLongOrNull() ?: throw invalidArgument("cursor 无效")
        if (value > Int.MAX_VALUE.toLong()) throw invalidArgument("cursor 无效")
        return value.toInt()
    }

    private fun calendarError(code: CalendarErrorCode, message: String): PhoneActionException {
        val mapped = when (code) {
            CalendarErrorCode.PERMISSION_DENIED -> "PERMISSION_DENIED"
            CalendarErrorCode.NOT_FOUND -> "NOT_FOUND"
            CalendarErrorCode.INVALID_ARGUMENT -> "INVALID_ARGUMENT"
            CalendarErrorCode.UNAVAILABLE -> "UNAVAILABLE"
            CalendarErrorCode.PROVIDER_ERROR -> "PROVIDER_ERROR"
        }
        return PhoneActionException(mapped, message)
    }

    private fun contactsError(code: ContactsErrorCode, message: String): PhoneActionException {
        val mapped = when (code) {
            ContactsErrorCode.PERMISSION_DENIED -> "PERMISSION_DENIED"
            ContactsErrorCode.NOT_FOUND -> "NOT_FOUND"
            ContactsErrorCode.INVALID_ARGUMENT -> "INVALID_ARGUMENT"
            ContactsErrorCode.UNAVAILABLE -> "UNAVAILABLE"
            ContactsErrorCode.PROVIDER_ERROR -> "PROVIDER_ERROR"
        }
        return PhoneActionException(mapped, message)
    }

    private fun invalidArgument(message: String) = PhoneActionException("INVALID_ARGUMENT", message)

    // ---- 参数解析 ----

    private fun requireAction(args: Map<String, Any?>, group: String): String {
        val raw = args["action"]
        if (raw == null) throw invalidArgument("$group 需要 action；旧无 action 请求由旧处理器处理")
        val action = raw as? String ?: throw invalidArgument("action 必须是字符串")
        if (action.isBlank()) throw invalidArgument("$group 需要 action")
        return action.trim()
    }

    private fun optionalString(args: Map<String, Any?>, key: String, allowBlank: Boolean): String? {
        if (!args.containsKey(key) || args[key] == null) return null
        val value = args[key] as? String ?: throw invalidArgument("$key 必须是字符串")
        if (!allowBlank && value.isBlank()) throw invalidArgument("$key 不能为空")
        return value
    }

    private fun optionalLong(args: Map<String, Any?>, key: String): Long? {
        if (!args.containsKey(key) || args[key] == null) return null
        return when (val raw = args[key]) {
            is Number -> {
                val doubleValue = raw.toDouble()
                if (doubleValue.isNaN() || doubleValue.isInfinite() || doubleValue % 1.0 != 0.0) {
                    throw invalidArgument("$key 必须是整数毫秒")
                }
                raw.toLong()
            }
            is String -> raw.trim().toLongOrNull() ?: throw invalidArgument("$key 必须是整数毫秒")
            else -> throw invalidArgument("$key 必须是整数毫秒")
        }
    }

    private fun optionalInt(args: Map<String, Any?>, key: String): Int? {
        val value = optionalLong(args, key) ?: return null
        if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
            throw invalidArgument("$key 必须是整数")
        }
        return value.toInt()
    }

    private fun optionalBoolean(args: Map<String, Any?>, key: String): Boolean? {
        if (!args.containsKey(key) || args[key] == null) return null
        return args[key] as? Boolean ?: throw invalidArgument("$key 必须是布尔值")
    }

    private fun optionalLongList(args: Map<String, Any?>, key: String): List<Long>? {
        if (!args.containsKey(key) || args[key] == null) return null
        val list = args[key] as? List<*> ?: throw invalidArgument("$key 必须是整数数组")
        return list.map { item ->
            when (item) {
                is Number -> {
                    val doubleValue = item.toDouble()
                    if (doubleValue.isNaN() || doubleValue.isInfinite() || doubleValue % 1.0 != 0.0) {
                        throw invalidArgument("$key 只能包含整数")
                    }
                    item.toLong()
                }
                is String -> item.trim().toLongOrNull()
                    ?: throw invalidArgument("$key 只能包含整数")
                else -> throw invalidArgument("$key 只能包含整数")
            }
        }
    }

    private fun parseLocalDate(value: String, key: String): LocalDate = try {
        LocalDate.parse(value.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: DateTimeParseException) {
        throw invalidArgument("$key 必须是有效的 YYYY-MM-DD")
    }

    private fun requireLimit(limit: Int) {
        if (limit !in 1..MAX_LIMIT) {
            throw invalidArgument("limit 必须在 1..$MAX_LIMIT 之间")
        }
    }

    private fun readLimited(stream: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (output.size().toLong() + read > maxBytes.toLong()) {
                throw PhoneActionException("INVALID_ARGUMENT", "联系人头像超过 ${maxBytes / (1024 * 1024)} MiB 上限")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun detectImageMime(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        return null
    }

    private fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024
    }
}
