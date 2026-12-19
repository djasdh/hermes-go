package io.github.djasdh.hermes_go.offline.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import io.github.djasdh.hermes_go.offline.actions.MediaStaleException

/** 独立音频来源的一页快照；items 中的字段与 SearchActions 的来源条目契约一致。 */
data class StandaloneAudioPage(
    val items: List<Map<String, Any?>>,
    val nextCursor: String?,
)

/** 独立音频来源的生产适配接口；与图片/视频媒体库和旧 Python media.list 隔离。 */
interface StandaloneAudioSourceAdapter {
    fun audioGranted(sdkInt: Int, hasPermission: (String) -> Boolean): Boolean
    fun listPage(cursor: String?, limit: Int): StandaloneAudioPage
    fun resolve(ref: String, version: String?): Map<String, Any?>
}

/** 独立音频条目的内部当前元数据；URI 仅在模块内部用于切片与回查，不对外暴露。 */
data class StandaloneAudioRecord(
    val ref: String,
    val volume: String,
    val numericId: Long,
    val uri: String,
    val displayName: String?,
    val mimeType: String?,
    val durationMs: Long?,
    val sizeBytes: Long?,
    val addedAt: Long?,
    val modifiedAt: Long?,
    val version: String?,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "kind" to "audio",
        "ref" to ref,
        "version" to version,
        "display_name" to displayName,
        "mime_type" to mimeType,
        "duration_ms" to durationMs,
        "size_bytes" to sizeBytes,
        "added_at" to addedAt,
        "modified_at" to modifiedAt,
    )
}

internal interface StandaloneAudioStore {
    val sdkInt: Int
    fun hasPermission(permission: String): Boolean
    fun queryPage(volumeIndex: Int, lastId: Long, limit: Int): List<StandaloneAudioRecord>
    fun volumeCount(): Int
    fun queryRecord(ref: String): StandaloneAudioRecord?
}

/**
 * MediaStore.Audio 独立音频生产实现。
 *
 * 权限独立使用 [MediaAccessRules.audioGranted]（Android 13+ 为 READ_MEDIA_AUDIO，
 * Android 12 及以下为 READ_EXTERNAL_STORAGE）；每次分页/回查都重新检查权限并查询
 * 当前 MediaStore，不缓存列表、条目或跨调用状态。支持多存储卷的按 `_id` 稳定分页。
 */
