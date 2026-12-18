package io.github.djasdh.hermes_go.offline.frames

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/**
 * FrameEngine 与 VideoFrameStream 的 JVM 测试。
 * 注入假数据源验证校验、错误归类、流关闭与左右时间语义，不替代真机解码验收。
 */
class VideoFramesEngineTest {
    @Test
    fun getInfoNormalizesValidInfoAndMapsMissingMedia() {
        val source = FakeSource(
            info = sampleInfo().copy(rotationDegrees = 450, frameRate = -1f),
        )
        val engine = FrameEngine(source)
        val info = engine.getInfo(Unit, " content://media/1 ")
        assertEquals(90, info.rotationDegrees)
        assertNull(info.frameRate)
        assertEquals("content://media/1", source.lastUri)

        val invalidUri = assertThrows(FrameException::class.java) {
            engine.getInfo(Unit, "https://example.com/a.mp4")
        }
        assertEquals(FrameError.INVALID_ARGUMENT, invalidUri.code)
        // 参数校验失败时不触碰数据源。
        assertEquals(1, source.getInfoCalls)

        val missingSource = FakeSource(infoError = FileNotFoundException("gone"))
        val missing = assertThrows(FrameException::class.java) {
            FrameEngine(missingSource).getInfo(Unit, "content://media/missing")
        }
        assertEquals(FrameError.NOT_FOUND, missing.code)

        val deniedSource = FakeSource(infoError = SecurityException("denied"))
        val denied = assertThrows(FrameException::class.java) {
            FrameEngine(deniedSource).getInfo(Unit, "content://media/private")
        }
        assertEquals(FrameError.PERMISSION_DENIED, denied.code)
    }

    @Test
    fun getFrameKeepsRequestedAndActualTimestampsDistinct() {
        val source = FakeSource(
            frameFactory = { positionMs, options ->
                VideoFrame(
                    timestampMs = positionMs - 17,
                    requestedMs = positionMs,
                    data = byteArrayOf(9, 8, 7),
                    mimeType = options.mimeType,
                    width = 160,
                    height = 90,
                    isKeyFrame = false,
                )
            },
        )
        val engine = FrameEngine(source)
        val frame = engine.getFrame(
            Unit,
            "content://media/1",
            positionMs = 1000,
            options = FrameOptions(maxWidth = 80, mimeType = "IMAGE/PNG"),
        )
        assertEquals(983, frame.timestampMs)
        assertEquals(1000, frame.requestedMs)
        assertTrue(frame.timestampMs != frame.requestedMs)
        assertEquals("image/png", source.lastOptions?.mimeType)
        assertEquals(80, source.lastOptions?.maxWidth)

        val negative = assertThrows(FrameException::class.java) {
            engine.getFrame(Unit, "content://media/1", -1)
        }
        assertEquals(FrameError.INVALID_ARGUMENT, negative.code)

        // 数据源不得把请求时间回填成实际时间戳或返回不匹配的请求时间。
        val mismatched = FakeSource(
            frameFactory = { positionMs, options ->
                VideoFrame(
                    timestampMs = positionMs,
                    requestedMs = positionMs,
                    data = byteArrayOf(1),
                    mimeType = options.mimeType,
                    width = 10,
                    height = 10,
                    isKeyFrame = true,
                ).copy(requestedMs = positionMs + 1)
            },
        )
        val error = assertThrows(FrameException::class.java) {
            FrameEngine(mismatched).getFrame(Unit, "content://media/1", 500)
        }
        assertEquals(FrameError.DECODE_FAILED, error.code)
    }

    @Test
    fun extractReturnsScheduledFramesAndClosesStreamAtEnd() {
        val source = FakeSource(
            extractFactory = { plan, options ->
                val times = plan.requestedTimes().toList()
                val frames = times.mapIndexed { index, requested ->
                    VideoFrame(
                        timestampMs = requested + 33L + index,
                        requestedMs = requested,
                        data = byteArrayOf((index + 1).toByte()),
                        mimeType = options.mimeType,
                        width = 64,
                        height = 36,
                        isKeyFrame = index == 0,
                    )
                }
                FakeRawStream(frames)
            },
        )
        val request = ExtractRequest(
            uri = "content://media/1",
            startMs = 0,
            endMs = 2500,
            intervalMs = 1000,
            maxFrames = 2,
        )
        lateinit var rawStream: FakeRawStream
        // 包一层以便检查底层流确实被关闭。
        val trackingSource = FakeSource(
            extractFactory = { plan, options ->
                val factory = source.extractFactory!!
                val created = factory(plan, options) as FakeRawStream
                rawStream = created
                created
            },
        )
        val frames = FrameEngine(trackingSource).extract(Unit, request).use { stream ->
            stream.asSequence().toList()
        }
        assertEquals(listOf(0L, 1000L), frames.map { it.requestedMs })
        assertEquals(listOf(33L, 1034L), frames.map { it.timestampMs })
        assertTrue(frames.all { it.timestampMs != it.requestedMs })
        assertTrue(rawStream.closed)
        assertTrue(frames.first().isKeyFrame == true)
    }

