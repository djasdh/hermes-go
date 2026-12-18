package io.github.djasdh.hermes_go.offline.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * M06 视频声音：读取本地授权媒体 URI 的音轨列表，并按时间窗口流式解码为 PCM。
 *
 * 只持有调用方显式传入的 [Context] 作为 Android 资源入口，不保存跨调用状态、缓存或连接。
 * 每次 [listTracks] / [extract] 独立打开并释放 MediaExtractor / MediaCodec；
 * [extract] 返回的流由接收方负责 close（推荐 use），结束、失败或提前关闭都会释放资源。
 */
class VideoAudioExtractor(
    private val context: Context,
) {
    /**
     * 列出媒体中的音轨。媒体没有音轨时返回空列表；无法访问或无权限时抛出 [AudioExtractionException]。
     */
    fun listTracks(uri: String): List<AudioTrackInfo> {
        validateLocalUri(uri)
        var extractor: MediaExtractor? = null
        try {
            val opened = openExtractor(uri)
            extractor = opened
            val tracks = ArrayList<AudioTrackInfo>()
            val count = opened.trackCount
            for (index in 0 until count) {
                val format = opened.getTrackFormat(index)
                readTrackInfo(index, format)?.let { tracks.add(it) }
            }
            return tracks
        } catch (e: AudioExtractionException) {
            throw e
        } catch (e: SecurityException) {
            throw AudioExtractionException(
                AudioErrorCode.PERMISSION_DENIED,
                "没有读取该媒体 URI 的权限：$uri",
                e,
            )
        } catch (e: Exception) {
            throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "读取媒体音轨失败：${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } finally {
            extractor?.safeRelease()
        }
    }

    /**
     * 开始提取视频声音。参数和 URI 在返回流之前立即校验；打开媒体、选择音轨与初始化解码器也在此阶段完成，
     * 因此无音轨、无权限、资源缺失等错误会直接抛出。后续逐段解码由返回的 [AudioChunkStream] 按需推进。
     */
    fun extract(request: VideoAudioRequest): AudioChunkStream {
        validateRequest(request)
        val session = openDecodeSession(request)
        val accumulator = AudioChunkAccumulator(
            trackIndex = session.trackIndex,
            sampleRate = request.sampleRate,
            channels = request.channels,
            encoding = request.encoding,
            startMs = request.startMs,
            endMs = request.endMs,
            chunkDurationMs = request.chunkDurationMs,
            overlapMs = request.overlapMs,
        )
        return AudioChunkStream(session, accumulator)
    }

    private fun openExtractor(uri: String): MediaExtractor {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, Uri.parse(uri), null)
            return extractor
        } catch (e: SecurityException) {
            extractor.safeRelease()
            throw AudioExtractionException(
                AudioErrorCode.PERMISSION_DENIED,
                "没有读取该媒体 URI 的权限：$uri",
                e,
            )
        } catch (e: FileNotFoundException) {
            extractor.safeRelease()
            throw AudioExtractionException(AudioErrorCode.NOT_FOUND, "找不到媒体资源：$uri", e)
        } catch (e: IOException) {
            extractor.safeRelease()
            throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "无法打开媒体资源：$uri",
                e,
            )
        } catch (e: IllegalArgumentException) {
            extractor.safeRelease()
            throw AudioExtractionException(AudioErrorCode.INVALID_URI, "无效的媒体 URI：$uri", e)
        } catch (e: UnsupportedOperationException) {
            extractor.safeRelease()
            throw AudioExtractionException(AudioErrorCode.INVALID_URI, "不支持的媒体 URI：$uri", e)
        }
    }

    private fun openDecodeSession(request: VideoAudioRequest): AudioDecodeSession {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            val opened = openExtractor(request.uri)
            extractor = opened
            val track = findAudioTrack(opened, request.trackIndex)
            opened.selectTrack(track.trackIndex)
            val startUs = request.startMs * 1_000L
            if (startUs > 0) {
                opened.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val created = MediaCodec.createDecoderByType(track.mimeType)
            codec = created
            created.configure(track.format, null, null, 0)
            created.start()
            val session = AudioDecodeSession(opened, created, track, request)
            extractor = null
            codec = null
            return session
        } catch (e: AudioExtractionException) {
            codec?.safeRelease()
            extractor?.safeRelease()
            throw e
        } catch (e: SecurityException) {
            codec?.safeRelease()
            extractor?.safeRelease()
            throw AudioExtractionException(
                AudioErrorCode.PERMISSION_DENIED,
                "没有读取该媒体 URI 的权限：${request.uri}",
                e,
            )
        } catch (e: Exception) {
            codec?.safeRelease()
            extractor?.safeRelease()
            throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "初始化音轨解码失败：${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor, requestedIndex: Int?): SelectedAudioTrack {
        val trackCount = extractor.trackCount
        if (requestedIndex != null) {
            if (requestedIndex < 0 || requestedIndex >= trackCount) {
                throw AudioExtractionException(
                    AudioErrorCode.INVALID_ARGUMENT,
                    "trackIndex 超出范围：$requestedIndex，共 $trackCount 条轨道",
                )
            }
            val format = extractor.getTrackFormat(requestedIndex)
            val info = readTrackInfo(requestedIndex, format)
                ?: throw AudioExtractionException(
                    AudioErrorCode.NO_AUDIO_TRACK,
                    "轨道 $requestedIndex 不是音轨",
                )
            return SelectedAudioTrack(requestedIndex, format, info.mimeType)
        }
        for (index in 0 until trackCount) {
            val format = extractor.getTrackFormat(index)
            val info = readTrackInfo(index, format)
            if (info != null) {
                return SelectedAudioTrack(index, format, info.mimeType)
            }
        }
        throw AudioExtractionException(AudioErrorCode.NO_AUDIO_TRACK, "媒体不包含音轨")
    }
}

