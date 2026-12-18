package io.github.djasdh.hermes_go.offline.actions

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** M02 结果字段在显式标注里的持久化表示；列表字段为空表示没有内容。 */
internal data class AnnotationFields(
    val isMeme: Boolean? = null,
    val visibleText: String? = null,
    val description: String? = null,
    val tone: String? = null,
    val meaning: String? = null,
    val subjects: List<String> = emptyList(),
    val actions: List<String> = emptyList(),
    val emotions: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val usage: List<String> = emptyList(),
    val aliases: List<String> = emptyList(),
    val uncertain: Boolean? = null,
    val reason: String? = null,
)

/**
 * 一条显式标注记录。
 *
 * [baseline] 是最近一次模型识别的原值；[changes] 只保存用户/Agent 显式覆盖的字段，
 * 因而重建索引或重新识别时不会丢失明确修改。[revision] 是 CAS 版本号，首次识别为 0，
 * 写操作每次成功递增。
 */
internal data class AnnotationRecord(
    val ref: String,
    val kind: String,
    val resourceVersion: String,
    val revision: Long,
    val baseline: AnnotationFields,
    val changes: Map<String, Any?>,
    val createdAt: Long,
    val updatedAt: Long,
    val modifiedBy: String?,
    val modelId: String?,
    val modelVersion: String?,
    val recognizedAt: Long?,
    val indexStatus: String,
    val indexErrorCode: String?,
    val indexError: String?,
    val vectorId: String?,
    val indexedAt: Long?,
    val spaceId: String?,
    val dimensions: Int?,
)

internal val ANNOTATION_CHANGE_KEYS: List<String> = listOf(
    "is_meme",
    "visible_text",
    "description",
    "tone",
    "meaning",
    "subjects",
    "actions",
    "emotions",
    "tags",
    "usage",
    "aliases",
    "reason",
)

private val NULLABLE_BOOL_KEYS = setOf("is_meme")
private val NULLABLE_TEXT_KEYS = setOf(
    "visible_text",
    "description",
    "tone",
    "meaning",
    "reason",
)
private val LIST_KEYS = setOf(
    "subjects",
    "actions",
    "emotions",
    "tags",
    "usage",
    "aliases",
)
private const val MAX_TEXT_LENGTH = 4_000
private const val MAX_LIST_ITEMS = 200
private const val MAX_LIST_ITEM_LENGTH = 500

/** 校验并规范化显式补丁；省略字段不在结果中，null 表示显式清除。 */
internal fun normalizeAnnotationChanges(raw: Any?): Map<String, Any?> {
    val map = raw as? Map<*, *>
        ?: throw VisionActionException("INVALID_ARGUMENT", "changes 必须是对象")
    val normalized = HashMap<String, Any?>()
    for ((rawKey, value) in map) {
        val key = rawKey as? String
            ?: throw VisionActionException("INVALID_ARGUMENT", "changes 的字段名必须是字符串")
        if (key !in ANNOTATION_CHANGE_KEYS) {
            throw VisionActionException("INVALID_ARGUMENT", "不支持的标注字段：$key")
        }
        normalized[key] = normalizeChangeValue(key, value)
    }
    val ordered = LinkedHashMap<String, Any?>()
    for (key in ANNOTATION_CHANGE_KEYS) {
        if (normalized.containsKey(key)) ordered[key] = normalized[key]
    }
    return ordered
}

private fun normalizeChangeValue(key: String, value: Any?): Any? = when (key) {
    in NULLABLE_BOOL_KEYS -> when (value) {
        null -> null
        is Boolean -> value
        else -> throw VisionActionException("INVALID_ARGUMENT", "$key 必须是布尔值或 null")
    }
    in NULLABLE_TEXT_KEYS -> when (value) {
        null -> null
        is String -> {
            val trimmed = value.trim()
            if (trimmed.length > MAX_TEXT_LENGTH) {
                throw VisionActionException("INVALID_ARGUMENT", "$key 超过长度上限")
            }
            trimmed.ifEmpty { null }
        }
        else -> throw VisionActionException("INVALID_ARGUMENT", "$key 必须是字符串或 null")
    }
    in LIST_KEYS -> when (value) {
        null -> emptyList<String>()
        is List<*> -> normalizeStringList(key, value)
        is Array<*> -> normalizeStringList(key, value.toList())
        else -> throw VisionActionException("INVALID_ARGUMENT", "$key 必须是字符串数组或 null")
    }
    else -> throw VisionActionException("INVALID_ARGUMENT", "不支持的标注字段：$key")
}

private fun normalizeStringList(key: String, values: List<*>): List<String> {
    if (values.size > MAX_LIST_ITEMS) {
        throw VisionActionException("INVALID_ARGUMENT", "$key 条目数超过上限")
    }
    val result = LinkedHashSet<String>()
    for (item in values) {
        val text = item as? String
            ?: throw VisionActionException("INVALID_ARGUMENT", "$key 的每一项必须是字符串")
        val trimmed = text.trim()
        if (trimmed.length > MAX_LIST_ITEM_LENGTH) {
            throw VisionActionException("INVALID_ARGUMENT", "$key 条目超过长度上限")
        }
        if (trimmed.isNotEmpty()) result.add(trimmed)
    }
    return result.toList()
}

