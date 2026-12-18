package io.github.djasdh.hermes_go.offline.providers

import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import java.io.Closeable
import java.io.InputStream

/** 联系人能力的失败分类；调用方可区分权限、无记录、参数错误与提供程序不可用。 */
enum class ContactsErrorCode {
    PERMISSION_DENIED,
    NOT_FOUND,
    INVALID_ARGUMENT,
    UNAVAILABLE,
    PROVIDER_ERROR,
}

/** 联系人调用结果。所有方法均无状态，不建立结果缓存或隐式联系人库。 */
sealed interface ContactsResult<out T> {
    data class Success<T>(val value: T) : ContactsResult<T>
    data class Failure(val code: ContactsErrorCode, val message: String) : ContactsResult<Nothing>
}

/** 联系人摘要，用于列表与分页。 */
data class ContactSummary(
    val id: Long,
    val lookupKey: String,
    val displayName: String?,
    val photoUri: String?,
    val hasPhone: Boolean,
    val starred: Boolean,
    val updatedAt: Long?,
)

/** 联系人电话明细。 */
data class ContactPhone(
    val number: String,
    val normalizedNumber: String?,
    val label: String?,
    val primary: Boolean,
)

/** 联系人邮箱明细。 */
data class ContactEmail(
    val address: String,
    val label: String?,
    val primary: Boolean,
)

/** 联系人组织明细。 */
data class ContactOrganization(
    val company: String?,
    val department: String?,
    val jobTitle: String?,
)

/** 联系人地址明细。 */
data class ContactAddress(
    val formattedAddress: String?,
    val label: String?,
)

/** 联系人详情；只在单次 get 调用中按 lookupKey 回源读取。 */
data class ContactDetail(
    val summary: ContactSummary,
    val givenName: String?,
    val familyName: String?,
    val nickname: String?,
    val birthday: String?,
    val notes: List<String>,
    val websites: List<String>,
    val phones: List<ContactPhone>,
    val emails: List<ContactEmail>,
    val organizations: List<ContactOrganization>,
    val addresses: List<ContactAddress>,
)

/** 联系人查询条件；分页游标由本模块生成，对调用方不透明。 */
data class ContactQuery(
    val keyword: String? = null,
    val organization: String? = null,
    val cursor: String? = null,
    val hasPhone: Boolean? = null,
    val starredOnly: Boolean = false,
    val modifiedAfter: Long? = null,
    val limit: Int,
)

/** 联系人分页结果。 */
data class ContactPage(
    val items: List<ContactSummary>,
    val nextCursor: String?,
    val hasMore: Boolean,
)

/** 单次查询返回的行游标抽象；Android 实现包装真实 ContentResolver 的 Cursor。 */
interface ContactsRowCursor : Closeable {
    fun moveToNext(): Boolean
    fun isNull(column: String): Boolean
    fun getString(column: String): String?
    fun getLong(column: String): Long
    fun getInt(column: String): Int
}

/** 联系人提供程序访问边界。由调用方显式提供，不在模块内部持有全局连接。 */
interface ContactsContentGateway {
    fun hasPermission(): Boolean

    fun queryContacts(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): ContactsRowCursor?

    fun queryData(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): ContactsRowCursor?

    fun queryPhoneMatches(phone: String, projection: List<String>): ContactsRowCursor?

    fun lookupContact(lookupKey: String, projection: List<String>): ContactsRowCursor?

    fun openPhoto(lookupKey: String): InputStream?
}

/**
 * M08 联系人读取模块。
 *
 * 列表按 ContactsContract 摘要字段读取；详情按 lookupKey 回查并通过 Data 表组装。
 * 查询条件只匹配通讯录中实际存在的姓名、组织/职务或备注，不生成或缓存联系人副本。
 */
class ContactsProvider(private val gateway: ContactsContentGateway) {

