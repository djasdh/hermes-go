package io.github.djasdh.hermes_go.offline.frames

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/** FramePolicy 的纯 JVM 正反例测试，不依赖 Android 运行时。 */
class FramePolicyTest {
    @Test
    fun acceptsLocalUrisAndRejectsRemoteOrMalformedUris() {
        assertEquals(
            "content://media/external/video/media/1",
            FramePolicy.requireUri(" content://media/external/video/media/1 "),
        )
        assertEquals(
            "file:///storage/emulated/0/Movies/a.mp4",
            FramePolicy.requireUri("file:///storage/emulated/0/Movies/a.mp4"),
        )

        val rejected = listOf(
            "",
            "   ",
            "/sdcard/a.mp4",
            "content:/bad",
            "content://",
            "http://example.com/a.mp4",
            "https://example.com/a.mp4",
            "rtsp://example.com/a.mp4",
        )
        for (uri in rejected) {
            val error = assertThrows(FrameException::class.java) { FramePolicy.requireUri(uri) }
            assertEquals(FrameError.INVALID_ARGUMENT, error.code)
        }
    }

    @Test
    fun optionsAreValidatedAndMimeTypeIsNormalized() {
        val normalized = FramePolicy.requireOptions(
            FrameOptions(
                maxWidth = 640,
                maxHeight = 480,
                quality = 100,
                mimeType = " IMAGE/PNG ",
                keyFrameOnly = true,
                applyRotation = false,
            ),
        )
        assertEquals("image/png", normalized.mimeType)
        assertEquals(640, normalized.maxWidth)
        assertEquals(480, normalized.maxHeight)
        assertEquals(100, normalized.quality)
        assertEquals(true, normalized.keyFrameOnly)
        assertEquals(false, normalized.applyRotation)

        // 默认值保持视频帧选项的常见行为。
        val defaultOptions = FramePolicy.requireOptions(FrameOptions())
        assertEquals("image/jpeg", defaultOptions.mimeType)
        assertEquals(true, defaultOptions.applyRotation)
        assertEquals(false, defaultOptions.keyFrameOnly)

        assertInvalidOption(FrameOptions(mimeType = "image/gif"))
        assertInvalidOption(FrameOptions(quality = -1))
        assertInvalidOption(FrameOptions(quality = 101))
        assertInvalidOption(FrameOptions(maxWidth = 0))
        assertInvalidOption(FrameOptions(maxHeight = -10))
    }

    @Test
    fun rotationIsNormalizedSafely() {
        assertEquals(0, FramePolicy.normalizeRotation(0))
        assertEquals(90, FramePolicy.normalizeRotation(90))
        assertEquals(180, FramePolicy.normalizeRotation(-180))
        assertEquals(270, FramePolicy.normalizeRotation(-90))
        assertEquals(90, FramePolicy.normalizeRotation(450))
        assertEquals(0, FramePolicy.normalizeRotation(45))
    }

    @Test
    fun scaledSizePreservesAspectRatioAndNeverUpscales() {
        assertEquals(100 to 50, FramePolicy.scaledSize(200, 100, 100, 100))
        assertEquals(100 to 50, FramePolicy.scaledSize(200, 100, 300, 50))
        assertEquals(50 to 25, FramePolicy.scaledSize(200, 100, 50, 500))
        assertEquals(50 to 100, FramePolicy.scaledSize(100, 200, 50, 500))
        assertEquals(1000 to 500, FramePolicy.scaledSize(1000, 500, null, null))
        assertEquals(1 to 1, FramePolicy.scaledSize(1, 1, 10, 10))
        assertEquals(1 to 1, FramePolicy.scaledSize(100, 100, 1, 1))

        val error = assertThrows(FrameException::class.java) {
            FramePolicy.scaledSize(0, 100, 10, 10)
        }
        assertEquals(FrameError.DECODE_FAILED, error.code)
        val invalidOption = assertThrows(FrameException::class.java) {
            FramePolicy.scaledSize(100, 100, 0, 10)
        }
        assertEquals(FrameError.INVALID_ARGUMENT, invalidOption.code)
    }

    @Test
    fun extractPlanUsesHalfOpenRangeAndHonorsMaxFrames() {
        val plan = FramePolicy.planExtract(
            ExtractRequest(uri = "content://media/1", startMs = 0, endMs = 1000, intervalMs = 300),
            durationMs = 5000,
        )
        // endMs 为右开边界：900 被包含，1200 越界。
        assertEquals(listOf(0L, 300L, 600L, 900L), plan.requestedTimes().toList())
        assertEquals(1000L, plan.endMsExclusive)

        val limited = FramePolicy.planExtract(
            ExtractRequest("content://media/1", startMs = 0, endMs = 1000, intervalMs = 250, maxFrames = 2),
            durationMs = 5000,
        )
        assertEquals(listOf(0L, 250L), limited.requestedTimes().toList())

        // endMs 缺省时使用视频总时长作为右开边界。
        val toEnd = FramePolicy.planExtract(
            ExtractRequest("content://media/1", startMs = 200, intervalMs = 400),
            durationMs = 1000,
        )
        assertEquals(listOf(200L, 600L), toEnd.requestedTimes().toList())

        // 超出时长的结束位置按总时长截断，不生成永远无法命中的请求点。
        val clamped = FramePolicy.planExtract(
            ExtractRequest("content://media/1", startMs = 500, endMs = 9000, intervalMs = 500),
            durationMs = 1200,
        )
        assertEquals(listOf(500L, 1000L), clamped.requestedTimes().toList())
    }

