package io.github.djasdh.hermes_go.offline.media

/** 媒体条目的类型字符串，与契约中的 String 字段保持一致。 */
object MediaItemType {
    const val IMAGE = "image"
    const val VIDEO = "video"

    val ALL: List<String> = listOf(IMAGE, VIDEO)
}

/** 图片和视频分别报告的访问级别。 */
object MediaAccess {
    const val FULL = "full"
    const val PARTIAL = "partial"
    const val DENIED = "denied"
}

enum class MediaKind {
    IMAGE,
    VIDEO,
}

/** 图片与视频的访问状态；部分授权只能读取用户选中的媒体。 */
data class MediaAccessStatus(
    val images: String,
    val videos: String,
)

/** 相册摘要；coverUri 为最近修改的可见条目的内容 URI。 */
data class Album(
    val id: String,
    val name: String,
    val imageCount: Long,
    val videoCount: Long,
    val coverUri: String?,
)

/**
 * 相册中的一条图片或视频。
 *
 * id 由类型、卷名和 MediaStore 数字 ID 组成，因此不同卷（例如主存储与 SD 卡）不会冲突。
 * 时间字段全部为 Unix 毫秒；拍摄时间未知时 takenAt 为 null，不能用入库时间冒充。
 */
data class MediaItem(
    val id: String,
    val uri: String,
    val type: String,
    val displayName: String?,
    val mimeType: String?,
    val albumId: String?,
    val albumName: String?,
    val version: String?,
    val width: Int?,
    val height: Int?,
    val rotationDegrees: Int?,
    val sizeBytes: Long?,
    val durationMs: Long?,
    val takenAt: Long?,
    val addedAt: Long?,
    val modifiedAt: Long?,
)

/**
 * 相册查询条件。
 *
 * fromTime/toTime 作用于 takenAt，区间左闭右开；modifiedAfter 作用于 modifiedAt（含等于）。
 * types/mimeTypes 为空列表时表示条件不允许任何条目，返回空页。
 */
data class MediaQuery(
    val types: List<String>? = null,
    val mimeTypes: List<String>? = null,
    val albumId: String? = null,
    val cursor: String? = null,
    val fromTime: Long? = null,
    val toTime: Long? = null,
    val modifiedAfter: Long? = null,
    val limit: Int = 50,
    val sort: String = MediaSort.TAKEN_AT_DESC,
)

/** 一页媒体结果；nextCursor 仅在 hasMore 为 true 时存在。 */
data class MediaPage(
    val items: List<MediaItem>,
    val nextCursor: String?,
    val hasMore: Boolean,
)

/** 按指定宽高编码后的缩略图；data 可用 mimeType 直接解码。 */
class MediaThumbnail(
    val data: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int,
)

/** 相册模块可区分的失败类型，避免把授权、缺失、参数和解码错误混在一起。 */
sealed class MediaException(message: String, cause: Throwable? = null) : Exception(message, cause)

class MediaPermissionDeniedException(message: String) : MediaException(message)

class MediaNotFoundException(message: String) : MediaException(message)

class MediaInvalidArgumentException(message: String) : MediaException(message)

class MediaDecodeException(message: String, cause: Throwable? = null) : MediaException(message, cause)

class MediaUnavailableException(message: String, cause: Throwable? = null) : MediaException(message, cause)

/**
 * 媒体版本标记：由修改时间（毫秒）和字节数合成，与 M10 重新校验时保持一致。
 * 两者都未知时没有可用版本。
 */
internal fun mediaVersion(modifiedAt: Long?, sizeBytes: Long?): String? =
    if (modifiedAt == null && sizeBytes == null) {
        null
    } else {
        "${modifiedAt ?: "null"}:${sizeBytes ?: "null"}"
    }

/**
 * MediaStore 版本标记的统一入口：M04 相册映射与 M10 校验共用。
 * MediaStore 的 date_modified 是秒，转换为毫秒后再与 size 合成版本。
 */
