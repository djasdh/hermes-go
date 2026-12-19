package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.audio.AudioChunk
import io.github.djasdh.hermes_go.offline.audio.AudioErrorCode
import io.github.djasdh.hermes_go.offline.audio.AudioExtractionException
import io.github.djasdh.hermes_go.offline.audio.AudioTrackInfo
import io.github.djasdh.hermes_go.offline.audio.PCM_S16LE
import io.github.djasdh.hermes_go.offline.audio.VideoAudioRequest
import io.github.djasdh.hermes_go.offline.frames.ExtractRequest
import io.github.djasdh.hermes_go.offline.frames.FrameOptions
import io.github.djasdh.hermes_go.offline.frames.VideoFrame
import io.github.djasdh.hermes_go.offline.frames.VideoInfo
import io.github.djasdh.hermes_go.offline.media.Album
import io.github.djasdh.hermes_go.offline.media.MediaAccessStatus
import io.github.djasdh.hermes_go.offline.media.MediaCursor
import io.github.djasdh.hermes_go.offline.media.MediaIds
import io.github.djasdh.hermes_go.offline.media.MediaInvalidArgumentException
import io.github.djasdh.hermes_go.offline.media.MediaItem
import io.github.djasdh.hermes_go.offline.media.MediaItemType
import io.github.djasdh.hermes_go.offline.media.MediaPage
import io.github.djasdh.hermes_go.offline.media.MediaQuery
import io.github.djasdh.hermes_go.offline.media.MediaQueryRules
import io.github.djasdh.hermes_go.offline.media.MediaSort
import io.github.djasdh.hermes_go.offline.media.MediaThumbnailRules
import io.github.djasdh.hermes_go.offline.media.ParsedMediaId
import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.ImageInput
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 资源版本或派生引用已失效；公共分发层可映射为 CHANGED。 */
class MediaStaleException(message: String) : IllegalArgumentException(message)

/**
 * 媒体 / 视频 / 声音三个工具组的原子组合实现。
 *
 * 对外只暴露快照与可回查引用：调用方不接触 Android URI、路径或数据库键。
 * 所有引用都重新校验来源权限、版本、片段范围与设备签名；帧与音频不依赖内存缓存，
 * 可从原视频引用重新生成。
 */
