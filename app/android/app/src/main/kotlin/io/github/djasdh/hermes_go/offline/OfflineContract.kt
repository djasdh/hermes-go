package io.github.djasdh.hermes_go.offline

/**
 * 离线 Flutter 通道与设备验收 / 原生手机分组之间的契约适配。
 *
 * 底层管理组件返回真实状态；这里只做字段别名、固定顺序、数值类型与安全边界规整，
 * 不伪造模型、权限、索引或存储结果。
 */
internal object OfflineContract {
    val MODEL_IDS: List<String> = listOf("embedding", "vision")

    val PERMISSION_IDS: List<String> = listOf(
        "images",
        "videos",
        "audio",
        "contacts",
        "calendar",
        "notifications",
        "listener",
    )

    val SOURCE_IDS: List<String> = listOf(
        "image",
        "video",
        "audio",
        "contact",
        "calendar",
        "notification",
        "annotation",
    )

    val STORAGE_IDS: List<String> = listOf(
        "models",
        "vectors",
        "notifications",
        "annotations",
        "cache",
    )

    private val MODEL_STATES = setOf("ready", "missing", "invalid", "error")
    private val PERMISSION_STATES = setOf("granted", "partial", "denied")
    private val INDEX_STATES = setOf(
        "idle",
        "running",
        "paused",
        "waiting_model",
        "permission_denied",
        "error",
    )
    private val SOURCE_STATES = setOf(
        "idle",
        "ready",
        "running",
        "paused",
        "waiting_model",
        "permission_denied",
        "error",
    )

    private val MODEL_ID_METHODS = setOf(
        "models.info",
        "models.download",
        "models.pause",
        "models.resume",
        "models.cancel",
        "models.import",
        "models.verify",
        "models.test",
        "models.unload",
        "models.delete",
    )

    private val INDEX_METHODS = setOf(
        "index.status",
        "index.sync",
        "index.pause",
        "index.resume",
        "index.rebuild",
        "index.clear",
        "index.configure",
        "index.failures",
    )

    private val KNOWN_METHODS: Set<String> = MODEL_ID_METHODS + INDEX_METHODS + setOf(
        "models.list",
        "permissions.list",
        "permissions.request",
        "permissions.settings",
        "storage.stats",
        "storage.clear",
    )

    private val PERMISSION_NAMES = mapOf(
        "images" to "图片",
        "videos" to "视频",
        "audio" to "音频",
        "contacts" to "联系人",
        "calendar" to "日历",
        "notifications" to "通知",
        "listener" to "通知监听",
    )

    private val SOURCE_NAMES = mapOf(
        "image" to "图片",
        "video" to "视频",
        "audio" to "音频",
        "contact" to "联系人",
        "calendar" to "日历",
        "notification" to "通知",
        "annotation" to "标注",
    )

    private val STORAGE_NAMES = mapOf(
        "models" to "模型文件",
        "vectors" to "向量索引",
        "notifications" to "通知历史",
        "annotations" to "图像标注",
        "cache" to "临时缓存",
    )

    private val STORAGE_CLEARABLE = mapOf(
        "models" to false,
        "vectors" to false,
        "notifications" to true,
        "annotations" to true,
        "cache" to true,
    )

    private data class ModelCatalogEntry(
        val name: String,
        val version: String,
        val sizeBytes: Long,
        val backend: String,
    )

    private val MODEL_CATALOG = mapOf(
        "embedding" to ModelCatalogEntry(
            name = "EmbeddingGemma 2",
            version = "2.0.0",
            sizeBytes = 734_003_200L,
            backend = "litert-lm",
        ),
        "vision" to ModelCatalogEntry(
            name = "Qwen3-VL 2B",
            version = "1.0.0",
            sizeBytes = 1_000_000_000L,
            backend = "litert",
        ),
    )

    fun isKnownMethod(method: String): Boolean = method in KNOWN_METHODS