/** 流式音频分段读取器。实现 [Iterator] 与 [Closeable]，由接收者负责关闭。 */
class AudioChunkStream internal constructor(
    private val session: AudioDecodeSession,
    private val accumulator: AudioChunkAccumulator,
) : Iterator<AudioChunk>, Closeable {
    private val ready = ArrayDeque<AudioChunk>()
    private var peeked: AudioChunk? = null
    private var exhausted = false
    private var closed = false

    /** 支持直接 `for (chunk in stream)`；每个流只能消费一次。 */
    operator fun iterator(): Iterator<AudioChunk> = this

    override fun hasNext(): Boolean {
        if (peeked == null) peeked = fetch()
        return peeked != null
    }

    override fun next(): AudioChunk {
        val chunk = peeked ?: fetch() ?: throw NoSuchElementException("音频分段流已结束")
        peeked = null
        return chunk
    }

    private fun fetch(): AudioChunk? {
        if (closed) return null
        try {
            while (ready.isEmpty()) {
                if (exhausted) return null
                if (accumulator.isDone) {
                    exhausted = true
                    releaseResources()
                    return null
                }
                val more = session.pump { pcm, frames ->
                    val emitted = accumulator.append(pcm, frames)
                    for (chunk in emitted) ready.addLast(chunk)
                }
                if (!more) {
                    for (chunk in accumulator.finish()) ready.addLast(chunk)
                    exhausted = true
                    releaseResources()
                    break
                }
                if (accumulator.isDone) {
                    exhausted = true
                    releaseResources()
                    break
                }
            }
        } catch (e: Throwable) {
            releaseResources()
            exhausted = true
            closed = true
            ready.clear()
            if (e is Error) throw e
            throw mapStreamFailure(e)
        }
        return ready.removeFirstOrNull()
    }

    private fun releaseResources() {
        session.close()
    }

    /** 消费者提前停止或异常退出时关闭解码器与媒体提取器；可重复调用。 */
    override fun close() {
        if (closed) return
        closed = true
        exhausted = true
        peeked = null
        ready.clear()
        releaseResources()
    }

    private fun mapStreamFailure(error: Throwable): AudioExtractionException = when (error) {
        is AudioExtractionException -> error
        is SecurityException -> AudioExtractionException(
            AudioErrorCode.PERMISSION_DENIED,
            "读取媒体时权限不足：${error.message.orEmpty()}",
            error,
        )
        else -> AudioExtractionException(
            AudioErrorCode.DECODE_FAILED,
            "音轨解码失败：${error.message ?: error.javaClass.simpleName}",
            error,
        )
    }
}

