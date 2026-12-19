package io.github.djasdh.hermes_go.offline.indexing

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import io.github.djasdh.hermes_go.offline.actions.AnnotationStore
import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.actions.PhoneActions
import io.github.djasdh.hermes_go.offline.actions.PhoneNotificationListener
import io.github.djasdh.hermes_go.offline.actions.SearchActions
import io.github.djasdh.hermes_go.offline.actions.VectorActions
import io.github.djasdh.hermes_go.offline.management.DeviceAccess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val ALL_SOURCES = listOf(
    "image", "video", "audio", "contact", "calendar", "notification", "annotation",
)
private val INDEXABLE_SOURCES = listOf(
    "image", "video", "audio", "contact", "calendar", "notification",
)
private val PERMISSION_IDS = listOf(
    "images", "videos", "audio", "contacts", "calendar", "notifications", "listener",
)
private val SOURCE_PERMISSION = mapOf(
    "image" to "images",
    "video" to "videos",
    "audio" to "audio",
    "contact" to "contacts",
    "calendar" to "calendar",
    "notification" to "listener",
)
private val SOURCE_LABELS = mapOf(
    "image" to "图片",
    "video" to "视频",
    "audio" to "音频",
    "contact" to "联系人",
    "calendar" to "日历",
    "notification" to "通知",
    "annotation" to "标注",
)
private val DEFAULT_ENABLED = INDEXABLE_SOURCES.toSet()

internal const val EXTRA_FILES_DIR = "offline_index_files_dir"
internal const val EXTRA_CACHE_DIR = "offline_index_cache_dir"
internal const val EXTRA_NO_BACKUP_DIR = "offline_index_no_backup_dir"
internal const val EXTRA_DATABASE_DIR = "offline_index_database_dir"

internal const val JOB_ID_PERIODIC = 0x49445831
internal const val JOB_ID_IMMEDIATE = 0x49445832
private const val COMPENSATION_INTERVAL_MS = 10_000L
private const val TASK_VERSION = "1"
private const val MAX_FAILURES = 100
private const val DISCOVERY_PAGE_LIMIT = 100
private const val DISCOVERY_PAGES_PER_TURN = 4

internal class ScopedContext(
    base: Context,
    val filesRoot: File,
    val cacheRoot: File,
    val noBackupRoot: File,
    val databasesRoot: File,
) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = filesRoot
    override fun getCacheDir(): File = cacheRoot
    override fun getNoBackupFilesDir(): File = noBackupRoot
    override fun getDatabasePath(name: String): File = File(databasesRoot, name)
    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
    ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
    override fun deleteDatabase(name: String): Boolean =
        SQLiteDatabase.deleteDatabase(getDatabasePath(name))
}

private fun wrapContext(context: Context): ScopedContext {
    if (context is ScopedContext) return context
    val files = context.filesDir
    val cache = context.cacheDir
    val noBackup = runCatching { context.noBackupFilesDir }.getOrNull()
        ?: File(files.absoluteFile.parentFile, "no_backup")
    val databases = context.getDatabasePath("phone-vectors.db").absoluteFile.parentFile
        ?: File(files.absoluteFile.parentFile, "databases")
    return ScopedContext(context, files, cache, noBackup, databases)
}

private fun scopedExtras(context: ScopedContext): PersistableBundle = PersistableBundle().apply {
    putString(EXTRA_FILES_DIR, context.filesRoot.absolutePath)
    putString(EXTRA_CACHE_DIR, context.cacheRoot.absolutePath)
    putString(EXTRA_NO_BACKUP_DIR, context.noBackupRoot.absolutePath)
    putString(EXTRA_DATABASE_DIR, context.databasesRoot.absolutePath)
}

internal fun scopedFromIntent(base: Context, intent: Intent?): ScopedContext {
    val extras = intent?.extras
    return scopedFromValues(
        base,
        extras?.getString(EXTRA_FILES_DIR),
        extras?.getString(EXTRA_CACHE_DIR),
        extras?.getString(EXTRA_NO_BACKUP_DIR),
        extras?.getString(EXTRA_DATABASE_DIR),
    )
}

internal fun scopedFromBundle(base: Context, extras: PersistableBundle?): ScopedContext =
    scopedFromValues(
        base,
        extras?.getString(EXTRA_FILES_DIR),
        extras?.getString(EXTRA_CACHE_DIR),
        extras?.getString(EXTRA_NO_BACKUP_DIR),
        extras?.getString(EXTRA_DATABASE_DIR),
    )

private fun scopedFromValues(
    base: Context,
    files: String?,
    cache: String?,
    noBackup: String?,
    databases: String?,
): ScopedContext {
    if (files.isNullOrBlank() || databases.isNullOrBlank()) return wrapContext(base)
    val app = base.applicationContext ?: base
    val filesDir = File(files)
    val cacheDir = cache?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(filesDir.absoluteFile.parentFile, "cache")
    val noBackupDir = noBackup?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(filesDir.absoluteFile.parentFile, "no_backup")
    return ScopedContext(app, filesDir, cacheDir, noBackupDir, File(databases))
}

private class SourceCoverage(
    var indexed: Long = 0L,
    var failures: Long = 0L,
    var status: String? = null,
    var complete: Boolean? = null,
    var done: Boolean? = null,
    var permission: String? = null,
    var errorCode: String? = null,
    var errorMessage: String? = null,
)

private class FailureItem(
    val source: String,
    val message: String,
    val code: String?,
    val at: Long,
    val retryable: Boolean,
)

private fun newTaskId(): String = UUID.randomUUID().toString().replace("-", "")

private class IndexState(
    var taskId: String = newTaskId(),
    var taskVersion: String = TASK_VERSION,
    var paused: Boolean = false,
    var active: Boolean = false,
    var autoIncremental: Boolean = true,
    var batchSize: Int = 16,
    var limitOverride: Int? = null,
    var requestedSources: List<String>? = null,
    val enabledSources: LinkedHashSet<String> = LinkedHashSet(DEFAULT_ENABLED),
    val totals: MutableMap<String, Long> = linkedMapOf(),
    val indexed: MutableMap<String, Long> = linkedMapOf(),
    val failedCounts: MutableMap<String, Long> = linkedMapOf(),
    val coverage: MutableMap<String, SourceCoverage> = linkedMapOf(),
    val failures: MutableList<FailureItem> = mutableListOf(),
)

