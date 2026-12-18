package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.audio.AudioErrorCode
import io.github.djasdh.hermes_go.offline.audio.AudioExtractionException
import io.github.djasdh.hermes_go.offline.frames.FrameException
import io.github.djasdh.hermes_go.offline.media.MediaDecodeException
import io.github.djasdh.hermes_go.offline.media.MediaException
import io.github.djasdh.hermes_go.offline.media.MediaInvalidArgumentException
import io.github.djasdh.hermes_go.offline.media.MediaNotFoundException
import io.github.djasdh.hermes_go.offline.media.MediaPermissionDeniedException
import io.github.djasdh.hermes_go.offline.media.MediaUnavailableException
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.MemeModelInfo
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionConfig
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionOptions
import io.github.djasdh.hermes_go.offline.models.MemeRecognitionResult
import io.github.djasdh.hermes_go.offline.models.MemeRecognizer
import io.github.djasdh.hermes_go.offline.models.OfflineModelException
import io.github.djasdh.hermes_go.offline.vectors.DimensionConflictException
import io.github.djasdh.hermes_go.offline.vectors.InvalidVectorArgumentException
import io.github.djasdh.hermes_go.offline.vectors.NonFiniteVectorException
import io.github.djasdh.hermes_go.offline.vectors.VectorDatabaseException
import io.github.djasdh.hermes_go.offline.vectors.VectorDecodingException
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorPermissionException
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorRules
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import io.github.djasdh.hermes_go.offline.vectors.ZeroVectorException
import java.io.File
import java.lang.reflect.InvocationTargetException

/** 视觉与标注动作的结构化失败；[code] 与返回契约里的错误码一致。 */
class VisionActionException(
    val code: String,
    message: String,
    val details: Any? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "code" to code,
        "message" to message.orEmpty(),
        "details" to details,
    )
}

internal data class ResolvedResource(
    val kind: String,
    val ref: String,
    val version: String,
)

/**
 * 视觉与显式标注入口。
 *
 * 组名为 `vision`（describe / extract_text / recognize_meme / analyze）与
 * `annotation`（get / update / delete / reset / rebuild）。所有操作的首个对象参数为
 * `resource`，接受字符串或 `{kind, ref, version}` 快照；返回值直接是 snake_case Map。
 */
class VisionActions private constructor(private val delegate: VisionActionDelegate) {
    constructor(context: Context) : this(VisionActionDelegate(androidVisionDependencies(context)))

    internal constructor(dependencies: VisionDependencies) : this(VisionActionDelegate(dependencies))

    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = delegate.call(name, args)
}

internal interface VisionModelSession : AutoCloseable {
    val info: MemeModelInfo
    fun recognize(input: ImageInput, options: MemeRecognitionOptions): MemeRecognitionResult
}

internal fun interface VisionModelOpener {
    fun open(path: String, threads: Int?, maxOutputTokens: Int?): VisionModelSession
}

internal interface VisionVectorIndex {
    fun find(sourceId: String): VectorRecord?
    fun replace(record: VectorRecord)
    fun delete(sourceId: String): Boolean
}

internal data class VisionDependencies(
    val resolveResource: (Any?) -> ResolvedResource,
    val loadImage: (Any?) -> ImageInput,
    val embedText: (String) -> VectorRecord,
    val vectorIndex: VisionVectorIndex,
    val resolveModelPath: (String?) -> String,
    val openModel: (String, Int?, Int?) -> VisionModelSession,
    val annotationStore: AnnotationStore,
    val clock: () -> Long = System::currentTimeMillis,
)

private const val ANNOTATION_SOURCE_TYPE = "annotation"
private const val MODEL_ACTOR = "model"
private const val DEFAULT_MODIFIED_BY = "user"
private const val MAX_THREADS = 128
private const val MAX_OUTPUT_TOKENS = 65_536

private val VISION_ACTIONS = setOf("describe", "extract_text", "recognize_meme", "analyze")
private val ANNOTATION_ACTIONS = setOf("get", "update", "delete", "reset", "rebuild", "reindex")
private val VISION_ARGS = setOf(
    "action",
    "resource",
    "language",
    "model_path",
    "threads",
    "max_output_tokens",
    "extract_text",
    "describe_image",
    "analyze_emotion",
    "analyze_meaning",
    "generate_tags",
)
private val ANNOTATION_ARGS = setOf(
    "action",
    "resource",
    "expected_revision",
    "changes",
    "modified_by",
)

internal class VisionActionDelegate(private val deps: VisionDependencies) {
    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = try {
        val (group, action) = parseGroup(name, args)
        when (group) {
            "vision" -> {
                validateArgs(args, VISION_ARGS)
                if (action !in VISION_ACTIONS) {
                    throw VisionActionException("INVALID_ARGUMENT", "不支持的视觉动作：$action")
                }
                handleVision(action, args)
            }
            "annotation" -> {
                validateArgs(args, ANNOTATION_ARGS)
                if (action !in ANNOTATION_ACTIONS) {
                    throw VisionActionException("INVALID_ARGUMENT", "不支持的标注动作：$action")
                }
                handleAnnotation(action, args)
            }
            else -> throw VisionActionException("INVALID_ARGUMENT", "未知动作组：$group")
        }
    } catch (error: VisionActionException) {
        throw error
    } catch (error: Exception) {
        throw toActionException(error)
    }

