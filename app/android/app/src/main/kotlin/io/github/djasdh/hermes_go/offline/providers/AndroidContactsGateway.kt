package io.github.djasdh.hermes_go.offline.providers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import java.io.InputStream

/**
 * 真实 Android 联系人提供程序适配器：通过 ContentResolver 读取 ContactsContract，
 * 头像使用系统 openContactPhotoInputStream 打开。不缓存查询结果或联系人。
 */
class AndroidContactsGateway(context: Context) : ContactsContentGateway {
    private val appContext = context.applicationContext ?: context
    private val resolver = appContext.contentResolver

    override fun hasPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    override fun queryContacts(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): ContactsRowCursor? = resolver.query(
        ContactsContract.Contacts.CONTENT_URI,
        projection.toTypedArray(),
        selection,
        args?.toTypedArray(),
        sort,
    )?.let(::AndroidContactsRowCursor)

    override fun queryData(
        projection: List<String>,
        selection: String?,
        args: List<String>?,
        sort: String?,
    ): ContactsRowCursor? = resolver.query(
        ContactsContract.Data.CONTENT_URI,
        projection.toTypedArray(),
        selection,
        args?.toTypedArray(),
        sort,
    )?.let(::AndroidContactsRowCursor)

    override fun queryPhoneMatches(
        phone: String,
        projection: List<String>,
    ): ContactsRowCursor? {
        val uri = Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(phone))
        return resolver.query(
            uri,
            projection.toTypedArray(),
            null,
            null,
            null,
        )?.let(::AndroidContactsRowCursor)
    }

    override fun lookupContact(
        lookupKey: String,
        projection: List<String>,
    ): ContactsRowCursor? {
        val uri = lookupUri(lookupKey)
        return resolver.query(
            uri,
            projection.toTypedArray(),
            null,
            null,
            null,
        )?.let(::AndroidContactsRowCursor)
    }

    override fun openPhoto(lookupKey: String): InputStream? =
        ContactsContract.Contacts.openContactPhotoInputStream(resolver, lookupUri(lookupKey), true)

    private fun lookupUri(lookupKey: String): Uri =
        Uri.withAppendedPath(
            ContactsContract.Contacts.CONTENT_LOOKUP_URI,
            Uri.encode(lookupKey),
        )
}

/** 将 Android Cursor 包装为模块内部的行游标；关闭由调用方负责。 */
private class AndroidContactsRowCursor(private val cursor: Cursor) : ContactsRowCursor {
    override fun moveToNext(): Boolean = cursor.moveToNext()

    override fun isNull(column: String): Boolean = cursor.isNull(index(column))

    override fun getString(column: String): String? =
        if (cursor.isNull(index(column))) null else cursor.getString(index(column))

    override fun getLong(column: String): Long = cursor.getLong(index(column))

    override fun getInt(column: String): Int = cursor.getInt(index(column))

    override fun close() = cursor.close()

    private fun index(column: String): Int = cursor.getColumnIndexOrThrow(column)
}