private class DiscoveryRun(
    var cursor: String? = null,
    var count: Long = 0L,
    var done: Boolean = false,
)

private class RootController(val stateFile: File) {
    val lock = Any()
    val operationLock = Any()
    val discoveryLock = Any()
    var generation: Long = 0L
    private var cached: IndexState? = null
    private val discovery = HashMap<String, DiscoveryRun>()

    fun read(): IndexState = synchronized(lock) {
        cached?.let { return it }
        val loaded = loadState(stateFile)
        if (loaded.taskId.isBlank()) loaded.taskId = newTaskId()
        if (loaded.taskVersion.isBlank()) loaded.taskVersion = TASK_VERSION
        cached = loaded
        if (!stateFile.isFile) saveState(stateFile, loaded)
        loaded
    }

    fun mutate(block: (IndexState) -> Unit): IndexState = synchronized(lock) {
        val state = cached ?: loadState(stateFile).also { cached = it }
        block(state)
        saveState(stateFile, state)
        state
    }

    fun markDiscoveryDirty(sources: Collection<String>? = null) {
        synchronized(discoveryLock) {
            if (sources == null) discovery.clear() else sources.forEach(discovery::remove)
        }
    }

    fun discoveryRun(source: String): DiscoveryRun? = synchronized(discoveryLock) {
        discovery[source]
    }

    fun ensureDiscoveryRun(source: String): DiscoveryRun = synchronized(discoveryLock) {
        discovery.getOrPut(source) { DiscoveryRun() }
    }

    fun clearDiscovery() {
        synchronized(discoveryLock) { discovery.clear() }
    }
}

private val controllers = HashMap<String, RootController>()
private val controllersLock = Any()
private val workerRunning = HashMap<String, Boolean>()
private val workerLock = Any()
private val foregroundDepth = AtomicInteger(0)
private val activeSessions = HashMap<String, IndexSession>()
private val sessionsLock = Any()
private val observers = HashMap<String, ContentObserver>()
private val compensationFutures = HashMap<String, ScheduledFuture<*>>()
private val compensationLock = Any()
private val compensationExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "hermes-offline-index-compensation").apply { isDaemon = true }
}

private fun rootKey(scoped: ScopedContext): String =
    File(scoped.filesRoot, "offline-indexing/index-state.json").absolutePath

private fun controller(scoped: ScopedContext): RootController {
    val key = rootKey(scoped)
    synchronized(controllersLock) {
        return controllers.getOrPut(key) {
            RootController(File(scoped.filesRoot, "offline-indexing/index-state.json"))
        }
    }
}

private fun loadState(file: File): IndexState {
    if (!file.isFile) return IndexState()
    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
    if (text.isBlank()) return IndexState()
    return runCatching { decodeState(JSONObject(text)) }.getOrElse { IndexState() }
}

private fun decodeState(root: JSONObject): IndexState {
    val state = IndexState()
    state.taskId = root.optString("task_id", "").takeIf { it.isNotBlank() } ?: newTaskId()
    state.taskVersion = root.optString("task_version", "").takeIf { it.isNotBlank() } ?: TASK_VERSION
    state.paused = root.optBoolean("paused", false)
    state.active = root.optBoolean("active", false)
    state.autoIncremental = root.optBoolean("auto_incremental", true)
    state.batchSize = root.optInt("batch_size", 16).coerceIn(1, 200)
    state.limitOverride = if (root.has("limit_override") && !root.isNull("limit_override")) {
        root.optInt("limit_override", 16).takeIf { it in 1..200 }
    } else null
    val requested = root.optJSONArray("requested_sources")
    state.requestedSources = if (root.has("requested_sources") && !root.isNull("requested_sources") && requested != null) {
        requested.stringList().filter { it in ALL_SOURCES }
    } else null
    val enabled = root.optJSONArray("enabled_sources")
    if (enabled != null) {
        state.enabledSources.clear()
        enabled.stringList().filter { it in ALL_SOURCES }.forEach(state.enabledSources::add)
    }
    root.optJSONObject("totals")?.let { map ->
        for (source in ALL_SOURCES) {
            if (map.has(source)) {
                state.totals[source] = map.optLong(source, 0L).coerceAtLeast(0L)
            }
        }
    }
    root.optJSONObject("indexed")?.let { map ->
        for (source in ALL_SOURCES) {
            if (map.has(source)) {
                state.indexed[source] = map.optLong(source, 0L).coerceAtLeast(0L)
            }
        }
    }
    root.optJSONObject("failed_counts")?.let { map ->
        for (source in ALL_SOURCES) {
            if (map.has(source)) {
                state.failedCounts[source] = map.optLong(source, 0L).coerceAtLeast(0L)
            }
        }
    }
    root.optJSONObject("coverage")?.let { map ->
        for (source in ALL_SOURCES) {
            val item = map.optJSONObject(source) ?: continue
            state.coverage[source] = SourceCoverage(
                indexed = item.optLong("indexed", 0L).coerceAtLeast(0L),
                failures = item.optLong("failures", 0L).coerceAtLeast(0L),
                status = item.nullableString("status"),
                complete = item.nullableBoolean("complete"),
                done = item.nullableBoolean("done"),
                permission = item.nullableString("permission"),
                errorCode = item.nullableString("error_code"),
                errorMessage = item.nullableString("error_message"),
            )
        }
    }
    root.optJSONArray("failures")?.let { array ->
        for (index in 0 until minOf(array.length(), MAX_FAILURES)) {
            val item = array.optJSONObject(index) ?: continue
            val source = item.optString("source", "")
            val message = item.optString("message", "")
            if (source !in ALL_SOURCES || message.isBlank()) continue
            state.failures += FailureItem(
                source = source,
                message = message,
                code = item.nullableString("code"),
                at = item.optLong("at", 0L).coerceAtLeast(0L),
                retryable = item.optBoolean("retryable", true),
            )
        }
    }
    return state
}