    private fun parseGroup(name: String, args: Map<String, Any?>): Pair<String, String> {
        val trimmed = name.trim()
        if (trimmed == "vision" || trimmed == "annotation") {
            val action = args["action"] as? String
            if (action.isNullOrBlank()) {
                throw VisionActionException("INVALID_ARGUMENT", "缺少必填字段：action")
            }
            return trimmed to action.trim()
        }
        val separator = trimmed.indexOf('.')
        if (separator > 0 && separator < trimmed.lastIndex) {
            val group = trimmed.substring(0, separator)
            val action = trimmed.substring(separator + 1).trim()
            if (group == "vision" || group == "annotation") {
                val explicit = args["action"]
                if (explicit != null && (explicit as? String) != action) {
                    throw VisionActionException("INVALID_ARGUMENT", "action 与动作名不一致")
                }
                return group to action
            }
        }
        throw VisionActionException("INVALID_ARGUMENT", "未知动作组：$name")
    }

    private fun validateArgs(args: Map<String, Any?>, allowed: Set<String>) {
        for (key in args.keys) {
            if (key !in allowed) {
                throw VisionActionException("INVALID_ARGUMENT", "不接受的字段：$key")
            }
        }
    }

    private fun requireResourceArg(args: Map<String, Any?>): Any {
        if (!args.containsKey("resource")) {
            throw VisionActionException("INVALID_ARGUMENT", "缺少必填字段：resource")
        }
        val value = args["resource"]
            ?: throw VisionActionException("INVALID_ARGUMENT", "resource 不能为空")
        if (value is String && value.isBlank()) {
            throw VisionActionException("INVALID_ARGUMENT", "resource 不能为空白")
        }
        if (value !is String && value !is Map<*, *>) {
            throw VisionActionException("INVALID_ARGUMENT", "resource 必须是字符串或资源快照对象")
        }
        return value
    }

    private fun resolve(resource: Any): ResolvedResource = try {
        deps.resolveResource(resource)
    } catch (error: VisionActionException) {
        throw error
    } catch (error: Exception) {
        throw toActionException(error)
    }

    private fun handleVision(action: String, args: Map<String, Any?>): Map<String, Any?> {
        val resourceInput = requireResourceArg(args)
        val resolved = resolve(resourceInput)
        if (resolved.kind != "image") {
            throw VisionActionException("INVALID_ARGUMENT", "视觉识别仅支持图片资源：${resolved.kind}")
        }
        val image = try {
            deps.loadImage(resourceInput)
        } catch (error: VisionActionException) {
            throw error
        } catch (error: Exception) {
            throw toActionException(error)
        }
        val options = buildOptions(action, args)
        val requestedPath = optionalStringArg(args, "model_path")
        if (args.containsKey("model_path") && args["model_path"] != null && requestedPath.isNullOrBlank()) {
            throw VisionActionException("INVALID_ARGUMENT", "model_path 不能为空白")
        }
        val threads = optionalIntArg(args, "threads", 1, MAX_THREADS)
        val maxOutputTokens = optionalIntArg(args, "max_output_tokens", 1, MAX_OUTPUT_TOKENS)
        val path = try {
            deps.resolveModelPath(requestedPath)
        } catch (error: VisionActionException) {
            throw error
        } catch (error: Exception) {
            throw toActionException(error)
        }
        val session = try {
            deps.openModel(path, threads, maxOutputTokens)
        } catch (error: VisionActionException) {
            throw error
        } catch (error: Exception) {
            throw toActionException(error)
        }
        try {
            val info = session.info
            if ("image" !in info.capabilities) {
                throw VisionActionException("MODEL_UNAVAILABLE", "模型不支持图片输入")
            }
            val result = try {
                session.recognize(image, options)
            } catch (error: VisionActionException) {
                throw error
            } catch (error: Exception) {
                throw toActionException(error)
            }
            val now = deps.clock()
            val record = persistRecognition(resolved, result, info, now)
            return recognitionResultMap(action, resolved, result, info, record)
        } finally {
            try {
                session.close()
            } catch (_: Exception) {
                // 释放失败不覆盖识别结果或主失败。
            }
        }
    }

    private fun buildOptions(action: String, args: Map<String, Any?>): MemeRecognitionOptions {
        val base = when (action) {
            "describe" -> MemeRecognitionOptions(
                extractText = false,
                describeImage = true,
                analyzeEmotion = false,
                analyzeMeaning = false,
                generateTags = false,
            )
            "extract_text" -> MemeRecognitionOptions(
                extractText = true,
                describeImage = false,
                analyzeEmotion = false,
                analyzeMeaning = false,
                generateTags = false,
            )
            else -> MemeRecognitionOptions()
        }
        val language = optionalStringArg(args, "language")?.also {
            if (it.isBlank()) throw VisionActionException("INVALID_ARGUMENT", "language 不能为空白")
        } ?: base.language
        return base.copy(
            language = language,
            extractText = optionalBoolArg(args, "extract_text") ?: base.extractText,
            describeImage = optionalBoolArg(args, "describe_image") ?: base.describeImage,
            analyzeEmotion = optionalBoolArg(args, "analyze_emotion") ?: base.analyzeEmotion,
            analyzeMeaning = optionalBoolArg(args, "analyze_meaning") ?: base.analyzeMeaning,
            generateTags = optionalBoolArg(args, "generate_tags") ?: base.generateTags,
        )
    }