class MediaActions private constructor(
    private val backend: MediaActionsBackend,
    @Suppress("UNUSED_PARAMETER") context: Context?,
) {
    constructor(context: Context) : this(AndroidMediaActionsBackend(context), context)

    internal constructor(backend: MediaActionsBackend) : this(backend, null)

    private val refs = MediaRefCodec(backend.deviceToken)

    /**
     * 分发原子操作。name 接受 `media.list`、`video.frame`、`audio.extract` 等完整名，
     * 也接受 `list`/`frame`/`extract` 这类无歧义短名。
     */
    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> {
        return when (val action = resolveAction(name, args)) {
            "media.access" -> handleMediaAccess()
            "media.albums" -> handleMediaAlbums(args)
            "media.images" -> handleMediaList(args, forcedKind = MediaItemType.IMAGE)
            "media.videos" -> handleMediaList(args, forcedKind = MediaItemType.VIDEO)
            "media.list" -> handleMediaList(args, forcedKind = null)
            "media.get" -> handleMediaGet(args)
            "media.thumbnail" -> handleMediaThumbnail(args)
            "media.read" -> handleMediaRead(args)
            "video.info" -> handleVideoInfo(args)
            "video.frame" -> handleVideoFrame(args)
            "video.frames" -> handleVideoFrames(args)
            "video.segment" -> handleVideoSegment(args)
            "video.audio" -> handleAudioExtract(args)
            "audio.tracks" -> handleAudioTracks(args)
            "audio.extract" -> handleAudioExtract(args)
            "audio.segments" -> handleAudioSegments(args)
            else -> throw IllegalArgumentException("未知操作：$action")
        }
    }

    /** 供 H/G/I 使用的 M01 图片输入；支持原图、缩略图与视频帧引用。 */
    fun image(resource: Any?): ImageInput {
        val arg = parseResource(resource)
        require(arg.kind == null || arg.kind == "image") {
            "image 输入必须是图片类资源，收到 kind=${arg.kind}"
        }
        val ref = arg.ref
        return when {
            refs.isPrefix(PREFIX_FRAME, ref) -> {
                val frameRef = decodeFrameRef(ref)
                val frame = resolveFrame(frameRef, arg)
                val normalized = backend.normalizeImage(frame.data, frame.mimeType)
                ImageInput(normalized.data, normalized.mimeType, frameRef.rotationDegrees)
            }
            refs.isPrefix(PREFIX_THUMBNAIL, ref) -> {
                val thumbRef = decodeThumbnailRef(ref)
                val item = resolveOriginalMedia(thumbRef.sourceRef, setOf(MediaItemType.IMAGE, MediaItemType.VIDEO))
                requireTokenVersion(arg, thumbRef.sourceVersion)
                requireCurrentVersion(item, thumbRef.sourceVersion)
                checkVersionAgainst(arg, versionOf(item))
                val thumb = backend.thumbnail(item.id, thumbRef.width, thumbRef.height, thumbRef.mimeType)
                require(thumb.data.isNotEmpty()) { "缩略图内容为空" }
                val normalized = backend.normalizeImage(thumb.data, thumb.mimeType)
                ImageInput(normalized.data, normalized.mimeType, 0)
            }
            else -> {
                val parsed = parseMediaRef(ref)
                require(parsed.type == MediaItemType.IMAGE) {
                    "image 输入需要图片引用，收到 ${parsed.type}"
                }
                val item = resolveFullMedia(parsed, arg)
                require((item.sizeBytes ?: 0L) <= MAX_MODEL_READ_BYTES.toLong()) {
                    "图片超过读取上限 $MAX_MODEL_READ_BYTES 字节"
                }
                val data = backend.readMedia(item, MAX_MODEL_READ_BYTES)
                val normalized = backend.normalizeImage(data, item.mimeType)
                ImageInput(
                    normalized.data,
                    normalized.mimeType,
                    normalizeRotationDegrees(item.rotationDegrees ?: 0),
                )
            }
        }
    }

    /** 供 H/G/I 使用的 M01 音频输入；只接受音频片段引用，并重新解码实际区间。 */
    fun audio(resource: Any?): AudioInput {
        val arg = parseResource(resource)
        require(arg.kind == null || arg.kind == "audio") {
            "audio 输入必须是音频片段资源，收到 kind=${arg.kind}"
        }
        val audioRef = decodeAudioRef(arg.ref)
        val item = resolveOriginalMedia(audioRef.sourceRef, setOf(MediaItemType.VIDEO, AUDIO_TYPE))
        requireTokenVersion(arg, audioRef.sourceVersion)
        requireCurrentVersion(item, audioRef.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        val request = VideoAudioRequest(
            uri = item.uri,
            trackIndex = audioRef.trackIndex,
            startMs = audioRef.originStartMs,
            endMs = audioRef.originEndMs,
            sampleRate = audioRef.sampleRate,
            channels = audioRef.channels,
            encoding = audioRef.encoding,
            chunkDurationMs = audioRef.chunkDurationMs,
            overlapMs = audioRef.overlapMs,
        )
        val chunk = backend.audioChunks(request).firstOrNull { it.index == audioRef.chunkIndex }
            ?: throw IllegalStateException("音频片段已失效或不存在")
        require(chunk.startMs == audioRef.actualStartMs && chunk.endMs == audioRef.actualEndMs) {
            "音频片段实际区间已变化"
        }
        require(chunk.data.isNotEmpty()) { "音频片段没有数据" }
        require(chunk.data.size <= MAX_AUDIO_SEGMENT_BYTES) {
            "音频片段超过大小上限 $MAX_AUDIO_SEGMENT_BYTES 字节"
        }
        return AudioInput(chunk.data, chunk.sampleRate, chunk.channels, chunk.encoding)
    }

    // ---------- media ----------

    private fun handleMediaAccess(): Map<String, Any?> {
        val status: MediaAccessStatus = backend.accessStatus()
        return linkedMapOf(
            "images" to status.images,
            "videos" to status.videos,
        )
    }

    private fun handleMediaAlbums(args: Map<String, Any?>): Map<String, Any?> {
        val limit = pageLimit(args)
        val offset = offsetCursor(args.stringArg("cursor"))
        val albums = backend.listAlbums()
        return pageOf(albums, offset, limit) { albumToMap(it) }
    }

    private fun handleMediaList(args: Map<String, Any?>, forcedKind: String?): Map<String, Any?> {
        val types = resolveListTypes(args, forcedKind)
        val mimeTypes = (args.stringListArg("mime_types") ?: args.stringListArg("mimeTypes"))?.map { mime ->
            require(mime.isNotBlank()) { "mime_type 不能为空" }
            mime.trim()
        }
        val albumId = args.stringArg("album_id")?.trim()?.takeIf { it.isNotEmpty() }
        val fromTime = args.longArg("from_time")
        val toTime = args.longArg("to_time")
        val modifiedAfter = args.longArg("modified_after")
        val limit = pageLimit(args)
        val sort = args.stringArg("sort")?.trim()?.takeIf { it.isNotEmpty() } ?: MediaSort.TAKEN_AT_DESC
        val cursor = args.stringArg("cursor")?.trim()
        if (cursor != null) offsetCursor(cursor)

        val query = MediaQuery(
            types = types,
            mimeTypes = mimeTypes,
            albumId = albumId,
            cursor = cursor,
            fromTime = fromTime,
            toTime = toTime,
            modifiedAfter = modifiedAfter,
            limit = limit,
            sort = sort,
        )
        try {
            MediaQueryRules.normalize(query)
        } catch (error: MediaInvalidArgumentException) {
            throw IllegalArgumentException(error.message ?: "媒体查询参数无效", error)
        }
        val page: MediaPage = backend.queryMedia(query)
        val access = backend.accessStatus()
        return linkedMapOf(
            "items" to page.items.map { mediaItemToMap(it) },
            "permission" to when (types?.singleOrNull()) {
                MediaItemType.IMAGE -> access.images
                MediaItemType.VIDEO -> access.videos
                else -> if (access.images == access.videos) access.images else "partial"
            },
            "next_cursor" to page.nextCursor,
        )
    }

    private fun handleMediaGet(args: Map<String, Any?>): Map<String, Any?> {
        val arg = args.resourceArg()
        val ref = arg.ref
        return when {
            refs.isPrefix(PREFIX_FRAME, ref) -> derivedFrameGet(arg)
            refs.isPrefix(PREFIX_THUMBNAIL, ref) -> derivedThumbnailGet(arg)
            refs.isPrefix(PREFIX_VIDEO_SEGMENT, ref) -> derivedVideoSegmentGet(arg)
            refs.isPrefix(PREFIX_AUDIO_SEGMENT, ref) -> derivedAudioSegmentGet(arg)
            else -> {
                val parsed = parseMediaRef(ref)
                require(
                    parsed.type == MediaItemType.IMAGE ||
                        parsed.type == MediaItemType.VIDEO ||
                        parsed.type == AUDIO_TYPE,
                ) {
                    "media.get 只接受图片、视频或独立音频引用"
                }
                arg.kind?.let { require(it == parsed.type) { "资源类型应为 ${parsed.type}，收到 $it" } }
                val item = resolveFullMedia(parsed, arg)
                mediaItemToMap(item)
            }
        }
    }

    private fun derivedFrameGet(arg: ResourceArg): Map<String, Any?> {
        val frameRef = decodeFrameRef(arg.ref)
        require(arg.kind == null || arg.kind == "image") {
            "资源类型应为 image，收到 ${arg.kind}"
        }
        val item = resolveOriginalMedia(frameRef.sourceRef, setOf(MediaItemType.VIDEO))
        requireTokenVersion(arg, frameRef.sourceVersion)
        requireCurrentVersion(item, frameRef.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        return linkedMapOf(
            "kind" to "image",
            "ref" to arg.ref,
            "version" to frameRef.sourceVersion,
            "source_ref" to item.id,
            "source_version" to frameRef.sourceVersion,
            "mime_type" to frameRef.mimeType,
            "width" to frameRef.width,
            "height" to frameRef.height,
            "timestamp_ms" to frameRef.timestampMs,
            "position_ms" to frameRef.positionMs,
            "requested_ms" to frameRef.requestedAbsMs,
            "relative_timestamp_ms" to (frameRef.timestampMs - frameRef.segmentStartMs),
            "segment_start_ms" to frameRef.segmentStartMs,
            "segment_end_ms" to frameRef.segmentEndMs,
            "is_key_frame" to frameRef.isKeyFrame,
            "rotation_degrees" to frameRef.rotationDegrees,
        )
    }

    private fun derivedThumbnailGet(arg: ResourceArg): Map<String, Any?> {
        val thumbRef = decodeThumbnailRef(arg.ref)
        require(arg.kind == null || arg.kind == "image") {
            "资源类型应为 image，收到 ${arg.kind}"
        }
        val item = resolveOriginalMedia(thumbRef.sourceRef, setOf(MediaItemType.IMAGE, MediaItemType.VIDEO))
        requireTokenVersion(arg, thumbRef.sourceVersion)
        requireCurrentVersion(item, thumbRef.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        return linkedMapOf(
            "kind" to "image",
            "ref" to arg.ref,
            "version" to thumbRef.sourceVersion,
            "source_ref" to item.id,
            "source_version" to thumbRef.sourceVersion,
            "mime_type" to thumbRef.mimeType,
            "width" to thumbRef.width,
            "height" to thumbRef.height,
        )
    }

    private fun derivedVideoSegmentGet(arg: ResourceArg): Map<String, Any?> {
        val segment = decodeVideoSegmentRef(arg.ref)
        require(arg.kind == null || arg.kind == "video") {
            "资源类型应为 video，收到 ${arg.kind}"
        }
        val item = resolveOriginalMedia(segment.sourceRef, setOf(MediaItemType.VIDEO))
        requireTokenVersion(arg, segment.sourceVersion)
        requireCurrentVersion(item, segment.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        return linkedMapOf(
            "kind" to "video",
            "ref" to arg.ref,
            "version" to segment.sourceVersion,
            "source_ref" to item.id,
            "source_version" to segment.sourceVersion,
            "start_ms" to segment.startMs,
            "end_ms" to segment.endMs,
            "duration_ms" to (segment.endMs - segment.startMs),
            "mime_type" to item.mimeType,
        )
    }

    private fun derivedAudioSegmentGet(arg: ResourceArg): Map<String, Any?> {
        val audioRef = decodeAudioRef(arg.ref)
        require(arg.kind == null || arg.kind == "audio") {
            "资源类型应为 audio，收到 ${arg.kind}"
        }
        val item = resolveOriginalMedia(audioRef.sourceRef, setOf(MediaItemType.VIDEO, AUDIO_TYPE))
        requireTokenVersion(arg, audioRef.sourceVersion)
        requireCurrentVersion(item, audioRef.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        return linkedMapOf(
            "kind" to "audio",
            "ref" to arg.ref,
            "version" to audioRef.sourceVersion,
            "source_ref" to item.id,
            "source_version" to audioRef.sourceVersion,
            "track_index" to audioRef.trackIndex,
            "start_ms" to audioRef.actualStartMs,
            "end_ms" to audioRef.actualEndMs,
            "duration_ms" to (audioRef.actualEndMs - audioRef.actualStartMs),
            "sample_rate" to audioRef.sampleRate,
            "channels" to audioRef.channels,
            "encoding" to audioRef.encoding,
            "sample_count" to audioRef.sampleCount,
            "byte_length" to (audioRef.sampleCount * audioRef.channels * 2L),
            "is_last" to audioRef.isLast,
            "mime_type" to item.mimeType,
        )
    }

    private fun handleMediaThumbnail(args: Map<String, Any?>): Map<String, Any?> {
        val arg = args.resourceArg()
        val parsed = parseMediaRef(arg.ref)
        require(parsed.type == MediaItemType.IMAGE || parsed.type == MediaItemType.VIDEO) {
            "media.thumbnail 只接受图片或视频引用"
        }
        arg.kind?.let { require(it == parsed.type) { "资源类型应为 ${parsed.type}，收到 $it" } }
        val item = resolveFullMedia(parsed, arg)

        val width = args.intArg("width") ?: DEFAULT_THUMBNAIL_DIMENSION
        val height = args.intArg("height") ?: DEFAULT_THUMBNAIL_DIMENSION
        require(width in 1..MediaThumbnailRules.MAX_DIMENSION) {
            "缩略图宽度必须在 1..${MediaThumbnailRules.MAX_DIMENSION} 之间"
        }
        require(height in 1..MediaThumbnailRules.MAX_DIMENSION) {
            "缩略图高度必须在 1..${MediaThumbnailRules.MAX_DIMENSION} 之间"
        }
        val mimeType = args.stringArg("mime_type")?.trim()?.lowercase()
            ?: MediaThumbnailRules.MIME_JPEG
        require(mimeType in MediaThumbnailRules.SUPPORTED_MIME_TYPES) {
            "不支持的缩略图编码：$mimeType"
        }
        val thumb = backend.thumbnail(item.id, width, height, mimeType)
        require(thumb.data.isNotEmpty()) { "缩略图内容为空" }
        val sourceVersion = versionOf(item)
        val ref = refs.encode(
            PREFIX_THUMBNAIL,
            listOf(
                item.id,
                sourceVersion,
                width.toString(),
                height.toString(),
                mimeType,
                item.type,
            ),
        )
        return linkedMapOf(
            "kind" to "image",
            "ref" to ref,
            "version" to sourceVersion,
            "source_ref" to item.id,
            "source_version" to sourceVersion,
            "mime_type" to thumb.mimeType,
            "width" to thumb.width,
            "height" to thumb.height,
            "size_bytes" to thumb.data.size.toLong(),
        )
    }

    private fun handleMediaRead(args: Map<String, Any?>): Map<String, Any?> {
        val arg = args.resourceArg()
        val parsed = parseMediaRef(arg.ref)
        require(parsed.type == MediaItemType.IMAGE || parsed.type == MediaItemType.VIDEO) {
            "media.read 只接受图片或视频原件引用"
        }
        arg.kind?.let { require(it == parsed.type) { "资源类型应为 ${parsed.type}，收到 $it" } }
        val item = resolveFullMedia(parsed, arg)
        val maxBytes = args.intArg("max_bytes")?.also {
            require(it in 1..MAX_ACTION_READ_BYTES) {
                "max_bytes 必须在 1..$MAX_ACTION_READ_BYTES 之间"
            }
        } ?: MAX_ACTION_READ_BYTES
        val declared = item.sizeBytes
        require(declared == null || declared <= maxBytes.toLong()) {
            "媒体大小超过读取上限 $maxBytes 字节"
        }
        val data = backend.readMedia(item, maxBytes)
        require(data.size <= maxBytes) { "媒体大小超过读取上限 $maxBytes 字节" }
        val result = mediaItemToMap(item).toMutableMap()
        result["size_bytes"] = data.size.toLong()
        result["encoding"] = "base64"
        result["data_base64"] = Base64.getEncoder().encodeToString(data)
        result["sha256"] = sha256Hex(data)
        return result
    }

    // ---------- video ----------

    private fun handleVideoInfo(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveVideoSource(args.resourceArg())
        val info = backend.videoInfo(source.item.uri)
        val absStart = source.startMs
        val absEnd = source.endMs ?: info.durationMs
        require(absStart >= 0 && absEnd > absStart) { "视频区间无效" }
        require(absEnd <= info.durationMs) { "视频片段超出当前媒体时长" }
        return linkedMapOf(
            "kind" to "video",
            "ref" to source.ref,
            "version" to source.sourceVersion,
            "source_ref" to source.item.id,
            "source_version" to source.sourceVersion,
            "start_ms" to absStart,
            "end_ms" to absEnd,
            "duration_ms" to (absEnd - absStart),
            "width" to info.width,
            "height" to info.height,
            "rotation_degrees" to info.rotationDegrees,
            "audio_track_count" to info.audioTrackCount,
            "has_audio" to info.hasAudio,
            "frame_rate" to info.frameRate,
            "video_codec" to info.videoCodec,
            "mime_type" to source.item.mimeType,
            "display_name" to source.item.displayName,
        )
    }

    private fun handleVideoFrame(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveVideoSource(args.resourceArg())
        val info = backend.videoInfo(source.item.uri)
        val absStart = source.startMs
        val absEnd = source.endMs ?: info.durationMs
        require(absStart >= 0 && absEnd > absStart) { "视频区间无效" }
        require(absEnd <= info.durationMs) { "视频片段超出当前媒体时长" }
        val positionMs = args.longArg("position_ms") ?: args.longArg("position") ?: 0L
        require(positionMs >= 0) { "position_ms 不能为负数" }
        require(positionMs < absEnd - absStart) { "position_ms 超出视频片段时长" }
        val requestedAbs = absStart + positionMs
        val options = frameOptions(args)
        val frame = backend.videoFrame(source.item.uri, requestedAbs, options)
        return frameSnapshot(
            source = source,
            frame = frame,
            positionMs = positionMs,
            requestedAbsMs = frame.requestedMs,
            options = options,
            mode = FRAME_MODE_SINGLE,
            sourceEndAbsMs = source.endMs,
        )
    }

    private fun handleVideoFrames(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveVideoSource(args.resourceArg())
        val info = backend.videoInfo(source.item.uri)
        val sourceStartAbs = source.startMs
        val sourceEndAbs = source.endMs ?: info.durationMs
        require(sourceStartAbs >= 0 && sourceEndAbs > sourceStartAbs) { "视频区间无效" }
        require(sourceEndAbs <= info.durationMs) { "视频片段超出当前媒体时长" }
        val sourceDuration = sourceEndAbs - sourceStartAbs
        val startMs = args.longArg("start_ms") ?: 0L
        val endMs = args.longArg("end_ms") ?: sourceDuration
        require(startMs >= 0) { "start_ms 不能为负数" }
        require(endMs > startMs) { "end_ms 必须大于 start_ms" }
        require(endMs <= sourceDuration) { "抽帧区间超出视频时长" }
        val intervalMs = args.longArg("interval_ms")
            ?: throw IllegalArgumentException("缺少 interval_ms 参数")
        require(intervalMs > 0) { "interval_ms 必须大于 0" }
        val maxFrames = args.intArg("max_frames") ?: args.intArg("limit") ?: DEFAULT_VIDEO_FRAMES
        require(maxFrames in 1..MAX_VIDEO_FRAMES) {
            "max_frames 必须在 1..$MAX_VIDEO_FRAMES 之间"
        }
        val options = frameOptions(args)
        val request = ExtractRequest(
            uri = source.item.uri,
            startMs = sourceStartAbs + startMs,
            endMs = sourceStartAbs + endMs,
            intervalMs = intervalMs,
            maxFrames = maxFrames,
        )
        val frames = backend.videoFrames(source.item.uri, request, options)
        require(frames.size <= maxFrames) { "抽帧结果超出 max_frames 上限" }
        val items = frames.map { frame ->
            frameSnapshot(
                source = source,
                frame = frame,
                positionMs = frame.requestedMs - sourceStartAbs,
                requestedAbsMs = frame.requestedMs,
                options = options,
                mode = FRAME_MODE_EXTRACT,
                sourceEndAbsMs = sourceEndAbs,
            )
        }
        return linkedMapOf(
            "items" to items,
            "next_cursor" to null,
        )
    }

    private fun handleVideoSegment(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveVideoSource(args.resourceArg())
        val info = backend.videoInfo(source.item.uri)
        val parentStartAbs = source.startMs
        val parentEndAbs = source.endMs ?: info.durationMs
        require(parentStartAbs >= 0 && parentEndAbs > parentStartAbs) { "视频区间无效" }
        require(parentEndAbs <= info.durationMs) { "视频片段超出当前媒体时长" }
        val parentDuration = parentEndAbs - parentStartAbs
        val startRel = args.longArg("start_ms") ?: 0L
        require(startRel >= 0) { "start_ms 不能为负数" }
        val endRel = when {
            args.longArg("end_ms") != null -> args.longArg("end_ms")!!
            args.longArg("duration_ms") != null -> {
                val duration = args.longArg("duration_ms")!!
                require(duration > 0) { "duration_ms 必须大于 0" }
                require(duration <= Long.MAX_VALUE - startRel) { "视频片段范围溢出" }
                startRel + duration
            }
            else -> throw IllegalArgumentException("缺少 end_ms 或 duration_ms 参数")
        }
        require(endRel > startRel) { "end_ms 必须大于 start_ms" }
        require(endRel <= parentDuration) { "视频片段超出视频时长" }
        require(endRel - startRel <= MAX_SEGMENT_MS) {
            "视频片段超过最大时长 $MAX_SEGMENT_MS 毫秒"
        }
        val absStart = parentStartAbs + startRel
        val absEnd = parentStartAbs + endRel
        val ref = refs.encode(
            PREFIX_VIDEO_SEGMENT,
            listOf(
                source.item.id,
                source.sourceVersion,
                absStart.toString(),
                absEnd.toString(),
            ),
        )
        return linkedMapOf(
            "kind" to "video",
            "ref" to ref,
            "version" to source.sourceVersion,
            "source_ref" to source.item.id,
            "source_version" to source.sourceVersion,
            "start_ms" to absStart,
            "end_ms" to absEnd,
            "duration_ms" to (absEnd - absStart),
            "mime_type" to source.item.mimeType,
        )
    }

    // ---------- audio ----------

    private fun handleAudioTracks(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveAudioSource(args.resourceArg())
        val limit = pageLimit(args)
        val offset = offsetCursor(args.stringArg("cursor"))
        val tracks = backend.audioTracks(source.item.uri)
        return pageOf(tracks, offset, limit) { trackToMap(it) }
    }

    private fun handleAudioExtract(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveAudioSource(args.resourceArg())
        val durationMs = audioDurationMs(source)
        val range = resolveAudioRange(source, durationMs, args)
        val sampleRate = args.intArg("sample_rate") ?: DEFAULT_SAMPLE_RATE
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            "sample_rate 必须在 $MIN_SAMPLE_RATE..$MAX_SAMPLE_RATE 之间"
        }
        val channels = args.intArg("channels") ?: DEFAULT_CHANNELS
        require(channels in 1..MAX_CHANNELS) { "channels 必须在 1..$MAX_CHANNELS 之间" }
        val encoding = args.stringArg("encoding")?.trim()?.uppercase() ?: PCM_S16LE
        if (encoding != PCM_S16LE) {
            throw AudioExtractionException(
                AudioErrorCode.UNSUPPORTED_ENCODING,
                "不支持的音频编码：$encoding，仅支持 $PCM_S16LE",
            )
        }
        val trackIndex = args.intArg("track_index")
        require(trackIndex == null || trackIndex >= 0) { "track_index 不能为负数" }
        val span = range.absEnd - range.absStart
        require(span in 1..MAX_AUDIO_RANGE_MS) {
            "音频区间必须在 1..$MAX_AUDIO_RANGE_MS 毫秒之间"
        }
        require(pcmByteSize(span, sampleRate, channels) <= MAX_AUDIO_SEGMENT_BYTES.toLong()) {
            "音频片段超过大小上限 $MAX_AUDIO_SEGMENT_BYTES 字节"
        }
        val request = VideoAudioRequest(
            uri = source.item.uri,
            trackIndex = trackIndex,
            startMs = range.absStart,
            endMs = range.absEnd,
            sampleRate = sampleRate,
            channels = channels,
            encoding = encoding,
            chunkDurationMs = span,
            overlapMs = 0L,
        )
        val chunks = backend.audioChunks(request)
        val chunk = chunks.firstOrNull { it.index == 0 }
            ?: chunks.firstOrNull()
            ?: throw IllegalStateException("指定区间没有可提取的音频")
        require(chunk.data.isNotEmpty()) { "指定区间没有可提取的音频" }
        require(chunk.data.size <= MAX_AUDIO_SEGMENT_BYTES) {
            "音频片段超过大小上限 $MAX_AUDIO_SEGMENT_BYTES 字节"
        }
        val ref = encodeAudioRef(source, request, chunk)
        return audioSnapshot(source, chunk, ref)
    }

    private fun handleAudioSegments(args: Map<String, Any?>): Map<String, Any?> {
        val source = resolveAudioSource(args.resourceArg())
        val durationMs = audioDurationMs(source)
        val range = resolveAudioRange(source, durationMs, args)
        val sampleRate = args.intArg("sample_rate") ?: DEFAULT_SAMPLE_RATE
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            "sample_rate 必须在 $MIN_SAMPLE_RATE..$MAX_SAMPLE_RATE 之间"
        }
        val channels = args.intArg("channels") ?: DEFAULT_CHANNELS
        require(channels in 1..MAX_CHANNELS) { "channels 必须在 1..$MAX_CHANNELS 之间" }
        val encoding = args.stringArg("encoding")?.trim()?.uppercase() ?: PCM_S16LE
        if (encoding != PCM_S16LE) {
            throw AudioExtractionException(
                AudioErrorCode.UNSUPPORTED_ENCODING,
                "不支持的音频编码：$encoding，仅支持 $PCM_S16LE",
            )
        }
        val trackIndex = args.intArg("track_index")
        require(trackIndex == null || trackIndex >= 0) { "track_index 不能为负数" }
        val rangeMs = range.absEnd - range.absStart
        require(rangeMs in 1..MAX_AUDIO_RANGE_MS) {
            "音频区间必须在 1..$MAX_AUDIO_RANGE_MS 毫秒之间"
        }
        require(pcmByteSize(rangeMs, sampleRate, channels) <= MAX_AUDIO_SEGMENT_BYTES.toLong()) {
            "音频片段超过大小上限 $MAX_AUDIO_SEGMENT_BYTES 字节"
        }
        val chunkDurationMs = args.longArg("chunk_duration_ms") ?: DEFAULT_AUDIO_CHUNK_MS
        require(chunkDurationMs in MIN_AUDIO_CHUNK_MS..MAX_AUDIO_RANGE_MS) {
            "chunk_duration_ms 必须在 $MIN_AUDIO_CHUNK_MS..$MAX_AUDIO_RANGE_MS 毫秒之间"
        }
        val overlapMs = args.longArg("overlap_ms") ?: 0L
        require(overlapMs >= 0) { "overlap_ms 不能为负数" }
        require(overlapMs < chunkDurationMs) { "overlap_ms 必须小于 chunk_duration_ms" }
        val stepMs = chunkDurationMs - overlapMs
        val estimatedChunks = ((rangeMs - 1) / stepMs) + 1
        require(estimatedChunks <= MAX_AUDIO_CHUNKS) {
            "分段数量超过上限 $MAX_AUDIO_CHUNKS，请增大 chunk_duration_ms"
        }
        val limit = pageLimit(args)
        val offset = offsetCursor(args.stringArg("cursor"))
        val request = VideoAudioRequest(
            uri = source.item.uri,
            trackIndex = trackIndex,
            startMs = range.absStart,
            endMs = range.absEnd,
            sampleRate = sampleRate,
            channels = channels,
            encoding = encoding,
            chunkDurationMs = chunkDurationMs,
            overlapMs = overlapMs,
        )
        val chunks = backend.audioChunks(request)
        require(chunks.size <= MAX_AUDIO_CHUNKS) { "分段数量超过上限 $MAX_AUDIO_CHUNKS" }
        val startIndex = offset.coerceAtMost(chunks.size)
        val endIndex = minOf(chunks.size.toLong(), startIndex.toLong() + limit.toLong()).toInt()
        val selected = chunks.subList(startIndex, endIndex)
        val items = selected.map { chunk ->
            audioSnapshot(source, chunk, encodeAudioRef(source, request, chunk))
        }
        val nextCursor = if (endIndex < chunks.size) MediaCursor.encode(endIndex) else null
        return linkedMapOf(
            "items" to items,
            "next_cursor" to nextCursor,
        )
    }

    // ---------- 引用解析 ----------

    private fun resolveAction(name: String, args: Map<String, Any?>): String {
        val raw = name.trim()
        require(raw.isNotEmpty()) { "操作名不能为空" }
        val groups = setOf("media", "video", "audio")
        if ('.' in raw) {
            val group = raw.substringBefore('.')
            val action = raw.substringAfter('.')
            require(group in groups && action.isNotBlank() && '.' !in action) {
                "未知操作：$name"
            }
            return "$group.$action"
        }
        if (raw in groups) {
            val action = args.stringArg("action")?.trim().orEmpty()
            require(action.isNotEmpty()) { "缺少 action 参数" }
            require('.' !in action) { "action 不能包含分组前缀：$action" }
            return "$raw.$action"
        }
        return when (raw) {
            "access", "albums", "list", "get", "thumbnail", "read", "images", "videos" -> "media.$raw"
            "info", "frame", "frames", "segment" -> "video.$raw"
            "tracks", "extract", "segments" -> "audio.$raw"
            else -> throw IllegalArgumentException("未知操作：$name")
        }
    }

    private fun parseMediaRef(ref: String): ParsedMediaId {
        val parts = ref.split(':', limit = 3)
        require(parts.size == 3) { "无效的媒体引用：$ref" }
        val type = parts[0]
        require(type == MediaItemType.IMAGE || type == MediaItemType.VIDEO || type == AUDIO_TYPE) {
            "不支持的媒体引用类型：$type"
        }
        val volume = parts[1]
        require(volume.isNotBlank() && !volume.contains(':')) { "无效的媒体卷名" }
        val numericId = parts[2].toLongOrNull()
        require(numericId != null && numericId > 0L) { "无效的媒体数字 ID" }
        return ParsedMediaId(type, volume, numericId)
    }

    private fun canonicalRef(parsed: ParsedMediaId): String =
        if (parsed.type == AUDIO_TYPE) {
            "$AUDIO_TYPE:${parsed.volume}:${parsed.numericId}"
        } else {
            MediaIds.encode(parsed.type, parsed.volume, parsed.numericId)
        }

    private fun resolveFullMedia(parsed: ParsedMediaId, arg: ResourceArg): MediaItem {
        val canonical = canonicalRef(parsed)
        val item = if (parsed.type == AUDIO_TYPE) {
            backend.getStandaloneAudio(canonical, arg.version)
        } else {
            backend.getMedia(canonical)
        }
        require(item.type == parsed.type) { "媒体类型与引用不一致" }
        require(item.id == canonical) { "媒体引用不一致" }
        checkVersionAgainst(arg, versionOf(item))
        return item
    }

    private fun resolveOriginalMedia(ref: String, allowedTypes: Set<String>): MediaItem {
        val parsed = parseMediaRef(ref)
        require(parsed.type in allowedTypes) {
            "资源类型应为 $allowedTypes，收到 ${parsed.type}"
        }
        val canonical = canonicalRef(parsed)
        val item = if (parsed.type == AUDIO_TYPE) {
            backend.getStandaloneAudio(canonical, null)
        } else {
            backend.getMedia(canonical)
        }
        require(item.type == parsed.type) { "媒体类型与引用不一致" }
        return item
    }

    private fun resolveAudioSource(arg: ResourceArg): VideoSource {
        val ref = arg.ref
        if (refs.isPrefix(PREFIX_AUDIO_SEGMENT, ref)) {
            require(arg.kind == null || arg.kind == "audio") {
                "音频操作需要音频资源，收到 kind=${arg.kind}"
            }
            val parsed = decodeAudioRef(ref)
            val item = resolveOriginalMedia(parsed.sourceRef, setOf(MediaItemType.VIDEO, AUDIO_TYPE))
            requireTokenVersion(arg, parsed.sourceVersion)
            requireCurrentVersion(item, parsed.sourceVersion)
            checkVersionAgainst(arg, versionOf(item))
            return VideoSource(item, item.id, 0L, null, versionOf(item))
        }
        val parsed = parseMediaRef(ref)
        if (parsed.type == AUDIO_TYPE) {
            require(arg.kind == null || arg.kind == "audio") {
                "音频操作需要音频资源，收到 kind=${arg.kind}"
            }
            val item = resolveFullMedia(parsed, arg)
            return VideoSource(item, item.id, 0L, null, versionOf(item))
        }
        return resolveVideoSource(arg)
    }

    private fun audioDurationMs(source: VideoSource): Long {
        if (source.item.type == AUDIO_TYPE) {
            source.item.durationMs?.takeIf { it > 0L }?.let { return it }
        }
        return backend.videoInfo(source.item.uri).durationMs
    }

    private fun resolveVideoSource(arg: ResourceArg): VideoSource {
        require(arg.kind == null || arg.kind == "video") {
            "视频操作需要视频资源，收到 kind=${arg.kind}"
        }
        val ref = arg.ref
        if (refs.isPrefix(PREFIX_VIDEO_SEGMENT, ref)) {
            val segment = decodeVideoSegmentRef(ref)
            val item = resolveOriginalMedia(segment.sourceRef, setOf(MediaItemType.VIDEO))
            requireCurrentVersion(item, segment.sourceVersion)
            checkVersionAgainst(arg, versionOf(item))
            return VideoSource(item, ref, segment.startMs, segment.endMs, segment.sourceVersion)
        }
        val parsed = parseMediaRef(ref)
        require(parsed.type == MediaItemType.VIDEO) {
            "视频操作需要视频引用，收到 ${parsed.type}"
        }
        val item = resolveFullMedia(parsed, arg)
        return VideoSource(item, item.id, 0L, null, versionOf(item))
    }

    private fun decodeVideoSegmentRef(ref: String): VideoSegmentRef {
        val fields = refs.decode(PREFIX_VIDEO_SEGMENT, ref)
        require(fields.size == 4) { "无效或已过期的视频片段引用" }
        val sourceRef = fields[0]
        val sourceVersion = fields[1]
        val start = fields.reqLong(2)
        val end = fields.reqLong(3)
        require(start >= 0 && end > start && end - start <= MAX_SEGMENT_MS) {
            "无效或已过期的视频片段引用"
        }
        return VideoSegmentRef(sourceRef, sourceVersion, start, end)
    }

    private fun decodeFrameRef(ref: String): FrameRef {
        val fields = refs.decode(PREFIX_FRAME, ref)
        require(fields.size == 19) { "无效或已过期的视频帧引用" }
        val segmentEnd = fields.optLong(5)
        val mode = fields[17]
        require(mode == FRAME_MODE_SINGLE || mode == FRAME_MODE_EXTRACT) {
            "无效或已过期的视频帧引用"
        }
        val requestedAbs = fields.reqLong(2)
        val positionMs = fields.reqLong(3)
        val segmentStart = fields.reqLong(4)
        val timestampMs = fields.reqLong(6)
        val mimeType = fields[7]
        val width = fields.reqInt(13)
        val height = fields.reqInt(14)
        val rotationDegrees = fields.reqInt(16)
        require(requestedAbs >= 0 && positionMs >= 0 && segmentStart >= 0 && timestampMs >= 0) {
            "无效或已过期的视频帧引用"
        }
        require(segmentEnd == null || (segmentEnd > segmentStart && segmentEnd - segmentStart <= MAX_SEGMENT_MS)) {
            "无效或已过期的视频帧引用"
        }
        require(mimeType in SUPPORTED_FRAME_MIME_TYPES && width > 0 && height > 0) {
            "无效或已过期的视频帧引用"
        }
        require(rotationDegrees == 0 || rotationDegrees == 90 || rotationDegrees == 180 || rotationDegrees == 270) {
            "无效或已过期的视频帧引用"
        }
        return FrameRef(
            sourceRef = fields[0],
            sourceVersion = fields[1],
            requestedAbsMs = fields.reqLong(2),
            positionMs = fields.reqLong(3),
            segmentStartMs = fields.reqLong(4),
            segmentEndMs = segmentEnd,
            timestampMs = fields.reqLong(6),
            mimeType = fields[7],
            maxWidth = fields.optInt(8),
            maxHeight = fields.optInt(9),
            quality = fields.optInt(10),
            keyFrameOnly = fields.reqBool(11),
            applyRotation = fields.reqBool(12),
            width = fields.reqInt(13),
            height = fields.reqInt(14),
            isKeyFrame = fields.optBool(15),
            rotationDegrees = fields.reqInt(16),
            mode = mode,
            sourceEndAbsMs = fields.optLong(18),
        )
    }

    private fun decodeThumbnailRef(ref: String): ThumbnailRef {
        val fields = refs.decode(PREFIX_THUMBNAIL, ref)
        require(fields.size == 6) { "无效或已过期的缩略图引用" }
        val width = fields.reqInt(2)
        val height = fields.reqInt(3)
        require(width in 1..MediaThumbnailRules.MAX_DIMENSION) { "无效或已过期的缩略图引用" }
        require(height in 1..MediaThumbnailRules.MAX_DIMENSION) { "无效或已过期的缩略图引用" }
        val mime = fields[4]
        require(mime in MediaThumbnailRules.SUPPORTED_MIME_TYPES) { "无效或已过期的缩略图引用" }
        val sourceKind = fields[5]
        require(sourceKind == MediaItemType.IMAGE || sourceKind == MediaItemType.VIDEO) {
            "无效或已过期的缩略图引用"
        }
        return ThumbnailRef(fields[0], fields[1], width, height, mime, sourceKind)
    }

    private fun decodeAudioRef(ref: String): AudioRef {
        val fields = refs.decode(PREFIX_AUDIO_SEGMENT, ref)
        require(fields.size == 15) { "无效或已过期的音频片段引用" }
        val originStart = fields.reqLong(2)
        val originEnd = fields.reqLong(3)
        val trackIndex = fields.reqInt(4)
        val sampleRate = fields.reqInt(5)
        val channels = fields.reqInt(6)
        val encoding = fields[7]
        val chunkDuration = fields.reqLong(8)
        val overlap = fields.reqLong(9)
        val chunkIndex = fields.reqInt(10)
        val actualStart = fields.reqLong(11)
        val actualEnd = fields.reqLong(12)
        val sampleCount = fields.reqLong(13)
        require(originStart >= 0 && originEnd > originStart) { "无效或已过期的音频片段引用" }
        require(trackIndex >= 0) { "无效或已过期的音频片段引用" }
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) { "无效或已过期的音频片段引用" }
        require(channels in 1..MAX_CHANNELS) { "无效或已过期的音频片段引用" }
        require(encoding == PCM_S16LE) { "无效或已过期的音频片段引用" }
        require(chunkDuration > 0 && overlap >= 0 && overlap < chunkDuration) {
            "无效或已过期的音频片段引用"
        }
        require(chunkIndex >= 0 && actualStart >= 0 && actualEnd > actualStart && sampleCount > 0) {
            "无效或已过期的音频片段引用"
        }
        return AudioRef(
            sourceRef = fields[0],
            sourceVersion = fields[1],
            originStartMs = originStart,
            originEndMs = originEnd,
            trackIndex = trackIndex,
            sampleRate = sampleRate,
            channels = channels,
            encoding = encoding,
            chunkDurationMs = chunkDuration,
            overlapMs = overlap,
            chunkIndex = chunkIndex,
            actualStartMs = actualStart,
            actualEndMs = actualEnd,
            sampleCount = sampleCount,
            isLast = fields.reqBool(14),
        )
    }

    private fun resolveFrame(frameRef: FrameRef, arg: ResourceArg): VideoFrame {
        val item = resolveOriginalMedia(frameRef.sourceRef, setOf(MediaItemType.VIDEO))
        requireTokenVersion(arg, frameRef.sourceVersion)
        requireCurrentVersion(item, frameRef.sourceVersion)
        checkVersionAgainst(arg, versionOf(item))
        val options = FrameOptions(
            maxWidth = frameRef.maxWidth,
            maxHeight = frameRef.maxHeight,
            quality = frameRef.quality,
            mimeType = frameRef.mimeType,
            keyFrameOnly = frameRef.keyFrameOnly,
            applyRotation = frameRef.applyRotation,
        )
        return when (frameRef.mode) {
            FRAME_MODE_SINGLE -> backend.videoFrame(item.uri, frameRef.requestedAbsMs, options)
            FRAME_MODE_EXTRACT -> {
                val endAbs = frameRef.sourceEndAbsMs ?: backend.videoInfo(item.uri).durationMs
                require(frameRef.requestedAbsMs >= 0 && endAbs > frameRef.requestedAbsMs) {
                    "视频帧引用已失效"
                }
                val request = ExtractRequest(
                    uri = item.uri,
                    startMs = frameRef.requestedAbsMs,
                    endMs = endAbs,
                    intervalMs = 1L,
                    maxFrames = 1,
                )
                backend.videoFrames(item.uri, request, options).firstOrNull()
                    ?: throw IllegalStateException("视频帧已不可用")
            }
            else -> throw IllegalArgumentException("无效或已过期的视频帧引用")
        }
    }

    // ---------- 映射与参数工具 ----------

    private fun frameSnapshot(
        source: VideoSource,
        frame: VideoFrame,
        positionMs: Long,
        requestedAbsMs: Long,
        options: FrameOptions,
        mode: String,
        sourceEndAbsMs: Long?,
    ): Map<String, Any?> {
        val sourceVersion = source.sourceVersion
        val rotationDegrees = if (options.applyRotation) {
            0
        } else {
            normalizeRotationDegrees(backend.videoInfo(source.item.uri).rotationDegrees)
        }
        val ref = refs.encode(
            PREFIX_FRAME,
            listOf(
                source.item.id,
                sourceVersion,
                requestedAbsMs.toString(),
                positionMs.toString(),
                source.startMs.toString(),
                source.endMs?.toString().orEmpty(),
                frame.timestampMs.toString(),
                frame.mimeType,
                options.maxWidth?.toString().orEmpty(),
                options.maxHeight?.toString().orEmpty(),
                options.quality?.toString().orEmpty(),
                boolField(options.keyFrameOnly),
                boolField(options.applyRotation),
                frame.width.toString(),
                frame.height.toString(),
                frame.isKeyFrame?.let { boolField(it) }.orEmpty(),
                rotationDegrees.toString(),
                mode,
                sourceEndAbsMs?.toString().orEmpty(),
            ),
        )
        return linkedMapOf(
            "kind" to "image",
            "ref" to ref,
            "version" to sourceVersion,
            "source_ref" to source.item.id,
            "source_version" to sourceVersion,
            "mime_type" to frame.mimeType,
            "width" to frame.width,
            "height" to frame.height,
            "size_bytes" to frame.data.size.toLong(),
            "timestamp_ms" to frame.timestampMs,
            "position_ms" to positionMs,
            "requested_ms" to requestedAbsMs,
            "relative_timestamp_ms" to (frame.timestampMs - source.startMs),
            "segment_start_ms" to source.startMs,
            "segment_end_ms" to source.endMs,
            "is_key_frame" to frame.isKeyFrame,
        )
    }

    private fun encodeAudioRef(
        source: VideoSource,
        request: VideoAudioRequest,
        chunk: AudioChunk,
    ): String {
        require(request.endMs != null) { "音频提取必须带结束时间" }
        return refs.encode(
            PREFIX_AUDIO_SEGMENT,
            listOf(
                source.item.id,
                source.sourceVersion,
                request.startMs.toString(),
                request.endMs.toString(),
                chunk.trackIndex.toString(),
                chunk.sampleRate.toString(),
                chunk.channels.toString(),
                chunk.encoding,
                request.chunkDurationMs.toString(),
                request.overlapMs.toString(),
                chunk.index.toString(),
                chunk.startMs.toString(),
                chunk.endMs.toString(),
                chunk.sampleCount.toString(),
                boolField(chunk.isLast),
            ),
        )
    }

    private fun audioSnapshot(
        source: VideoSource,
        chunk: AudioChunk,
        ref: String,
    ): Map<String, Any?> = linkedMapOf(
        "kind" to "audio",
        "ref" to ref,
        "version" to source.sourceVersion,
        "source_ref" to source.item.id,
        "source_version" to source.sourceVersion,
        "track_index" to chunk.trackIndex,
        "start_ms" to chunk.startMs,
        "end_ms" to chunk.endMs,
        "duration_ms" to (chunk.endMs - chunk.startMs),
        "sample_rate" to chunk.sampleRate,
        "channels" to chunk.channels,
        "encoding" to chunk.encoding,
        "sample_count" to chunk.sampleCount,
        "byte_length" to chunk.data.size.toLong(),
        "is_last" to chunk.isLast,
        "mime_type" to source.item.mimeType,
    )

    private fun mediaItemToMap(item: MediaItem): Map<String, Any?> = linkedMapOf(
        "kind" to item.type,
        "ref" to item.id,
        "version" to versionOf(item),
        "display_name" to item.displayName,
        "mime_type" to item.mimeType,
        "album_id" to item.albumId,
        "album_name" to item.albumName,
        "width" to item.width,
        "height" to item.height,
        "rotation_degrees" to item.rotationDegrees,
        "size_bytes" to item.sizeBytes,
        "duration_ms" to item.durationMs,
        "taken_at" to item.takenAt,
        "added_at" to item.addedAt,
        "modified_at" to item.modifiedAt,
    )

    private fun albumToMap(album: Album): Map<String, Any?> = linkedMapOf(
        "id" to album.id,
        "name" to album.name,
        "image_count" to album.imageCount,
        "video_count" to album.videoCount,
        "cover_ref" to albumCoverRef(album.coverUri),
    )

    private fun trackToMap(track: AudioTrackInfo): Map<String, Any?> = linkedMapOf(
        "track_index" to track.trackIndex,
        "mime_type" to track.mimeType,
        "language" to track.language,
        "sample_rate" to track.sampleRate,
        "channels" to track.channels,
        "bitrate" to track.bitrate,
        "duration_ms" to track.durationMs,
    )

    private fun albumCoverRef(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        if (!uri.startsWith("content://")) return null
        val parts = uri.removePrefix("content://").split('/').filter { it.isNotEmpty() }
        if (parts.size < 5 || parts[0] != "media" || parts[3] != "media") return null
        val type = when (parts[2]) {
            "images" -> MediaItemType.IMAGE
            "video" -> MediaItemType.VIDEO
            else -> return null
        }
        val numericId = parts[4].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return try {
            MediaIds.encode(type, parts[1], numericId)
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveListTypes(args: Map<String, Any?>, forcedKind: String?): List<String>? {
        if (forcedKind != null) return listOf(forcedKind)
        val explicit = args.stringListArg("types")?.map { raw ->
            val type = raw.trim().lowercase()
            require(type in MediaItemType.ALL) { "不支持的媒体类型：$raw" }
            type
        }
        val hasShortcut = args.containsKey("images") || args.containsKey("videos")
        if (explicit == null && !hasShortcut) return null
        val selected = LinkedHashSet<String>()
        explicit?.let { selected += it }
        if (hasShortcut) {
            if (args.boolArg("images") == true) selected += MediaItemType.IMAGE
            if (args.boolArg("videos") == true) selected += MediaItemType.VIDEO
        }
        return selected.toList()
    }

    private fun resolveAudioRange(
        source: VideoSource,
        durationMs: Long,
        args: Map<String, Any?>,
    ): AbsoluteRange {
        val sourceStartAbs = source.startMs
        val sourceEndAbs = source.endMs ?: durationMs
        require(sourceStartAbs >= 0 && sourceEndAbs > sourceStartAbs) { "音频区间无效" }
        require(sourceEndAbs <= durationMs) { "音频片段超出当前媒体时长" }
        val sourceDuration = sourceEndAbs - sourceStartAbs
        val startRel = args.longArg("start_ms") ?: 0L
        val endRel = args.longArg("end_ms") ?: sourceDuration
        require(startRel >= 0) { "start_ms 不能为负数" }
        require(endRel > startRel) { "end_ms 必须大于 start_ms" }
        require(endRel <= sourceDuration) { "音频区间超出视频时长" }
        require(endRel - startRel <= MAX_AUDIO_RANGE_MS) {
            "音频区间超过最大时长 $MAX_AUDIO_RANGE_MS 毫秒"
        }
        return AbsoluteRange(sourceStartAbs + startRel, sourceStartAbs + endRel)
    }

    private fun frameOptions(args: Map<String, Any?>): FrameOptions {
        val mimeType = args.stringArg("mime_type")?.trim()?.lowercase() ?: DEFAULT_FRAME_MIME
        require(mimeType in SUPPORTED_FRAME_MIME_TYPES) { "不支持的帧图片格式：$mimeType" }
        val maxWidth = args.intArg("max_width")
        val maxHeight = args.intArg("max_height")
        val quality = args.intArg("quality")
        maxWidth?.let { require(it > 0) { "max_width 必须大于 0" } }
        maxHeight?.let { require(it > 0) { "max_height 必须大于 0" } }
        quality?.let { require(it in 0..100) { "quality 必须在 0..100 之间" } }
        return FrameOptions(
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            quality = quality,
            mimeType = mimeType,
            keyFrameOnly = args.boolArg("key_frame_only") ?: false,
            applyRotation = args.boolArg("apply_rotation") ?: true,
        )
    }

    private fun pageLimit(args: Map<String, Any?>): Int {
        val limit = args.intArg("limit") ?: DEFAULT_PAGE_LIMIT
        require(limit in 1..MAX_PAGE_LIMIT) { "limit 必须在 1..$MAX_PAGE_LIMIT 之间" }
        return limit
    }

    private fun offsetCursor(cursor: String?): Int {
        if (cursor == null) return 0
        return try {
            MediaCursor.decode(cursor)
        } catch (error: MediaInvalidArgumentException) {
            throw IllegalArgumentException(error.message ?: "游标格式无效", error)
        }
    }

    private fun <T> pageOf(
        all: List<T>,
        offset: Int,
        limit: Int,
        map: (T) -> Map<String, Any?>,
    ): Map<String, Any?> {
        if (offset >= all.size) {
            return linkedMapOf("items" to emptyList<Map<String, Any?>>(), "next_cursor" to null)
        }
        val end = minOf(all.size.toLong(), offset.toLong() + limit.toLong()).toInt()
        val items = all.subList(offset, end).map(map)
        val nextCursor = if (end < all.size) MediaCursor.encode(end) else null
        return linkedMapOf(
            "items" to items,
            "next_cursor" to nextCursor,
        )
    }

    private fun versionOf(item: MediaItem): String = item.version ?: ""

    private fun requireCurrentVersion(item: MediaItem, tokenVersion: String) {
        if (versionOf(item) != tokenVersion) {
            throw MediaStaleException("资源引用已过期：源资源版本已变化")
        }
    }

    private fun checkVersionAgainst(arg: ResourceArg, currentVersion: String) {
        if (arg.version != null && arg.version != currentVersion) {
            throw MediaStaleException(
                "资源引用已过期：版本应为 $currentVersion，收到 ${arg.version}",
            )
        }
    }

    private fun requireTokenVersion(arg: ResourceArg, tokenVersion: String) {
        if (arg.version != null && arg.version != tokenVersion) {
            throw MediaStaleException(
                "资源引用已过期：版本应为 $tokenVersion，收到 ${arg.version}",
            )
        }
    }

    private fun normalizeRotationDegrees(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        return when (normalized) {
            0, 90, 180, 270 -> normalized
            else -> 0
        }
    }

    private fun pcmByteSize(durationMs: Long, sampleRate: Int, channels: Int): Long {
        val frames = (durationMs * sampleRate + 999L) / 1_000L
        return frames * channels * 2L
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val digits = "0123456789abcdef"
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(digits[value ushr 4])
            builder.append(digits[value and 0x0F])
        }
        return builder.toString()
    }

    private data class VideoSource(
        val item: MediaItem,
        val ref: String,
        val startMs: Long,
        val endMs: Long?,
        val sourceVersion: String,
    )

    private data class VideoSegmentRef(
        val sourceRef: String,
        val sourceVersion: String,
        val startMs: Long,
        val endMs: Long,
    )

    private data class ThumbnailRef(
        val sourceRef: String,
        val sourceVersion: String,
        val width: Int,
        val height: Int,
        val mimeType: String,
        val sourceKind: String,
    )

    private data class FrameRef(
        val sourceRef: String,
        val sourceVersion: String,
        val requestedAbsMs: Long,
        val positionMs: Long,
        val segmentStartMs: Long,
        val segmentEndMs: Long?,
        val timestampMs: Long,
        val mimeType: String,
        val maxWidth: Int?,
        val maxHeight: Int?,
        val quality: Int?,
        val keyFrameOnly: Boolean,
        val applyRotation: Boolean,
        val width: Int,
        val height: Int,
        val isKeyFrame: Boolean?,
        val rotationDegrees: Int,
        val mode: String,
        val sourceEndAbsMs: Long?,
    )

    private data class AudioRef(
        val sourceRef: String,
        val sourceVersion: String,
        val originStartMs: Long,
        val originEndMs: Long,
        val trackIndex: Int,
        val sampleRate: Int,
        val channels: Int,
        val encoding: String,
        val chunkDurationMs: Long,
        val overlapMs: Long,
        val chunkIndex: Int,
        val actualStartMs: Long,
        val actualEndMs: Long,
        val sampleCount: Long,
        val isLast: Boolean,
    )

    private data class AbsoluteRange(val absStart: Long, val absEnd: Long)

    private companion object {
        const val MAX_PAGE_LIMIT = 200
        const val DEFAULT_PAGE_LIMIT = 50
        const val MAX_ACTION_READ_BYTES = 2 * 1024 * 1024
        const val MAX_MODEL_READ_BYTES = 32 * 1024 * 1024
        const val DEFAULT_THUMBNAIL_DIMENSION = 256
        const val MAX_SEGMENT_MS = 120_000L
        const val MAX_AUDIO_RANGE_MS = 120_000L
        const val MAX_AUDIO_SEGMENT_BYTES = 32 * 1024 * 1024
        const val MAX_VIDEO_FRAMES = 50
        const val DEFAULT_VIDEO_FRAMES = 10
        const val MAX_AUDIO_CHUNKS = 100
        const val MIN_AUDIO_CHUNK_MS = 100L
        const val DEFAULT_AUDIO_CHUNK_MS = 30_000L
        const val MIN_SAMPLE_RATE = 8_000
        const val MAX_SAMPLE_RATE = 384_000
        const val MAX_CHANNELS = 8
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_CHANNELS = 1
        const val DEFAULT_FRAME_MIME = "image/jpeg"
        val SUPPORTED_FRAME_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp")
        const val PREFIX_FRAME = "frame"
        const val PREFIX_THUMBNAIL = "thumb"
        const val PREFIX_VIDEO_SEGMENT = "vseg"
        const val PREFIX_AUDIO_SEGMENT = "aseg"
        const val AUDIO_TYPE = "audio"
        const val FRAME_MODE_SINGLE = "single"
        const val FRAME_MODE_EXTRACT = "extract"
    }
}

/** 引用签名与防篡改；同时把引用绑定到本安装的设备密钥，跨设备不可读取。 */
private class MediaRefCodec(private val key: ByteArray) {
    fun encode(prefix: String, fields: List<String>): String {
        for (field in fields) {
            require(!field.contains(FIELD_SEPARATOR)) { "引用字段包含非法分隔符" }
        }
        val payload = fields.joinToString(FIELD_SEPARATOR.toString())
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        val payloadEncoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes)
        val signature = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payloadBytes))
        return "$prefix:$VERSION:$payloadEncoded.$signature"
    }

    fun isPrefix(prefix: String, ref: String): Boolean = ref.startsWith("$prefix:$VERSION:")

    fun decode(prefix: String, ref: String): List<String> {
        val head = "$prefix:$VERSION:"
        require(ref.startsWith(head)) { "无效或已过期的资源引用" }
        val rest = ref.removePrefix(head)
        val dot = rest.indexOf('.')
        require(dot > 0 && dot == rest.lastIndexOf('.')) { "无效或已过期的资源引用" }
        val payloadEncoded = rest.substring(0, dot)
        val signatureEncoded = rest.substring(dot + 1)
        val payloadBytes = try {
            Base64.getUrlDecoder().decode(payloadEncoded)
        } catch (_: Exception) {
            throw IllegalArgumentException("无效或已过期的资源引用")
        }
        val signature = try {
            Base64.getUrlDecoder().decode(signatureEncoded)
        } catch (_: Exception) {
            throw IllegalArgumentException("无效或已过期的资源引用")
        }
        val expected = sign(payloadBytes)
        require(signature.size == expected.size && MessageDigest.isEqual(signature, expected)) {
            "无效或已过期的资源引用"
        }
        val payload = String(payloadBytes, Charsets.UTF_8)
        return payload.split(FIELD_SEPARATOR)
    }

    private fun sign(payloadBytes: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(payloadBytes).copyOf(SIGNATURE_BYTES)
    }

    private companion object {
        const val VERSION = "v1"
        const val FIELD_SEPARATOR = '\u001f'
        const val SIGNATURE_BYTES = 16
    }
}

