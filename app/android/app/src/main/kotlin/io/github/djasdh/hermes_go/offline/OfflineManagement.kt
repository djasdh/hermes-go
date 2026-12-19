package io.github.djasdh.hermes_go.offline

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.djasdh.hermes_go.offline.actions.OfflineRuntimes
import io.github.djasdh.hermes_go.offline.indexing.IndexJobs
import io.github.djasdh.hermes_go.offline.management.AccessRequests
import io.github.djasdh.hermes_go.offline.management.DeviceAccess
import io.github.djasdh.hermes_go.offline.management.ModelTasks
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 离线管理统一入口：Flutter `io.github.djasdh.hermes_go/offline` 通道的 Android 实现。
 *
 * - 只读查询、模型任务、索引控制与存储清理在后台线程串行执行；
 * - 模型测速/加载验证使用独立后台线程，避免阻塞状态轮询；
 * - 权限申请与系统设置由 [AccessRequests] 在主线程处理并转发回调；
 * - 模型导入经系统 SAF 选择文件，选中 URI 后在后台导入；
 * - 生命周期回调由 MainActivity 转发，并同步真实前后台切换与内存压力。
 */
class OfflineManagement(context: Context) {
    private val applicationContext: Context = context.applicationContext ?: context
    private val activity: Activity? = context as? Activity
    private val deviceAccess = DeviceAccess(applicationContext)
    private val modelTasks = ModelTasks(applicationContext)
    private val accessRequests: AccessRequests? = activity?.let { AccessRequests(it) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val disposed = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)
    private val ioExecutor: Executor = Executors.newSingleThreadExecutor(backgroundThreadFactory("io"))
    private val testExecutor: Executor = Executors.newSingleThreadExecutor(backgroundThreadFactory("test"))
    private val trimExecutor: Executor = Executors.newSingleThreadExecutor(backgroundThreadFactory("trim"))
    @Volatile
    private var channel: MethodChannel? = null
    @Volatile
    private var lastForeground: Boolean? = null
    private var pendingImport: PendingImport? = null

    private data class PendingImport(val id: String, val result: MethodChannel.Result)

    /** 绑定 Flutter 离线方法通道；释放时解除处理器。 */
    fun attach(messenger: BinaryMessenger) {
        if (disposed.get()) return
        channel?.setMethodCallHandler(null)
        val created = MethodChannel(messenger, CHANNEL)
        created.setMethodCallHandler { call, result -> handleChannelCall(call, result) }
        channel = created
    }