    @Test
    fun extractClosesStreamWhenCallerStopsEarly() {
        val raw = FakeRawStream(
            listOf(
                sampleFrame(requestedMs = 0, timestampMs = 10),
                sampleFrame(requestedMs = 500, timestampMs = 520),
                sampleFrame(requestedMs = 1000, timestampMs = 1030),
            ),
        )
        val source = FakeSource(extractFactory = { _, _ -> raw })
        val stream = FrameEngine(source).extract(
            Unit,
            ExtractRequest("content://media/1", startMs = 0, endMs = 1500, intervalMs = 500),
        )
        assertEquals(10L, stream.next().timestampMs)
        stream.close()
        assertTrue(raw.closed)
        assertFalse(stream.hasNext())
        assertThrows(NoSuchElementException::class.java) { stream.next() }
    }

    @Test
    fun extractReleasesStreamAndPropagatesFailure() {
        val failing = FakeRawStream(emptyList(), failure = IOException("decode broken"))
        val source = FakeSource(extractFactory = { _, _ -> failing })
        val stream = FrameEngine(source).extract(
            Unit,
            ExtractRequest("content://media/1", startMs = 0, endMs = 1000, intervalMs = 100),
        )
        val error = assertThrows(FrameException::class.java) { stream.hasNext() }
        assertEquals(FrameError.DECODE_FAILED, error.code)
        assertTrue(failing.closed)

        val invalidFrame = FakeRawStream(listOf(sampleFrame(0, 0).copy(data = ByteArray(0))))
        val invalidSource = FakeSource(extractFactory = { _, _ -> invalidFrame })
        val invalidStream = FrameEngine(invalidSource).extract(
            Unit,
            ExtractRequest("content://media/1", startMs = 0, endMs = 1000, intervalMs = 100),
        )
        val invalidError = assertThrows(FrameException::class.java) { invalidStream.next() }
        assertEquals(FrameError.DECODE_FAILED, invalidError.code)
        assertTrue(invalidFrame.closed)
    }

    @Test
    fun extractRejectsBadRequestBeforeOpeningMedia() {
        val source = FakeSource()
        val error = assertThrows(FrameException::class.java) {
            FrameEngine(source).extract(
                Unit,
                ExtractRequest("content://media/1", startMs = 0, endMs = 1000, intervalMs = 0),
            )
        }
        assertEquals(FrameError.INVALID_ARGUMENT, error.code)
        assertEquals(0, source.getInfoCalls)
    }

    @Test
    fun streamIteratorCanBeUsedInForLoop() {
        val raw = FakeRawStream(
            listOf(
                sampleFrame(requestedMs = 0, timestampMs = 5),
                sampleFrame(requestedMs = 100, timestampMs = 105),
            ),
        )
        val stream = VideoFrameStream(raw)
        val collected = mutableListOf<VideoFrame>()
        for (frame in stream) collected += frame
        assertEquals(listOf(0L, 100L), collected.map { it.requestedMs })
        assertTrue(raw.closed)
        assertFalse(stream.hasNext())
    }

    private fun sampleInfo() = VideoInfo(
        durationMs = 5000,
        width = 1920,
        height = 1080,
        rotationDegrees = 0,
        audioTrackCount = 1,
        frameRate = 30f,
        videoCodec = "video/avc",
        hasAudio = true,
    )

    private fun sampleFrame(requestedMs: Long, timestampMs: Long) = VideoFrame(
        timestampMs = timestampMs,
        requestedMs = requestedMs,
        data = byteArrayOf(1, 2, 3),
        mimeType = "image/jpeg",
        width = 320,
        height = 180,
        isKeyFrame = true,
    )

    private class FakeSource(
        var info: VideoInfo = VideoInfo(5000, 1920, 1080, 0, 0, null, "video/avc", false),
        var infoError: Exception? = null,
        var frameFactory: (Long, FrameOptions) -> VideoFrame = { positionMs, options ->
            VideoFrame(
                timestampMs = positionMs,
                requestedMs = positionMs,
                data = byteArrayOf(1),
                mimeType = options.mimeType,
                width = 16,
                height = 16,
                isKeyFrame = true,
            )
        },
        var extractFactory: ((ExtractPlan, FrameOptions) -> RawFrameStream)? = null,
    ) : FrameSource<Unit> {
        var getInfoCalls = 0
        var lastUri: String? = null
        var lastOptions: FrameOptions? = null

        override fun getInfo(context: Unit, uri: String): VideoInfo {
            getInfoCalls++
            lastUri = uri
            infoError?.let { throw it }
            return info
        }

        override fun getFrame(
            context: Unit,
            uri: String,
            positionMs: Long,
            options: FrameOptions,
        ): VideoFrame {
            lastUri = uri
            lastOptions = options
            return frameFactory(positionMs, options)
        }

        override fun extract(
            context: Unit,
            uri: String,
            plan: ExtractPlan,
            options: FrameOptions,
        ): RawFrameStream {
            lastUri = uri
            lastOptions = options
            val factory = extractFactory
                ?: error("测试未配置 extractFactory")
            return factory(plan, options)
        }
    }

    private class FakeRawStream(
        private val frames: List<VideoFrame>,
        private val failure: Exception? = null,
    ) : RawFrameStream {
        var closed = false
        private var index = 0

        override fun next(): VideoFrame? {
            if (failure != null && index >= frames.size) throw failure
            if (index >= frames.size) return null
            return frames[index++]
        }

        override fun close() {
            closed = true
        }
    }
}