    fun hasPermission(): Boolean = try {
        gateway.hasPermission()
    } catch (_: SecurityException) {
        false
    }

    fun query(query: ContactQuery): ContactsResult<ContactPage> = guardContacts {
        if (query.limit <= 0) return@guardContacts invalidArgument("limit 必须为正整数")
        val offset = decodeCursor(query.cursor)
            ?: return@guardContacts invalidArgument("cursor 无效")
        if (!gateway.hasPermission()) return@guardContacts permissionDenied()

        val keyword = query.keyword?.trim().orEmpty().ifEmpty { null }
        val organization = query.organization?.trim().orEmpty().ifEmpty { null }

        val keywordDataIds = if (keyword != null) queryKeywordDataIds(keyword) else emptySet()
        val organizationIds = if (organization != null) queryOrganizationIds(organization) else null
        if (organizationIds != null && organizationIds.isEmpty()) {
            return@guardContacts ContactsResult.Success(ContactPage(emptyList(), null, false))
        }

        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        query.hasPhone?.let {
            clauses += "${Contacts.HAS_PHONE_NUMBER} = ?"
            args += if (it) "1" else "0"
        }
        if (query.starredOnly) {
            clauses += "${Contacts.STARRED} = 1"
        }
        query.modifiedAfter?.let {
            clauses += "${Contacts.CONTACT_LAST_UPDATED_TIMESTAMP} > ?"
            args += it.toString()
        }

        val cursor = gateway.queryContacts(
            projection = SUMMARY_PROJECTION,
            selection = clauses.joinToString(" AND ").ifEmpty { null },
            args = args.takeIf { it.isNotEmpty() },
            sort = SUMMARY_SORT,
        ) ?: throw ContactsGatewayUnavailable()

        val items = ArrayList<ContactSummary>()
        var skipped = 0L
        cursor.use {
            while (it.moveToNext()) {
                val id = it.getLong(Contacts._ID)
                val displayName = it.getStringOrNull(Contacts.DISPLAY_NAME_PRIMARY)
                val keywordMatches = keyword == null ||
                    displayName?.contains(keyword, ignoreCase = true) == true ||
                    keywordDataIds.contains(id)
                val organizationMatches = organizationIds == null || organizationIds.contains(id)
                if (!keywordMatches || !organizationMatches) continue
                if (skipped < offset) {
                    skipped++
                    continue
                }
                items += mapSummary(it)
                if (items.size > query.limit) break
            }
        }
        val hasMore = items.size > query.limit
        if (hasMore) items.removeAt(items.lastIndex)
        ContactsResult.Success(
            ContactPage(
                items = items,
                nextCursor = if (hasMore) encodeCursor(offset + query.limit) else null,
                hasMore = hasMore,
            )
        )
    }

    fun get(lookupKey: String): ContactsResult<ContactDetail> = guardContacts {
        val key = lookupKey.trim()
        if (key.isEmpty()) return@guardContacts invalidArgument("lookupKey 不能为空")
        if (!gateway.hasPermission()) return@guardContacts permissionDenied()

        val cursor = gateway.lookupContact(key, SUMMARY_PROJECTION) ?: throw ContactsGatewayUnavailable()
        var summary: ContactSummary? = null
        cursor.use {
            if (it.moveToNext()) summary = mapSummary(it)
        }
        val found = summary ?: return@guardContacts notFound("未找到联系人")
        ContactsResult.Success(loadDetail(found))
    }

    fun findByPhone(phone: String): ContactsResult<List<ContactSummary>> = guardContacts {
        val number = phone.trim()
        if (number.isEmpty()) return@guardContacts invalidArgument("phone 不能为空")
        if (!gateway.hasPermission()) return@guardContacts permissionDenied()
        val cursor = gateway.queryPhoneMatches(number, ID_PROJECTION) ?: throw ContactsGatewayUnavailable()
        val ids = LinkedHashSet<Long>()
        cursor.use {
            while (it.moveToNext()) {
                if (!it.isNull(Data.CONTACT_ID)) ids += it.getLong(Data.CONTACT_ID)
            }
        }
        loadSummariesByIds(ids.toList())
    }