private data class ResourceArg(
    val kind: String?,
    val ref: String,
    val version: String?,
)

private fun boolField(value: Boolean): String = if (value) "1" else "0"

private fun Map<String, Any?>.stringArg(key: String): String? {
    val value = this[key] ?: return null
    return value as? String ?: throw IllegalArgumentException("参数 $key 必须是字符串")
}

private fun Map<String, Any?>.stringListArg(key: String): List<String>? {
    val value = this[key] ?: return null
    val list = value as? List<*> ?: throw IllegalArgumentException("参数 $key 必须是字符串列表")
    return list.mapIndexed { index, item ->
        item as? String ?: throw IllegalArgumentException("参数 $key[$index] 必须是字符串")
    }
}

private fun Map<String, Any?>.longArg(key: String): Long? {
    val value = this[key] ?: return null
    return when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Float, is Double -> {
            val number = (value as Number).toDouble()
            require(number.isFinite() && Math.rint(number) == number) {
                "参数 $key 必须是整数"
            }
            number.toLong()
        }
        else -> throw IllegalArgumentException("参数 $key 必须是整数")
    }
}

private fun Map<String, Any?>.intArg(key: String): Int? {
    val value = longArg(key) ?: return null
    require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
        "参数 $key 超出整数范围"
    }
    return value.toInt()
}