    private fun persistRecognition(
        resolved: ResolvedResource,
        result: MemeRecognitionResult,
        info: MemeModelInfo,
        now: Long,
    ): AnnotationRecord {
        val baseline = fieldsFromResult(result)
        return deps.annotationStore.transaction { records ->
            val existing = records[resolved.ref]
            var record = if (existing == null) {
                AnnotationRecord(
                    ref = resolved.ref,
                    kind = resolved.kind,
                    resourceVersion = resolved.version,
                    revision = 0L,
                    baseline = baseline,
                    changes = emptyMap(),
                    createdAt = now,
                    updatedAt = now,
                    modifiedBy = MODEL_ACTOR,
                    modelId = info.modelId,
                    modelVersion = info.version,
                    recognizedAt = now,
                    indexStatus = "not_indexed",
                    indexErrorCode = null,
                    indexError = null,
                    vectorId = null,
                    indexedAt = null,
                    spaceId = null,
                    dimensions = null,
                )
            } else {
                val versionChanged = resourceChanged(existing, resolved.version)
                val storedVersion = resolved.version.ifBlank { existing.resourceVersion }
                val changed = existing.kind != resolved.kind ||
                    existing.resourceVersion != storedVersion ||
                    existing.baseline != baseline ||
                    existing.modelId != info.modelId ||
                    existing.modelVersion != info.version ||
                    versionChanged
                existing.copy(
                    kind = resolved.kind,
                    resourceVersion = storedVersion,
                    baseline = baseline,
                    revision = if (changed) existing.revision + 1 else existing.revision,
                    updatedAt = if (changed) now else existing.updatedAt,
                    modifiedBy = if (changed) MODEL_ACTOR else existing.modifiedBy,
                    modelId = info.modelId,
                    modelVersion = info.version,
                    recognizedAt = now,
                )
            }
            record = indexRecord(record)
            records[resolved.ref] = record
            record
        }
    }

    private fun handleAnnotation(action: String, args: Map<String, Any?>): Map<String, Any?> = when (action) {
        "get" -> {
            val resolved = resolve(requireResourceArg(args))
            getAnnotation(resolved)
        }
        "update" -> {
            val resolved = resolve(requireResourceArg(args))
            updateAnnotation(resolved, args)
        }
        "delete" -> {
            val resolved = resolve(requireResourceArg(args))
            deleteAnnotation(resolved, args)
        }
        "reset" -> {
            val resolved = resolve(requireResourceArg(args))
            resetAnnotation(resolved, args)
        }
        "rebuild", "reindex" -> {
            if (args.containsKey("resource")) {
                val resolved = resolve(requireResourceArg(args))
                rebuildAnnotation(resolved, args)
            } else {
                rebuildAllAnnotations()
            }
        }
        else -> throw VisionActionException("INVALID_ARGUMENT", "不支持的标注动作：$action")
    }

    private fun getAnnotation(resolved: ResolvedResource): Map<String, Any?> {
        val record = deps.annotationStore.get(resolved.ref) ?: return emptyAnnotationMap(resolved)
        val changed = resourceChanged(record, resolved.version)
        return recordToMap(record, resolved, changed)
    }

    private fun updateAnnotation(resolved: ResolvedResource, args: Map<String, Any?>): Map<String, Any?> {
        val expected = requireRevision(args, "expected_revision")
        if (!args.containsKey("changes")) {
            throw VisionActionException("INVALID_ARGUMENT", "缺少必填字段：changes")
        }
        val changes = normalizeAnnotationChanges(args["changes"])
        val modifiedBy = optionalModifiedBy(args) ?: DEFAULT_MODIFIED_BY
        if (changes.isEmpty()) {
            val existing = deps.annotationStore.get(resolved.ref)
            val current = existing?.revision ?: 0L
            if (expected != current) throw revisionConflict(expected, current)
            if (existing == null) return emptyAnnotationMap(resolved)
            return recordToMap(existing, resolved, resourceChanged(existing, resolved.version))
        }
        val saved = deps.annotationStore.transaction { records ->
            val existing = records[resolved.ref]
            val current = existing?.revision ?: 0L
            if (expected != current) throw revisionConflict(expected, current)
            if (existing != null && resourceChanged(existing, resolved.version)) {
                throw VisionActionException(
                    "RESOURCE_CHANGED",
                    "资源已变化，请重新识别后再修改显式标注",
                    details = linkedMapOf(
                        "resource_version" to existing.resourceVersion,
                        "current_resource_version" to resolved.version,
                    ),
                )
            }
            val now = deps.clock()
            val merged = mergeAnnotationChanges(existing?.changes ?: emptyMap(), changes)
            var record = if (existing == null) {
                AnnotationRecord(
                    ref = resolved.ref,
                    kind = resolved.kind,
                    resourceVersion = resolved.version,
                    revision = 1L,
                    baseline = AnnotationFields(),
                    changes = merged,
                    createdAt = now,
                    updatedAt = now,
                    modifiedBy = modifiedBy,
                    modelId = null,
                    modelVersion = null,
                    recognizedAt = null,
                    indexStatus = "not_indexed",
                    indexErrorCode = null,
                    indexError = null,
                    vectorId = null,
                    indexedAt = null,
                    spaceId = null,
                    dimensions = null,
                )
            } else {
                existing.copy(
                    kind = resolved.kind,
                    resourceVersion = resolved.version.ifBlank { existing.resourceVersion },
                    changes = merged,
                    revision = existing.revision + 1,
                    updatedAt = now,
                    modifiedBy = modifiedBy,
                )
            }
            record = indexRecord(record)
            records[resolved.ref] = record
            record
        }
        return recordToMap(saved, resolved, false)
    }

    private fun resetAnnotation(resolved: ResolvedResource, args: Map<String, Any?>): Map<String, Any?> {
        val expected = requireRevision(args, "expected_revision")
        val modifiedBy = optionalModifiedBy(args) ?: DEFAULT_MODIFIED_BY
        val saved: AnnotationRecord? = deps.annotationStore.transaction { records ->
            val existing = records[resolved.ref]
            if (existing == null) {
                if (expected != 0L) throw revisionConflict(expected, 0L)
                null
            } else {
                if (expected != existing.revision) throw revisionConflict(expected, existing.revision)
                if (resourceChanged(existing, resolved.version)) {
                    throw VisionActionException(
                        "RESOURCE_CHANGED",
                        "资源已变化，请重新识别后再恢复基线",
                        details = linkedMapOf(
                            "resource_version" to existing.resourceVersion,
                            "current_resource_version" to resolved.version,
                        ),
                    )
                }
                val now = deps.clock()
                var record = existing.copy(
                    changes = emptyMap(),
                    revision = existing.revision + 1,
                    updatedAt = now,
                    modifiedBy = modifiedBy,
                )
                record = indexRecord(record)
                records[resolved.ref] = record
                record
            }
        }
        val out = if (saved == null) emptyAnnotationMap(resolved) else recordToMap(saved, resolved, false)
        out["reset"] = true
        return out
    }

