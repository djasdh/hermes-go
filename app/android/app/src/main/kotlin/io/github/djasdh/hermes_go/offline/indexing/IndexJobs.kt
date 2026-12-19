package io.github.djasdh.hermes_go.offline.indexing

import android.Manifest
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
import android.os.SystemClock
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
import io.github.djasdh.hermes_go.offline.media.MediaPermissionDeniedException
import io.github.djasdh.hermes_go.offline.media.MediaStoreAudioSourceAdapter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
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
internal const val EXTRA_JOB_GENERATION = "offline_index_job_generation"
internal const val EXTRA_JOB_AUTO_COMPENSATION = "offline_index_job_auto_compensation"

internal const val JOB_ID_PERIODIC = 0x49445831
internal const val JOB_ID_AUTO = 0x49445832
internal const val JOB_ID_MANUAL = 0x49445833
internal const val JOB_ID_RETRY = 0x49445834
internal const val JOB_ID_CONTINUE = 0x49445835
internal const val WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
private const val EXECUTION_BUDGET_MS = 8 * 60_000L
private const val POWER_WAIT_RETRY_MS = 60_000L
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

private fun normalizeDir(file: File): File = file.absoluteFile.normalize()

private fun wrapContext(context: Context): ScopedContext {
    if (context is ScopedContext) return context
    val files = normalizeDir(context.filesDir)
    val cache = normalizeDir(context.cacheDir)
    val noBackup = normalizeDir(
        runCatching { context.noBackupFilesDir }.getOrNull()
            ?: File(files.parentFile, "no_backup"),
    )
    val databases = normalizeDir(
        context.getDatabasePath("phone-vectors.db").absoluteFile.parentFile
            ?: File(files.parentFile, "databases"),
    )
    return ScopedContext(context, files, cache, noBackup, databases)
}

