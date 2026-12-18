package io.github.djasdh.hermes_go.offline.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 创建面向真实 Android 数据源的 M10 校验器。
 *
 * 图片/视频/音频/文档读取 ContentResolver 与 MediaStore，日历与联系人查系统提供程序，
 * 本地文件检查文件系统，通知历史通过 externalLookup 显式传入查找函数。所有调用均无状态。
 */
fun androidResourceValidator(
    context: Context,
    externalLookup: ResourceLookup? = null,
    clock: () -> Long = { System.currentTimeMillis() },
): ResourceValidator {
    val appContext = context.applicationContext
    return ResourceValidator(
        prober = AndroidResourceProber(appContext),
        permissions = AndroidResourcePermissions(appContext),
        externalLookup = externalLookup,
        clock = clock,
    )
}

/** 按照 Android 运行时权限与通知监听授权判断来源是否可访问。 */
class AndroidResourcePermissions(context: Context) : ResourcePermissionChecker {
    private val appContext: Context = context.applicationContext

    override fun isGranted(input: ResourceInput): Boolean {
        val sdkInt = Build.VERSION.SDK_INT
        val hasPermission: (String) -> Boolean = { permission ->
            appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        return when (input.sourceType) {
            ResourceSourceTypes.IMAGE ->
                MediaAccessRules.resolve(sdkInt, hasPermission, MediaKind.IMAGE) != MediaAccess.DENIED
            ResourceSourceTypes.VIDEO ->
                MediaAccessRules.resolve(sdkInt, hasPermission, MediaKind.VIDEO) != MediaAccess.DENIED
            ResourceSourceTypes.AUDIO -> MediaAccessRules.audioGranted(sdkInt, hasPermission)
            ResourceSourceTypes.CALENDAR -> hasPermission(Manifest.permission.READ_CALENDAR)
            ResourceSourceTypes.CONTACT -> hasPermission(Manifest.permission.READ_CONTACTS)
            ResourceSourceTypes.NOTIFICATION -> notificationListenerGranted()
            ResourceSourceTypes.LOCAL_FILE,
            ResourceSourceTypes.DOCUMENT -> true
            else -> false
        }
    }

    private fun notificationListenerGranted(): Boolean {
        val enabled = Settings.Secure.getString(appContext.contentResolver, "enabled_notification_listeners")
            ?: return false
        val packageName = appContext.packageName
        return enabled.split(':').any { component -> component.trim().startsWith("$packageName/") }
    }
}

/** 使用真实 Android 接口探测资源当前状态；不保存查询结果或游标。 */
class AndroidResourceProber(context: Context) : ResourceProber {
    private val appContext: Context = context.applicationContext

    override fun probe(input: ResourceInput): ResourceObservation = when (input.sourceType) {
        ResourceSourceTypes.IMAGE,
        ResourceSourceTypes.VIDEO,
        ResourceSourceTypes.AUDIO -> probeMedia(input)
        ResourceSourceTypes.CALENDAR -> probeCalendar(input)
        ResourceSourceTypes.CONTACT -> probeContact(input)
        ResourceSourceTypes.DOCUMENT -> probeDocument(input)
        ResourceSourceTypes.LOCAL_FILE -> probeLocalFile(input)
        ResourceSourceTypes.NOTIFICATION -> ResourceObservation(ResourceObservationState.UNKNOWN, readable = false)
        else -> ResourceObservation(ResourceObservationState.UNKNOWN, readable = false)
    }

    private fun probeMedia(input: ResourceInput): ResourceObservation {
        val rawUri = input.uri?.takeIf { it.isNotBlank() } ?: return invalidUri()
        val uri = try {
            Uri.parse(rawUri)
        } catch (_: Exception) {
            return invalidUri()
        }
        when (uri.scheme?.lowercase()) {
            "file" -> return uri.path?.let { probeFilePath(it) } ?: invalidUri()
            "content" -> Unit
            else -> return invalidUri()
        }

        val metadata = try {
            readContentObservation(uri)
        } catch (_: SecurityException) {
            return permissionDenied()
        } catch (_: IllegalArgumentException) {
            return invalidUri()
        } catch (_: Exception) {
            return unavailable()
        }
        if (metadata.state != ResourceObservationState.PRESENT) return metadata
        return openCheck(uri, metadata)
    }

