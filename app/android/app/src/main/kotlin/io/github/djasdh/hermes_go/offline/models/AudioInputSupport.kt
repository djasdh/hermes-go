package io.github.djasdh.hermes_go.offline.models

/** M01 音频输入，[data] 为交错排列的未压缩 PCM 原始字节。 */
data class AudioInput(
    val data: ByteArray,
    val sampleRate: Int,
    val channels: Int,
    val encoding: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioInput) return false
        return data.contentEquals(other.data) &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            encoding == other.encoding
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channels
        result = 31 * result + encoding.hashCode()
        return result
    }
}

/** LiteRT-LM 嵌入引擎的音频输入要求 WAV，因此这里把原始 PCM 封装为内存 WAV。 */
internal object PcmWav {
    const val PCM_S16LE = "PCM_S16LE"
    const val PCM_FLOAT32LE = "PCM_FLOAT32LE"

    const val MAX_AUDIO_BYTES = 128 * 1024 * 1024
    const val MIN_SAMPLE_RATE = 8_000
    const val MAX_SAMPLE_RATE = 384_000
    const val MAX_CHANNELS = 8

    /** 校验参数并把 PCM 包装成带 44 字节 RIFF/WAVE 头的完整字节，不修改输入数组。 */
    fun encode(input: AudioInput): ByteArray {
        val encoding = input.encoding.trim().uppercase()
        val (formatTag, bitsPerSample) = when (encoding) {
            PCM_S16LE -> 1 to 16
            PCM_FLOAT32LE -> 3 to 32
            else -> throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "不支持的音频编码：${input.encoding}，仅支持 $PCM_S16LE / $PCM_FLOAT32LE",
            )
        }
        if (input.sampleRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "sampleRate 必须在 $MIN_SAMPLE_RATE..$MAX_SAMPLE_RATE 范围内",
            )
        }
        if (input.channels !in 1..MAX_CHANNELS) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "channels 必须在 1..$MAX_CHANNELS 范围内",
            )
        }
        if (input.data.isEmpty()) {
            throw OfflineModelException(OfflineModelErrorCode.DECODE_FAILED, "音频数据为空")
        }
        if (input.data.size > MAX_AUDIO_BYTES) {
            throw OfflineModelException(
                OfflineModelErrorCode.INVALID_ARGUMENT,
                "音频数据超过 ${MAX_AUDIO_BYTES / (1024 * 1024)} MiB 上限",
            )
        }
        val bytesPerSample = bitsPerSample / 8
        val blockAlign = input.channels * bytesPerSample
        if (input.data.size % blockAlign != 0) {
            throw OfflineModelException(
                OfflineModelErrorCode.DECODE_FAILED,
                "PCM 字节数不是帧对齐（blockAlign=$blockAlign）的整数倍",
            )
        }
        if (input.data.size > Int.MAX_VALUE - 44) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "音频数据过大")
        }
        val byteRate = input.sampleRate.toLong() * blockAlign
        if (byteRate > Int.MAX_VALUE) {
            throw OfflineModelException(OfflineModelErrorCode.INVALID_ARGUMENT, "音频参数超出 WAV 上限")
        }
        val out = ByteArray(44 + input.data.size)
        var offset = 0
        fun ascii(text: String) {
            for (char in text) out[offset++] = char.code.toByte()
        }
        fun intLe(value: Int) {
            out[offset++] = (value and 0xff).toByte()
            out[offset++] = ((value ushr 8) and 0xff).toByte()
            out[offset++] = ((value ushr 16) and 0xff).toByte()
            out[offset++] = ((value ushr 24) and 0xff).toByte()
        }
        fun shortLe(value: Int) {
            out[offset++] = (value and 0xff).toByte()
            out[offset++] = ((value ushr 8) and 0xff).toByte()
        }
        ascii("RIFF")
        intLe(36 + input.data.size)
        ascii("WAVE")
        ascii("fmt ")
        intLe(16)
        shortLe(formatTag)
        shortLe(input.channels)
        intLe(input.sampleRate)
        intLe(byteRate.toInt())
        shortLe(blockAlign)
        shortLe(bitsPerSample)
        ascii("data")
        intLe(input.data.size)
        input.data.copyInto(out, destinationOffset = 44)
        return out
    }
}