internal fun mediaStoreVersion(dateModifiedSeconds: Long?, sizeBytes: Long?): String? =
    mediaVersion(
        dateModifiedSeconds?.takeIf { it > 0L }?.let { it * 1000L },
        sizeBytes?.takeIf { it >= 0L },
    )

/** 解析后的媒体 ID：类型、卷名与 MediaStore 数字 ID。 */
internal data class ParsedMediaId(
    val type: String,
    val volume: String,
    val numericId: Long,
)

/** 解析后的相册 ID：卷名与 bucket_id。 */
internal data class ParsedAlbumId(
    val volume: String,
    val bucketId: String,
)

/** 媒体与相册 ID 的编解码；ID 必须能区分媒体类型和存储卷。 */
internal object MediaIds {
    fun encode(type: String, volume: String, numericId: Long): String {
        if (type !in MediaItemType.ALL) throw MediaInvalidArgumentException("不支持的媒体类型：$type")
        if (volume.isBlank() || volume.contains(':')) {
            throw MediaInvalidArgumentException("媒体卷名无效：$volume")
        }
        if (numericId <= 0L) throw MediaInvalidArgumentException("媒体数字 ID 必须大于 0")
        return "$type:$volume:$numericId"
    }

    fun parse(id: String): ParsedMediaId {
        if (id.isBlank()) throw MediaInvalidArgumentException("媒体 ID 不能为空")
        val parts = id.split(':', limit = 3)
        if (parts.size != 3) throw MediaInvalidArgumentException("媒体 ID 格式无效：$id")
        val type = parts[0]
        val volume = parts[1]
        if (type !in MediaItemType.ALL) throw MediaInvalidArgumentException("不支持的媒体类型：$type")
        if (volume.isBlank()) throw MediaInvalidArgumentException("媒体卷名不能为空")
        val numericId = parts[2].toLongOrNull()
            ?: throw MediaInvalidArgumentException("媒体数字 ID 无效：${parts[2]}")
        if (numericId <= 0L) throw MediaInvalidArgumentException("媒体数字 ID 必须大于 0")
        return ParsedMediaId(type, volume, numericId)
    }

    fun encodeAlbum(volume: String, bucketId: String): String {
        if (volume.isBlank() || volume.contains(':')) {
            throw MediaInvalidArgumentException("相册卷名无效：$volume")
        }
        if (bucketId.isBlank()) throw MediaInvalidArgumentException("相册 bucket ID 不能为空")
        return "$volume:$bucketId"
    }

    fun parseAlbum(albumId: String): ParsedAlbumId {
        if (albumId.isBlank()) throw MediaInvalidArgumentException("相册 ID 不能为空")
        val separator = albumId.indexOf(':')
        if (separator <= 0 || separator == albumId.lastIndex) {
            throw MediaInvalidArgumentException("相册 ID 格式无效：$albumId")
        }
        val volume = albumId.substring(0, separator)
        val bucketId = albumId.substring(separator + 1)
        if (bucketId.contains(':') || bucketId.isBlank()) {
            throw MediaInvalidArgumentException("相册 ID 格式无效：$albumId")
        }
        return ParsedAlbumId(volume, bucketId)
    }
}

/** 缩略图参数校验；宽高必须为正且不超过上限，只支持 JPEG/PNG。 */
internal object MediaThumbnailRules {
    const val MAX_DIMENSION = 2048
    const val MIME_JPEG = "image/jpeg"
    const val MIME_PNG = "image/png"
    val SUPPORTED_MIME_TYPES: Set<String> = setOf(MIME_JPEG, MIME_PNG)

    fun validate(width: Int, height: Int, mimeType: String) {
        if (width !in 1..MAX_DIMENSION || height !in 1..MAX_DIMENSION) {
            throw MediaInvalidArgumentException("缩略图宽高必须在 1..$MAX_DIMENSION 之间")
        }
        if (mimeType !in SUPPORTED_MIME_TYPES) {
            throw MediaInvalidArgumentException("不支持的缩略图编码：$mimeType")
        }
    }
}