    private fun readContentObservation(uri: Uri): ResourceObservation {
        val cursor: Cursor = appContext.contentResolver.query(uri, null, null, null, null)
            ?: return unavailable()
        return try {
            cursor.use { value ->
                if (!value.moveToFirst()) return@use notFound()
                val trashed = value.intOrNull("is_trashed")
                if (trashed != null && trashed != 0) {
                    return@use ResourceObservation(ResourceObservationState.TRASHED, readable = false)
                }
                val isMediaStore = uri.authority == "media"
                val modifiedRaw = if (isMediaStore) {
                    value.longOrNull("date_modified")
                } else {
                    value.longOrNull("last_modified") ?: value.longOrNull("date_modified")
                }
                val modifiedAt = modifiedRaw?.takeIf { it > 0L }?.let { if (isMediaStore) it * 1000L else it }
                val rawSizeBytes = value.longOrNull("_size") ?: value.longOrNull("size")
                val sizeBytes = rawSizeBytes?.takeIf { it >= 0L }
                val durationMs = value.longOrNull("duration")?.takeIf { it >= 0L }
                val version = if (isMediaStore) {
                    mediaStoreVersion(modifiedRaw, rawSizeBytes)
                } else {
                    mediaVersion(modifiedAt, sizeBytes)
                }
                ResourceObservation(
                    state = ResourceObservationState.PRESENT,
                    modifiedAt = modifiedAt,
                    sizeBytes = sizeBytes,
                    version = version,
                    durationMs = durationMs,
                    readable = false,
                )
            }
        } catch (_: SecurityException) {
            permissionDenied()
        } catch (_: IllegalArgumentException) {
            invalidUri()
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun probeCalendar(input: ResourceInput): ResourceObservation {
        val uri = if (input.uri != null) {
            val parsed = try {
                Uri.parse(input.uri)
            } catch (_: Exception) {
                return invalidUri()
            }
            if (parsed.scheme != "content") return invalidUri()
            parsed
        } else {
            val eventId = input.sourceId.toLongOrNull() ?: return invalidUri()
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        }
        val projection = arrayOf("_id", "deleted")
        return queryObservation(uri, projection) { cursor ->
            if (!cursor.moveToFirst()) return@queryObservation notFound()
            val deleted = cursor.longOrNull("deleted")?.let { it != 0L } ?: false
            if (deleted) {
                ResourceObservation(ResourceObservationState.DELETED, readable = false)
            } else {
                ResourceObservation(ResourceObservationState.PRESENT, readable = true)
            }
        }
    }

    private fun probeContact(input: ResourceInput): ResourceObservation {
        val resolver = appContext.contentResolver
        val directUri: Uri?
        val lookupUri: Uri?
        val fallbackContactId: Long?

        val rawUri = input.uri
        if (rawUri != null) {
            val parsed = try {
                Uri.parse(rawUri)
            } catch (_: Exception) {
                return invalidUri()
            }
            if (parsed.scheme != "content") return invalidUri()
            directUri = parsed
            if (isContactLookupUri(parsed)) {
                lookupUri = parsed
                fallbackContactId = contactIdFromLookupUri(parsed)
            } else {
                lookupUri = try {
                    ContactsContract.Contacts.getLookupUri(resolver, parsed)
                } catch (_: SecurityException) {
                    return permissionDenied()
                } catch (_: Exception) {
                    null
                }
                fallbackContactId = null
            }
        } else {
            val sourceId = input.sourceId.trim()
            if (sourceId.isBlank()) return invalidUri()
            directUri = null
            lookupUri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_LOOKUP_URI, sourceId)
            fallbackContactId = sourceId.toLongOrNull()?.takeIf { it > 0L }
        }

        val queries = ArrayList<Uri>()
        if (lookupUri != null) {
            val resolved = try {
                ContactsContract.Contacts.lookupContact(resolver, lookupUri)
            } catch (_: SecurityException) {
                return permissionDenied()
            } catch (_: Exception) {
                null
            }
            if (resolved != null) queries += resolved
            // 联系人合并后旧 lookup key 可能失效：lookup URI 带联系人 ID 时按 ID 回查当前联系人。
            fallbackContactId?.let { contactId ->
                queries += ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
            }
            if (resolved == null) queries += lookupUri
        }
        directUri?.let { uri ->
            if (queries.none { it == uri }) queries += uri
        }
        if (queries.isEmpty()) return notFound()

        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.LOOKUP_KEY,
            ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
        )
        for (uri in queries) {
            val result = queryObservation(uri, projection) { cursor ->
                if (!cursor.moveToFirst()) return@queryObservation notFound()
                val updatedAt = cursor.longOrNull(ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP)
                val contactId = cursor.longOrNull(ContactsContract.Contacts._ID)
                val lookupKey = cursor.stringOrNull(ContactsContract.Contacts.LOOKUP_KEY)
                ResourceObservation(
                    state = ResourceObservationState.PRESENT,
                    modifiedAt = updatedAt,
                    version = contactVersion(updatedAt, contactId, lookupKey),
                    readable = true,
                )
            }
            if (result.state == ResourceObservationState.PRESENT) return result
            if (result.state != ResourceObservationState.NOT_FOUND) return result
        }
        return notFound()
    }

    private fun isContactLookupUri(uri: Uri): Boolean {
        val segments = uri.pathSegments
        return segments.size >= 3 && segments[0] == "contacts" && segments[1] == "lookup"
    }

    private fun contactIdFromLookupUri(uri: Uri): Long? {
        val segments = uri.pathSegments
        if (!isContactLookupUri(uri) || segments.size < 4) return null
        return segments[3].toLongOrNull()?.takeIf { it > 0L }
    }