/** 一次提取独占的解码会话，保存的均是该次提取的状态，close 后全部资源释放。 */
internal class AudioDecodeSession(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    private val track: SelectedAudioTrack,
    private val request: VideoAudioRequest,
) {
    val trackIndex: Int = track.trackIndex
    private val startUs: Long = request.startMs * 1_000L
    private val endUs: Long? = request.endMs?.times(1_000L)
    private val bufferInfo = MediaCodec.BufferInfo()
    private var inputEOS = false
    private var outputEOS = false
    private var released = false
    private var lastProgressNanos = System.nanoTime()

    private var outputSampleRate: Int = track.format.optInt(MediaFormat.KEY_SAMPLE_RATE) ?: 0
    private var outputChannels: Int = track.format.optInt(MediaFormat.KEY_CHANNEL_COUNT) ?: 0
    private var pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var converter: PcmConverter? = null
    private var converterSourceRate: Int = 0
    private var converterSourceChannels: Int = 0

    /**
     * 推进一次解码循环：尽量送入一个输入包并取出一个输出缓冲或格式变化。
     * 返回 true 表示还可以继续读取；返回 false 表示解码器已经输出 EOS。
     */
    fun pump(onFrames: (ShortArray, Int) -> Unit): Boolean {
        if (released || outputEOS) return false
        var progressed = false

        if (!inputEOS) {
            val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex)
                    ?: throw AudioExtractionException(AudioErrorCode.DECODE_FAILED, "解码器未返回输入缓冲区")
                inputBuffer.clear()
                val reachedEnd = endUs != null && extractor.sampleTime >= endUs
                if (reachedEnd) {
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        0L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    inputEOS = true
                } else {
                    val size = extractor.readSampleData(inputBuffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputEOS = true
                    } else {
                        val sampleTimeUs = extractor.sampleTime
                        val sampleFlags = extractor.sampleFlags
                        val codecFlags =
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else {
                                0
                            }
                        codec.queueInputBuffer(inputIndex, 0, size, sampleTimeUs, codecFlags)
                        extractor.advance()
                    }
                }
                progressed = true
            }
        }

        val outputIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
        when {
            outputIndex >= 0 -> {
                try {
                    if (bufferInfo.size > 0) {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null) {
                            processOutputBuffer(outputBuffer, bufferInfo, onFrames)
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(outputIndex, false)
                }
                progressed = true
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputEOS = true
                    return false
                }
            }
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                updateOutputFormat(codec.outputFormat)
                progressed = true
            }
            outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                progressed = true
            }
            outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                // 继续循环，等待解码器输出或超时保护触发。
            }
            else -> throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "解码器返回未知状态：$outputIndex",
            )
        }

        val now = System.nanoTime()
        if (progressed) {
            lastProgressNanos = now
        } else if (now - lastProgressNanos > STALL_TIMEOUT_NANOS) {
            throw AudioExtractionException(AudioErrorCode.DECODE_FAILED, "音轨解码超时")
        }
        return !outputEOS
    }

    private fun updateOutputFormat(format: MediaFormat) {
        val rate = format.optInt(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.optInt(MediaFormat.KEY_CHANNEL_COUNT)
        if (rate != null && rate > 0) outputSampleRate = rate
        if (channels != null && channels > 0) outputChannels = channels
        pcmEncoding = format.optInt(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT
        ensureConverter()
    }

    private fun ensureConverter() {
        if (outputSampleRate <= 0 || outputChannels <= 0) {
            throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "解码器未提供有效的音频采样率或声道数",
            )
        }
        if (converter == null ||
            converterSourceRate != outputSampleRate ||
            converterSourceChannels != outputChannels
        ) {
            converter = PcmConverter(
                sourceSampleRate = outputSampleRate,
                sourceChannels = outputChannels,
                targetSampleRate = request.sampleRate,
                targetChannels = request.channels,
            )
            converterSourceRate = outputSampleRate
            converterSourceChannels = outputChannels
        }
    }

    private fun processOutputBuffer(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        onFrames: (ShortArray, Int) -> Unit,
    ) {
        ensureConverter()
        val rate = outputSampleRate
        val channels = outputChannels
        val bytesPerSample = when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> throw AudioExtractionException(
                AudioErrorCode.DECODE_FAILED,
                "不支持的解码输出 PCM 编码：$pcmEncoding",
            )
        }
        val bytesPerFrame = bytesPerSample * channels
        val frameCount = info.size / bytesPerFrame
        if (frameCount <= 0) return

        val ptsUs = info.presentationTimeUs
        val keepStart = if (ptsUs < startUs) {
            minOf(usToFramesCeil(startUs - ptsUs, rate), frameCount.toLong()).toInt()
        } else {
            0
        }
        val keepEnd = if (endUs == null) {
            frameCount
        } else {
            val deltaUs = endUs - ptsUs
            if (deltaUs <= 0) 0 else minOf(usToFramesCeil(deltaUs, rate), frameCount.toLong()).toInt()
        }
        if (keepEnd <= keepStart) return

        val keptFrames = keepEnd - keepStart
        val source = ShortArray(keptFrames * channels)
        val duplicate = buffer.duplicate()
        duplicate.order(ByteOrder.LITTLE_ENDIAN)
        duplicate.position(info.offset)
        duplicate.limit(info.offset + info.size)
        duplicate.position(info.offset + keepStart * channels * bytesPerSample)

        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val shortBuffer = duplicate.asShortBuffer()
                shortBuffer.get(source, 0, source.size)
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floatBuffer = duplicate.asFloatBuffer()
                for (index in source.indices) {
                    val value = floatBuffer.get()
                    val clamped = if (value.isNaN()) 0f else value.coerceIn(-1f, 1f)
                    source[index] = (clamped * 32767f).roundToInt()
                        .coerceIn(-32768, 32767)
                        .toShort()
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (index in source.indices) {
                    val unsigned = duplicate.get().toInt() and 0xFF
                    source[index] = ((unsigned - 128) shl 8).toShort()
                }
            }
        }

        val target = converter!!.convert(source, keptFrames)
        val targetFrames = target.size / request.channels
        if (targetFrames > 0) onFrames(target, targetFrames)
    }

    /** 释放 MediaCodec 与 MediaExtractor；可重复调用，也用于提前取消。 */
    fun close() {
        if (released) return
        released = true
        codec.safeRelease()
        extractor.safeRelease()
    }
}