private fun saveState(file: File, state: IndexState) {
    val filesRoot = file.absoluteFile.parentFile?.parentFile ?: return
    if (!filesRoot.isDirectory) return
    val root = JSONObject()
    root.put("version", 1)
    root.put("task_id", state.taskId)
    root.put("task_version", state.taskVersion)
    root.put("paused", state.paused)
    root.put("active", state.active)
    root.put("auto_incremental", state.autoIncremental)
    root.put("batch_size", state.batchSize)
    if (state.limitOverride == null) root.put("limit_override", JSONObject.NULL)
    else root.put("limit_override", state.limitOverride)
    if (state.requestedSources == null) root.put("requested_sources", JSONObject.NULL)
    else root.put("requested_sources", JSONArray(state.requestedSources))
    root.put("enabled_sources", JSONArray(state.enabledSources.toList()))
    root.put("totals", JSONObject().apply {
        for (source in ALL_SOURCES) state.totals[source]?.let { put(source, it) }
    })
    root.put("indexed", JSONObject().apply {
        for (source in ALL_SOURCES) state.indexed[source]?.let { put(source, it) }
    })
    root.put("failed_counts", JSONObject().apply {
        for (source in ALL_SOURCES) state.failedCounts[source]?.let { put(source, it) }
    })
    root.put("coverage", JSONObject().apply {
        for (source in ALL_SOURCES) {
            val cov = state.coverage[source] ?: continue
            put(source, JSONObject().apply {
                put("indexed", cov.indexed)
                put("failures", cov.failures)
                putNullable("status", cov.status)
                putNullable("complete", cov.complete)
                putNullable("done", cov.done)
                putNullable("permission", cov.permission)
                putNullable("error_code", cov.errorCode)
                putNullable("error_message", cov.errorMessage)
            })
        }
    })
    root.put("failures", JSONArray().apply {
        state.failures.takeLast(MAX_FAILURES).forEach { item ->
            put(JSONObject().apply {
                put("source", item.source)
                put("message", item.message)
                putNullable("code", item.code)
                put("at", item.at)
                put("retryable", item.retryable)
            })
        }
    })
    val parent = file.absoluteFile.parentFile
    if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) return
    val temp = File(parent, file.name + ".tmp")
    temp.writeText(root.toString(), Charsets.UTF_8)
    try {
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun JSONObject.putNullable(key: String, value: Any?) {
    put(key, value ?: JSONObject.NULL)
}

private fun JSONObject.nullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key, "").takeIf { it.isNotEmpty() }

private fun JSONObject.nullableBoolean(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else optBoolean(key)

private fun JSONArray.stringList(): List<String> {
    val result = ArrayList<String>()
    for (index in 0 until length()) {
        val value = opt(index)
        if (value is String) result += value
    }
    return result
}

private fun parseSourceList(value: Any?, field: String): List<String> {
    if (value !is List<*>) throw IllegalArgumentException("$field 必须是字符串列表")
    val result = LinkedHashSet<String>()
    for (entry in value) {
        val text = entry as? String ?: throw IllegalArgumentException("$field 只能包含字符串")
        val id = text.trim()
        if (id !in ALL_SOURCES) throw IllegalArgumentException("$field 包含未知来源：$text")
        result += id
    }
    return result.toList()
}

private fun parsePositiveInt(value: Any?, field: String, max: Int = 200): Int {
    val number: Long = when (value) {
        is Number -> {
            val double = value.toDouble()
            if (!double.isFinite() || double != Math.rint(double)) {
                throw IllegalArgumentException("$field 必须是整数")
            }
            value.toLong()
        }
        is String -> value.trim().toLongOrNull()
            ?: throw IllegalArgumentException("$field 必须是整数")
        else -> throw IllegalArgumentException("$field 必须是整数")
    }
    if (number !in 1L..max.toLong()) {
        throw IllegalArgumentException("$field 必须在 1..$max 之间")
    }
    return number.toInt()
}

private fun parseBoolean(value: Any?, field: String): Boolean =
    value as? Boolean ?: throw IllegalArgumentException("$field 必须是布尔值")

private fun effectiveSources(state: IndexState): List<String> {
    val requested = state.requestedSources
    return INDEXABLE_SOURCES.filter { source ->
        source in state.enabledSources && (requested == null || source in requested)
    }
}

private fun isEmbeddingModelAvailable(context: Context): Boolean {
    val file = runCatching { VectorActions.modelFile(context) }.getOrNull() ?: return false
    return file.isFile && file.canRead() && file.length() > 0L
}

private fun directPermissionState(context: Context, id: String): String {
    fun granted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    return when (id) {
        "images" -> mediaPermissionState(context, Manifest.permission.READ_MEDIA_IMAGES)
        "videos" -> mediaPermissionState(context, Manifest.permission.READ_MEDIA_VIDEO)
        "audio" -> if (Build.VERSION.SDK_INT >= 33) {
            if (granted(Manifest.permission.READ_MEDIA_AUDIO)) "granted" else "denied"
        } else {
            if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) "granted" else "denied"
        }
        "contacts" -> if (granted(Manifest.permission.READ_CONTACTS)) "granted" else "denied"
        "calendar" -> if (granted(Manifest.permission.READ_CALENDAR)) "granted" else "denied"
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
            if (granted(Manifest.permission.POST_NOTIFICATIONS)) "granted" else "denied"
        } else {
            "granted"
        }
        "listener" -> if (notificationListenerGranted(context)) "granted" else "denied"
        else -> "denied"
    }
}

private fun mediaPermissionState(context: Context, fullPermission: String): String {
    if (Build.VERSION.SDK_INT >= 33) {
        if (context.checkSelfPermission(fullPermission) == PackageManager.PERMISSION_GRANTED) {
            return "granted"
        }
        if (Build.VERSION.SDK_INT >= 34 &&
            context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return "partial"
        }
        return "denied"
    }
    return if (context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED
    ) "granted" else "denied"
}

private fun notificationListenerGranted(context: Context): Boolean {
    val component = ComponentName(context, PhoneNotificationListener::class.java)
    return if (Build.VERSION.SDK_INT >= 27) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.isNotificationListenerAccessGranted(component) == true
    } else {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: ""
        enabled.split(':').any { it.startsWith(component.flattenToString()) }
    }
}

private fun normalizePermissionState(raw: String?): String? = when (raw?.trim()?.lowercase()) {
    "granted" -> "granted"
    "partial" -> "partial"
    "denied", "blocked" -> "denied"
    else -> null
}

private fun readPermissionStates(context: Context): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    try {
        val response = DeviceAccess(context).call("permissions.list", emptyMap())
        val items = response["items"] as? List<*>
        if (items != null) {
            for (raw in items) {
                val item = raw as? Map<*, *> ?: continue
                val id = item["id"] as? String ?: continue
                if (id !in PERMISSION_IDS) continue
                val state = normalizePermissionState(
                    (item["state"] ?: item["status"]) as? String,
                ) ?: continue
                result[id] = state
            }
        }
    } catch (_: Throwable) {
        // DeviceAccess 尚未集成或失败时，回退到同一 Android 系统事实。
    }
    for (id in PERMISSION_IDS) {
        if (id !in result) result[id] = directPermissionState(context, id)
    }
    return result
}

