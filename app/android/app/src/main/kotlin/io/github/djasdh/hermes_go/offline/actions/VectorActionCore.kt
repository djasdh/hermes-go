package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.EmbeddingResult
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.models.OfflineModelErrorCode
import io.github.djasdh.hermes_go.offline.models.OfflineModelException
import io.github.djasdh.hermes_go.offline.vectors.DimensionConflictException
import io.github.djasdh.hermes_go.offline.vectors.InvalidVectorArgumentException
import io.github.djasdh.hermes_go.offline.vectors.NonFiniteVectorException
import io.github.djasdh.hermes_go.offline.vectors.VectorDecodingException
import io.github.djasdh.hermes_go.offline.vectors.VectorDatabaseException
import io.github.djasdh.hermes_go.offline.vectors.VectorException
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorMath
import io.github.djasdh.hermes_go.offline.vectors.VectorPermissionException
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorRules
import io.github.djasdh.hermes_go.offline.vectors.ZeroVectorException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal const val EMBEDDING_OBJECT_TTL_MS = 7L * 24L * 60L * 60L * 1000L
internal const val MAX_BATCH_INPUTS = 128
internal const val MAX_SEARCH_LIMIT = 100
internal const val MAX_VECTOR_DIMENSIONS = 65_536
internal const val MAX_COLLECTION_LENGTH = 128
internal const val DEFAULT_COLLECTION = "system"
internal const val CUSTOM_COLLECTION_PREFIX = "custom|"

private val embeddingActionNames = setOf("info", "text", "image", "audio", "similarity", "batch")
private val vectorActionNames = setOf("get", "search", "count", "stats", "upsert", "upsert_batch", "delete", "delete_batch")
private val imageResourceKinds = setOf("image", "frame", "video_frame", "photo", "screenshot")
private val audioResourceKinds = setOf("audio", "audio_clip", "audio_segment", "track")
private val random = SecureRandom()

internal fun defaultEmbeddingRef(): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return "emb_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal fun mapModelError(error: OfflineModelException): VectorActionException {
    val message = error.message ?: error.toString()
    val code = when (error.code) {
        OfflineModelErrorCode.INVALID_ARGUMENT -> VectorActionError.INVALID_ARGUMENT
        OfflineModelErrorCode.PERMISSION_DENIED -> VectorActionError.PERMISSION_DENIED
        OfflineModelErrorCode.MODEL_UNAVAILABLE,
        OfflineModelErrorCode.NOT_LOADED,
        OfflineModelErrorCode.ALREADY_LOADED,
        -> VectorActionError.MODEL_UNAVAILABLE
        OfflineModelErrorCode.DECODE_FAILED -> VectorActionError.DECODE_FAILED
        OfflineModelErrorCode.INFERENCE_FAILED -> VectorActionError.INFERENCE_FAILED
    }
    return VectorActionException(code, message, error)
}

internal fun mapVectorError(error: VectorException): VectorActionException = when (error) {
    is InvalidVectorArgumentException,
    is ZeroVectorException,
    is NonFiniteVectorException,
    -> VectorActionException(VectorActionError.INVALID_ARGUMENT, error.message ?: "向量参数无效", error)
    is DimensionConflictException ->
        VectorActionException(VectorActionError.DIMENSION_MISMATCH, error.message ?: "向量维度不一致", error)
    is VectorDecodingException ->
        VectorActionException(VectorActionError.STORAGE_ERROR, error.message ?: "向量解码失败", error)
    is VectorPermissionException ->
        VectorActionException(VectorActionError.PERMISSION_DENIED, error.message ?: "没有向量库权限", error)
    is VectorDatabaseException ->
        VectorActionException(VectorActionError.STORAGE_ERROR, error.message ?: "向量库操作失败", error)
}

