package io.github.djasdh.hermes_go.offline.actions

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.test.InstrumentationTestCase
import java.util.UUID

/**
 * 使用模拟器真实 ContactsContract 写入隔离测试联系人，验证 CH07：
 * `find_by_email` 返回对象带 `phones[].number`，随后删除该测试 RawContact。
 * 写权限只放在测试 APK 的 AndroidManifest.xml，不修改主 Manifest。
 */
@Suppress("DEPRECATION")
class PeopleActionsDeviceTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    fun testFindByEmailReturnsPhoneAndCleansIsolatedContact() {
        val read = context.checkSelfPermission(Manifest.permission.READ_CONTACTS)
        assertTrue(
            "设备测试需要 READ_CONTACTS 运行时权限（当前 ${permissionLabel(read)}）",
            read == PackageManager.PERMISSION_GRANTED,
        )
        val automation = instrumentation.uiAutomation
        fun <T> fixtureWrite(block: () -> T): T {
            automation.adoptShellPermissionIdentity(Manifest.permission.WRITE_CONTACTS)
            return try { block() } finally { automation.dropShellPermissionIdentity() }
        }

        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val email = "po-people-$token@example.invalid"
        val phoneNumber = "139" + (10000000 + (Math.abs(token.hashCode()) % 90000000)).toString().takeLast(8)
        val resolver = context.contentResolver
        var rawContactId: Long? = null
        var deleted = false

        try {
            val rawUri = fixtureWrite { resolver.insert(
                ContactsContract.RawContacts.CONTENT_URI,
                ContentValues().apply {
                    put(ContactsContract.RawContacts.ACCOUNT_NAME, null as String?)
                    put(ContactsContract.RawContacts.ACCOUNT_TYPE, null as String?)
                },
            ) }
            assertNotNull("无法创建隔离测试 RawContact", rawUri)
            val rawId = ContentUris.parseId(rawUri!!)
            assertTrue("RawContact ID 无效：$rawId", rawId > 0L)
            rawContactId = rawId

            fun insertData(block: ContentValues.() -> Unit) {
                val values = ContentValues().apply {
                    put(ContactsContract.Data.RAW_CONTACT_ID, rawId)
                    block()
                }
                val uri = fixtureWrite { resolver.insert(ContactsContract.Data.CONTENT_URI, values) }
                assertNotNull("写入测试联系人明细失败", uri)
                assertTrue("测试联系人明细 URI 无效：$uri", ContentUris.parseId(uri!!) > 0L)
            }

            insertData {
                put(ContactsContract.Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                put(StructuredName.GIVEN_NAME, "People$token")
                put(StructuredName.FAMILY_NAME, "DeviceTest")
            }
            insertData {
                put(ContactsContract.Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                put(Phone.NUMBER, phoneNumber)
                put(Phone.TYPE, Phone.TYPE_MOBILE)
            }
            insertData {
                put(ContactsContract.Data.MIMETYPE, Email.CONTENT_ITEM_TYPE)
                put(Email.ADDRESS, email)
                put(Email.TYPE, Email.TYPE_WORK)
            }

            val actions = PeopleActions(context)
            var page: Map<String, Any?>? = null
            for (attempt in 0 until 30) {
                val candidate = actions.call(
                    "contacts",
                    mapOf("action" to "find_by_email", "email" to email),
                )
                val items = candidate["items"] as List<*>
                if (items.isNotEmpty()) {
                    page = candidate
                    break
                }
                if (attempt < 29) Thread.sleep(100)
            }
            assertNotNull("按邮箱未查到刚写入的测试联系人：$email", page)

            val items = (page!!["items"] as List<*>).also {
                assertEquals("唯一测试邮箱应只匹配一个联系人", 1, it.size)
            }
            val contact = items[0] as Map<*, *>
            assertEquals("resource", contact.keys.first())
            val resource = contact["resource"] as Map<*, *>
            assertEquals("contact", resource["kind"])
            val emails = contact["emails"] as List<*>
            assertTrue(
                "返回对象应包含写入邮箱",
                emails.any { (it as Map<*, *>)["address"] == email },
            )
            val phones = contact["phones"] as List<*>
            assertTrue(
                "CH07 要求电话列表包含写入号码 $phoneNumber，实际 $phones",
                phones.any { (it as Map<*, *>)["number"] == phoneNumber },
            )
            val displayName = contact["display_name"] as? String
            assertNotNull("返回对象应包含 display_name", displayName)
            assertTrue("display_name 应包含隔离标记 $token，实际 $displayName", displayName!!.contains(token))
        } finally {
            if (rawContactId != null && !deleted) {
                val id = rawContactId
                try {
                    val removed = fixtureWrite { resolver.delete(
                        ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, id),
                        null,
                        null,
                    ) }
                    deleted = removed > 0
                } catch (_: Exception) {
                    // finally 中继续尝试按邮箱清理，避免遗留测试联系人。
                }
                if (!deleted) {
                    try {
                        val emailRows = resolver.query(
                            ContactsContract.Data.CONTENT_URI,
                            arrayOf(ContactsContract.Data.RAW_CONTACT_ID),
                            "${ContactsContract.Data.MIMETYPE} = ? AND ${Email.ADDRESS} = ?",
                            arrayOf(Email.CONTENT_ITEM_TYPE, email),
                            null,
                        )?.use { cursor ->
                            val ids = ArrayList<Long>()
                            while (cursor.moveToNext()) ids += cursor.getLong(0)
                            ids
                        }.orEmpty()
                        for (fallbackId in emailRows.distinct()) {
                            resolver.delete(
                                ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, fallbackId),
                                null,
                                null,
                            )
                        }
                        deleted = true
                    } catch (_: Exception) {
                    }
                }
            }
        }

        rawContactId?.let { id ->
            val remaining = resolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID),
                "${ContactsContract.RawContacts._ID} = ?",
                arrayOf(id.toString()),
                null,
            )?.use { it.count } ?: 0
            assertEquals("隔离测试联系人清理后仍存在 RawContact", 0, remaining)
        }
    }

    private fun permissionLabel(state: Int): String = when (state) {
        PackageManager.PERMISSION_GRANTED -> "已授予"
        PackageManager.PERMISSION_DENIED -> "未授予"
        else -> "未知($state)"
    }
}