    /** 联系人版本包含更新时间、聚合联系人 ID 与 lookup key，合并后 key 变化也能被检测为 CHANGED。 */
    private fun contactVersion(updatedAt: Long?, contactId: Long?, lookupKey: String?): String? {
        if (updatedAt == null && contactId == null && lookupKey == null) return null
        return "${updatedAt ?: "null"}:${contactId ?: "null"}:${lookupKey ?: "null"}"
    }

    private fun probeDocument(input: ResourceInput): ResourceObservation {
        val rawUri = input.uri?.takeIf { it.isNotBlank() } ?: return invalidUri()
        val uri = try {
            Uri.parse(rawUri)
        } catch (_: Exception) {
            return invalidUri()
        }
        if (uri.scheme != "content") return invalidUri()
        val isDocument = try {
            DocumentsContract.isDocumentUri(appContext, uri)
        } catch (_: Exception) {
            false
        }
        if (!isDocument) return invalidUri()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val metadata = queryObservation(uri, projection) { cursor ->
            if (!cursor.moveToFirst()) return@queryObservation notFound()
            val trashed = cursor.intOrNull("is_trashed")
            if (trashed != null && trashed != 0) {
                return@queryObservation ResourceObservation(ResourceObservationState.TRASHED, readable = false)
            }
            val sizeBytes = cursor.longOrNull(DocumentsContract.Document.COLUMN_SIZE)
                ?.takeIf { it >= 0L }
            val modifiedAt = cursor.longOrNull(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                ?.takeIf { it > 0L }
            ResourceObservation(
                state = ResourceObservationState.PRESENT,
                modifiedAt = modifiedAt,
                sizeBytes = sizeBytes,
                version = mediaVersion(modifiedAt, sizeBytes),
                readable = false,
            )
        }
        if (metadata.state != ResourceObservationState.PRESENT) return metadata
        return openCheck(uri, metadata)
    }

    private fun probeLocalFile(input: ResourceInput): ResourceObservation {
        val path = resolveLocalPath(input) ?: return invalidUri()
        return probeFilePath(path)
    }

    private fun resolveLocalPath(input: ResourceInput): String? {
        val raw = input.uri
        if (raw != null) {
            if (raw.startsWith("/")) return raw
            val uri = try {
                Uri.parse(raw)
            } catch (_: Exception) {
                return null
            }
            return if (uri.scheme == "file") uri.path else null
        }
        return input.sourceId.takeIf { it.startsWith("/") }
    }

    private fun probeFilePath(path: String): ResourceObservation {
        val file = File(path)
        if (!file.exists()) {
            return ResourceObservation(ResourceObservationState.DELETED, readable = false)
        }
        if (!file.isFile) return invalidUri()
        if (!file.canRead()) {
            return ResourceObservation(ResourceObservationState.PERMISSION_DENIED, readable = false)
        }
        val modifiedAt = file.lastModified().takeIf { it > 0L }
        val sizeBytes = file.length()
        return ResourceObservation(
            state = ResourceObservationState.PRESENT,
            modifiedAt = modifiedAt,
            sizeBytes = sizeBytes,
            version = mediaVersion(modifiedAt, sizeBytes),
            readable = true,
        )
    }

    private fun openCheck(uri: Uri, metadata: ResourceObservation): ResourceObservation {
        return try {
            val stream = appContext.contentResolver.openInputStream(uri) ?: return unavailable()
            stream.close()
            metadata.copy(readable = true)
        } catch (_: SecurityException) {
            permissionDenied()
        } catch (_: FileNotFoundException) {
            notFound()
        } catch (_: IOException) {
            unavailable()
        } catch (_: IllegalArgumentException) {
            invalidUri()
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun queryObservation(
        uri: Uri,
        projection: Array<String>?,
        selection: String? = null,
        selectionArgs: Array<String>? = null,
        onCursor: (Cursor) -> ResourceObservation,
    ): ResourceObservation {
        val cursor: Cursor? = try {
            appContext.contentResolver.query(uri, projection, selection, selectionArgs, null)
        } catch (_: SecurityException) {
            return permissionDenied()
        } catch (_: IllegalArgumentException) {
            return invalidUri()
        } catch (_: Exception) {
            return unavailable()
        }
        if (cursor == null) return unavailable()
        return try {
            cursor.use(onCursor)
        } catch (_: SecurityException) {
            permissionDenied()
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun permissionDenied(): ResourceObservation =
        ResourceObservation(ResourceObservationState.PERMISSION_DENIED, readable = false)

    private fun notFound(): ResourceObservation =
        ResourceObservation(ResourceObservationState.NOT_FOUND, readable = false)

    private fun invalidUri(): ResourceObservation =
        ResourceObservation(ResourceObservationState.INVALID_URI, readable = false)

    private fun unavailable(): ResourceObservation =
        ResourceObservation(ResourceObservationState.UNAVAILABLE, readable = false, retryable = true)
}

private fun Cursor.longOrNull(column: String): Long? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getLong(index) else null
}

private fun Cursor.intOrNull(column: String): Int? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getInt(index) else null
}

private fun Cursor.stringOrNull(column: String): String? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getString(index) else null
}
