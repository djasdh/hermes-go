package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.djasdh.hermes_go.offline.audio.AudioChunk
import io.github.djasdh.hermes_go.offline.audio.AudioTrackInfo
import io.github.djasdh.hermes_go.offline.audio.VideoAudioExtractor
import io.github.djasdh.hermes_go.offline.audio.VideoAudioRequest
import io.github.djasdh.hermes_go.offline.frames.FrameOptions
import io.github.djasdh.hermes_go.offline.frames.VideoFrame
import io.github.djasdh.hermes_go.offline.frames.VideoFrames
import io.github.djasdh.hermes_go.offline.frames.VideoInfo
import io.github.djasdh.hermes_go.offline.frames.ExtractRequest
import io.github.djasdh.hermes_go.offline.media.Album
import io.github.djasdh.hermes_go.offline.media.MediaAccessStatus
import io.github.djasdh.hermes_go.offline.media.MediaDecodeException
import io.github.djasdh.hermes_go.offline.media.MediaItem
import io.github.djasdh.hermes_go.offline.media.MediaLibrary
import io.github.djasdh.hermes_go.offline.media.MediaPage
import io.github.djasdh.hermes_go.offline.media.MediaInvalidArgumentException
import io.github.djasdh.hermes_go.offline.media.MediaQuery
import io.github.djasdh.hermes_go.offline.media.MediaStoreAudioSourceAdapter
import io.github.djasdh.hermes_go.offline.media.MediaThumbnail
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64

/** M01 图片输入的实际编码结果；只输出 JPEG/PNG。 */
internal data class NormalizedImage(
    val data: ByteArray,
    val mimeType: String,
)

/**
 * MediaActions 的底层数据入口。
 *
 * 默认实现走 Android 真实 Provider / MediaExtractor / MediaCodec；单测可以注入替身，
 * 但仍走同一套引用校验、时间与大小边界逻辑。
 */
internal interface MediaActionsBackend {
    val deviceToken: ByteArray

    fun accessStatus(): MediaAccessStatus

    fun listAlbums(): List<Album>

    fun queryMedia(query: MediaQuery): MediaPage

    fun getMedia(id: String): MediaItem

    /** 回查独立音频当前元数据；不存在/无权限/版本变化分别抛结构化错误。 */
    fun getStandaloneAudio(ref: String, expectedVersion: String?): MediaItem =
        throw MediaInvalidArgumentException("独立音频来源不可用：$ref")

    fun readMedia(item: MediaItem, maxBytes: Int): ByteArray

    fun thumbnail(itemId: String, width: Int, height: Int, mimeType: String): MediaThumbnail

    fun videoInfo(uri: String): VideoInfo

    fun videoFrame(uri: String, positionMs: Long, options: FrameOptions): VideoFrame

    fun videoFrames(uri: String, request: ExtractRequest, options: FrameOptions): List<VideoFrame>

    fun audioTracks(uri: String): List<AudioTrackInfo>

    fun audioChunks(request: VideoAudioRequest): List<AudioChunk>

    fun normalizeImage(data: ByteArray, mimeType: String?): NormalizedImage
}

/** 连接 M04/M05/M06 真实 Android 实现；每次调用独立打开并释放底层资源。 */
internal class AndroidMediaActionsBackend(context: Context) : MediaActionsBackend {
    private val appContext: Context = context.applicationContext ?: context
    private val library by lazy { MediaLibrary(appContext) }
    private val frames by lazy { VideoFrames() }
    private val audio by lazy { VideoAudioExtractor(appContext) }
    private val standaloneAudio by lazy { MediaStoreAudioSourceAdapter(appContext) }