internal data class SelectedAudioTrack(
    val trackIndex: Int,
    val format: MediaFormat,
    val mimeType: String,
)

private fun readTrackInfo(trackIndex: Int, format: MediaFormat): AudioTrackInfo? =
    buildAudioTrackInfo(
        trackIndex = trackIndex,
        mimeType = format.optString(MediaFormat.KEY_MIME),
        language = format.optString(MediaFormat.KEY_LANGUAGE),
        sampleRate = format.optInt(MediaFormat.KEY_SAMPLE_RATE),
        channels = format.optInt(MediaFormat.KEY_CHANNEL_COUNT),
        bitrate = format.optInt(MediaFormat.KEY_BIT_RATE),
        durationUs = format.optLong(MediaFormat.KEY_DURATION),
    )

private fun MediaFormat.optString(key: String): String? {
    if (!containsKey(key)) return null
    return try {
        getString(key)
    } catch (_: Exception) {
        null
    }
}

private fun MediaFormat.optInt(key: String): Int? {
    if (!containsKey(key)) return null
    return try {
        getInteger(key)
    } catch (_: Exception) {
        null
    }
}

private fun MediaFormat.optLong(key: String): Long? {
    if (!containsKey(key)) return null
    return try {
        getLong(key)
    } catch (_: Exception) {
        null
    }
}

private fun MediaExtractor.safeRelease() {
    try {
        release()
    } catch (_: Throwable) {
        // 释放失败不影响调用方已经拿到的结果或原始异常。
    }
}

private fun MediaCodec.safeRelease() {
    try {
        release()
    } catch (_: Throwable) {
        // 释放失败不影响调用方已经拿到的结果或原始异常。
    }
}

private const val DEQUEUE_TIMEOUT_US = 10_000L
private const val STALL_TIMEOUT_NANOS = 30_000_000_000L
