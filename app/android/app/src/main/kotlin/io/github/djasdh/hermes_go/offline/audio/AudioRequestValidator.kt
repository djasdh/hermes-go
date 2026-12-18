package io.github.djasdh.hermes_go.offline.audio

/** 输出采样率与声道的合理上限，超出视为参数错误而非交给解码器。 */
private const val MAX_SAMPLE_RATE = 384_000
private const val MAX_CHANNELS = 8
private val MAX_TIME_MS = Long.MAX_VALUE / 1_000L

/**
 * 校验 M06 请求参数。
 *
 * 只做纯逻辑校验，不访问 Android 框架；URI 合法性、编码与时间窗口都在打开媒体前拒绝。
 */
internal fun validateRequest(request: VideoAudioRequest) {
    validateLocalUri(request.uri)

    request.trackIndex?.let {
        if (it < 0) throw AudioExtractionException(AudioErrorCode.INVALID_ARGUMENT, "trackIndex 不能为负数：$it")
    }
    if (request.startMs < 0) {
        throw AudioExtractionException(AudioErrorCode.INVALID_ARGUMENT, "startMs 不能为负数：${request.startMs}")
    }
    if (request.startMs > MAX_TIME_MS) {
        throw AudioExtractionException(AudioErrorCode.INVALID_ARGUMENT, "startMs 超出可表示范围：${request.startMs}")
    }
    request.endMs?.let {
        if (it <= request.startMs) {
            throw AudioExtractionException(
                AudioErrorCode.INVALID_ARGUMENT,
                "endMs 必须大于 startMs：startMs=${request.startMs}, endMs=$it",
            )
        }
        if (it > MAX_TIME_MS) {
            throw AudioExtractionException(AudioErrorCode.INVALID_ARGUMENT, "endMs 超出可表示范围：$it")
        }
    }
    if (request.sampleRate <= 0 || request.sampleRate > MAX_SAMPLE_RATE) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "sampleRate 必须在 1..$MAX_SAMPLE_RATE 之间：${request.sampleRate}",
        )
    }
    if (request.channels !in 1..MAX_CHANNELS) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "channels 必须在 1..$MAX_CHANNELS 之间：${request.channels}",
        )
    }
    if (request.encoding != PCM_S16LE) {
        throw AudioExtractionException(
            AudioErrorCode.UNSUPPORTED_ENCODING,
            "不支持的音频编码：${request.encoding}，仅支持 $PCM_S16LE",
        )
    }
    if (request.chunkDurationMs <= 0) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "chunkDurationMs 必须大于 0：${request.chunkDurationMs}",
        )
    }
    if (request.chunkDurationMs > MAX_TIME_MS) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "chunkDurationMs 超出可表示范围：${request.chunkDurationMs}",
        )
    }
    if (request.overlapMs < 0) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "overlapMs 不能为负数：${request.overlapMs}",
        )
    }
    if (request.overlapMs >= request.chunkDurationMs) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_ARGUMENT,
            "overlapMs 必须小于 chunkDurationMs：overlapMs=${request.overlapMs}, chunkDurationMs=${request.chunkDurationMs}",
        )
    }
}

/**
 * URI 仅允许本地授权资源：content://、file:、android.resource://。
 * 网络 scheme（http/https/rtsp 等）、空白 URI、含空白或控制字符的 URI 一律拒绝。
 */
internal fun validateLocalUri(uri: String) {
    if (uri.isBlank()) {
        throw AudioExtractionException(AudioErrorCode.INVALID_URI, "URI 不能为空")
    }
    if (uri.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
        throw AudioExtractionException(AudioErrorCode.INVALID_URI, "URI 不能包含空白或控制字符")
    }
    val colon = uri.indexOf(':')
    if (colon <= 0) {
        throw AudioExtractionException(AudioErrorCode.INVALID_URI, "URI 缺少 scheme：$uri")
    }
    val scheme = uri.substring(0, colon).lowercase()
    if (scheme.isEmpty() || scheme[0] !in 'a'..'z' ||
        scheme.any { it !in 'a'..'z' && it !in '0'..'9' && it != '+' && it != '-' && it != '.' }
    ) {
        throw AudioExtractionException(AudioErrorCode.INVALID_URI, "URI scheme 非法：$uri")
    }
    val rest = uri.substring(colon + 1)
    val allowed = when (scheme) {
        "content", "android.resource" -> rest.startsWith("//") && rest.length > 2
        "file" -> rest.isNotEmpty()
        else -> false
    }
    if (!allowed) {
        throw AudioExtractionException(
            AudioErrorCode.INVALID_URI,
            "URI 仅支持本地资源（content://、file:、android.resource://）：$uri",
        )
    }
}

/** 毫秒换算为覆盖 [0, ms) 所需的输出帧数（向上取整），避免乘法溢出。 */
internal fun msToFramesCeil(ms: Long, sampleRate: Int): Long {
    if (ms <= 0) return 0
    val wholeSeconds = ms / 1_000L
    val remainderMs = ms % 1_000L
    if (wholeSeconds > Long.MAX_VALUE / sampleRate) return Long.MAX_VALUE
    val wholeFrames = wholeSeconds * sampleRate
    val remainderFrames = (remainderMs * sampleRate + 999L) / 1_000L
    if (wholeFrames > Long.MAX_VALUE - remainderFrames) return Long.MAX_VALUE
    return wholeFrames + remainderFrames
}

/** 微秒换算为覆盖 [0, us) 所需的采样帧数（向上取整），用于按时间戳裁剪解码输出。 */
internal fun usToFramesCeil(us: Long, sampleRate: Int): Long {
    if (us <= 0) return 0
    val wholeSeconds = us / 1_000_000L
    val remainderUs = us % 1_000_000L
    if (wholeSeconds > Long.MAX_VALUE / sampleRate) return Long.MAX_VALUE
    val wholeFrames = wholeSeconds * sampleRate
    val remainderFrames = (remainderUs * sampleRate + 999_999L) / 1_000_000L
    if (wholeFrames > Long.MAX_VALUE - remainderFrames) return Long.MAX_VALUE
    return wholeFrames + remainderFrames
}

/** 解析轨道字段：仅音频轨道返回结果，缺失或非正数的数值字段保持 null。 */
internal fun buildAudioTrackInfo(
    trackIndex: Int,
    mimeType: String?,
    language: String?,
    sampleRate: Int?,
    channels: Int?,
    bitrate: Int?,
    durationUs: Long?,
): AudioTrackInfo? {
    val normalizedMime = mimeType?.trim().orEmpty()
    if (normalizedMime.isEmpty() || !normalizedMime.lowercase().startsWith("audio/")) return null
    return AudioTrackInfo(
        trackIndex = trackIndex,
        mimeType = normalizedMime,
        language = language?.trim()?.takeIf { it.isNotEmpty() },
        sampleRate = sampleRate?.takeIf { it > 0 },
        channels = channels?.takeIf { it > 0 },
        bitrate = bitrate?.takeIf { it > 0 },
        durationMs = durationUs?.takeIf { it > 0 }?.let { it / 1_000L },
    )
}
