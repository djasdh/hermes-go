package io.github.djasdh.hermes_go.offline.media

import java.util.Base64

/** 与 AndroidManifest 权限名一致的常量；单独列出以便纯逻辑在 JVM 单测中独立验证。 */
internal object MediaPermissionNames {
    const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
    const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
}

/**
 * 根据系统版本和已授予权限计算访问级别。
 *
 * Android 13 起图片、视频分别使用 READ_MEDIA_IMAGES / READ_MEDIA_VIDEO 完整授权；
 * Android 14 起未完整授权但授予 READ_MEDIA_VISUAL_USER_SELECTED 时为部分授权。
 * Android 12 及以前统一使用 READ_EXTERNAL_STORAGE。
 */
internal object MediaAccessRules {
    fun resolve(sdkInt: Int, hasPermission: (String) -> Boolean, kind: MediaKind): String {
        if (sdkInt >= 33) {
            val fullPermission = when (kind) {
                MediaKind.IMAGE -> MediaPermissionNames.READ_MEDIA_IMAGES
                MediaKind.VIDEO -> MediaPermissionNames.READ_MEDIA_VIDEO
            }
            if (hasPermission(fullPermission)) return MediaAccess.FULL
            if (sdkInt >= 34 && hasPermission(MediaPermissionNames.READ_MEDIA_VISUAL_USER_SELECTED)) {
                return MediaAccess.PARTIAL
            }
            return MediaAccess.DENIED
        }
        return if (hasPermission(MediaPermissionNames.READ_EXTERNAL_STORAGE)) {
            MediaAccess.FULL
        } else {
            MediaAccess.DENIED
        }
    }

    /** 音频在 Android 13+ 使用 READ_MEDIA_AUDIO，旧版本沿用外部存储权限。 */
    fun audioGranted(sdkInt: Int, hasPermission: (String) -> Boolean): Boolean =
        if (sdkInt >= 33) {
            hasPermission(MediaPermissionNames.READ_MEDIA_AUDIO)
        } else {
            hasPermission(MediaPermissionNames.READ_EXTERNAL_STORAGE)
        }
}

/** 媒体查询支持排序字段与升降序。 */
internal enum class MediaSortField {
    TAKEN_AT,
    ADDED_AT,
    MODIFIED_AT,
    DISPLAY_NAME,
    SIZE_BYTES,
    DURATION_MS,
}

internal data class MediaSortSpec(
    val field: MediaSortField,
    val descending: Boolean,
)

/** 排序字符串为 `<字段>_<asc|desc>`，例如 takenAt_desc。 */
object MediaSort {
    const val TAKEN_AT_ASC = "takenAt_asc"
    const val TAKEN_AT_DESC = "takenAt_desc"
    const val ADDED_AT_ASC = "addedAt_asc"
    const val ADDED_AT_DESC = "addedAt_desc"
    const val MODIFIED_AT_ASC = "modifiedAt_asc"
    const val MODIFIED_AT_DESC = "modifiedAt_desc"
    const val DISPLAY_NAME_ASC = "displayName_asc"
    const val DISPLAY_NAME_DESC = "displayName_desc"
    const val SIZE_BYTES_ASC = "sizeBytes_asc"
    const val SIZE_BYTES_DESC = "sizeBytes_desc"
    const val DURATION_MS_ASC = "durationMs_asc"
    const val DURATION_MS_DESC = "durationMs_desc"

    internal fun parse(sort: String): MediaSortSpec {
        if (sort.isBlank()) throw MediaInvalidArgumentException("排序条件不能为空")
        val descending: Boolean
        val fieldName: String
        when {
            sort.endsWith("_desc") -> {
                descending = true
                fieldName = sort.removeSuffix("_desc")
            }
            sort.endsWith("_asc") -> {
                descending = false
                fieldName = sort.removeSuffix("_asc")
            }
            else -> throw MediaInvalidArgumentException("排序条件缺少方向：$sort")
        }
        val field = when (fieldName) {
            "takenAt" -> MediaSortField.TAKEN_AT
            "addedAt" -> MediaSortField.ADDED_AT
            "modifiedAt" -> MediaSortField.MODIFIED_AT
            "displayName" -> MediaSortField.DISPLAY_NAME
            "sizeBytes" -> MediaSortField.SIZE_BYTES
            "durationMs" -> MediaSortField.DURATION_MS
            else -> throw MediaInvalidArgumentException("不支持的排序字段：$fieldName")
        }
        return MediaSortSpec(field, descending)
    }
}