private data class DeviceConditions(
    val charging: Boolean,
    val batteryLow: Boolean,
    val thermalStatus: Int,
)

private fun readDeviceConditions(context: Context): DeviceConditions {
    val battery = context.getSystemService(BatteryManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    val batteryIntent = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
    val charging = battery?.isCharging == true ||
        status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL ||
        plugged != 0
    val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val percentLow = level >= 0 && scale > 0 && level * 100 / scale <= 15
    val batteryLow = runCatching { power?.isPowerSaveMode == true }.getOrDefault(false) ||
        batteryIntent?.getBooleanExtra("battery_low", false) == true ||
        percentLow
    val thermal = if (Build.VERSION.SDK_INT >= 29) {
        runCatching { power?.currentThermalStatus ?: 0 }.getOrDefault(0)
    } else {
        0
    }
    return DeviceConditions(charging, batteryLow, thermal)
}

private fun isLockedOrScreenOff(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    return keyguard?.isKeyguardLocked == true || power?.isInteractive == false
}

private fun conditionsAllowWork(conditions: DeviceConditions): Boolean =
    conditions.charging &&
        !conditions.batteryLow &&
        conditions.thermalStatus in 0..1

private fun indexSession(context: ScopedContext): IndexSession =
    IndexSession(SearchActions(context), INDEXABLE_SOURCES.toList())

private fun registerSession(key: String, session: IndexSession) {
    synchronized(sessionsLock) { activeSessions[key] = session }
}

private fun unregisterSession(key: String, session: IndexSession) {
    synchronized(sessionsLock) {
        if (activeSessions[key] === session) activeSessions.remove(key)
    }
}

private fun setSessionsForeground(active: Boolean) {
    val sessions = synchronized(sessionsLock) { activeSessions.values.toList() }
    for (session in sessions) {
        runCatching { session.setForeground(active) }
    }
}

private fun isWorkerRunning(key: String): Boolean = synchronized(workerLock) {
    workerRunning[key] == true
}

internal fun workerActiveFor(scoped: ScopedContext): Boolean = isWorkerRunning(rootKey(scoped))

internal fun ensureWorker(scoped: ScopedContext) {
    val key = rootKey(scoped)
    if (!scoped.filesRoot.exists()) return
    val ctrl = controller(scoped)
    if (ctrl.read().paused) return
    synchronized(workerLock) {
        if (workerRunning[key] == true) return
        workerRunning[key] = true
    }
    Thread({
        try {
            driveWorker(scoped, ctrl)
        } catch (_: Throwable) {
            // 后台线程不崩溃宿主；失败信息在下一轮状态检查中保留。
        } finally {
            synchronized(workerLock) { workerRunning.remove(key) }
        }
    }, "hermes-offline-index-$key".take(48)).apply { isDaemon = true }.start()
}

internal fun driveOnCurrentThread(scoped: ScopedContext) {
    val key = rootKey(scoped)
    if (!scoped.filesRoot.exists()) return
    val ctrl = controller(scoped)
    if (ctrl.read().paused) return
    synchronized(workerLock) {
        if (workerRunning[key] == true) {
            // 另一线程正在驱动同一根目录，等待其结束即可。
            while (workerRunning[key] == true) {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            return
        }
        workerRunning[key] = true
    }
    try {
        driveWorker(scoped, ctrl)
    } finally {
        synchronized(workerLock) { workerRunning.remove(key) }
    }
}

private fun driveWorker(scoped: ScopedContext, ctrl: RootController) {
    val key = rootKey(scoped)
    var session: IndexSession? = null
    try {
        while (true) {
            if (!scoped.filesRoot.exists()) break
            if (foregroundDepth.get() > 0) break
            val snapshot = ctrl.read()
            if (snapshot.paused || !snapshot.active) break
            if (isLockedOrScreenOff(scoped)) break
            val conditions = readDeviceConditions(scoped)
            if (!conditionsAllowWork(conditions)) break

            val permissions = readPermissionStates(scoped)
            val modelAvailable = isEmbeddingModelAvailable(scoped)
            val sources = effectiveSources(snapshot)
            if (sources.isEmpty()) break

            val generationBeforeDiscovery = ctrl.generation
            val discovered = discoverSources(scoped, ctrl, sources, permissions)
            if (ctrl.generation != generationBeforeDiscovery) break
            if (discovered) continue

            if (!modelAvailable) break
            val maxShards = snapshot.limitOverride ?: snapshot.batchSize
            val generationBefore = ctrl.generation
            var skippedByPause = false
            val report = synchronized(ctrl.operationLock) {
                val latest = ctrl.read()
                if (latest.paused || ctrl.generation != generationBefore) {
                    skippedByPause = true
                    emptyMap()
                } else {
                    val active = session ?: indexSession(scoped).also {
                        session = it
                        registerSession(key, it)
                        it.setForeground(foregroundDepth.get() > 0)
                    }
                    applySessionControls(active, latest)
                    active.setForeground(foregroundDepth.get() > 0)
                    try {
                        active.step(
                            conditions.charging,
                            conditions.batteryLow,
                            conditions.thermalStatus,
                            maxShards,
                        )
                    } catch (error: Throwable) {
                        sessionFailureReport(error, sources)
                    }
                }
            }
            if (skippedByPause) break
            val pauseReason = report["pauseReason"] as? String
            val done = report["done"] == true
            val coverage = normalizeCoverage(report["coverage"])
            ctrl.mutate { state ->
                if (ctrl.generation != generationBefore) return@mutate
                if (coverage.isNotEmpty()) updateCoverage(state, coverage, modelAvailable)
                if (pauseReason != null) {
                    state.failures.removeAll { it.code == "PAUSE" }
                }
                if (done && pauseReason == null) {
                    state.active = false
                    state.requestedSources = null
                    state.limitOverride = null
                }
            }
            if (pauseReason != null) break
            if (done) break
        }
    } finally {
        val activeSession = session
        if (activeSession != null) {
            unregisterSession(key, activeSession)
            runCatching { activeSession.setForeground(false) }
            runCatching { activeSession.close() }
        }
    }
}

private fun applySessionControls(session: IndexSession, state: IndexState) {
    val requested = state.requestedSources
    for (source in INDEXABLE_SOURCES) {
        val enabled = source in state.enabledSources &&
            (requested == null || source in requested)
        runCatching { session.setSourceEnabled(source, enabled) }
    }
}

private fun sessionFailureReport(error: Throwable, sources: List<String>): Map<String, Any?> {
    val message = (error.message ?: error.javaClass.simpleName).take(200).ifBlank { "索引步骤失败" }
    val cov = linkedMapOf<String, Any?>()
    for (source in sources) {
        cov[source] = linkedMapOf<String, Any?>(
            "status" to "error",
            "complete" to false,
            "done" to false,
            "failures" to 1,
            "error" to linkedMapOf("code" to "ERROR", "message" to message),
        )
    }
    return linkedMapOf(
        "pauseReason" to null,
        "done" to true,
        "embedded" to 0,
        "nextCursor" to null,
        "coverage" to cov,
    )
}

private fun normalizeCoverage(raw: Any?): Map<String, Map<String, Any?>> {
    val root = raw as? Map<*, *> ?: return emptyMap()
    val nested = root["sources"] as? Map<*, *>
    val map = nested ?: root
    val result = LinkedHashMap<String, Map<String, Any?>>()
    for ((rawKey, rawValue) in map) {
        val source = rawKey as? String ?: continue
        if (source !in ALL_SOURCES) continue
        val value = rawValue as? Map<*, *> ?: continue
        val converted = LinkedHashMap<String, Any?>()
        for ((key, entry) in value) {
            val name = key as? String ?: continue
            converted[name] = entry
        }
        result[source] = converted
    }
    return result
}

private fun updateCoverage(
    state: IndexState,
    coverage: Map<String, Map<String, Any?>>,
    modelAvailable: Boolean,
) {
    for ((source, data) in coverage) {
        val indexed = (data["indexed"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        val failures = (data["failures"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        val errorMap = data["error"] as? Map<*, *>
        val errorCode = errorMap?.get("code") as? String
        val errorMessage = errorMap?.get("message") as? String
        val cov = state.coverage.getOrPut(source) { SourceCoverage() }
        cov.indexed = indexed
        cov.failures = failures
        cov.status = data["status"] as? String
        cov.complete = data["complete"] as? Boolean
        cov.done = data["done"] as? Boolean
        cov.permission = data["permission"] as? String
        cov.errorCode = errorCode
        cov.errorMessage = errorMessage
        state.indexed[source] = indexed
        val knownTotal = state.totals[source] ?: 0L
        val inferred = if (errorCode == "MODEL_UNAVAILABLE" && !modelAvailable) knownTotal else indexed + failures
        val total = maxOf(knownTotal, indexed, inferred)
        state.totals[source] = total
        val ignoreFailures = !modelAvailable && errorCode == "MODEL_UNAVAILABLE"
        state.failedCounts[source] = if (ignoreFailures) 0L else maxOf(failures, state.failedCounts[source] ?: 0L)
        if (!ignoreFailures && errorMessage != null && errorMessage.isNotBlank()) {
            recordFailure(
                state,
                source,
                errorMessage,
                errorCode,
                retryable = errorCode !in setOf("INVALID_ARGUMENT", "PERMISSION_DENIED"),
            )
        }
    }
}

private fun recordFailure(
    state: IndexState,
    source: String,
    message: String,
    code: String?,
    retryable: Boolean,
) {
    val trimmed = message.trim().take(200)
    if (trimmed.isEmpty()) return
    state.failures.removeAll { it.source == source && it.message == trimmed && it.code == code }
    state.failures += FailureItem(
        source = source,
        message = trimmed,
        code = code,
        at = System.currentTimeMillis().coerceAtLeast(0L),
        retryable = retryable,
    )
    while (state.failures.size > MAX_FAILURES) state.failures.removeAt(0)
}

private fun discoverSources(
    context: ScopedContext,
    ctrl: RootController,
    sources: List<String>,
    permissions: Map<String, String>,
): Boolean {
    val generation = ctrl.generation
    var didWork = false
    for (source in sources) {
        if (!context.filesRoot.exists() || ctrl.generation != generation) return false
        if (source == "annotation") {
            val run = ctrl.discoveryRun("annotation")
            if (run?.done == true) continue
            val count = runCatching {
                AnnotationStore(File(File(context.filesDir, "offline"), "annotations.json")).all().size.toLong()
            }.getOrDefault(0L)
            val annotationRun = ctrl.ensureDiscoveryRun("annotation")
            annotationRun.count = count
            annotationRun.done = true
            ctrl.mutate { state ->
                if (ctrl.generation == generation) {
                    state.totals["annotation"] = maxOf(count, state.indexed["annotation"] ?: 0L)
                }
            }
            didWork = true
            continue
        }
        if (source !in INDEXABLE_SOURCES) continue
        val permissionId = SOURCE_PERMISSION[source]
        val permission = permissionId?.let { permissions[it] } ?: "denied"
        if (permission == "denied") {
            val run = ctrl.ensureDiscoveryRun(source)
            if (!run.done) {
                run.done = true
                didWork = true
            }
            continue
        }
        val existing = ctrl.discoveryRun(source)
        if (existing?.done == true) continue
        val run = ctrl.ensureDiscoveryRun(source)
        var pages = 0
        while (!run.done && pages < DISCOVERY_PAGES_PER_TURN) {
            val page = try {
                fetchDiscoveryPage(context, source, run.cursor)
            } catch (error: Throwable) {
                val code = (error as? PhoneActionException)?.code
                run.done = true
                if (code == "PERMISSION_DENIED") {
                    continue
                }
                val message = (error.message ?: error.javaClass.simpleName).take(200)
                ctrl.mutate { state ->
                    if (ctrl.generation == generation) {
                        recordFailure(state, source, message.ifBlank { "来源扫描失败" }, code ?: "ERROR", true)
                        state.failedCounts[source] = maxOf(state.failedCounts[source] ?: 0L, 1L)
                    }
                }
                break
            }
            val items = page.first
            val nextCursor = page.second
            run.count += items.size
            pages++
            val finished = nextCursor == null
            if (finished) {
                run.cursor = null
                run.done = true
            } else {
                if (nextCursor == run.cursor) {
                    run.done = true
                } else {
                    run.cursor = nextCursor
                }
            }
            val countSnapshot = run.count
            val doneSnapshot = run.done
            ctrl.mutate { state ->
                if (ctrl.generation == generation) {
                    val old = state.totals[source] ?: 0L
                    state.totals[source] = if (doneSnapshot) {
                        maxOf(countSnapshot, state.indexed[source] ?: 0L)
                    } else {
                        maxOf(old, countSnapshot)
                    }
                }
            }
            if (ctrl.generation != generation) return false
            didWork = true
            if (finished) break
        }
        if (pages > 0) didWork = true
    }
    return didWork
}

private fun fetchDiscoveryPage(
    context: Context,
    source: String,
    cursor: String?,
): Pair<List<Map<String, Any?>>, String?> {
    val args = linkedMapOf<String, Any?>("limit" to DISCOVERY_PAGE_LIMIT)
    if (cursor != null) args["cursor"] = cursor
    val result: Map<String, Any?> = when (source) {
        "image" -> {
            args["action"] = "list"
            args["types"] = listOf("image")
            PhoneActions.call(context, "media", args)
        }
        "video" -> {
            args["action"] = "list"
            args["types"] = listOf("video")
            PhoneActions.call(context, "media", args)
        }
        "contact" -> {
            args["action"] = "list"
            PhoneActions.call(context, "contacts", args)
        }
        "calendar" -> {
            args["action"] = "events"
            val today = LocalDate.now(ZoneId.systemDefault())
            args["start_date"] = today.toString()
            args["end_date"] = today.plusDays(1).toString()
            PhoneActions.call(context, "calendar_list", args)
        }
        "notification" -> {
            args["action"] = "list"
            PhoneActions.call(context, "notifications", args)
        }
        else -> return emptyList<Map<String, Any?>>() to null
    }
    val rawItems = when (source) {
        "calendar" -> result["items"] ?: result["events"]
        "notification" -> result["items"] ?: result["notifications"]
        "contact" -> result["items"] ?: result["contacts"]
        else -> result["items"]
    }
    val items = (rawItems as? List<*>)?.mapNotNull { raw ->
        val map = raw as? Map<*, *> ?: return@mapNotNull null
        val converted = LinkedHashMap<String, Any?>()
        for ((key, value) in map) {
            val name = key as? String ?: continue
            converted[name] = value
        }
        converted
    } ?: emptyList()
    val next = (result["next_cursor"] ?: result["nextCursor"]) as? String
    return items to next?.takeIf { it.isNotBlank() }
}

private fun buildStatus(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
    val state = ctrl.read()
    val permissions = readPermissionStates(scoped)
    val modelAvailable = isEmbeddingModelAvailable(scoped)
    val conditions = readDeviceConditions(scoped)
    val locked = isLockedOrScreenOff(scoped)
    val foreground = foregroundDepth.get() > 0
    val sources = effectiveSources(state)
    val hasEnabled = sources.isNotEmpty() || state.enabledSources.isNotEmpty()
    val pendingModel = !modelAvailable && state.active && hasEnabled
    val workingNow = state.active &&
        !state.paused &&
        isWorkerRunning(rootKey(scoped)) &&
        modelAvailable &&
        conditionsAllowWork(conditions) &&
        !locked &&
        !foreground
    val allDenied = state.active && !state.paused && sources.isNotEmpty() && sources.all { source ->
        val permissionId = SOURCE_PERMISSION[source]
        val stateValue = if (permissionId == null) "granted" else permissions[permissionId] ?: "denied"
        stateValue == "denied"
    }
    val topState = when {
        state.paused -> "paused"
        pendingModel -> "waiting_model"
        allDenied -> "permission_denied"
        workingNow -> "running"
        else -> "idle"
    }
    val sourceRows = ArrayList<Map<String, Any?>>(ALL_SOURCES.size)
    var totalCompleted = 0L
    var totalCount = 0L
    var totalFailed = 0L
    for (id in ALL_SOURCES) {
        val permissionId = SOURCE_PERMISSION[id]
        val permission = if (permissionId == null) "granted" else permissions[permissionId] ?: "denied"
        val enabled = id in state.enabledSources
        val cov = state.coverage[id]
        val indexedRaw = maxOf(state.indexed[id] ?: 0L, cov?.indexed ?: 0L)
        val total = maxOf(state.totals[id] ?: 0L, indexedRaw)
        val indexed = indexedRaw.coerceAtMost(total)
        val pending = (total - indexed).coerceAtLeast(0L)
        val failed = state.failedCounts[id] ?: cov?.failures ?: 0L
        val sourceState = when {
            !enabled -> "idle"
            state.paused -> "paused"
            permission == "denied" -> "permission_denied"
            pendingModel -> "waiting_model"
            state.active && workingNow && id in sources -> "running"
            cov?.errorCode != null &&
                cov.errorCode != "MODEL_UNAVAILABLE" &&
                cov.errorCode != "PERMISSION_DENIED" -> "error"
            total > 0L || indexed > 0L || cov?.complete == true -> "ready"
            else -> "idle"
        }
        val progress = if (total > 0L) indexed.toDouble() / total.toDouble() else 0.0
        sourceRows += linkedMapOf(
            "id" to id,
            "kind" to "index_source",
            "ref" to "index_source:$id",
            "version" to "1",
            "name" to (SOURCE_LABELS[id] ?: id),
            "enabled" to enabled,
            "state" to sourceState,
            "permission" to permission,
            "total" to total,
            "indexed" to indexed,
            "pending" to pending,
            "failed" to failed.coerceAtLeast(0L),
            "completed" to indexed,
            "progress" to progress.coerceIn(0.0, 1.0),
        )
        totalCompleted += indexed
        totalCount += total
        totalFailed += failed
    }
    val progress = if (totalCount > 0L) totalCompleted.toDouble() / totalCount.toDouble() else 0.0
    return linkedMapOf(
        "kind" to "index_job",
        "ref" to "index_job:${state.taskId}",
        "version" to state.taskVersion,
        "state" to topState,
        "running" to (topState == "running"),
        "paused" to state.paused,
        "pending_model" to pendingModel,
        "completed" to totalCompleted,
        "total" to totalCount,
        "progress" to progress.coerceIn(0.0, 1.0),
        "failedCount" to totalFailed,
        "sources" to sourceRows,
    )
}

private fun failuresMap(state: IndexState): Map<String, Any?> {
    val rows = ArrayList<Map<String, Any?>>()
    for (item in state.failures.takeLast(MAX_FAILURES)) {
        rows += linkedMapOf(
            "source" to item.source,
            "message" to item.message,
            "reason" to (item.code ?: "error"),
            "at" to item.at.coerceAtLeast(0L),
            "retryable" to item.retryable,
        )
    }
    return linkedMapOf("items" to rows)
}

private fun ensureObserver(scoped: ScopedContext) {
    val key = rootKey(scoped)
    synchronized(observers) {
        if (observers.containsKey(key)) return
    }
    val handler = Handler(Looper.getMainLooper())
    val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = onChange(selfChange, null)

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val files = scoped.filesRoot
            if (!files.exists()) {
                runCatching { scoped.contentResolver.unregisterContentObserver(this) }
                synchronized(observers) { observers.remove(key) }
                return
            }
            val ctrl = controller(scoped)
            val state = ctrl.read()
            if (state.paused) return
            if (!state.autoIncremental && !state.active) return
            if (state.autoIncremental) {
                ctrl.mutate { it.active = true }
            }
            ctrl.markDiscoveryDirty(ALL_SOURCES)
            schedulePeriodic(scoped)
            scheduleCompensation(scoped, ctrl)
            triggerWork(scoped)
        }
    }
    val uris = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        ContactsContract.Contacts.CONTENT_URI,
        CalendarContract.Events.CONTENT_URI,
    )
    try {
        for (uri in uris) {
            scoped.contentResolver.registerContentObserver(uri, true, observer)
        }
        synchronized(observers) { observers[key] = observer }
    } catch (_: Throwable) {
        runCatching { scoped.contentResolver.unregisterContentObserver(observer) }
    }
}

internal fun schedulePeriodic(scoped: ScopedContext) {
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(scoped, IndexJobsJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID_PERIODIC, component)
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
        builder.setExtras(scopedExtras(scoped))
        scheduler.schedule(builder.build())
    }
}

private fun scheduleImmediateJob(scoped: ScopedContext) {
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(scoped, IndexJobsJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID_IMMEDIATE, component)
            .setMinimumLatency(0L)
            .setPersisted(true)
        builder.setExtras(scopedExtras(scoped))
        scheduler.schedule(builder.build())
    }
}

private fun cancelJobs(scoped: ScopedContext) {
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        scheduler.cancel(JOB_ID_IMMEDIATE)
        scheduler.cancel(JOB_ID_PERIODIC)
    }
}

