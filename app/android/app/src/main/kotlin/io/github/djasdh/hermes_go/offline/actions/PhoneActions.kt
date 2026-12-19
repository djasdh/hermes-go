package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.indexing.IndexJobs
import io.github.djasdh.hermes_go.offline.management.DeviceAccess
import io.github.djasdh.hermes_go.offline.management.ModelTasks

private val NATIVE_MODEL_IDS = listOf("embedding", "vision")
private val NATIVE_SOURCE_IDS = listOf(
    "image",
    "video",
    "audio",
    "contact",
    "calendar",
    "notification",
    "annotation",
)

internal fun sourceKind(source: String, ref: String): String = when (ref.substringBefore(':')) {
    "frame", "thumb", "contact-photo" -> "image"
    "aseg" -> "audio"
    "vseg" -> "video"
    "event" -> "event"
    else -> if (source == "annotation" || source.isBlank()) ref.substringBefore(':') else source
}

/** 统一原生入口。每次操作只绑定应用上下文，不缓存上次的资源或结果。 */
object PhoneActions {
    fun call(context: Context, name: String, args: Map<String, Any?>): Map<String, Any?> {
        val app = context.applicationContext
        return try {
            when (name) {
                "media", "video", "audio" -> MediaActions(app).call(name, args)
                "contacts", "calendar_list" -> PeopleActions(app).call(name, args)
                "notifications" -> NotificationActions(app).call(args["action"] as? String ?: "", args)
                "vision", "annotation" -> IndexJobs.foreground { VisionActions(app).call(name, args) }
                "search" -> IndexJobs.foreground { SearchActions(app).call(name, args) }
                "vectors", "embedding" -> if (name == "vectors" && args["action"] == "sync") {
                    // 后台索引同步自身不能标记为前台，否则会阻止后台任务让路。
                    SearchActions(app).call(name, args)
                } else {
                    IndexJobs.foreground { VectorActions(app).use { it.call(name, args) } }
                }
                "models" -> models(app, args)
                "permissions" -> permissions(app, args)
                "index" -> index(app, args)
                "resources" -> ResourceActions { lookup(app, it) }.call(args)
                else -> throw PhoneActionException("INVALID_ARGUMENT", "未知手机能力")
            }
        } catch (e: Exception) {
            throw e.asPhoneError()
        }
    }

    // ── 原生 models / permissions / index 分组 ──────────────────────────────

    private fun models(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val action = nativeAction("models", args, setOf("list", "info"))
        return when (action) {
            "list" -> {
                rejectUnknown(args, setOf("action"), "models.list")
                val result = IndexJobs.foreground {
                    ModelTasks(app).call("models.list", emptyMap())
                }
                val items = (result["items"] as? List<*>).orEmpty().mapNotNull { raw ->
                    val row = raw as? Map<*, *> ?: return@mapNotNull null
                    val id = row["id"] as? String ?: return@mapNotNull null
                    nativeModel(id, row)
                }
                linkedMapOf("items" to items, "next_cursor" to null)
            }

            "info" -> {
                rejectUnknown(args, setOf("action", "model"), "models.info")
                val rawModel = args["model"]
                if (rawModel !is String || rawModel !in NATIVE_MODEL_IDS) {
                    throw invalidArgument("models.info 需要合法 model")
                }
                // 原生参数名 model 统一转成内部 id。
                val result = IndexJobs.foreground {
                    ModelTasks(app).call("models.info", mapOf("id" to rawModel))
                }
                val row = result["item"] as? Map<*, *> ?: result
                nativeModel(rawModel, row)
            }

            else -> throw invalidArgument("models 不支持动作：$action")
        }
    }

    private fun nativeModel(id: String, row: Map<*, *>): Map<String, Any?> {
        val state = when {
            row["state"] is String && (row["state"] as String).isNotBlank() -> row["state"] as String
            row["available"] == true -> "ready"
            row["status"] == "error" -> "error"
            row["status"] == "invalid" -> "invalid"
            else -> "missing"
        }
        return when (id) {
            "embedding" -> linkedMapOf(
                "id" to id,
                "name" to "EmbeddingGemma 2 740M",
                "kind" to "text_image_audio",
                "dimensions" to 768,
                "state" to state,
            )

            "vision" -> linkedMapOf(
                "id" to id,
                "name" to "本地视觉模型",
                "kind" to "image",
                "state" to state,
            )

            else -> linkedMapOf(
                "id" to id,
                "name" to (row["name"] as? String ?: id),
                "kind" to "resource",
                "state" to state,
            )
        }
    }