/** 分页游标为不透明字符串，当前编码下一页偏移量。 */
internal object MediaCursor {
    private const val PREFIX = "m04"
    private const val VERSION = "1"

    fun encode(offset: Int): String {
        if (offset < 0) throw MediaInvalidArgumentException("游标偏移量不能为负")
        val raw = "$PREFIX:$VERSION:$offset"
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    fun decode(cursor: String): Int {
        if (cursor.isBlank()) throw MediaInvalidArgumentException("游标不能为空")
        val decoded = try {
            Base64.getUrlDecoder().decode(cursor)
        } catch (_: IllegalArgumentException) {
            throw MediaInvalidArgumentException("游标格式无效")
        }
        val raw = String(decoded, Charsets.UTF_8)
        val parts = raw.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != PREFIX || parts[1] != VERSION) {
            throw MediaInvalidArgumentException("游标格式无效")
        }
        val offset = parts[2].toIntOrNull()
            ?: throw MediaInvalidArgumentException("游标偏移量无效")
        if (offset < 0) throw MediaInvalidArgumentException("游标偏移量不能为负")
        return offset
    }
}

/** 校验并存下解析后的查询字段，供纯逻辑测试与 Android 查询共用。 */
internal data class NormalizedMediaQuery(
    val types: List<String>,
    val mimeTypes: List<String>?,
    val album: ParsedAlbumId?,
    val fromTime: Long?,
    val toTime: Long?,
    val modifiedAfter: Long?,
    val offset: Int,
    val limit: Int,
    val sort: MediaSortSpec,
)

internal object MediaQueryRules {
    fun normalize(query: MediaQuery): NormalizedMediaQuery {
        val types = (query.types ?: MediaItemType.ALL).map { type ->
            if (type !in MediaItemType.ALL) {
                throw MediaInvalidArgumentException("不支持的媒体类型：$type")
            }
            type
        }.distinct()

        val mimeTypes = query.mimeTypes?.map { mime ->
            if (mime.isBlank()) throw MediaInvalidArgumentException("mimeType 不能为空")
            mime
        }?.distinct()

        val album = query.albumId?.let { MediaIds.parseAlbum(it) }

        query.fromTime?.let {
            if (it < 0L) throw MediaInvalidArgumentException("fromTime 不能为负")
        }
        query.toTime?.let {
            if (it < 0L) throw MediaInvalidArgumentException("toTime 不能为负")
        }
        if (query.fromTime != null && query.toTime != null && query.fromTime > query.toTime) {
            throw MediaInvalidArgumentException("fromTime 不能晚于 toTime")
        }
        query.modifiedAfter?.let {
            if (it < 0L) throw MediaInvalidArgumentException("modifiedAfter 不能为负")
        }
        if (query.limit <= 0) throw MediaInvalidArgumentException("limit 必须大于 0")

        val sort = MediaSort.parse(query.sort)
        val offset = query.cursor?.let { MediaCursor.decode(it) } ?: 0

        return NormalizedMediaQuery(
            types = types,
            mimeTypes = mimeTypes,
            album = album,
            fromTime = query.fromTime,
            toTime = query.toTime,
            modifiedAfter = query.modifiedAfter,
            offset = offset,
            limit = query.limit,
            sort = sort,
        )
    }

    /**
     * 给 MediaProvider 的 modifiedAfter 使用秒级列 date_modified，按毫秒比较时向上取整，
     * 避免漏掉刚好落在阈值之后的条目。
     */
    fun modifiedAfterSeconds(modifiedAfterMs: Long): Long =
        modifiedAfterMs / 1000L + if (modifiedAfterMs % 1000L == 0L) 0L else 1L
}

/** 合并各类型/各卷的已排序结果并切片；缺失值始终排在最后，同值按 id 升序稳定排序。 */
internal object MediaPaging {
    fun mergePage(
        lists: List<List<MediaItem>>,
        sort: MediaSortSpec,
        offset: Int,
        limit: Int,
    ): MediaPage {
        if (offset < 0) throw MediaInvalidArgumentException("偏移量不能为负")
        if (limit <= 0) throw MediaInvalidArgumentException("limit 必须大于 0")
        val merged = lists.flatten().sortedWith(comparator(sort))
        if (offset >= merged.size) return MediaPage(emptyList(), null, false)
        val end = minOf(merged.size.toLong(), offset.toLong() + limit.toLong()).toInt()
        val items = merged.subList(offset, end).toList()
        val hasMore = end < merged.size
        val nextCursor = if (hasMore) MediaCursor.encode(end) else null
        return MediaPage(items, nextCursor, hasMore)
    }

