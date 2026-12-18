package io.github.djasdh.hermes_go.offline.audio

import kotlin.math.roundToInt

/**
 * 把解码器输出的 PCM_S16LE 转成请求的采样率与声道数。
 *
 * 声道转换先做（单声道取各声道平均，多声道输出时单声道复制，其余按声道对应复制），
 * 再用带连续相位的线性插值重采样；可跨多次 [convert] 调用保持相位连续。
 * 实例按“每次提取独立创建”，不共享任何全局状态。
 */
internal class PcmConverter(
    private val sourceSampleRate: Int,
    private val sourceChannels: Int,
    private val targetSampleRate: Int,
    private val targetChannels: Int,
) {
    init {
        require(sourceSampleRate > 0 && targetSampleRate > 0) { "采样率必须大于 0" }
        require(sourceChannels > 0 && targetChannels > 0) { "声道数必须大于 0" }
    }

    private val ratio: Double = sourceSampleRate.toDouble() / targetSampleRate.toDouble()
    private var pending: ShortArray = ShortArray(0)
    private var pendingFrames: Int = 0
    private var position: Double = 0.0

    /** 转换 [input] 中的 [frameCount] 帧（交错排列），返回目标声道/采样率下的交错样本。 */
    fun convert(input: ShortArray, frameCount: Int): ShortArray {
        require(frameCount >= 0) { "frameCount 不能为负数" }
        require(input.size >= frameCount * sourceChannels) { "输入样本数不足" }
        if (frameCount == 0) return ShortArray(0)
        val channelConverted = convertChannels(input, frameCount)
        if (sourceSampleRate == targetSampleRate) return channelConverted
        return resample(channelConverted, frameCount)
    }

    private fun convertChannels(input: ShortArray, frameCount: Int): ShortArray {
        val output = ShortArray(frameCount * targetChannels)
        for (frame in 0 until frameCount) {
            val srcBase = frame * sourceChannels
            val dstBase = frame * targetChannels
            when {
                sourceChannels == targetChannels -> {
                    input.copyInto(output, dstBase, srcBase, srcBase + sourceChannels)
                }
                sourceChannels == 1 -> {
                    val value = input[srcBase]
                    for (channel in 0 until targetChannels) output[dstBase + channel] = value
                }
                targetChannels == 1 -> {
                    var sum = 0
                    for (channel in 0 until sourceChannels) sum += input[srcBase + channel]
                    output[dstBase] = (sum / sourceChannels).coerceIn(-32768, 32767).toShort()
                }
                else -> {
                    for (channel in 0 until targetChannels) {
                        output[dstBase + channel] =
                            if (channel < sourceChannels) input[srcBase + channel] else 0
                    }
                }
            }
        }
        return output
    }

    private fun resample(frames: ShortArray, frameCount: Int): ShortArray {
        val totalFrames = pendingFrames + frameCount
        val combined = ShortArray(totalFrames * targetChannels)
        if (pendingFrames > 0) {
            pending.copyInto(combined, 0, 0, pendingFrames * targetChannels)
        }
        frames.copyInto(combined, pendingFrames * targetChannels, 0, frameCount * targetChannels)

        val estimatedFrames = (totalFrames / ratio).toInt().coerceAtLeast(1) + 2
        val builder = ShortArrayBuilder(estimatedFrames * targetChannels)
        val lastIndex = totalFrames - 1
        while (position <= lastIndex.toDouble() + 1e-9) {
            val left = position.toInt().coerceIn(0, lastIndex)
            val fraction = position - left
            val right = if (left + 1 < totalFrames) left + 1 else left
            if (fraction <= 1e-9 || left == right) {
                val base = left * targetChannels
                for (channel in 0 until targetChannels) {
                    builder.add(combined[base + channel].toInt())
                }
            } else {
                val leftBase = left * targetChannels
                val rightBase = right * targetChannels
                for (channel in 0 until targetChannels) {
                    val a = combined[leftBase + channel].toInt()
                    val b = combined[rightBase + channel].toInt()
                    builder.add((a + (b - a) * fraction).roundToInt())
                }
            }
            position += ratio
        }

        val drop = minOf(position.toInt().coerceAtLeast(0), totalFrames)
        if (drop > 0) {
            val keepFrames = totalFrames - drop
            pending = ShortArray(keepFrames * targetChannels)
            if (keepFrames > 0) {
                combined.copyInto(
                    pending,
                    0,
                    drop * targetChannels,
                    totalFrames * targetChannels,
                )
            }
            pendingFrames = keepFrames
            position -= drop
        } else {
            pending = combined
            pendingFrames = totalFrames
        }
        return builder.toArray()
    }
}

/**
 * 按时间窗口把连续的目标 PCM 帧切成 [AudioChunk]。
 *
 * 窗口以请求时间轴为准：第 k 段起点为 k * (chunkDurationMs - overlapMs)，
 * 终点为 min(起点 + chunkDurationMs, endMs)。声道内样本按帧计数，
 * 最后一段保留实际解码到的尾段并标 isLast=true。
 * 为了在流式 EOS 时正确判断最后一段，完整窗口会等到确认后面还有帧或收到 finish() 才发出。
 */