/** 把显式覆盖应用到基线字段，得到当前生效值。 */
internal fun applyAnnotationChanges(
    baseline: AnnotationFields,
    changes: Map<String, Any?>,
): AnnotationFields {
    var fields = baseline
    for ((key, value) in changes) {
        fields = when (key) {
            "is_meme" -> fields.copy(isMeme = value as? Boolean)
            "visible_text" -> fields.copy(visibleText = value as? String)
            "description" -> fields.copy(description = value as? String)
            "tone" -> fields.copy(tone = value as? String)
            "meaning" -> fields.copy(meaning = value as? String)
            "subjects" -> fields.copy(subjects = stringList(value))
            "actions" -> fields.copy(actions = stringList(value))
            "emotions" -> fields.copy(emotions = stringList(value))
            "tags" -> fields.copy(tags = stringList(value))
            "usage" -> fields.copy(usage = stringList(value))
            "aliases" -> fields.copy(aliases = stringList(value))
            "reason" -> fields.copy(reason = value as? String)
            else -> fields
        }
    }
    return fields
}

private fun stringList(value: Any?): List<String> =
    (value as? List<*>)?.mapNotNull { it as? String } ?: emptyList()

/** 合并旧补丁与新补丁；新补丁中的字段覆盖旧值，其余显式修改保留。 */
internal fun mergeAnnotationChanges(
    existing: Map<String, Any?>,
    incoming: Map<String, Any?>,
): Map<String, Any?> {
    val merged = LinkedHashMap<String, Any?>()
    for (key in ANNOTATION_CHANGE_KEYS) {
        if (incoming.containsKey(key)) {
            merged[key] = incoming[key]
        } else if (existing.containsKey(key)) {
            merged[key] = existing[key]
        }
    }
    return merged
}

/** 只保存显式标注的私有 JSON 文件存储；每次调用重新读取，支持新实例/重启回读。 */
internal class AnnotationStore(private val file: File) {
    private companion object { val lock = Any() }

    fun get(ref: String): AnnotationRecord? = synchronized(lock) {
        load()[ref]
    }

    fun all(): Map<String, AnnotationRecord> = synchronized(lock) {
        val loaded = load()
        LinkedHashMap(loaded)
    }

    fun <T> transaction(block: (MutableMap<String, AnnotationRecord>) -> T): T = synchronized(lock) {
        val records = load()
        val result = block(records)
        save(records)
        result
    }

    private fun load(): LinkedHashMap<String, AnnotationRecord> {
        val records = LinkedHashMap<String, AnnotationRecord>()
        if (!file.exists()) return records
        if (file.isDirectory) {
            throw VisionActionException("STORAGE_ERROR", "标注存储路径是目录：${file.path}")
        }
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (error: SecurityException) {
            throw VisionActionException("PERMISSION_DENIED", "无权读取标注存储", cause = error)
        } catch (error: IOException) {
            throw VisionActionException("STORAGE_ERROR", "读取标注存储失败", cause = error)
        }
        if (text.isBlank()) return records
        val root = try {
            JSONObject(text)
        } catch (error: JSONException) {
            throw VisionActionException("STORAGE_ERROR", "标注存储已损坏", cause = error)
        }
        val values = root.optJSONObject("records") ?: return records
        val keys = values.keys()
        while (keys.hasNext()) {
            val ref = keys.next()
            val record = try {
                parseRecord(ref, values.getJSONObject(ref))
            } catch (error: JSONException) {
                throw VisionActionException("STORAGE_ERROR", "标注记录损坏：$ref", cause = error)
            }
            records[ref] = record
        }
        return records
    }