    private fun deleteAnnotation(resolved: ResolvedResource, args: Map<String, Any?>): Map<String, Any?> {
        val expected = if (args.containsKey("expected_revision")) {
            requireRevision(args, "expected_revision")
        } else {
            null
        }
        var oldRevision = 0L
        var deleted = false
        deps.annotationStore.transaction { records ->
            val existing = records[resolved.ref]
            val current = existing?.revision ?: 0L
            if (expected != null && expected != current) throw revisionConflict(expected, current)
            if (existing != null) {
                records.remove(resolved.ref)
                oldRevision = existing.revision
                deleted = true
            }
        }
        var vectorDeleted = false
        var status = "not_indexed"
        var errorCode: String? = null
        var errorMessage: String? = null
        try {
            vectorDeleted = deps.vectorIndex.delete(resolved.ref)
        } catch (error: Exception) {
            val failure = classifyIndexFailure(error)
            status = failure.status
            errorCode = failure.code
            errorMessage = failure.message
        }
        return linkedMapOf(
            "kind" to resolved.kind,
            "ref" to resolved.ref,
            "resource_version" to resolved.version,
            "resource" to resourceMap(resolved),
            "deleted" to deleted,
            "revision" to oldRevision,
            "vector_deleted" to vectorDeleted,
            "index_status" to status,
            "indexed" to false,
            "index_error" to errorMessage,
            "index_error_code" to errorCode,
        )
    }

    private fun rebuildAnnotation(resolved: ResolvedResource, args: Map<String, Any?>): Map<String, Any?> {
        val expected = if (args.containsKey("expected_revision")) {
            requireRevision(args, "expected_revision")
        } else {
            null
        }
        val modifiedBy = optionalModifiedBy(args) ?: DEFAULT_MODIFIED_BY
        val saved: AnnotationRecord? = deps.annotationStore.transaction { records ->
            val existing = records[resolved.ref]
            if (existing == null) {
                if (expected != null && expected != 0L) throw revisionConflict(expected, 0L)
                null
            } else {
                if (expected != null && expected != existing.revision) {
                    throw revisionConflict(expected, existing.revision)
                }
                val versionChanged = resourceChanged(existing, resolved.version)
                val now = deps.clock()
                var record = existing.copy(
                    kind = resolved.kind,
                    resourceVersion = resolved.version.ifBlank { existing.resourceVersion },
                    revision = if (versionChanged) existing.revision + 1 else existing.revision,
                    updatedAt = if (versionChanged) now else existing.updatedAt,
                    modifiedBy = if (versionChanged) modifiedBy else existing.modifiedBy,
                )
                record = indexRecord(record)
                records[resolved.ref] = record
                record
            }
        }
        val out = if (saved == null) {
            emptyAnnotationMap(resolved)
        } else {
            recordToMap(saved, resolved, false)
        }
        out["rebuilt"] = saved != null
        out["reindexed"] = saved != null && saved.indexStatus == "indexed"
        return out
    }

    private fun rebuildAllAnnotations(): Map<String, Any?> {
        val updated = deps.annotationStore.transaction { records ->
            val keys = records.keys.toList()
            val results = ArrayList<AnnotationRecord>()
            for (key in keys) {
                val existing = records[key] ?: continue
                val indexed = indexRecord(existing)
                records[key] = indexed
                results += indexed
            }
            results.toList()
        }
        val indexedCount = updated.count { it.indexStatus == "indexed" }
        val pendingCount = updated.count { it.indexStatus == "pending_model" }
        val failedCount = updated.count { it.indexStatus == "failed" }
        val status = when {
            updated.isEmpty() -> "not_indexed"
            indexedCount == updated.size -> "indexed"
            pendingCount > 0 -> "pending_model"
            failedCount > 0 -> "failed"
            else -> updated.last().indexStatus
        }
        return linkedMapOf(
            "rebuilt" to updated.size.toLong(),
            "total" to updated.size.toLong(),
            "indexed_count" to indexedCount.toLong(),
            "pending_model_count" to pendingCount.toLong(),
            "failed_count" to failedCount.toLong(),
            "index_status" to status,
            "items" to updated.map { record ->
                recordToMap(
                    record,
                    ResolvedResource(record.kind, record.ref, record.resourceVersion),
                    false,
                )
            },
        )
    }