    /**
     * 由 MainActivity 在引擎建立后调用：初始化索引调度并恢复持久模型任务。
     * 初始化与恢复只执行一次，忙线程在后台运行。
     */
    fun initialize() {
        if (disposed.get() || !initialized.compareAndSet(false, true)) return
        val runIndexInit = indexJobsInitialized.compareAndSet(false, true)
        try {
            ioExecutor.execute {
                if (disposed.get()) {
                    if (runIndexInit) indexJobsInitialized.set(false)
                    return@execute
                }
                if (runIndexInit) {
                    try {
                        IndexJobs.initialize(applicationContext)
                    } catch (error: Throwable) {
                        indexJobsInitialized.set(false)
                        Log.w(TAG, "初始化离线索引调度失败", error)
                    }
                }
                if (disposed.get()) return@execute
                try {
                    modelTasks.recover()
                } catch (error: Throwable) {
                    Log.w(TAG, "恢复离线模型任务失败", error)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (runIndexInit) indexJobsInitialized.set(false)
        }
    }

    /** 统一同步入口：设备/白盒契约直接调用，返回 Map。 */
    fun call(method: String, args: Map<String, Any?>): Map<String, Any?> {
        val response = dispatchSync(method, args)
        if (OfflineContract.shouldNotifyIndexChanged(method, args)) {
            notifyIndexChangedInline()
        }
        return response
    }

    // ── Activity 生命周期回调 ────────────────────────────────────────────────

    /** 仅当真实进入后台或回到前台时通知调度器；同状态重复回调不重复触发。 */
    fun onHostForegroundChanged(foreground: Boolean) {
        if (disposed.get()) return
        if (lastForeground == foreground) return
        lastForeground = foreground
        submitIndexChanged()
    }

    fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            return
        }
        if (disposed.get()) return
        try {
            trimExecutor.execute {
                if (disposed.get()) return@execute
                try {
                    OfflineRuntimes.trim()
                } catch (error: Throwable) {
                    Log.w(TAG, "内存紧张时释放离线运行时失败", error)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        val requests = accessRequests ?: return false
        val handled = try {
            requests.onRequestPermissionsResult(requestCode, permissions, grantResults)
        } catch (error: Throwable) {
            Log.w(TAG, "处理权限申请结果失败", error)
            false
        }
        if (handled) submitIndexChanged()
        return handled
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_IMPORT_MODEL) return false
        val pending = pendingImport ?: return true
        pendingImport = null
        if (resultCode != Activity.RESULT_OK) {
            deliverError(pending.result, "CANCELLED", "已取消选择模型文件")
            return true
        }
        val uri = data?.data
            ?: data?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (uri == null) {
            deliverError(pending.result, "CANCELLED", "未选择模型文件")
            return true
        }
        importModel(pending, uri)
        return true
    }

    /** 释放通道处理器、待处理选择器回调、权限请求与后台线程。 */
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        try {
            channel?.setMethodCallHandler(null)
        } catch (_: Throwable) {
        }
        channel = null
        pendingImport = null
        try {
            accessRequests?.dispose()
        } catch (_: Throwable) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        (ioExecutor as? java.util.concurrent.ExecutorService)?.shutdownNow()
        (testExecutor as? java.util.concurrent.ExecutorService)?.shutdownNow()
        (trimExecutor as? java.util.concurrent.ExecutorService)?.shutdownNow()
        lastForeground = null
    }

    // ── Flutter MethodChannel ────────────────────────────────────────────────

    private fun handleChannelCall(call: MethodCall, result: MethodChannel.Result) {
        if (disposed.get()) {
            deliverError(result, "DISPOSED", "离线桥接已释放")
            return
        }
        val method = call.method
        if (!OfflineContract.isKnownMethod(method)) {
            result.notImplemented()
            return
        }
        val args = try {
            OfflineContract.channelArgs(call.arguments)
        } catch (error: IllegalArgumentException) {
            deliverError(result, "BAD_ARGS", error.message ?: "参数非法")
            return
        }
        when (method) {
            "models.import" -> startModelImport(args, result)
            "permissions.request", "permissions.settings" ->
                handlePermissionCall(method, args, result)
            "models.test" -> submit(testExecutor, method, args, result)
            else -> submit(ioExecutor, method, args, result)
        }
    }

    private fun submit(
        executor: Executor,
        method: String,
        args: Map<String, Any?>,
        result: MethodChannel.Result,
    ) {
        try {
            executor.execute {
                if (disposed.get()) return@execute
                try {
                    val response = dispatchSync(method, args)
                    val notify = OfflineContract.shouldNotifyIndexChanged(method, args)
                    mainHandler.post {
                        if (disposed.get()) return@post
                        try {
                            result.success(response)
                        } catch (_: RuntimeException) {
                        }
                    }
                    if (notify) notifyIndexChangedInline()
                } catch (error: Throwable) {
                    postError(result, error, "离线操作失败")
                }
            }
        } catch (_: RejectedExecutionException) {
            deliverError(result, "DISPOSED", "离线桥接已释放")
        }
    }

    private fun handlePermissionCall(
        method: String,
        args: Map<String, Any?>,
        result: MethodChannel.Result,
    ) {
        val requests = accessRequests
        if (requests == null) {
            deliverError(result, "UNAVAILABLE", "权限操作需要 Activity 上下文")
            return
        }
        val adapted = ContractResult(method, args, result, mainHandler, disposed)
        val handled = try {
            requests.handle(method, args, adapted)
        } catch (error: Throwable) {
            postError(result, error, "权限操作失败")
            return
        }
        if (!handled) {
            deliverError(result, "UNAVAILABLE", "权限操作未处理")
        }
    }

    private fun startModelImport(args: Map<String, Any?>, result: MethodChannel.Result) {
        val id = try {
            OfflineContract.requireId(args)
        } catch (error: IllegalArgumentException) {
            deliverError(result, "BAD_ARGS", error.message ?: "需要模型 id")
            return
        }
        val host = activity
        if (host == null) {
            deliverError(result, "UNAVAILABLE", "模型导入需要 Activity 上下文")
            return
        }
        if (pendingImport != null) {
            deliverError(result, "BUSY", "已有模型导入选择进行中")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingImport = PendingImport(id, result)
        try {
            host.startActivityForResult(intent, REQUEST_IMPORT_MODEL)
        } catch (error: Exception) {
            pendingImport = null
            deliverError(result, "UNAVAILABLE", "无法打开模型文件选择器：${error.message ?: ""}")
        }
    }

    private fun importModel(pending: PendingImport, uri: Uri) {
        try {
            ioExecutor.execute {
                if (disposed.get()) return@execute
                try {
                    val raw = modelTasks.importUri(pending.id, uri)
                    val response = OfflineContract.normalizeModelResponse(
                        "models.import",
                        raw,
                        pending.id,
                    )
                    mainHandler.post {
                        if (disposed.get()) return@post
                        try {
                            pending.result.success(response)
                        } catch (_: RuntimeException) {
                        }
                    }
                } catch (error: Throwable) {
                    postError(pending.result, error, "导入模型失败")
                }
            }
        } catch (_: RejectedExecutionException) {
            deliverError(pending.result, "DISPOSED", "离线桥接已释放")
        }
    }

    // ── 路由与结果规整 ───────────────────────────────────────────────────────

    private fun dispatchSync(method: String, args: Map<String, Any?>): Map<String, Any?> {
        return when (method) {
            "models.list" -> {
                val raw = modelTasks.call(method, args)
                OfflineContract.normalizeModelResponse(method, raw)
            }

            "models.info",
            "models.download",
            "models.pause",
            "models.resume",
            "models.cancel",
            "models.verify",
            "models.test",
            "models.unload",
            "models.delete" -> {
                val id = OfflineContract.requireId(args)
                val raw = modelTasks.call(method, args)
                OfflineContract.normalizeModelResponse(method, raw, id)
            }

            "models.import" -> throw IllegalStateException("models.import 需要通过通道选择文件")

            "permissions.list" ->
                OfflineContract.normalizePermissionList(deviceAccess.call(method, args))

            "permissions.request", "permissions.settings" ->
                throw IllegalStateException("$method 需要通过 MethodChannel 异步处理")

            "index.status",
            "index.sync",
            "index.pause",
            "index.resume",
            "index.rebuild",
            "index.clear",
            "index.configure",
            "index.failures" -> {
                val callArgs = OfflineContract.canonicalIndexArgs(method, args)
                val raw = IndexJobs.call(applicationContext, method, callArgs)
                if (method == "index.failures") {
                    OfflineContract.normalizeIndexFailures(raw)
                } else {
                    OfflineContract.normalizeIndexStatus(raw)
                }
            }

            "storage.stats" ->
                OfflineContract.normalizeStorage(deviceAccess.call(method, args))

            "storage.clear" -> {
                val raw = deviceAccess.call(method, args)
                val snapshot = if (OfflineContract.looksLikeStorageStats(raw)) {
                    raw
                } else {
                    deviceAccess.call("storage.stats", emptyMap())
                }
                OfflineContract.normalizeStorage(snapshot)
            }

            else -> throw IllegalArgumentException("未知离线方法：$method")
        }
    }

    private fun submitIndexChanged() {
        if (disposed.get()) return
        try {
            ioExecutor.execute {
                if (disposed.get()) return@execute
                notifyIndexChangedInline()
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun notifyIndexChangedInline() {
        if (disposed.get()) return
        try {
            IndexJobs.changed(applicationContext)
        } catch (error: Throwable) {
            Log.w(TAG, "通知离线索引变化失败", error)
        }
    }

    private fun postError(result: MethodChannel.Result, error: Throwable, fallbackMessage: String) {
        val code = OfflineContract.errorCode(error)
        val message = error.message?.takeIf { it.isNotBlank() } ?: fallbackMessage
        mainHandler.post {
            if (disposed.get()) return@post
            deliverError(result, code, message)
        }
    }

    private fun deliverError(result: MethodChannel.Result, code: String, message: String) {
        try {
            result.error(code, message, null)
        } catch (_: RuntimeException) {
        }
    }

    companion object {
        private const val TAG = "OfflineManagement"
        const val CHANNEL = "io.github.djasdh.hermes_go/offline"
        private const val REQUEST_IMPORT_MODEL = 4302
        private val indexJobsInitialized = AtomicBoolean(false)
        private val threadSequence = AtomicInteger(0)

        private fun backgroundThreadFactory(role: String): ThreadFactory = ThreadFactory { runnable ->
            Thread(runnable, "offline-$role-${threadSequence.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    }
}

/** 在后台执行权限结果规整，并统一把 MethodChannel 回执投递回主线程。 */
private class ContractResult(
    private val method: String,
    private val args: Map<String, Any?>,
    private val delegate: MethodChannel.Result,
    private val mainHandler: Handler,
    private val disposed: AtomicBoolean,
) : MethodChannel.Result {
    override fun success(result: Any?) {
        val adapted = try {
            when (method) {
                "permissions.request", "permissions.settings" -> if (result is Map<*, *>) {
                    OfflineContract.normalizePermissionResult(method, args, result)
                } else if (method == "permissions.settings") {
                    mapOf("opened" to true)
                } else {
                    result
                }
                else -> result
            }
        } catch (error: Throwable) {
            error(
                OfflineContract.errorCode(error),
                error.message ?: "离线结果解析失败",
                null,
            )
            return
        }
        post { delegate.success(adapted) }
    }

    override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
        post { delegate.error(errorCode, errorMessage, errorDetails) }
    }

    override fun notImplemented() {
        post { delegate.notImplemented() }
    }

    private fun post(action: () -> Unit) {
        mainHandler.post {
            if (disposed.get()) return@post
            try {
                action()
            } catch (_: RuntimeException) {
            }
        }
    }
}
