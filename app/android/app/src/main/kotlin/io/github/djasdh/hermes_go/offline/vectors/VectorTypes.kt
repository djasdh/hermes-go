package io.github.djasdh.hermes_go.offline.vectors

/** 只保存向量与索引字段；原件、详情和媒体内容由调用方按引用回源。 */
data class VectorRecord(
    val id: String,
    val spaceId: String,
    val sourceType: String,
    val sourceId: String,
    val modality: String,
    val vector: FloatArray,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val sourceTime: Long? = null,
    val sourceVersion: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 过滤条件；null 表示不过滤，空列表表示该条件不允许任何值。时间区间左闭右开。 */
data class VectorFilter(
    val sourceTypes: List<String>? = null,
    val sourceIds: List<String>? = null,
    val modalities: List<String>? = null,
    val spaceId: String? = null,
    val fromTime: Long? = null,
    val toTime: Long? = null,
)

data class VectorQuery(
    val vector: FloatArray,
    val spaceId: String,
    val topK: Int,
    val minScore: Float? = null,
    val excludeIds: List<String> = emptyList(),
    val filter: VectorFilter? = null,
)

data class VectorHit(
    val id: String,
    val sourceType: String,
    val sourceId: String,
    val modality: String,
    val score: Float,
    val startMs: Long?,
    val endMs: Long?,
    val sourceTime: Long?,
    val sourceVersion: String? = null,
)

/** storageBytes 为显式数据库文件当前占用的字节数；spaceIds 按升序排列。 */
data class VectorStats(
    val recordCount: Long,
    val sourceCount: Long,
    val storageBytes: Long,
    val spaceIds: List<String>,
)

/** 向量库可区分的失败类型，避免把参数错误、维度冲突和存储失败混在一起。 */
sealed class VectorException(message: String, cause: Throwable? = null) : Exception(message, cause)

class InvalidVectorArgumentException(message: String) : VectorException(message)

class ZeroVectorException(message: String = "向量不能为零向量") : VectorException(message)

class NonFiniteVectorException(message: String) : VectorException(message)

class DimensionConflictException(message: String) : VectorException(message)

class VectorDecodingException(message: String, cause: Throwable? = null) : VectorException(message, cause)

class VectorPermissionException(message: String, cause: Throwable? = null) : VectorException(message, cause)

class VectorDatabaseException(message: String, cause: Throwable? = null) : VectorException(message, cause)