private fun scopedExtras(
    context: ScopedContext,
    generation: Long = -1L,
    autoCompensation: Boolean = false,
): PersistableBundle = PersistableBundle().apply {
    putString(EXTRA_FILES_DIR, context.filesRoot.absolutePath)
    putString(EXTRA_CACHE_DIR, context.cacheRoot.absolutePath)
    putString(EXTRA_NO_BACKUP_DIR, context.noBackupRoot.absolutePath)
    putString(EXTRA_DATABASE_DIR, context.databasesRoot.absolutePath)
    putLong(EXTRA_JOB_GENERATION, generation)
    putBoolean(EXTRA_JOB_AUTO_COMPENSATION, autoCompensation)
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
    val filesDir = normalizeDir(File(files))
    val cacheDir = normalizeDir(
        cache?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(filesDir.parentFile, "cache"),
    )
    val noBackupDir = normalizeDir(
        noBackup?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(filesDir.parentFile, "no_backup"),
    )
    return ScopedContext(app, filesDir, cacheDir, noBackupDir, normalizeDir(File(databases)))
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
    var clearGeneration: Long = 0L,
    var requestGeneration: Long = 0L,
    var paused: Boolean = false,
    var active: Boolean = false,
    var autoIncremental: Boolean = true,
    var chargingOnly: Boolean = true,
    var lowBatteryPause: Boolean = true,
    var thermalPause: Boolean = true,
    var manualRun: Boolean = false,
    var consecutiveErrors: Int = 0,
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

internal data class IndexNotificationSnapshot(
    val active: Boolean,
    val paused: Boolean,
    val indexed: Long,
    val total: Long,
) {
    val indeterminate: Boolean get() = total <= 0L
    val percent: Int
        get() = if (total <= 0L) {
            0
        } else {
            ((indexed.coerceIn(0L, total) * 100L) / total).toInt().coerceIn(0, 100)
        }
}

private class DiscoveryRun(
    var cursor: String? = null,
    var count: Long = 0L,
    var done: Boolean = false,
)

private class RootController(val stateFile: File) {
    val lock = Any()
    val operationLock = Any()
    val discoveryLock = Any()
    @Volatile var generation: Long = 0L
    @Volatile var stopRequested: Boolean = false
    @Volatile var pendingWake: Boolean = false
    @Volatile var scoped: ScopedContext? = null
    private var cached: IndexState? = null
    private val discovery = HashMap<String, DiscoveryRun>()

    fun read(): IndexState = synchronized(lock) {
        cached?.let { return it }
        val loaded = loadState(stateFile)
        if (loaded.taskId.isBlank()) loaded.taskId = newTaskId()
        if (loaded.taskVersion.isBlank()) loaded.taskVersion = TASK_VERSION
        if (loaded.clearGeneration > generation) generation = loaded.clearGeneration
        cached = loaded
        if (!stateFile.isFile) saveState(stateFile, loaded)
        loaded
    }

    fun mutate(block: (IndexState) -> Unit): IndexState {
        val state = synchronized(lock) {
            val loaded = cached ?: loadState(stateFile).also {
                cached = it
                if (it.clearGeneration > generation) generation = it.clearGeneration
            }
            block(loaded)
            saveState(stateFile, loaded)
            loaded
        }
        scoped?.let { IndexWorkNotifications.onStateChanged(it) }
        return state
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

private fun rootKey(scoped: ScopedContext): String =
    normalizeDir(File(scoped.filesRoot, "offline-indexing/index-state.json")).path

private fun controller(scoped: ScopedContext): RootController {
    val key = rootKey(scoped)
    val ctrl = synchronized(controllersLock) {
        controllers.getOrPut(key) {
            RootController(File(scoped.filesRoot, "offline-indexing/index-state.json"))
        }
    }
    if (ctrl.scoped == null) ctrl.scoped = scoped
    return ctrl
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
    state.clearGeneration = root.optLong("clear_generation", 0L).coerceAtLeast(0L)
    state.requestGeneration = root.optLong("request_generation", 0L).coerceAtLeast(0L)
    state.paused = root.optBoolean("paused", false)
    state.active = root.optBoolean("active", false)
    state.autoIncremental = root.optBoolean("auto_incremental", true)
    state.chargingOnly = root.optBoolean("charging_only", true)
    state.lowBatteryPause = root.optBoolean("low_battery_pause", true)
    state.thermalPause = root.optBoolean("thermal_pause", true)
    state.manualRun = root.optBoolean("manual_run", false)
    state.consecutiveErrors = root.optInt("consecutive_errors", 0).coerceIn(0, 20)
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
    root.put("clear_generation", state.clearGeneration)
    root.put("request_generation", state.requestGeneration)
    root.put("paused", state.paused)
    root.put("active", state.active)
    root.put("auto_incremental", state.autoIncremental)
    root.put("charging_only", state.chargingOnly)
    root.put("low_battery_pause", state.lowBatteryPause)
    root.put("thermal_pause", state.thermalPause)
    root.put("manual_run", state.manualRun)
    root.put("consecutive_errors", state.consecutiveErrors)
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

private fun sourceAccessible(source: String, permissions: Map<String, String>): Boolean {
    if (source == "annotation") return true
    if (source == "audio") {
        val audio = permissions["audio"] ?: "denied"
        val videos = permissions["videos"] ?: "denied"
        return audio != "denied" || videos != "denied"
    }
    val permissionId = SOURCE_PERMISSION[source] ?: return false
    return (permissions[permissionId] ?: "denied") != "denied"
}

private fun isDiscoveryPermissionError(error: Throwable): Boolean {
    if (error is SecurityException || error is MediaPermissionDeniedException) return true
    val code = (error as? PhoneActionException)?.code?.trim()?.uppercase() ?: return false
    return code == "PERMISSION_DENIED" || code.startsWith("PERMISSION_")
}

private data class IndexDeviceSnapshot(
    val charging: Boolean,
    val batteryLow: Boolean,
    val thermalStatus: Int,
    val percent: Int = -1,
)

private fun readDeviceConditions(context: Context): IndexDeviceSnapshot {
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
    val percent = if (level >= 0 && scale > 0) {
        (level * 100 / scale).coerceIn(0, 100)
    } else {
        -1
    }
    val percentLow = percent in 0..15
    val batteryLow = runCatching { power?.isPowerSaveMode == true }.getOrDefault(false) ||
        batteryIntent?.getBooleanExtra("battery_low", false) == true ||
        percentLow
    val thermal = if (Build.VERSION.SDK_INT >= 29) {
        runCatching { power?.currentThermalStatus ?: 0 }.getOrDefault(0)
    } else {
        0
    }
    return IndexDeviceSnapshot(charging, batteryLow, thermal, percent)
}

private fun powerWaitReason(state: IndexState, snapshot: IndexDeviceSnapshot): String? =
    IndexPowerPolicy.waitReason(
        manual = state.manualRun,
        chargingOnly = state.chargingOnly,
        lowBatteryPause = state.lowBatteryPause,
        thermalPause = state.thermalPause,
        charging = snapshot.charging,
        batteryLow = snapshot.batteryLow,
        thermalStatus = snapshot.thermalStatus,
        percent = snapshot.percent,
    )

/** 将用户策略映射为交给 IndexSession/Worker 的约束；用户主动同步不要求充电。 */
private fun effectiveConditions(
    state: IndexState,
    snapshot: IndexDeviceSnapshot,
): IndexDeviceSnapshot {
    val reason = powerWaitReason(state, snapshot)
    val charging = when {
        state.manualRun -> true
        !state.chargingOnly -> true
        else -> snapshot.charging
    }
    val batteryLow = reason == "low_battery"
    val thermal = if (state.thermalPause) snapshot.thermalStatus else 0
    return IndexDeviceSnapshot(charging, batteryLow, thermal, snapshot.percent)
}

private fun conditionsAllowWork(state: IndexState, snapshot: IndexDeviceSnapshot): Boolean =
    powerWaitReason(state, snapshot) == null

private fun <T> withWakeLock(scoped: ScopedContext, block: () -> T): T {
    val power = scoped.getSystemService(PowerManager::class.java)
    val lock = if (power != null) {
        runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hermes:offline-index").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()
    } else null
    return try {
        block()
    } finally {
        runCatching {
            if (lock?.isHeld == true) lock.release()
        }
    }
}

private fun backoffDelay(errors: Int): Long {
    val shift = (errors - 1).coerceIn(0, 5)
    return (15_000L shl shift).coerceAtMost(15 * 60_000L)
}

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

private fun signalSessionsForegroundAsync(active: Boolean) {
    val empty = synchronized(sessionsLock) { activeSessions.isEmpty() }
    if (empty) return
    Thread({ setSessionsForeground(active) }, "hermes-index-fg-signal").apply { isDaemon = true }.start()
}

private fun isWorkerRunning(key: String): Boolean = synchronized(workerLock) {
    workerRunning[key] == true
}

internal fun workerActiveFor(scoped: ScopedContext): Boolean = isWorkerRunning(rootKey(scoped))

private fun recordWorkerFailure(
    scoped: ScopedContext,
    ctrl: RootController,
    error: Throwable,
    sourceHint: String? = null,
) {
    if (!scoped.filesRoot.exists()) return
    val message = (error.message ?: error.javaClass.simpleName)
        .take(200).ifBlank { "后台索引失败" }
    val code = (error as? PhoneActionException)?.code ?: "ERROR"
    val updated = ctrl.mutate { state ->
        val source = sourceHint ?: effectiveSources(state).firstOrNull() ?: "image"
        recordFailure(state, source, message, code, retryable = true)
        state.consecutiveErrors = (state.consecutiveErrors + 1).coerceAtMost(20)
    }
    if (updated.active && !updated.paused && !ctrl.stopRequested) {
        scheduleRetryJob(scoped, ctrl, backoffDelay(updated.consecutiveErrors))
    }
}

private fun schedulePowerWaitRetry(scoped: ScopedContext, ctrl: RootController) {
    if (!scoped.filesRoot.exists() || ctrl.stopRequested) return
    val state = ctrl.read()
    if (!state.active || state.paused) return
    powerWaitReason(state, readDeviceConditions(scoped)) ?: return
    // 条件等待期间降低唤醒频率，由充电/亮屏广播与延迟任务共同恢复，避免忙循环。
    scheduleContinueJob(scoped, ctrl, state.manualRun, POWER_WAIT_RETRY_MS)
}

internal fun ensureWorker(scoped: ScopedContext) {
    val key = rootKey(scoped)
    if (!scoped.filesRoot.exists()) return
    val ctrl = controller(scoped)
    if (ctrl.read().paused) return
    synchronized(workerLock) {
        if (workerRunning[key] == true) {
            // 正在运行的 worker 会读取最新状态；唤醒标记保证它在收尾时不会漏掉新事件。
            ctrl.stopRequested = false
            ctrl.pendingWake = true
            return
        }
        workerRunning[key] = true
    }
    ctrl.pendingWake = false
    Thread({
        var more = false
        var failed = false
        val workToken = IndexWorkNotifications.acquireWork(scoped)
        try {
            more = withWakeLock(scoped) {
                driveWorker(scoped, ctrl, SystemClock.elapsedRealtime() + EXECUTION_BUDGET_MS)
            }
        } catch (error: Throwable) {
            failed = true
            recordWorkerFailure(scoped, ctrl, error)
        } finally {
            synchronized(workerLock) { workerRunning.remove(key) }
            IndexWorkNotifications.releaseWork(workToken, scoped)
        }
        val pending = ctrl.pendingWake
        ctrl.pendingWake = false
        val state = ctrl.read()
        if (more || pending) {
            if (state.active && !state.paused && !ctrl.stopRequested) {
                scheduleContinueJob(scoped, ctrl, state.manualRun, 0L)
            }
        } else if (!failed && state.active && !state.paused && !ctrl.stopRequested) {
            schedulePowerWaitRetry(scoped, ctrl)
        }
    }, "hermes-offline-index-$key".take(48)).apply { isDaemon = true }.start()
}

private fun driveWorker(
    scoped: ScopedContext,
    ctrl: RootController,
    deadlineElapsedMs: Long,
): Boolean {
    val key = rootKey(scoped)
    var session: IndexSession? = null
    var needContinue = false
    var noProgressSteps = 0
    var requestBaseline = ctrl.read().requestGeneration
    try {
        while (true) {
            if (!scoped.filesRoot.exists()) break
            if (ctrl.stopRequested) break
            if (foregroundDepth.get() > 0) break
            if (SystemClock.elapsedRealtime() >= deadlineElapsedMs) {
                val latest = ctrl.read()
                if (latest.active && !latest.paused && conditionsAllowWork(latest, readDeviceConditions(scoped))) {
                    needContinue = true
                }
                break
            }
            val generation = ctrl.generation
            val snapshot = ctrl.read()
            if (ctrl.stopRequested || ctrl.generation != generation) break
            if (snapshot.paused || !snapshot.active) break
            val conditions = readDeviceConditions(scoped)
            if (!conditionsAllowWork(snapshot, conditions)) break

            val permissions = readPermissionStates(scoped)
            val modelAvailable = isEmbeddingModelAvailable(scoped)
            val sources = effectiveSources(snapshot).filter { sourceAccessible(it, permissions) }
            if (sources.isEmpty()) break

            val discovered = discoverSources(scoped, ctrl, sources, permissions, generation)
            if (ctrl.stopRequested || ctrl.generation != generation) break
            if (discovered) continue

            if (!modelAvailable) break
            val maxShards = snapshot.limitOverride ?: snapshot.batchSize
            var skippedByPause = false
            var stepError: Throwable? = null
            var requestBeforeStep = 0L
            val report = synchronized(ctrl.operationLock) {
                val latest = ctrl.read()
                val latestConditions = effectiveConditions(latest, readDeviceConditions(scoped))
                if (latest.paused ||
                    ctrl.stopRequested ||
                    ctrl.generation != generation ||
                    !latestConditions.charging ||
                    latestConditions.batteryLow ||
                    latestConditions.thermalStatus !in 0..1
                ) {
                    skippedByPause = true
                    emptyMap()
                } else {
                    requestBeforeStep = latest.requestGeneration
                    val active = session ?: indexSession(scoped).also {
                        session = it
                        registerSession(key, it)
                        it.setForeground(foregroundDepth.get() > 0)
                    }
                    applySessionControls(active, latest)
                    active.setForeground(foregroundDepth.get() > 0)
                    try {
                        active.step(
                            latestConditions.charging,
                            latestConditions.batteryLow,
                            latestConditions.thermalStatus,
                            maxShards,
                        )
                    } catch (error: Throwable) {
                        stepError = error
                        emptyMap()
                    }
                }
            }
            if (skippedByPause) break
            if (ctrl.stopRequested || ctrl.generation != generation) break
            val failure = stepError
            if (failure != null) {
                val source = sources.firstOrNull() ?: "image"
                val message = (failure.message ?: failure.javaClass.simpleName)
                    .take(200).ifBlank { "索引步骤失败" }
                val code = (failure as? PhoneActionException)?.code ?: "ERROR"
                val updated = ctrl.mutate { state ->
                    if (ctrl.generation == generation && !ctrl.stopRequested) {
                        recordFailure(state, source, message, code, true)
                        state.consecutiveErrors = (state.consecutiveErrors + 1).coerceAtMost(20)
                    }
                }
                if (ctrl.generation == generation && !ctrl.stopRequested) {
                    scheduleRetryJob(scoped, ctrl, backoffDelay(updated.consecutiveErrors))
                }
                break
            }
            val pauseReason = report["pauseReason"] as? String
            val done = report["done"] == true
            val embedded = (report["embedded"] as? Number)?.toInt() ?: 0
            val coverage = normalizeCoverage(report["coverage"])
            var completed = false
            ctrl.mutate { state ->
                if (ctrl.generation != generation || ctrl.stopRequested) return@mutate
                if (coverage.isNotEmpty()) updateCoverage(state, coverage, modelAvailable)
                if (embedded > 0 || done) state.consecutiveErrors = 0
                if (done && pauseReason == null) {
                    val hasNewerRequest = state.requestGeneration != requestBeforeStep ||
                        state.requestGeneration != requestBaseline
                    if (!hasNewerRequest) {
                        state.active = false
                        state.requestedSources = null
                        state.limitOverride = null
                        state.manualRun = false
                        completed = true
                    } else {
                        // 旧一轮扫描期间有新变更/同步：保留 active，完成后再从新快照扫描一次。
                        state.active = true
                        requestBaseline = state.requestGeneration
                    }
                }
            }
            if (embedded > 0 || done) cancelRetryJob(scoped)
            if (pauseReason != null) break
            if (done && completed) break
            if (done && !completed) continue
            if (embedded == 0) {
                noProgressSteps++
                if (noProgressSteps >= 2) {
                    val updated = ctrl.mutate { state ->
                        if (ctrl.generation == generation && !ctrl.stopRequested) {
                            state.consecutiveErrors = (state.consecutiveErrors + 1).coerceAtMost(20)
                        }
                    }
                    if (ctrl.generation == generation && !ctrl.stopRequested) {
                        scheduleRetryJob(scoped, ctrl, backoffDelay(updated.consecutiveErrors))
                    }
                    break
                }
            } else {
                noProgressSteps = 0
            }
        }
    } finally {
        val activeSession = session
        if (activeSession != null) {
            unregisterSession(key, activeSession)
            runCatching { activeSession.setForeground(false) }
            runCatching { activeSession.close() }
        }
    }
    return needContinue
}

private fun applySessionControls(session: IndexSession, state: IndexState) {
    val requested = state.requestedSources
    for (source in INDEXABLE_SOURCES) {
        val enabled = source in state.enabledSources &&
            (requested == null || source in requested)
        runCatching { session.setSourceEnabled(source, enabled) }
    }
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
    generation: Long,
): Boolean {
    var didWork = false
    for (source in sources) {
        if (!context.filesRoot.exists() || ctrl.stopRequested || ctrl.generation != generation) return false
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
                if (ctrl.generation == generation && !ctrl.stopRequested) {
                    state.totals["annotation"] = maxOf(count, state.indexed["annotation"] ?: 0L)
                }
            }
            if (ctrl.generation != generation || ctrl.stopRequested) return false
            didWork = true
            continue
        }
        if (source !in INDEXABLE_SOURCES) continue
        if (!sourceAccessible(source, permissions)) {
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
            if (ctrl.stopRequested || ctrl.generation != generation) return false
            val page = try {
                fetchDiscoveryPage(context, source, run.cursor, permissions)
            } catch (error: Throwable) {
                val code = (error as? PhoneActionException)?.code
                run.done = true
                if (code == "PERMISSION_DENIED") {
                    continue
                }
                val message = (error.message ?: error.javaClass.simpleName).take(200)
                ctrl.mutate { state ->
                    if (ctrl.generation == generation && !ctrl.stopRequested) {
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
                if (ctrl.generation == generation && !ctrl.stopRequested) {
                    val old = state.totals[source] ?: 0L
                    state.totals[source] = if (doneSnapshot) {
                        maxOf(countSnapshot, state.indexed[source] ?: 0L)
                    } else {
                        maxOf(old, countSnapshot)
                    }
                }
            }
            if (ctrl.generation != generation || ctrl.stopRequested) return false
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
    permissions: Map<String, String>,
): Pair<List<Map<String, Any?>>, String?> {
    if (source == "audio") {
        return fetchAudioDiscoveryPage(context, cursor, permissions)
    }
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
    val items = extractDiscoveryItems(result, source)
    val next = (result["next_cursor"] ?: result["nextCursor"]) as? String
    return items to next?.takeIf { it.isNotBlank() }
}

private fun extractDiscoveryItems(
    result: Map<String, Any?>,
    source: String,
): List<Map<String, Any?>> {
    val rawItems = when (source) {
        "calendar" -> result["items"] ?: result["events"]
        "notification" -> result["items"] ?: result["notifications"]
        "contact" -> result["items"] ?: result["contacts"]
        else -> result["items"]
    }
    return (rawItems as? List<*>)?.mapNotNull { raw ->
        val map = raw as? Map<*, *> ?: return@mapNotNull null
        val converted = LinkedHashMap<String, Any?>()
        for ((key, value) in map) {
            val name = key as? String ?: continue
            converted[name] = value
        }
        converted
    } ?: emptyList()
}

private data class AudioDiscoveryCursor(
    val videoCursor: String? = null,
    val videoDone: Boolean = false,
    val audioCursor: String? = null,
    val audioDone: Boolean = false,
)

private fun encodeAudioDiscoveryCursor(state: AudioDiscoveryCursor): String {
    val json = JSONObject().apply {
        put("v", 1)
        put("vc", state.videoCursor ?: JSONObject.NULL)
        put("vd", state.videoDone)
        put("ac", state.audioCursor ?: JSONObject.NULL)
        put("ad", state.audioDone)
    }
    val encoded = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(json.toString().toByteArray(Charsets.UTF_8))
    return "audio-discovery:$encoded"
}

private fun decodeAudioDiscoveryCursor(cursor: String?): AudioDiscoveryCursor {
    if (cursor == null) return AudioDiscoveryCursor()
    if (!cursor.startsWith("audio-discovery:")) return AudioDiscoveryCursor(videoDone = true, audioDone = true)
    return try {
        val bytes = Base64.getUrlDecoder().decode(cursor.removePrefix("audio-discovery:"))
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        if (root.optInt("v", 0) != 1) return AudioDiscoveryCursor(videoDone = true, audioDone = true)
        AudioDiscoveryCursor(
            videoCursor = root.nullableString("vc"),
            videoDone = root.optBoolean("vd", false),
            audioCursor = root.nullableString("ac"),
            audioDone = root.optBoolean("ad", false),
        )
    } catch (_: Throwable) {
        AudioDiscoveryCursor(videoDone = true, audioDone = true)
    }
}

/**
 * 音频来源发现：视频授权可贡献视频音轨，音频授权可贡献独立 MediaStore 音频；
 * 两者各自分页并在同一个游标中持久推进，任一权限缺失不会阻断另一来源。
 */
private fun fetchAudioDiscoveryPage(
    context: Context,
    cursor: String?,
    permissions: Map<String, String>,
): Pair<List<Map<String, Any?>>, String?> {
    val state = decodeAudioDiscoveryCursor(cursor)
    var videoCursor = state.videoCursor
    var videoDone = state.videoDone
    var audioCursor = state.audioCursor
    var audioDone = state.audioDone
    val videoAllowed = (permissions["videos"] ?: "denied") != "denied"
    val audioAllowed = (permissions["audio"] ?: "denied") != "denied"
    if (!videoAllowed) {
        videoDone = true
        videoCursor = null
    }
    if (!audioAllowed) {
        audioDone = true
        audioCursor = null
    }
    val items = ArrayList<Map<String, Any?>>()
    if (!videoDone) {
        val args = linkedMapOf<String, Any?>(
            "action" to "list",
            "types" to listOf("video"),
            "limit" to DISCOVERY_PAGE_LIMIT,
        )
        if (videoCursor != null) args["cursor"] = videoCursor
        try {
            val result = PhoneActions.call(context, "media", args)
            items += extractDiscoveryItems(result, "video")
            val next = (result["next_cursor"] ?: result["nextCursor"]) as? String
            if (next.isNullOrBlank()) {
                videoDone = true
                videoCursor = null
            } else {
                videoCursor = next
            }
        } catch (error: Throwable) {
            if (isDiscoveryPermissionError(error)) {
                videoDone = true
                videoCursor = null
            } else {
                throw error
            }
        }
    }
    if (!audioDone) {
        try {
            val page = MediaStoreAudioSourceAdapter(context).listPage(audioCursor, DISCOVERY_PAGE_LIMIT)
            items += page.items
            if (page.nextCursor.isNullOrBlank()) {
                audioDone = true
                audioCursor = null
            } else {
                audioCursor = page.nextCursor
            }
        } catch (error: Throwable) {
            if (isDiscoveryPermissionError(error)) {
                audioDone = true
                audioCursor = null
            } else {
                throw error
            }
        }
    }
    val next = if (videoDone && audioDone) {
        null
    } else {
        encodeAudioDiscoveryCursor(
            AudioDiscoveryCursor(
                videoCursor = videoCursor,
                videoDone = videoDone,
                audioCursor = audioCursor,
                audioDone = audioDone,
            ),
        )
    }
    return items to next
}

private fun buildStatus(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
    val state = ctrl.read()
    val permissions = readPermissionStates(scoped)
    val modelAvailable = isEmbeddingModelAvailable(scoped)
    val conditions = readDeviceConditions(scoped)
    val foreground = foregroundDepth.get() > 0
    val sources = effectiveSources(state)
    val hasEnabled = sources.isNotEmpty() || state.enabledSources.isNotEmpty()
    val pendingModel = !modelAvailable && state.active && hasEnabled
    val workingNow = state.active &&
        !state.paused &&
        isWorkerRunning(rootKey(scoped)) &&
        modelAvailable &&
        conditionsAllowWork(state, conditions) &&
        !foreground
    val allDenied = state.active && !state.paused && sources.isNotEmpty() && sources.all { source ->
        !sourceAccessible(source, permissions)
    }
    val topState = when {
        state.paused -> "paused"
        pendingModel -> "waiting_model"
        allDenied -> "permission_denied"
        workingNow -> "running"
        else -> "idle"
    }
    val policyWait = powerWaitReason(state, conditions)
    val waitReason: String? = when {
        !state.active || state.paused -> null
        topState == "running" -> null
        policyWait != null -> policyWait
        foreground -> "foreground"
        pendingModel || allDenied -> null
        else -> "queued"
    }
    val sourceRows = ArrayList<Map<String, Any?>>(ALL_SOURCES.size)
    var totalCompleted = 0L
    var totalCount = 0L
    var totalFailed = 0L
    for (id in ALL_SOURCES) {
        val permissionId = SOURCE_PERMISSION[id]
        val permission = if (permissionId == null) "granted" else permissions[permissionId] ?: "denied"
        val accessible = sourceAccessible(id, permissions)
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
            !accessible -> "permission_denied"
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
        "active" to state.active,
        "waitReason" to waitReason,
        "paused" to state.paused,
        "pending_model" to pendingModel,
        "completed" to totalCompleted,
        "total" to totalCount,
        "progress" to progress.coerceIn(0.0, 1.0),
        "failedCount" to totalFailed,
        "chargingOnly" to state.chargingOnly,
        "charging_only" to state.chargingOnly,
        "lowBatteryPause" to state.lowBatteryPause,
        "low_battery_pause" to state.lowBatteryPause,
        "thermalPause" to state.thermalPause,
        "thermal_pause" to state.thermalPause,
        "autoSync" to state.autoIncremental,
        "auto_sync" to state.autoIncremental,
        "auto_incremental" to state.autoIncremental,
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
                    ctrl.mutate { current ->
                        if (!current.paused) {
                            if (!current.active) current.manualRun = false
                            current.active = true
                            current.requestGeneration += 1
                            ctrl.stopRequested = false
                        }
                    }
                } else if (state.active) {
                    ctrl.mutate { current ->
                        if (!current.paused) {
                            current.requestGeneration += 1
                            ctrl.stopRequested = false
                        }
                    }
                }
                ctrl.markDiscoveryDirty(ALL_SOURCES)
                schedulePeriodic(scoped, ctrl)
                scheduleRunJob(scoped, ctrl)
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
            observers[key] = observer
        } catch (_: Throwable) {
            runCatching { scoped.contentResolver.unregisterContentObserver(observer) }
        }
    }
}

private fun applyJobConstraints(builder: JobInfo.Builder, state: IndexState, manual: Boolean) {
    // 手动任务不被系统 charge/batteryNotLow 约束卡住（真实机 USB 充电 21% 时系统仍可能
    // 残留 battery_low=true）；运行前由 IndexPowerPolicy 在 worker 内做真实策略检查。
    if (manual) return
    if (state.chargingOnly) builder.setRequiresCharging(true)
    if (state.lowBatteryPause) builder.setRequiresBatteryNotLow(true)
}

private fun schedulePeriodic(scoped: ScopedContext, ctrl: RootController) {
    if (!scoped.filesRoot.exists()) return
    val state = ctrl.read()
    if (state.paused) return
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(scoped, IndexJobsJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID_PERIODIC, component)
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
        applyJobConstraints(builder, state, manual = false)
        builder.setExtras(scopedExtras(scoped, ctrl.generation, autoCompensation = true))
        scheduler.schedule(builder.build())
    }
}

private fun scheduleRunJob(
    scoped: ScopedContext,
    ctrl: RootController,
    forceManual: Boolean? = null,
    latencyMs: Long = 0L,
) {
    if (!scoped.filesRoot.exists()) return
    val state = ctrl.read()
    if (state.paused) return
    if (workerActiveFor(scoped)) {
        // 同一来源事件在 worker 运行期间到达时，不重排正在执行的 Job（避免系统 onStopJob
        // 中断当前 worker），只唤醒它在收尾时继续处理新一轮变更。
        ctrl.pendingWake = true
        return
    }
    val manual = forceManual ?: state.manualRun
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(scoped, IndexJobsJobService::class.java)
        val jobId = if (manual) JOB_ID_MANUAL else JOB_ID_AUTO
        val builder = JobInfo.Builder(jobId, component)
            .setMinimumLatency(latencyMs.coerceAtLeast(0L))
            .setPersisted(true)
            .setBackoffCriteria(15_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        applyJobConstraints(builder, state, manual)
        builder.setExtras(scopedExtras(scoped, ctrl.generation, autoCompensation = false))
        scheduler.schedule(builder.build())
        scheduler.cancel(if (manual) JOB_ID_AUTO else JOB_ID_MANUAL)
    }
}

private fun scheduleRetryJob(scoped: ScopedContext, ctrl: RootController, delayMs: Long) {
    scheduleContinueJob(scoped, ctrl, ctrl.read().manualRun, delayMs.coerceAtLeast(15_000L))
}

private fun scheduleContinueJob(
    scoped: ScopedContext,
    ctrl: RootController,
    manual: Boolean,
    delayMs: Long,
) {
    if (!scoped.filesRoot.exists()) return
    val state = ctrl.read()
    if (state.paused) return
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(scoped, IndexJobsJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID_CONTINUE, component)
            .setMinimumLatency(delayMs.coerceAtLeast(0L))
            .setPersisted(true)
            .setBackoffCriteria(15_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        applyJobConstraints(builder, state, manual)
        builder.setExtras(scopedExtras(scoped, ctrl.generation, autoCompensation = false))
        scheduler.schedule(builder.build())
    }
}

private fun cancelRetryJob(scoped: ScopedContext) {
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        scheduler.cancel(JOB_ID_CONTINUE)
        scheduler.cancel(JOB_ID_RETRY)
    }
}

private fun cancelJobs(scoped: ScopedContext) {
    runCatching {
        val scheduler = scoped.getSystemService(JobScheduler::class.java) ?: return
        scheduler.cancel(JOB_ID_AUTO)
        scheduler.cancel(JOB_ID_MANUAL)
        scheduler.cancel(JOB_ID_RETRY)
        scheduler.cancel(JOB_ID_CONTINUE)
        scheduler.cancel(JOB_ID_PERIODIC)
    }
}

private fun startUserWork(scoped: ScopedContext, ctrl: RootController) {
    if (!scoped.filesRoot.exists()) return
    val started = try {
        IndexJobsService.start(scoped)
        true
    } catch (_: Throwable) {
        false
    }
    if (!started) {
        ensureWorker(scoped)
        scheduleRunJob(scoped, ctrl, forceManual = true)
    }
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
     * 后台路径只调度 JobScheduler，不重复拉起前台服务。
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
            ctrl.mutate { current ->
                if (!current.paused) {
                    if (!current.active) current.manualRun = false
                    current.active = true
                    current.requestGeneration += 1
                    ctrl.stopRequested = false
                }
            }
        }
        ctrl.markDiscoveryDirty(ALL_SOURCES)
        schedulePeriodic(scoped, ctrl)
        scheduleRunJob(scoped, ctrl)
    }

    fun initialize(context: Context) {
        val scoped = wrapContext(context)
        val ctrl = controller(scoped)
        ensureObserver(scoped)
        schedulePeriodic(scoped, ctrl)
        val state = ctrl.read()
        if (state.active && !state.paused) {
            scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
        }
    }

    fun call(context: Context, method: String, args: Map<String, Any?>): Map<String, Any?> {
        val scoped = wrapContext(context)
        val ctrl = controller(scoped)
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
            "index.sync" -> {
                ensureObserver(scoped)
                sync(scoped, ctrl, args)
            }
            "index.pause" -> pause(scoped, ctrl)
            "index.resume" -> {
                ensureObserver(scoped)
                resume(scoped, ctrl)
            }
            "index.configure" -> {
                ensureObserver(scoped)
                configure(scoped, ctrl, args)
            }
            "index.failures" -> failuresMap(ctrl.read())
            "index.clear" -> clear(scoped, ctrl)
            "index.rebuild" -> {
                ensureObserver(scoped)
                rebuild(scoped, ctrl, args)
            }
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
                resumeActiveRoots()
            }
        }
    }

    internal fun onJobStart(
        scoped: ScopedContext,
        jobGeneration: Long = -1L,
        autoCompensation: Boolean = false,
    ) {
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        ctrl.read()
        if (jobGeneration >= 0L && jobGeneration != ctrl.generation) return
        val key = rootKey(scoped)
        synchronized(workerLock) {
            if (workerRunning[key] == true) {
                ctrl.stopRequested = false
                ctrl.pendingWake = true
                return
            }
            workerRunning[key] = true
        }
        ctrl.pendingWake = false
        var more = false
        var failed = false
        var workToken: Any? = null
        try {
            ctrl.stopRequested = false
            val initial = ctrl.read()
            if (initial.paused) return
            if (!initial.active) {
                if (!(autoCompensation && initial.autoIncremental)) return
                ctrl.mutate { state ->
                    if (!state.paused) {
                        state.active = true
                        state.manualRun = false
                        state.requestGeneration += 1
                    }
                }
                ctrl.markDiscoveryDirty(ALL_SOURCES)
            }
            workToken = IndexWorkNotifications.acquireWork(scoped)
            more = withWakeLock(scoped) {
                driveWorker(scoped, ctrl, SystemClock.elapsedRealtime() + EXECUTION_BUDGET_MS)
            }
        } catch (error: Throwable) {
            failed = true
            recordWorkerFailure(scoped, ctrl, error)
        } finally {
            synchronized(workerLock) { workerRunning.remove(key) }
            IndexWorkNotifications.releaseWork(workToken, scoped)
            val pending = ctrl.pendingWake
            ctrl.pendingWake = false
            val state = ctrl.read()
            if (more || pending) {
                if (state.active && !state.paused && !ctrl.stopRequested) {
                    scheduleContinueJob(scoped, ctrl, state.manualRun, 0L)
                }
            } else if (!failed && state.active && !state.paused && !ctrl.stopRequested) {
                schedulePowerWaitRetry(scoped, ctrl)
            }
        }
    }

    internal fun onJobError(scoped: ScopedContext, error: Throwable) {
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        recordWorkerFailure(scoped, ctrl, error)
    }

    internal fun onJobStopped(scoped: ScopedContext) {
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        if (!ctrl.pendingWake) ctrl.stopRequested = true
    }

    internal fun onServiceTimeout(scoped: ScopedContext) {
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        ctrl.stopRequested = true
        IndexWorkNotifications.cancelAll(scoped)
        val state = ctrl.read()
        if (state.active && !state.paused) {
            scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
        }
    }

    internal fun isPaused(scoped: ScopedContext): Boolean =
        scoped.filesRoot.exists() && controller(scoped).read().paused

    internal fun notificationSnapshot(scoped: ScopedContext): IndexNotificationSnapshot {
        if (!scoped.filesRoot.exists()) {
            return IndexNotificationSnapshot(active = false, paused = false, indexed = 0L, total = 0L)
        }
        val state = controller(scoped).read()
        var total = 0L
        var indexed = 0L
        for (source in ALL_SOURCES) {
            val sourceIndexed = maxOf(state.indexed[source] ?: 0L, state.coverage[source]?.indexed ?: 0L)
            val sourceTotal = maxOf(state.totals[source] ?: 0L, sourceIndexed)
            total += sourceTotal
            indexed += sourceIndexed.coerceAtMost(sourceTotal)
        }
        return IndexNotificationSnapshot(
            active = state.active,
            paused = state.paused,
            indexed = indexed.coerceAtLeast(0L),
            total = total.coerceAtLeast(0L),
        )
    }

    internal fun onSystemWake(context: Context) {
        val scoped = wrapContext(context)
        if (!scoped.filesRoot.exists()) return
        val ctrl = controller(scoped)
        val state = ctrl.read()
        if (state.paused || !state.active) return
        scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
    }

    private fun resumeActiveRoots() {
        val entries = synchronized(controllersLock) { controllers.values.toList() }
        for (ctrl in entries) {
            val scoped = ctrl.scoped ?: continue
            if (!scoped.filesRoot.exists()) continue
            val state = ctrl.read()
            if (state.active && !state.paused) {
                scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
            }
        }
    }

    private fun sync(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val sources = args["sources"]?.let { parseSourceList(it, "sources") }
        val limit = args["limit"]?.let { parsePositiveInt(it, "limit", 200) }
        val state = ctrl.mutate { current ->
            current.active = true
            current.requestedSources = sources
            current.limitOverride = limit
            current.manualRun = true
            current.consecutiveErrors = 0
            current.requestGeneration += 1
        }
        ctrl.stopRequested = false
        ctrl.markDiscoveryDirty(sources ?: ALL_SOURCES)
        schedulePeriodic(scoped, ctrl)
        cancelRetryJob(scoped)
        if (!state.paused) startUserWork(scoped, ctrl)
        return buildStatus(scoped, ctrl)
    }

    private fun pause(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        ctrl.mutate { state -> state.paused = true }
        ctrl.stopRequested = true
        cancelJobs(scoped)
        signalSessionsForegroundAsync(true)
        IndexWorkNotifications.cancelAll(scoped)
        return buildStatus(scoped, ctrl)
    }

    internal fun pauseFromNotification(context: Context) {
        val scoped = wrapContext(context)
        runCatching { call(scoped, "index.pause", emptyMap()) }
    }

    private fun resume(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        val state = ctrl.mutate { current -> current.paused = false }
        ctrl.stopRequested = false
        signalSessionsForegroundAsync(foregroundDepth.get() > 0)
        schedulePeriodic(scoped, ctrl)
        if (state.active) scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
        return buildStatus(scoped, ctrl)
    }

    private fun configure(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        fun raw(vararg keys: String): Any? {
            for (key in keys) {
                if (args.containsKey(key)) return args[key]
            }
            return null
        }
        val enabledRaw = raw("enabled_sources", "enabledSources")
        val autoRaw = raw("auto_incremental", "autoIncremental", "autoSync", "auto_sync")
        val chargingRaw = raw("charging_only", "chargingOnly")
        val lowBatteryRaw = raw("low_battery_pause", "lowBatteryPause")
        val thermalRaw = raw("thermal_pause", "thermalPause")
        val batchRaw = raw("batch_size", "batchSize")
        val enabled = enabledRaw?.let { parseSourceList(it, "enabled_sources") }
        val auto = autoRaw?.let { parseBoolean(it, "auto_sync") }
        val chargingOnly = chargingRaw?.let { parseBoolean(it, "charging_only") }
        val lowBatteryPause = lowBatteryRaw?.let { parseBoolean(it, "low_battery_pause") }
        val thermalPause = thermalRaw?.let { parseBoolean(it, "thermal_pause") }
        val batch = if (batchRaw == null) null else parsePositiveInt(batchRaw, "batch_size", 200)
        ctrl.mutate { state ->
            if (enabled != null) {
                state.enabledSources.clear()
                state.enabledSources.addAll(enabled)
            }
            if (auto != null) state.autoIncremental = auto
            if (chargingOnly != null) state.chargingOnly = chargingOnly
            if (lowBatteryPause != null) state.lowBatteryPause = lowBatteryPause
            if (thermalPause != null) state.thermalPause = thermalPause
            if (batch != null) state.batchSize = batch
        }
        if (enabled != null) ctrl.markDiscoveryDirty(enabled)
        schedulePeriodic(scoped, ctrl)
        val state = ctrl.read()
        if (state.active && !state.paused) {
            scheduleRunJob(scoped, ctrl, forceManual = state.manualRun)
        }
        return buildStatus(scoped, ctrl)
    }

    private fun rebuild(
        scoped: ScopedContext,
        ctrl: RootController,
        args: Map<String, Any?>,
    ): Map<String, Any?> {
        val requested = args["sources"]?.let { parseSourceList(it, "sources") }
        val selected = requested?.takeIf { it.isNotEmpty() } ?: ALL_SOURCES
        ctrl.mutate { state ->
            ctrl.generation += 1
            ctrl.stopRequested = true
            ctrl.pendingWake = false
            state.clearGeneration = ctrl.generation
            state.paused = false
            state.active = true
            state.manualRun = true
            state.consecutiveErrors = 0
            state.requestGeneration += 1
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
        cancelJobs(scoped)
        schedulePeriodic(scoped, ctrl)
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
        scheduleRunJob(scoped, ctrl, forceManual = true)
        return buildStatus(scoped, ctrl)
    }

    private fun clear(scoped: ScopedContext, ctrl: RootController): Map<String, Any?> {
        ctrl.mutate { state ->
            ctrl.generation += 1
            ctrl.stopRequested = true
            ctrl.pendingWake = false
            state.clearGeneration = ctrl.generation
            state.requestGeneration += 1
            state.paused = false
            state.active = false
            state.manualRun = false
            state.consecutiveErrors = 0
            state.requestedSources = null
            state.limitOverride = null
            state.totals.clear()
            state.indexed.clear()
            state.failedCounts.clear()
            state.coverage.clear()
            state.failures.clear()
        }
        ctrl.clearDiscovery()
        cancelJobs(scoped)
        IndexWorkNotifications.cancelAll(scoped)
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
