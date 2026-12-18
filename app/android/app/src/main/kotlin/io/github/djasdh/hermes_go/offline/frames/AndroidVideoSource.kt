package io.github.djasdh.hermes_go.offline.frames

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * 基于 Android 原生 MediaExtractor + MediaCodec 的视频画面实现。
 *
 * 每个调用独立打开 Extractor 与解码器，在结束、失败或关闭时释放；
 * 不持有跨调用的连接、缓存或状态。
 */
internal class AndroidFrameSource : FrameSource<Context> {
    override fun getInfo(context: Context, uri: String): VideoInfo {
        val extractor = openExtractor(context, uri)
        try {
            return readVideoInfo(context, uri, extractor)
        } catch (error: FrameException) {
            throw error
        } catch (error: Exception) {
            throw FramePolicy.mapError(error, opening = true)
        } finally {
            releaseQuietly { extractor.release() }
        }
    }

    override fun getFrame(
        context: Context,
        uri: String,
        positionMs: Long,
        options: FrameOptions,
    ): VideoFrame {
        val decoder = openDecoder(context, uri)
        try {
            if (decoder.durationMs > 0 && positionMs >= decoder.durationMs) {
                throw FrameException(FrameError.INVALID_ARGUMENT, "positionMs 超出视频时长")
            }
            return try {
                decodeSingleFrame(decoder, positionMs, options)
            } catch (error: FrameException) {
                throw error
            } catch (error: Exception) {
                throw FramePolicy.mapError(error)
            }
        } finally {
            decoder.close()
        }
    }

    override fun extract(
        context: Context,
        uri: String,
        plan: ExtractPlan,
        options: FrameOptions,
    ): RawFrameStream {
        val decoder = openDecoder(context, uri)
        try {
            decoder.seekTo(plan.startMs)
            return AndroidRawFrameStream(decoder, plan, options)
        } catch (error: Exception) {
            decoder.close()
            throw FramePolicy.mapError(error)
        }
    }

    private fun readVideoInfo(context: Context, uri: String, extractor: MediaExtractor): VideoInfo {
        val selection = selectTracks(extractor)
        val format = selection.videoFormat
        var width = format.optInt(MediaFormat.KEY_WIDTH) ?: 0
        var height = format.optInt(MediaFormat.KEY_HEIGHT) ?: 0
        var durationMs = selection.durationMs
        var rotation = selection.rotationDegrees

        // 部分容器不提供完整轨道格式，退回系统元数据读取器补全。
        if (width <= 0 || height <= 0 || durationMs <= 0) {
            val metadata = readRetrieverMetadata(context, uri)
            if (metadata != null) {
                if (width <= 0) width = metadata.width
                if (height <= 0) height = metadata.height
                if (durationMs <= 0) durationMs = metadata.durationMs
                if (rotation == 0) rotation = FramePolicy.normalizeRotation(metadata.rotation)
            }
        }
        if (durationMs < 0) durationMs = 0
        val frameRate = format.optFloat(MediaFormat.KEY_FRAME_RATE)
            ?.takeIf { it.isFinite() && it > 0f }
        return VideoInfo(
            durationMs = durationMs,
            width = width,
            height = height,
            rotationDegrees = rotation,
            audioTrackCount = selection.audioTrackCount,
            frameRate = frameRate,
            videoCodec = format.optString(MediaFormat.KEY_MIME)?.takeIf { it.isNotBlank() },
            hasAudio = selection.audioTrackCount > 0,
        )
    }

    private fun selectTracks(extractor: MediaExtractor): TrackSelection {
        var videoTrackIndex = -1
        var videoFormat: MediaFormat? = null
        var audioTrackCount = 0
        var durationUs = 0L
        for (index in 0 until extractor.trackCount) {
            val format = try {
                extractor.getTrackFormat(index)
            } catch (_: Exception) {
                continue
            }
            val mime = format.optString(MediaFormat.KEY_MIME).orEmpty()
            val trackDurationUs = format.optLong(MediaFormat.KEY_DURATION) ?: 0L
            if (trackDurationUs > durationUs) durationUs = trackDurationUs
            if (mime.startsWith("video/") && videoTrackIndex < 0) {
                videoTrackIndex = index
                videoFormat = format
            } else if (mime.startsWith("audio/")) {
                audioTrackCount++
            }
        }
        val selectedFormat = videoFormat
            ?: throw FrameException(FrameError.NOT_FOUND, "未找到视频轨道")
        val rotation = FramePolicy.normalizeRotation(selectedFormat.optInt("rotation-degrees") ?: 0)
        return TrackSelection(
            videoTrackIndex = videoTrackIndex,
            videoFormat = selectedFormat,
            audioTrackCount = audioTrackCount,
            durationMs = durationUs / 1000,
            rotationDegrees = rotation,
        )
    }