    private fun comparator(sort: MediaSortSpec): Comparator<MediaItem> =
        Comparator { left, right ->
            val primary = when (sort.field) {
                MediaSortField.TAKEN_AT -> compareNullableLong(left.takenAt, right.takenAt, sort.descending)
                MediaSortField.ADDED_AT -> compareNullableLong(left.addedAt, right.addedAt, sort.descending)
                MediaSortField.MODIFIED_AT -> compareNullableLong(left.modifiedAt, right.modifiedAt, sort.descending)
                MediaSortField.SIZE_BYTES -> compareNullableLong(left.sizeBytes, right.sizeBytes, sort.descending)
                MediaSortField.DURATION_MS -> compareNullableLong(left.durationMs, right.durationMs, sort.descending)
                MediaSortField.DISPLAY_NAME -> compareNullableText(left.displayName, right.displayName, sort.descending)
            }
            if (primary != 0) primary else left.id.compareTo(right.id)
        }

    private fun compareNullableLong(left: Long?, right: Long?, descending: Boolean): Int {
        if (left == null && right == null) return 0
        if (left == null) return 1
        if (right == null) return -1
        val result = left.compareTo(right)
        return if (descending) -result else result
    }

    private fun compareNullableText(left: String?, right: String?, descending: Boolean): Int {
        if (left == null && right == null) return 0
        if (left == null) return 1
        if (right == null) return -1
        val result = left.compareTo(right, ignoreCase = true)
        return if (descending) -result else result
    }
}

/** 相册聚合的输入行，由 Android 查询层提供。 */
internal data class AlbumRow(
    val volume: String,
    val bucketId: String,
    val bucketName: String?,
    val type: String,
    val itemId: String,
    val uri: String,
    val modifiedAt: Long?,
)

/** 按卷与 bucket 聚合相册计数与封面，不依赖 Android 运行时。 */
internal object AlbumAggregator {
    private class Accumulator(
        val id: String,
        var name: String,
        var imageCount: Long = 0L,
        var videoCount: Long = 0L,
        var coverUri: String? = null,
        var coverModifiedAt: Long? = null,
        var coverItemId: String = "",
    )

    fun aggregate(rows: List<AlbumRow>): List<Album> {
        val albums = HashMap<String, Accumulator>()
        for (row in rows) {
            if (row.volume.isBlank() || row.bucketId.isBlank()) continue
            if (row.type !in MediaItemType.ALL) continue
            val id = MediaIds.encodeAlbum(row.volume, row.bucketId)
            val accumulator = albums.getOrPut(id) {
                Accumulator(
                    id = id,
                    name = row.bucketName?.takeIf { it.isNotBlank() } ?: row.bucketId,
                )
            }
            val name = row.bucketName?.takeIf { it.isNotBlank() }
            if (accumulator.name == row.bucketId && name != null) {
                accumulator.name = name
            }
            if (row.type == MediaItemType.IMAGE) {
                accumulator.imageCount += 1L
            } else {
                accumulator.videoCount += 1L
            }
            if (isNewerCover(row, accumulator)) {
                accumulator.coverUri = row.uri
                accumulator.coverModifiedAt = row.modifiedAt
                accumulator.coverItemId = row.itemId
            }
        }
        return albums.values
            .map {
                Album(
                    id = it.id,
                    name = it.name,
                    imageCount = it.imageCount,
                    videoCount = it.videoCount,
                    coverUri = it.coverUri,
                )
            }
            .sortedWith(compareBy<Album> { it.name.lowercase() }.thenBy { it.id })
    }

    private fun isNewerCover(row: AlbumRow, accumulator: Accumulator): Boolean {
        val currentModified = accumulator.coverModifiedAt
        val candidateModified = row.modifiedAt
        if (currentModified == null && candidateModified != null) return true
        if (currentModified != null && candidateModified == null) return false
        if (currentModified != null && candidateModified != null) {
            if (candidateModified > currentModified) return true
            if (candidateModified < currentModified) return false
        }
        return row.itemId > accumulator.coverItemId
    }
}
