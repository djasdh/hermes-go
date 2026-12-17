package io.github.djasdh.hermes_go.hermes.phone

/** 消费 PhoneControl 的递增快照。只按真实会话和任务编号关联，不能用界面选中项推断归属。 */
internal class PhoneExtension {
    private class Snapshot(
        val revision: Long,
        val enabled: Boolean?,
        val selectedTaskId: Long?,
        val background: Map<String, Any?>,
        val tasks: List<Map<String, Any?>>,
    )

    private val lock = Any()
    private var current: Snapshot? = null

    fun accept(status: Map<String, Any?>): Boolean {
        val revision = positiveLong(status["statusRevision"]) ?: return false
        synchronized(lock) {
            val previous = current
            if (previous != null && revision <= previous.revision) return false
            current = Snapshot(
                revision = revision,
                enabled = status["enabled"] as? Boolean,
                selectedTaskId = positiveLong(status["selectedTaskId"]),
                background = (status["background"] as? Map<*, *>).let { mapOf("mode" to (it?.get("mode") as? String), "ready" to (it?.get("ready") == true)) },
                tasks = taskMaps(status),
            )
            return true
        }
    }

    fun forSession(sessionId: String): PhoneView? {
        if (sessionId.isBlank()) return null
        val snapshot = synchronized(lock) { current } ?: return null
        val task = snapshot.tasks
            .asSequence()
            .filter { it["sessionId"] == sessionId }
            .filter { it["active"] == true }
            .filter { it["retiring"] != true && it["stopped"] != true && it["finishing"] != true }
            .mapNotNull { map ->
                val id = positiveLong(map["id"]) ?: return@mapNotNull null
                id to map
            }
            .maxByOrNull { it.first }
            ?.second
            ?: return null
        return view(snapshot, task)
    }

    fun reset() {
        synchronized(lock) { current = null }
    }

    private fun view(snapshot: Snapshot, task: Map<String, Any?>): PhoneView {
        val taskId = positiveLong(task["id"])!!
        val paused = task["paused"] == true
        val background = task["backgroundSlot"] == true ||
            task["parkedDisplay"] is Map<*, *> ||
            task["waitingForScreen"] == "background"
        val actions = buildList {
            add(if (paused) "resume" else "pause")
            add("stop")
            if (task["backgroundSlot"] == true && snapshot.enabled == true) add("takeover")
        }
        val app = safeText(task["app"])
        val label = buildString {
            append(if (background) "后台屏" else "主屏")
            if (app != null) {
                append(" · ")
                append(app)
            }
        }
        val data = LinkedHashMap<String, Any?>()
        for (key in listOf("sessionId", "runId", "waitingForScreen")) {
            (task[key] as? String)?.let { data[key] = it }
        }
        data["app"] = app
        data["paused"] = paused
        data["active"] = true
        data["screen"] = if (background) "background" else "main"
        data["waitingForApp"] = copyValue(task["waitingForApp"])
        data["taskId"] = taskId
        data["statusRevision"] = snapshot.revision
        data["enabled"] = snapshot.enabled
        data["selected"] = snapshot.selectedTaskId == taskId
        data["backgroundSlot"] = background
        data["background"] = copyValue(snapshot.background)
        return PhoneView(
            taskId = taskId,
            paused = paused,
            label = label,
            data = data,
            actions = actions.toList(),
        )
    }

    private fun taskMaps(status: Map<String, Any?>): List<Map<String, Any?>> {
        val protocol = status["taskProtocol"]
        if (protocol != null && positiveLong(protocol) != 1L) return emptyList()
        val raw = status["tasks"] as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val copied = LinkedHashMap<String, Any?>()
            for ((key, value) in map) if (key is String) copied[key] = value
            (map["waitingForApp"] as? Map<*, *>)?.let {
                copied["waitingForApp"] = mapOf("kind" to (it["kind"] as? String), "packageName" to (it["packageName"] as? String))
            } ?: copied.remove("waitingForApp")
            copied
        }
    }
}

internal data class PhoneView(
    val taskId: Long,
    val paused: Boolean,
    val label: String,
    val data: Map<String, Any?>,
    val actions: List<String>,
)

private fun positiveLong(raw: Any?): Long? {
    val value = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        else -> return null
    }
    return value.takeIf { it > 0L }
}

/** 避免展示组件修改已接收的快照。 */
private fun copyValue(value: Any?): Any? = when (value) {
    null, is String, is Boolean, is Long, is Int, is Short, is Byte, is Double, is Float -> value
    is Map<*, *> -> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, item) in value) if (key is String) out[key] = copyValue(item)
        out
    }
    is Iterable<*> -> value.map(::copyValue)
    is Array<*> -> value.map(::copyValue)
    else -> value.toString()
}

/** 应用名限制为单行。 */
private fun safeText(raw: Any?): String? {
    val text = raw as? String ?: return null
    val cleaned = buildString {
        var pendingSpace = false
        for (ch in text) {
            if (ch.isWhitespace() || Character.isISOControl(ch)) {
                if (!pendingSpace && isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) append(' ')
                pendingSpace = false
                append(ch)
            }
        }
    }.trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length <= 80) cleaned else cleaned.take(79).dropLastWhile { it.isHighSurrogate() } + "…"
}