    private fun indexRecord(record: AnnotationRecord): AnnotationRecord {
        val effective = applyAnnotationChanges(record.baseline, record.changes)
        val terms = semanticTerms(effective)
        if (terms.isBlank()) {
            return try {
                deps.vectorIndex.delete(record.ref)
                record.copy(
                    indexStatus = "not_indexed",
                    indexErrorCode = null,
                    indexError = null,
                    vectorId = null,
                    indexedAt = null,
                    spaceId = null,
                    dimensions = null,
                )
            } catch (error: Exception) {
                val failure = classifyIndexFailure(error)
                record.copy(
                    indexStatus = failure.status,
                    indexErrorCode = failure.code,
                    indexError = failure.message,
                    vectorId = null,
                    indexedAt = null,
                    spaceId = null,
                    dimensions = null,
                )
            }
        }
        return try {
            val embedded = deps.embedText(terms)
            val now = deps.clock()
            val vectorId = "annotation:${record.ref}"
            val existing = try {
                deps.vectorIndex.find(record.ref)
            } catch (_: Exception) {
                null
            }
            val copied = VectorRecord(
                id = vectorId,
                spaceId = embedded.spaceId,
                sourceType = ANNOTATION_SOURCE_TYPE,
                sourceId = record.ref,
                modality = embedded.modality.ifBlank { "text" },
                vector = embedded.vector.copyOf(),
                startMs = null,
                endMs = null,
                sourceTime = embedded.sourceTime,
                sourceVersion = vectorSourceVersion(record),
                createdAt = existing?.createdAt ?: embedded.createdAt.takeIf { it > 0L } ?: now,
                updatedAt = now,
            )
            VectorRules.validateRecord(copied)
            deps.vectorIndex.replace(copied)
            record.copy(
                indexStatus = "indexed",
                indexErrorCode = null,
                indexError = null,
                vectorId = vectorId,
                indexedAt = now,
                spaceId = copied.spaceId,
                dimensions = copied.vector.size,
            )
        } catch (error: Exception) {
            try {
                deps.vectorIndex.delete(record.ref)
            } catch (_: Exception) {
                // 清理旧向量失败不覆盖索引失败本身；旧版本记录已经被新标注替换，不会误命中正文。
            }
            val failure = classifyIndexFailure(error)
            record.copy(
                indexStatus = failure.status,
                indexErrorCode = failure.code,
                indexError = failure.message,
                vectorId = null,
                indexedAt = null,
                spaceId = null,
                dimensions = null,
            )
        }
    }

    private fun vectorSourceVersion(record: AnnotationRecord): String =
        record.resourceVersion.ifBlank { "annotation:${record.revision}" }

    private fun semanticTerms(fields: AnnotationFields): String {
        val parts = ArrayList<String>()
        fun add(value: String?) {
            val text = value?.trim()
            if (!text.isNullOrEmpty()) parts += text
        }
        add(fields.visibleText)
        add(fields.description)
        add(fields.tone)
        add(fields.meaning)
        for (values in listOf(
            fields.subjects,
            fields.actions,
            fields.emotions,
            fields.tags,
            fields.usage,
            fields.aliases,
        )) {
            for (value in values) add(value)
        }
        add(fields.reason)
        return parts.joinToString("\n")
    }

    private fun fieldsFromResult(result: MemeRecognitionResult): AnnotationFields = AnnotationFields(
        isMeme = result.isMeme,
        visibleText = result.visibleText,
        description = result.description,
        tone = result.tone,
        meaning = result.meaning,
        subjects = result.subjects.toList(),
        actions = result.actions.toList(),
        emotions = result.emotions.toList(),
        tags = result.tags.toList(),
        usage = result.usage.toList(),
        aliases = result.aliases.toList(),
        uncertain = result.uncertain,
        reason = result.reason,
    )

