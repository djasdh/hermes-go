package io.github.djasdh.hermes_go.offline.frames

/**
 * M05 视频画面能力的结果与参数模型。
 *
 * 所有时间字段均为 Unix 毫秒或相对视频起点的毫秒；区间遵循左闭右开。
 * 调用方持有的结果对象不依赖任何全局缓存或隐式存储。
 */

/** 可区分的失败类别：无权限、无记录、参数错误、解码失败、不支持的格式。 */
enum class FrameError {
    PERMISSION_DENIED,
    NOT_FOUND,
    INVALID_ARGUMENT,
    DECODE_FAILED,
    UNSUPPORTED_FORMAT,
}

/** 视频画面相关调用统一的异常类型，保留 [FrameError] 以便调用方区分失败原因。 */
class FrameException(
    val code: FrameError,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 视频基本信息；[rotationDegrees] 为解码后需要顺时针旋转的显示角度。 */
data class VideoInfo(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val audioTrackCount: Int,
    val frameRate: Float?,
    val videoCodec: String?,
    val hasAudio: Boolean,
)

/** 单帧与抽帧共用的选项；不修改输入对象。 */
data class FrameOptions(
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val quality: Int? = null,
    val mimeType: String = "image/jpeg",
    val keyFrameOnly: Boolean = false,
    val applyRotation: Boolean = true,
)

/** 抽帧请求；[endMs] 为空时由视频总时长作为结束位置（左闭右开）。 */
data class ExtractRequest(
    val uri: String,
    val startMs: Long,
    val endMs: Long? = null,
    val intervalMs: Long,
    val maxFrames: Int? = null,
)

/**
 * 返回的单帧结果。
 *
 * [timestampMs] 是解码得到的实际画面时间戳，[requestedMs] 是调用方请求或抽样计划的时间，
 * 两者可能不同，绝不用请求时间冒充实际时间。
 */
data class VideoFrame(
    val timestampMs: Long,
    val requestedMs: Long,
    val data: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val isKeyFrame: Boolean?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoFrame) return false
        return timestampMs == other.timestampMs &&
            requestedMs == other.requestedMs &&
            data.contentEquals(other.data) &&
            mimeType == other.mimeType &&
            width == other.width &&
            height == other.height &&
            isKeyFrame == other.isKeyFrame
    }

    override fun hashCode(): Int {
        var result = timestampMs.hashCode()
        result = 31 * result + requestedMs.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + (isKeyFrame?.hashCode() ?: 0)
        return result
    }
}
