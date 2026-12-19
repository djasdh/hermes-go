package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/** 模型下载任务的持久化投影；只保存恢复所需的最小字段，不保存模型内容。 */
internal data class StoredTask(
    val status: String,
    val downloadedBytes: Long,
    val url: String?,
    val error: String?,
    val updatedAt: Long,
)

/** 已校验模型文件的 stat 凭据；实际读取前仍会核对路径、大小和 mtime。 */
internal data class StoredVerified(
    val path: String,
    val size: Long,
    val mtime: Long,
    val sha256: String,
)

internal data class StoredState(
    val tasks: MutableMap<String, StoredTask> = LinkedHashMap(),
    val verified: MutableMap<String, StoredVerified> = LinkedHashMap(),
)

/**
 * 原子 JSON 日志，位于应用私有 `files/offline/model-tasks.json`。
 *
 * 写入时先落到同目录临时文件再改名，失败不覆盖旧状态；加载时忽略损坏日志并清理遗留临时文件。
 */
internal class ModelTaskStateStore(private val file: File) {
    fun load(): StoredState {
        cleanupStaleTemps()
        if (!file.isFile) return StoredState()
        return try {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) return StoredState()
            val root = JSONObject(text)
            val state = StoredState()

            val tasksJson = root.optJSONObject("tasks")
            if (tasksJson != null) {
                val keys = tasksJson.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val row = tasksJson.optJSONObject(id) ?: continue
                    val status = row.optString("status", "")
                    if (status.isBlank()) continue
                    state.tasks[id] = StoredTask(
                        status = status,
                        downloadedBytes = row.optLong("downloadedBytes", 0L).coerceAtLeast(0L),
                        url = optionalString(row, "url"),
                        error = optionalString(row, "error"),
                        updatedAt = row.optLong("updatedAt", 0L).coerceAtLeast(0L),
                    )
                }
            }

            val verifiedJson = root.optJSONObject("verified")
            if (verifiedJson != null) {
                val keys = verifiedJson.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val row = verifiedJson.optJSONObject(id) ?: continue
                    val path = optionalString(row, "path") ?: continue
                    val sha256 = optionalString(row, "sha256") ?: continue
                    if (!row.has("size") || !row.has("mtime")) continue
                    val size = row.optLong("size", -1L)
                    val mtime = row.optLong("mtime", Long.MIN_VALUE)
                    if (size < 0L || mtime == Long.MIN_VALUE) continue
                    state.verified[id] = StoredVerified(
                        path = path,
                        size = size,
                        mtime = mtime,
                        sha256 = sha256,
                    )
                }
            }
            state
        } catch (_: Throwable) {
            StoredState()
        }
    }

    fun save(state: StoredState) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val root = JSONObject()
        root.put("version", 1)

        val tasksJson = JSONObject()
        for ((id, task) in state.tasks) {
            val row = JSONObject()
            row.put("status", task.status)
            row.put("downloadedBytes", task.downloadedBytes)
            row.put("url", task.url ?: JSONObject.NULL)
            row.put("error", task.error ?: JSONObject.NULL)
            row.put("updatedAt", task.updatedAt)
            tasksJson.put(id, row)
        }
        root.put("tasks", tasksJson)

        val verifiedJson = JSONObject()
        for ((id, record) in state.verified) {
            val row = JSONObject()
            row.put("path", record.path)
            row.put("size", record.size)
            row.put("mtime", record.mtime)
            row.put("sha256", record.sha256)
            verifiedJson.put(id, row)
        }
        root.put("verified", verifiedJson)

        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        val directory = parent ?: File(".")
        var temp: File? = null
        try {
            temp = File.createTempFile(file.name + ".", ".tmp", directory)
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                try {
                    output.fd.sync()
                } catch (_: Throwable) {
                }
            }
            if (!temp.renameTo(file)) {
                if (file.exists()) file.delete()
                if (!temp.renameTo(file)) {
                    temp.copyTo(file, overwrite = true)
                    temp.delete()
                }
            }
        } finally {
            try {
                temp?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun optionalString(row: JSONObject, key: String): String? {
        if (!row.has(key) || row.isNull(key)) return null
        return row.optString(key, "").takeIf { it.isNotEmpty() }
    }

    private fun cleanupStaleTemps() {
        val parent = file.parentFile ?: return
        val entries = try {
            parent.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return
        val prefix = file.name + "."
        for (entry in entries) {
            if (entry.isFile && entry.name.startsWith(prefix) && entry.name.endsWith(".tmp")) {
                try {
                    entry.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
