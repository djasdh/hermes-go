package io.github.djasdh.hermes_go.offline.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

// MediaStore 列名使用字符串常量，兼容 API 26+；常量值与 MediaStore.MediaColumns 一致。
private const val COL_ID = "_id"
private const val COL_DISPLAY_NAME = "_display_name"
private const val COL_MIME_TYPE = "mime_type"
private const val COL_WIDTH = "width"
private const val COL_HEIGHT = "height"
private const val COL_ORIENTATION = "orientation"
private const val COL_SIZE = "_size"
private const val COL_DURATION = "duration"
private const val COL_DATE_TAKEN = "datetaken"
private const val COL_DATE_ADDED = "date_added"
private const val COL_DATE_MODIFIED = "date_modified"
private const val COL_BUCKET_ID = "bucket_id"
private const val COL_BUCKET_DISPLAY_NAME = "bucket_display_name"
private const val COL_IS_TRASHED = "is_trashed"

/**
 * 相册访问：基于系统 MediaStore 与 ContentResolver 的无状态封装。
 *
 * 每次调用都重新检查权限、查询系统数据并映射结果，不缓存游标、媒体条目或缩略图；
 * 返回的 InputStream 由调用方关闭。不依赖任何内存结果库。
 */
class MediaLibrary(context: Context) {
    private val appContext: Context = context.applicationContext