    private data class TrackSelection(
        val videoTrackIndex: Int,
        val videoFormat: MediaFormat,
        val audioTrackCount: Int,
        val durationMs: Long,
        val rotationDegrees: Int,
    )

    private data class RetrieverMetadata(
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val rotation: Int,
    )

    private fun readRetrieverMetadata(context: Context, uri: String): RetrieverMetadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(uri))
            RetrieverMetadata(
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0,
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0,
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L,
                rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0,
            )
        } catch (_: Exception) {
            null
        } finally {
            releaseQuietly { retriever.release() }
        }
    }

    private fun openExtractor(context: Context, uri: String): MediaExtractor {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, Uri.parse(uri), null)
            extractor
        } catch (error: Exception) {
            releaseQuietly { extractor.release() }
            throw FramePolicy.mapError(error, opening = true)
        }
    }

    private fun openDecoder(context: Context, uri: String): AndroidVideoDecoder {
        val extractor = openExtractor(context, uri)
        var codec: MediaCodec? = null
        return try {
            val selection = selectTracks(extractor)
            val format = selection.videoFormat
            val mime = format.optString(MediaFormat.KEY_MIME)
                ?: throw FrameException(FrameError.UNSUPPORTED_FORMAT, "视频轨道缺少 MIME 类型")
            extractor.selectTrack(selection.videoTrackIndex)
            val created = try {
                MediaCodec.createDecoderByType(mime)
            } catch (error: IOException) {
                throw FrameException(FrameError.UNSUPPORTED_FORMAT, "系统不支持该视频编码：$mime", error)
            }
            codec = created
            try {
                created.configure(format, null, null, 0)
                created.start()
            } catch (error: Exception) {
                throw FramePolicy.mapError(error)
            }
            val width = format.optInt(MediaFormat.KEY_WIDTH) ?: 0
            val height = format.optInt(MediaFormat.KEY_HEIGHT) ?: 0
            if (width <= 0 || height <= 0) {
                throw FrameException(FrameError.DECODE_FAILED, "视频轨道尺寸无效")
            }
            val decoder = AndroidVideoDecoder(
                extractor = extractor,
                codec = created,
                initialWidth = width,
                initialHeight = height,
                rotationDegrees = selection.rotationDegrees,
                durationMs = selection.durationMs,
            )
            decoder.tryRefreshOutputFormat()
            decoder
        } catch (error: Exception) {
            val created = codec
            if (created != null) releaseQuietly { created.release() }
            releaseQuietly { extractor.release() }
            throw FramePolicy.mapError(error)
        }
    }

    /**
     * 解码单帧：返回请求时间之前最近的一帧；若请求早于首帧则返回首帧。
     * 实际时间戳来自解码输出，不直接回填请求时间。
     */
    private fun decodeSingleFrame(
        decoder: AndroidVideoDecoder,
        positionMs: Long,
        options: FrameOptions,
    ): VideoFrame {
        decoder.seekTo(positionMs)
        var bestBitmap: Bitmap? = null
        var bestTimestampMs = -1L
        var bestKeyFrame = false
        try {
            while (true) {
                val handle = decoder.nextOutput() ?: break
                val acceptable = !options.keyFrameOnly || handle.isKeyFrame
                if (handle.timestampMs <= positionMs) {
                    if (acceptable) {
                        val bitmap = decoder.render(handle)
                        recycleQuietly(bestBitmap)
                        bestBitmap = bitmap
                        bestTimestampMs = handle.timestampMs
                        bestKeyFrame = handle.isKeyFrame
                    } else {
                        decoder.release(handle)
                    }
                } else {
                    if (bestBitmap == null && acceptable) {
                        bestBitmap = decoder.render(handle)
                        bestTimestampMs = handle.timestampMs
                        bestKeyFrame = handle.isKeyFrame
                    } else {
                        decoder.release(handle)
                    }
                    break
                }
            }
            val bitmap = bestBitmap
                ?: throw FrameException(FrameError.DECODE_FAILED, "指定位置没有可解码的视频帧")
            bestBitmap = null
            val encoded = encodeBitmap(bitmap, options, decoder.rotationDegrees)
            return VideoFrame(
                timestampMs = bestTimestampMs,
                requestedMs = positionMs,
                data = encoded.bytes,
                mimeType = options.mimeType,
                width = encoded.width,
                height = encoded.height,
                isKeyFrame = bestKeyFrame,
            )
        } finally {
            recycleQuietly(bestBitmap)
        }
    }
}

