package io.github.djasdh.hermes_go.runtime

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.djasdh.hermes_go.diagnostics.LogRedactor
import io.github.djasdh.hermes_go.hermes.HermesNotifications
import io.github.djasdh.hermes_go.hermes.fields
import io.github.djasdh.hermes_go.phone.HermesPhoneEndpoint
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single worker queue shared by install, start, stop and connect.
 */
internal class HermesRuntimeWorker(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, WORKER_THREAD_NAME).apply { isDaemon = true }
    },
) {
    fun execute(task: () -> Unit) {
        executor.execute(task)
    }

    companion object {
        const val WORKER_THREAD_NAME = "hermes-runtime"
    }
}

internal fun installFailureStatus(
    current: HermesRuntimeStatus,
    remaining: Map<String, Any?>,
    runtimeAvailable: Boolean,
    error: Exception,
    fallbackCode: String = "RUNTIME_INSTALL_FAILED",
): HermesRuntimeStatus {
    val code = (error as? HermesRuntimeInstaller.Failure)?.code ?: fallbackCode
    return current.copy(
        phase = if (runtimeAvailable) HermesRuntimePhase.STOPPED else HermesRuntimePhase.NOT_INSTALLED,
        bridgeReady = false,
        connection = null,
        installProgress = null,
        error = error.message ?: "Could not install the Hermes runtime",
        errorCode = code,
        runtimeVersion = if (runtimeAvailable) remaining["runtimeVersion"] as? String else null,
        runtimeHostVersion = if (runtimeAvailable) remaining["hostVersion"] as? String else null,
        runtimeCapabilities = if (runtimeAvailable) {
            (remaining["capabilities"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
        } else {
            emptyList()
        },
    )
}

/**
 * Process-wide owner of the local Hermes runtime. The Flutter plugin and the
 * foreground service both talk to this singleton; the actual PRoot/Node work
 * happens on one worker thread.
 */
class HermesRuntimeController private constructor(private val app: Context) {
    fun interface EventSink {
        fun emit(event: Map<String, Any?>)
    }

    companion object {
        private const val LOG_LIMIT = 400
        private const val TAG = "HermesRuntime"
        @Volatile private var instance: HermesRuntimeController? = null

        fun get(context: Context): HermesRuntimeController =
            instance ?: synchronized(this) {
                instance ?: HermesRuntimeController(context.applicationContext).also { instance = it }
            }
    }

    private val paths = HermesRuntimePaths.of(app)
    private val network = HermesRootfsNetwork(app, paths)
    private val main = Handler(Looper.getMainLooper())
    private val worker = HermesRuntimeWorker()
    private val sinks = LinkedHashSet<EventSink>()
    private val logs = ArrayDeque<String>(LOG_LIMIT)
    private val installer = HermesRuntimeInstaller(
        context = app,
        paths = paths,
        log = { line -> appendLog(line, "system") },
        progress = { done, total ->
            if (total > 0) {
                val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                if (status.installProgress != percent) {
                    update(status.copy(installProgress = percent))
                }
            }
        },
    )

    @Volatile private var status = initialStatus()
    private val connectionStore = HermesConnectionStore.from(app)
    @Volatile private var config = try {
        connectionStore.load()
    } catch (_: Exception) {
        HermesConnectionConfig()
    }
    @Volatile private var process: HermesBridgeProcess? = null
    @Volatile private var phoneEndpoint: HermesPhoneEndpoint? = null
    internal val notifications by lazy {
        HermesNotifications(app, { method, args, done -> call(method, HermesJson.fromMap(args), done) })
    }

    private var focusSession: String? = null
    internal fun focus(id: String) {
        focusSession = id
        if (synchronized(sinks) { sinks.isNotEmpty() }) consumeFocus()?.let(::emit)
    }

    internal fun consumeFocus(): Map<String, Any?>? = focusSession?.let {
        focusSession = null
        mapOf("type" to "focus", "session_id" to it)
    }

    fun addSink(sink: EventSink) = synchronized(sinks) { sinks += sink }
    fun removeSink(sink: EventSink) = synchronized(sinks) { sinks -= sink }

    fun statusMap(): Map<String, Any?> = status.toMap()

    fun runtimeMap(): Map<String, Any?> = runtimeSnapshot()

    fun connectionConfigMap(): Map<String, Any?> = config.toMap()

    /**
     * Persist a new connection target and, when the Bridge is already up,
     * move the existing Gateway socket to it (disconnect + connect). A failed
     * save leaves the active config and connection untouched.
     */
    fun saveConnectionConfig(next: HermesConnectionConfig) {
        saveConnectionConfig(next) { }
    }

    fun saveConnectionConfig(next: HermesConnectionConfig, callback: (Result<Map<String, Any?>>) -> Unit) {
        worker.execute {
            val previous = config
            val saved = try {
                connectionStore.save(next)
            } catch (error: Exception) {
                Result.failure(error)
            }
            val failure = saved.exceptionOrNull()
            if (failure != null) {
                val message = LogRedactor.redact(failure.message ?: "Could not save connection configuration")
                appendLog("connection config save failed: $message", "system")
                main.post { callback(Result.failure(failure)) }
                return@execute
            }
            val effective = saved.getOrThrow()
            config = effective
            appendLog(
                if (effective.isRemote) "connection mode: remote (${safeConnectionLabel(effective)})"
                else "connection mode: local",
                "system",
            )
            val unchanged = previous == effective
            if (!unchanged) {
                main.post {
                    notifications.clear()
                    focusSession = null
                }
                reconnectNow()
            }
            main.post { callback(Result.success(effective.toMap())) }
        }
    }

    private fun safeConnectionLabel(target: HermesConnectionConfig): String =
        LogRedactor.redact(HermesConnectionTarget.sanitizeLegacyUrl(target.connectUrl))

    private fun reconnectNow() {
        val target = process
        if (target == null || !target.alive || !status.bridgeReady) return
        target.call("disconnect", null) { outcome ->
            if (outcome.isFailure) {
                Log.i(TAG, "disconnect before reconnect failed: ${outcome.exceptionOrNull()?.message}")
            }
            worker.execute { connectWithConfig() }
        }
    }

    private fun connectWithConfig() {
        val target = process ?: return
        val current = config
        val built = HermesBridgeConnectRequestBuilder.build(current)
        val failure = built.exceptionOrNull()
        if (failure != null) {
            val label = if (current.isRemote) "remote" else "local"
            val message = LogRedactor.redact(failure.message ?: "invalid connection configuration")
            appendLog("$label gateway connect skipped: $message", "system")
            return
        }
        val request = built.getOrThrow()
        target.call("connect", request.params) { outcome ->
            outcome.fold(
                onSuccess = {
                    Log.i(TAG, "${request.label} gateway connected: ${LogRedactor.redact(it.toString())}")
                    appendLog("${request.label} gateway connected", "system")
                },
                onFailure = { error ->
                    val message = if (error is HermesBridgeProcess.Failure && error.data != null) {
                        "${error.code}: ${error.message} ${error.data}"
                    } else {
                        error.message ?: "connect failed"
                    }
                    val safeMessage = LogRedactor.redact(message)
                    Log.i(TAG, "${request.label} gateway connect failed: $safeMessage")
                    appendLog("${request.label} gateway connect failed: $safeMessage", "system")
                },
            )
        }
    }

    fun logs(limit: Int = 100): List<String> = synchronized(logs) {
        val count = limit.coerceIn(1, LOG_LIMIT)
        if (logs.size <= count) logs.toList() else logs.drop(logs.size - count)
    }

    fun start() {
        worker.execute { startNow() }
    }

    fun install() {
        // 显式安装内置运行时之前必须先停止进程。
        worker.execute { ensureInstalled(forceBundled = true) }
    }

    fun stop() {
        worker.execute { stopNow() }
    }

    fun call(method: String, params: JSONObject?, callback: (Result<Any?>) -> Unit) {
        val target = process
        if (target == null || !target.alive) {
            callback(Result.failure(HermesBridgeProcess.Failure("RUNTIME_NOT_RUNNING", "Hermes bridge is not running")))
            return
        }
        target.call(method, params) { outcome -> main.post { callback(outcome) } }
    }

    private fun ensureInstalled(forceBundled: Boolean = false): Boolean {
        if (forceBundled && process?.alive == true) {
            update(
                status.copy(
                    error = "Stop the Hermes runtime before installing a packaged runtime",
                    errorCode = "RUNTIME_INSTALL_BUSY",
                ),
            )
            return false
        }
        // 即使内置归档未变，也要清理旧版应用积累的托管运行时。
        if (!forceBundled && installer.isCurrent()) {
            installer.pruneObsoleteRuntimes()
            return true
        }
        update(
            status.copy(
                phase = HermesRuntimePhase.INSTALLING,
                bridgeReady = false,
                connection = null,
                error = null,
                installProgress = 0,
            ),
        )
        return try {
            installer.installIfNeeded()
            if (!paths.installed) {
                update(status.copy(
                    phase = HermesRuntimePhase.NOT_INSTALLED,
                    error = "Hermes runtime is not installed",
                    errorCode = "RUNTIME_NOT_INSTALLED",
                ))
                false
            } else {
                val runtime = runtimeSnapshot()
                update(status.copy(
                    phase = HermesRuntimePhase.STOPPED,
                    installProgress = null,
                    runtimeVersion = runtime["runtimeVersion"] as? String,
                    runtimeHostVersion = runtime["hostVersion"] as? String,
                    runtimeCapabilities = (runtime["capabilities"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
                    error = null,
                    errorCode = null,
                ))
                true
            }
        } catch (error: Exception) {
            // 保留旧环境用于回滚，不能让当前 APK 静默启动旧 Bridge。
            val available = paths.installed &&
                paths.activeVersion?.let { paths.selectableVersionFailure(it) == null } == true
            val remaining = if (available) runtimeSnapshot() else emptyMap()
            update(installFailureStatus(status, remaining, available, error))
            false
        }
    }

    private fun startNow() {
        if (process?.alive == true) return
        paths.ensure()
        if (!ensureInstalled()) return
        closePhoneEndpoint()
        // The guest's /etc/resolv.conf is empty; without this every model call
        // fails with "Temporary failure in name resolution".
        val resolvers = network.ensureResolvers()
        appendLog(
            if (resolvers.isEmpty()) "rootfs resolvers: none (missing rootfs)"
            else "rootfs resolvers: ${resolvers.joinToString(", ")}",
            "system",
        )
        val endpoint = HermesPhoneEndpoint(app, File(paths.phone, "bridge.json"))
        val next = HermesBridgeProcess(
            paths = paths,
            commandBuilder = HermesCommandBuilder(app.applicationInfo.nativeLibraryDir, Build.VERSION.SDK_INT),
            listener = listenerFor(endpoint),
        )
        phoneEndpoint = endpoint
        process = next
        update(status.copy(
            phase = HermesRuntimePhase.STARTING,
            bridgeReady = false,
            connection = null,
            error = null,
            errorCode = null,
        ))
        try {
            val archive = File(paths.phone, HermesRuntimePaths.PHONE_ARCHIVE)
            val staged = File.createTempFile("plugin-", ".zip", paths.phone)
            try {
                app.assets.open(HermesRuntimePaths.PHONE_ARCHIVE).use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                }
                try {
                    Files.move(
                        staged.toPath(),
                        archive.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        staged.toPath(),
                        archive.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                staged.delete()
            }
            endpoint.start()
            next.start()
        } catch (error: Exception) {
            process = null
            closePhoneEndpoint()
            val failure = error as? HermesBridgeProcess.Failure
            val missing = failure?.code == "RUNTIME_NOT_INSTALLED"
            update(
                status.copy(
                    phase = if (missing) HermesRuntimePhase.NOT_INSTALLED else HermesRuntimePhase.ERROR,
                    bridgeReady = false,
                    error = error.message ?: "Could not start the Hermes bridge",
                    errorCode = failure?.code ?: "RUNTIME_START_FAILED",
                ),
            )
        }
    }

    private fun closePhoneEndpoint() {
        val endpoint = phoneEndpoint ?: return
        phoneEndpoint = null
        endpoint.close()
    }

    private fun stopNow() {
        val current = process
        process = null
        update(status.copy(phase = HermesRuntimePhase.STOPPING))
        closePhoneEndpoint()
        try {
            current?.stop()
        } catch (error: Exception) {
            appendLog("stop failed: ${error.message}", "system")
        }
        update(
            status.copy(
                phase = HermesRuntimePhase.STOPPED,
                bridgeReady = false,
                connection = "disconnected",
                error = null,
                errorCode = null,
            ),
        )
    }

    private fun listenerFor(endpoint: HermesPhoneEndpoint) = object : HermesBridgeProcess.Listener {
        override fun onEvent(event: HermesBridgeFrame.Event) {
            if (phoneEndpoint !== endpoint) return
            val next = status.reduce(event)
            val catalogChanged = event.name == "desktop.notice" && next.phoneCatalog != status.phoneCatalog
            status = next
            if (catalogChanged) appendLog("remote phone catalog: ${next.phoneCatalog}", "system")
            val bridgeEvent = mapOf(
                "type" to "bridge",
                "event" to event.name,
                "data" to event.data,
            )
            main.post {
                if (phoneEndpoint !== endpoint) return@post
                notifications.bridge(event.name, event.data.fields())
                if (event.name == "bridge.ready" || event.name == "connection.state" || catalogChanged) {
                    emit(mapOf("type" to "status", "status" to next.toMap()))
                }
                emit(bridgeEvent)
            }
            if (event.name == "bridge.ready") {
                worker.execute { connectWithConfig() }
            }
        }

        override fun onLog(line: String, stream: String) {
            appendLog(line, stream)
        }

        override fun onExit(code: Int, expected: Boolean) {
            worker.execute {
                // 上一代进程迟到的退出事件不能关闭刚启动的新端点。
                if (phoneEndpoint !== endpoint) return@execute
                process = null
                closePhoneEndpoint()
                update(status.copy(
                    phase = if (expected) HermesRuntimePhase.STOPPED else HermesRuntimePhase.ERROR,
                    bridgeReady = false,
                    connection = "disconnected",
                    error = if (expected) null else "Hermes bridge exited with code $code",
                    errorCode = if (expected) null else "BRIDGE_EXITED",
                ))
            }
        }
    }

    private fun update(next: HermesRuntimeStatus) {
        status = next
        Log.i(TAG, "phase=${next.phase.wire} bridgeReady=${next.bridgeReady} connection=${next.connection} error=${next.error}")
        val snapshot = next
        main.post {
            if (snapshot.phase in setOf(HermesRuntimePhase.STOPPED, HermesRuntimePhase.STOPPING, HermesRuntimePhase.ERROR)) {
                notifications.clear()
                focusSession = null
            }
            emit(mapOf("type" to "status", "status" to snapshot.toMap()))
        }
    }

    private fun appendLog(line: String, stream: String) {
        if (stream != "stdout") Log.i(TAG, "[$stream] $line")
        synchronized(logs) {
            logs.addLast("[$stream] $line")
            while (logs.size > LOG_LIMIT) logs.removeFirst()
        }
    }

    private fun runtimeSnapshot(): Map<String, Any?> {
        val active = paths.activeVersion
        val manifest = if (active != null) paths.versionManifest(active) else File(paths.base, "runtime/version.json")
        return try {
            manifestMap(manifest).toMutableMap().apply {
                put("active", active)
                put("installed", paths.installed)
            }
        } catch (_: Exception) {
            mapOf(
                "active" to active,
                "installed" to paths.installed,
            )
        }
    }

    private fun initialStatus(): HermesRuntimeStatus {
        val runtime = runtimeSnapshot()
        return HermesRuntimeStatus(
            phase = if (paths.installed) HermesRuntimePhase.STOPPED else HermesRuntimePhase.NOT_INSTALLED,
            runtimeVersion = runtime["runtimeVersion"] as? String,
            runtimeHostVersion = runtime["hostVersion"] as? String,
            runtimeCapabilities = (runtime["capabilities"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
        )
    }

    private fun manifestMap(file: File): Map<String, Any?> {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val capabilities = json.optJSONArray("capabilities")?.let { values ->
            buildList {
                for (index in 0 until values.length()) add(values.optString(index))
            }
        } ?: emptyList<String>()
        return mapOf(
            "runtime" to json.optString("runtime", "hermes-headless"),
            "protocolVersion" to json.optInt("protocolVersion"),
            "hostVersion" to json.optString("hostVersion", json.optString("bridgeVersion")),
            "runtimeVersion" to json.optString("runtimeVersion"),
            "abi" to json.optString("abi"),
            "archiveSha256" to json.optString("archiveSha256"),
            "hermesVersion" to json.optString("hermesVersion"),
            "hermesCommit" to json.optString("hermesCommit"),
            "sharedCommit" to json.optString("sharedCommit"),
            "desktopCommit" to json.optString("desktopCommit"),
            "nodeVersion" to json.optString("nodeVersion"),
            "nodeMinimumMajor" to json.optInt("nodeMinimumMajor", 24),
            "bridgeVersion" to json.optString("bridgeVersion"),
            "capabilities" to capabilities,
        )
    }

    private fun emit(event: Map<String, Any?>) {
        val targets = synchronized(sinks) { sinks.toList() }
        targets.forEach { it.emit(event) }
    }
}