    /** 分别报告图片与视频的完整、部分或拒绝访问状态。 */
    fun getAccessStatus(): MediaAccessStatus {
        val sdkInt = Build.VERSION.SDK_INT
        val hasPermission: (String) -> Boolean = { permission ->
            appContext.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        return MediaAccessStatus(
            images = MediaAccessRules.resolve(sdkInt, hasPermission, MediaKind.IMAGE),
            videos = MediaAccessRules.resolve(sdkInt, hasPermission, MediaKind.VIDEO),
        )
    }

    /** 列出当前授权范围内可读取的相册，并聚合图片/视频计数与封面。 */
    fun listAlbums(): List<Album> {
        val access = getAccessStatus()
        val types = MediaItemType.ALL.filter { accessLevel(it, access) != MediaAccess.DENIED }
        if (types.isEmpty()) throw MediaPermissionDeniedException("没有相册读取权限")

        val volumes = currentVolumes()
        val trashedSelection = if (Build.VERSION.SDK_INT >= 30) "$COL_IS_TRASHED = 0" else null
        val projection = arrayOf(COL_ID, COL_BUCKET_ID, COL_BUCKET_DISPLAY_NAME, COL_DATE_MODIFIED)
        val rows = ArrayList<AlbumRow>()
        for (type in types) {
            for (volume in volumes) {
                val typeRows = queryWithCursor(
                    uri = collectionUri(type, volume),
                    projection = projection,
                    selection = trashedSelection,
                    selectionArgs = null,
                    sortOrder = null,
                ) { cursor ->
                    val result = ArrayList<AlbumRow>()
                    while (cursor.moveToNext()) {
                        val numericId = cursor.longOrNull(COL_ID) ?: continue
                        val itemId = cursor.stringOrNull(COL_ID) ?: continue
                        val bucketId = cursor.stringOrNull(COL_BUCKET_ID)?.takeIf { it.isNotBlank() } ?: continue
                        val bucketName = cursor.stringOrNull(COL_BUCKET_DISPLAY_NAME)
                        val modifiedAt = cursor.longOrNull(COL_DATE_MODIFIED)
                            ?.takeIf { it > 0L }
                            ?.let { it * 1000L }
                        val uri = ContentUris.withAppendedId(collectionUri(type, volume), numericId).toString()
                        result += AlbumRow(
                            volume = volume,
                            bucketId = bucketId,
                            bucketName = bucketName,
                            type = type,
                            itemId = itemId,
                            uri = uri,
                            modifiedAt = modifiedAt,
                        )
                    }
                    result
                }
                rows += typeRows
            }
        }
        return AlbumAggregator.aggregate(rows)
    }

    /**
     * 按条件分页查询图片和视频。
     *
     * 显式指定 types 时任一类型无权限即报告 PERMISSION_DENIED；未指定 types 时只查询已授权类型，
     * 全部拒绝才报告权限错误。分页游标由本库签发，非法游标属于参数错误。
     */
    fun query(query: MediaQuery): MediaPage {
        val normalized = MediaQueryRules.normalize(query)
        if (normalized.types.isEmpty() || normalized.mimeTypes?.isEmpty() == true) {
            return MediaPage(emptyList(), null, false)
        }

        val access = getAccessStatus()
        val typesToQuery: List<String>
        if (query.types != null) {
            if (normalized.types.any { accessLevel(it, access) == MediaAccess.DENIED }) {
                throw MediaPermissionDeniedException("没有请求媒体类型的访问权限")
            }
            typesToQuery = normalized.types
        } else {
            typesToQuery = normalized.types.filter { accessLevel(it, access) != MediaAccess.DENIED }
            if (typesToQuery.isEmpty()) throw MediaPermissionDeniedException("没有相册读取权限")
        }

        val allVolumes = currentVolumes()
        val volumes = normalized.album?.let { album ->
            if (album.volume in allVolumes) listOf(album.volume) else emptyList()
        } ?: allVolumes
        if (volumes.isEmpty()) return MediaPage(emptyList(), null, false)

        val fetchLimit = (normalized.offset.toLong() + normalized.limit.toLong() + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val lists = ArrayList<List<MediaItem>>()
        for (type in typesToQuery) {
            for (volume in volumes) {
                val selection = buildSelection(normalized, volume)
                val sortOrder = buildSortOrder(normalized.sort, type)
                val items = queryWithCursor(
                    uri = collectionUri(type, volume),
                    projection = mediaProjection(type, Build.VERSION.SDK_INT),
                    selection = selection.sql,
                    selectionArgs = selection.args,
                    sortOrder = sortOrder,
                    limit = fetchLimit,
                ) { cursor -> readMediaItems(cursor, type, volume) }
                lists += items
            }
        }
        return MediaPaging.mergePage(lists, normalized.sort, normalized.offset, normalized.limit)
    }

    /** 按媒体 ID 获取单条元数据；不存在或已移入回收站时抛出 MediaNotFoundException。 */
    fun get(id: String): MediaItem {
        val parsed = MediaIds.parse(id)
        ensureAccess(parsed.type)
        val uri = itemUri(parsed)
        val selection = if (Build.VERSION.SDK_INT >= 30) "$COL_IS_TRASHED = 0" else null
        val item = queryWithCursor(
            uri = uri,
            projection = mediaProjection(parsed.type, Build.VERSION.SDK_INT),
            selection = selection,
            selectionArgs = null,
            sortOrder = null,
        ) { cursor ->
            if (cursor.moveToFirst()) readMediaItem(cursor, parsed.type, parsed.volume) else null
        }
        if (item != null) return item
        if (accessLevel(parsed.type, getAccessStatus()) != MediaAccess.FULL) {
            throw MediaPermissionDeniedException("当前授权范围无法确认该媒体是否存在")
        }
        throw MediaNotFoundException("媒体不存在：$id")
    }

    /** 打开媒体 ID 对应的原件流，调用方负责关闭。 */
    fun open(itemId: String): InputStream = open(get(itemId))

    /** 打开媒体原件流，调用方负责关闭；每次打开都会复核对应类型权限。 */
    fun open(item: MediaItem): InputStream {
        if (item.type !in MediaItemType.ALL) {
            throw MediaInvalidArgumentException("不支持的媒体类型：${item.type}")
        }
        ensureAccess(item.type)
        val uri = parseLocalUri(item.uri)
        return openUri(uri)
    }

    /**
     * 生成指定宽高的编码缩略图（JPEG/PNG）。
     * 缩略图解码或编码失败报告 MediaDecodeException，与权限不足、条目不存在区分。
     */
    fun getThumbnail(
        itemId: String,
        width: Int,
        height: Int,
        mimeType: String = MediaThumbnailRules.MIME_JPEG,
    ): MediaThumbnail {
        MediaThumbnailRules.validate(width, height, mimeType)
        val item = get(itemId)
        val uri = parseLocalUri(item.uri)
        val bitmap: Bitmap = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appContext.contentResolver.loadThumbnail(uri, Size(width, height), null)
            } else {
                loadLegacyThumbnail(item)
            }
        } catch (e: MediaException) {
            throw e
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有读取缩略图的权限")
        } catch (e: FileNotFoundException) {
            throw MediaNotFoundException("缩略图对应的媒体不存在")
        } catch (e: IOException) {
            throw MediaDecodeException("缩略图解码失败", e)
        } catch (e: IllegalArgumentException) {
            throw MediaInvalidArgumentException("缩略图 URI 无效")
        } catch (e: RuntimeException) {
            throw MediaUnavailableException("缩略图加载失败", e)
        } ?: throw MediaDecodeException("无法生成缩略图")

        val target: Bitmap = try {
            if (bitmap.width == width && bitmap.height == height) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, width, height, true).also { scaled ->
                    if (scaled !== bitmap) bitmap.recycle()
                }
            }
        } catch (e: Exception) {
            bitmap.recycle()
            throw MediaDecodeException("缩略图缩放失败", e)
        }

        try {
            val format = if (mimeType == MediaThumbnailRules.MIME_PNG) {
                Bitmap.CompressFormat.PNG
            } else {
                Bitmap.CompressFormat.JPEG
            }
            val output = ByteArrayOutputStream()
            if (!target.compress(format, 90, output)) {
                throw MediaDecodeException("缩略图编码失败")
            }
            return MediaThumbnail(output.toByteArray(), mimeType, width, height)
        } catch (e: MediaException) {
            throw e
        } catch (e: Exception) {
            throw MediaDecodeException("缩略图编码失败", e)
        } finally {
            target.recycle()
        }
    }

    private fun ensureAccess(type: String) {
        val access = getAccessStatus()
        if (accessLevel(type, access) == MediaAccess.DENIED) {
            throw MediaPermissionDeniedException("没有读取该媒体类型的权限")
        }
    }

    private fun accessLevel(type: String, status: MediaAccessStatus): String = when (type) {
        MediaItemType.IMAGE -> status.images
        MediaItemType.VIDEO -> status.videos
        else -> throw MediaInvalidArgumentException("不支持的媒体类型：$type")
    }

    private fun currentVolumes(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val names = MediaStore.getExternalVolumeNames(appContext)
            if (names.isEmpty()) listOf("external_primary") else names.sorted()
        } else {
            listOf("external")
        }

    private fun collectionUri(type: String, volume: String): Uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (type) {
                MediaItemType.IMAGE -> MediaStore.Images.Media.getContentUri(volume)
                MediaItemType.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
                else -> throw MediaInvalidArgumentException("不支持的媒体类型：$type")
            }
        } else {
            when (type) {
                MediaItemType.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                MediaItemType.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else -> throw MediaInvalidArgumentException("不支持的媒体类型：$type")
            }
        }

    private fun itemUri(parsed: ParsedMediaId): Uri =
        ContentUris.withAppendedId(collectionUri(parsed.type, parsed.volume), parsed.numericId)

    private fun parseLocalUri(raw: String): Uri {
        if (raw.isBlank()) throw MediaInvalidArgumentException("媒体 URI 不能为空")
        val uri = try {
            Uri.parse(raw)
        } catch (_: Exception) {
            throw MediaInvalidArgumentException("媒体 URI 无效")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != ContentResolver.SCHEME_CONTENT && scheme != ContentResolver.SCHEME_FILE) {
            throw MediaInvalidArgumentException("仅支持本地授权媒体 URI")
        }
        return uri
    }

    private fun openUri(uri: Uri): InputStream {
        val stream = try {
            appContext.contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有读取媒体原件的权限")
        } catch (e: FileNotFoundException) {
            throw MediaNotFoundException("媒体原件不存在")
        } catch (e: IOException) {
            throw MediaUnavailableException("媒体原件打开失败", e)
        } catch (e: IllegalArgumentException) {
            throw MediaInvalidArgumentException("媒体 URI 无效")
        }
        return stream ?: throw MediaUnavailableException("无法读取媒体原件")
    }

    private fun loadLegacyThumbnail(item: MediaItem): Bitmap? {
        val parsed = MediaIds.parse(item.id)
        return if (item.type == MediaItemType.IMAGE) {
            MediaStore.Images.Thumbnails.getThumbnail(
                appContext.contentResolver,
                parsed.numericId,
                MediaStore.Images.Thumbnails.MINI_KIND,
                null,
            )
        } else {
            MediaStore.Video.Thumbnails.getThumbnail(
                appContext.contentResolver,
                parsed.numericId,
                MediaStore.Video.Thumbnails.MINI_KIND,
                null,
            )
        }
    }

    private fun mediaProjection(type: String, sdkInt: Int): Array<String> {
        val columns = mutableListOf(
            COL_ID,
            COL_DISPLAY_NAME,
            COL_MIME_TYPE,
            COL_WIDTH,
            COL_HEIGHT,
            COL_SIZE,
            COL_DATE_TAKEN,
            COL_DATE_ADDED,
            COL_DATE_MODIFIED,
            COL_BUCKET_ID,
            COL_BUCKET_DISPLAY_NAME,
        )
        if (type == MediaItemType.VIDEO) columns += COL_DURATION
        // 旧版本视频表没有 orientation 列；图片表一直存在该列。
        if (type == MediaItemType.IMAGE || sdkInt >= 29) columns += COL_ORIENTATION
        return columns.toTypedArray()
    }

    private fun readMediaItems(cursor: Cursor, type: String, volume: String): List<MediaItem> {
        val items = ArrayList<MediaItem>()
        while (cursor.moveToNext()) {
            items += readMediaItem(cursor, type, volume)
        }
        return items
    }

    private fun readMediaItem(cursor: Cursor, type: String, volume: String): MediaItem {
        val numericId = cursor.longOrNull(COL_ID)
            ?: throw MediaUnavailableException("媒体条目缺少 _id")
        val width = cursor.intOrNull(COL_WIDTH)?.takeIf { it > 0 }
        val height = cursor.intOrNull(COL_HEIGHT)?.takeIf { it > 0 }
        val modifiedSeconds = cursor.longOrNull(COL_DATE_MODIFIED)
        val rawSizeBytes = cursor.longOrNull(COL_SIZE)
        val sizeBytes = rawSizeBytes?.takeIf { it >= 0L }
        val durationMs = cursor.longOrNull(COL_DURATION)?.takeIf { it >= 0L }
        val takenAt = cursor.longOrNull(COL_DATE_TAKEN)?.takeIf { it > 0L }
        // MediaStore 的 date_added / date_modified 为秒，契约要求毫秒。
        val addedAt = cursor.longOrNull(COL_DATE_ADDED)?.takeIf { it > 0L }?.let { it * 1000L }
        val modifiedAt = modifiedSeconds?.takeIf { it > 0L }?.let { it * 1000L }
        val bucketId = cursor.stringOrNull(COL_BUCKET_ID)?.takeIf { it.isNotBlank() }
        val albumId = bucketId?.let { bucket ->
            try {
                MediaIds.encodeAlbum(volume, bucket)
            } catch (_: MediaException) {
                null
            }
        }
        return MediaItem(
            id = MediaIds.encode(type, volume, numericId),
            uri = ContentUris.withAppendedId(collectionUri(type, volume), numericId).toString(),
            type = type,
            displayName = cursor.stringOrNull(COL_DISPLAY_NAME),
            mimeType = cursor.stringOrNull(COL_MIME_TYPE),
            albumId = albumId,
            albumName = cursor.stringOrNull(COL_BUCKET_DISPLAY_NAME)?.takeIf { it.isNotBlank() },
            version = mediaStoreVersion(modifiedSeconds, rawSizeBytes),
            width = width,
            height = height,
            rotationDegrees = cursor.intOrNull(COL_ORIENTATION),
            sizeBytes = sizeBytes,
            durationMs = durationMs,
            takenAt = takenAt,
            addedAt = addedAt,
            modifiedAt = modifiedAt,
        )
    }

    private data class Selection(
        val sql: String?,
        val args: Array<String>?,
    )

    private fun buildSelection(query: NormalizedMediaQuery, volume: String): Selection {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 30) {
            clauses += "$COL_IS_TRASHED = 0"
        }
        query.mimeTypes?.let { mimes ->
            clauses += "$COL_MIME_TYPE IN (${mimes.joinToString(",") { "?" }})"
            args += mimes
        }
        query.album?.let { album ->
            if (album.volume == volume) {
                clauses += "$COL_BUCKET_ID = ?"
                args += album.bucketId
            } else {
                clauses += "0 = 1"
            }
        }
        query.fromTime?.let { from ->
            clauses += "($COL_DATE_TAKEN IS NOT NULL AND $COL_DATE_TAKEN > 0 AND $COL_DATE_TAKEN >= ?)"
            args += from.toString()
        }
        query.toTime?.let { to ->
            clauses += "($COL_DATE_TAKEN IS NOT NULL AND $COL_DATE_TAKEN > 0 AND $COL_DATE_TAKEN < ?)"
            args += to.toString()
        }
        query.modifiedAfter?.let { after ->
            clauses += "($COL_DATE_MODIFIED IS NOT NULL AND $COL_DATE_MODIFIED >= ?)"
            args += MediaQueryRules.modifiedAfterSeconds(after).toString()
        }
        return Selection(
            sql = if (clauses.isEmpty()) null else clauses.joinToString(" AND "),
            args = if (args.isEmpty()) null else args.toTypedArray(),
        )
    }

    private fun buildSortOrder(sort: MediaSortSpec, type: String): String {
        val direction = if (sort.descending) "DESC" else "ASC"
        // 图片没有 duration 列；图片的 durationMs 恒为 null，按 id 稳定排序即可与合并排序一致。
        if (sort.field == MediaSortField.DURATION_MS && type == MediaItemType.IMAGE) {
            return "CAST($COL_ID AS TEXT) ASC"
        }
        val column = when (sort.field) {
            MediaSortField.TAKEN_AT -> COL_DATE_TAKEN
            MediaSortField.ADDED_AT -> COL_DATE_ADDED
            MediaSortField.MODIFIED_AT -> COL_DATE_MODIFIED
            MediaSortField.DISPLAY_NAME -> COL_DISPLAY_NAME
            MediaSortField.SIZE_BYTES -> COL_SIZE
            MediaSortField.DURATION_MS -> COL_DURATION
        }
        val nullCondition = if (sort.field == MediaSortField.TAKEN_AT) {
            "$column IS NULL OR $column = 0"
        } else {
            "$column IS NULL"
        }
        val valueExpression = if (sort.field == MediaSortField.DISPLAY_NAME) {
            "$column COLLATE NOCASE"
        } else {
            column
        }
        return "CASE WHEN $nullCondition THEN 1 ELSE 0 END ASC, $valueExpression $direction, CAST($COL_ID AS TEXT) ASC"
    }

    private fun <T> queryWithCursor(
        uri: Uri,
        projection: Array<String>,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        limit: Int? = null,
        block: (Cursor) -> T,
    ): T {
        val cursor: Cursor? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Android 30+ MediaProvider 不再从 ORDER BY 中的 LIMIT 兜底，使用标准查询参数。
                val extras = Bundle()
                if (selection != null) {
                    extras.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                }
                if (selectionArgs != null) {
                    extras.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                }
                if (sortOrder != null) {
                    extras.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                }
                if (limit != null) {
                    extras.putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                }
                appContext.contentResolver.query(uri, projection, extras, null)
            } else {
                val legacySortOrder = when {
                    limit == null -> sortOrder
                    sortOrder == null -> "LIMIT $limit"
                    else -> "$sortOrder LIMIT $limit"
                }
                appContext.contentResolver.query(uri, projection, selection, selectionArgs, legacySortOrder)
            }
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有权限查询媒体")
        } catch (e: IllegalArgumentException) {
            throw MediaInvalidArgumentException("媒体查询参数无效：${e.message}")
        } catch (e: Exception) {
            throw MediaUnavailableException("媒体查询失败", e)
        }
        if (cursor == null) throw MediaUnavailableException("媒体查询没有返回结果集")
        return try {
            cursor.use(block)
        } catch (e: MediaException) {
            throw e
        } catch (e: SecurityException) {
            throw MediaPermissionDeniedException("没有权限读取媒体结果")
        } catch (e: Exception) {
            throw MediaUnavailableException("读取媒体结果失败", e)
        }
    }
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