/**
 * 单次解码会话，内部持有 Extractor 与 MediaCodec。
 * 仅在 [close] 时释放，且 [close] 可重复调用。
 */
internal class AndroidVideoDecoder(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    initialWidth: Int,
    initialHeight: Int,
    val rotationDegrees: Int,
    val durationMs: Long,
) {
    private var fullWidth = initialWidth
    private var fullHeight = initialHeight
    private var cropLeft = 0
    private var cropTop = 0
    private var outputWidth = initialWidth
    private var outputHeight = initialHeight
    private var colorFormat = 0
    private var inputDone = false
    private var extractorExhausted = false
    private var outputDone = false
    private var closed = false
    private val syncSampleTimes = HashSet<Long>()

    /** 一个尚未释放的解码输出版本；调用方必须 [render] 或 [release]。 */
    class OutputHandle internal constructor(
        internal val index: Int,
        val timestampMs: Long,
        internal val offset: Int,
        internal val size: Int,
        val isKeyFrame: Boolean,
    ) {
        internal var released = false
    }

    /** 尝试读取初始输出格式；若解码器尚未给出输出格式则保持轨道格式尺寸。 */
    fun tryRefreshOutputFormat() {
        try {
            refreshOutputFormat()
        } catch (_: Exception) {
            // 首次输出格式变化时会再次刷新。
        }
    }

    /** 从指定时间所在关键帧开始解码；只在首次投喂输入前调用。 */
    fun seekTo(timeMs: Long) {
        val timeUs = if (timeMs > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else timeMs * 1000L
        try {
            extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
        inputDone = false
        extractorExhausted = false
        outputDone = false
        syncSampleTimes.clear()
    }

    /** 拉取下一个有效解码输出；结束或遇到 EOS 时返回 null。 */
    @Suppress("DEPRECATION")
    fun nextOutput(): OutputHandle? {
        if (outputDone) return null
        var idleAttempts = 0
        while (!outputDone) {
            if (++idleAttempts > MAX_IDLE_ATTEMPTS) {
                throw FrameException(FrameError.DECODE_FAILED, "视频解码超时")
            }
            feedInput()
            val info = MediaCodec.BufferInfo()
            val index = try {
                codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            } catch (error: Exception) {
                throw FramePolicy.mapError(error)
            }
            when (index) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> refreshOutputFormat()
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                else -> {
                    if (index >= 0) {
                        val flags = info.flags
                        val endOfStream = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (endOfStream) outputDone = true
                        val codecConfig = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (info.size > 0 && !codecConfig) {
                            val timestampUs = info.presentationTimeUs
                            val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) ||
                                syncSampleTimes.remove(timestampUs)
                            return OutputHandle(
                                index = index,
                                timestampMs = timestampUs / 1000L,
                                offset = info.offset,
                                size = info.size,
                                isKeyFrame = isKeyFrame,
                            )
                        }
                        releaseOutputBufferQuietly(index)
                    }
                }
            }
        }
        return null
    }

    /** 将输出句柄转换为位图，并在结束时自动释放解码输出缓冲。 */
    fun render(handle: OutputHandle): Bitmap {
        if (handle.released) {
            throw FrameException(FrameError.DECODE_FAILED, "解码输出已被释放")
        }
        var bitmap: Bitmap? = null
        try {
            val image = try {
                codec.getOutputImage(handle.index)
            } catch (_: Exception) {
                null
            }
            if (image != null) {
                try {
                    bitmap = yuvImageToBitmap(image, cropLeft, cropTop, outputWidth, outputHeight)
                } finally {
                    try {
                        image.close()
                    } catch (_: Exception) {
                        // 关闭 Image 失败不覆盖解码结果。
                    }
                }
            } else {
                val buffer = codec.getOutputBuffer(handle.index)
                    ?: throw FrameException(FrameError.DECODE_FAILED, "解码器输出缓冲区不可用")
                bitmap = yuvBufferToBitmap(
                    buffer = buffer,
                    offset = handle.offset,
                    dataSize = handle.size,
                    width = outputWidth,
                    height = outputHeight,
                    colorFormat = colorFormat,
                )
            }
            return bitmap
        } catch (error: FrameException) {
            throw error
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        } finally {
            release(handle)
        }
    }

    /** 丢弃不需要的输出句柄，释放其解码缓冲。 */
    fun release(handle: OutputHandle) {
        if (handle.released) return
        handle.released = true
        releaseOutputBufferQuietly(handle.index)
    }

    /** 释放解码器与提取器资源。 */
    fun close() {
        if (closed) return
        closed = true
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
        try {
            extractor.release()
        } catch (_: Exception) {
        }
    }

    private fun feedInput() {
        if (inputDone) return
        val inputIndex = try {
            codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
        if (inputIndex < 0) return
        val buffer = codec.getInputBuffer(inputIndex)
            ?: throw FrameException(FrameError.DECODE_FAILED, "解码器输入缓冲区不可用")
        val sampleSize = if (extractorExhausted) {
            -1
        } else {
            try {
                extractor.readSampleData(buffer, 0)
            } catch (error: Exception) {
                throw FramePolicy.mapError(error)
            }
        }
        if (sampleSize < 0) {
            try {
                codec.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    0L,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
            } catch (error: Exception) {
                throw FramePolicy.mapError(error)
            }
            inputDone = true
            return
        }
        val sampleTimeUs = extractor.sampleTime
        val isSync = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
        var flags = 0
        if (isSync) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            syncSampleTimes.add(sampleTimeUs)
        }
        try {
            codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, flags)
            if (!extractor.advance()) {
                extractorExhausted = true
            }
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
    }

    private fun refreshOutputFormat() {
        val format = try {
            codec.outputFormat
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
        val width = format.optInt(MediaFormat.KEY_WIDTH) ?: fullWidth
        val height = format.optInt(MediaFormat.KEY_HEIGHT) ?: fullHeight
        if (width > 0) fullWidth = width
        if (height > 0) fullHeight = height
        val left = (format.optInt("crop-left") ?: 0).coerceAtLeast(0)
        val top = (format.optInt("crop-top") ?: 0).coerceAtLeast(0)
        val right = format.optInt("crop-right") ?: (fullWidth - 1)
        val bottom = format.optInt("crop-bottom") ?: (fullHeight - 1)
        cropLeft = left
        cropTop = top
        outputWidth = (right - left + 1).coerceAtLeast(1)
        outputHeight = (bottom - top + 1).coerceAtLeast(1)
        format.optInt(MediaFormat.KEY_COLOR_FORMAT)?.let { colorFormat = it }
    }

    private fun releaseOutputBufferQuietly(index: Int) {
        try {
            codec.releaseOutputBuffer(index, false)
        } catch (_: Exception) {
            // 清理阶段忽略单个输出缓冲释放异常，后续 onError 会体现真正问题。
        }
    }

    private fun yuvImageToBitmap(
        image: Image,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
    ): Bitmap {
        val planes = image.planes
        if (planes.size < 3) {
            throw FrameException(FrameError.DECODE_FAILED, "解码输出不是 YUV 图像")
        }
        val sourceWidth = image.width
        val sourceHeight = image.height
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            throw FrameException(FrameError.DECODE_FAILED, "解码输出尺寸无效")
        }
        val useCrop = cropWidth > 0 && cropHeight > 0 &&
            cropLeft + cropWidth <= sourceWidth && cropTop + cropHeight <= sourceHeight
        val width = if (useCrop) cropWidth else sourceWidth
        val height = if (useCrop) cropHeight else sourceHeight
        val baseX = if (useCrop) cropLeft else 0
        val baseY = if (useCrop) cropTop else 0

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val pixels = IntArray(width * height)
        for (row in 0 until height) {
            val sourceRow = baseY + row
            val yRowOffset = sourceRow * yPlane.rowStride
            val uRowOffset = (sourceRow shr 1) * uPlane.rowStride
            val vRowOffset = (sourceRow shr 1) * vPlane.rowStride
            for (col in 0 until width) {
                val sourceCol = baseX + col
                val y = yBuffer.get(yRowOffset + sourceCol * yPlane.pixelStride).toInt() and 0xFF
                val uvCol = sourceCol shr 1
                val u = uBuffer.get(uRowOffset + uvCol * uPlane.pixelStride).toInt() and 0xFF
                val v = vBuffer.get(vRowOffset + uvCol * vPlane.pixelStride).toInt() and 0xFF
                pixels[row * width + col] = yuvToArgb(y, u, v)
            }
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    @Suppress("DEPRECATION")
    private fun yuvBufferToBitmap(
        buffer: ByteBuffer,
        offset: Int,
        dataSize: Int,
        width: Int,
        height: Int,
        colorFormat: Int,
    ): Bitmap {
        if (width <= 0 || height <= 0) {
            throw FrameException(FrameError.DECODE_FAILED, "解码输出尺寸无效")
        }
        val available = offset + dataSize
        val pixels = IntArray(width * height)
        when (colorFormat) {
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> {
                val uvWidth = (width + 1) / 2
                val uvHeight = (height + 1) / 2
                val ySize = width * height
                val uOffset = offset + ySize
                val vOffset = uOffset + uvWidth * uvHeight
                if (vOffset + uvWidth * uvHeight > available) {
                    throw FrameException(FrameError.DECODE_FAILED, "YUV420 平面数据长度不足")
                }
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        val yIndex = offset + row * width + col
                        val uvIndex = (row shr 1) * uvWidth + (col shr 1)
                        val y = buffer.get(yIndex).toInt() and 0xFF
                        val u = buffer.get(uOffset + uvIndex).toInt() and 0xFF
                        val v = buffer.get(vOffset + uvIndex).toInt() and 0xFF
                        pixels[row * width + col] = yuvToArgb(y, u, v)
                    }
                }
            }
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar -> {
                val ySize = width * height
                val uvOffset = offset + ySize
                val uvWidth = ((width + 1) / 2) * 2
                val uvHeight = (height + 1) / 2
                if (uvOffset + uvWidth * uvHeight > available) {
                    throw FrameException(FrameError.DECODE_FAILED, "YUV420 半平面数据长度不足")
                }
                for (row in 0 until height) {
                    for (col in 0 until width) {
                        val y = buffer.get(offset + row * width + col).toInt() and 0xFF
                        val uvIndex = uvOffset + (row shr 1) * uvWidth + (col shr 1) * 2
                        val u = buffer.get(uvIndex).toInt() and 0xFF
                        val v = buffer.get(uvIndex + 1).toInt() and 0xFF
                        pixels[row * width + col] = yuvToArgb(y, u, v)
                    }
                }
            }
            else -> throw FrameException(
                FrameError.DECODE_FAILED,
                "不支持的解码输出颜色格式：$colorFormat",
            )
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}

/** 逐帧生成的抽帧流；每次只把选中的帧编码为图片，并在结束或关闭时释放解码器。 */
private class AndroidRawFrameStream(
    private val decoder: AndroidVideoDecoder,
    private val plan: ExtractPlan,
    private val options: FrameOptions,
) : RawFrameStream {
    private val requestedIterator = plan.requestedTimes().iterator()
    private var nextRequestedMs: Long? = if (requestedIterator.hasNext()) requestedIterator.next() else null
    private var done = false

    override fun next(): VideoFrame? {
        if (done) return null
        try {
            while (true) {
                val requestedMs = nextRequestedMs
                if (requestedMs == null) {
                    finish()
                    return null
                }
                val handle = decoder.nextOutput()
                if (handle == null) {
                    finish()
                    return null
                }
                val timestampMs = handle.timestampMs
                if (timestampMs >= plan.endMsExclusive) {
                    decoder.release(handle)
                    finish()
                    return null
                }
                val usable = timestampMs >= requestedMs &&
                    timestampMs >= plan.startMs &&
                    (!options.keyFrameOnly || handle.isKeyFrame)
                if (!usable) {
                    decoder.release(handle)
                    continue
                }
                val bitmap = decoder.render(handle)
                val encoded = encodeBitmap(bitmap, options, decoder.rotationDegrees)
                val isKeyFrame = handle.isKeyFrame
                advanceRequestedPast(timestampMs)
                val frame = VideoFrame(
                    timestampMs = timestampMs,
                    requestedMs = requestedMs,
                    data = encoded.bytes,
                    mimeType = options.mimeType,
                    width = encoded.width,
                    height = encoded.height,
                    isKeyFrame = isKeyFrame,
                )
                if (nextRequestedMs == null) finish()
                return frame
            }
        } catch (error: Exception) {
            finish()
            throw if (error is FrameException) error else FramePolicy.mapError(error)
        }
    }

    override fun close() {
        finish()
    }

    /** 跳过被同一实际帧越过的请求时间，避免同一画面重复返回。 */
    private fun advanceRequestedPast(timestampMs: Long) {
        var candidate = nextRequestedMs
        while (candidate != null && candidate <= timestampMs) {
            candidate = if (requestedIterator.hasNext()) requestedIterator.next() else null
        }
        nextRequestedMs = candidate
    }

    private fun finish() {
        if (done) return
        done = true
        decoder.close()
    }
}

internal data class EncodedFrame(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
)

internal fun encodeBitmap(bitmap: Bitmap, options: FrameOptions, rotationDegrees: Int): EncodedFrame {
    var current = bitmap
    try {
        if (options.applyRotation && rotationDegrees != 0) {
            val matrix = android.graphics.Matrix().apply {
                postRotate(rotationDegrees.toFloat())
            }
            val rotated = Bitmap.createBitmap(
                current,
                0,
                0,
                current.width,
                current.height,
                matrix,
                true,
            )
            if (rotated !== current) {
                current.recycle()
                current = rotated
            }
        }
        val (targetWidth, targetHeight) = FramePolicy.scaledSize(
            current.width,
            current.height,
            options.maxWidth,
            options.maxHeight,
        )
        if (targetWidth != current.width || targetHeight != current.height) {
            val scaled = Bitmap.createScaledBitmap(current, targetWidth, targetHeight, true)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }
        }
        val output = ByteArrayOutputStream()
        val quality = options.quality ?: FramePolicy.DEFAULT_QUALITY
        val compressed = try {
            current.compress(compressFormat(options.mimeType), quality, output)
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
        val bytes = output.toByteArray()
        if (!compressed || bytes.isEmpty()) {
            throw FrameException(FrameError.DECODE_FAILED, "视频帧编码失败")
        }
        return EncodedFrame(bytes, current.width, current.height)
    } finally {
        if (!current.isRecycled) current.recycle()
    }
}

private fun compressFormat(mimeType: String): Bitmap.CompressFormat = when (mimeType) {
    "image/jpeg" -> Bitmap.CompressFormat.JPEG
    "image/png" -> Bitmap.CompressFormat.PNG
    "image/webp" -> webpFormat()
    else -> throw FrameException(FrameError.INVALID_ARGUMENT, "不支持的帧图片格式：$mimeType")
}

private fun webpFormat(): Bitmap.CompressFormat =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        @Suppress("DEPRECATION")
        Bitmap.CompressFormat.WEBP
    }

/** 整数 BT.601 YUV 转 ARGB，避免逐像素浮点运算开销。 */
private fun yuvToArgb(y: Int, u: Int, v: Int): Int {
    val yf = (y - 16).coerceAtLeast(0)
    val uf = u - 128
    val vf = v - 128
    val r = ((298 * yf + 409 * vf + 128) shr 8).coerceIn(0, 255)
    val g = ((298 * yf - 100 * uf - 208 * vf + 128) shr 8).coerceIn(0, 255)
    val b = ((298 * yf + 516 * uf + 128) shr 8).coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun recycleQuietly(bitmap: Bitmap?) {
    if (bitmap != null) {
        try {
            if (!bitmap.isRecycled) bitmap.recycle()
        } catch (_: Exception) {
        }
    }
}

private inline fun releaseQuietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}

private fun MediaFormat.optString(key: String): String? = try {
    if (containsKey(key)) getString(key) else null
} catch (_: Exception) {
    null
}

private fun MediaFormat.optInt(key: String): Int? = try {
    if (containsKey(key)) getInteger(key) else null
} catch (_: Exception) {
    null
}

private fun MediaFormat.optLong(key: String): Long? = try {
    if (containsKey(key)) getLong(key) else null
} catch (_: Exception) {
    try {
        if (containsKey(key)) getInteger(key).toLong() else null
    } catch (_: Exception) {
        null
    }
}

private fun MediaFormat.optFloat(key: String): Float? = try {
    if (containsKey(key)) getFloat(key) else null
} catch (_: Exception) {
    try {
        if (containsKey(key)) getInteger(key).toFloat() else null
    } catch (_: Exception) {
        null
    }
}

private const val DEQUEUE_TIMEOUT_US = 10_000L
private const val MAX_IDLE_ATTEMPTS = 1_000
