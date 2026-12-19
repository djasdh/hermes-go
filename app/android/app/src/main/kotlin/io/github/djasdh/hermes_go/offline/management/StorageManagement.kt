package io.github.djasdh.hermes_go.offline.management

/**
 * 离线存储分类、占用统计与清理计划的纯逻辑契约。
 *
 * 只接受应用私有目录内的受管相对路径；越界、绝对路径、`..` 与未知目录一律拒绝。
 * 模型权重、向量库（含自定义集合）、通知历史与标注分开统计，只有白名单分类可清理。
 */
object StorageManagement {
    const val CATEGORY_MODELS = "models"
    const val CATEGORY_VECTORS = "vectors"
    const val CATEGORY_NOTIFICATIONS = "notifications"
    const val CATEGORY_ANNOTATIONS = "annotations"
    const val CATEGORY_CACHE = "cache"

    const val REASON_UNKNOWN_CATEGORY = "UNKNOWN_CATEGORY"
    const val REASON_NOT_CLEARABLE = "NOT_CLEARABLE"

    private val CATEGORY_ORDER: List<String> = listOf(
        CATEGORY_MODELS,
        CATEGORY_VECTORS,
        CATEGORY_NOTIFICATIONS,
        CATEGORY_ANNOTATIONS,
        CATEGORY_CACHE,
    )

    private val CLEARABLE: Set<String> = setOf(
        CATEGORY_NOTIFICATIONS,
        CATEGORY_ANNOTATIONS,
        CATEGORY_CACHE,
    )

    private val SQLITE_SUFFIXES: List<String> = listOf("", "-wal", "-shm", "-journal")

    private val VECTOR_DATABASE_FILES: Set<String> =
        SQLITE_SUFFIXES.mapTo(HashSet()) { "phone-vectors.db$it" }

    private val NOTIFICATION_DATABASE_FILES: Set<String> =
        SQLITE_SUFFIXES.mapTo(HashSet()) { "phone-notifications.db$it" }

    private val SEARCH_INDEX_FILES: Set<String> = setOf(
        "phone-search-index.json",
        "phone-search-index.json.tmp",
    )

    private val ANNOTATION_FILES: Set<String> = setOf(
        "annotations.json",
        "annotations.json.tmp",
    )

    /** 固定顺序的分类 id。 */
    fun categoryIds(): List<String> = CATEGORY_ORDER

    /** 只允许清理通知历史、图像标注与受管缓存；模型和向量库保持不动。 */
    fun isClearable(category: String): Boolean = category in CLEARABLE

    /** 把应用私有相对路径归入受管分类；任何可疑路径返回 null。 */
    fun classify(relativePath: String): String? {
        if (relativePath.isBlank()) return null
        if (relativePath.startsWith("/") || relativePath.startsWith("\\")) return null
        if ('\\' in relativePath || '\u0000' in relativePath) return null
        val segments = relativePath.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return when {
            segments.size >= 3 && segments[0] == "files" && segments[1] == "models" -> {
                if (segments.drop(2).any { it.isBlank() }) null else CATEGORY_MODELS
            }
            segments.size == 3 && segments[0] == "files" && segments[1] == "offline" &&
                segments[2] in ANNOTATION_FILES -> CATEGORY_ANNOTATIONS
            segments.size == 2 && segments[0] == "databases" -> when {
                segments[1] in VECTOR_DATABASE_FILES || segments[1] in SEARCH_INDEX_FILES -> CATEGORY_VECTORS
                segments[1] in NOTIFICATION_DATABASE_FILES -> CATEGORY_NOTIFICATIONS
                else -> null
            }
            segments.size >= 2 && segments[0] == "cache" && segments.drop(1).all { it.isNotBlank() } ->
                CATEGORY_CACHE
            else -> null
        }
    }

    /** 按固定分类顺序聚合受管条目；非受管或越界条目不计入统计。 */
    fun stats(entries: List<Map<String, Any?>>): Map<String, Any?> {
        val totals = LinkedHashMap<String, Long>()
        for (category in CATEGORY_ORDER) totals[category] = 0L
        for (entry in entries) {
            val path = entry["path"] as? String ?: continue
            val category = classify(path) ?: continue
            val bytes = (entry["bytes"] as? Number)?.toLong() ?: 0L
            if (bytes < 0L) continue
            totals[category] = totals.getValue(category) + bytes
        }
        val items = CATEGORY_ORDER.map { category ->
            linkedMapOf<String, Any?>(
                "id" to category,
                "bytes" to totals.getValue(category),
                "clearable" to isClearable(category),
            )
        }
        return linkedMapOf(
            "items" to items,
            "totalBytes" to totals.values.sum(),
        )
    }

    /** 生成定向清理计划；只列出该分类下通过分类校验的路径。 */
    fun planClear(category: String, entries: List<Map<String, Any?>>): Map<String, Any?> {
        if (category !in CATEGORY_ORDER) {
            return plan(category, allowed = false, paths = emptyList(), bytes = 0L, reason = REASON_UNKNOWN_CATEGORY)
        }
        if (!isClearable(category)) {
            return plan(category, allowed = false, paths = emptyList(), bytes = 0L, reason = REASON_NOT_CLEARABLE)
        }
        val paths = ArrayList<String>()
        var bytes = 0L
        for (entry in entries) {
            val path = entry["path"] as? String ?: continue
            if (classify(path) != category) continue
            val size = (entry["bytes"] as? Number)?.toLong() ?: 0L
            if (size < 0L) continue
            paths += path
            bytes += size
        }
        return plan(category, allowed = true, paths = paths, bytes = bytes, reason = null)
    }

    private fun plan(
        category: String,
        allowed: Boolean,
        paths: List<String>,
        bytes: Long,
        reason: String?,
    ): Map<String, Any?> = linkedMapOf(
        "allowed" to allowed,
        "category" to category,
        "paths" to paths,
        "bytes" to bytes,
        "reason" to reason,
    )
}