class MediaStoreAudioSourceAdapter internal constructor(
    private val store: StandaloneAudioStore,
) : StandaloneAudioSourceAdapter {
    constructor(context: Context) : this(AndroidStandaloneAudioStore(context.applicationContext ?: context))

    override fun audioGranted(sdkInt: Int, hasPermission: (String) -> Boolean): Boolean =
        MediaAccessRules.audioGranted(sdkInt, hasPermission)

    override fun listPage(cursor: String?, limit: Int): StandaloneAudioPage {
        require(limit > 0) { "limit 必须大于 0" }
        ensureGranted()
        val parsed = parseCursor(cursor)
        var volumeIndex = parsed.first
        var lastId = parsed.second
        val volumes = store.volumeCount().coerceAtLeast(0)
        while (volumeIndex < volumes) {
            val rows = store.queryPage(volumeIndex, lastId, limit + 1)
            if (rows.isEmpty()) {
                volumeIndex += 1
                lastId = 0L
                continue
            }
            val hasMoreInVolume = rows.size > limit
            val page = if (hasMoreInVolume) rows.subList(0, limit) else rows
            val next = when {
                hasMoreInVolume -> encodeCursor(volumeIndex, page.last().numericId)
                volumeIndex + 1 < volumes -> encodeCursor(volumeIndex + 1, 0L)
                else -> null
            }
            return StandaloneAudioPage(page.map { it.toMap() }, next)
        }
        return StandaloneAudioPage(emptyList(), null)
    }

    override fun resolve(ref: String, version: String?): Map<String, Any?> {
        ensureGranted()
        val record = store.queryRecord(ref)
            ?: throw MediaNotFoundException("独立音频不存在：$ref")
        if (version != null && record.version != version) {
            throw MediaStaleException("独立音频版本已变化：$ref")
        }
        return record.toMap()
    }

    /** 供 MediaActions 回查/切片使用的当前记录；按需校验版本与权限。 */
    internal fun requireRecord(ref: String, expectedVersion: String? = null): StandaloneAudioRecord {
        ensureGranted()
        val record = store.queryRecord(ref)
            ?: throw MediaNotFoundException("独立音频不存在：$ref")
        if (expectedVersion != null && record.version != expectedVersion) {
            throw MediaStaleException("独立音频版本已变化：$ref")
        }
        return record
    }

    private fun ensureGranted() {
        val granted = try {
            audioGranted(store.sdkInt, store::hasPermission)
        } catch (_: SecurityException) {
            false
        }
        if (!granted) throw MediaPermissionDeniedException("没有读取独立音频的权限")
    }

    private fun parseCursor(cursor: String?): Pair<Int, Long> {
        if (cursor == null) return 0 to 0L
        require(cursor.startsWith(CURSOR_PREFIX)) { "无效的独立音频游标" }
        val raw = cursor.removePrefix(CURSOR_PREFIX).split(':')
        require(raw.size == 2) { "无效的独立音频游标" }
        val volumeIndex = raw[0].toIntOrNull()?.takeIf { it >= 0 }
            ?: throw MediaInvalidArgumentException("无效的独立音频游标")
        val lastId = raw[1].toLongOrNull()?.takeIf { it >= 0L }
            ?: throw MediaInvalidArgumentException("无效的独立音频游标")
        return volumeIndex to lastId
    }

    private fun encodeCursor(volumeIndex: Int, lastId: Long): String =
        "$CURSOR_PREFIX$volumeIndex:$lastId"

    companion object {
        private const val CURSOR_PREFIX = "sa1:"

        /** 供后台调度组在不创建适配器时校验音频独立权限。 */
        @JvmStatic
        fun isAudioGranted(sdkInt: Int, hasPermission: (String) -> Boolean): Boolean =
            MediaAccessRules.audioGranted(sdkInt, hasPermission)
    }
}

private class AndroidStandaloneAudioStore(private val context: Context) : StandaloneAudioStore {
    override val sdkInt: Int = Build.VERSION.SDK_INT