    private fun recognitionResultMap(
        action: String,
        resolved: ResolvedResource,
        result: MemeRecognitionResult,
        info: MemeModelInfo,
        record: AnnotationRecord,
    ): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["action"] = action
        out["kind"] = resolved.kind
        out["ref"] = resolved.ref
        out["resource_version"] = resolved.version
        out["resource"] = resourceMap(resolved)
        out["id"] = result.id
        out["source_ref"] = result.sourceRef ?: resolved.ref
        putFields(out, AnnotationFields(
            isMeme = result.isMeme,
            visibleText = result.visibleText,
            description = result.description,
            tone = result.tone,
            meaning = result.meaning,
            subjects = result.subjects.toList(),
            actions = result.actions.toList(),
            emotions = result.emotions.toList(),
            tags = result.tags.toList(),
            usage = result.usage.toList(),
            aliases = result.aliases.toList(),
            uncertain = result.uncertain,
            reason = result.reason,
        ))
        out["elapsed_ms"] = result.elapsedMs
        out["revision"] = result.revision
        out["modified_by"] = result.modifiedBy
        out["modified_at"] = result.modifiedAt
        out["corrected"] = result.corrected
        out["model_id"] = info.modelId
        out["model_version"] = info.version
        out["model"] = linkedMapOf(
            "model_id" to info.modelId,
            "version" to info.version,
            "backend" to info.backend,
            "file_size" to info.fileSize,
            "capabilities" to info.capabilities.toList(),
        )
        out["annotation_revision"] = record.revision
        out["index_status"] = record.indexStatus
        out["indexed"] = record.indexStatus == "indexed"
        out["index_error"] = record.indexError
        out["index_error_code"] = record.indexErrorCode
        out["vector_id"] = record.vectorId
        if (action == "extract_text") out["text"] = result.visibleText
        return out
    }

    private fun recordToMap(
        record: AnnotationRecord,
        resolved: ResolvedResource,
        resourceChanged: Boolean,
    ): LinkedHashMap<String, Any?> {
        val effective = applyAnnotationChanges(record.baseline, record.changes)
        val out = LinkedHashMap<String, Any?>()
        out["kind"] = record.kind
        out["ref"] = record.ref
        out["resource_version"] = record.resourceVersion
        out["current_resource_version"] = resolved.version
        out["resource_changed"] = resourceChanged
        out["resource"] = resourceMap(ResolvedResource(record.kind, record.ref, resolved.version))
        out["exists"] = true
        out["revision"] = record.revision
        out["created_at"] = record.createdAt
        out["updated_at"] = record.updatedAt
        out["modified_at"] = record.updatedAt
        out["modified_by"] = record.modifiedBy
        out["corrected"] = record.changes.isNotEmpty()
        out["changes"] = LinkedHashMap(record.changes)
        putFields(out, effective)
        out["model_id"] = record.modelId
        out["model_version"] = record.modelVersion
        out["recognized_at"] = record.recognizedAt
        out["index_status"] = if (resourceChanged) "stale" else record.indexStatus
        out["indexed"] = !resourceChanged && record.indexStatus == "indexed"
        out["index_error"] = record.indexError
        out["index_error_code"] = record.indexErrorCode
        out["vector_id"] = record.vectorId
        out["space_id"] = record.spaceId
        out["dimensions"] = record.dimensions
        return out
    }

    private fun emptyAnnotationMap(resolved: ResolvedResource): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["kind"] = resolved.kind
        out["ref"] = resolved.ref
        out["resource_version"] = resolved.version
        out["current_resource_version"] = resolved.version
        out["resource_changed"] = false
        out["resource"] = resourceMap(resolved)
        out["exists"] = false
        out["revision"] = 0L
        out["created_at"] = null
        out["updated_at"] = null
        out["modified_at"] = null
        out["modified_by"] = null
        out["corrected"] = false
        out["changes"] = emptyMap<String, Any?>()
        putFields(out, AnnotationFields())
        out["model_id"] = null
        out["model_version"] = null
        out["recognized_at"] = null
        out["index_status"] = "not_indexed"
        out["indexed"] = false
        out["index_error"] = null
        out["index_error_code"] = null
        out["vector_id"] = null
        out["space_id"] = null
        out["dimensions"] = null
        return out
    }

    private fun putFields(out: MutableMap<String, Any?>, fields: AnnotationFields) {
        out["is_meme"] = fields.isMeme
        out["visible_text"] = fields.visibleText
        out["description"] = fields.description
        out["tone"] = fields.tone
        out["meaning"] = fields.meaning
        out["subjects"] = fields.subjects.toList()
        out["actions"] = fields.actions.toList()
        out["emotions"] = fields.emotions.toList()
        out["tags"] = fields.tags.toList()
        out["usage"] = fields.usage.toList()
        out["aliases"] = fields.aliases.toList()
        out["uncertain"] = fields.uncertain
        out["reason"] = fields.reason
    }

    private fun resourceMap(resolved: ResolvedResource): Map<String, Any?> = linkedMapOf(
        "kind" to resolved.kind,
        "ref" to resolved.ref,
        "version" to resolved.version,
    )

    private fun resourceChanged(record: AnnotationRecord, currentVersion: String): Boolean =
        record.resourceVersion.isNotBlank() &&
            currentVersion.isNotBlank() &&
            record.resourceVersion != currentVersion

    private fun revisionConflict(expected: Long, current: Long): VisionActionException =
        VisionActionException(
            "REVISION_CONFLICT",
            "标注版本冲突：期望版本 $expected，当前版本 $current",
            details = linkedMapOf(
                "expected_revision" to expected,
                "current_revision" to current,
            ),
        )

    private fun requireRevision(args: Map<String, Any?>, key: String): Long {
        if (!args.containsKey(key)) {
            throw VisionActionException("INVALID_ARGUMENT", "缺少必填字段：$key")
        }
        val value = args[key]
        val parsed = asLongValue(value)
            ?: throw VisionActionException("INVALID_ARGUMENT", "$key 必须是非负整数")
        if (parsed < 0L) {
            throw VisionActionException("INVALID_ARGUMENT", "$key 不能为负数")
        }
        return parsed
    }

    private fun optionalStringArg(args: Map<String, Any?>, key: String): String? {
        if (!args.containsKey(key) || args[key] == null) return null
        val value = args[key] as? String
            ?: throw VisionActionException("INVALID_ARGUMENT", "$key 必须是字符串")
        return value.trim()
    }

    private fun optionalBoolArg(args: Map<String, Any?>, key: String): Boolean? {
        if (!args.containsKey(key) || args[key] == null) return null
        return args[key] as? Boolean
            ?: throw VisionActionException("INVALID_ARGUMENT", "$key 必须是布尔值")
    }

    private fun optionalIntArg(args: Map<String, Any?>, key: String, minimum: Int, maximum: Int): Int? {
        if (!args.containsKey(key) || args[key] == null) return null
        val raw = args[key]
        val parsed = asLongValue(raw)
            ?: throw VisionActionException("INVALID_ARGUMENT", "$key 必须是整数")
        if (parsed < minimum.toLong() || parsed > maximum.toLong()) {
            throw VisionActionException("INVALID_ARGUMENT", "$key 必须在 $minimum..$maximum 范围内")
        }
        return parsed.toInt()
    }

    private fun optionalModifiedBy(args: Map<String, Any?>): String? {
        if (!args.containsKey("modified_by") || args["modified_by"] == null) return null
        val value = args["modified_by"] as? String
            ?: throw VisionActionException("INVALID_ARGUMENT", "modified_by 必须是字符串")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw VisionActionException("INVALID_ARGUMENT", "modified_by 不能为空白")
        }
        return trimmed
    }

    private fun asLongValue(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Double -> if (value.isFinite() && value == Math.rint(value) &&
            value >= Long.MIN_VALUE.toDouble() && value <= Long.MAX_VALUE.toDouble()
        ) value.toLong() else null
        is Float -> {
            val asDouble = value.toDouble()
            if (asDouble.isFinite() && asDouble == Math.rint(asDouble) &&
                asDouble >= Long.MIN_VALUE.toDouble() && asDouble <= Long.MAX_VALUE.toDouble()
            ) asDouble.toLong() else null
        }
        else -> null
    }
}

private data class IndexFailure(
    val status: String,
    val code: String,
    val message: String,
)

private fun classifyIndexFailure(error: Throwable): IndexFailure {
    val unwrapped = unwrapReflection(error)
    val code = codeOf(unwrapped) ?: "INDEX_FAILED"
    val status = when (code) {
        "NOT_LOADED", "MODEL_UNAVAILABLE", "DEPENDENCY_UNAVAILABLE" -> "pending_model"
        else -> "failed"
    }
    val message = unwrapped.message?.takeIf { it.isNotBlank() } ?: unwrapped.javaClass.simpleName
    return IndexFailure(status, code, message)
}

