package io.github.djasdh.hermes_go.offline.audio

/** M06 支持的唯一输出编码：16 位有符号小端 PCM。 */
const val PCM_S16LE = "PCM_S16LE"

/**
 * 视频/音频容器中的一条音轨信息。
 *
 * [trackIndex] 是该音轨在容器中的轨道下标；[sampleRate]、[channels]、[bitrate] 与
 * [durationMs] 在容器未提供或值无效时为 null，不进行猜测。
 */
data class AudioTrackInfo(
    val trackIndex: Int,
    val mimeType: String,
    val language: String?,
    val sampleRate: Int?,
    val channels: Int?,
    val bitrate: Int?,
    val durationMs: Long?,
)

/**
 * 提取视频声音的请求。
 *
 * 时间区间为左闭右开 [startMs, endMs)，[endMs] 为 null 表示一直读取到媒体末尾。
 * URI 仅允许本地资源（content://、file:、android.resource://）。
 * [chunkDurationMs] 与 [overlapMs] 决定相邻输出段的时间窗口，要求 overlapMs < chunkDurationMs。
 */
data class VideoAudioRequest(
    val uri: String,
    val trackIndex: Int? = null,
    val startMs: Long = 0,
    val endMs: Long? = null,
    val sampleRate: Int = 16_000,
    val channels: Int = 1,
    val encoding: String = PCM_S16LE,
    val chunkDurationMs: Long = 30_000,
    val overlapMs: Long = 0,
)

/**
 * 一段解码后的 PCM 音频。
 *
 * [sampleCount] 按声道计，即每声道的采样点数（帧数）；[data] 为交错排列的 PCM_S16LE 字节，
 * 长度为 sampleCount * channels * 2。[startMs] / [endMs] 是相对原媒体的绝对时间。
 */
data class AudioChunk(
    val index: Int,
    val trackIndex: Int,
    val sampleRate: Int,
    val channels: Int,
    val startMs: Long,
    val endMs: Long,
    val sampleCount: Long,
    val data: ByteArray,
    val encoding: String,
    val isLast: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioChunk) return false
        return index == other.index &&
            trackIndex == other.trackIndex &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            startMs == other.startMs &&
            endMs == other.endMs &&
            sampleCount == other.sampleCount &&
            data.contentEquals(other.data) &&
            encoding == other.encoding &&
            isLast == other.isLast
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + trackIndex
        result = 31 * result + sampleRate
        result = 31 * result + channels
        result = 31 * result + startMs.hashCode()
        result = 31 * result + endMs.hashCode()
        result = 31 * result + sampleCount.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + encoding.hashCode()
        result = 31 * result + isLast.hashCode()
        return result
    }
}

/** 可区分的失败原因：权限、资源缺失、URI/参数错误、无音轨、不支持的编码与解码失败。 */
enum class AudioErrorCode {
    INVALID_URI,
    PERMISSION_DENIED,
    NOT_FOUND,
    INVALID_ARGUMENT,
    UNSUPPORTED_ENCODING,
    NO_AUDIO_TRACK,
    DECODE_FAILED,
}

/** 音频列表/提取过程中的可预期失败，携带稳定的 [code] 供调用方分支处理。 */
class AudioExtractionException(
    val code: AudioErrorCode,
    detail: String,
    cause: Throwable? = null,
) : Exception(detail, cause) {
    override fun toString(): String = "AudioExtractionException($code): ${message.orEmpty()}"
}