internal class VectorActionCore(
    private val repository: VectorRepository,
    private val catalog: EmbeddingCatalog,
    private val media: MediaInputSource,
    private val engine: EmbeddingEngine,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newRef: () -> String = ::defaultEmbeddingRef,
    private val resolveHit: ((VectorHit) -> Map<String, Any?>?)? = null,
    private val engineLease: (() -> EmbeddingEngineLease)? = null,
) {
    private val leasedEngine = ThreadLocal<EmbeddingEngine>()

    private fun activeEngine(): EmbeddingEngine = leasedEngine.get() ?: engine

    private inline fun <T> withEngineLease(block: () -> T): T {
        val leaseProvider = engineLease ?: return block()
        val lease = leaseProvider()
        val previous = leasedEngine.get()
        leasedEngine.set(lease.engine)
        try {
            return block()
        } finally {
            if (previous == null) leasedEngine.remove() else leasedEngine.set(previous)
            try {
                lease.close()
            } catch (_: Throwable) {
                // 释放租约失败不覆盖主结果。
            }
        }
    }

    fun call(name: String, args: Map<String, Any?>): Map<String, Any?> = guarded {
        withEngineLease {
            if (name == "embedding" || name == "vectors") {
                val action = args["action"] as? String ?: throw invalid("缺少 action")
                callResolved("$name.$action", args - "action")
            } else {
                callResolved(name, args)
            }
        }
    }

    private fun callResolved(name: String, args: Map<String, Any?>): Map<String, Any?> {
        val (group, action) = parseAction(name)
        return when (group) {
            "embedding" -> callEmbedding(action, args)
            "vectors" -> callVectors(action, args)
            else -> throw invalid("未知动作：$name")
        }
    }

    fun embed(input: Any?): VectorRecord = guarded { withEngineLease { embedInternal(input) } }

    private fun callEmbedding(action: String, args: Map<String, Any?>): Map<String, Any?> = when (action) {
        "info" -> {
            checkAllowed(args, emptySet())
            embeddingInfo()
        }
        "text" -> {
            checkAllowed(args, setOf("text"))
            val text = requireStringArg(args, "text")
            embeddingObject(saveTextObject(text))
        }
        "image" -> {
            checkAllowed(args, setOf("resource"))
            val resource = requireArg(args, "resource")
            val computation = computeResource(resource, "image")
            embeddingObject(saveEmbeddingObject(computation, clock()))
        }
        "audio" -> {
            checkAllowed(args, setOf("resource"))
            val resource = requireArg(args, "resource")
            val computation = computeResource(resource, "audio")
            embeddingObject(saveEmbeddingObject(computation, clock()))
        }
        "similarity" -> {
            checkAllowed(args, setOf("left", "right"))
            val left = resolveVectorArg(requireArg(args, "left"), "left")
            val right = resolveVectorArg(requireArg(args, "right"), "right")
            if (left.spaceId != null && right.spaceId != null && left.spaceId != right.spaceId) {
                throw VectorActionException(VectorActionError.SPACE_MISMATCH, "不同向量空间不能直接比较相似度")
            }
            val score = try {
                VectorMath.cosineSimilarity(left.vector, right.vector)
            } catch (error: VectorException) {
                throw mapVectorError(error)
            }
            linkedMapOf("value" to score.toDouble())
        }
        "batch" -> {
            checkAllowed(args, setOf("inputs"))
            embeddingBatch(args)
        }
        else -> throw invalid("未知 embedding 动作：$action")
    }

    private fun callVectors(action: String, args: Map<String, Any?>): Map<String, Any?> = when (action) {
        "get" -> vectorsGet(args)
        "search" -> vectorsSearch(args)
        "count" -> vectorsCount(args)
        "stats" -> {
            checkAllowed(args, emptySet())
            val stats = repository.getStats()
            linkedMapOf(
                "record_count" to stats.recordCount,
                "source_count" to stats.sourceCount,
                "storage_bytes" to stats.storageBytes,
                "space_ids" to stats.spaceIds,
            )
        }
        "upsert" -> vectorsUpsert(args)
        "upsert_batch" -> vectorsUpsertBatch(args)
        "delete" -> vectorsDelete(args)
        "delete_batch" -> vectorsDeleteBatch(args)
        else -> throw invalid("未知 vectors 动作：$action")
    }

    private fun embeddingInfo(): Map<String, Any?> {
        val info = activeEngine().info()
        return linkedMapOf(
            "model_id" to info.info.modelId,
            "model_version" to info.info.modelVersion,
            "modalities" to info.info.modalities,
            "supported_dimensions" to info.info.supportedDimensions,
            "max_text_tokens" to info.info.maxTextTokens,
            "max_audio_duration_ms" to info.info.maxAudioDurationMs,
            "backend" to info.info.backend,
            "file_size" to info.info.fileSize,
            "dimensions" to info.dimensions,
            "space_id" to info.spaceId,
            "normalized" to info.normalized,
            "model_path" to info.modelPath,
        )
    }

    private fun embeddingBatch(args: Map<String, Any?>): Map<String, Any?> {
        val raw = args["inputs"] as? List<*> ?: throw invalid("inputs 必须为数组")
        if (raw.size > MAX_BATCH_INPUTS) {
            throw invalid("inputs 最多 $MAX_BATCH_INPUTS 项")
        }
        val items = ArrayList<Map<String, Any?>>(raw.size)
        for (item in raw) {
            try {
                items += embeddingObjectForInput(item)
            } catch (error: VectorActionException) {
                items += errorItem(error)
            } catch (error: OfflineModelException) {
                items += errorItem(mapModelError(error))
            } catch (error: VectorException) {
                items += errorItem(mapVectorError(error))
            } catch (error: SecurityException) {
                items += errorItem(
                    VectorActionException(VectorActionError.PERMISSION_DENIED, error.message ?: "没有权限", error),
                )
            } catch (error: IllegalArgumentException) {
                items += errorItem(
                    VectorActionException(VectorActionError.INVALID_ARGUMENT, error.message ?: "参数无效", error),
                )
            } catch (error: Exception) {
                items += errorItem(
                    VectorActionException(
                        VectorActionError.INTERNAL_ERROR,
                        error.message ?: error.javaClass.simpleName,
                        error,
                    ),
                )
            }
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun errorItem(error: VectorActionException): Map<String, Any?> = linkedMapOf(
        "kind" to "error",
        "code" to error.code,
        "message" to (error.message ?: ""),
    )

    private fun embeddingObjectForInput(input: Any?): Map<String, Any?> = when (input) {
        is String -> embeddingObject(saveTextObject(input))
        is Map<*, *> -> {
            val kind = input["kind"] as? String
            if (kind == "embedding") {
                val record = resolveEmbeddingReference(input, "inputs")
                embeddingObject(record)
            } else {
                val computation = computeResource(input, null)
                embeddingObject(saveEmbeddingObject(computation, clock()))
            }
        }
        else -> throw invalid("embedding.batch 输入必须为文本、资源对象或向量引用")
    }

    private fun embeddingObject(record: EmbeddingObjectRecord): Map<String, Any?> = linkedMapOf(
        "kind" to "embedding",
        "ref" to record.ref,
        "version" to record.version,
        "space_id" to record.spaceId,
        "dimensions" to record.dimensions,
    )

    private fun embedInternal(input: Any?): VectorRecord = when (input) {
        is String -> {
            val result = embedTextResult(input)
            val sourceId = "text:" + sha256Hex(input.toByteArray(Charsets.UTF_8))
            buildVectorRecord(result, SourceSnapshot("text", "text", sourceId, null, null, null, null), clock())
        }
        is Map<*, *> -> {
            val kind = input["kind"] as? String
            if (kind == "embedding") {
                recordFromCatalog(resolveEmbeddingReference(input, "input"))
            } else {
                computeResource(input, null).record
            }
        }
        else -> throw invalid("embed 仅接受文本字符串、资源对象或 embedding 向量引用")
    }

    private fun saveTextObject(text: String): EmbeddingObjectRecord {
        val result = embedTextResult(text)
        val sourceId = "text:" + sha256Hex(text.toByteArray(Charsets.UTF_8))
        val source = SourceSnapshot("text", "text", sourceId, null, null, null, null)
        val computation = EmbeddingComputation(
            result = result,
            source = source,
            record = buildVectorRecord(result, source, clock()),
        )
        return saveEmbeddingObject(computation, clock())
    }

    private fun embedTextResult(text: String): EmbeddingResult {
        if (text.isBlank()) throw invalid("text 不能为空白")
        return activeEngine().embedText(text)
    }

    private fun computeResource(resource: Any?, requestedModality: String?): EmbeddingComputation {
        val parsed = parseResource(resource, requestedModality)
        val result = when (parsed.modality) {
            "image" -> activeEngine().embedImage(media.image(parsed.normalizedResource))
            "audio" -> activeEngine().embedAudio(media.audio(parsed.normalizedResource))
            else -> throw invalid("不支持的嵌入模态：${parsed.modality}")
        }
        val source = SourceSnapshot(
            modality = parsed.modality,
            sourceType = parsed.sourceType,
            sourceId = parsed.sourceId,
            sourceVersion = parsed.sourceVersion,
            startMs = parsed.startMs,
            endMs = parsed.endMs,
            sourceTime = parsed.sourceTime,
        )
        val now = clock()
        return EmbeddingComputation(result, source, buildVectorRecord(result, source, now))
    }

    private fun buildVectorRecord(result: EmbeddingResult, source: SourceSnapshot, now: Long): VectorRecord {
        val identity = listOf(
            source.modality,
            source.sourceType,
            source.sourceId,
            source.sourceVersion ?: "",
            source.startMs?.toString() ?: "",
            source.endMs?.toString() ?: "",
            result.spaceId,
        ).joinToString("|")
        val record = VectorRecord(
            id = "vec_" + sha256Hex(identity.toByteArray(Charsets.UTF_8)),
            spaceId = result.spaceId,
            sourceType = source.sourceType,
            sourceId = source.sourceId,
            modality = source.modality,
            vector = result.vector.copyOf(),
            startMs = source.startMs,
            endMs = source.endMs,
            sourceTime = source.sourceTime,
            sourceVersion = source.sourceVersion,
            createdAt = now,
            updatedAt = now,
        )
        try {
            VectorRules.validateRecord(record)
        } catch (error: VectorException) {
            throw mapVectorError(error)
        }
        return record
    }

    private fun saveEmbeddingObject(computation: EmbeddingComputation, now: Long): EmbeddingObjectRecord {
        catalog.deleteExpired(now)
        val result = computation.result
        val ref = newRef()
        if (ref.isBlank()) throw VectorActionException(VectorActionError.INTERNAL_ERROR, "无法生成向量引用")
        val version = embeddingObjectVersion(ref, result)
        val record = EmbeddingObjectRecord(
            ref = ref,
            version = version,
            spaceId = result.spaceId,
            dimensions = result.vector.size,
            modality = computation.source.modality,
            modelId = result.modelId,
            modelVersion = result.modelVersion,
            vector = result.vector.copyOf(),
            sourceType = computation.source.sourceType,
            sourceId = computation.source.sourceId,
            sourceVersion = computation.source.sourceVersion,
            startMs = computation.source.startMs,
            endMs = computation.source.endMs,
            sourceTime = computation.source.sourceTime,
            createdAt = now,
            expiresAt = now + EMBEDDING_OBJECT_TTL_MS,
        )
        catalog.save(record)
        return record
    }

    private fun embeddingObjectVersion(ref: String, result: EmbeddingResult): String {
        val material = buildString {
            append(ref).append('|').append(result.modelId).append('|').append(result.modelVersion)
            append('|').append(result.spaceId).append('|')
            for (value in result.vector) append(java.lang.Float.floatToIntBits(value)).append(',')
        }
        return sha256Hex(material.toByteArray(Charsets.UTF_8))
    }

    private fun recordFromCatalog(record: EmbeddingObjectRecord): VectorRecord = VectorRecord(
        id = record.ref,
        spaceId = record.spaceId,
        sourceType = record.sourceType ?: "embedding",
        sourceId = record.sourceId ?: record.ref,
        modality = record.modality,
        vector = record.vector.copyOf(),
        startMs = record.startMs,
        endMs = record.endMs,
        sourceTime = record.sourceTime,
        sourceVersion = record.sourceVersion,
        createdAt = record.createdAt,
        updatedAt = record.createdAt,
    )

    private data class ParsedResource(
        val modality: String,
        val sourceType: String,
        val sourceId: String,
        val sourceVersion: String?,
        val normalizedResource: Any?,
        val startMs: Long?,
        val endMs: Long?,
        val sourceTime: Long?,
    )

    private data class SourceSnapshot(
        val modality: String,
        val sourceType: String,
        val sourceId: String,
        val sourceVersion: String?,
        val startMs: Long?,
        val endMs: Long?,
        val sourceTime: Long?,
    )

    private data class EmbeddingComputation(
        val result: EmbeddingResult,
        val source: SourceSnapshot,
        val record: VectorRecord,
    )

    private fun parseResource(resource: Any?, requestedModality: String?): ParsedResource {
        if (resource is String) {
            validateReference(resource, "resource")
            val modality = requestedModality
                ?: throw invalid("字符串资源需要显式的图像或音频动作")
            return ParsedResource(
                modality = modality,
                sourceType = modality,
                sourceId = resource,
                sourceVersion = null,
                normalizedResource = resource,
                startMs = null,
                endMs = null,
                sourceTime = null,
            )
        }
        if (resource is Map<*, *>) {
            val kind = resource["kind"] as? String ?: throw invalid("resource.kind 必须为字符串")
            if (kind.isBlank()) throw invalid("resource.kind 不能为空白")
            val ref = resource["ref"] as? String ?: throw invalid("resource.ref 必须为字符串")
            validateReference(ref, "resource.ref")
            val version = when (val raw = resource["version"]) {
                null -> null
                is String -> raw
                else -> throw invalid("resource.version 必须为字符串或 null")
            }
            val kindModality = modalityForKind(kind)
            val modality = requestedModality ?: kindModality
            if (modality != kindModality) {
                throw invalid("resource.kind=$kind 与 $modality 嵌入不符")
            }
            val normalized = linkedMapOf<String, Any?>(
                "kind" to kind,
                "ref" to ref,
                "version" to version,
            )
            return ParsedResource(
                modality = modality,
                sourceType = kind,
                sourceId = ref,
                sourceVersion = version,
                normalizedResource = normalized,
                startMs = optionalLongFromMap(resource, "start_ms", "resource.start_ms"),
                endMs = optionalLongFromMap(resource, "end_ms", "resource.end_ms"),
                sourceTime = optionalLongFromMap(resource, "source_time", "resource.source_time"),
            )
        }
        throw invalid("resource 必须为引用字符串或 {kind,ref,version} 对象")
    }

    private fun modalityForKind(kind: String): String = when (kind) {
        in imageResourceKinds -> "image"
        in audioResourceKinds -> "audio"
        "embedding" -> throw invalid("resource 不能是 embedding 引用")
        "video" -> throw invalid("视频对象需先选择帧或音轨片段")
        else -> throw invalid("不支持的资源类型：$kind")
    }

    private fun resolveEmbeddingReference(value: Any?, label: String): EmbeddingObjectRecord {
        val map = value as? Map<*, *> ?: throw invalid("$label 必须为 embedding 引用对象")
        val kind = map["kind"] as? String
        if (kind != "embedding") throw invalid("$label.kind 必须为 embedding")
        val ref = map["ref"] as? String ?: throw invalid("$label.ref 必须为字符串")
        val version = map["version"] as? String ?: throw invalid("$label.version 必须为字符串")
        if (ref.isBlank() || version.isBlank()) {
            throw invalid("$label.ref 与 $label.version 不能为空白")
        }
        validateReference(ref, "$label.ref")
        val record = lookupCatalog(ref, version)
        map["space_id"]?.let { value ->
            val space = value as? String ?: throw invalid("$label.space_id 必须为字符串")
            if (space != record.spaceId) {
                throw VectorActionException(VectorActionError.SPACE_MISMATCH, "$label 与已存向量空间不一致")
            }
        }
        map["dimensions"]?.let { value ->
            val dimensions = toIntValue(value, "$label.dimensions")
            if (dimensions != record.dimensions) {
                throw VectorActionException(VectorActionError.DIMENSION_MISMATCH, "$label 与已存向量维度不一致")
            }
        }
        return record
    }

    private fun lookupCatalog(ref: String, expectedVersion: String?): EmbeddingObjectRecord {
        val now = clock()
        catalog.deleteExpired(now)
        val record = catalog.get(ref)
            ?: throw VectorActionException(VectorActionError.NOT_FOUND, "向量引用不存在或已过期")
        if (record.expiresAt <= now) {
            catalog.delete(ref)
            throw VectorActionException(VectorActionError.NOT_FOUND, "向量引用已过期")
        }
        if (expectedVersion != null && record.version != expectedVersion) {
            throw VectorActionException(VectorActionError.VERSION_MISMATCH, "向量引用版本不匹配")
        }
        if (record.dimensions <= 0 || record.vector.size != record.dimensions) {
            throw VectorActionException(VectorActionError.STORAGE_ERROR, "已存向量维度数据损坏")
        }
        return record
    }

    private data class ResolvedVector(
        val vector: FloatArray,
        val spaceId: String?,
    )

    private fun resolveVectorArg(value: Any?, label: String): ResolvedVector = when (value) {
        is String -> {
            if (!value.startsWith("embedding:") && !value.startsWith("emb_")) throw invalid("无效的向量引用")
            validateReference(value, label)
            val record = lookupCatalog(value, null)
            ResolvedVector(record.vector.copyOf(), record.spaceId)
        }
        is Map<*, *> -> {
            val kind = value["kind"] as? String
            when (kind) {
                "embedding" -> {
                    val record = resolveEmbeddingReference(value, label)
                    ResolvedVector(record.vector.copyOf(), record.spaceId)
                }
                "vector" -> {
                    val raw = value["values"] ?: value["vector"] ?: throw invalid("$label 缺少 values")
                    val vector = parseNumericVector(raw, label)
                    val space = value["space_id"]?.let {
                        (it as? String) ?: throw invalid("$label.space_id 必须为字符串")
                    }?.also { validateSpaceId(it) }
                    value["dimensions"]?.let { dims ->
                        if (toIntValue(dims, "$label.dimensions") != vector.size) {
                            throw VectorActionException(VectorActionError.DIMENSION_MISMATCH, "$label 维度声明与数值不符")
                        }
                    }
                    ResolvedVector(vector, space)
                }
                else -> throw invalid("$label 必须为 embedding 对象、数值数组或 vector 对象")
            }
        }
        is List<*> -> ResolvedVector(parseNumericVector(value, label), null)
        is Array<*> -> ResolvedVector(parseNumericVector(value.toList(), label), null)
        else -> throw invalid("$label 必须为 embedding 对象或数值数组")
    }

    private fun parseNumericVector(value: Any?, label: String): FloatArray {
        val list = value as? List<*> ?: throw invalid("$label 必须为数值数组")
        if (list.isEmpty() || list.size > MAX_VECTOR_DIMENSIONS) {
            throw invalid("$label 长度必须在 1..$MAX_VECTOR_DIMENSIONS 范围内")
        }
        val vector = FloatArray(list.size)
        for ((index, item) in list.withIndex()) {
            val number = item as? Number ?: throw invalid("$label[$index] 必须为数字")
            val double = number.toDouble()
            if (!double.isFinite()) throw invalid("$label[$index] 不是有限值")
            val float = double.toFloat()
            if (!float.isFinite()) throw invalid("$label[$index] 超出 Float 范围")
            vector[index] = float
        }
        try {
            VectorRules.validateVector(vector, label)
        } catch (error: VectorException) {
            throw mapVectorError(error)
        }
        return vector
    }

    private fun vectorsGet(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(args, setOf("ref", "vector", "resource", "include_values"))
        val candidates = listOfNotNull(args["ref"], args["vector"], args["resource"])
        if (candidates.size != 1) {
            throw invalid("vectors.get 需要且只能提供 ref、vector、resource 之一")
        }
        val record = when {
            args["ref"] != null -> {
                val ref = args["ref"] as? String ?: throw invalid("ref 必须为字符串")
                validateReference(ref, "ref")
                lookupCatalog(ref, null)
            }
            args["vector"] != null -> {
                when (val value = args["vector"]) {
                    is Map<*, *> -> resolveEmbeddingReference(value, "vector")
                    is String -> {
                        validateReference(value, "vector")
                        lookupCatalog(value, null)
                    }
                    else -> throw invalid("vector 必须为 embedding 引用对象或字符串引用")
                }
            }
            else -> {
                when (val value = args["resource"]) {
                    is Map<*, *> -> resolveEmbeddingReference(value, "resource")
                    is String -> {
                        validateReference(value, "resource")
                        lookupCatalog(value, null)
                    }
                    else -> throw invalid("resource 必须为 embedding 引用对象或字符串引用")
                }
            }
        }
        val includeValues = optionalBooleanArg(args, "include_values") ?: false
        val result = LinkedHashMap(embeddingObject(record))
        if (includeValues) {
            if (record.vector.size > MAX_VECTOR_DIMENSIONS) {
                throw invalid("向量数值超过读取上限")
            }
            result["values"] = record.vector.map { it.toDouble() }
        }
        return result
    }

    private fun vectorsSearch(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(
            args,
            setOf(
                "vector", "limit", "top_k", "collection", "exclude_ids", "min_score",
                "source_types", "source_ids", "modalities", "from_time", "to_time",
                "space_id", "sources",
            ),
        )
        val vectorArg = requireArg(args, "vector")
        val resolved = resolveVectorArg(vectorArg, "vector")
        val limit = when {
            args["limit"] != null -> toIntValue(args["limit"], "limit")
            args["top_k"] != null -> toIntValue(args["top_k"], "top_k")
            else -> 10
        }
        if (limit !in 1..MAX_SEARCH_LIMIT) {
            throw invalid("limit 必须在 1..$MAX_SEARCH_LIMIT 范围内")
        }
        val collection = parseCollection(args["collection"])
        val explicitSpace = optionalStringArg(args, "space_id")?.also(::validateSpaceId)
        if (explicitSpace != null && resolved.spaceId != null && explicitSpace != resolved.spaceId) {
            throw VectorActionException(VectorActionError.SPACE_MISMATCH, "查询向量空间与 space_id 不一致")
        }
        val baseSpace = resolved.spaceId ?: explicitSpace ?: currentModelSpace()
        if (baseSpace.startsWith(CUSTOM_COLLECTION_PREFIX)) throw invalid("请使用 collection 选择自定义集合")
        val searchSpace = collectionSpace(collection, baseSpace)
        val filter = buildFilter(args, searchSpace)
        val excludeIds = optionalStringListArg(args, "exclude_ids") ?: emptyList()
        val minScore = optionalNumberArg(args, "min_score")?.let {
            if (!it.isFinite()) throw invalid("min_score 必须是有限值")
            it.toFloat()
        }
        val query = VectorQuery(
            vector = resolved.vector,
            spaceId = searchSpace,
            topK = limit,
            minScore = minScore,
            excludeIds = excludeIds,
            filter = filter,
        )
        val items = mutableListOf<Map<String, Any?>>()
        val seen = hashSetOf<String>()
        val excluded = excludeIds.toSet()
        var k = limit
        while (true) {
            val hits = repository.search(query.copy(topK = k))
            for (hit in hits) {
                if (!seen.add(hit.id) || hit.sourceId in excluded) continue
                val snapshot = if (collection == DEFAULT_COLLECTION && resolveHit != null) {
                    resolveHit.invoke(hit) ?: continue
                } else emptyMap()
                items.add(vectorHitMap(hit) + snapshot)
                if (items.size == limit) break
            }
            if (items.size == limit || hits.size < k || k > Int.MAX_VALUE / 2) break
            k *= 2
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun vectorHitMap(hit: VectorHit): Map<String, Any?> = linkedMapOf(
        "id" to hit.id,
        "kind" to hit.sourceType,
        "ref" to hit.sourceId,
        "version" to hit.sourceVersion,
        "source_type" to hit.sourceType,
        "source_id" to hit.sourceId,
        "modality" to hit.modality,
        "score" to hit.score.toDouble(),
        "start_ms" to hit.startMs,
        "end_ms" to hit.endMs,
        "source_time" to hit.sourceTime,
    )

    private fun vectorsCount(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(
            args,
            setOf(
                "collection", "space_id", "source_types", "source_ids",
                "modalities", "from_time", "to_time", "sources",
            ),
        )
        val collection = parseCollection(args["collection"])
        val explicitSpace = optionalStringArg(args, "space_id")?.also(::validateSpaceId)
        val baseSpace = explicitSpace ?: currentModelSpace()
        val spaceId = collectionSpace(collection, baseSpace)
        val count = repository.count(buildFilter(args, spaceId))
        return linkedMapOf("value" to count)
    }

    private val customUpsertItemKeys = setOf(
        "input", "vector", "id", "source_type", "source_id", "modality",
        "source_version", "start_ms", "end_ms", "source_time", "space_id",
    )

    private data class CustomRecordBuild(
        val collection: String,
        val logicalId: String,
        val record: VectorRecord,
    )

    private fun requireCustomCollectionArg(args: Map<String, Any?>, action: String): String {
        val raw = args["collection"] as? String
            ?: throw invalid("$action 需要显式 collection")
        if (raw.isBlank()) throw invalid("collection 不能为空白")
        validateCollection(raw)
        if (raw == DEFAULT_COLLECTION) {
            throw VectorActionException(
                VectorActionError.PERMISSION_DENIED,
                "系统索引只读，只能随来源更新；写入或删除必须显式命名自定义集合",
            )
        }
        return raw
    }

    private fun buildCustomRecord(
        collection: String,
        args: Map<String, Any?>,
        now: Long,
    ): CustomRecordBuild {
        val input = args["input"]
        val vectorArg = args["vector"]
        if ((input == null) == (vectorArg == null)) {
            throw invalid("自定义集合 upsert 需要且只能提供 input 或 vector 之一")
        }
        val explicitSpace = optionalStringArg(args, "space_id")?.also(::validateSpaceId)
        val baseRecord: VectorRecord
        val baseSpace: String
        if (input != null) {
            baseRecord = embedInternal(input)
            baseSpace = baseRecord.spaceId
            if (explicitSpace != null && explicitSpace != baseSpace) {
                throw VectorActionException(VectorActionError.SPACE_MISMATCH, "输入向量空间与 space_id 不一致")
            }
        } else {
            val resolved = resolveVectorArg(vectorArg, "vector")
            if (explicitSpace != null && resolved.spaceId != null && explicitSpace != resolved.spaceId) {
                throw VectorActionException(VectorActionError.SPACE_MISMATCH, "向量空间与 space_id 不一致")
            }
            baseSpace = resolved.spaceId ?: explicitSpace ?: currentModelSpace()
            val vector = resolved.vector
            val sourceType = optionalNonBlankStringArg(args, "source_type") ?: "custom"
            val sourceId = optionalNonBlankStringArg(args, "source_id")
                ?: ("custom:" + sha256Hex(vector.joinToString(",").toByteArray(Charsets.UTF_8)).take(16))
            val modality = optionalNonBlankStringArg(args, "modality") ?: "custom"
            val record = VectorRecord(
                id = "pending",
                spaceId = baseSpace,
                sourceType = sourceType,
                sourceId = sourceId,
                modality = modality,
                vector = vector.copyOf(),
                startMs = optionalLongArg(args, "start_ms"),
                endMs = optionalLongArg(args, "end_ms"),
                sourceTime = optionalLongArg(args, "source_time"),
                sourceVersion = optionalStringArg(args, "source_version"),
                createdAt = now,
                updatedAt = now,
            )
            try {
                VectorRules.validateRecord(record)
            } catch (error: VectorException) {
                throw mapVectorError(error)
            }
            baseRecord = record
        }
        val logicalId = optionalNonBlankStringArg(args, "id") ?: baseRecord.id
        val record = baseRecord.copy(
            id = customRecordId(collection, baseSpace, logicalId),
            spaceId = collectionSpace(collection, baseSpace),
            sourceType = optionalNonBlankStringArg(args, "source_type") ?: baseRecord.sourceType,
            sourceId = optionalNonBlankStringArg(args, "source_id") ?: baseRecord.sourceId,
            modality = optionalNonBlankStringArg(args, "modality") ?: baseRecord.modality,
            sourceVersion = optionalStringArg(args, "source_version") ?: baseRecord.sourceVersion,
            startMs = optionalLongArg(args, "start_ms") ?: baseRecord.startMs,
            endMs = optionalLongArg(args, "end_ms") ?: baseRecord.endMs,
            sourceTime = optionalLongArg(args, "source_time") ?: baseRecord.sourceTime,
            createdAt = now,
            updatedAt = now,
        )
        try {
            VectorRules.validateRecord(record)
        } catch (error: VectorException) {
            throw mapVectorError(error)
        }
        val existing = repository.get(record.id)
        if (existing != null && existing.spaceId != record.spaceId) {
            throw VectorActionException(
                VectorActionError.ID_CONFLICT,
                "记录 ID 与其它空间（系统索引或另一个自定义集合）冲突",
            )
        }
        return CustomRecordBuild(collection, logicalId, record)
    }

    private fun upsertResult(build: CustomRecordBuild): Map<String, Any?> = linkedMapOf(
        "id" to build.logicalId,
        "record_id" to build.record.id,
        "collection" to build.collection,
        "space_id" to build.record.spaceId,
        "dimensions" to build.record.vector.size,
    )

    private fun vectorsUpsert(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(args, customUpsertItemKeys + "collection")
        val collection = requireCustomCollectionArg(args, "vectors.upsert")
        val now = clock()
        val build = buildCustomRecord(collection, args, now)
        repository.upsert(build.record)
        return upsertResult(build)
    }

    private fun vectorsUpsertBatch(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(args, setOf("collection", "items"))
        val collection = requireCustomCollectionArg(args, "vectors.upsert_batch")
        val rawItems = args["items"] as? List<*> ?: throw invalid("items 必须为数组")
        if (rawItems.size > MAX_BATCH_INPUTS) {
            throw invalid("items 最多 $MAX_BATCH_INPUTS 项")
        }
        val now = clock()
        val items = ArrayList<Map<String, Any?>>(rawItems.size)
        for ((index, raw) in rawItems.withIndex()) {
            items += batchItem {
                val item = stringKeyMap(raw, "items[$index]")
                checkAllowed(item, customUpsertItemKeys, "items[$index]")
                val build = buildCustomRecord(collection, item, now)
                repository.upsert(build.record)
                upsertResult(build)
            }
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private fun resolveDeleteTargetId(
        collection: String,
        idArg: Any?,
        recordIdArg: Any?,
    ): String {
        if ((idArg == null) == (recordIdArg == null)) {
            throw invalid("删除需要且只能提供 id 或 record_id 之一")
        }
        if (idArg != null) {
            val logical = idArg as? String ?: throw invalid("id 必须为字符串")
            if (logical.isBlank()) throw invalid("id 不能为空白")
            if (logical.any { it.isISOControl() } || logical.length > 4_096) {
                throw invalid("id 无效")
            }
            return customRecordId(collection, currentModelSpace(), logical)
        }
        val recordId = recordIdArg as? String ?: throw invalid("record_id 必须为字符串")
        if (recordId.isBlank()) throw invalid("record_id 不能为空白")
        if (recordId.any { it.isISOControl() } || recordId.length > 8_192) {
            throw invalid("record_id 无效")
        }
        return recordId
    }

    private fun deleteCustomIfOwned(collection: String, recordId: String): Boolean {
        val existing = repository.get(recordId) ?: return false
        if (!isCustomCollectionSpace(existing.spaceId, collection)) return false
        return repository.delete(recordId)
    }

    private fun vectorsDelete(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(args, setOf("collection", "id", "record_id"))
        val collection = requireCustomCollectionArg(args, "vectors.delete")
        val target = resolveDeleteTargetId(collection, args["id"], args["record_id"])
        val deleted = deleteCustomIfOwned(collection, target)
        return linkedMapOf("value" to if (deleted) 1L else 0L)
    }

    private fun vectorsDeleteBatch(args: Map<String, Any?>): Map<String, Any?> {
        checkAllowed(args, setOf("collection", "items"))
        val collection = requireCustomCollectionArg(args, "vectors.delete_batch")
        val rawItems = args["items"] as? List<*> ?: throw invalid("items 必须为数组")
        if (rawItems.size > MAX_BATCH_INPUTS) {
            throw invalid("items 最多 $MAX_BATCH_INPUTS 项")
        }
        val items = ArrayList<Map<String, Any?>>(rawItems.size)
        for ((index, raw) in rawItems.withIndex()) {
            items += batchItem {
                val item = stringKeyMap(raw, "items[$index]")
                checkAllowed(item, setOf("id", "record_id"), "items[$index]")
                val idArg = item["id"]
                val recordIdArg = item["record_id"]
                val target = resolveDeleteTargetId(collection, idArg, recordIdArg)
                val deleted = deleteCustomIfOwned(collection, target)
                val result = linkedMapOf<String, Any?>("record_id" to target)
                (idArg as? String)?.let { result["id"] = it }
                result["value"] = if (deleted) 1L else 0L
                result
            }
        }
        return linkedMapOf("items" to items, "next_cursor" to null)
    }

    private inline fun batchItem(block: () -> Map<String, Any?>): Map<String, Any?> = try {
        block()
    } catch (error: VectorActionException) {
        errorItem(error)
    } catch (error: OfflineModelException) {
        errorItem(mapModelError(error))
    } catch (error: VectorException) {
        errorItem(mapVectorError(error))
    } catch (error: SecurityException) {
        errorItem(VectorActionException(VectorActionError.PERMISSION_DENIED, error.message ?: "没有权限", error))
    } catch (error: IllegalArgumentException) {
        errorItem(VectorActionException(VectorActionError.INVALID_ARGUMENT, error.message ?: "参数无效", error))
    } catch (error: Exception) {
        errorItem(
            VectorActionException(
                VectorActionError.INTERNAL_ERROR,
                error.message ?: error.javaClass.simpleName,
                error,
            ),
        )
    }

    private fun stringKeyMap(value: Any?, label: String): Map<String, Any?> {
        val raw = value as? Map<*, *> ?: throw invalid("$label 必须为对象")
        val result = LinkedHashMap<String, Any?>(raw.size)
        for ((key, item) in raw) {
            val stringKey = key as? String ?: throw invalid("$label 的键必须为字符串")
            result[stringKey] = item
        }
        return result
    }

    private fun customRecordId(collection: String, modelSpaceId: String, logicalId: String): String =
        CUSTOM_COLLECTION_PREFIX + encodeCollection(collection) + "|" +
            encodeCollection(modelSpaceId) + "|" + logicalId

    private fun isCustomCollectionSpace(spaceId: String, collection: String): Boolean =
        spaceId.startsWith(CUSTOM_COLLECTION_PREFIX + encodeCollection(collection) + "|")

    private fun buildFilter(args: Map<String, Any?>, spaceId: String): VectorFilter {
        val sourceTypes = optionalStringListArg(args, "source_types")
            ?: optionalStringListArg(args, "sources")
        return VectorFilter(
            sourceTypes = sourceTypes,
            sourceIds = optionalStringListArg(args, "source_ids"),
            modalities = optionalStringListArg(args, "modalities"),
            spaceId = spaceId,
            fromTime = optionalLongArg(args, "from_time"),
            toTime = optionalLongArg(args, "to_time"),
        )
    }

    private fun currentModelSpace(): String = activeEngine().info().spaceId

    private fun parseCollection(value: Any?): String {
        if (value == null) return DEFAULT_COLLECTION
        val collection = value as? String ?: throw invalid("collection 必须为字符串")
        if (collection.isBlank()) throw invalid("collection 不能为空白")
        validateCollection(collection)
        return collection
    }

    private fun validateCollection(collection: String) {
        if (collection.length > MAX_COLLECTION_LENGTH) {
            throw invalid("collection 名称过长")
        }
        if (collection.any { it.isISOControl() }) {
            throw invalid("collection 名称包含控制字符")
        }
    }

    internal fun collectionSpace(collection: String, modelSpaceId: String): String =
        if (collection == DEFAULT_COLLECTION) modelSpaceId
        else CUSTOM_COLLECTION_PREFIX + encodeCollection(collection) + "|" + modelSpaceId

    private fun encodeCollection(collection: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(collection.toByteArray(Charsets.UTF_8))

    private fun validateReference(value: String, label: String) {
        if (value.isBlank()) throw invalid("$label 不能为空白")
        if (value.length > 4_096) throw invalid("$label 过长")
        if (value.any { it.isISOControl() || it.isWhitespace() }) {
            throw invalid("$label 包含无效字符")
        }
        if (value.contains("://") || value.startsWith("/") || value.startsWith("\\") ||
            value.contains("..") || value.contains('\\')
        ) {
            throw invalid("$label 必须是手机签发的引用，不能是路径或 URI")
        }
    }

    private fun validateSpaceId(space: String) {
        if (space.isBlank()) throw invalid("space_id 不能为空白")
        if (space.length > 2_048) throw invalid("space_id 过长")
        if (space.any { it.isISOControl() }) throw invalid("space_id 包含控制字符")
    }

    private fun checkAllowed(
        args: Map<String, Any?>,
        allowed: Set<String>,
        label: String? = null,
    ) {
        for (key in args.keys) {
            if (key !in allowed) {
                throw invalid(if (label == null) "不支持的参数：$key" else "$label 不支持参数：$key")
            }
        }
    }

    private fun requireArg(args: Map<String, Any?>, key: String): Any? {
        if (!args.containsKey(key) || args[key] == null) throw invalid("缺少参数 $key")
        return args[key]
    }

    private fun requireStringArg(args: Map<String, Any?>, key: String): String {
        val value = requireArg(args, key)
        return value as? String ?: throw invalid("$key 必须为字符串")
    }

    private fun optionalStringArg(args: Map<String, Any?>, key: String): String? {
        if (!args.containsKey(key)) return null
        val value = args[key] ?: return null
        return value as? String ?: throw invalid("$key 必须为字符串")
    }

    private fun optionalNonBlankStringArg(args: Map<String, Any?>, key: String): String? {
        val value = optionalStringArg(args, key) ?: return null
        if (value.isBlank()) throw invalid("$key 不能为空白")
        return value
    }

    private fun optionalLongArg(args: Map<String, Any?>, key: String): Long? {
        if (!args.containsKey(key)) return null
        val value = args[key] ?: return null
        return toLongValue(value, key)
    }

    private fun optionalLongFromMap(map: Map<*, *>, key: String, label: String): Long? {
        if (!map.containsKey(key)) return null
        val value = map[key] ?: return null
        return toLongValue(value, label)
    }

    private fun optionalNumberArg(args: Map<String, Any?>, key: String): Double? {
        if (!args.containsKey(key)) return null
        val value = args[key] ?: return null
        val number = value as? Number ?: throw invalid("$key 必须为数字")
        val result = number.toDouble()
        if (!result.isFinite()) throw invalid("$key 必须是有限值")
        return result
    }

    private fun optionalBooleanArg(args: Map<String, Any?>, key: String): Boolean? {
        if (!args.containsKey(key)) return null
        val value = args[key] ?: return null
        return value as? Boolean ?: throw invalid("$key 必须为布尔值")
    }

    private fun optionalStringListArg(args: Map<String, Any?>, key: String): List<String>? {
        if (!args.containsKey(key)) return null
        val value = args[key] ?: return null
        val list = value as? List<*> ?: throw invalid("$key 必须为字符串数组")
        val result = ArrayList<String>(list.size)
        for ((index, item) in list.withIndex()) {
            val text = item as? String ?: throw invalid("$key[$index] 必须为字符串")
            if (text.isBlank()) throw invalid("$key[$index] 不能为空白")
            result += text
        }
        return result
    }

    private fun toLongValue(value: Any?, label: String): Long {
        val number = value as? Number ?: throw invalid("$label 必须为整数")
        return when (number) {
            is Long -> number
            is Int -> number.toLong()
            is Short -> number.toLong()
            is Byte -> number.toLong()
            else -> {
                val double = number.toDouble()
                if (!double.isFinite() || double != Math.rint(double) ||
                    double < Long.MIN_VALUE.toDouble() || double > Long.MAX_VALUE.toDouble()
                ) {
                    throw invalid("$label 必须为整数")
                }
                double.toLong()
            }
        }
    }

    private fun toIntValue(value: Any?, label: String): Int {
        val long = toLongValue(value, label)
        if (long < Int.MIN_VALUE || long > Int.MAX_VALUE) throw invalid("$label 超出整数范围")
        return long.toInt()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun parseAction(name: String): Pair<String, String> {
        val trimmed = name.trim()
        val parts = trimmed.split('.', '/')
        if (parts.size == 1) {
            val action = parts[0]
            return when {
                action in embeddingActionNames -> "embedding" to action
                action in vectorActionNames -> "vectors" to action
                else -> throw invalid("未知动作：$name")
            }
        }
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw invalid("动作名格式无效：$name")
        }
        val group = parts[0]
        val action = parts[1]
        val valid = when (group) {
            "embedding" -> action in embeddingActionNames
            "vectors" -> action in vectorActionNames
            else -> false
        }
        if (!valid) throw invalid("未知动作：$name")
        return group to action
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (error: VectorActionException) {
        throw error
    } catch (error: OfflineModelException) {
        throw mapModelError(error)
    } catch (error: VectorException) {
        throw mapVectorError(error)
    } catch (error: SecurityException) {
        throw VectorActionException(VectorActionError.PERMISSION_DENIED, error.message ?: "没有权限", error)
    } catch (error: IllegalArgumentException) {
        throw VectorActionException(VectorActionError.INVALID_ARGUMENT, error.message ?: "参数无效", error)
    } catch (error: Exception) {
        throw VectorActionException(
            VectorActionError.INTERNAL_ERROR,
            error.message ?: error.javaClass.simpleName,
            error,
        )
    }

    private fun invalid(message: String): VectorActionException =
        VectorActionException(VectorActionError.INVALID_ARGUMENT, message)
}
