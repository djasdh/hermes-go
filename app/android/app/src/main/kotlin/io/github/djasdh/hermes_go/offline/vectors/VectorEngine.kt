package io.github.djasdh.hermes_go.offline.vectors

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import kotlin.math.sqrt

/** 向量校验、余弦相似度和过滤规则的纯逻辑，不依赖 Android，便于 JVM 单测。 */
object VectorRules {
    fun validateRecord(record: VectorRecord) {
        requireText(record.id, "id")
        requireText(record.spaceId, "spaceId")
        requireText(record.sourceType, "sourceType")
        requireText(record.sourceId, "sourceId")
        requireText(record.modality, "modality")
        validateVector(record.vector, "记录向量")
        val start = record.startMs
        val end = record.endMs
        if (start != null && start < 0) {
            throw InvalidVectorArgumentException("startMs 不能为负数")
        }
        if (end != null) {
            if (start == null) {
                throw InvalidVectorArgumentException("提供 endMs 时必须同时提供 startMs")
            }
            if (end < 0) {
                throw InvalidVectorArgumentException("endMs 不能为负数")
            }
            if (end < start) {
                throw InvalidVectorArgumentException("endMs 不能小于 startMs")
            }
        }
    }

    fun validateVector(vector: FloatArray, label: String = "向量") {
        if (vector.isEmpty()) {
            throw InvalidVectorArgumentException("$label 不能为空")
        }
        var allZero = true
        for ((index, value) in vector.withIndex()) {
            if (!value.isFinite()) {
                throw NonFiniteVectorException("$label 第 $index 个分量不是有限值")
            }
            if (value != 0f) allZero = false
        }
        if (allZero) throw ZeroVectorException("$label 不能为零向量")
    }

    fun validateFilter(filter: VectorFilter) {
        filter.spaceId?.let { requireText(it, "filter.spaceId") }
        validateTextList(filter.sourceTypes, "filter.sourceTypes")
        validateTextList(filter.sourceIds, "filter.sourceIds")
        validateTextList(filter.modalities, "filter.modalities")
        val from = filter.fromTime
        val to = filter.toTime
        if (from != null && to != null && from > to) {
            throw InvalidVectorArgumentException("fromTime 不能大于 toTime")
        }
    }

    fun validateQuery(query: VectorQuery) {
        validateVector(query.vector, "查询向量")
        requireText(query.spaceId, "spaceId")
        if (query.topK <= 0) {
            throw InvalidVectorArgumentException("topK 必须大于 0")
        }
        query.minScore?.let {
            if (!it.isFinite()) {
                throw InvalidVectorArgumentException("minScore 必须是有限值")
            }
        }
        validateTextList(query.excludeIds, "excludeIds")
        query.filter?.let(::validateFilter)
    }

    private fun validateTextList(values: List<String>?, label: String) {
        values ?: return
        for ((index, value) in values.withIndex()) {
            if (value.isBlank()) {
                throw InvalidVectorArgumentException("$label 第 $index 项不能为空白")
            }
        }
    }

    private fun requireText(value: String, label: String) {
        if (value.isBlank()) {
            throw InvalidVectorArgumentException("$label 不能为空白")
        }
    }
}

/** 过滤条件匹配；提供 fromTime/toTime 时，没有 sourceTime 的记录不匹配。 */
object VectorFilterMatcher {
    fun matches(record: VectorRecord, filter: VectorFilter): Boolean {
        filter.sourceTypes?.let { if (record.sourceType !in it) return false }
        filter.sourceIds?.let { if (record.sourceId !in it) return false }
        filter.modalities?.let { if (record.modality !in it) return false }
        filter.spaceId?.let { if (record.spaceId != it) return false }
        val sourceTime = record.sourceTime
        filter.fromTime?.let { from ->
            if (sourceTime == null || sourceTime < from) return false
        }
        filter.toTime?.let { to ->
            if (sourceTime == null || sourceTime >= to) return false
        }
        return true
    }
}

/** 余弦相似度计算，使用 Double 累加降低 Float 误差；结果限制在 [-1, 1]。 */
object VectorMath {
    fun cosineSimilarity(left: FloatArray, right: FloatArray): Float {
        if (left.size != right.size) {
            throw DimensionConflictException("向量维度不一致：${left.size} 与 ${right.size}")
        }
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        for (index in left.indices) {
            val l = left[index].toDouble()
            val r = right[index].toDouble()
            dot += l * r
            leftNorm += l * l
            rightNorm += r * r
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) {
            throw ZeroVectorException("余弦相似度不接受零向量")
        }
        val value = dot / (sqrt(leftNorm) * sqrt(rightNorm))
        return value.coerceIn(-1.0, 1.0).toFloat()
    }
}

