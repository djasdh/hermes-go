package io.github.djasdh.hermes_go.offline.frames

import android.content.Context
import java.io.Closeable
import java.util.NoSuchElementException

/**
 * M05 视频画面能力入口：获取信息、单帧抽取与按间隔逐帧抽取。
 *
 * 每次调用独立打开并释放底层媒体资源，不保留上次调用的状态、缓存或连接。
 * 抽取返回的 [VideoFrameStream] 由接收者负责关闭；迭代结束或失败时会自动释放资源。
 */
class VideoFrames {
    /** 读取视频基本信息；本地资源无权限或不存在时抛出可区分的 [FrameException]。 */
    fun getInfo(context: Context, uri: String): VideoInfo =
        FrameEngine(AndroidFrameSource()).getInfo(context, uri)

    /** 获取指定时间位置附近的一帧；[positionMs] 为相对视频起点的毫秒。 */
    fun getFrame(
        context: Context,
        uri: String,
        positionMs: Long,
        options: FrameOptions = FrameOptions(),
    ): VideoFrame =
        FrameEngine(AndroidFrameSource()).getFrame(context, uri, positionMs, options)

    /**
     * 按 [ExtractRequest] 抽取多帧，返回惰性流。
     * 调用方必须关闭返回的流；建议使用 `use { ... }` 包裹。
     */
    fun extract(
        context: Context,
        request: ExtractRequest,
        options: FrameOptions = FrameOptions(),
    ): VideoFrameStream =
        FrameEngine(AndroidFrameSource()).extract(context, request, options)
}

/** 平台无关的底层数据源接口，便于在 JVM 单测中注入假实现。 */
internal interface FrameSource<C> {
    fun getInfo(context: C, uri: String): VideoInfo
    fun getFrame(context: C, uri: String, positionMs: Long, options: FrameOptions): VideoFrame
    fun extract(context: C, uri: String, plan: ExtractPlan, options: FrameOptions): RawFrameStream
}

/** 底层帧流：一次只取一帧，结束或关闭时必须释放资源。 */
internal interface RawFrameStream : Closeable {
    /** 返回下一帧；没有更多帧时返回 null。 */
    fun next(): VideoFrame?
}

/** 负责参数校验、错误归类与流包装的无状态协调器。 */
internal class FrameEngine<C>(private val source: FrameSource<C>) {
    fun getInfo(context: C, uri: String): VideoInfo {
        val normalizedUri = FramePolicy.requireUri(uri)
        val info = runSource { source.getInfo(context, normalizedUri) }
        return FramePolicy.normalizeInfo(info)
    }

    fun getFrame(
        context: C,
        uri: String,
        positionMs: Long,
        options: FrameOptions = FrameOptions(),
    ): VideoFrame {
        val normalizedUri = FramePolicy.requireUri(uri)
        val normalizedOptions = FramePolicy.requireOptions(options)
        if (positionMs < 0) {
            throw FrameException(FrameError.INVALID_ARGUMENT, "positionMs 不能为负数")
        }
        val frame = runSource { source.getFrame(context, normalizedUri, positionMs, normalizedOptions) }
        FramePolicy.requireValidFrame(frame, expectedRequestedMs = positionMs)
        return frame
    }

    fun extract(
        context: C,
        request: ExtractRequest,
        options: FrameOptions = FrameOptions(),
    ): VideoFrameStream {
        val normalizedUri = FramePolicy.requireUri(request.uri)
        val normalizedOptions = FramePolicy.requireOptions(options)
        FramePolicy.validateExtractRequest(request)
        val info = FramePolicy.normalizeInfo(runSource { source.getInfo(context, normalizedUri) })
        val plan = FramePolicy.planExtract(request, info.durationMs)
        val raw = runSource { source.extract(context, normalizedUri, plan, normalizedOptions) }
        return VideoFrameStream(raw)
    }

    private fun <T> runSource(block: () -> T): T {
        return try {
            block()
        } catch (error: FrameException) {
            throw error
        } catch (error: Exception) {
            throw FramePolicy.mapError(error)
        }
    }
}

/**
 * 供调用方逐帧读取的流，同时实现 [Iterator] 与 [Closeable]。
 *
 * 流在耗尽、校验失败、读取异常或显式关闭时释放底层资源。
 */
class VideoFrameStream internal constructor(
    private val raw: RawFrameStream,
) : Iterator<VideoFrame>, Closeable {
    private var closed = false
    private var finished = false
    private var fetched = false
    private var nextFrame: VideoFrame? = null

    @Synchronized
    override fun hasNext(): Boolean {
        if (closed || finished) return false
        if (!fetched) {
            val frame = try {
                raw.next()
            } catch (error: Exception) {
                markClosedAndRelease()
                throw if (error is FrameException) error else FramePolicy.mapError(error)
            }
            if (frame == null) {
                markClosedAndRelease()
                return false
            }
            try {
                FramePolicy.requireValidFrame(frame)
            } catch (error: Exception) {
                markClosedAndRelease()
                throw error
            }
            nextFrame = frame
            fetched = true
        }
        return !finished && nextFrame != null
    }

    @Synchronized
    override fun next(): VideoFrame {
        if (!hasNext()) {
            throw NoSuchElementException("没有更多视频帧")
        }
        val frame = nextFrame ?: throw NoSuchElementException("没有更多视频帧")
        nextFrame = null
        fetched = false
        return frame
    }

    /** 支持在 `for` 循环中直接遍历，调用方仍需负责关闭流。 */
    operator fun iterator(): Iterator<VideoFrame> = this

    @Synchronized
    override fun close() {
        if (closed) return
        markClosedAndRelease()
    }

    private fun markClosedAndRelease() {
        closed = true
        finished = true
        fetched = false
        nextFrame = null
        try {
            raw.close()
        } catch (_: Exception) {
            // 清理阶段的异常不覆盖主流程结果。
        }
    }
}