private fun Map<String, Any?>.boolArg(key: String): Boolean? {
    val value = this[key] ?: return null
    return value as? Boolean ?: throw IllegalArgumentException("参数 $key 必须是布尔值")
}

private fun Map<String, Any?>.resourceArg(): ResourceArg {
    val keys = listOf("resource", "ref", "video", "audio")
    for (key in keys) {
        if (containsKey(key)) return parseResource(this[key])
    }
    throw IllegalArgumentException("缺少 resource 参数")
}

private fun parseResource(raw: Any?): ResourceArg = when (raw) {
    is String -> {
        val ref = raw.trim()
        require(ref.isNotEmpty()) { "resource 不能为空" }
        ResourceArg(null, ref, null)
    }
    is Map<*, *> -> {
        val ref = raw["ref"] as? String ?: throw IllegalArgumentException("resource.ref 必须是字符串")
        require(ref.isNotBlank()) { "resource.ref 不能为空" }
        val kind = if (raw.containsKey("kind") && raw["kind"] != null) {
            raw["kind"] as? String ?: throw IllegalArgumentException("resource.kind 必须是字符串")
        } else {
            null
        }
        require(kind == null || kind.isNotBlank()) { "resource.kind 不能为空" }
        val version = if (raw.containsKey("version") && raw["version"] != null) {
            raw["version"] as? String ?: throw IllegalArgumentException("resource.version 必须是字符串")
        } else {
            null
        }
        ResourceArg(
            kind = kind?.trim(),
            ref = ref.trim(),
            version = version?.takeIf { it.isNotBlank() },
        )
    }
    else -> throw IllegalArgumentException("resource 必须是字符串或对象")
}

private fun List<String>.reqLong(index: Int): Long =
    this[index].toLongOrNull() ?: throw IllegalArgumentException("无效或已过期的资源引用")

private fun List<String>.optLong(index: Int): Long? {
    val raw = this[index]
    if (raw.isEmpty()) return null
    return raw.toLongOrNull() ?: throw IllegalArgumentException("无效或已过期的资源引用")
}

private fun List<String>.reqInt(index: Int): Int =
    this[index].toIntOrNull() ?: throw IllegalArgumentException("无效或已过期的资源引用")

private fun List<String>.optInt(index: Int): Int? {
    val raw = this[index]
    if (raw.isEmpty()) return null
    return raw.toIntOrNull() ?: throw IllegalArgumentException("无效或已过期的资源引用")
}

private fun List<String>.reqBool(index: Int): Boolean = when (this[index]) {
    "1" -> true
    "0" -> false
    else -> throw IllegalArgumentException("无效或已过期的资源引用")
}

private fun List<String>.optBool(index: Int): Boolean? {
    val raw = this[index]
    if (raw.isEmpty()) return null
    return when (raw) {
        "1" -> true
        "0" -> false
        else -> throw IllegalArgumentException("无效或已过期的资源引用")
    }
}