/** 在给定记录集合上执行与存储无关的检索规则；SQLite 实现负责显式读写数据库。 */
object VectorSearchEngine {
    fun search(records: List<VectorRecord>, query: VectorQuery): List<VectorHit> {
        val scan = Scan(query)
        for (record in records) scan.accept(record)
        return scan.finish()
    }

    /**
     * 单条扫描累积器：逐条接收记录，只在内存中保留 topK 个候选。
     * SQLite 层可在游标循环中直接喂入记录，避免把整个空间的向量装入内存。
     */
    class Scan(query: VectorQuery) {
        private val query: VectorQuery = query
        private val filter: VectorFilter? = query.filter
        private val excluded: Set<String> = query.excludeIds.toHashSet()
        private val minScore: Float? = query.minScore
        private val topK: Int = query.topK
        private val contradictorySpace: Boolean
        private var dimensions: Int? = null
        // 堆顶为当前保留结果中最差的一项（分数低者、同分 id 大者），便于 O(log K) 淘汰。
        private val heap = PriorityQueue<VectorHit>(worstFirst)

        init {
            VectorRules.validateQuery(query)
            // 查询空间与过滤空间互斥时没有命中，保持不同空间隔离。
            contradictorySpace = filter?.spaceId != null && filter.spaceId != query.spaceId
        }

        fun accept(record: VectorRecord) {
            if (contradictorySpace) return
            if (record.spaceId != query.spaceId) return
            VectorRules.validateRecord(record)
            val expected = dimensions
            if (expected == null) {
                dimensions = record.vector.size
                if (query.vector.size != record.vector.size) {
                    throw DimensionConflictException(
                        "查询向量维度 ${query.vector.size} 与空间 ${query.spaceId} 的维度 ${record.vector.size} 不一致",
                    )
                }
            } else if (record.vector.size != expected) {
                throw DimensionConflictException(
                    "向量空间 ${query.spaceId} 内存在维度不一致的记录",
                )
            }
            if (record.id in excluded) return
            if (filter != null && !VectorFilterMatcher.matches(record, filter)) return
            val score = VectorMath.cosineSimilarity(query.vector, record.vector)
            if (minScore != null && score < minScore) return
            val hit = VectorHit(
                id = record.id,
                sourceType = record.sourceType,
                sourceId = record.sourceId,
                modality = record.modality,
                score = score,
                startMs = record.startMs,
                endMs = record.endMs,
                sourceTime = record.sourceTime,
                sourceVersion = record.sourceVersion,
            )
            if (heap.size < topK) {
                heap.add(hit)
            } else {
                val worst = heap.peek() ?: return
                // worstFirst 中值越大表示越优；仅当新结果优于堆顶时替换。
                if (worstFirst.compare(hit, worst) > 0) {
                    heap.poll()
                    heap.add(hit)
                }
            }
        }

        fun finish(): List<VectorHit> {
            if (contradictorySpace) return emptyList()
            // 分数降序；同分按 id 升序保证结果稳定。
            return heap.toList().sortedWith(bestFirst)
        }

        private companion object {
            val bestFirst: Comparator<VectorHit> =
                compareByDescending<VectorHit> { it.score }.thenBy { it.id }
            val worstFirst: Comparator<VectorHit> =
                compareBy<VectorHit> { it.score }.thenByDescending { it.id }
        }
    }
}

/** SQLite BLOB 的固定小端 Float32 编解码；解码长度不符时明确失败。 */
object VectorCodec {
    fun encode(vector: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(vector.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in vector) buffer.putFloat(value)
        return buffer.array()
    }

    fun decode(bytes: ByteArray, dimensions: Int): FloatArray {
        if (dimensions <= 0) {
            throw VectorDecodingException("向量维度必须大于 0，实际为 $dimensions")
        }
        val expectedBytes = dimensions.toLong() * Float.SIZE_BYTES.toLong()
        if (bytes.size.toLong() != expectedBytes) {
            throw VectorDecodingException("向量数据长度 ${bytes.size} 与维度 $dimensions 不匹配")
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(dimensions) { buffer.float }
    }
}
