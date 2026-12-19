package io.github.djasdh.hermes_go.offline.management

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import io.github.djasdh.hermes_go.offline.actions.OfflineRuntimes
import io.github.djasdh.hermes_go.offline.indexing.IndexJobs
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用进程内唯一的模型任务协调器。
 *
 * 负责 Flutter `models.*` 状态机、持久化后台下载、导入、真实模型加载测试、卸载与删除。
 * 下载文件工作交给 AC 组的 [ModelDownloader]（断点、Range/If-Range 与校验），模型生命周期
 * 删除/替换通过 C 组 [OfflineRuntimes.exclusive] 与前台动作互斥；安装成功后通知索引刷新。
 *
 * 注意：[OfflineRuntimes.exclusive] 会阻止新的模型租用，绝不在持锁期间执行网络下载或递归租用。
 * 模型文件与同目录 XNNPACK 缓存只由本类在短临界区内清理，不递归删除共享模型目录。
 */
internal class ModelTaskCoordinator private constructor(
    private val context: Context,
) {
    companion object {
        private const val TASK_DOWNLOADING = "downloading"
        private const val TASK_PAUSED = "paused"
        private const val TASK_ERROR = "error"

        private val instances = HashMap<String, ModelTaskCoordinator>()

        fun get(context: Context): ModelTaskCoordinator {
            val app = context.applicationContext ?: context
            val key = app.filesDir.absolutePath + "\u0000" + app.cacheDir.absolutePath
            return synchronized(instances) {
                instances.getOrPut(key) { ModelTaskCoordinator(app) }
            }
        }

        private fun now(): Long = System.currentTimeMillis()
    }

    private val repository: ModelRepository = ModelRepository.forApp(context.filesDir)
    private val stateFile = File(File(context.filesDir, "offline"), "model-tasks.json")
    private val policy = ModelTransferPolicy(repository, stateFile)
    private val lock = Any()

    private val tasks = LinkedHashMap<String, TaskState>()
    private val verified = LinkedHashMap<String, StoredVerified>()
    private val workers = HashMap<String, WorkerHandle>()

    @Volatile
    private var recovered = false

    private class TaskState(
        var status: String,
        var downloadedBytes: Long,
        var speedBytesPerSecond: Long,
        var url: String?,
        var error: String?,
        var updatedAt: Long,
    )

    private class WorkerHandle(
        val id: String,
        val baseDescriptor: ModelDescriptor,
        val url: String?,
    ) {
        val stop = AtomicBoolean(false)
        val cancel = AtomicBoolean(false)

        @Volatile
        var restartRequested: Boolean = false

        @Volatile
        var thread: Thread? = null
    }

    private data class TaskSnapshot(
        val status: String,
        val downloadedBytes: Long,
        val speedBytesPerSecond: Long,
        val error: String?,
    )

    init {
        val stored = policy.loadState()
        for ((id, task) in stored.tasks) {
            tasks[id] = TaskState(
                status = task.status,
                downloadedBytes = task.downloadedBytes.coerceAtLeast(0L),
                speedBytesPerSecond = 0L,
                url = task.url,
                error = task.error,
                updatedAt = task.updatedAt,
            )
        }
        verified.putAll(stored.verified)
    }

    // ── Flutter `models.*` 方法面 ─────────────────────────────────────────────

    fun call(method: String, args: Map<String, Any?>): Map<String, Any?> {
        ensureRecovered()
        return when (method) {
            "models.list" -> modelsList()
            "models.info" -> modelInfo(requiredId(args))
            "models.download" -> startDownload(requiredId(args), validateCustomUrl(args["url"]))
            "models.pause" -> pause(requiredId(args))
            "models.resume" -> resume(requiredId(args))
            "models.cancel" -> cancel(requiredId(args))
            "models.import" -> {
                val id = requiredId(args)
                val raw = args["uri"]
                val uri = when (raw) {
                    is Uri -> raw
                    is String -> {
                        if (raw.isBlank()) fail(ModelManagementErrorCode.INVALID_ARGUMENT, "uri 不能为空")
                        Uri.parse(raw)
                    }
                    else -> fail(ModelManagementErrorCode.INVALID_ARGUMENT, "models.import 需要 uri")
                }
                importUri(id, uri)
            }
            "models.verify" -> verifyModel(requiredId(args))
            "models.test" -> testModel(requiredId(args))
            "models.unload" -> unloadModel(requiredId(args))
            "models.delete" -> deleteModel(requiredId(args))
            else -> fail(ModelManagementErrorCode.INVALID_ARGUMENT, "未知模型方法：$method")
        }
    }

    fun importUri(id: String, uri: Uri): Map<String, Any?> {
        ensureRecovered()
        val descriptor = ModelCatalog.get(id)
        preflightImport(descriptor)
        val cacheDir = repository.cacheDir
        ensureDirectory(cacheDir)
        val safeId = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val temp = try {
            File.createTempFile("import-$safeId-", ".part", cacheDir)
        } catch (error: IOException) {
            fail(ModelManagementErrorCode.IO_ERROR, "无法创建导入临时文件", error)
        }
        var imported: InstalledModel? = null
        try {
            val input = try {
                context.contentResolver.openInputStream(uri)
            } catch (error: SecurityException) {
                fail(ModelManagementErrorCode.IO_ERROR, "无权读取导入文件：${error.message}", error)
            } catch (error: IOException) {
                fail(ModelManagementErrorCode.IO_ERROR, "无法打开导入文件：${error.message}", error)
            } ?: fail(ModelManagementErrorCode.IO_ERROR, "无法打开导入文件")
            input.use { source ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = try {
                            source.read(buffer)
                        } catch (error: IOException) {
                            fail(ModelManagementErrorCode.IO_ERROR, "读取导入文件失败：${error.message}", error)
                        }
                        if (read < 0) break
                        if (read == 0) continue
                        total += read
                        if (total > descriptor.sizeBytes) {
                            fail(
                                ModelManagementErrorCode.SIZE_MISMATCH,
                                "导入文件大小超过模型声明大小 ${descriptor.sizeBytes} 字节",
                            )
                        }
                        try {
                            output.write(buffer, 0, read)
                        } catch (error: IOException) {
                            fail(ModelManagementErrorCode.IO_ERROR, "写入导入临时文件失败：${error.message}", error)
                        }
                    }
                    output.flush()
                    try {
                        output.fd.sync()
                    } catch (_: Throwable) {
                    }
                }
            }
            val actualSize = try {
                temp.length()
            } catch (error: SecurityException) {
                fail(ModelManagementErrorCode.IO_ERROR, "无权读取导入临时文件", error)
            }
            if (actualSize != descriptor.sizeBytes) {
                fail(
                    ModelManagementErrorCode.SIZE_MISMATCH,
                    "导入文件大小不符：期望 ${descriptor.sizeBytes}，实际 $actualSize",
                )
            }
            // 先停止同 id 的下载任务，再在 exclusive 内执行原子替换，避免正在使用的引擎或并发租约读半文件。
            stopActiveTaskBeforeExclusive(id)
            imported = try {
                OfflineRuntimes.exclusive(id) {
                    val result = repository.importVerified(descriptor, temp)
                    cleanModelCaches(result.file)
                    result
                }
            } catch (error: ModelManagementException) {
                throw error
            } catch (error: Exception) {
                fail(
                    ModelManagementErrorCode.IO_ERROR,
                    "导入模型失败：${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
        } finally {
            try {
                temp.delete()
            } catch (_: Throwable) {
            }
        }

        val model = imported ?: fail(ModelManagementErrorCode.IO_ERROR, "导入模型未返回结果")
        try {
            policy.cleanupCancelledFiles(descriptor)
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            tasks.remove(id)
            verified[id] = verifiedRecord(model)
            persistLocked()
        }
        notifyIndexChanged()
        updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    fun recover() {
        recoverInternal()
        if (hasActiveWork()) ModelTransferService.start(context)
    }

    internal fun onServiceStarted() {
        recoverInternal()
    }

    /** 通知停止或前台服务超时：请求所有活动下载暂停并原子保存断点，不阻塞、不重新拉起服务。 */
    fun pauseForServiceStop(reason: ModelServiceStopReason) {
        synchronized(lock) {
            if (tasks.values.none { it.status == TASK_DOWNLOADING }) return
            val records = tasks.map { (id, task) ->
                ModelTaskRecord(
                    id = id,
                    status = task.status,
                    downloadedBytes = task.downloadedBytes.coerceAtLeast(0L),
                    url = task.url,
                    error = task.error,
                    updatedAt = task.updatedAt,
                )
            }
            val paused = policy.pauseActiveTasks(reason, records)
            val pausedById = paused.associateBy { it.id }
            for ((id, task) in tasks) {
                val record = pausedById[id] ?: continue
                if (task.status == TASK_DOWNLOADING && record.status == TASK_PAUSED) {
                    task.status = TASK_PAUSED
                    task.speedBytesPerSecond = 0L
                    task.updatedAt = record.updatedAt
                }
            }
            for ((id, handle) in workers) {
                if (tasks[id]?.status == TASK_PAUSED) {
                    handle.stop.set(true)
                    handle.restartRequested = false
                }
            }
        }
    }

    internal fun hasActiveWork(): Boolean = synchronized(lock) {
        tasks.values.any { it.status == TASK_DOWNLOADING }
    }

    // ── 各操作实现 ───────────────────────────────────────────────────────────

    private fun ensureRecovered() {
        if (!recovered) recover()
    }

    private fun recoverInternal() {
        val descriptors = ModelCatalog.all.associateBy { it.id }
        val ids = synchronized(lock) {
            recovered = true
            tasks.keys.toList()
        }
        for (id in ids) {
            val descriptor = descriptors[id]
            if (descriptor == null) {
                synchronized(lock) {
                    tasks.remove(id)
                    persistLocked()
                }
                continue
            }
            val installed = cachedInstalled(descriptor)
            synchronized(lock) {
                val task = tasks[id] ?: continue
                if (installed != null) {
                    tasks.remove(id)
                    persistLocked()
                    return@synchronized
                }
                when (task.status) {
                    TASK_DOWNLOADING -> {
                        val handle = workers[id]
                        val active = handle != null &&
                            handle.thread?.isAlive == true &&
                            !handle.cancel.get() &&
                            !handle.stop.get()
                        if (!active) {
                            try {
                                preflightDownload(descriptor, task.downloadedBytes)
                            } catch (error: ModelManagementException) {
                                task.status = TASK_ERROR
                                task.speedBytesPerSecond = 0L
                                task.error = error.message
                                task.updatedAt = now()
                                persistLocked()
                                return@synchronized
                            }
                            task.speedBytesPerSecond = 0L
                            task.updatedAt = now()
                            workers.remove(id)
                            launchWorkerLocked(descriptor, task.url)
                            persistLocked()
                        }
                    }
                    TASK_PAUSED, TASK_ERROR -> {
                        if (task.speedBytesPerSecond != 0L) {
                            task.speedBytesPerSecond = 0L
                            persistLocked()
                        }
                    }
                    else -> {
                        if (task.speedBytesPerSecond != 0L) {
                            task.speedBytesPerSecond = 0L
                            persistLocked()
                        }
                    }
                }
            }
        }
    }

    private fun modelsList(): Map<String, Any?> {
        val items = ModelCatalog.all.map { descriptor -> buildRow(descriptor, forceVerify = false) }
        return mapOf("items" to items)
    }

    private fun modelInfo(id: String): Map<String, Any?> =
        singleRowResult(snapshotRow(id))

    private fun startDownload(id: String, customUrl: String?): Map<String, Any?> {
        val base = ModelCatalog.get(id)
        val installed = resolveInstalled(base, forceVerify = false)
        var changedState = false
        synchronized(lock) {
            if (installed != null) {
                if (tasks.remove(id) != null) {
                    persistLocked()
                }
                changedState = true
            } else {
                val current = tasks[id]
                val existing = workers[id]
                val active = existing != null && existing.thread?.isAlive == true
                val healthyRunning = active &&
                    !existing!!.stop.get() &&
                    !existing.cancel.get() &&
                    !existing.restartRequested &&
                    current?.status == TASK_DOWNLOADING
                val effectiveUrl = customUrl ?: current?.url
                if (!(healthyRunning && effectiveUrl == current?.url)) {
                    val task = current ?: TaskState(
                        status = TASK_DOWNLOADING,
                        downloadedBytes = 0L,
                        speedBytesPerSecond = 0L,
                        url = effectiveUrl,
                        error = null,
                        updatedAt = now(),
                    ).also { tasks[id] = it }
                    task.url = effectiveUrl
                    try {
                        preflightDownload(base, partialBytesHint(base, task.downloadedBytes))
                    } catch (error: ModelManagementException) {
                        task.status = TASK_ERROR
                        task.speedBytesPerSecond = 0L
                        task.error = error.message
                        task.updatedAt = now()
                        persistLocked()
                        throw error
                    }
                    task.status = TASK_DOWNLOADING
                    task.speedBytesPerSecond = 0L
                    task.error = null
                    task.updatedAt = now()
                    persistLocked()
                    if (active) {
                        existing!!.restartRequested = true
                        existing.stop.set(true)
                    } else {
                        workers.remove(id)
                        launchWorkerLocked(base, effectiveUrl)
                    }
                    changedState = true
                }
            }
        }
        if (changedState) updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    private fun pause(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        val cached = cachedInstalled(descriptor)
        synchronized(lock) {
            if (cached != null) {
                tasks.remove(id)
                persistLocked()
            } else {
                val task = tasks[id]
                if (task != null) {
                    task.status = TASK_PAUSED
                    task.speedBytesPerSecond = 0L
                    task.error = null
                    task.updatedAt = now()
                    persistLocked()
                    workers[id]?.let { handle ->
                        handle.stop.set(true)
                        handle.restartRequested = false
                    }
                }
            }
        }
        updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    private fun resume(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        val cached = cachedInstalled(descriptor)
        synchronized(lock) {
            if (cached != null) {
                tasks.remove(id)
                persistLocked()
            } else {
                val task = tasks[id] ?: TaskState(
                    status = TASK_PAUSED,
                    downloadedBytes = 0L,
                    speedBytesPerSecond = 0L,
                    url = null,
                    error = null,
                    updatedAt = now(),
                ).also { tasks[id] = it }
                val existing = workers[id]
                val active = existing != null &&
                    existing.thread?.isAlive == true &&
                    !existing.stop.get() &&
                    !existing.cancel.get() &&
                    !existing.restartRequested &&
                    task.status == TASK_DOWNLOADING
                if (!active) {
                    try {
                        preflightDownload(descriptor, partialBytesHint(descriptor, task.downloadedBytes))
                    } catch (error: ModelManagementException) {
                        task.status = TASK_ERROR
                        task.speedBytesPerSecond = 0L
                        task.error = error.message
                        task.updatedAt = now()
                        persistLocked()
                        throw error
                    }
                    task.status = TASK_DOWNLOADING
                    task.speedBytesPerSecond = 0L
                    task.error = null
                    task.updatedAt = now()
                    persistLocked()
                    if (existing != null && existing.thread?.isAlive == true) {
                        existing.restartRequested = true
                        existing.stop.set(true)
                    } else {
                        workers.remove(id)
                        launchWorkerLocked(descriptor, task.url)
                    }
                }
            }
        }
        updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    private fun cancel(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        val cached = cachedInstalled(descriptor)
        var installedPresent = cached != null
        var workerAlive = false
        synchronized(lock) {
            val handle = workers[id]
            if (handle != null) {
                handle.cancel.set(true)
                handle.stop.set(true)
                handle.restartRequested = false
                workerAlive = handle.thread?.isAlive == true
                if (!workerAlive) workers.remove(id)
            }
            tasks.remove(id)
            if (!installedPresent) {
                verified.remove(id)
            }
            persistLocked()
        }
        if (!installedPresent) {
            if (!workerAlive) {
                cleanupCancelledFiles(descriptor)
            } else {
                try {
                    policy.cleanupCancelledFiles(descriptor)
                } catch (_: Throwable) {
                }
            }
        }
        updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    private fun verifyModel(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        val installed = resolveInstalled(descriptor, forceVerify = true)
        if (installed != null) {
            synchronized(lock) {
                tasks.remove(id)
                persistLocked()
            }
        }
        return singleRowResult(snapshotRow(id))
    }

    private fun unloadModel(id: String): Map<String, Any?> {
        ModelCatalog.get(id)
        try {
            OfflineRuntimes.unload(id)
        } catch (error: Exception) {
            fail(
                ModelManagementErrorCode.IO_ERROR,
                "卸载模型失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        return singleRowResult(snapshotRow(id))
    }

    private fun testModel(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        val installed = resolveInstalled(descriptor, forceVerify = false)
            ?: fail(ModelManagementErrorCode.NOT_FOUND, "模型未安装：$id")

        val started = System.nanoTime()
        try {
            when (id) {
                "embedding" -> {
                    val lease = OfflineRuntimes.acquireEmbedding(installed.file.absolutePath)
                    try {
                        lease.value.embedText("Hermes 离线模型加载测试")
                    } finally {
                        try {
                            lease.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
                "vision" -> {
                    val imageBytes = syntheticPng()
                    val options = MemeRecognitionOptions(
                        language = "zh-CN",
                        extractText = true,
                        describeImage = false,
                        analyzeEmotion = false,
                        analyzeMeaning = false,
                        generateTags = false,
                    )
                    val lease = OfflineRuntimes.acquireVision(
                        installed.file.absolutePath,
                        null,
                        null,
                    )
                    try {
                        lease.value.recognize(
                            ImageInput(data = imageBytes, mimeType = "image/png", rotationDegrees = 0),
                            options,
                        )
                    } finally {
                        try {
                            lease.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
                else -> fail(ModelManagementErrorCode.INVALID_ARGUMENT, "不支持的模型测试：$id")
            }
        } catch (error: ModelManagementException) {
            throw error
        } catch (error: Exception) {
            fail(
                ModelManagementErrorCode.IO_ERROR,
                "模型测试失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val throughput = if (elapsedMs > 0L) 1_000.0 / elapsedMs.toDouble() else 0.0
        return mapOf(
            "id" to id,
            "ok" to true,
            "elapsedMs" to elapsedMs,
            "throughputPerSecond" to throughput,
            "backend" to "cpu",
        )
    }

    /** 内存生成 32x32 像素合成 PNG，实际走视觉模型推理而不依赖外部文件。 */
    private fun syntheticPng(): ByteArray {
        val width = 32
        val height = 32
        val bitmap = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } catch (error: Throwable) {
            fail(ModelManagementErrorCode.IO_ERROR, "无法创建合成测试图片", error)
        }
        try {
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val block = ((x / 8) + (y / 8)) % 2 == 0
                    pixels[y * width + x] = if (block) 0xFF3366CC.toInt() else 0xFFF2F2F2.toInt()
                }
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                fail(ModelManagementErrorCode.IO_ERROR, "合成测试图片编码失败")
            }
            return output.toByteArray()
        } finally {
            try {
                bitmap.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun deleteModel(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        stopActiveTaskBeforeExclusive(id)
        try {
            OfflineRuntimes.exclusive(id) {
                val target = repository.modelFile(descriptor)
                if (target.exists()) {
                    if (!target.isFile) {
                        fail(ModelManagementErrorCode.IO_ERROR, "模型路径不是普通文件：${target.path}")
                    }
                    if (!target.delete()) {
                        fail(ModelManagementErrorCode.IO_ERROR, "无法删除模型文件：${target.path}")
                    }
                }
                cleanModelCaches(target)
            }
        } catch (error: ModelManagementException) {
            throw error
        } catch (error: Exception) {
            fail(
                ModelManagementErrorCode.IO_ERROR,
                "删除模型失败：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        try {
            policy.cleanupCancelledFiles(descriptor)
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            tasks.remove(id)
            verified.remove(id)
            persistLocked()
        }
        notifyIndexChanged()
        updateServiceState()
        return singleRowResult(snapshotRow(id))
    }

    // ── 下载工作线程 ─────────────────────────────────────────────────────────

    private fun launchWorkerLocked(base: ModelDescriptor, url: String?) {
        val id = base.id
        val current = workers[id]
        if (current != null && current.thread?.isAlive == true) {
            current.restartRequested = true
            return
        }
        workers.remove(id)
        val handle = WorkerHandle(id, base, url)
        val thread = Thread({ runWorker(handle) }, "model-transfer-$id")
        handle.thread = thread
        workers[id] = handle
        thread.start()
    }

    private fun runWorker(handle: WorkerHandle) {
        val id = handle.id
        val downloadDescriptor = descriptorWithUrl(handle.baseDescriptor, handle.url)
        val stop = handle.stop
        val cancel = handle.cancel
        val startedAt = SystemClock.elapsedRealtime()
        var lastSampleAt = startedAt
        var lastSampleBytes = synchronized(lock) { tasks[id]?.downloadedBytes ?: 0L }
        var lastPersistAt = 0L
        var lastPersistBytes = -1L
        val shouldStop = {
            stop.get() || cancel.get() || Thread.currentThread().isInterrupted
        }

        try {
            val model = ModelDownloader(repository).download(
                downloadDescriptor,
                onProgress = { downloaded, total ->
                    val nowMono = SystemClock.elapsedRealtime()
                    var persist = false
                    synchronized(lock) {
                        val task = tasks[id]
                        if (task != null &&
                            task.status == TASK_DOWNLOADING &&
                            workers[id] === handle
                        ) {
                            val bound = when {
                                downloadDescriptor.sizeBytes > 0L -> downloadDescriptor.sizeBytes
                                total > 0L -> total
                                else -> Long.MAX_VALUE
                            }
                            val clamped = if (bound == Long.MAX_VALUE) {
                                downloaded.coerceAtLeast(0L)
                            } else {
                                downloaded.coerceIn(0L, bound)
                            }
                            task.downloadedBytes = clamped
                            val elapsed = nowMono - lastSampleAt
                            val delta = clamped - lastSampleBytes
                            if (delta > 0L && elapsed >= 200L) {
                                val instant = (delta.toDouble() * 1000.0 / elapsed.toDouble())
                                    .toLong()
                                    .coerceAtLeast(0L)
                                task.speedBytesPerSecond = if (task.speedBytesPerSecond <= 0L) {
                                    instant
                                } else {
                                    (task.speedBytesPerSecond * 2L + instant) / 3L
                                }
                                lastSampleAt = nowMono
                                lastSampleBytes = clamped
                            }
                            task.updatedAt = now()
                            if (nowMono - lastPersistAt >= 1000L || clamped == bound) {
                                if (clamped != lastPersistBytes) {
                                    persist = true
                                    lastPersistAt = nowMono
                                    lastPersistBytes = clamped
                                }
                            }
                        }
                    }
                    if (persist) {
                        synchronized(lock) { persistLocked() }
                    }
                },
                shouldStop = shouldStop,
            )

            var cancelledAfterReturn = false
            var installedOk = false
            synchronized(lock) {
                if (cancel.get()) {
                    cancelledAfterReturn = true
                    if (!handle.restartRequested) {
                        tasks.remove(id)
                        verified.remove(id)
                    }
                    persistLocked()
                } else {
                    verified[id] = verifiedRecord(model)
                    tasks.remove(id)
                    persistLocked()
                    installedOk = true
                }
            }
            if (cancelledAfterReturn) {
                cleanupCancelledFiles(handle.baseDescriptor)
            } else if (installedOk) {
                notifyIndexChanged()
            }
        } catch (error: Throwable) {
            val wasCancel = cancel.get()
            val wasStop = stop.get()
            val restarting = handle.restartRequested
            var cleanupNeeded = false
            synchronized(lock) {
                val task = tasks[id]
                when {
                    wasCancel -> {
                        cleanupNeeded = true
                        if (!restarting) {
                            tasks.remove(id)
                            verified.remove(id)
                        }
                        persistLocked()
                    }
                    task == null -> {
                        // 删除/导入已经清掉了任务状态，无需回写错误。
                    }
                    task.status == TASK_PAUSED -> {
                        task.speedBytesPerSecond = 0L
                        // 暂停入口已原子持久化断点，这里不再重复写盘。
                    }
                    task.status == TASK_DOWNLOADING && restarting -> {
                        // 主动重启（暂停→继续或切换 URL），由 finally 启动下一轮。
                    }
                    task.status == TASK_DOWNLOADING && !wasStop -> {
                        task.status = TASK_ERROR
                        task.speedBytesPerSecond = 0L
                        task.error = error.message?.takeIf { it.isNotBlank() }
                            ?: error.javaClass.simpleName
                        task.updatedAt = now()
                        persistLocked()
                    }
                    task.status == TASK_DOWNLOADING && wasStop -> {
                        // 仍处于 downloading 只可能是重启请求，交给 finally 判断；否则记错误。
                        if (!restarting) {
                            task.status = TASK_ERROR
                            task.speedBytesPerSecond = 0L
                            task.error = error.message?.takeIf { it.isNotBlank() }
                                ?: error.javaClass.simpleName
                            task.updatedAt = now()
                            persistLocked()
                        }
                    }
                    else -> {
                    }
                }
            }
            if (cleanupNeeded) cleanupCancelledFiles(handle.baseDescriptor)
        } finally {
            synchronized(lock) {
                val current = workers[id]
                if (current === handle) workers.remove(id)
                val task = tasks[id]
                if (task != null &&
                    task.status == TASK_DOWNLOADING &&
                    (handle.restartRequested || !handle.cancel.get())
                ) {
                    val base = try {
                        ModelCatalog.get(id)
                    } catch (_: Throwable) {
                        null
                    }
                    if (base != null) {
                        workers.remove(id)
                        launchWorkerLocked(base, task.url)
                    }
                }
            }
            updateServiceState()
        }
    }

    private fun cleanupCancelledFiles(descriptor: ModelDescriptor) {
        try {
            policy.cleanupCancelledFiles(descriptor)
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            // 取消下载只清理缓存分片；绝不删除 rootDir 中的已有权重、兄弟文件或推理缓存。
            val targetExists = try {
                repository.modelFile(descriptor).isFile
            } catch (_: Throwable) {
                false
            }
            if (!targetExists && verified.remove(descriptor.id) != null) {
                persistLocked()
            }
        }
    }

    private fun stopActiveTaskBeforeExclusive(id: String) {
        var handle: WorkerHandle? = null
        synchronized(lock) {
            handle = workers[id]
            if (handle != null) {
                handle.cancel.set(true)
                handle.stop.set(true)
                handle.restartRequested = false
            }
            tasks.remove(id)
            persistLocked()
        }
        val activeHandle = handle ?: return
        val thread = activeHandle.thread ?: return
        if (thread === Thread.currentThread()) return
        try {
            thread.join(2_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) {
            fail(ModelManagementErrorCode.IO_ERROR, "下载任务正在停止，请稍后重试")
        }
        try {
            policy.cleanupCancelledFiles(ModelCatalog.get(id))
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            if (workers[id] === activeHandle) workers.remove(id)
        }
    }

    // ── 模型状态与持久化 ────────────────────────────────────────────────────

    private fun snapshotRow(id: String): Map<String, Any?> {
        val descriptor = ModelCatalog.get(id)
        return buildRow(descriptor, forceVerify = false)
    }

    private fun singleRowResult(row: Map<String, Any?>): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>(row)
        result["item"] = LinkedHashMap(row)
        return result
    }

    private fun buildRow(descriptor: ModelDescriptor, forceVerify: Boolean): Map<String, Any?> {
        val id = descriptor.id
        // 大文件摘要校验在 coordinator 锁外完成，避免阻塞主线程需要的状态读写。
        val installed = resolveInstalled(descriptor, forceVerify)
        val loaded = try {
            OfflineRuntimes.loaded(id)
        } catch (_: Throwable) {
            false
        }
        val fileExists = try {
            repository.modelFile(descriptor).exists()
        } catch (_: Throwable) {
            false
        }
        val task = synchronized(lock) {
            tasks[id]?.let { current ->
                TaskSnapshot(
                    status = current.status,
                    downloadedBytes = current.downloadedBytes,
                    speedBytesPerSecond = current.speedBytesPerSecond,
                    error = current.error,
                )
            }
        }
        val acceptanceState = when {
            installed != null -> "ready"
            task?.status == TASK_ERROR -> "error"
            fileExists -> "invalid"
            else -> "missing"
        }
        val status = when {
            installed != null -> "ready"
            task?.status == TASK_DOWNLOADING -> "downloading"
            task?.status == TASK_PAUSED -> "paused"
            task?.status == TASK_ERROR -> "error"
            fileExists -> "error"
            else -> "not_installed"
        }
        val downloadedBytes = when {
            installed != null -> installed.sizeBytes
            task != null -> task.downloadedBytes.coerceIn(0L, descriptor.sizeBytes.coerceAtLeast(0L))
            else -> 0L
        }
        val progress = if (installed != null) {
            1.0
        } else if (descriptor.sizeBytes > 0L) {
            (downloadedBytes.toDouble() / descriptor.sizeBytes.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val speed = if (status == "downloading") task?.speedBytesPerSecond ?: 0L else 0L
        val row = LinkedHashMap<String, Any?>()
        row["id"] = id
        row["name"] = displayName(id)
        row["version"] = descriptor.version
        row["status"] = status
        row["installed"] = installed != null
        row["loaded"] = loaded
        row["sizeBytes"] = descriptor.sizeBytes
        row["downloadedBytes"] = downloadedBytes
        row["speedBytesPerSecond"] = speed
        row["progress"] = progress
        row["backend"] = "litert-lm"
        row["available"] = installed != null
        row["state"] = acceptanceState
        row["size_bytes"] = descriptor.sizeBytes
        if (status == "error" && task?.error != null) row["error"] = task.error
        return row
    }

    /** 仅按已持久化的 stat 凭据快速判断；不读文件内容、不持锁做摘要。 */
    private fun cachedInstalled(descriptor: ModelDescriptor): InstalledModel? {
        val target = repository.modelFile(descriptor)
        val marker = synchronized(lock) { verified[descriptor.id] } ?: return null
        if (marker.path != target.absolutePath ||
            !marker.sha256.equals(descriptor.sha256, ignoreCase = true)
        ) {
            return null
        }
        return try {
            if (target.isFile &&
                target.length() == marker.size &&
                target.lastModified() == marker.mtime
            ) {
                InstalledModel(
                    id = descriptor.id,
                    version = descriptor.version,
                    file = target,
                    sizeBytes = marker.size,
                    sha256 = descriptor.sha256,
                )
            } else {
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    /** 校验已安装状态；大文件 SHA-256 永远在 coordinator 锁外执行，仅短锁更新凭据。 */
    private fun resolveInstalled(
        descriptor: ModelDescriptor,
        forceVerify: Boolean,
    ): InstalledModel? {
        if (!forceVerify) {
            cachedInstalled(descriptor)?.let { return it }
        }
        val installed = try {
            repository.installed(descriptor)
        } catch (_: Exception) {
            null
        }
        val record = installed?.let { verifiedRecord(it) }
        synchronized(lock) {
            if (record != null) {
                if (verified[descriptor.id] != record) {
                    verified[descriptor.id] = record
                    persistLocked()
                }
            } else if (verified.remove(descriptor.id) != null) {
                persistLocked()
            }
        }
        return installed
    }

    private fun verifiedRecord(model: InstalledModel): StoredVerified {
        val file = model.file
        val size = try {
            file.length()
        } catch (_: Throwable) {
            model.sizeBytes
        }
        val mtime = try {
            file.lastModified()
        } catch (_: Throwable) {
            0L
        }
        return StoredVerified(
            path = file.absolutePath,
            size = if (size >= 0L) size else model.sizeBytes,
            mtime = mtime,
            sha256 = model.sha256,
        )
    }

    private fun persistLocked() {
        val stored = StoredState(
            tasks = LinkedHashMap<String, StoredTask>().apply {
                for ((id, task) in tasks) {
                    put(
                        id,
                        StoredTask(
                            status = task.status,
                            downloadedBytes = task.downloadedBytes.coerceAtLeast(0L),
                            url = task.url,
                            error = task.error,
                            updatedAt = task.updatedAt,
                        ),
                    )
                }
            },
            verified = LinkedHashMap(verified),
        )
        try {
            policy.saveState(stored)
        } catch (_: Throwable) {
        }
    }

    // ── 磁盘、文件与工具 ────────────────────────────────────────────────────

    private fun preflightDownload(descriptor: ModelDescriptor, downloadedHint: Long) {
        val size = descriptor.sizeBytes
        if (size <= 0L) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "模型大小无效：$size")
        }
        val rootDir = repository.rootDir
        val cacheDir = repository.cacheDir
        ensureDirectory(rootDir)
        ensureDirectory(cacheDir)
        val hint = if (downloadedHint in 0L..size) downloadedHint else 0L
        val remaining = (size - hint).coerceAtLeast(0L)
        val rootAvailable = availableBytes(rootDir)
        val cacheAvailable = availableBytes(cacheDir)
        val rootNeed = safeAdd(size, remaining)
        if (rootAvailable < rootNeed || cacheAvailable < remaining) {
            fail(
                ModelManagementErrorCode.IO_ERROR,
                "存储空间不足：需要 $rootNeed 字节，模型目录可用 $rootAvailable，缓存目录可用 $cacheAvailable",
            )
        }
    }

    private fun preflightImport(descriptor: ModelDescriptor) {
        val size = descriptor.sizeBytes
        if (size <= 0L) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "模型大小无效：$size")
        }
        val rootDir = repository.rootDir
        val cacheDir = repository.cacheDir
        ensureDirectory(rootDir)
        ensureDirectory(cacheDir)
        val rootAvailable = availableBytes(rootDir)
        val cacheAvailable = availableBytes(cacheDir)
        val rootNeed = if (size > Long.MAX_VALUE / 2L) Long.MAX_VALUE else size * 2L
        if (rootAvailable < rootNeed || cacheAvailable < size) {
            fail(
                ModelManagementErrorCode.IO_ERROR,
                "存储空间不足：导入需要 $rootNeed 字节，模型目录可用 $rootAvailable，缓存目录可用 $cacheAvailable",
            )
        }
    }

    private fun partialBytesHint(descriptor: ModelDescriptor, persisted: Long): Long {
        // ModelDownloader 的断点分片位于 repository.cacheDir；用它补充崩溃前尚未落盘的进度。
        val partial = File(
            File(File(repository.cacheDir, descriptor.id), descriptor.version),
            "${descriptor.fileName}.part",
        )
        val actual = try {
            if (partial.isFile) partial.length() else 0L
        } catch (_: Throwable) {
            0L
        }
        return maxOf(0L, persisted, actual)
    }

    private fun availableBytes(directory: File): Long = try {
        StatFs(directory.path).availableBytes
    } catch (error: Exception) {
        fail(ModelManagementErrorCode.IO_ERROR, "无法读取可用存储空间：${directory.path}", error)
    }

    private fun ensureDirectory(directory: File) {
        try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                fail(ModelManagementErrorCode.IO_ERROR, "无法创建目录：${directory.path}")
            }
        } catch (error: SecurityException) {
            fail(ModelManagementErrorCode.IO_ERROR, "无权创建目录：${directory.path}", error)
        }
    }

    private fun validateCustomUrl(raw: Any?): String? {
        if (raw == null) return null
        if (raw !is String) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "url 必须是字符串")
        }
        val value = raw.trim()
        if (value.isEmpty()) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "url 不能为空")
        }
        val uri = try {
            URI(value)
        } catch (error: Exception) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "url 格式无效", error)
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "url 必须是有效的 HTTPS 地址")
        }
        return value
    }

    private fun descriptorWithUrl(base: ModelDescriptor, url: String?): ModelDescriptor {
        if (url == null) return base
        return base.copy(sources = listOf(ModelSource(url = url, domestic = false)))
    }

    private fun requiredId(args: Map<String, Any?>): String {
        val raw = args["id"]
        if (raw !is String || raw.isBlank()) {
            fail(ModelManagementErrorCode.INVALID_ARGUMENT, "缺少模型 id")
        }
        return raw.trim()
    }

    /**
     * 只清理指定模型文件同目录下、以该模型文件名开头的 XNNPACK/编译缓存，
     * 不触碰兄弟模型、导入临时文件或其他数据文件。
     */
    private fun cleanModelCaches(modelFile: File) {
        val parent = modelFile.parentFile ?: return
        val entries = try {
            parent.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return
        val prefix = modelFile.name
        for (entry in entries) {
            if (!entry.isFile || entry.name == prefix) continue
            val name = entry.name
            if (!name.startsWith(prefix)) continue
            val lower = name.lowercase()
            if (lower.contains("xnnpack") || lower.endsWith(".xnwc")) {
                try {
                    entry.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun notifyIndexChanged() {
        try {
            IndexJobs.changed(context)
        } catch (_: Throwable) {
        }
    }

    private fun updateServiceState() {
        if (hasActiveWork()) {
            ModelTransferService.start(context)
        } else {
            ModelTransferService.stop(context)
        }
    }

    private fun displayName(id: String): String = when (id) {
        "embedding" -> "EmbeddingGemma 2"
        "vision" -> "Gemma 4 E2B"
        else -> id
    }

    private fun safeAdd(first: Long, second: Long): Long =
        if (second > 0L && first > Long.MAX_VALUE - second) Long.MAX_VALUE else first + second

    private fun fail(
        code: ModelManagementErrorCode,
        message: String,
        cause: Throwable? = null,
    ): Nothing = throw ModelManagementException(code, message, cause)
}
