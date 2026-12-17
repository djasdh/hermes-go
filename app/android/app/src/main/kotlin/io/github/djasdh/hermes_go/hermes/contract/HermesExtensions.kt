package io.github.djasdh.hermes_go.hermes.contract

/** Desktop 原字段之外的可选扩展；未知命名空间仅保留转发，不解释为操作。 */
internal class HermesExtensions {
    private class Definition(
        val version: Int,
        val check: (Map<String, Any?>) -> Unit,
    )

    private val definitions = mutableMapOf<String, Definition>()

    init {
        register(PHONE, 1, ::checkPhone)
        register(LIVE_UPDATE, 1, ::checkLiveUpdate)
    }

    fun register(namespace: String, version: Int, check: (Map<String, Any?>) -> Unit) {
        require(validNamespace(namespace) && version > 0 && namespace !in definitions)
        definitions[namespace] = Definition(version, check)
    }

    fun capabilities(): Map<String, Int> = definitions.mapValues { it.value.version }

    /** 输出锁定版本的 Desktop HermesNotification 字段。 */
    fun desktop(input: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in STRING_FIELDS) {
            val value = input[key] ?: continue
            require(value is String) { "desktop field $key must be a string" }
            out[key] = value
        }
        input["silent"]?.let {
            require(it is Boolean) { "desktop field silent must be a boolean" }
            out["silent"] = it
        }
        input["actions"]?.let { raw ->
            require(raw is List<*>) { "desktop field actions must be a list" }
            out["actions"] = raw.map { item ->
                require(item is Map<*, *>) { "desktop action must be an object" }
                val action = LinkedHashMap<String, Any?>()
                val id = item["id"]
                val text = item["text"]
                require(id is String) { "desktop action id must be a string" }
                require(text is String) { "desktop action text must be a string" }
                action["id"] = id
                action["text"] = text
                item["activate"]?.let {
                    require(it is String) { "desktop action activate must be a string" }
                    action["activate"] = it
                }
                action
            }
        }
        return out
    }

    /** 相同定义重复写入幂等，冲突时拒绝覆盖。 */
    fun extend(
        input: Map<String, Any?>,
        namespace: String,
        version: Int,
        data: Map<String, Any?>,
    ): Map<String, Any?> {
        require(validNamespace(namespace)) { "invalid extension namespace" }
        require(version > 0) { "extension version must be positive" }
        val definition = definitions[namespace]
        if (definition != null) require(version == definition.version) { "conflicting extension version" }
        val copiedData = copyMap(data, 0)
        definition?.check(copiedData)

        val extensions = existingExtensions(input)
        val existing = extensions[namespace]
        if (existing != null) {
            val entry = existing as Map<*, *>
            val existingVersion = versionOf(entry["version"])
            val existingData = entry["data"] as Map<*, *>
            if (existingVersion != version || existingData != copiedData) {
                throw IllegalArgumentException("conflicting extension $namespace")
            }
        } else {
            extensions[namespace] = linkedMapOf("version" to version, "data" to copiedData)
        }

        val out = LinkedHashMap<String, Any?>()
        out.putAll(input)
        out["extensions"] = extensions
        return out
    }

    /** 只读取版本匹配且结构有效的数据。 */
    fun read(input: Map<String, Any?>, namespace: String): Map<String, Any?>? {
        val definition = definitions[namespace] ?: return null
        val extensions = input["extensions"] as? Map<*, *> ?: return null
        val entry = extensions[namespace] as? Map<*, *> ?: return null
        if (versionOf(entry["version"]) != definition.version) return null
        val rawData = entry["data"] as? Map<*, *> ?: return null
        return try {
            val data = copyMap(rawData, 0)
            definition.check(data)
            data
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun existingExtensions(input: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val raw = input["extensions"] ?: return out
        require(raw is Map<*, *>) { "extensions must be an object" }
        for ((key, value) in raw) {
            require(key is String && validNamespace(key)) { "invalid extension namespace" }
            require(value is Map<*, *>) { "extension $key must be an object" }
            require(value.keys.all { it is String }) { "extension keys must be strings" }
            val version = versionOf(value["version"]) ?: throw IllegalArgumentException("invalid extension version")
            val rawData = value["data"] as? Map<*, *> ?: throw IllegalArgumentException("extension data must be an object")
            val data = copyMap(rawData, 0)
            definitions[key]?.let { definition ->
                require(version == definition.version) { "conflicting extension version" }
                definition.check(data)
            }
            val entry = LinkedHashMap<String, Any?>()
            for ((field, item) in value) {
                entry[field as String] = if (field == "data") data else copyValue(item, 0)
            }
            out[key] = entry
        }
        return out
    }

    private fun checkPhone(data: Map<String, Any?>) {
        data["taskId"]?.let { require(positiveLong(it) != null) { "phone taskId must be a positive integer" } }
        data["statusRevision"]?.let { require(positiveLong(it) != null) { "phone statusRevision must be a positive integer" } }
        data["enabled"]?.let { require(it is Boolean) { "phone enabled must be a boolean" } }
        data["selected"]?.let { require(it is Boolean) { "phone selected must be a boolean" } }
        data["backgroundSlot"]?.let { require(it is Boolean) { "phone backgroundSlot must be a boolean" } }
        data["sessionId"]?.let { require(it is String) { "phone sessionId must be a string" } }
        data["paused"]?.let { require(it is Boolean) { "phone paused must be a boolean" } }
    }

    private fun checkLiveUpdate(data: Map<String, Any?>) {
        data["shortText"]?.let { require(it is String) { "live-update shortText must be a string" } }
        data["ongoing"]?.let { require(it is Boolean) { "live-update ongoing must be a boolean" } }
        data["promote"]?.let { require(it is Boolean) { "live-update promote must be a boolean" } }
        data["startedAt"]?.let { require(integralLong(it)?.let { value -> value >= 0 } == true) { "live-update startedAt must be a non-negative integer" } }
        data["percent"]?.let { raw ->
            val value = when (raw) {
                is Number -> raw.toDouble()
                else -> Double.NaN
            }
            require(value.isFinite() && value in 0.0..100.0) { "live-update percent must be between 0 and 100" }
        }
    }

    companion object {
        const val PHONE = "hermes-go.phone"
        const val LIVE_UPDATE = "hermes-go.android.live-update"
        private const val MAX_DEPTH = 32

        private val STRING_FIELDS = listOf(
            "title", "body", "kind", "sessionId", "focusSessionId", "tag", "icon", "activate", "notifyId",
        )

        private fun validNamespace(namespace: String): Boolean {
            if (namespace.isEmpty() || namespace.length > 128) return false
            if (!namespace.first().isLetterOrDigit() || !namespace.last().isLetterOrDigit()) return false
            if (".." in namespace) return false
            return namespace.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
        }

        private fun versionOf(raw: Any?): Int? {
            val value = integralLong(raw) ?: return null
            return value.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        }

        private fun integralLong(raw: Any?): Long? = when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            is Short -> raw.toLong()
            is Byte -> raw.toLong()
            else -> null
        }

        private fun positiveLong(raw: Any?): Long? = integralLong(raw)?.takeIf { it > 0 }

        private fun copyMap(raw: Map<*, *>, depth: Int): LinkedHashMap<String, Any?> {
            require(depth <= MAX_DEPTH) { "extension data is too deep" }
            val out = LinkedHashMap<String, Any?>()
            for ((key, value) in raw) {
                require(key is String) { "extension object keys must be strings" }
                out[key] = copyValue(value, depth + 1)
            }
            return out
        }

        private fun copyValue(raw: Any?, depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "extension data is too deep" }
            return when (raw) {
                null, is Boolean, is String -> raw
                is Float -> {
                    require(raw.isFinite()) { "extension number must be finite" }
                    raw
                }
                is Double -> {
                    require(raw.isFinite()) { "extension number must be finite" }
                    raw
                }
                is Number -> raw
                is Map<*, *> -> copyMap(raw, depth)
                is List<*> -> raw.map { copyValue(it, depth + 1) }
                is Array<*> -> raw.map { copyValue(it, depth + 1) }
                else -> throw IllegalArgumentException("unsupported extension value")
            }
        }
    }
}