    fun requireId(args: Map<String, Any?>): String {
        val value = args["id"]
        if (value !is String || value.isBlank()) {
            throw IllegalArgumentException("需要非空 id")
        }
        return value
    }

    fun channelArgs(arguments: Any?): Map<String, Any?> {
        if (arguments == null) return emptyMap()
        val source = arguments as? Map<*, *> ?: throw IllegalArgumentException("参数必须是 Map")
        val result = LinkedHashMap<String, Any?>()
        for ((key, value) in source) {
            val name = key as? String ?: throw IllegalArgumentException("参数键必须是字符串")
            result[name] = value
        }
        return result
    }

    fun canonicalIndexArgs(method: String, args: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap(args)
        if (method != "index.configure") return out
        val enabled = args["enabled_sources"] ?: args["enabledSources"]
        out.remove("enabledSources")
        if (enabled != null || args.containsKey("enabled_sources")) {
            out["enabled_sources"] = validateSourceList(enabled, "enabled_sources", requireNonEmpty = false)
        }
        val auto = args["auto_incremental"] ?: args["autoIncremental"]
        out.remove("autoIncremental")
        if (auto != null) {
            if (auto !is Boolean) throw IllegalArgumentException("auto_incremental 必须是布尔值")
            out["auto_incremental"] = auto
        }
        val batch = args["batch_size"] ?: args["batchSize"]
        out.remove("batchSize")
        if (batch != null) {
            if (batch !is Number) throw IllegalArgumentException("batch_size 必须是整数")
            val asDouble = batch.toDouble()
            val asLong = batch.toLong()
            if (!asDouble.isFinite() || asDouble != asLong.toDouble() ||
                asLong < 0L || asLong > Int.MAX_VALUE.toLong()
            ) {
                throw IllegalArgumentException("batch_size 必须是整数")
            }
            out["batch_size"] = asLong.toInt()
        }
        return out
    }

    private fun validateSourceList(value: Any?, field: String, requireNonEmpty: Boolean): List<String> {
        val raw = value as? List<*> ?: throw IllegalArgumentException("$field 必须是字符串列表")
        if (requireNonEmpty && raw.isEmpty()) throw IllegalArgumentException("$field 必须是非空列表")
        val result = ArrayList<String>(raw.size)
        val seen = HashSet<String>()
        for (entry in raw) {
            val id = entry as? String ?: throw IllegalArgumentException("$field 只能包含字符串")
            if (id !in SOURCE_IDS) throw IllegalArgumentException("$field 包含未知来源：$id")
            if (!seen.add(id)) throw IllegalArgumentException("$field 不能包含重复来源")
            result.add(id)
        }
        return result
    }

    fun shouldNotifyIndexChanged(method: String, args: Map<String, Any?>): Boolean = when (method) {
        // 模型数据变化由 ModelTasks 自己通知 IndexJobs，避免重复触发。
        "storage.clear" -> {
            val category = (args["category"] as? String)?.trim()
            category == "notifications" || category == "annotations"
        }
        else -> false
    }

    fun looksLikeStorageStats(raw: Map<String, Any?>): Boolean =
        raw["items"] is List<*> || listOf(
            "totalBytes",
            "total_bytes",
            "index_bytes",
            "vector_bytes",
            "model_bytes",
            "cache_bytes",
        ).any { raw.containsKey(it) }

    fun errorCode(error: Throwable): String {
        if (error is IllegalArgumentException) return "BAD_ARGS"
        if (error is SecurityException) return "PERMISSION_DENIED"
        val reflected = runCatching {
            val getter = error.javaClass.methods.firstOrNull {
                it.name == "getCode" && it.parameterCount == 0
            }
            getter?.invoke(error)?.toString()
        }.getOrNull()
        val normalized = reflected?.trim()?.uppercase(java.util.Locale.ROOT)
        if (!normalized.isNullOrEmpty() && normalized.matches(Regex("^[A-Z][A-Z0-9_]*$"))) {
            return normalized
        }
        return "OFFLINE_ERROR"
    }