    override fun hasPermission(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun volumeCount(): Int = volumes().size

    override fun queryPage(volumeIndex: Int, lastId: Long, limit: Int): List<StandaloneAudioRecord> {
        val volumes = volumes()
        if (volumeIndex !in volumes.indices) return emptyList()
        val volume = volumes[volumeIndex]
        val selection = if (Build.VERSION.SDK_INT >= 30) {
            "$COL_IS_TRASHED = 0 AND $COL_ID > ?"
        } else {
            "$COL_ID > ?"
        }
        return query(
            uri = collectionUri(volume),
            projection = PROJECTION,
            selection = selection,
            selectionArgs = arrayOf(lastId.toString()),
            sortOrder = "$COL_ID ASC",
            limit = limit,
        ) { cursor ->
            val result = ArrayList<StandaloneAudioRecord>()
            while (cursor.moveToNext()) {
                result += readRecord(cursor, volume)
            }
            result
        }
    }

    override fun queryRecord(ref: String): StandaloneAudioRecord? {
        val parsed = parseRef(ref) ?: return null
        val selection = if (Build.VERSION.SDK_INT >= 30) "$COL_IS_TRASHED = 0" else null
        return query(
            uri = ContentUris.withAppendedId(collectionUri(parsed.first), parsed.second),
            projection = PROJECTION,
            selection = selection,
            selectionArgs = null,
            sortOrder = null,
            limit = null,
        ) { cursor ->
            if (!cursor.moveToFirst()) null else readRecord(cursor, parsed.first)
        }
    }

    private fun volumes(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val names = MediaStore.getExternalVolumeNames(context)
            if (names.isEmpty()) listOf("external_primary") else names.sorted()
        } else {
            listOf("external")
        }

    private fun collectionUri(volume: String): Uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(volume)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

    private fun readRecord(cursor: Cursor, volume: String): StandaloneAudioRecord {
        val numericId = cursor.longOrNull(COL_ID)
            ?: throw MediaUnavailableException("音频条目缺少 _id")
        val modifiedSeconds = cursor.longOrNull(COL_DATE_MODIFIED)
        val addedSeconds = cursor.longOrNull(COL_DATE_ADDED)
        val rawSize = cursor.longOrNull(COL_SIZE)
        val sizeBytes = rawSize?.takeIf { it >= 0L }
        val durationMs = cursor.longOrNull(COL_DURATION)?.takeIf { it >= 0L }
        val displayName = cursor.stringOrNull(COL_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
            ?: cursor.stringOrNull(COL_TITLE)?.takeIf { it.isNotBlank() }
        val modifiedAt = modifiedSeconds?.takeIf { it > 0L }?.let { it * 1000L }
        val addedAt = addedSeconds?.takeIf { it > 0L }?.let { it * 1000L }
        return StandaloneAudioRecord(
            ref = "audio:$volume:$numericId",
            volume = volume,
            numericId = numericId,
            uri = ContentUris.withAppendedId(collectionUri(volume), numericId).toString(),
            displayName = displayName,
            mimeType = cursor.stringOrNull(COL_MIME_TYPE),
            durationMs = durationMs,
            sizeBytes = sizeBytes,
            addedAt = addedAt,
            modifiedAt = modifiedAt,
            version = mediaStoreVersion(modifiedSeconds, rawSize),
        )
    }

    private fun parseRef(ref: String): Pair<String, Long>? {
        if (!ref.startsWith("audio:")) return null
        val rest = ref.removePrefix("audio:")
        val separator = rest.lastIndexOf(':')
        if (separator <= 0 || separator == rest.lastIndex) return null
        val volume = rest.substring(0, separator)
        if (volume.isBlank() || volume.contains(':')) return null
        val numericId = rest.substring(separator + 1).toLongOrNull()?.takeIf { it > 0L } ?: return null
        return volume to numericId
    }

    private fun <T> query(
        uri: Uri,
        projection: Array<String>,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        limit: Int?,
        block: (Cursor) -> T,
    ): T {
        val cursor: Cursor? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val extras = Bundle()
                if (selection != null) extras.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                if (selectionArgs != null) {
                    extras.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                }
                if (sortOrder != null) extras.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                if (limit != null) extras.putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                context.contentResolver.query(uri, projection, extras, null)
            } else {
                val legacySort = when {
                    limit == null -> sortOrder
                    sortOrder == null -> "LIMIT $limit"
                    else -> "$sortOrder LIMIT $limit"
                }
                context.contentResolver.query(uri, projection, selection, selectionArgs, legacySort)
            }
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有读取独立音频的权限")
        } catch (e: IllegalArgumentException) {
            throw MediaInvalidArgumentException("独立音频查询参数无效：${e.message}")
        } catch (e: Exception) {
            throw MediaUnavailableException("独立音频查询失败", e)
        }
        if (cursor == null) throw MediaUnavailableException("独立音频查询没有返回结果集")
        return try {
            cursor.use(block)
        } catch (e: MediaException) {
            throw e
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有读取独立音频的权限")
        } catch (e: Exception) {
            throw MediaUnavailableException("读取独立音频结果失败", e)
        }
    }

    private companion object {
        const val COL_ID = "_id"
        const val COL_DISPLAY_NAME = "_display_name"
        const val COL_TITLE = "title"
        const val COL_MIME_TYPE = "mime_type"
        const val COL_DURATION = "duration"
        const val COL_SIZE = "_size"
        const val COL_DATE_MODIFIED = "date_modified"
        const val COL_DATE_ADDED = "date_added"
        const val COL_IS_TRASHED = "is_trashed"
        val PROJECTION = arrayOf(
            COL_ID,
            COL_DISPLAY_NAME,
            COL_TITLE,
            COL_MIME_TYPE,
            COL_DURATION,
            COL_SIZE,
            COL_DATE_MODIFIED,
            COL_DATE_ADDED,
        )
    }
}

private fun Cursor.longOrNull(column: String): Long? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getLong(index) else null
}

private fun Cursor.stringOrNull(column: String): String? {
    val index = getColumnIndex(column)
    return if (index >= 0 && !isNull(index)) getString(index) else null
}