    fun findByEmail(email: String): ContactsResult<List<ContactSummary>> = guardContacts {
        val address = email.trim()
        if (address.isEmpty()) return@guardContacts invalidArgument("email 不能为空")
        if (!gateway.hasPermission()) return@guardContacts permissionDenied()
        val cursor = gateway.queryData(
            projection = ID_PROJECTION,
            selection = "${Data.MIMETYPE} = ? AND ${Email.ADDRESS} = ? COLLATE NOCASE",
            args = listOf(Email.CONTENT_ITEM_TYPE, address),
            sort = "${Data.CONTACT_ID} ASC",
        ) ?: throw ContactsGatewayUnavailable()
        val ids = LinkedHashSet<Long>()
        cursor.use {
            while (it.moveToNext()) {
                if (!it.isNull(Data.CONTACT_ID)) ids += it.getLong(Data.CONTACT_ID)
            }
        }
        loadSummariesByIds(ids.toList())
    }

    /**
     * 打开联系人头像流。返回的流由接收者负责关闭；联系人不存在或没有头像均返回 NOT_FOUND。
     */
    fun openPhoto(lookupKey: String): ContactsResult<InputStream> = guardContacts {
        val key = lookupKey.trim()
        if (key.isEmpty()) return@guardContacts invalidArgument("lookupKey 不能为空")
        if (!gateway.hasPermission()) return@guardContacts permissionDenied()
        val cursor = gateway.lookupContact(key, listOf(Contacts._ID)) ?: throw ContactsGatewayUnavailable()
        val exists = cursor.use { it.moveToNext() }
        if (!exists) return@guardContacts notFound("未找到联系人")
        val stream = gateway.openPhoto(key) ?: return@guardContacts notFound("联系人没有头像")
        ContactsResult.Success(stream)
    }