internal fun toActionException(error: Throwable): VisionActionException {
    if (error is VisionActionException) return error
    val unwrapped = unwrapReflection(error)
    if (unwrapped is VisionActionException) return unwrapped
    val code = codeOf(unwrapped) ?: "INTERNAL_ERROR"
    val message = unwrapped.message?.takeIf { it.isNotBlank() } ?: unwrapped.javaClass.simpleName
    return VisionActionException(code, message, details = null, cause = unwrapped)
}

private fun unwrapReflection(error: Throwable): Throwable {
    var current = error
    var guard = 0
    while (current is InvocationTargetException && current.targetException != null && guard < 8) {
        current = current.targetException
        guard++
    }
    return current
}

private fun codeOf(error: Throwable): String? = when (error) {
    is VisionActionException -> error.code
    is OfflineModelException -> error.code.name
    is MediaPermissionDeniedException -> "PERMISSION_DENIED"
    is MediaNotFoundException -> "NOT_FOUND"
    is MediaInvalidArgumentException -> "INVALID_ARGUMENT"
    is MediaDecodeException -> "DECODE_FAILED"
    is MediaUnavailableException -> "UNAVAILABLE"
    is MediaException -> "UNAVAILABLE"
    is FrameException -> error.code.name
    is AudioExtractionException -> when (error.code) {
        AudioErrorCode.INVALID_URI -> "INVALID_ARGUMENT"
        else -> error.code.name
    }
    is DimensionConflictException -> "DIMENSION_CONFLICT"
    is ZeroVectorException, is NonFiniteVectorException -> "INVALID_VECTOR"
    is InvalidVectorArgumentException -> "INVALID_ARGUMENT"
    is VectorDecodingException -> "VECTOR_DECODING_FAILED"
    is VectorPermissionException -> "PERMISSION_DENIED"
    is VectorDatabaseException -> "STORAGE_ERROR"
    is SecurityException -> "PERMISSION_DENIED"
    else -> reflectiveCode(error)
}

private fun reflectiveCode(error: Throwable): String? {
    val candidate = runCatching {
        error.javaClass.methods.firstOrNull { it.name == "getCode" && it.parameterCount == 0 }
            ?.apply { isAccessible = true }
            ?.invoke(error)
    }.getOrNull() ?: runCatching {
        error.javaClass.getField("code").get(error)
    }.getOrNull()
    return when (candidate) {
        null -> null
        is Enum<*> -> candidate.name
        is String -> candidate.takeIf { it.isNotBlank() }
        else -> candidate.toString().takeIf { it.isNotBlank() }
    }
}

