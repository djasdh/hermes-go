package io.github.djasdh.hermes_go.offline.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAudioContractTest {
    @Test
    fun defaultsMatchContractAndValidRequestPasses() {
        val request = VideoAudioRequest(
            uri = "content://media/external/video/media/42",
            startMs = 0,
            endMs = 30_000,
        )
        assertEquals(16_000, request.sampleRate)
        assertEquals(1, request.channels)
        assertEquals("PCM_S16LE", request.encoding)
        assertEquals(30_000L, request.chunkDurationMs)
        assertEquals(0L, request.overlapMs)
        assertNull(request.trackIndex)
        validateRequest(request)
    }

    @Test
    fun localUriSchemesAcceptedAndRemoteOrMalformedRejected() {
        validateLocalUri("content://media/external/audio/media/1")
        validateLocalUri("file:///storage/emulated/0/Movies/demo.mp4")
        validateLocalUri("android.resource://io.github.djasdh.hermes_go/raw/sample")

        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("   ") }
        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("https://example.com/a.mp4") }
        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("rtsp://example.com/live") }
        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("content://") }
        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("content://media/a b") }
        assertAudioError(AudioErrorCode.INVALID_URI) { validateLocalUri("demo.mp4") }
    }

    @Test
    fun invalidRequestParametersAreRejectedDistinguishably() {
        val base = VideoAudioRequest(
            uri = "content://media/external/video/media/1",
            startMs = 1_000,
            endMs = 5_000,
        )
        validateRequest(base.copy(uri = "file:///tmp/a.mp4", trackIndex = 2))

        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(trackIndex = -1)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(startMs = -1)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(endMs = 1_000)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(endMs = 999)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(sampleRate = 0)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(channels = 0)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(chunkDurationMs = 0)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) { validateRequest(base.copy(overlapMs = -1)) }
        assertAudioError(AudioErrorCode.INVALID_ARGUMENT) {
            validateRequest(base.copy(chunkDurationMs = 1_000, overlapMs = 1_000))
        }
        assertAudioError(AudioErrorCode.UNSUPPORTED_ENCODING) {
            validateRequest(base.copy(encoding = "PCM_F32LE"))
        }
    }

    @Test
    fun audioTrackInfoMappingKeepsOnlyValidAudioFields() {
        val info = buildAudioTrackInfo(
            trackIndex = 3,
            mimeType = "audio/mp4a-latm",
            language = " zh ",
            sampleRate = 44_100,
            channels = 2,
            bitrate = 128_000,
            durationUs = 1_234_567,
        )
        assertNotNull(info)
        assertEquals(3, info!!.trackIndex)
        assertEquals("audio/mp4a-latm", info.mimeType)
        assertEquals("zh", info.language)
        assertEquals(44_100, info.sampleRate)
        assertEquals(2, info.channels)
        assertEquals(128_000, info.bitrate)
        assertEquals(1_234L, info.durationMs)

        assertNull(
            buildAudioTrackInfo(
                trackIndex = 0,
                mimeType = "video/avc",
                language = "und",
                sampleRate = 0,
                channels = 0,
                bitrate = 0,
                durationUs = 0,
            ),
        )
        assertNull(
            buildAudioTrackInfo(
                trackIndex = 0,
                mimeType = "  ",
                language = null,
                sampleRate = null,
                channels = null,
                bitrate = null,
                durationUs = null,
            ),
        )
        val sparse = buildAudioTrackInfo(
            trackIndex = 1,
            mimeType = "audio/opus",
            language = "  ",
            sampleRate = -1,
            channels = 0,
            bitrate = -5,
            durationUs = 0,
        )
        assertNotNull(sparse)
        assertNull(sparse!!.language)
        assertNull(sparse.sampleRate)
        assertNull(sparse.channels)
        assertNull(sparse.bitrate)
        assertNull(sparse.durationMs)
    }

    @Test
    fun frameTimeConversionsUseLeftClosedRightOpenRanges() {
        assertEquals(48_000L, msToFramesCeil(1_000, 48_000))
        assertEquals(45L, msToFramesCeil(1, 44_100))
        assertEquals(0L, msToFramesCeil(0, 16_000))
        assertEquals(16_000L, usToFramesCeil(1_000_000, 16_000))
        assertEquals(44_100L, usToFramesCeil(1_000_000, 44_100))
    }

    @Test
    fun accumulatorSplitsWithoutOverlapAndMarksTailLast() {
        val accumulator = AudioChunkAccumulator(
            trackIndex = 2,
            sampleRate = 1_000,
            channels = 1,
            encoding = PCM_S16LE,
            startMs = 0,
            endMs = 2_500,
            chunkDurationMs = 1_000,
            overlapMs = 0,
        )
        val pcm = ShortArray(2_500) { it.toShort() }
        val chunks = ArrayList<AudioChunk>()
        chunks += accumulator.append(pcm, 2_500)
        chunks += accumulator.finish()

        assertEquals(3, chunks.size)
        assertChunk(chunks[0], index = 0, startMs = 0, endMs = 1_000, frames = 1_000, last = false, firstSample = 0)
        assertChunk(chunks[1], index = 1, startMs = 1_000, endMs = 2_000, frames = 1_000, last = false, firstSample = 1_000)
        assertChunk(chunks[2], index = 2, startMs = 2_000, endMs = 2_500, frames = 500, last = true, firstSample = 2_000)
        assertEquals(2, chunks[0].trackIndex)
        assertEquals(1_000, chunks[0].sampleRate)
        assertEquals(1, chunks[0].channels)
        assertEquals(PCM_S16LE, chunks[0].encoding)
        assertTrue(accumulator.isDone)
    }

    @Test
    fun accumulatorKeepsOverlapSamplesBetweenChunks() {
        val accumulator = AudioChunkAccumulator(
            trackIndex = 0,
            sampleRate = 1_000,
            channels = 1,
            encoding = PCM_S16LE,
            startMs = 0,
            endMs = 2_500,
            chunkDurationMs = 1_000,
            overlapMs = 200,
        )
        val pcm = ShortArray(2_500) { it.toShort() }
        val chunks = ArrayList<AudioChunk>()
        chunks += accumulator.append(pcm, 2_500)
        chunks += accumulator.finish()

        assertEquals(3, chunks.size)
        assertChunk(chunks[0], index = 0, startMs = 0, endMs = 1_000, frames = 1_000, last = false, firstSample = 0)
        assertChunk(chunks[1], index = 1, startMs = 800, endMs = 1_800, frames = 1_000, last = false, firstSample = 800)
        assertChunk(chunks[2], index = 2, startMs = 1_600, endMs = 2_500, frames = 900, last = true, firstSample = 1_600)
    }

    @Test
    fun accumulatorDelaysBoundaryChunkUntilEosSoIsLastIsCorrect() {
        val accumulator = AudioChunkAccumulator(
            trackIndex = 0,
            sampleRate = 1_000,
            channels = 2,
            encoding = PCM_S16LE,
            startMs = 0,
            endMs = 5_000,
            chunkDurationMs = 1_000,
            overlapMs = 0,
        )
        val stereo = ShortArray(1_000 * 2) { (it / 2).toShort() }
        assertTrue(accumulator.append(stereo, 1_000).isEmpty())

        val tail = accumulator.finish()
        assertEquals(1, tail.size)
        assertChunk(tail[0], index = 0, startMs = 0, endMs = 1_000, frames = 1_000, last = true, firstSample = 0)
        assertEquals(2, tail[0].channels)
        assertEquals(1_000L * 2 * 2, tail[0].data.size.toLong())
        assertTrue(accumulator.isDone)
        assertTrue(accumulator.finish().isEmpty())
    }

    @Test
    fun accumulatorPreservesShortTailWhenEndIsUnknown() {
        val accumulator = AudioChunkAccumulator(
            trackIndex = 0,
            sampleRate = 1_000,
            channels = 1,
            encoding = PCM_S16LE,
            startMs = 0,
            endMs = null,
            chunkDurationMs = 1_000,
            overlapMs = 0,
        )
        val pcm = ShortArray(1_500) { it.toShort() }
        val chunks = ArrayList<AudioChunk>()
        chunks += accumulator.append(pcm, 1_500)
        chunks += accumulator.finish()
        assertEquals(2, chunks.size)
        assertChunk(chunks[0], index = 0, startMs = 0, endMs = 1_000, frames = 1_000, last = false, firstSample = 0)
        assertChunk(chunks[1], index = 1, startMs = 1_000, endMs = 1_500, frames = 500, last = true, firstSample = 1_000)
    }

    @Test
    fun accumulatorReturnsNothingWhenDecodedRangeIsEmpty() {
        val accumulator = AudioChunkAccumulator(
            trackIndex = 0,
            sampleRate = 16_000,
            channels = 1,
            encoding = PCM_S16LE,
            startMs = 0,
            endMs = 1_000,
            chunkDurationMs = 500,
            overlapMs = 0,
        )
        assertTrue(accumulator.append(ShortArray(0), 0).isEmpty())
        assertTrue(accumulator.finish().isEmpty())
        assertTrue(accumulator.isDone)
    }

    @Test
    fun pcmConverterDownmixesStereoAndUpmixesMono() {
        val toMono = PcmConverter(16_000, 2, 16_000, 1)
        assertArrayEquals(
            shortArrayOf(200, -200),
            toMono.convert(shortArrayOf(100, 300, -100, -300), 2),
        )
        val toStereo = PcmConverter(16_000, 1, 16_000, 2)
        assertArrayEquals(
            shortArrayOf(200, 200, -200, -200),
            toStereo.convert(shortArrayOf(200, -200), 2),
        )
    }

    @Test
    fun pcmConverterResamplesDownAndUpAcrossCalls() {
        val down = PcmConverter(32_000, 1, 16_000, 1)
        assertArrayEquals(
            shortArrayOf(0, 2_000),
            down.convert(shortArrayOf(0, 1_000, 2_000, 3_000), 4),
        )

        val up = PcmConverter(8_000, 1, 16_000, 1)
        val first = up.convert(shortArrayOf(0, 1_000), 2)
        assertArrayEquals(shortArrayOf(0, 500, 1_000), first)
        val second = up.convert(shortArrayOf(2_000, 3_000), 2)
        assertArrayEquals(shortArrayOf(1_500, 2_000, 2_500, 3_000), second)

        val downSplit = PcmConverter(32_000, 1, 16_000, 1)
        assertArrayEquals(shortArrayOf(0), downSplit.convert(shortArrayOf(0, 1_000), 2))
        assertArrayEquals(shortArrayOf(2_000), downSplit.convert(shortArrayOf(2_000, 3_000), 2))
    }

    private fun assertChunk(
        chunk: AudioChunk,
        index: Int,
        startMs: Long,
        endMs: Long,
        frames: Long,
        last: Boolean,
        firstSample: Int,
    ) {
        assertEquals(index, chunk.index)
        assertEquals(startMs, chunk.startMs)
        assertEquals(endMs, chunk.endMs)
        assertEquals(frames, chunk.sampleCount)
        assertEquals(last, chunk.isLast)
        assertEquals(frames * chunk.channels * 2, chunk.data.size.toLong())
        assertEquals(firstSample, sampleAt(chunk, 0))
    }

    private fun sampleAt(chunk: AudioChunk, sampleIndex: Int) = readLe16(chunk.data, sampleIndex * 2)

    private fun readLe16(data: ByteArray, offset: Int): Int {
        val low = data[offset].toInt() and 0xFF
        val high = data[offset + 1].toInt()
        return (high shl 8) or low
    }

    private fun assertAudioError(expected: AudioErrorCode, block: () -> Unit) {
        val error = try {
            block()
            null
        } catch (e: AudioExtractionException) {
            e
        }
        assertNotNull("应抛出 AudioExtractionException", error)
        val actual = error!!
        assertEquals(expected, actual.code)
        assertFalse(actual.message.isNullOrBlank())
    }
}
