package io.github.djasdh.hermes_go.offline.frames

import android.media.MediaCodec
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 参数校验、抽帧计划与错误归类等纯逻辑。
 *
 * 这里不访问 Android 编解码器，便于在 JVM 单测中验证边界条件。
 */
internal object FramePolicy {
    private val LOCAL_URI_SCHEMES = setOf("content", "file")
    private val SUPPORTED_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp")

    /** 默认 JPEG 压缩质量。 */
    const val DEFAULT_QUALITY = 85

    /** 校验并返回去空白后的本地资源 URI；拒绝网络协议与非法格式。 */
    fun requireUri(uri: String): String {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "uri 不能为空")
        }
        val colon = trimmed.indexOf(':')
        if (colon <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "uri 缺少协议：$uri")
        }
        val scheme = trimmed.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme !in LOCAL_URI_SCHEMES) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "仅支持本地授权资源 URI：$uri")
        }
        if (!trimmed.substring(colon + 1).startsWith("//") || trimmed.length <= colon + 3) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "uri 格式无效：$uri")
        }
        return trimmed
    }

    /** 校验帧选项，并把 MIME 类型规范化为小写。 */
    fun requireOptions(options: FrameOptions): FrameOptions {
        val mimeType = options.mimeType.trim().lowercase(Locale.ROOT)
        if (mimeType !in SUPPORTED_MIME_TYPES) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "不支持的帧图片格式：${options.mimeType}")
        }
        val quality = options.quality
        if (quality != null && quality !in 0..100) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "quality 必须在 0..100 之间")
        }
        options.maxWidth?.let {
            if (it <= 0) throw FrameException(FrameError.INVALID_ARGUMENT, "maxWidth 必须大于 0")
        }
        options.maxHeight?.let {
            if (it <= 0) throw FrameException(FrameError.INVALID_ARGUMENT, "maxHeight 必须大于 0")
        }
        return if (mimeType == options.mimeType) options else options.copy(mimeType = mimeType)
    }

    /** 校验抽帧请求的静态字段，不依赖视频时长。 */
    fun validateExtractRequest(request: ExtractRequest) {
        if (request.startMs < 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "startMs 不能为负数")
        }
        if (request.endMs != null && request.endMs <= request.startMs) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "endMs 必须大于 startMs")
        }
        if (request.intervalMs <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "intervalMs 必须大于 0")
        }
        if (request.maxFrames != null && request.maxFrames <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "maxFrames 必须大于 0")
        }
    }

    /** 将旋转角度规范到 0/90/180/270；无法识别的角度按 0 处理。 */
    fun normalizeRotation(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        return when (normalized) {
            0, 90, 180, 270 -> normalized
            else -> 0
        }
    }

    /** 规范化视频信息；对明显异常的源信息明确报错。 */
    fun normalizeInfo(info: VideoInfo): VideoInfo {
        if (info.durationMs < 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频时长无效")
        }
        if (info.width <= 0 || info.height <= 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频尺寸无效")
        }
        if (info.audioTrackCount < 0) {
            throw FrameException(FrameError.DECODE_FAILED, "音轨数量无效")
        }
        val frameRate = info.frameRate?.takeIf { it.isFinite() && it > 0f }
        return info.copy(
            rotationDegrees = normalizeRotation(info.rotationDegrees),
            frameRate = frameRate,
        )
    }

    /**
     * 在给定最大宽高内等比缩小目标尺寸，不放大原始画面。
     * 未指定的维度不限制。
     */
    fun scaledSize(width: Int, height: Int, maxWidth: Int?, maxHeight: Int?): Pair<Int, Int> {
        if (width <= 0 || height <= 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧尺寸无效")
        }
        if (maxWidth != null && maxWidth <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "maxWidth 必须大于 0")
        }
        if (maxHeight != null && maxHeight <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "maxHeight 必须大于 0")
        }
        var ratio = 1.0
        if (maxWidth != null) ratio = minOf(ratio, maxWidth.toDouble() / width.toDouble())
        if (maxHeight != null) ratio = minOf(ratio, maxHeight.toDouble() / height.toDouble())
        if (ratio >= 1.0) return width to height

        var targetWidth = (width * ratio).roundToInt().coerceAtLeast(1)
        var targetHeight = (height * ratio).roundToInt().coerceAtLeast(1)
        if (maxWidth != null) targetWidth = targetWidth.coerceAtMost(maxWidth)
        if (maxHeight != null) targetHeight = targetHeight.coerceAtMost(maxHeight)
        return targetWidth.coerceAtLeast(1) to targetHeight.coerceAtLeast(1)
    }

    /** 根据视频总时长生成抽帧计划，区间为左闭右开。 */
    fun planExtract(request: ExtractRequest, durationMs: Long): ExtractPlan {
        validateExtractRequest(request)
        val uri = requireUri(request.uri)
        if (durationMs <= 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "视频时长无效，无法抽帧")
        }
        if (request.startMs >= durationMs) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "startMs 超出视频时长")
        }
        val requestedEnd = request.endMs ?: durationMs
        val endExclusive = minOf(requestedEnd, durationMs)
        if (endExclusive <= request.startMs) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "抽帧区间为空")
        }
        return ExtractPlan(
            uri = uri,
            startMs = request.startMs,
            endMsExclusive = endExclusive,
            intervalMs = request.intervalMs,
            maxFrames = request.maxFrames,
        )
    }

    /** 校验返回的帧结构完整，避免把空数据或伪造的请求时间静默透传。 */
    fun requireValidFrame(frame: VideoFrame, expectedRequestedMs: Long? = null) {
        if (frame.timestampMs < 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧时间戳无效")
        }
        if (frame.requestedMs < 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧请求时间无效")
        }
        if (expectedRequestedMs != null && frame.requestedMs != expectedRequestedMs) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧请求时间与调用参数不一致")
        }
        if (frame.data.isEmpty()) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧数据为空")
        }
        if (frame.width <= 0 || frame.height <= 0) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧尺寸无效")
        }
        val mimeType = frame.mimeType.trim().lowercase(Locale.ROOT)
        if (mimeType !in SUPPORTED_MIME_TYPES) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧格式无效：${frame.mimeType}")
        }
    }

    /**
     * 把底层异常归类为可区分的 [FrameException]。
     * [opening] 为 true 表示发生在打开数据源阶段，IO 失败按无记录处理。
     */
    fun mapError(error: Throwable, opening: Boolean = false): FrameException {
        if (error is FrameException) return error
        return when (error) {
            is SecurityException -> FrameException(
                FrameError.PERMISSION_DENIED,
                "没有读取该本地媒体资源的权限",
                error,
            )
            is FileNotFoundException -> FrameException(
                FrameError.NOT_FOUND,
                "未找到媒体资源",
                error,
            )
            is IOException -> if (opening) {
                FrameException(FrameError.NOT_FOUND, "无法打开本地媒体资源", error)
            } else {
                FrameException(FrameError.DECODE_FAILED, "读取或解码媒体失败", error)
            }
            is MediaCodec.CodecException -> FrameException(
                FrameError.DECODE_FAILED,
                "视频解码失败",
                error,
            )
            is IllegalArgumentException -> FrameException(
                FrameError.INVALID_ARGUMENT,
                "参数无效：${error.message ?: "未知原因"}",
                error,
            )
            is IllegalStateException -> FrameException(
                FrameError.DECODE_FAILED,
                "视频解码器状态异常",
                error,
            )
            else -> FrameException(
                FrameError.DECODE_FAILED,
                "视频帧处理失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
    }
}

/** 已按视频总时长裁剪结束位置的抽帧计划。 */
internal data class ExtractPlan(
    val uri: String,
    val startMs: Long,
    val endMsExclusive: Long,
    val intervalMs: Long,
    val maxFrames: Int?,
) {
    /** 按固定间隔惰性生成请求时间，遵守左闭右开与最大帧数，避免整数溢出。 */
    fun requestedTimes(): Sequence<Long> = sequence {
        var time = startMs
        var count = 0L
        val limit = maxFrames?.toLong()
        while (time < endMsExclusive) {
            if (limit != null && count >= limit) break
            yield(time)
            count++
            if (time > Long.MAX_VALUE - intervalMs) break
            time += intervalMs
        }
    }
}