    // ── 模型 ─────────────────────────────────────────────────────────────────

    fun normalizeModelResponse(
        method: String,
        raw: Map<String, Any?>,
        expectedId: String? = null,
    ): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("$method 返回值不是 Map")
        return when (method) {
            "models.list" -> {
                val rawItems = input["items"] as? List<*>
                    ?: throw IllegalArgumentException("models.list 缺少 items")
                val byId = LinkedHashMap<String, Map<String, Any?>>()
                for (item in rawItems) {
                    val row = stringMap(item) ?: continue
                    val id = row["id"] as? String ?: continue
                    byId[id] = row
                }
                val items = MODEL_IDS.map { id ->
                    val source = byId[id] ?: mapOf(
                        "id" to id,
                        "state" to "missing",
                        "available" to false,
                    )
                    normalizeModelRow(id, source)
                }
                input["items"] = items
                input
            }

            "models.test" -> normalizeModelTest(input)

            "models.info" -> {
                val source = stringMap(input["item"]) ?: input
                val id = expectedId ?: (source["id"] as? String)
                    ?: throw IllegalArgumentException("models.info 缺少 id")
                val row = normalizeModelRow(id, source)
                input.putAll(row)
                input["item"] = row
                input
            }

            else -> {
                val source = stringMap(input["item"]) ?: input
                val id = (source["id"] as? String)?.takeIf { it.isNotBlank() } ?: expectedId
                if (id == null) {
                    if (input["item"] == null) input["item"] = source
                    input
                } else {
                    input["item"] = normalizeModelRow(id, source)
                    input
                }
            }
        }
    }

    private fun normalizeModelTest(input: MutableMap<String, Any?>): Map<String, Any?> {
        val item = stringMap(input["item"])
        if (item != null) {
            for (key in listOf("id", "ok", "elapsedMs", "throughputPerSecond", "backend")) {
                if (!input.containsKey(key) && item.containsKey(key)) input[key] = item[key]
            }
        }
        return input
    }

    private fun normalizeModelRow(id: String, raw: Map<String, Any?>): Map<String, Any?> {
        val entry = MODEL_CATALOG[id]
        val out = LinkedHashMap(raw)
        val rawStatus = (raw["status"] as? String)?.takeIf { it.isNotBlank() }
        val state = (raw["state"] as? String)?.takeIf { it in MODEL_STATES }
            ?: stateFromStatus(rawStatus)
            ?: when {
                raw["available"] == true -> "ready"
                raw["installed"] == true -> "ready"
                else -> "missing"
            }
        val available = state == "ready"
        val sizeBytes = (number(raw["sizeBytes"]) ?: number(raw["size_bytes"])
            ?: entry?.sizeBytes ?: 0L).coerceAtLeast(0L)
        val speed = (number(raw["speedBytesPerSecond"]) ?: 0L).coerceAtLeast(0L)
        val downloaded = (number(raw["downloadedBytes"])
            ?: if (available) sizeBytes else 0L).coerceAtLeast(0L)
        val status = when {
            available -> "ready"
            rawStatus != null && rawStatus != "ready" -> rawStatus
            state == "invalid" || state == "error" -> "error"
            downloaded > 0L -> if (speed > 0L) "downloading" else "paused"
            else -> "not_installed"
        }
        val progress = (raw["progress"] as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: when {
            available -> 1.0
            sizeBytes > 0L && downloaded > 0L ->
                (downloaded.toDouble() / sizeBytes.toDouble()).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        out["id"] = id
        out["state"] = state
        out["available"] = available
        out["size_bytes"] = sizeBytes
        out["sizeBytes"] = sizeBytes
        if ((out["name"] as? String).isNullOrBlank()) out["name"] = entry?.name ?: id
        if ((out["version"] as? String).isNullOrBlank()) out["version"] = entry?.version ?: ""
        if ((out["backend"] as? String).isNullOrBlank()) out["backend"] = entry?.backend ?: ""
        out["status"] = status
        out["installed"] = raw["installed"] as? Boolean ?: available
        out["loaded"] = raw["loaded"] as? Boolean ?: false
        out["downloadedBytes"] = downloaded
        out["speedBytesPerSecond"] = speed
        out["progress"] = progress.coerceIn(0.0, 1.0)
        return out
    }

    private fun stateFromStatus(status: String?): String? = when (status) {
        "ready", "installed", "loaded" -> "ready"
        "not_installed", "missing", "downloading", "paused", "paused_download",
        "cancelled", "not_downloaded" -> "missing"
        "invalid" -> "invalid"
        "error", "failed" -> "error"
        else -> null
    }

    // ── 权限 ─────────────────────────────────────────────────────────────────

    fun normalizePermissionList(raw: Map<String, Any?>): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("permissions.list 返回值不是 Map")
        val rawItems = input["items"] as? List<*>
            ?: throw IllegalArgumentException("permissions.list 缺少 items")
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        for (item in rawItems) {
            val row = stringMap(item) ?: continue
            val id = row["id"] as? String ?: continue
            byId[id] = row
        }
        val items = PERMISSION_IDS.map { id ->
            val row = byId[id]
                ?: throw IllegalArgumentException("permissions.list 缺少权限 $id")
            normalizePermissionRow(id, row)
        }
        input["items"] = items
        return input
    }

    fun normalizePermissionResult(
        method: String,
        args: Map<String, Any?>,
        raw: Map<*, *>,
    ): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("$method 返回值不是 Map")
        val expectedId = args["id"] as? String
        if (method == "permissions.settings") {
            if (!input.containsKey("opened")) input["opened"] = true
            return input
        }
        val nested = stringMap(input["item"])
        if (nested != null) {
            val id = expectedId ?: (nested["id"] as? String) ?: (input["id"] as? String)
            if (id != null) input["item"] = normalizePermissionRow(id, nested)
            return input
        }
        val items = input["items"] as? List<*>
        if (items != null && expectedId != null) {
            val match = items.firstNotNullOfOrNull { value ->
                val map = stringMap(value) ?: return@firstNotNullOfOrNull null
                if (map["id"] == expectedId) map else null
            }
            if (match != null) input["item"] = normalizePermissionRow(expectedId, match)
            return input
        }
        val id = expectedId ?: (input["id"] as? String)
        if (id != null && listOf("state", "status", "granted").any { input.containsKey(it) }) {
            input["item"] = normalizePermissionRow(id, input)
        }
        return input
    }

    private fun normalizePermissionRow(id: String, raw: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap(raw)
        val rawState = raw["state"] ?: raw["status"]
        val state = normalizePermissionState(rawState) ?: when {
            raw["granted"] == true -> "granted"
            raw["granted"] == false -> "denied"
            else -> "denied"
        }
        val granted = state != "denied"
        out["id"] = id
        out["name"] = PERMISSION_NAMES[id] ?: id
        out["state"] = state
        out["status"] = state
        out["granted"] = granted
        out["requestable"] = raw["requestable"] as? Boolean ?: (id != "listener" && state != "granted")
        return out
    }

    private fun normalizePermissionState(value: Any?): String? {
        val raw = value as? String ?: return null
        return when (raw.trim().lowercase(java.util.Locale.ROOT)) {
            "granted" -> "granted"
            "partial" -> "partial"
            "denied", "blocked" -> "denied"
            else -> null
        }
    }

    // ── 索引 ─────────────────────────────────────────────────────────────────

    fun normalizeIndexFailures(raw: Map<String, Any?>): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("index.failures 返回值不是 Map")
        val rawItems = input["items"] as? List<*> ?: emptyList<Any?>()
        val items = rawItems.mapIndexed { index, value ->
            val row = stringMap(value)
                ?: throw IllegalArgumentException("index.failures.items[$index] 必须是 Map")
            val source = row["source"] as? String
                ?: throw IllegalArgumentException("index.failures.items[$index] 缺少 source")
            if (source !in SOURCE_IDS) {
                throw IllegalArgumentException("index.failures.items[$index] source 非法：$source")
            }
            val message = (row["message"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("index.failures.items[$index] 缺少 message")
            val out = LinkedHashMap(row)
            out["source"] = source
            out["message"] = message
            if ((out["id"] as? String).isNullOrBlank()) out["id"] = "failure-${index + 1}"
            if (out["sourceId"] !is String) out["sourceId"] = ""
            if ((out["reason"] as? String).isNullOrBlank()) out["reason"] = "index_failed"
            val atValue = number(row["at"]) ?: number(row["occurredAt"])
            if (atValue != null) {
                val at = atValue.coerceAtLeast(0L)
                out["at"] = at
                out["occurredAt"] = at
            } else {
                out["occurredAt"] = 0L
            }
            if (out["retryable"] !is Boolean) out["retryable"] = false
            out
        }
        input["items"] = items
        return input
    }

    fun normalizeIndexStatus(raw: Map<String, Any?>): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("index 状态返回值不是 Map")
        val rawSources = input["sources"] as? List<*>
            ?: throw IllegalArgumentException("index 状态缺少 sources")
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        for (value in rawSources) {
            val row = stringMap(value) ?: continue
            val id = row["id"] as? String ?: continue
            byId[id] = row
        }
        val rows = SOURCE_IDS.map { id ->
            val source = byId[id] ?: throw IllegalArgumentException("index 状态缺少来源 $id")
            normalizeIndexSource(id, source)
        }

        val rawState = (input["state"] as? String)?.takeIf { it in INDEX_STATES }
        val pausedRaw = input["paused"] as? Boolean
        val pendingRaw = input["pending_model"] as? Boolean
        val runningRaw = input["running"] as? Boolean
        val paused = pausedRaw ?: (rawState == "paused")
        var state = rawState
        if (paused) {
            state = "paused"
        } else if (state == "paused" || state == null) {
            state = when {
                runningRaw == true -> "running"
                pendingRaw == true -> "waiting_model"
                else -> "idle"
            }
        }
        val pendingModel = if (state == "waiting_model") true else (pendingRaw ?: false)
        val running = when {
            state == "running" -> true
            paused -> false
            else -> runningRaw ?: false
        }
        val waitReasons = setOf("thermal", "low_battery", "charging", "queued", "foreground")
        val rawWaitReason = ((input["waitReason"] as? String) ?: (input["wait_reason"] as? String))
            ?.trim()
            ?.takeIf { it in waitReasons }
        val active = input["active"] as? Boolean ?: running

        input["state"] = state
        input["running"] = running
        input["active"] = active
        input["waitReason"] = if (running) null else rawWaitReason
        input["paused"] = paused
        input["pending_model"] = pendingModel
        input["sources"] = rows

        val indexedSum = rows.sumOf { (it["indexed"] as Number).toLong() }
        val totalSum = rows.sumOf { (it["total"] as Number).toLong() }
        val failedSum = rows.sumOf { (it["failed"] as Number).toLong() }
        val completed = nonNegativeLong(input["completed"], indexedSum)
        val total = nonNegativeLong(input["total"], totalSum)
        input["completed"] = completed
        input["total"] = total
        input["failedCount"] = nonNegativeLong(input["failedCount"], failedSum)
        input["progress"] = (input["progress"] as? Number)
            ?.toDouble()
            ?.takeIf { it.isFinite() }
            ?: if (total > 0L) completed.toDouble() / total.toDouble() else 0.0
        return input
    }

    private fun normalizeIndexSource(id: String, raw: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap(raw)
        val permissionRaw = raw["permission"]
        val permission = normalizePermissionState(permissionRaw)
            ?: throw IllegalArgumentException("index 来源 $id 缺少合法 permission：$permissionRaw")
        val enabled = raw["enabled"] as? Boolean ?: false
        val rawState = (raw["state"] as? String)?.takeIf { it in SOURCE_STATES }
        val state = rawState ?: when {
            !enabled -> "idle"
            permission == "denied" -> "permission_denied"
            else -> "idle"
        }
        val total = nonNegativeLong(raw["total"], 0L)
        val indexed = nonNegativeLong(raw["indexed"] ?: raw["completed"], 0L).coerceAtMost(total)
        val pending = if (raw["pending"] is Number) {
            nonNegativeLong(raw["pending"], 0L)
        } else {
            (total - indexed).coerceAtLeast(0L)
        }
        val failed = nonNegativeLong(raw["failed"], 0L)
        val progress = (raw["progress"] as? Number)?.toDouble()?.takeIf { it.isFinite() }
            ?: if (total > 0L) indexed.toDouble() / total.toDouble() else 0.0
        out["id"] = id
        out["name"] = SOURCE_NAMES[id] ?: id
        out["enabled"] = enabled
        out["state"] = state
        out["permission"] = permission
        out["total"] = total
        out["indexed"] = indexed
        out["completed"] = indexed
        out["pending"] = pending
        out["failed"] = failed
        out["progress"] = progress
        return out
    }

    // ── 存储 ─────────────────────────────────────────────────────────────────

    fun normalizeStorage(raw: Map<String, Any?>): Map<String, Any?> {
        val input = stringMap(raw) ?: throw IllegalStateException("storage.stats 返回值不是 Map")
        val rawItems = input["items"] as? List<*>
        val byId = LinkedHashMap<String, Map<String, Any?>>()
        rawItems?.forEach { value ->
            val row = stringMap(value) ?: return@forEach
            val id = row["id"] as? String ?: return@forEach
            byId[id] = row
        }
        val bytesById = LinkedHashMap<String, Long>()
        for (id in STORAGE_IDS) {
            val row = byId[id]
            val fallback = when (id) {
                "models" -> number(input["model_bytes"])
                "vectors" -> number(input["vector_bytes"]) ?: number(input["index_bytes"])
                "cache" -> number(input["cache_bytes"])
                else -> null
            }
            bytesById[id] = (number(row?.get("bytes")) ?: fallback ?: 0L).coerceAtLeast(0L)
        }
        val items = STORAGE_IDS.map { id ->
            val row = byId[id] ?: emptyMap()
            val out = LinkedHashMap<String, Any?>(row)
            out["id"] = id
            out["name"] = STORAGE_NAMES[id] ?: id
            out["bytes"] = bytesById.getValue(id)
            out["clearable"] = STORAGE_CLEARABLE[id] ?: false
            out
        }
        val itemSum = bytesById.values.sum()
        val modelBytes = nonNegativeLong(input["model_bytes"], bytesById.getValue("models"))
        val vectorBytes = nonNegativeLong(input["vector_bytes"], bytesById.getValue("vectors"))
        val indexBytes = nonNegativeLong(input["index_bytes"], vectorBytes)
        val cacheBytes = nonNegativeLong(input["cache_bytes"], bytesById.getValue("cache"))
        val totalFromInput = number(input["totalBytes"]) ?: number(input["total_bytes"])
        val total = maxOf(
            itemSum,
            totalFromInput ?: 0L,
            modelBytes,
            vectorBytes,
            indexBytes,
            cacheBytes,
        )
        input["items"] = items
        input["totalBytes"] = total
        input["total_bytes"] = total
        input["model_bytes"] = modelBytes
        input["vector_bytes"] = vectorBytes
        input["index_bytes"] = indexBytes
        input["cache_bytes"] = cacheBytes
        return input
    }

    private fun stringMap(value: Any?): MutableMap<String, Any?>? {
        val source = value as? Map<*, *> ?: return null
        val result = LinkedHashMap<String, Any?>()
        for ((key, item) in source) {
            val name = key as? String ?: return null
            result[name] = item
        }
        return result
    }

    private fun number(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        else -> null
    }

    private fun nonNegativeLong(value: Any?, fallback: Long): Long =
        (number(value) ?: fallback).coerceAtLeast(0L)
}