    private fun save(records: Map<String, AnnotationRecord>) {
        val root = JSONObject()
        try {
            root.put("version", 1)
            val body = JSONObject()
            for ((ref, record) in records) body.put(ref, writeRecord(record))
            root.put("records", body)
        } catch (error: JSONException) {
            throw VisionActionException("STORAGE_ERROR", "序列化标注失败", cause = error)
        }
        val parent = file.absoluteFile.parentFile
        try {
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw VisionActionException("STORAGE_ERROR", "无法创建标注存储目录：${parent.path}")
            }
            val temp = File(parent, file.name + ".tmp")
            temp.writeText(root.toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                if (file.exists() && !file.delete()) {
                    temp.delete()
                    throw VisionActionException("STORAGE_ERROR", "无法替换标注存储：${file.path}")
                }
                if (!temp.renameTo(file)) {
                    temp.delete()
                    throw VisionActionException("STORAGE_ERROR", "无法写入标注存储：${file.path}")
                }
            }
        } catch (error: VisionActionException) {
            throw error
        } catch (error: SecurityException) {
            throw VisionActionException("PERMISSION_DENIED", "无权写入标注存储", cause = error)
        } catch (error: IOException) {
            throw VisionActionException("STORAGE_ERROR", "写入标注存储失败", cause = error)
        }
    }

    private fun writeRecord(record: AnnotationRecord): JSONObject = JSONObject().apply {
        put("ref", record.ref)
        put("kind", record.kind)
        put("resource_version", record.resourceVersion)
        put("revision", record.revision)
        put("baseline", writeFields(record.baseline))
        put("changes", writeChanges(record.changes))
        put("created_at", record.createdAt)
        put("updated_at", record.updatedAt)
        putNullable("modified_by", record.modifiedBy)
        putNullable("model_id", record.modelId)
        putNullable("model_version", record.modelVersion)
        putNullable("recognized_at", record.recognizedAt)
        put("index_status", record.indexStatus)
        putNullable("index_error_code", record.indexErrorCode)
        putNullable("index_error", record.indexError)
        putNullable("vector_id", record.vectorId)
        putNullable("indexed_at", record.indexedAt)
        putNullable("space_id", record.spaceId)
        putNullable("dimensions", record.dimensions)
    }

    private fun parseRecord(ref: String, json: JSONObject): AnnotationRecord = AnnotationRecord(
        ref = json.optString("ref", ref).ifBlank { ref },
        kind = json.optString("kind", ""),
        resourceVersion = json.optString("resource_version", ""),
        revision = json.getLong("revision"),
        baseline = parseFields(json.optJSONObject("baseline") ?: JSONObject()),
        changes = parseChanges(json.optJSONObject("changes") ?: JSONObject()),
        createdAt = json.getLong("created_at"),
        updatedAt = json.getLong("updated_at"),
        modifiedBy = json.nullableString("modified_by"),
        modelId = json.nullableString("model_id"),
        modelVersion = json.nullableString("model_version"),
        recognizedAt = json.nullableLong("recognized_at"),
        indexStatus = json.optString("index_status", "not_indexed"),
        indexErrorCode = json.nullableString("index_error_code"),
        indexError = json.nullableString("index_error"),
        vectorId = json.nullableString("vector_id"),
        indexedAt = json.nullableLong("indexed_at"),
        spaceId = json.nullableString("space_id"),
        dimensions = json.nullableLong("dimensions")?.toInt(),
    )

    private fun writeFields(fields: AnnotationFields): JSONObject = JSONObject().apply {
        putNullable("is_meme", fields.isMeme)
        putNullable("visible_text", fields.visibleText)
        putNullable("description", fields.description)
        putNullable("tone", fields.tone)
        putNullable("meaning", fields.meaning)
        put("subjects", JSONArray(fields.subjects))
        put("actions", JSONArray(fields.actions))
        put("emotions", JSONArray(fields.emotions))
        put("tags", JSONArray(fields.tags))
        put("usage", JSONArray(fields.usage))
        put("aliases", JSONArray(fields.aliases))
        putNullable("uncertain", fields.uncertain)
        putNullable("reason", fields.reason)
    }

    private fun parseFields(json: JSONObject): AnnotationFields = AnnotationFields(
        isMeme = json.nullableBoolean("is_meme"),
        visibleText = json.nullableString("visible_text"),
        description = json.nullableString("description"),
        tone = json.nullableString("tone"),
        meaning = json.nullableString("meaning"),
        subjects = json.stringList("subjects"),
        actions = json.stringList("actions"),
        emotions = json.stringList("emotions"),
        tags = json.stringList("tags"),
        usage = json.stringList("usage"),
        aliases = json.stringList("aliases"),
        uncertain = json.nullableBoolean("uncertain"),
        reason = json.nullableString("reason"),
    )

    private fun writeChanges(changes: Map<String, Any?>): JSONObject {
        val json = JSONObject()
        for (key in ANNOTATION_CHANGE_KEYS) {
            if (!changes.containsKey(key)) continue
            val value = changes[key]
            when (value) {
                null -> json.put(key, JSONObject.NULL)
                is Boolean -> json.put(key, value)
                is String -> json.put(key, value)
                is List<*> -> json.put(key, JSONArray(value))
                else -> throw VisionActionException("STORAGE_ERROR", "无法序列化标注字段：$key")
            }
        }
        return json
    }

    private fun parseChanges(json: JSONObject): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        for (key in ANNOTATION_CHANGE_KEYS) {
            if (!json.has(key)) continue
            if (json.isNull(key)) {
                result[key] = if (key in LIST_KEYS) emptyList<String>() else null
            } else {
                result[key] = when (key) {
                    in NULLABLE_BOOL_KEYS -> json.getBoolean(key)
                    in NULLABLE_TEXT_KEYS -> json.getString(key)
                    in LIST_KEYS -> {
                        val array = json.getJSONArray(key)
                        buildList {
                            for (index in 0 until array.length()) add(array.getString(index))
                        }
                    }
                    else -> continue
                }
            }
        }
        return result
    }

    private fun JSONObject.putNullable(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }

    private fun JSONObject.nullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key, "").ifEmpty { null }

    private fun JSONObject.nullableBoolean(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else optBoolean(key)

    private fun JSONObject.nullableLong(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONObject.stringList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val array = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) add(array.optString(index, ""))
        }.filter { it.isNotEmpty() }
    }
}