    private fun permissions(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val action = nativeAction("permissions", args, setOf("list"))
        if (action != "list") throw invalidArgument("permissions 不支持动作：$action")
        rejectUnknown(args, setOf("action"), "permissions.list")
        val result = DeviceAccess(app).call("permissions.list", emptyMap())
        val items = (result["items"] as? List<*>).orEmpty().mapNotNull { raw ->
            stringMap(raw)
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun index(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val action = nativeAction(
            "index",
            args,
            setOf("status", "sources", "sync", "pause", "resume", "rebuild", "failures"),
        )
        return when (action) {
            "status" -> {
                rejectUnknown(args, setOf("action"), "index.status")
                indexStatus(app, args)
            }

            "sources" -> {
                rejectUnknown(args, setOf("action"), "index.sources")
                indexSources(app, args)
            }

            "sync" -> indexSync(app, args)
            "pause" -> indexControl(app, args, "pause")
            "resume" -> indexControl(app, args, "resume")
            "rebuild" -> indexRebuild(app, args)
            "failures" -> {
                rejectUnknown(args, setOf("action"), "index.failures")
                indexFailures(app, args)
            }

            else -> throw invalidArgument("index 不支持动作：$action")
        }
    }

    private fun indexStatus(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val status = IndexJobs.call(app, "index.status", args)
        val failureResult = IndexJobs.call(app, "index.failures", emptyMap())
        val failureCount = (failureResult["items"] as? List<*>)?.size ?: 0
        val state = status["state"] as? String ?: "idle"
        return linkedMapOf(
            "state" to state,
            "running" to (status["running"] as? Boolean ?: (state == "running")),
            "paused" to (status["paused"] as? Boolean ?: (state == "paused")),
            "pending_failures" to failureCount,
        )
    }

    private fun indexSources(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val result = IndexJobs.call(app, "index.sources", args)
        val rawItems = (result["items"] as? List<*>)
            ?: (result["sources"] as? List<*>)
            ?: emptyList<Any?>()
        val items = rawItems.mapNotNull { stringMap(it) }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun indexSync(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        rejectUnknown(args, setOf("action", "sources", "resource"), "index.sync")
        val hasSources = args.containsKey("sources")
        val hasResource = args.containsKey("resource")
        if (hasSources && hasResource) {
            throw invalidArgument("index.sync 不能同时传 sources 和 resource")
        }
        val requested = when {
            hasResource -> listOf(parseIndexSourceResource(args["resource"]))
            hasSources -> parseNativeSources(args["sources"], "sources")
            else -> NATIVE_SOURCE_IDS.toList()
        }
        val callArgs = if (hasResource || hasSources) {
            mapOf<String, Any?>("sources" to requested)
        } else {
            emptyMap()
        }
        val status = IndexJobs.call(app, "index.sync", callArgs)
        return nativeIndexJob(status, requested)
    }

    private fun indexControl(
        app: Context,
        args: Map<String, Any?>,
        action: String,
    ): Map<String, Any?> {
        rejectUnknown(args, setOf("action", "resource"), "index.$action")
        if (!args.containsKey("resource") || args["resource"] == null) {
            throw invalidArgument("index.$action 需要 resource")
        }
        // resource 原样交给 IndexJobs 校验是否为当前 index_job。
        val status = IndexJobs.call(app, "index.$action", args)
        return nativeIndexJob(status, null)
    }

    private fun indexRebuild(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        rejectUnknown(args, setOf("action", "sources"), "index.rebuild")
        val hasSources = args.containsKey("sources")
        val requested = if (hasSources) {
            parseNativeSources(args["sources"], "sources")
        } else {
            NATIVE_SOURCE_IDS.toList()
        }
        val callArgs = if (hasSources) mapOf<String, Any?>("sources" to requested) else emptyMap()
        val status = IndexJobs.call(app, "index.rebuild", callArgs)
        return nativeIndexJob(status, requested)
    }

    private fun indexFailures(app: Context, args: Map<String, Any?>): Map<String, Any?> {
        val result = IndexJobs.call(app, "index.failures", args)
        val items = (result["items"] as? List<*>).orEmpty().mapIndexed { index, raw ->
            val row = raw as? Map<*, *> ?: throw invalidArgument("index.failures item 必须是对象")
            val source = row["source"] as? String
                ?: throw invalidArgument("index.failures item 缺少 source")
            val message = (row["message"] as? String)?.takeIf { it.isNotBlank() } ?: "索引失败"
            val ref = (row["ref"] as? String) ?: (row["sourceId"] as? String) ?: ""
            val code = (row["code"] as? String) ?: (row["reason"] as? String) ?: "ERROR"
            linkedMapOf(
                "id" to ((row["id"] as? String) ?: "failure:$source:${index + 1}"),
                "source" to source,
                "ref" to ref,
                "code" to code,
                "message" to message,
                "retryable" to (row["retryable"] as? Boolean ?: false),
            )
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun nativeIndexJob(
        status: Map<String, Any?>,
        requestedSources: List<String>?,
    ): Map<String, Any?> {
        val ref = status["ref"] as? String ?: "index_job:"
        val rawVersion = status["version"]
        val version = when (rawVersion) {
            is String -> rawVersion
            is Number -> rawVersion.toString()
            else -> "1"
        }
        val id = (status["id"] as? String)
            ?: ref.substringAfter("index_job:", "").takeIf { it.isNotBlank() }
            ?: ref
        val state = status["state"] as? String ?: "idle"
        val sources = requestedSources ?: sourceIdsFromStatus(status)
        return linkedMapOf(
            "kind" to "index_job",
            "ref" to ref,
            "version" to version,
            "id" to id,
            "state" to state,
            "sources" to sources,
            "done" to (status["done"] as? Boolean ?: false),
        )
    }

    private fun sourceIdsFromStatus(status: Map<String, Any?>): List<String> {
        val rows = status["sources"] as? List<*>
        val ids = rows.orEmpty().mapNotNull { raw ->
            val row = raw as? Map<*, *> ?: return@mapNotNull null
            (row["id"] as? String)?.takeIf { it in NATIVE_SOURCE_IDS }
        }
        return if (ids.isEmpty()) NATIVE_SOURCE_IDS.toList() else ids
    }

    private fun parseNativeSources(raw: Any?, field: String): List<String> {
        val list = raw as? List<*> ?: throw invalidArgument("$field 必须是字符串列表")
        if (list.isEmpty()) throw invalidArgument("$field 必须是非空列表")
        val result = ArrayList<String>(list.size)
        val seen = HashSet<String>()
        for (entry in list) {
            val id = entry as? String ?: throw invalidArgument("$field 只能包含字符串")
            if (id !in NATIVE_SOURCE_IDS) throw invalidArgument("$field 包含未知来源：$id")
            if (!seen.add(id)) throw invalidArgument("$field 不能包含重复来源")
            result.add(id)
        }
        return result
    }

    private fun parseIndexSourceResource(raw: Any?): String {
        if (raw is String) {
            val text = raw.trim()
            if (text.startsWith("index_source:")) {
                val id = text.removePrefix("index_source:")
                if (id in NATIVE_SOURCE_IDS) return id
            }
            throw invalidArgument("resource 不是有效的索引来源引用")
        }
        if (raw is Map<*, *> && raw["kind"] == "index_source") {
            val ref = raw["ref"] as? String
            if (ref != null && ref.startsWith("index_source:")) {
                val id = ref.removePrefix("index_source:")
                if (id in NATIVE_SOURCE_IDS) return id
            }
        }
        throw invalidArgument("resource 不是有效的索引来源快照")
    }

    private fun nativeAction(
        group: String,
        args: Map<String, Any?>,
        allowed: Set<String>,
    ): String {
        val action = args["action"]
        if (action !is String || action !in allowed) {
            throw invalidArgument("$group 不支持动作：$action")
        }
        return action
    }

    private fun rejectUnknown(
        args: Map<String, Any?>,
        allowed: Set<String>,
        operation: String,
    ) {
        val extra = args.keys.filter { it !in allowed }.sorted()
        if (extra.isNotEmpty()) {
            throw invalidArgument("$operation 不接受字段：${extra.joinToString(", ")}")
        }
    }

    private fun stringMap(value: Any?): Map<String, Any?>? {
        val source = value as? Map<*, *> ?: return null
        val result = LinkedHashMap<String, Any?>()
        for ((key, item) in source) {
            val name = key as? String ?: return null
            result[name] = item
        }
        return result
    }

    private fun invalidArgument(message: String): PhoneActionException =
        PhoneActionException("INVALID_ARGUMENT", message)

    private fun lookup(context: Context, input: Any): Map<String, Any?> {
        val ref = (input as? Map<*, *>)?.get("ref") as? String ?: input as? String
        val kind = (input as? Map<*, *>)?.get("kind") as? String
        if (ref?.startsWith("contact-photo:") == true) {
            val photo = PeopleActions(context).call("contacts", mapOf(
                "action" to "photo", "resource" to ref.removePrefix("contact-photo:"),
            ))
            return photo.filterKeys { it in setOf("kind", "ref", "version", "mime_type") }
        }
        val inferred = when {
            kind != null -> kind
            ref == null -> null
            ref.startsWith("emb_") -> "embedding"
            ref.matches(Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")) -> "notification"
            ':' !in ref -> "contact"
            else -> ref.substringBefore(':')
        }
        val name = when (inferred) {
            "image", "video", "frame", "audio", "thumb", "vseg", "aseg" -> "media"
            "contact" -> "contacts"
            "event", "calendar" -> "calendar_list"
            "notification" -> "notifications"
            "embedding" -> "vectors"
            else -> throw PhoneActionException("INVALID_ARGUMENT", "无法解析资源引用")
        }
        return call(context, name, mapOf("action" to "get", "resource" to input))
    }
}