private fun scheduleCompensation(scoped: ScopedContext, ctrl: RootController) {
    val key = rootKey(scoped)
    synchronized(compensationLock) {
        val existing = compensationFutures[key]
        if (existing != null && !existing.isDone) return
        if (!scoped.filesRoot.exists()) return
        val future = compensationExecutor.scheduleWithFixedDelay(
            {
                try {
                    if (!scoped.filesRoot.exists()) {
                        cancelCompensation(key)
                        return@scheduleWithFixedDelay
                    }
                    val state = ctrl.read()
                    if (state.paused) return@scheduleWithFixedDelay
                    if (!state.autoIncremental && !state.active) return@scheduleWithFixedDelay
                    if (isWorkerRunning(key)) return@scheduleWithFixedDelay
                    if (state.autoIncremental) {
                        ctrl.mutate { if (!it.paused && it.autoIncremental) it.active = true }
                    }
                    ctrl.markDiscoveryDirty(ALL_SOURCES)
                    ensureWorker(scoped)
                } catch (_: Throwable) {
                    // 补偿失败不影响后续定时检查。
                }
            },
            COMPENSATION_INTERVAL_MS,
            COMPENSATION_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
        compensationFutures[key] = future
    }
}

private fun cancelCompensation(key: String) {
    synchronized(compensationLock) {
        compensationFutures.remove(key)?.cancel(false)
    }
}

private fun triggerWork(scoped: ScopedContext) {
    if (!scoped.filesRoot.exists()) return
    val startedService = try {
        IndexJobsService.start(scoped)
        true
    } catch (_: Throwable) {
        false
    }
    if (!startedService) {
        ensureWorker(scoped)
    }
    scheduleImmediateJob(scoped)
}

private fun validateResource(
    scoped: ScopedContext,
    ctrl: RootController,
    args: Map<String, Any?>,
) {
    if (!args.containsKey("resource")) return
    val raw = args["resource"] ?: return
    val state = ctrl.read()
    val expectedRef = "index_job:${state.taskId}"
    val expectedVersion = state.taskVersion
    when (raw) {
        is String -> {
            if (raw != expectedRef) {
                throw IllegalArgumentException("resource 不属于当前索引任务：$raw")
            }
        }
        is Map<*, *> -> {
            val kind = raw["kind"] as? String
            val ref = raw["ref"] as? String
            val version = raw["version"] as? String
            if (kind != "index_job" || ref != expectedRef || version != expectedVersion) {
                throw IllegalArgumentException("resource 与当前索引任务不匹配")
            }
        }
        else -> throw IllegalArgumentException("resource 必须是索引任务引用或 {kind,ref,version}")
    }
}

object IndexJobs {
    /**
     * 来源数据可能变化时调用（ContentObserver / 通知监听 / 模型变化等）。
     * 用户暂停时保持暂停；否则按自动增量或未完成同步恢复后台工作。
     */
    fun changed(context: Context) {
        val scoped = wrapContext(context)
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        ensureObserver(scoped)
        val state = ctrl.read()
        if (state.paused) return
        if (!state.autoIncremental && !state.active) return
        if (state.autoIncremental) {
            ctrl.mutate { if (!it.paused) it.active = true }
        }
        ctrl.markDiscoveryDirty(ALL_SOURCES)
        schedulePeriodic(scoped)
        scheduleCompensation(scoped, ctrl)
        triggerWork(scoped)
    }

    fun initialize(context: Context) {
        val scoped = wrapContext(context)
        val ctrl = controller(scoped)
        ensureObserver(scoped)
        schedulePeriodic(scoped)
        val state = ctrl.read()
        if (state.active || state.autoIncremental) {
            scheduleCompensation(scoped, ctrl)
        }
        if (state.active && !state.paused) {
            triggerWork(scoped)
        }
    }

    fun call(context: Context, method: String, args: Map<String, Any?>): Map<String, Any?> {
        val scoped = wrapContext(context)
        val ctrl = controller(scoped)
        ensureObserver(scoped)
        validateResource(scoped, ctrl, args)
        return when (method) {
            "index.status" -> buildStatus(scoped, ctrl)
            "index.sources" -> {
                val status = buildStatus(scoped, ctrl)
                linkedMapOf<String, Any?>().apply {
                    putAll(status)
                    put("items", status["sources"])
                }
            }
            "index.sync" -> sync(scoped, ctrl, args)
            "index.pause" -> pause(scoped, ctrl)
            "index.resume" -> resume(scoped, ctrl)
            "index.configure" -> configure(scoped, ctrl, args)
            "index.failures" -> failuresMap(ctrl.read())
            "index.clear" -> clear(scoped, ctrl)
            "index.rebuild" -> rebuild(scoped, ctrl, args)
            else -> throw IllegalArgumentException("不支持的索引方法：$method")
        }
    }

    /**
     * 前台查询期间让出后台索引；支持嵌套调用，异常时也恢复。
     */
    fun <T> foreground(block: () -> T): T {
        val depth = foregroundDepth.incrementAndGet()
        if (depth == 1) setSessionsForeground(true)
        try {
            return block()
        } finally {
            val remaining = foregroundDepth.decrementAndGet()
            if (remaining <= 0) {
                foregroundDepth.set(0)
                setSessionsForeground(false)
            }
        }
    }

    internal fun onPeriodic(scoped: ScopedContext) {
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        val state = ctrl.read()
        if (state.paused) return
        if (!state.autoIncremental && !state.active) return
        if (state.autoIncremental) {
            ctrl.mutate { if (!it.paused && it.autoIncremental) it.active = true }
        }
        ctrl.markDiscoveryDirty(ALL_SOURCES)
        driveOnCurrentThread(scoped)
    }

    internal fun onSystemWake(context: Context) {
        val scoped = wrapContext(context)
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        val state = ctrl.read()
        if (state.paused || !state.active) return
        ctrl.markDiscoveryDirty(ALL_SOURCES)
        scheduleCompensation(scoped, ctrl)
        triggerWork(scoped)
    }

    private fun sync(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val sources = args["sources"]?.let { parseSourceList(it, "sources") }
        val limit = args["limit"]?.let { parsePositiveInt(it, "limit", 200) }
        ctrl.mutate { state ->
            state.active = true
            state.requestedSources = sources
            state.limitOverride = limit
        }
        ctrl.markDiscoveryDirty(sources ?: ALL_SOURCES)
        schedulePeriodic(scoped)
        scheduleCompensation(scoped, ctrl)
        val state = ctrl.read()
        if (!state.paused) triggerWork(scoped)
        return buildStatus(scoped, ctrl)
    }

    private fun pause(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        ctrl.mutate { it.paused = true }
        cancelCompensation(rootKey(scoped))
        // 等当前分片步骤结束，确保 pause 返回后不再产生新的向量提交。
        synchronized(ctrl.operationLock) { }
        return buildStatus(scoped, ctrl)
    }

    private fun resume(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        val state = ctrl.mutate { it.paused = false }
        schedulePeriodic(scoped)
        scheduleCompensation(scoped, ctrl)
        if (state.active) triggerWork(scoped)
        return buildStatus(scoped, ctrl)
    }

    private fun configure(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val enabledRaw = when {
            args.containsKey("enabled_sources") -> args["enabled_sources"]
            args.containsKey("enabledSources") -> args["enabledSources"]
            else -> null
        }
        val autoRaw = when {
            args.containsKey("auto_incremental") -> args["auto_incremental"]
            args.containsKey("autoIncremental") -> args["autoIncremental"]
            else -> null
        }
        val batchRaw = when {
            args.containsKey("batch_size") -> args["batch_size"]
            args.containsKey("batchSize") -> args["batchSize"]
            else -> null
        }
        val enabled = enabledRaw?.let { parseSourceList(it, "enabled_sources") }
        val auto = autoRaw?.let { parseBoolean(it, "auto_incremental") }
        val batch = if (batchRaw == null) null else parsePositiveInt(batchRaw, "batch_size", 200)
        ctrl.mutate { state ->
            if (enabled != null) {
                state.enabledSources.clear()
                state.enabledSources.addAll(enabled)
            }
            if (auto != null) state.autoIncremental = auto
            if (batch != null) state.batchSize = batch
        }
        ctrl.markDiscoveryDirty(enabled ?: ALL_SOURCES)
        schedulePeriodic(scoped)
        val state = ctrl.read()
        if (state.autoIncremental || state.active) scheduleCompensation(scoped, ctrl)
        if (state.active && !state.paused) triggerWork(scoped)
        return buildStatus(scoped, ctrl)
    }

    private fun rebuild(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val requested = args["sources"]?.let { parseSourceList(it, "sources") }
        val selected = requested?.takeIf { it.isNotEmpty() } ?: ALL_SOURCES
        ctrl.generation++
        ctrl.mutate { state ->
            state.paused = false
            state.active = true
            state.requestedSources = requested?.takeIf { it.isNotEmpty() }
            state.limitOverride = null
            for (source in selected) {
                state.totals[source] = 0L
                state.indexed[source] = 0L
                state.failedCounts[source] = 0L
                state.coverage.remove(source)
                state.failures.removeAll { it.source == source }
            }
        }
        ctrl.markDiscoveryDirty(selected)
        cancelCompensation(rootKey(scoped))
        schedulePeriodic(scoped)
        scheduleCompensation(scoped, ctrl)
        synchronized(ctrl.operationLock) {
            val session = indexSession(scoped)
            try {
                session.clear(selected)
                for (source in selected) {
                    if (source in INDEXABLE_SOURCES) {
                        runCatching { session.requestRebuild(source) }
                    }
                }
            } finally {
                runCatching { session.close() }
            }
        }
        triggerWork(scoped)
        return buildStatus(scoped, ctrl)
    }

    private fun clear(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        ctrl.generation++
        ctrl.mutate { state ->
            state.paused = false
            state.active = false
            state.requestedSources = null
            state.limitOverride = null
            state.totals.clear()
            state.indexed.clear()
            state.failedCounts.clear()
            state.coverage.clear()
            state.failures.clear()
        }
        ctrl.clearDiscovery()
        cancelCompensation(rootKey(scoped))
        cancelJobs(scoped)
        synchronized(ctrl.operationLock) {
            val session = indexSession(scoped)
            try {
                session.clear(ALL_SOURCES)
            } finally {
                runCatching { session.close() }
            }
        }
        return buildStatus(scoped, ctrl)
    }
}
