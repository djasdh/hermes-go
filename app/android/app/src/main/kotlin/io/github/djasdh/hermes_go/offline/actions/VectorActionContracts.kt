package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.EmbeddingModelInfo
import io.github.djasdh.hermes_go.offline.models.EmbeddingResult
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStats

/** 结构化动作错误；[code] 供上层 SDK/工具映射为可分支处理的错误。 */
class VectorActionException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    override fun toString(): String = "VectorActionException($code): ${message.orEmpty()}"
}

internal object VectorActionError {
    const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
    const val NOT_FOUND = "NOT_FOUND"
    const val VERSION_MISMATCH = "VERSION_MISMATCH"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE"
    const val INFERENCE_FAILED = "INFERENCE_FAILED"
    const val DECODE_FAILED = "DECODE_FAILED"
    const val DIMENSION_MISMATCH = "DIMENSION_MISMATCH"
    const val SPACE_MISMATCH = "SPACE_MISMATCH"
    const val STORAGE_ERROR = "STORAGE_ERROR"
    const val MEDIA_UNAVAILABLE = "MEDIA_UNAVAILABLE"
    const val INTERNAL_ERROR = "INTERNAL_ERROR"
    const val ID_CONFLICT = "ID_CONFLICT"
}

internal data class EmbeddingEngineInfo(
    val info: EmbeddingModelInfo,
    val spaceId: String,
    val dimensions: Int,
    val normalized: Boolean,
    val modelPath: String,
)

internal interface EmbeddingEngine : AutoCloseable {
    fun info(): EmbeddingEngineInfo
    fun embedText(text: String): EmbeddingResult
    fun embedImage(input: ImageInput): EmbeddingResult
    fun embedAudio(input: AudioInput): EmbeddingResult
}

internal interface MediaInputSource {
    fun image(resource: Any?): ImageInput
    fun audio(resource: Any?): AudioInput
}

internal data class EmbeddingObjectRecord(
    val ref: String,
    val version: String,
    val spaceId: String,
    val dimensions: Int,
    val modality: String,
    val modelId: String,
    val modelVersion: String,
    val vector: FloatArray,
    val sourceType: String?,
    val sourceId: String?,
    val sourceVersion: String?,
    val startMs: Long?,
    val endMs: Long?,
    val sourceTime: Long?,
    val createdAt: Long,
    val expiresAt: Long,
)

internal interface EmbeddingCatalog {
    fun save(record: EmbeddingObjectRecord)
    fun get(ref: String): EmbeddingObjectRecord?
    fun delete(ref: String): Boolean
    fun deleteExpired(now: Long): Int
}

internal interface VectorRepository {
    fun upsert(record: VectorRecord)
    fun upsertBatch(records: List<VectorRecord>)
    fun get(id: String): VectorRecord?
    fun search(query: VectorQuery): List<VectorHit>
    fun delete(id: String): Boolean
    fun deleteByFilter(filter: VectorFilter): Long
    fun count(filter: VectorFilter? = null): Long
    fun getStats(): VectorStats
    fun clear()
}