    override val deviceToken: ByteArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        loadOrCreateDeviceToken()
    }

    override fun accessStatus(): MediaAccessStatus = library.getAccessStatus()

    override fun listAlbums(): List<Album> = library.listAlbums()

    override fun queryMedia(query: MediaQuery): MediaPage = library.query(query)

    override fun getMedia(id: String): MediaItem = library.get(id)

    override fun getStandaloneAudio(ref: String, expectedVersion: String?): MediaItem {
        val record = standaloneAudio.requireRecord(ref, expectedVersion)
        return MediaItem(
            id = record.ref,
            uri = record.uri,
            type = "audio",
            displayName = record.displayName,
            mimeType = record.mimeType,
            albumId = null,
            albumName = null,
            version = record.version,
            width = null,
            height = null,
            rotationDegrees = null,
            sizeBytes = record.sizeBytes,
            durationMs = record.durationMs,
            takenAt = null,
            addedAt = record.addedAt,
            modifiedAt = record.modifiedAt,
        )
    }

    override fun readMedia(item: MediaItem, maxBytes: Int): ByteArray {
        require(maxBytes > 0) { "读取上限必须大于 0" }
        val declared = item.sizeBytes
        require(declared == null || declared <= maxBytes.toLong()) {
            "媒体大小超过读取上限 $maxBytes 字节"
        }
        library.open(item).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= maxBytes) { "媒体大小超过读取上限 $maxBytes 字节" }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    override fun thumbnail(
        itemId: String,
        width: Int,
        height: Int,
        mimeType: String,
    ): MediaThumbnail = library.getThumbnail(itemId, width, height, mimeType)

    override fun videoInfo(uri: String): VideoInfo = frames.getInfo(appContext, uri)

    override fun videoFrame(uri: String, positionMs: Long, options: FrameOptions): VideoFrame =
        frames.getFrame(appContext, uri, positionMs, options)

    override fun videoFrames(
        uri: String,
        request: ExtractRequest,
        options: FrameOptions,
    ): List<VideoFrame> = frames.extract(appContext, request, options).use { stream ->
        val result = ArrayList<VideoFrame>()
        while (stream.hasNext()) result += stream.next()
        result
    }

    override fun audioTracks(uri: String): List<AudioTrackInfo> = audio.listTracks(uri)

    override fun audioChunks(request: VideoAudioRequest): List<AudioChunk> =
        audio.extract(request).use { stream ->
            val result = ArrayList<AudioChunk>()
            while (stream.hasNext()) result += stream.next()
            result
        }

    override fun normalizeImage(data: ByteArray, mimeType: String?): NormalizedImage {
        require(data.isNotEmpty()) { "图片数据为空" }
        val actualMime = when {
            isPng(data) -> "image/png"
            isJpeg(data) -> "image/jpeg"
            else -> null
        }
        if (actualMime != null) return NormalizedImage(data, actualMime)
        if (mimeType?.trim()?.lowercase() in setOf("image/jpeg", "image/png")) {
            throw MediaDecodeException("图片内容与声明的 MIME 类型 $mimeType 不符")
        }
        val bitmap: Bitmap = try {
            BitmapFactory.decodeByteArray(data, 0, data.size)
        } catch (error: Exception) {
            throw MediaDecodeException("图片解码失败", error)
        } ?: throw MediaDecodeException("图片解码失败")
        try {
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                throw MediaDecodeException("图片重新编码失败")
            }
            return NormalizedImage(output.toByteArray(), "image/jpeg")
        } catch (error: MediaDecodeException) {
            throw error
        } catch (error: Exception) {
            throw MediaDecodeException("图片重新编码失败", error)
        } finally {
            bitmap.recycle()
        }
    }

    private fun loadOrCreateDeviceToken(): ByteArray = synchronized(Companion) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_TOKEN, null)
        if (!existing.isNullOrBlank()) {
            return try {
                Base64.getUrlDecoder().decode(existing)
            } catch (_: Exception) {
                generateAndStoreToken(prefs)
            }
        }
        return generateAndStoreToken(prefs)
    }

    private fun generateAndStoreToken(prefs: android.content.SharedPreferences): ByteArray {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        check(prefs.edit().putString(KEY_DEVICE_TOKEN, encoded).commit()) { "无法保存媒体引用密钥" }
        return bytes
    }

    private fun isPng(data: ByteArray): Boolean =
        data.size >= 8 &&
            data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
            data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
            data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
            data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte()

    private fun isJpeg(data: ByteArray): Boolean =
        data.size >= 3 &&
            data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()

    private companion object {
        const val PREFS_NAME = "hermes_offline_media_actions"
        const val KEY_DEVICE_TOKEN = "ref_device_token_v1"
    }
}