internal class AudioChunkAccumulator(
    private val trackIndex: Int,
    private val sampleRate: Int,
    private val channels: Int,
    private val encoding: String,
    private val startMs: Long,
    private val endMs: Long?,
    private val chunkDurationMs: Long,
    private val overlapMs: Long,
) {
    private val stepMs: Long = chunkDurationMs - overlapMs
    private var buffer: ShortArray = ShortArray(0)
    private var bufferStartFrame: Long = 0
    private var totalFrames: Long = 0
    private var windowIndex: Int = 0
    private var done: Boolean = false

    val isDone: Boolean get() = done

    /** 追加交错 PCM 帧，返回当前已经可以确定并输出的分段。 */
    fun append(pcm: ShortArray, frameCount: Int): List<AudioChunk> {
        if (done || frameCount <= 0) return emptyList()
        require(pcm.size.toLong() >= frameCount.toLong() * channels) { "PCM 样本数不足" }

        var acceptedFrames = frameCount
        if (endMs != null) {
            val maxFrames = msToFramesCeil(endMs - startMs, sampleRate)
            val remaining = maxFrames - totalFrames
            acceptedFrames = if (remaining <= 0) 0 else minOf(frameCount.toLong(), remaining).toInt()
        }
        if (acceptedFrames > 0) appendFrames(pcm, acceptedFrames)

        val emitted = ArrayList<AudioChunk>(2)
        emitAvailable(finishing = false, out = emitted)
        return emitted
    }

    /** EOS 时调用：输出实际尾段并标记最后一段；没有数据时返回空列表。 */
    fun finish(): List<AudioChunk> {
        if (done) return emptyList()
        val emitted = ArrayList<AudioChunk>(1)
        emitAvailable(finishing = true, out = emitted)
        done = true
        return emitted
    }

    private fun appendFrames(pcm: ShortArray, frames: Int) {
        val existingFrames = totalFrames - bufferStartFrame
        val existingSamples = (existingFrames * channels).toInt()
        val newSamples = frames * channels
        val required = existingSamples + newSamples
        if (required > buffer.size) {
            val capacity = maxOf(buffer.size * 2, required, 16)
            buffer = buffer.copyOf(capacity)
        }
        pcm.copyInto(buffer, existingSamples, 0, newSamples)
        totalFrames += frames
    }

    private fun dropBefore(frame: Long) {
        if (frame <= bufferStartFrame) return
        val currentFrames = totalFrames - bufferStartFrame
        val dropFrames = minOf(frame - bufferStartFrame, currentFrames)
        if (dropFrames <= 0) return
        val dropSamples = (dropFrames * channels).toInt()
        val keptSamples = ((currentFrames - dropFrames) * channels).toInt()
        if (keptSamples > 0) {
            buffer.copyInto(buffer, 0, dropSamples, dropSamples + keptSamples)
        }
        bufferStartFrame += dropFrames
    }

    private fun emitAvailable(finishing: Boolean, out: MutableList<AudioChunk>) {
        if (done) return
        val maxFrames = endMs?.let { msToFramesCeil(it - startMs, sampleRate) }
        while (true) {
            val startOffsetMs = windowIndex.toLong() * stepMs
            val windowStartFrame = msToFramesCeil(startOffsetMs, sampleRate)
            if (maxFrames != null && windowStartFrame >= maxFrames) {
                done = true
                return
            }

            val chunkEndOffsetMs = if (endMs != null) {
                minOf(safeAdd(startOffsetMs, chunkDurationMs), endMs - startMs)
            } else {
                safeAdd(startOffsetMs, chunkDurationMs)
            }
            val windowEndFrame = msToFramesCeil(chunkEndOffsetMs, sampleRate)

            if (finishing) {
                if (totalFrames > windowStartFrame) {
                    val endFrame = if (maxFrames != null) minOf(totalFrames, maxFrames) else totalFrames
                    if (endFrame > windowStartFrame) {
                        emitChunk(windowIndex, windowStartFrame, endFrame, isLast = true, out = out)
                    }
                }
                done = true
                return
            }

            if (maxFrames != null && windowEndFrame >= maxFrames) {
                if (totalFrames >= maxFrames) {
                    if (maxFrames > windowStartFrame) {
                        emitChunk(windowIndex, windowStartFrame, maxFrames, isLast = true, out = out)
                    }
                    done = true
                }
                return
            }

            // 只有确认窗口结束位置之后还有帧，才能把当前段判为非最后一段。
            if (totalFrames > windowEndFrame) {
                emitChunk(windowIndex, windowStartFrame, windowEndFrame, isLast = false, out = out)
                windowIndex++
                continue
            }
            return
        }
    }

    private fun emitChunk(
        index: Int,
        startFrame: Long,
        endFrame: Long,
        isLast: Boolean,
        out: MutableList<AudioChunk>,
    ) {
        val frames = endFrame - startFrame
        if (frames <= 0) return
        dropBefore(startFrame)
        val offsetFrames = (startFrame - bufferStartFrame).toInt()
        val samples = (frames * channels).toInt()
        val base = offsetFrames * channels
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = buffer[base + i].toInt()
            data[i * 2] = (value and 0xFF).toByte()
            data[i * 2 + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        val chunkStartMs = startMs + index.toLong() * stepMs
        val chunkEndMs = chunkStartMs + frames * 1_000L / sampleRate
        out.add(
            AudioChunk(
                index = index,
                trackIndex = trackIndex,
                sampleRate = sampleRate,
                channels = channels,
                startMs = chunkStartMs,
                endMs = chunkEndMs,
                sampleCount = frames,
                data = data,
                encoding = encoding,
                isLast = isLast,
            ),
        )
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}

private class ShortArrayBuilder(initialCapacity: Int) {
    private var data = ShortArray(maxOf(initialCapacity, 16))
    private var size = 0

    fun add(value: Int) {
        if (size == data.size) data = data.copyOf(maxOf(data.size * 2, size + 1))
        data[size++] = value.coerceIn(-32768, 32767).toShort()
    }

    fun toArray(): ShortArray = data.copyOf(size)
}