    private fun loadSummariesByIds(ids: List<Long>): ContactsResult<List<ContactSummary>> {
        if (ids.isEmpty()) return ContactsResult.Success(emptyList())
        val result = ArrayList<ContactSummary>()
        for (chunk in ids.distinct().chunked(MAX_IN_CLAUSE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val cursor = gateway.queryContacts(
                projection = SUMMARY_PROJECTION,
                selection = "${Contacts._ID} IN ($placeholders)",
                args = chunk.map { it.toString() },
                sort = SUMMARY_SORT,
            ) ?: throw ContactsGatewayUnavailable()
            cursor.use {
                while (it.moveToNext()) result += mapSummary(it)
            }
        }
        return ContactsResult.Success(result)
    }

    private fun queryKeywordDataIds(keyword: String): Set<Long> {
        val pattern = likePattern(keyword)
        val ids = LinkedHashSet<Long>()
        collectDataContactIds(
            selection = "${Data.MIMETYPE} = ? AND (" +
                "${Organization.COMPANY} LIKE ? ESCAPE '\\' OR " +
                "${Organization.TITLE} LIKE ? ESCAPE '\\' OR " +
                "${Organization.DEPARTMENT} LIKE ? ESCAPE '\\' OR " +
                "${Organization.JOB_DESCRIPTION} LIKE ? ESCAPE '\\')",
            args = listOf(
                Organization.CONTENT_ITEM_TYPE,
                pattern,
                pattern,
                pattern,
                pattern,
            ),
            into = ids,
        )
        collectDataContactIds(
            selection = "${Data.MIMETYPE} = ? AND ${Note.NOTE} LIKE ? ESCAPE '\\'",
            args = listOf(Note.CONTENT_ITEM_TYPE, pattern),
            into = ids,
        )
        return ids
    }

    private fun queryOrganizationIds(organization: String): Set<Long> {
        val pattern = likePattern(organization)
        val ids = LinkedHashSet<Long>()
        collectDataContactIds(
            selection = "${Data.MIMETYPE} = ? AND (" +
                "${Organization.COMPANY} LIKE ? ESCAPE '\\' OR " +
                "${Organization.DEPARTMENT} LIKE ? ESCAPE '\\')",
            args = listOf(Organization.CONTENT_ITEM_TYPE, pattern, pattern),
            into = ids,
        )
        return ids
    }

    private fun collectDataContactIds(
        selection: String,
        args: List<String>,
        into: MutableSet<Long>,
    ) {
        val cursor = gateway.queryData(
            projection = ID_PROJECTION,
            selection = selection,
            args = args,
            sort = "${Data.CONTACT_ID} ASC",
        ) ?: throw ContactsGatewayUnavailable()
        cursor.use {
            while (it.moveToNext()) {
                if (!it.isNull(Data.CONTACT_ID)) into += it.getLong(Data.CONTACT_ID)
            }
        }
    }

    private fun loadDetail(summary: ContactSummary): ContactDetail {
        val cursor = gateway.queryData(
            projection = DATA_PROJECTION,
            selection = "${Data.CONTACT_ID} = ?",
            args = listOf(summary.id.toString()),
            sort = "${Data._ID} ASC",
        ) ?: throw ContactsGatewayUnavailable()

        var givenName: String? = null
        var familyName: String? = null
        var nickname: String? = null
        var birthday: String? = null
        val notes = ArrayList<String>()
        val websites = ArrayList<String>()
        val phones = ArrayList<ContactPhone>()
        val emails = ArrayList<ContactEmail>()
        val organizations = ArrayList<ContactOrganization>()
        val addresses = ArrayList<ContactAddress>()

        cursor.use {
            while (it.moveToNext()) {
                val mimeType = it.getStringOrNull(Data.MIMETYPE) ?: continue
                when (mimeType) {
                    StructuredName.CONTENT_ITEM_TYPE -> {
                        givenName = givenName ?: it.getStringOrNull(StructuredName.GIVEN_NAME).nonBlank()
                        familyName = familyName ?: it.getStringOrNull(StructuredName.FAMILY_NAME).nonBlank()
                    }

                    Nickname.CONTENT_ITEM_TYPE -> {
                        nickname = nickname ?: it.getStringOrNull(Nickname.NAME).nonBlank()
                    }

                    Event.CONTENT_ITEM_TYPE -> {
                        if (it.getInt(Event.TYPE) == Event.TYPE_BIRTHDAY) {
                            birthday = birthday ?: it.getStringOrNull(Event.START_DATE).nonBlank()
                        }
                    }

                    Note.CONTENT_ITEM_TYPE -> {
                        it.getStringOrNull(Note.NOTE).nonBlank()?.let(notes::add)
                    }

                    Website.CONTENT_ITEM_TYPE -> {
                        it.getStringOrNull(Website.URL).nonBlank()?.let(websites::add)
                    }

                    Phone.CONTENT_ITEM_TYPE -> {
                        val number = it.getStringOrNull(Phone.NUMBER).nonBlank()
                        if (number != null) {
                            val type = if (it.isNull(Phone.TYPE)) 0 else it.getInt(Phone.TYPE)
                            val customLabel = it.getStringOrNull(Phone.LABEL).nonBlank()
                            phones += ContactPhone(
                                number = number,
                                normalizedNumber = it.getStringOrNull(Phone.NORMALIZED_NUMBER).nonBlank(),
                                label = phoneLabel(type, customLabel),
                                primary = it.getInt(Data.IS_PRIMARY) != 0,
                            )
                        }
                    }

                    Email.CONTENT_ITEM_TYPE -> {
                        val address = it.getStringOrNull(Email.ADDRESS).nonBlank()
                        if (address != null) {
                            val type = if (it.isNull(Email.TYPE)) 0 else it.getInt(Email.TYPE)
                            val customLabel = it.getStringOrNull(Email.LABEL).nonBlank()
                            emails += ContactEmail(
                                address = address,
                                label = emailLabel(type, customLabel),
                                primary = it.getInt(Data.IS_PRIMARY) != 0,
                            )
                        }
                    }

                    Organization.CONTENT_ITEM_TYPE -> {
                        val company = it.getStringOrNull(Organization.COMPANY).nonBlank()
                        val department = it.getStringOrNull(Organization.DEPARTMENT).nonBlank()
                        val jobTitle = it.getStringOrNull(Organization.TITLE).nonBlank()
                        if (company != null || department != null || jobTitle != null) {
                            organizations += ContactOrganization(company, department, jobTitle)
                        }
                    }

                    StructuredPostal.CONTENT_ITEM_TYPE -> {
                        val formatted = it.getStringOrNull(StructuredPostal.FORMATTED_ADDRESS).nonBlank()
                        if (formatted != null) {
                            val type = if (it.isNull(StructuredPostal.TYPE)) 0 else it.getInt(StructuredPostal.TYPE)
                            val customLabel = it.getStringOrNull(StructuredPostal.LABEL).nonBlank()
                            addresses += ContactAddress(formatted, postalLabel(type, customLabel))
                        }
                    }
                }
            }
        }
        return ContactDetail(
            summary = summary,
            givenName = givenName,
            familyName = familyName,
            nickname = nickname,
            birthday = birthday,
            notes = notes,
            websites = websites,
            phones = phones,
            emails = emails,
            organizations = organizations,
            addresses = addresses,
        )
    }

    private fun mapSummary(row: ContactsRowCursor): ContactSummary {
        val updatedAt = if (row.isNull(Contacts.CONTACT_LAST_UPDATED_TIMESTAMP)) {
            null
        } else {
            row.getLong(Contacts.CONTACT_LAST_UPDATED_TIMESTAMP).takeIf { it > 0 }
        }
        return ContactSummary(
            id = row.getLong(Contacts._ID),
            lookupKey = row.getStringOrNull(Contacts.LOOKUP_KEY).orEmpty(),
            displayName = row.getStringOrNull(Contacts.DISPLAY_NAME_PRIMARY),
            photoUri = row.getStringOrNull(Contacts.PHOTO_URI),
            hasPhone = row.getInt(Contacts.HAS_PHONE_NUMBER) != 0,
            starred = row.getInt(Contacts.STARRED) != 0,
            updatedAt = updatedAt,
        )
    }

    private fun ContactsRowCursor.getStringOrNull(column: String): String? =
        if (isNull(column)) null else getString(column)

    private fun String?.nonBlank(): String? = this?.takeIf { it.isNotBlank() }

    private inline fun <T> guardContacts(block: () -> ContactsResult<T>): ContactsResult<T> = try {
        block()
    } catch (_: ContactsGatewayUnavailable) {
        ContactsResult.Failure(ContactsErrorCode.UNAVAILABLE, "联系人提供程序当前不可用")
    } catch (_: SecurityException) {
        permissionDenied()
    } catch (e: IllegalArgumentException) {
        invalidArgument(e.message ?: "参数错误")
    } catch (e: Exception) {
        ContactsResult.Failure(ContactsErrorCode.PROVIDER_ERROR, e.message ?: "读取联系人时发生错误")
    }

    private fun permissionDenied() = ContactsResult.Failure(
        ContactsErrorCode.PERMISSION_DENIED,
        "没有读取联系人的权限",
    )

    private fun invalidArgument(message: String) = ContactsResult.Failure(
        ContactsErrorCode.INVALID_ARGUMENT,
        message,
    )

    private fun notFound(message: String) = ContactsResult.Failure(
        ContactsErrorCode.NOT_FOUND,
        message,
    )

    private class ContactsGatewayUnavailable : Exception()

    private companion object {
        private const val MAX_IN_CLAUSE = 500
        private const val CURSOR_PREFIX = "offset:"

        private val SUMMARY_FIELDS = listOf(
            Contacts.LOOKUP_KEY,
            Contacts.DISPLAY_NAME_PRIMARY,
            Contacts.PHOTO_URI,
            Contacts.HAS_PHONE_NUMBER,
            Contacts.STARRED,
            Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
        )
        private val SUMMARY_PROJECTION = listOf(Contacts._ID) + SUMMARY_FIELDS
        private val ID_PROJECTION = listOf(Data.CONTACT_ID)
        private val DATA_PROJECTION = listOf(
            Data._ID,
            Data.MIMETYPE,
            Data.DATA1,
            Data.DATA2,
            Data.DATA3,
            Data.DATA4,
            Data.DATA5,
            Data.DATA6,
            Data.IS_PRIMARY,
        )
        private val SUMMARY_SORT =
            "${Contacts.SORT_KEY_PRIMARY} ASC, ${Contacts._ID} ASC"

        private fun encodeCursor(offset: Long): String = "$CURSOR_PREFIX$offset"

        private fun decodeCursor(cursor: String?): Long? {
            if (cursor == null) return 0L
            if (!cursor.startsWith(CURSOR_PREFIX)) return null
            val raw = cursor.removePrefix(CURSOR_PREFIX)
            if (raw.isEmpty() || raw.any { it !in '0'..'9' }) return null
            return raw.toLongOrNull()
        }

        // LIKE 中的 %、_ 和转义符按字面量匹配，避免用户输入变成通配符。
        private fun likePattern(keyword: String): String = buildString {
            append('%')
            for (c in keyword) {
                if (c == '\\' || c == '%' || c == '_') append('\\')
                append(c)
            }
            append('%')
        }

        private fun phoneLabel(type: Int, custom: String?): String? = when (type) {
            Phone.TYPE_HOME -> "home"
            Phone.TYPE_MOBILE -> "mobile"
            Phone.TYPE_WORK -> "work"
            Phone.TYPE_FAX_WORK -> "fax_work"
            Phone.TYPE_FAX_HOME -> "fax_home"
            Phone.TYPE_PAGER -> "pager"
            Phone.TYPE_OTHER -> "other"
            Phone.TYPE_CALLBACK -> "callback"
            Phone.TYPE_CAR -> "car"
            Phone.TYPE_COMPANY_MAIN -> "company_main"
            Phone.TYPE_ISDN -> "isdn"
            Phone.TYPE_MAIN -> "main"
            Phone.TYPE_OTHER_FAX -> "other_fax"
            Phone.TYPE_RADIO -> "radio"
            Phone.TYPE_TELEX -> "telex"
            Phone.TYPE_TTY_TDD -> "tty_tdd"
            Phone.TYPE_WORK_MOBILE -> "work_mobile"
            Phone.TYPE_WORK_PAGER -> "work_pager"
            Phone.TYPE_ASSISTANT -> "assistant"
            Phone.TYPE_MMS -> "mms"
            0 -> custom ?: "custom"
            else -> custom ?: "other"
        }

        private fun emailLabel(type: Int, custom: String?): String? = when (type) {
            Email.TYPE_HOME -> "home"
            Email.TYPE_WORK -> "work"
            Email.TYPE_OTHER -> "other"
            Email.TYPE_MOBILE -> "mobile"
            0 -> custom ?: "custom"
            else -> custom ?: "other"
        }

        private fun postalLabel(type: Int, custom: String?): String? = when (type) {
            StructuredPostal.TYPE_HOME -> "home"
            StructuredPostal.TYPE_WORK -> "work"
            StructuredPostal.TYPE_OTHER -> "other"
            0 -> custom ?: "custom"
            else -> custom ?: "other"
        }
    }
}