    @Test
    fun extractPlanRejectsInvalidRanges() {
        val duration = 1000L
        val invalidRequests = listOf(
            ExtractRequest("content://media/1", startMs = -1, endMs = 100, intervalMs = 10),
            ExtractRequest("content://media/1", startMs = 100, endMs = 100, intervalMs = 10),
            ExtractRequest("content://media/1", startMs = 200, endMs = 100, intervalMs = 10),
            ExtractRequest("content://media/1", startMs = 0, endMs = 100, intervalMs = 0),
            ExtractRequest("content://media/1", startMs = 0, endMs = 100, intervalMs = -5),
            ExtractRequest("content://media/1", startMs = 0, endMs = 100, intervalMs = 10, maxFrames = 0),
            ExtractRequest("content://media/1", startMs = 1000, endMs = 1001, intervalMs = 10),
            ExtractRequest("http://example.com/a.mp4", startMs = 0, endMs = 100, intervalMs = 10),
        )
        for (request in invalidRequests) {
            val error = assertThrows(FrameException::class.java) {
                FramePolicy.planExtract(request, duration)
            }
            assertEquals(FrameError.INVALID_ARGUMENT, error.code)
        }

        val noDuration = assertThrows(FrameException::class.java) {
            FramePolicy.planExtract(
                ExtractRequest("content://media/1", startMs = 0, endMs = 100, intervalMs = 10),
                durationMs = 0,
            )
        }
        assertEquals(FrameError.INVALID_ARGUMENT, noDuration.code)
    }

    @Test
    fun frameValidationRejectsInvalidResults() {
        val valid = VideoFrame(
            timestampMs = 980,
            requestedMs = 1000,
            data = byteArrayOf(1, 2, 3),
            mimeType = "image/jpeg",
            width = 320,
            height = 180,
            isKeyFrame = false,
        )
        FramePolicy.requireValidFrame(valid, expectedRequestedMs = 1000)

        val invalidFrames = listOf(
            valid.copy(timestampMs = -1),
            valid.copy(requestedMs = -1),
            valid.copy(data = ByteArray(0)),
            valid.copy(width = 0),
            valid.copy(height = -1),
            valid.copy(mimeType = "image/gif"),
        )
        for (frame in invalidFrames) {
            val error = assertThrows(FrameException::class.java) {
                FramePolicy.requireValidFrame(frame)
            }
            assertEquals(FrameError.DECODE_FAILED, error.code)
        }

        val mismatch = assertThrows(FrameException::class.java) {
            FramePolicy.requireValidFrame(valid, expectedRequestedMs = 999)
        }
        assertEquals(FrameError.DECODE_FAILED, mismatch.code)

        // 实际时间与请求时间不同是正常情况，只要字段本身合法即通过。
        assertTrue(valid.timestampMs != valid.requestedMs)
    }

    @Test
    fun errorMappingDistinguishesPermissionNotFoundAndDecodeFailure() {
        val permission = FramePolicy.mapError(SecurityException("denied"), opening = true)
        assertEquals(FrameError.PERMISSION_DENIED, permission.code)

        val missing = FramePolicy.mapError(FileNotFoundException("gone"), opening = true)
        assertEquals(FrameError.NOT_FOUND, missing.code)

        val openIo = FramePolicy.mapError(IOException("open failed"), opening = true)
        assertEquals(FrameError.NOT_FOUND, openIo.code)

        val decodeIo = FramePolicy.mapError(IOException("read failed"), opening = false)
        assertEquals(FrameError.DECODE_FAILED, decodeIo.code)

        val argument = FramePolicy.mapError(IllegalArgumentException("bad"), opening = false)
        assertEquals(FrameError.INVALID_ARGUMENT, argument.code)

        val existing = FrameException(FrameError.PERMISSION_DENIED, "保留原异常")
        assertSame(existing, FramePolicy.mapError(existing))
    }

    private fun assertInvalidOption(options: FrameOptions) {
        val error = assertThrows(FrameException::class.java) {
            FramePolicy.requireOptions(options)
        }
        assertEquals(FrameError.INVALID_ARGUMENT, error.code)
    }
}