/** 解析 `PhoneActions.call(context, "resources", ...)` 返回的资源解析快照。 */
internal object ResourceSnapshotParser {
    fun parse(raw: Any?, original: Any?): ResolvedResource {
        val root = stringMap(raw)
            ?: throw VisionActionException("INVALID_RESPONSE", "资源解析结果不是对象")
        throwIfFailure(root)
        var candidate = root
        for (key in listOf("resource", "snapshot", "item", "data")) {
            val nested = root[key]
            if (nested is Map<*, *> && (nested.containsKey("ref") || nested.containsKey("kind"))) {
                candidate = stringMap(nested) ?: candidate
                break
            }
        }
        val inputMap = if (original is Map<*, *>) stringMap(original) else null
        val ref = nonBlankString(candidate["ref"])
            ?: nonBlankString(root["ref"])
            ?: nonBlankString(inputMap?.get("ref"))
            ?: (original as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw VisionActionException("INVALID_RESPONSE", "资源快照缺少 ref")
        val status = (candidate["status"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (root["status"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val valid = candidate["valid"] as? Boolean ?: root["valid"] as? Boolean
        val exists = candidate["exists"] as? Boolean ?: root["exists"] as? Boolean
        val readable = candidate["readable"] as? Boolean ?: root["readable"] as? Boolean
        if (valid == false || exists == false ||
            status in setOf("NOT_FOUND", "DELETED", "TRASHED", "INVALID_URI", "INVALID_RANGE")
        ) {
            val code = when (status) {
                "INVALID_URI", "INVALID_RANGE" -> "INVALID_ARGUMENT"
                "PERMISSION_DENIED" -> "PERMISSION_DENIED"
                else -> "NOT_FOUND"
            }
            throw VisionActionException(code, "资源不可用：${status ?: "不存在"}")
        }
        if (status == "PERMISSION_DENIED" || readable == false ||
            candidate["permission_denied"] == true || root["permission_denied"] == true
        ) {
            throw VisionActionException("PERMISSION_DENIED", "无权读取资源")
        }
        if (status == "UNAVAILABLE") {
            throw VisionActionException("UNAVAILABLE", "资源暂不可用")
        }
        val kind = nonBlankString(candidate["kind"])
            ?: nonBlankString(root["kind"])
            ?: nonBlankString(inputMap?.get("kind"))
            ?: kindFromRef(ref)
        val version = when {
            candidate.containsKey("version") -> versionValue(candidate["version"])
            root.containsKey("version") -> versionValue(root["version"])
            else -> ""
        }
        return ResolvedResource(kind = kind, ref = ref, version = version)
    }

    private fun throwIfFailure(map: Map<String, Any?>) {
        val failed = map["ok"] == false || map["success"] == false
        val errorValue = map["error"]
        val errorMap = if (errorValue is Map<*, *>) stringMap(errorValue) else null
        if (!failed && errorMap == null) return
        // 只有错误对象而没有正常快照字段时也视为失败，避免把回执当作资源快照。
        if (errorMap != null && failed || errorMap != null && !map.containsKey("ref")) {
            val code = nonBlankString(errorMap["code"])
                ?: nonBlankString(map["code"])
                ?: "INTERNAL_ERROR"
            val message = nonBlankString(errorMap["message"])
                ?: nonBlankString(map["message"])
                ?: "资源解析失败"
            throw VisionActionException(code, message, details = errorMap["details"])
        }
        if (failed) {
            val code = nonBlankString(map["code"]) ?: "INTERNAL_ERROR"
            val message = nonBlankString(map["message"]) ?: "资源解析失败"
            throw VisionActionException(code, message)
        }
    }

    private fun stringMap(raw: Any?): LinkedHashMap<String, Any?>? {
        val map = raw as? Map<*, *> ?: return null
        val result = LinkedHashMap<String, Any?>()
        for ((key, value) in map) {
            if (key is String) result[key] = value
        }
        return result
    }

    private fun nonBlankString(value: Any?): String? =
        (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun versionValue(value: Any?): String = when (value) {
        null -> ""
        is String -> value.trim()
        else -> value.toString().trim()
    }

    private fun kindFromRef(ref: String): String {
        val prefix = ref.substringBefore(':')
        return if (prefix != ref && prefix.isNotEmpty()) prefix else ""
    }
}

/** 只接受应用私有目录下的本地模型文件；不存在时明确失败，不联网下载。 */
internal class LocalModelPathResolver(
    private val privateRoots: List<File>,
    private val defaultModelDir: File,
) {
    fun resolve(requested: String?): String {
        if (requested != null) {
            val trimmed = requested.trim()
            if (trimmed.isEmpty()) {
                throw VisionActionException("INVALID_ARGUMENT", "model_path 不能为空白")
            }
            if (trimmed.contains("://")) {
                throw VisionActionException("PERMISSION_DENIED", "模型仅支持应用私有本地文件，不接受 URL")
            }
            val file = File(trimmed)
            if (!file.isAbsolute) {
                throw VisionActionException("PERMISSION_DENIED", "模型路径必须是应用私有绝对路径")
            }
            val canonical = canonicalOrDeny(file)
            ensurePrivate(canonical)
            if (!canonical.exists() || !canonical.isFile) {
                throw VisionActionException("MODEL_UNAVAILABLE", "本地模型文件不存在")
            }
            if (!canonical.canRead()) {
                throw VisionActionException("PERMISSION_DENIED", "无权读取本地模型文件")
            }
            return canonical.path
        }
        if (!defaultModelDir.isDirectory) {
            throw VisionActionException("MODEL_UNAVAILABLE", "未找到本地视觉模型")
        }
        val candidates = try {
            defaultModelDir.listFiles()
                ?.filter { it.isFile && it.canRead() && it.extension.lowercase() in MODEL_EXTENSIONS }
                ?.sortedBy { it.name }
                ?: emptyList()
        } catch (error: SecurityException) {
            throw VisionActionException("PERMISSION_DENIED", "无权列出本地模型目录", cause = error)
        }
        val selected = candidates.firstOrNull()
            ?: throw VisionActionException("MODEL_UNAVAILABLE", "未找到本地视觉模型")
        val canonical = canonicalOrDeny(selected)
        ensurePrivate(canonical)
        return canonical.path
    }

    private fun ensurePrivate(canonical: File) {
        val allowed = privateRoots.any { root ->
            val rootCanonical = canonicalOrDeny(root)
            canonical == rootCanonical ||
                canonical.path.startsWith(rootCanonical.path + File.separator)
        }
        if (!allowed) {
            throw VisionActionException("PERMISSION_DENIED", "模型路径不在应用私有目录内")
        }
    }

    private fun canonicalOrDeny(file: File): File = try {
        file.canonicalFile
    } catch (error: Exception) {
        throw VisionActionException("PERMISSION_DENIED", "无法解析本地模型路径", cause = error)
    }

    private companion object {
        val MODEL_EXTENSIONS = setOf("litertlm", "task", "bin")
    }
}

internal class LiteRtVisionModelSession(
    private val recognizer: MemeRecognizer,
    override val info: MemeModelInfo,
) : VisionModelSession {
    override fun recognize(input: ImageInput, options: MemeRecognitionOptions): MemeRecognitionResult =
        recognizer.recognize(input, options)

    override fun close() {
        try {
            recognizer.unload()
        } catch (_: Exception) {
            // 释放模型失败不覆盖调用结果。
        }
    }
}

internal object LiteRtVisionModelOpener : VisionModelOpener {
    override fun open(path: String, threads: Int?, maxOutputTokens: Int?): VisionModelSession {
        val config = MemeRecognitionConfig(
            modelPath = path,
            threads = threads,
            maxOutputTokens = maxOutputTokens,
        )
        val recognizer = MemeRecognizer(config)
        val info = try {
            recognizer.load()
        } catch (error: Exception) {
            try {
                recognizer.unload()
            } catch (_: Exception) {
            }
            throw error
        }
        return LiteRtVisionModelSession(recognizer, info)
    }
}

/** 生产向量库适配：固定使用 phone-vectors.db，标注向量以 annotation/资源 ref 归档。 */
internal class VectorStoreVisionIndex(private val databaseFile: File) : VisionVectorIndex {
    override fun find(sourceId: String): VectorRecord? {
        if (sourceId.isBlank()) return null
        return VectorStore(databaseFile).get("annotation:$sourceId")
    }

    override fun replace(record: VectorRecord) {
        val store = VectorStore(databaseFile)
        store.deleteByFilter(
            VectorFilter(
                sourceTypes = listOf(ANNOTATION_SOURCE_TYPE),
                sourceIds = listOf(record.sourceId),
            ),
        )
        store.upsert(record)
    }

    override fun delete(sourceId: String): Boolean {
        if (sourceId.isBlank()) return false
        val store = VectorStore(databaseFile)
        val filter = VectorFilter(
            sourceTypes = listOf(ANNOTATION_SOURCE_TYPE),
            sourceIds = listOf(sourceId),
        )
        val before = store.count(filter)
        store.deleteByFilter(filter)
        return before > 0L
    }
}
