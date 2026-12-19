package io.github.djasdh.hermes_go.offline.management

import java.io.File

/** 服务被停止的原因：通知停止或 Android 15+ 前台服务超时。 */
enum class ModelServiceStopReason {
    NOTIFICATION_STOP,
    SERVICE_TIMEOUT,
}

/** 持久化模型任务记录的纯 JVM 视图；与状态文件中的 tasks 节点一一对应。 */
data class ModelTaskRecord(
    val id: String,
    val status: String,
    val downloadedBytes: Long,
    val url: String? = null,
    val error: String? = null,
    val updatedAt: Long = 0L,
)

/**
 * 模型下载任务的纯 JVM 策略：只处理缓存分片清理、任务记录持久化与停止时暂停断点。
 *
 * 状态文件与 [ModelTaskCoordinator] 共用同一个 `filesDir/offline/model-tasks.json`，并保留
 * 其中的 verified 校验凭据节点，避免出现第二份任务状态或互相覆盖。取消清理只触碰
 * `repository.cacheDir` 中该模型的 `.part`/`.part.meta`，绝不删除已安装权重、模型目录
 * 兄弟文件或同目录 XNNPACK/推理缓存。
 */
class ModelTransferPolicy(
    private val repository: ModelRepository,
    private val stateFile: File,
) {
    private val store = ModelTaskStateStore(stateFile)

    fun cleanupCancelledFiles(descriptor: ModelDescriptor) {
        val partial = partialFile(descriptor)
        val meta = File(partial.parentFile, "${partial.name}.meta")
        deleteQuietly(partial)
        deleteQuietly(meta)
        deleteQuietly(File(meta.parentFile, "${meta.name}.tmp"))
    }

    fun saveTasks(tasks: List<ModelTaskRecord>) {
        val state = store.load()
        val updated = LinkedHashMap<String, StoredTask>()
        for (task in tasks) {
            updated[task.id] = task.toStored()
        }
        store.save(
            StoredState(
                tasks = updated,
                verified = LinkedHashMap(state.verified),
            ),
        )
    }

    fun loadTasks(): List<ModelTaskRecord> =
        recordsFromState(store.load())

    fun pauseActiveDownloads(reason: ModelServiceStopReason): List<ModelTaskRecord> {
        val state = store.load()
        val updated = LinkedHashMap<String, StoredTask>()
        for ((id, task) in state.tasks) {
            updated[id] = if (task.status == "downloading") task.copy(status = "paused") else task
        }
        store.save(
            StoredState(
                tasks = updated,
                verified = LinkedHashMap(state.verified),
            ),
        )
        return recordsFromState(StoredState(tasks = updated, verified = state.verified))
    }

    internal fun loadState(): StoredState = store.load()

    internal fun saveState(state: StoredState) {
        store.save(
            StoredState(
                tasks = LinkedHashMap(state.tasks),
                verified = LinkedHashMap(state.verified),
            ),
        )
    }

    /**
     * 协调器在内存中持有活动任务时使用：以给定快照为准暂停所有 downloading 记录并原子写盘，
     * 保留 verified 校验凭据；返回完整、保持原顺序的任务记录。
     */
    internal fun pauseActiveTasks(
        reason: ModelServiceStopReason,
        tasks: List<ModelTaskRecord>,
    ): List<ModelTaskRecord> {
        val updatedRecords = tasks.map { task ->
            if (task.status == "downloading") task.copy(status = "paused") else task
        }
        val state = store.load()
        val updatedTasks = LinkedHashMap<String, StoredTask>()
        for (record in updatedRecords) {
            updatedTasks[record.id] = record.toStored()
        }
        store.save(
            StoredState(
                tasks = updatedTasks,
                verified = LinkedHashMap(state.verified),
            ),
        )
        return updatedRecords
    }

    internal fun partialFile(descriptor: ModelDescriptor): File =
        File(
            File(File(repository.cacheDir, descriptor.id), descriptor.version),
            "${descriptor.fileName}.part",
        )

    private fun recordsFromState(state: StoredState): List<ModelTaskRecord> =
        state.tasks.map { (id, task) ->
            ModelTaskRecord(
                id = id,
                status = task.status,
                downloadedBytes = task.downloadedBytes.coerceAtLeast(0L),
                url = task.url,
                error = task.error,
                updatedAt = task.updatedAt,
            )
        }

    private fun ModelTaskRecord.toStored(): StoredTask =
        StoredTask(
            status = status,
            downloadedBytes = downloadedBytes.coerceAtLeast(0L),
            url = url,
            error = error,
            updatedAt = updatedAt,
        )

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }
}
