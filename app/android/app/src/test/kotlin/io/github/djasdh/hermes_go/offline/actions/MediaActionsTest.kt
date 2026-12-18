package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.audio.AudioChunk
import io.github.djasdh.hermes_go.offline.audio.AudioChunkAccumulator
import io.github.djasdh.hermes_go.offline.audio.AudioErrorCode
import io.github.djasdh.hermes_go.offline.audio.AudioExtractionException
import io.github.djasdh.hermes_go.offline.audio.AudioTrackInfo
import io.github.djasdh.hermes_go.offline.audio.PCM_S16LE
import io.github.djasdh.hermes_go.offline.audio.VideoAudioRequest
import io.github.djasdh.hermes_go.offline.frames.ExtractRequest
import io.github.djasdh.hermes_go.offline.frames.FrameException
import io.github.djasdh.hermes_go.offline.frames.FrameOptions
import io.github.djasdh.hermes_go.offline.frames.VideoFrame
import io.github.djasdh.hermes_go.offline.frames.VideoInfo
import io.github.djasdh.hermes_go.offline.media.Album
import io.github.djasdh.hermes_go.offline.media.MediaAccessStatus
import io.github.djasdh.hermes_go.offline.media.MediaItem
import io.github.djasdh.hermes_go.offline.media.MediaNotFoundException
import io.github.djasdh.hermes_go.offline.media.MediaPage
import io.github.djasdh.hermes_go.offline.media.MediaQuery
import io.github.djasdh.hermes_go.offline.media.MediaThumbnail
import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.ImageInput
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaActionsTest {
    private inner class FakeBackend : MediaActionsBackend {
        var token: ByteArray = ByteArray(32) { (it + 7).toByte() }
        override val deviceToken: ByteArray get() = token
        val items = linkedMapOf<String, MediaItem>()
        val itemData = linkedMapOf<String, ByteArray>()
        val albums = mutableListOf<Album>()
        val videoInfos = mutableMapOf<String, VideoInfo>()
        val tracks = mutableMapOf<String, List<AudioTrackInfo>>()
        var access = MediaAccessStatus("full", "partial")
        var frameCalls = mutableListOf<Pair<String, Long>>()
        var frameOptionsCalls = mutableListOf<FrameOptions>()
        var extractCalls = mutableListOf<VideoAudioRequest>()
        var audioFailure: AudioExtractionException? = null

        fun putImage(id: String, version: String = "v1", bytes: ByteArray = jpeg(1)): MediaItem {
            val item = mediaItem(id, "image", "image/jpeg", version, 1000, null)
                .copy(sizeBytes = bytes.size.toLong())
            items[id] = item
            itemData[id] = bytes
            return item
        }

        fun putVideo(
            id: String,
            version: String = "v1",
            durationMs: Long = 10_000,
            width: Int = 640,
            height: Int = 360,
            audioTracks: Int = 1,
        ): MediaItem {
            val item = mediaItem(id, "video", "video/mp4", version, durationMs, width, height)
            items[id] = item
            videoInfos[id] = VideoInfo(
                durationMs = durationMs,
                width = width,
                height = height,
                rotationDegrees = 90,
                audioTrackCount = audioTracks,
                frameRate = 30f,
                videoCodec = "video/avc",
                hasAudio = audioTracks > 0,
            )
            tracks[id] = if (audioTracks == 0) {
                emptyList()
            } else {
                listOf(
                    AudioTrackInfo(0, "audio/mp4a-latm", "zh", 44_100, 2, 128_000, durationMs),
                    AudioTrackInfo(1, "audio/opus", null, 48_000, 1, 64_000, durationMs),
                ).take(audioTracks)
            }
            return item
        }

        private fun mediaItem(
            id: String,
            type: String,
            mime: String,
            version: String,
            durationMs: Long?,
            width: Int?,
            height: Int? = 100,
        ) = MediaItem(
            id = id,
            uri = "content://media/external_primary/${if (type == "image") "images" else "video"}/media/${id.substringAfterLast(':')}",
            type = type,
            displayName = "$id.bin",
            mimeType = mime,
            albumId = "external_primary:100",
            albumName = "Camera",
            version = version,
            width = width,
            height = height,
            rotationDegrees = 0,
            sizeBytes = 2048,
            durationMs = durationMs,
            takenAt = 1_700_000_000_000L,
            addedAt = 1_700_000_000_000L,
            modifiedAt = 1_700_000_000_000L,
        )

        override fun accessStatus(): MediaAccessStatus = access

        override fun listAlbums(): List<Album> = albums

        override fun queryMedia(query: MediaQuery): MediaPage {
            val normalized = io.github.djasdh.hermes_go.offline.media.MediaQueryRules.normalize(query)
            val filtered = items.values.filter { item ->
                item.type in normalized.types &&
                    (normalized.album == null ||
                        item.albumId == "${normalized.album.volume}:${normalized.album.bucketId}") &&
                    (normalized.mimeTypes == null || item.mimeType in normalized.mimeTypes)
            }
            return io.github.djasdh.hermes_go.offline.media.MediaPaging.mergePage(
                listOf(filtered),
                normalized.sort,
                normalized.offset,
                normalized.limit,
            )
        }

        override fun getMedia(id: String): MediaItem =
            items[id] ?: throw MediaNotFoundException("媒体不存在：$id")

        override fun readMedia(item: MediaItem, maxBytes: Int): ByteArray {
            val data = itemData[item.id] ?: throw MediaNotFoundException("媒体不存在：${item.id}")
            require(data.size <= maxBytes) { "媒体超过上限" }
            return data
        }

        override fun thumbnail(itemId: String, width: Int, height: Int, mimeType: String): MediaThumbnail {
            val item = getMedia(itemId)
            require(item.type == "image" || item.type == "video") { "不支持缩略图类型" }
            val data = if (mimeType == "image/png") png(width, height) else jpeg(width + height)
            return MediaThumbnail(data, mimeType, width, height)
        }

        override fun videoInfo(uri: String): VideoInfo =
            videoInfos[itemIdForUri(uri)] ?: throw FrameException(
                io.github.djasdh.hermes_go.offline.frames.FrameError.NOT_FOUND,
                "无视频信息",
            )

        override fun videoFrame(uri: String, positionMs: Long, options: FrameOptions): VideoFrame {
            val id = itemIdForUri(uri)
            val info = videoInfo(uri)
            require(positionMs in 0 until info.durationMs) { "positionMs 超出视频时长" }
            frameCalls += uri to positionMs
            frameOptionsCalls += options
            val actual = (positionMs - 100L).coerceAtLeast(0L)
            return VideoFrame(
                timestampMs = actual,
                requestedMs = positionMs,
                data = if (options.mimeType == "image/png") png(64, 48) else jpeg((64 + actual).toInt()),
                mimeType = options.mimeType,
                width = 64,
                height = 48,
                isKeyFrame = actual % 1000L == 0L,
            )
        }

        override fun videoFrames(
            uri: String,
            request: ExtractRequest,
            options: FrameOptions,
        ): List<VideoFrame> {
            val info = videoInfo(uri)
            val end = minOf(request.endMs ?: info.durationMs, info.durationMs)
            val max = request.maxFrames ?: 10
            val frames = ArrayList<VideoFrame>()
            var requested = request.startMs
            while (requested < end && frames.size < max) {
                val actual = requested + 15L
                frames += VideoFrame(
                    timestampMs = actual,
                    requestedMs = requested,
                    data = if (options.mimeType == "image/png") png(64, 48) else jpeg(128 + frames.size),
                    mimeType = options.mimeType,
                    width = 64,
                    height = 48,
                    isKeyFrame = false,
                )
                requested += request.intervalMs
            }
            return frames
        }

        override fun audioTracks(uri: String): List<AudioTrackInfo> {
            val id = itemIdForUri(uri)
            audioFailure?.let { throw it }
            return tracks[id] ?: emptyList()
        }

        override fun audioChunks(request: VideoAudioRequest): List<AudioChunk> {
            extractCalls += request
            audioFailure?.let { throw it }
            val info = videoInfo(request.uri)
            val trackItemId = itemIdForUri(request.uri)
            val end = (request.endMs ?: info.durationMs).coerceAtMost(info.durationMs)
            val track = request.trackIndex ?: tracks[trackItemId]?.firstOrNull()?.trackIndex
                ?: throw AudioExtractionException(AudioErrorCode.NO_AUDIO_TRACK, "媒体不包含音轨")
            val accumulator = AudioChunkAccumulator(
                trackIndex = track,
                sampleRate = request.sampleRate,
                channels = request.channels,
                encoding = request.encoding,
                startMs = request.startMs,
                endMs = end,
                chunkDurationMs = request.chunkDurationMs,
                overlapMs = request.overlapMs,
            )
            val totalFrames = ((end - request.startMs) * request.sampleRate / 1000L)
                .coerceAtLeast(1L)
                .toInt()
            val pcm = ShortArray(totalFrames * request.channels) { i ->
                ((i + track * 17 + request.startMs.toInt()) % 1000).toShort()
            }
            val out = ArrayList<AudioChunk>()
            out += accumulator.append(pcm, totalFrames)
            out += accumulator.finish()
            return out
        }

        override fun normalizeImage(data: ByteArray, mimeType: String?): NormalizedImage {
            val mime = when {
                data.size >= 8 && data[0] == 0x89.toByte() -> "image/png"
                data.size >= 3 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() -> "image/jpeg"
                else -> mimeType ?: "image/jpeg"
            }
            return NormalizedImage(data, mime)
        }

        fun itemIdForUri(uri: String): String =
            items.values.firstOrNull { it.uri == uri }?.id
                ?: throw FrameException(
                    io.github.djasdh.hermes_go.offline.frames.FrameError.NOT_FOUND,
                    "无此 URI：$uri",
                )
    }

    private fun jpeg(seed: Int): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(16) { ((seed + it) and 0xFF).toByte() } +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private fun png(width: Int, height: Int): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            "$width:$height".toByteArray()

    private fun backendWithMedia(): FakeBackend = FakeBackend().apply {
        putImage("image:external_primary:1", bytes = jpeg(1))
        putImage("image:external_primary:2", bytes = jpeg(2))
        putImage("image:external_primary:3", bytes = jpeg(3))
        putVideo("video:external_primary:1", durationMs = 5_000)
        albums += Album("external_primary:100", "Camera", 3, 1, "content://media/external_primary/images/media/2")
    }

    @Test
    fun mediaListGetAndAccessAreBoundedSnakeCaseAndVersionChecked() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)

        assertEquals(
            mapOf("images" to "full", "videos" to "partial"),
            actions.call("media.access", emptyMap()),
        )

        val first = actions.call("media.list", mapOf("types" to listOf("image"), "limit" to 2))
        val firstItems = first["items"] as List<*>
        assertEquals(2, firstItems.size)
        assertNotNull(first["next_cursor"])
        val firstImage = firstItems[0] as Map<*, *>
        assertEquals("image", firstImage["kind"])
        assertEquals("image:external_primary:1", firstImage["ref"])
        assertEquals("v1", firstImage["version"])
        assertTrue(firstImage.containsKey("display_name"))
        assertFalse(firstImage.containsKey("uri"))

        val second = actions.call(
            "media.list",
            mapOf("types" to listOf("image"), "limit" to 2, "cursor" to first["next_cursor"]),
        )
        assertEquals(1, (second["items"] as List<*>).size)
        assertNull(second["next_cursor"])

        val shortcut = actions.call("media.videos", mapOf("limit" to 1))
        assertEquals(
            "video:external_primary:1",
            ((shortcut["items"] as List<*>).single() as Map<*, *>)["ref"],
        )
        val booleanShortcut = actions.call("media.list", mapOf("images" to false, "videos" to true))
        assertEquals(
            "video:external_primary:1",
            ((booleanShortcut["items"] as List<*>).single() as Map<*, *>)["ref"],
        )

        val snapshot = firstImage
        assertEquals(
            "image:external_primary:1",
            actions.call("media.get", mapOf("resource" to snapshot))["ref"],
        )
        assertEquals(
            "image:external_primary:1",
            actions.call("media.get", mapOf("resource" to "image:external_primary:1"))["ref"],
        )
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.get",
                mapOf("resource" to mapOf("kind" to "image", "ref" to "image:external_primary:1", "version" to "old")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.get",
                mapOf("resource" to mapOf("kind" to "video", "ref" to "image:external_primary:1", "version" to "v1")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.get", mapOf("resource" to "file:///etc/passwd"))
        }
        assertThrows(MediaNotFoundException::class.java) {
            actions.call("media.get", mapOf("resource" to "image:external_primary:99"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.list", mapOf("limit" to 10_000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.list", mapOf("types" to listOf("audio")))
        }
    }

    @Test
    fun mediaAlbumsThumbnailReadAndImageInputRoundTrip() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)

        val albums = actions.call("media.albums", emptyMap())
        val album = (albums["items"] as List<*>).single() as Map<*, *>
        assertEquals("external_primary:100", album["id"])
        assertEquals("Camera", album["name"])
        assertEquals(3L, album["image_count"])
        assertEquals(1L, album["video_count"])
        assertEquals("image:external_primary:2", album["cover_ref"])
        assertNull(albums["next_cursor"])

        val thumbnail = actions.call(
            "media.thumbnail",
            mapOf(
                "resource" to mapOf("kind" to "image", "ref" to "image:external_primary:1", "version" to "v1"),
                "width" to 120,
                "height" to 80,
                "mime_type" to "image/png",
            ),
        )
        assertEquals("image", thumbnail["kind"])
        assertEquals("image/png", thumbnail["mime_type"])
        assertEquals(120, thumbnail["width"])
        assertEquals(80, thumbnail["height"])
        assertNotNull(thumbnail["ref"])
        val thumbInput = actions.image(thumbnail)
        assertEquals("image/png", thumbInput.mimeType)
        assertEquals(listOf<Byte>(0x89.toByte(), 0x50), thumbInput.data.take(2))

        val read = actions.call(
            "media.read",
            mapOf("resource" to mapOf("kind" to "image", "ref" to "image:external_primary:2", "version" to "v1")),
        )
        val bytes = Base64.getDecoder().decode(read["data_base64"] as String)
        assertArrayEquals(jpeg(2), bytes)
        assertEquals(bytes.size.toLong(), read["size_bytes"])
        assertEquals(sha256(bytes), read["sha256"])
        assertEquals("image", read["kind"])

        val imageInput = actions.image("image:external_primary:1")
        assertArrayEquals(jpeg(1), imageInput.data)
        assertEquals("image/jpeg", imageInput.mimeType)
        assertEquals(0, imageInput.rotationDegrees)
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.thumbnail", mapOf("resource" to "image:external_primary:1", "width" to 4096))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.image("video:external_primary:1")
        }
    }

    @Test
    fun videoInfoSegmentRelativeFrameAndImageInputPreserveActualTimestamp() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = mapOf("kind" to "video", "ref" to "video:external_primary:1", "version" to "v1")

        val info = actions.call("video.info", mapOf("resource" to videoRef))
        assertEquals("video", info["kind"])
        assertEquals("video:external_primary:1", info["ref"])
        assertEquals(5_000L, info["duration_ms"])
        assertEquals(640, info["width"])
        assertEquals(360, info["height"])
        assertEquals(90, info["rotation_degrees"])
        assertEquals(1, info["audio_track_count"])
        assertEquals(true, info["has_audio"])

        val segment = actions.call(
            "video.segment",
            mapOf("resource" to videoRef, "start_ms" to 1_000, "end_ms" to 4_000),
        )
        assertEquals("video", segment["kind"])
        assertEquals("video:external_primary:1", segment["source_ref"])
        assertEquals(1_000L, segment["start_ms"])
        assertEquals(4_000L, segment["end_ms"])
        assertEquals(3_000L, segment["duration_ms"])
        val segmentRef = segment["ref"] as String
        assertTrue(segmentRef != videoRef["ref"])

        val segmentInfo = actions.call("video.info", mapOf("resource" to segment))
        assertEquals(3_000L, segmentInfo["duration_ms"])
        assertEquals(1_000L, segmentInfo["start_ms"])
        assertEquals(4_000L, segmentInfo["end_ms"])

        val frame = actions.call(
            "video.frame",
            mapOf("resource" to segment, "position_ms" to 500L, "mime_type" to "image/jpeg"),
        )
        assertEquals("image", frame["kind"])
        assertEquals("video:external_primary:1", frame["source_ref"])
        assertEquals(1_500L, backend.frameCalls.last().second)
        assertEquals(1_400L, frame["timestamp_ms"])
        assertEquals(500L, frame["position_ms"])
        assertEquals(400L, frame["relative_timestamp_ms"])
        assertEquals(1_500L, frame["requested_ms"])
        assertEquals("image/jpeg", frame["mime_type"])
        assertEquals(1_000L, frame["segment_start_ms"])
        assertEquals(4_000L, frame["segment_end_ms"])
        assertNotNull(frame["ref"])

        backend.frameCalls.clear()
        val frameInput = actions.image(frame)
        assertArrayEquals(jpeg(64 + 1_400), frameInput.data)
        assertEquals("image/jpeg", frameInput.mimeType)
        assertEquals(0, frameInput.rotationDegrees)
        assertEquals(1_500L, backend.frameCalls.single().second)
        assertEquals(FrameOptions(mimeType = "image/jpeg"), backend.frameOptionsCalls.last())

        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.frame", mapOf("resource" to segment, "position_ms" to 3_000L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.frame", mapOf("resource" to segment, "position_ms" to -1L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.frame", mapOf("resource" to "image:external_primary:1", "position_ms" to 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "video.segment",
                mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 5_001),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "video.segment",
                mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 120_001),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.segment", mapOf("resource" to videoRef, "start_ms" to 2_000, "end_ms" to 2_000))
        }
        val tampered = segment + ("ref" to (segmentRef.dropLast(2) + "xx"))
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.info", mapOf("resource" to tampered))
        }
        backend.items["video:external_primary:1"] = backend.items.getValue("video:external_primary:1").copy(version = "v2")
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.info", mapOf("resource" to segment))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.image(frame)
        }
    }

    @Test
    fun videoFramesReturnsActualTimestampsAndRejectsOversizedRequests() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = "video:external_primary:1"

        val frames = actions.call(
            "video.frames",
            mapOf(
                "resource" to videoRef,
                "start_ms" to 0,
                "end_ms" to 2_000,
                "interval_ms" to 500,
                "max_frames" to 3,
                "mime_type" to "image/png",
            ),
        )
        val items = frames["items"] as List<*>
        assertEquals(3, items.size)
        assertNull(frames["next_cursor"])
        val first = items[0] as Map<*, *>
        assertEquals("image", first["kind"])
        assertEquals(15L, first["timestamp_ms"])
        assertEquals(0L, first["requested_ms"])
        assertEquals("image/png", first["mime_type"])
        val second = items[1] as Map<*, *>
        assertEquals(515L, second["timestamp_ms"])
        assertEquals(500L, second["requested_ms"])
        assertArrayEquals(png(64, 48), actions.image(second).data)

        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.frames", mapOf("resource" to videoRef, "interval_ms" to 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.frames", mapOf("resource" to videoRef, "max_frames" to 51))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "video.frames",
                mapOf("resource" to videoRef, "start_ms" to 4_000, "end_ms" to 6_000, "interval_ms" to 1_000),
            )
        }
    }

    @Test
    fun audioTracksExtractSegmentsAndAudioInputRoundTrip() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = mapOf("kind" to "video", "ref" to "video:external_primary:1", "version" to "v1")

        val tracks = actions.call("audio.tracks", mapOf("resource" to videoRef))
        val trackItems = tracks["items"] as List<*>
        assertEquals(1, trackItems.size)
        assertEquals(0, (trackItems.single() as Map<*, *>)["track_index"])
        assertEquals(44_100, (trackItems.single() as Map<*, *>)["sample_rate"])
        assertNull(tracks["next_cursor"])

        val extracted = actions.call(
            "video.audio",
            mapOf("resource" to videoRef, "start_ms" to 1_000, "end_ms" to 2_000),
        )
        assertEquals("audio", extracted["kind"])
        assertEquals("video:external_primary:1", extracted["source_ref"])
        assertEquals(0, extracted["track_index"])
        assertEquals(1_000L, extracted["start_ms"])
        assertEquals(2_000L, extracted["end_ms"])
        assertEquals(16_000, extracted["sample_rate"])
        assertEquals(1, extracted["channels"])
        assertEquals(PCM_S16LE, extracted["encoding"])
        assertTrue((extracted["sample_count"] as Long) > 0L)
        assertTrue((extracted["byte_length"] as Long) > 0L)
        assertNotNull(extracted["ref"])
        val secondTrack = actions.call(
            "audio.extract",
            mapOf("resource" to videoRef, "track_index" to 1, "start_ms" to 0, "end_ms" to 1_000),
        )
        assertEquals(1, secondTrack["track_index"])
        assertEquals("audio", secondTrack["kind"])

        backend.extractCalls.clear()
        val audioInput = actions.audio(extracted)
        assertEquals(16_000, audioInput.sampleRate)
        assertEquals(1, audioInput.channels)
        assertEquals(PCM_S16LE, audioInput.encoding)
        assertEquals((extracted["byte_length"] as Long).toInt(), audioInput.data.size)
        assertEquals(1_000L, backend.extractCalls.single().startMs)
        assertEquals(2_000L, backend.extractCalls.single().endMs)

        val segments = actions.call(
            "audio.segments",
            mapOf(
                "resource" to videoRef,
                "start_ms" to 0,
                "end_ms" to 1_200,
                "chunk_duration_ms" to 500,
                "limit" to 2,
            ),
        )
        val page1 = segments["items"] as List<*>
        assertEquals(2, page1.size)
        assertNotNull(segments["next_cursor"])
        val segment0 = page1[0] as Map<*, *>
        val segment1 = page1[1] as Map<*, *>
        assertEquals("audio", segment0["kind"])
        assertEquals(0L, segment0["start_ms"])
        assertEquals(500L, segment0["end_ms"])
        assertEquals(500L, segment1["start_ms"])
        assertEquals(1_000L, segment1["end_ms"])
        val audioInput1 = actions.audio(segment1)
        assertEquals(0L, backend.extractCalls.last().startMs)
        assertEquals(1_200L, backend.extractCalls.last().endMs)
        assertEquals(500L, backend.extractCalls.last().chunkDurationMs)
        assertEquals(500 * 16 * 2, audioInput1.data.size)

        val page2 = actions.call(
            "audio.segments",
            mapOf(
                "resource" to videoRef,
                "start_ms" to 0,
                "end_ms" to 1_200,
                "chunk_duration_ms" to 500,
                "limit" to 2,
                "cursor" to segments["next_cursor"],
            ),
        )
        val page2Items = page2["items"] as List<*>
        assertEquals(1, page2Items.size)
        assertNull(page2["next_cursor"])
        val segment2 = page2Items.single() as Map<*, *>
        assertEquals(1_000L, segment2["start_ms"])
        assertEquals(1_200L, segment2["end_ms"])
        assertEquals(true, segment2["is_last"])

        val tampered = extracted + ("ref" to ((extracted["ref"] as String).dropLast(1) + "x"))
        assertThrows(IllegalArgumentException::class.java) { actions.audio(tampered) }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("audio.extract", mapOf("resource" to videoRef, "start_ms" to 100, "end_ms" to 100))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "audio.extract",
                mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 10_000, "sample_rate" to 384_000, "channels" to 8),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.audio("video:external_primary:1")
        }

        backend.audioFailure = AudioExtractionException(AudioErrorCode.NO_AUDIO_TRACK, "媒体不包含音轨")
        assertThrows(AudioExtractionException::class.java) {
            actions.call("audio.extract", mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 1_000))
        }
        assertThrows(AudioExtractionException::class.java) {
            actions.call("audio.tracks", mapOf("resource" to videoRef))
        }
    }

    @Test
    fun unknownActionsAndMalformedResourcesFailExplicitly() {
        val actions = MediaActions(FakeBackend())
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.unknown", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("nope", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.get", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.get", mapOf("resource" to mapOf("kind" to "image")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.get", mapOf("resource" to mapOf("kind" to 42, "ref" to "image:external_primary:1")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.image(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.audio(null)
        }
        val backend = backendWithMedia()
        val actions2 = MediaActions(backend)
        val videoRef = "video:external_primary:1"
        val frame = actions2.call("video.frame", mapOf("resource" to videoRef, "position_ms" to 1_000))
        assertThrows(IllegalArgumentException::class.java) {
            actions2.call("audio.tracks", mapOf("resource" to frame))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions2.call("media.thumbnail", mapOf("resource" to frame))
        }
    }


    @Test
    fun mediaGetResolvesDerivedReferencesLightlyAndTheyRemainConsumable() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = mapOf(
            "kind" to "video",
            "ref" to "video:external_primary:1",
            "version" to "v1",
        )
        val segment = actions.call(
            "video.segment",
            mapOf("resource" to videoRef, "start_ms" to 1_000, "end_ms" to 4_000),
        )
        val frame = actions.call(
            "video.frame",
            mapOf("resource" to segment, "position_ms" to 500),
        )
        val thumbnail = actions.call(
            "media.thumbnail",
            mapOf("resource" to videoRef, "width" to 120, "height" to 80),
        )
        val audio = actions.call(
            "audio.extract",
            mapOf("resource" to videoRef, "start_ms" to 1_000, "end_ms" to 2_000),
        )
        val frames = actions.call(
            "video.frames",
            mapOf(
                "resource" to videoRef,
                "start_ms" to 0,
                "end_ms" to 1_000,
                "interval_ms" to 500,
                "max_frames" to 2,
            ),
        )
        val extractedFrame = (frames["items"] as List<*>)[1] as Map<*, *>

        val frameGet = actions.call("media.get", mapOf("resource" to frame))
        assertEquals("image", frameGet["kind"])
        assertEquals(frame["ref"], frameGet["ref"])
        assertEquals("v1", frameGet["version"])
        assertEquals("video:external_primary:1", frameGet["source_ref"])
        assertEquals(1_400L, frameGet["timestamp_ms"])
        assertEquals(500L, frameGet["position_ms"])
        assertEquals(1_500L, frameGet["requested_ms"])
        assertEquals(400L, frameGet["relative_timestamp_ms"])
        assertEquals(1_000L, frameGet["segment_start_ms"])
        assertEquals(4_000L, frameGet["segment_end_ms"])
        assertEquals("image/jpeg", frameGet["mime_type"])
        assertEquals(64, frameGet["width"])
        assertFalse(frameGet.containsKey("data_base64"))
        assertFalse(frameGet.containsKey("uri"))
        assertArrayEquals(jpeg(64 + 1_400), actions.image(frameGet).data)

        val frameGetByString = actions.call("media.get", mapOf("resource" to frame["ref"] as String))
        assertEquals("image", frameGetByString["kind"])
        assertEquals(1_400L, frameGetByString["timestamp_ms"])

        val extractedGet = actions.call("media.get", mapOf("resource" to extractedFrame))
        assertEquals("image", extractedGet["kind"])
        assertEquals(515L, extractedGet["timestamp_ms"])
        assertFalse(extractedGet.containsKey("data_base64"))
        assertEquals("image/jpeg", actions.image(extractedGet).mimeType)

        val thumbGet = actions.call("media.get", mapOf("resource" to thumbnail))
        assertEquals("image", thumbGet["kind"])
        assertEquals(thumbnail["ref"], thumbGet["ref"])
        assertEquals("v1", thumbGet["version"])
        assertEquals("video:external_primary:1", thumbGet["source_ref"])
        assertEquals("image/jpeg", thumbGet["mime_type"])
        assertEquals(120, thumbGet["width"])
        assertEquals(80, thumbGet["height"])
        assertFalse(thumbGet.containsKey("size_bytes"))
        assertFalse(thumbGet.containsKey("data_base64"))
        val thumbInput = actions.image(thumbGet)
        assertEquals("image/jpeg", thumbInput.mimeType)
        assertTrue(thumbInput.data.size > 2)

        val segmentGet = actions.call("media.get", mapOf("resource" to segment))
        assertEquals("video", segmentGet["kind"])
        assertEquals(segment["ref"], segmentGet["ref"])
        assertEquals("v1", segmentGet["version"])
        assertEquals("video:external_primary:1", segmentGet["source_ref"])
        assertEquals(1_000L, segmentGet["start_ms"])
        assertEquals(4_000L, segmentGet["end_ms"])
        assertEquals(3_000L, segmentGet["duration_ms"])
        assertFalse(segmentGet.containsKey("data_base64"))
        val segmentFrame = actions.call(
            "video.frame",
            mapOf("resource" to segmentGet, "position_ms" to 500),
        )
        assertEquals(1_400L, segmentFrame["timestamp_ms"])
        assertArrayEquals(jpeg(64 + 1_400), actions.image(segmentFrame).data)

        val audioGet = actions.call("media.get", mapOf("resource" to audio))
        assertEquals("audio", audioGet["kind"])
        assertEquals(audio["ref"], audioGet["ref"])
        assertEquals("v1", audioGet["version"])
        assertEquals("video:external_primary:1", audioGet["source_ref"])
        assertEquals(0, audioGet["track_index"])
        assertEquals(1_000L, audioGet["start_ms"])
        assertEquals(2_000L, audioGet["end_ms"])
        assertEquals(1_000L, audioGet["duration_ms"])
        assertEquals(16_000, audioGet["sample_rate"])
        assertEquals(1, audioGet["channels"])
        assertEquals(PCM_S16LE, audioGet["encoding"])
        assertEquals(16_000L, audioGet["sample_count"])
        assertEquals(32_000L, audioGet["byte_length"])
        assertEquals(true, audioGet["is_last"])
        assertFalse(audioGet.containsKey("data_base64"))
        assertEquals(32_000, actions.audio(audioGet).data.size)

        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.get",
                mapOf("resource" to mapOf("kind" to "video", "ref" to frame["ref"] as String, "version" to "v1")),
            )
        }
        val tampered = (frame["ref"] as String).dropLast(1) + if ((frame["ref"] as String).endsWith("x")) "y" else "x"
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.get",
                mapOf("resource" to mapOf("kind" to "image", "ref" to tampered, "version" to "v1")),
            )
        }
    }

    @Test
    fun derivedReferencesMapVersionMismatchToMediaStaleException() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = mapOf(
            "kind" to "video",
            "ref" to "video:external_primary:1",
            "version" to "v1",
        )
        val segment = actions.call(
            "video.segment",
            mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 2_000),
        )
        val frame = actions.call("video.frame", mapOf("resource" to segment, "position_ms" to 500))
        val thumbnail = actions.call(
            "media.thumbnail",
            mapOf("resource" to videoRef, "width" to 64, "height" to 64),
        )
        val audio = actions.call(
            "audio.extract",
            mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 1_000),
        )

        backend.items["video:external_primary:1"] =
            backend.items.getValue("video:external_primary:1").copy(version = "v2")

        for (derived in listOf(frame, thumbnail, segment, audio)) {
            assertThrows(MediaStaleException::class.java) {
                actions.call("media.get", mapOf("resource" to derived))
            }
        }
        assertThrows(MediaStaleException::class.java) {
            actions.call(
                "media.get",
                mapOf(
                    "resource" to mapOf(
                        "kind" to "image",
                        "ref" to frame["ref"] as String,
                        "version" to "v1",
                    ),
                ),
            )
        }
        assertThrows(MediaStaleException::class.java) { actions.image(frame) }
        assertThrows(MediaStaleException::class.java) { actions.image(thumbnail) }
        assertThrows(MediaStaleException::class.java) { actions.audio(audio) }
        assertThrows(MediaStaleException::class.java) {
            actions.call("video.info", mapOf("resource" to segment))
        }

        backend.items["image:external_primary:1"] =
            backend.items.getValue("image:external_primary:1").copy(version = "v2")
        assertThrows(MediaStaleException::class.java) {
            actions.call(
                "media.get",
                mapOf(
                    "resource" to mapOf(
                        "kind" to "image",
                        "ref" to "image:external_primary:1",
                        "version" to "v1",
                    ),
                ),
            )
        }
    }

    @Test
    fun mediaReadCapsAtTwoMiBWhileModelImageReadKeepsThirtyTwoMiB() {
        val backend = backendWithMedia()
        val largeBytes = jpeg(9) + ByteArray(2 * 1024 * 1024 + 16) { (it and 0xFF).toByte() }
        val item = backend.putImage("image:external_primary:9", bytes = largeBytes)
        val actions = MediaActions(backend)
        val resource = mapOf("kind" to "image", "ref" to item.id, "version" to "v1")

        assertThrows(IllegalArgumentException::class.java) {
            actions.call("media.read", mapOf("resource" to resource))
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.read",
                mapOf("resource" to resource, "max_bytes" to 2 * 1024 * 1024 + 1),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call(
                "media.read",
                mapOf("resource" to resource, "max_bytes" to 2 * 1024 * 1024),
            )
        }

        val small = actions.call("media.read", mapOf("resource" to mapOf("kind" to "image", "ref" to "image:external_primary:1", "version" to "v1")))
        assertArrayEquals(jpeg(1), Base64.getDecoder().decode(small["data_base64"] as String))

        val input = actions.image(resource)
        assertEquals(largeBytes.size, input.data.size)
        assertArrayEquals(largeBytes, input.data)
        assertEquals("image/jpeg", input.mimeType)
    }

    @Test
    fun derivedReferencesAreDeviceBoundAndAudioReferenceChecksVersion() {
        val backend = backendWithMedia()
        val actions = MediaActions(backend)
        val videoRef = "video:external_primary:1"
        val segment = actions.call(
            "video.segment",
            mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 2_000),
        )
        val frame = actions.call("video.frame", mapOf("resource" to segment, "position_ms" to 500))
        val audio = actions.call("audio.extract", mapOf("resource" to videoRef, "start_ms" to 0, "end_ms" to 1_000))

        val otherBackend = backendWithMedia()
        otherBackend.token = ByteArray(32) { 1 }
        val otherActions = MediaActions(otherBackend)
        assertThrows(IllegalArgumentException::class.java) {
            otherActions.image(frame)
        }
        assertThrows(IllegalArgumentException::class.java) {
            otherActions.audio(audio)
        }
        assertThrows(IllegalArgumentException::class.java) {
            otherActions.call("video.info", mapOf("resource" to segment))
        }

        backend.items[videoRef] = backend.items.getValue(videoRef).copy(version = "v2")
        assertThrows(IllegalArgumentException::class.java) {
            actions.audio(audio)
        }
        assertThrows(IllegalArgumentException::class.java) {
            actions.call("video.info", mapOf("resource" to segment))
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
