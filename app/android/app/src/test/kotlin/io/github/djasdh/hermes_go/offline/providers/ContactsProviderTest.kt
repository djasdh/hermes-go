package io.github.djasdh.hermes_go.offline.providers

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsProviderTest {
    private class FakeCursor(private val rows: List<Map<String, Any?>>) : ContactsRowCursor {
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

    private class FakeGateway : ContactsContentGateway {
        var permitted = true
        var permissionFailure: RuntimeException? = null
        var contactsResponder: (String?, List<String>?, String?) -> List<Map<String, Any?>>? =
            { _, _, _ -> emptyList() }
        var dataResponder: (String?, List<String>?, String?) -> List<Map<String, Any?>>? =
            { _, _, _ -> emptyList() }
        var phoneResponder: (String) -> List<Map<String, Any?>>? = { emptyList() }
        var lookupResponder: (String) -> List<Map<String, Any?>>? = { emptyList() }
        var photoResponder: (String) -> InputStream? = { null }
        var failContacts: RuntimeException? = null

        var lastCursor: FakeCursor? = null
        var lastContactsSelection: String? = null
        var lastContactsArgs: List<String>? = null
        var lastContactsSort: String? = null
        var lastContactsProjection: List<String>? = null
        var lastDataSelection: String? = null
        var lastDataArgs: List<String>? = null
        var lastDataSort: String? = null
        val dataQueries = mutableListOf<Pair<String?, List<String>?>>()
        var lastPhone: String? = null
        var lastPhoneProjection: List<String>? = null
        var lastLookup: String? = null
        var lookupCount = 0
        var dataQueryCount = 0

        override fun hasPermission(): Boolean {
            permissionFailure?.let { throw it }
            return permitted
        }

        private fun cursorOrNull(rows: List<Map<String, Any?>>?): ContactsRowCursor? = try {
            val cursor = rows?.let(::FakeCursor) ?: return null
            lastCursor = cursor
            cursor
        } catch (e: Exception) {
            throw e
        }

        override fun queryContacts(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): ContactsRowCursor? {
            lastContactsSelection = selection
            lastContactsArgs = args
            lastContactsSort = sort
            lastContactsProjection = projection
            failContacts?.let { throw it }
            return cursorOrNull(contactsResponder(selection, args, sort))
        }

        override fun queryData(
            projection: List<String>,
            selection: String?,
            args: List<String>?,
            sort: String?,
        ): ContactsRowCursor? {
            dataQueryCount++
            lastDataSelection = selection
            lastDataArgs = args
            lastDataSort = sort
            dataQueries += selection to args
            return cursorOrNull(dataResponder(selection, args, sort))
        }

        override fun queryPhoneMatches(phone: String, projection: List<String>): ContactsRowCursor? {
            lastPhone = phone
            lastPhoneProjection = projection
            return cursorOrNull(phoneResponder(phone))
        }

        override fun lookupContact(lookupKey: String, projection: List<String>): ContactsRowCursor? {
            lookupCount++
            lastLookup = lookupKey
            return cursorOrNull(lookupResponder(lookupKey))
        }

        override fun openPhoto(lookupKey: String): InputStream? = photoResponder(lookupKey)
    }

    private fun summaryRow(
        id: Long,
        lookup: String,
        name: String?,
        photo: String? = null,
        hasPhone: Int = 1,
        starred: Int = 0,
        updated: Long? = 1000L,
    ): Map<String, Any?> = mapOf(
        "_id" to id,
        "lookup" to lookup,
        "display_name" to name,
        "photo_uri" to photo,
        "has_phone_number" to hasPhone,
        "starred" to starred,
        "contact_last_updated_timestamp" to updated,
    )

    @Test
    fun queryMapsSummariesAndPaginates() {
        val gateway = FakeGateway().apply {
            contactsResponder = { _, _, _ ->
                listOf(
                    summaryRow(1L, "L1", "张三", "content://photo/1", hasPhone = 1, starred = 1, updated = 1234L),
                    summaryRow(2L, "L2", "李四", null, hasPhone = 0, starred = 0, updated = 0L),
                    summaryRow(3L, "L3", "王五", null, hasPhone = 1, starred = 0, updated = null),
                )
            }
        }
        val provider = ContactsProvider(gateway)
        val query = ContactQuery(
            hasPhone = true,
            starredOnly = true,
            modifiedAfter = 500L,
            limit = 2,
        )
        val firstPage = (provider.query(query) as ContactsResult.Success).value
        assertEquals(2, firstPage.items.size)
        assertTrue(firstPage.hasMore)
        assertEquals("offset:2", firstPage.nextCursor)
        assertEquals(ContactSummary(1L, "L1", "张三", "content://photo/1", true, true, 1234L), firstPage.items[0])
        assertEquals(ContactSummary(2L, "L2", "李四", null, false, false, null), firstPage.items[1])
        assertEquals("has_phone_number = ? AND starred = 1 AND contact_last_updated_timestamp > ?", gateway.lastContactsSelection)
        assertEquals(listOf("1", "500"), gateway.lastContactsArgs)
        assertTrue(gateway.lastContactsSort.orEmpty().contains("sort_key ASC"))
        assertTrue(gateway.lastContactsProjection.orEmpty().containsAll(listOf(
            "_id", "lookup", "display_name", "photo_uri", "has_phone_number", "starred", "contact_last_updated_timestamp",
        )))
        assertTrue(gateway.lastCursor!!.closed)

        val secondPage = (provider.query(query.copy(cursor = firstPage.nextCursor)) as ContactsResult.Success).value
        assertEquals(1, secondPage.items.size)
        assertEquals(3L, secondPage.items[0].id)
        assertNull(secondPage.items[0].updatedAt)
        assertFalse(secondPage.hasMore)
        assertNull(secondPage.nextCursor)
        assertTrue(gateway.lastCursor!!.closed)

        val beyond = (provider.query(query.copy(cursor = "offset:10")) as ContactsResult.Success).value
        assertTrue(beyond.items.isEmpty())
        assertFalse(beyond.hasMore)
        assertNull(beyond.nextCursor)
    }

    @Test
    fun queryFiltersByKeywordOrganizationAndDataFields() {
        val orgType = "vnd.android.cursor.item/organization"
        val noteType = "vnd.android.cursor.item/note"
        val gateway = FakeGateway().apply {
            contactsResponder = { _, _, _ ->
                listOf(
                    summaryRow(1L, "L1", "采购小王"),
                    summaryRow(2L, "L2", "李四"),
                    summaryRow(3L, "L3", "王五"),
                )
            }
            dataResponder = { _, args, _ ->
                when {
                    args?.size == 5 && args[0] == orgType -> listOf(mapOf("contact_id" to 2L))
                    args?.size == 2 && args[0] == noteType -> listOf(mapOf("contact_id" to 3L))
                    args?.size == 3 && args[0] == orgType && args[1] == "%星河%" ->
                        listOf(mapOf("contact_id" to 2L))
                    else -> emptyList()
                }
            }
        }
        val provider = ContactsProvider(gateway)

        val keywordPage = (provider.query(ContactQuery(keyword = "采购", limit = 10)) as ContactsResult.Success).value
        assertEquals(listOf(1L, 2L, 3L), keywordPage.items.map { it.id })
        val keywordQueries = gateway.dataQueries.toList()
        assertEquals(2, keywordQueries.size)
        assertTrue(keywordQueries[0].first.orEmpty().contains("ESCAPE '\\'"))
        assertEquals(listOf(orgType, "%采购%", "%采购%", "%采购%", "%采购%"), keywordQueries[0].second)
        assertEquals(listOf(noteType, "%采购%"), keywordQueries[1].second)

        val dataQueryCountBeforeOrg = gateway.dataQueries.size
        val organizationPage = (provider.query(ContactQuery(organization = "星河", limit = 10)) as ContactsResult.Success).value
        assertEquals(listOf(2L), organizationPage.items.map { it.id })
        val orgQuery = gateway.dataQueries.drop(dataQueryCountBeforeOrg).single()
        assertTrue(orgQuery.first.orEmpty().contains("data1 LIKE ? ESCAPE '\\'"))
        assertEquals(listOf(orgType, "%星河%", "%星河%"), orgQuery.second)

        val dataQueryCountBeforeNoMatch = gateway.dataQueries.size
        val noMatch = (provider.query(ContactQuery(organization = "不存在", limit = 10)) as ContactsResult.Success).value
        assertTrue(noMatch.items.isEmpty())
        assertFalse(noMatch.hasMore)
        val noMatchQuery = gateway.dataQueries.drop(dataQueryCountBeforeNoMatch).single()
        assertEquals(listOf(orgType, "%不存在%", "%不存在%"), noMatchQuery.second)
    }

    @Test
    fun getMapsContactDetailsByLookupKey() {
        val nameType = "vnd.android.cursor.item/name"
        val nicknameType = "vnd.android.cursor.item/nickname"
        val eventType = "vnd.android.cursor.item/contact_event"
        val phoneType = "vnd.android.cursor.item/phone_v2"
        val emailType = "vnd.android.cursor.item/email_v2"
        val orgType = "vnd.android.cursor.item/organization"
        val noteType = "vnd.android.cursor.item/note"
        val websiteType = "vnd.android.cursor.item/website"
        val postalType = "vnd.android.cursor.item/postal-address_v2"

        val gateway = FakeGateway().apply {
            lookupResponder = { key ->
                if (key == "LK1") listOf(summaryRow(1L, "LK1", "张三", "content://photo/1")) else emptyList()
            }
            dataResponder = { selection, args, _ ->
                if (selection == "contact_id = ?" && args == listOf("1")) {
                    listOf(
                        mapOf("_id" to 1L, "mimetype" to nameType, "data1" to null, "data2" to "三", "data3" to "张"),
                        mapOf("_id" to 2L, "mimetype" to nicknameType, "data1" to "老张"),
                        mapOf("_id" to 3L, "mimetype" to eventType, "data1" to "2015-01-01", "data2" to 1),
                        mapOf("_id" to 4L, "mimetype" to eventType, "data1" to "1990-05-01", "data2" to 3),
                        mapOf(
                            "_id" to 5L, "mimetype" to phoneType, "data1" to "13800138000",
                            "data2" to 2, "data4" to "+8613800138000", "is_primary" to 1,
                        ),
                        mapOf(
                            "_id" to 6L, "mimetype" to phoneType, "data1" to "010-1234",
                            "data2" to 0, "data3" to "办公室", "is_primary" to 0,
                        ),
                        mapOf(
                            "_id" to 7L, "mimetype" to emailType, "data1" to "a@example.com",
                            "data2" to 2, "is_primary" to 1,
                        ),
                        mapOf(
                            "_id" to 8L, "mimetype" to orgType, "data1" to "星河科技",
                            "data4" to "采购经理", "data5" to "采购部",
                        ),
                        mapOf("_id" to 9L, "mimetype" to noteType, "data1" to "喜欢喝咖啡"),
                        mapOf("_id" to 10L, "mimetype" to websiteType, "data1" to "https://example.com"),
                        mapOf(
                            "_id" to 11L, "mimetype" to postalType, "data1" to "北京市朝阳区",
                            "data2" to 2,
                        ),
                    )
                } else {
                    emptyList()
                }
            }
        }
        val detail = (ContactsProvider(gateway).get("LK1") as ContactsResult.Success).value
        assertEquals(ContactSummary(1L, "LK1", "张三", "content://photo/1", true, false, 1000L), detail.summary)
        assertEquals("三", detail.givenName)
        assertEquals("张", detail.familyName)
        assertEquals("老张", detail.nickname)
        assertEquals("1990-05-01", detail.birthday)
        assertEquals(listOf("喜欢喝咖啡"), detail.notes)
        assertEquals(listOf("https://example.com"), detail.websites)
        assertEquals(
            listOf(
                ContactPhone("13800138000", "+8613800138000", "mobile", true),
                ContactPhone("010-1234", null, "办公室", false),
            ),
            detail.phones,
        )
        assertEquals(listOf(ContactEmail("a@example.com", "work", true)), detail.emails)
        assertEquals(listOf(ContactOrganization("星河科技", "采购部", "采购经理")), detail.organizations)
        assertEquals(listOf(ContactAddress("北京市朝阳区", "work")), detail.addresses)
        assertEquals("contact_id = ?", gateway.lastDataSelection)
        assertEquals(listOf("1"), gateway.lastDataArgs)
        assertTrue(gateway.lastDataSort.orEmpty().contains("_id ASC"))
        assertTrue(gateway.lastCursor!!.closed)
    }

    @Test
    fun findByPhoneAndEmailResolveSummariesAndOpenPhotoStream() {
        val nameType = "vnd.android.cursor.item/name"
        val emailType = "vnd.android.cursor.item/email_v2"
        val gateway = FakeGateway().apply {
            phoneResponder = { phone ->
                if (phone == "13800138000") {
                    listOf(mapOf("contact_id" to 2L), mapOf("contact_id" to 3L), mapOf("contact_id" to 2L))
                } else {
                    emptyList()
                }
            }
            contactsResponder = { selection, args, _ ->
                if (selection == "_id IN (?,?)") {
                    listOf(summaryRow(2L, "L2", "李四"), summaryRow(3L, "L3", "王五"))
                } else {
                    emptyList()
                }
            }
        }
        val provider = ContactsProvider(gateway)
        val byPhone = (provider.findByPhone(" 13800138000 ") as ContactsResult.Success).value
        assertEquals(listOf(2L, 3L), byPhone.map { it.id })
        assertEquals("13800138000", gateway.lastPhone)
        assertEquals(listOf("contact_id"), gateway.lastPhoneProjection)
        assertEquals("_id IN (?,?)", gateway.lastContactsSelection)
        assertEquals(listOf("2", "3"), gateway.lastContactsArgs)

        gateway.dataResponder = { selection, args, _ ->
            if (selection == "mimetype = ? AND data1 = ? COLLATE NOCASE" && args == listOf(emailType, "Li@Example.com")) {
                listOf(mapOf("contact_id" to 3L))
            } else {
                emptyList()
            }
        }
        gateway.contactsResponder = { selection, args, _ ->
            if (selection == "_id IN (?)" && args == listOf("3")) {
                listOf(summaryRow(3L, "L3", "王五"))
            } else {
                emptyList()
            }
        }
        val byEmail = (provider.findByEmail(" Li@Example.com ") as ContactsResult.Success).value
        assertEquals(listOf(3L), byEmail.map { it.id })
        assertEquals(listOf(emailType, "Li@Example.com"), gateway.lastDataArgs)

        val trackingStream = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            var closed = false
            override fun close() {
                closed = true
                super.close()
            }
        }
        gateway.lookupResponder = { key ->
            if (key == "LK3") listOf(summaryRow(3L, "LK3", "王五")) else emptyList()
        }
        gateway.photoResponder = { key -> if (key == "LK3") trackingStream else null }
        val stream = (provider.openPhoto(" LK3 ") as ContactsResult.Success).value
        assertFalse(trackingStream.closed)
        assertEquals(1, stream.read())
        stream.close()
        assertTrue(trackingStream.closed)
    }

    @Test
    fun failuresAreDistinguishable() {
        val denied = FakeGateway().apply { permitted = false }
        val deniedProvider = ContactsProvider(denied)
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (deniedProvider.query(ContactQuery(limit = 10)) as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (deniedProvider.get("LK1") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (deniedProvider.findByPhone("123") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (deniedProvider.findByEmail("a@b.c") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (deniedProvider.openPhoto("LK1") as ContactsResult.Failure).code,
        )

        val provider = ContactsProvider(FakeGateway())
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.query(ContactQuery(limit = 0)) as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.query(ContactQuery(limit = 5, cursor = "bad")) as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.query(ContactQuery(limit = 5, cursor = "offset:-1")) as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.get("  ") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.findByPhone(" ") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.findByEmail(" ") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.INVALID_ARGUMENT,
            (provider.openPhoto(" ") as ContactsResult.Failure).code,
        )

        assertEquals(
            ContactsErrorCode.NOT_FOUND,
            (provider.get("missing") as ContactsResult.Failure).code,
        )
        assertEquals(
            ContactsErrorCode.NOT_FOUND,
            (provider.openPhoto("missing") as ContactsResult.Failure).code,
        )

        val noPhoto = FakeGateway().apply {
            lookupResponder = { listOf(summaryRow(1L, "LK1", "张三")) }
            photoResponder = { null }
        }
        assertEquals(
            ContactsErrorCode.NOT_FOUND,
            (ContactsProvider(noPhoto).openPhoto("LK1") as ContactsResult.Failure).code,
        )

        val unavailable = FakeGateway().apply {
            contactsResponder = { _, _, _ -> null }
        }
        assertEquals(
            ContactsErrorCode.UNAVAILABLE,
            (ContactsProvider(unavailable).query(ContactQuery(limit = 10)) as ContactsResult.Failure).code,
        )
        val unavailableData = FakeGateway().apply {
            dataResponder = { _, _, _ -> null }
        }
        assertEquals(
            ContactsErrorCode.UNAVAILABLE,
            (ContactsProvider(unavailableData).findByEmail("a@b.c") as ContactsResult.Failure).code,
        )

        val forbidden = FakeGateway().apply { failContacts = SecurityException("denied") }
        assertEquals(
            ContactsErrorCode.PERMISSION_DENIED,
            (ContactsProvider(forbidden).query(ContactQuery(limit = 10)) as ContactsResult.Failure).code,
        )
        val broken = FakeGateway().apply { failContacts = IllegalStateException("provider broke") }
        assertEquals(
            ContactsErrorCode.PROVIDER_ERROR,
            (ContactsProvider(broken).query(ContactQuery(limit = 10)) as ContactsResult.Failure).code,
        )

        val empty = FakeGateway()
        assertTrue((ContactsProvider(empty).findByPhone("123") as ContactsResult.Success).value.isEmpty())
        assertNotNull(ContactsProvider(empty).query(ContactQuery(limit = 1)))
    }

    @Test
    fun hasPermissionReturnsFalseOnSecurityException() {
        val gateway = FakeGateway().apply { permissionFailure = SecurityException("denied") }
        assertFalse(ContactsProvider(gateway).hasPermission())
    }

    @Test
    fun dataQueryReturnsNoIdsProducesEmptyQueryResults() {
        val gateway = FakeGateway()
        val provider = ContactsProvider(gateway)
        val phone = (provider.findByPhone("123") as ContactsResult.Success).value
        val email = (provider.findByEmail("none@example.com") as ContactsResult.Success).value
        assertTrue(phone.isEmpty())
        assertTrue(email.isEmpty())
    }

    @Test
    fun keywordEscapesLikeWildcards() {
        val orgType = "vnd.android.cursor.item/organization"
        val gateway = FakeGateway().apply {
            dataResponder = { _, args, _ ->
                if (args?.firstOrNull() == orgType && args.size == 5) {
                    listOf(mapOf("contact_id" to 7L))
                } else {
                    emptyList()
                }
            }
            contactsResponder = { _, _, _ -> listOf(summaryRow(7L, "L7", "七号")) }
        }
        val page = (ContactsProvider(gateway).query(ContactQuery(keyword = "50%_", limit = 5)) as ContactsResult.Success).value
        assertEquals(listOf(7L), page.items.map { it.id })
        val orgQuery = gateway.dataQueries.first { it.second?.size == 5 }
        assertEquals(listOf(orgType, "%50\\%\\_%", "%50\\%\\_%", "%50\\%\\_%", "%50\\%\\_%"), orgQuery.second)
    }
}
