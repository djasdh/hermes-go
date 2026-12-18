package io.github.djasdh.hermes_go.offline.vectors

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VectorEngineTest {
    private fun record(
        id: String,
        vector: FloatArray,
        spaceId: String = "space-a",
        sourceType: String = "album",
        sourceId: String = id,
        modality: String = "image",
        startMs: Long? = null,
        endMs: Long? = null,
        sourceTime: Long? = 1_000L,
    ) = VectorRecord(
        id = id,
        spaceId = spaceId,
        sourceType = sourceType,
        sourceId = sourceId,
        modality = modality,
        vector = vector,
        startMs = startMs,
        endMs = endMs,
        sourceTime = sourceTime,
        sourceVersion = "v1",
        createdAt = 100L,
        updatedAt = 100L,
    )

    @Test fun searchRanksByCosineAndAppliesTopKMinScoreAndExclusions() {
        val records = listOf(
            record("a", floatArrayOf(1f, 0f)),
            record("b", floatArrayOf(0.8f, 0.6f)),
            record("c", floatArrayOf(0f, 1f)),
            record("d", floatArrayOf(-1f, 0f)),
        )
        val all = VectorSearchEngine.search(
            records,
            VectorQuery(vector = floatArrayOf(1f, 0f), spaceId = "space-a", topK = 10),
        )
        assertEquals(listOf("a", "b", "c", "d"), all.map { it.id })
        assertEquals("v1", all.first().sourceVersion)
        assertEquals(1f, all[0].score, 1e-5f)
        assertEquals(0.8f, all[1].score, 1e-5f)

        val limited = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 2,
                minScore = 0.5f,
                excludeIds = listOf("a"),
            ),
        )
        assertEquals(listOf("b"), limited.map { it.id })
        assertEquals("b", limited.single().sourceId)
    }

    @Test fun searchIsolatesSpacesAndAppliesArrayAndTimeFilters() {
        val records = listOf(
            record("a", floatArrayOf(1f, 0f), sourceType = "album", sourceTime = 1_000L),
            record("b", floatArrayOf(1f, 0f), sourceType = "calendar", sourceTime = 2_000L),
            record("c", floatArrayOf(1f, 0f), sourceType = "album", sourceTime = null),
            record("other-space", floatArrayOf(1f, 0f), spaceId = "space-b", sourceTime = 1_000L),
        )
        val byType = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 10,
                filter = VectorFilter(sourceTypes = listOf("album")),
            ),
        )
        assertEquals(setOf("a", "c"), byType.map { it.id }.toSet())

        // 时间区间左闭右开；没有 sourceTime 的记录在时间过滤下不命中。
        val atStart = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 10,
                filter = VectorFilter(fromTime = 1_000L, toTime = 2_000L),
            ),
        )
        assertEquals(listOf("a"), atStart.map { it.id })

        val atEnd = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 10,
                filter = VectorFilter(fromTime = 2_000L, toTime = 3_000L),
            ),
        )
        assertEquals(listOf("b"), atEnd.map { it.id })

        val emptyType = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 10,
                filter = VectorFilter(sourceTypes = emptyList()),
            ),
        )
        assertTrue(emptyType.isEmpty())

        val wrongSpaceFilter = VectorSearchEngine.search(
            records,
            VectorQuery(
                vector = floatArrayOf(1f, 0f),
                spaceId = "space-a",
                topK = 10,
                filter = VectorFilter(spaceId = "space-b"),
            ),
        )
        assertTrue(wrongSpaceFilter.isEmpty())
    }

    @Test fun searchTieBreaksByIdAndRejectsDimensionMismatch() {
        val records = listOf(
            record("b", floatArrayOf(1f, 0f)),
            record("a", floatArrayOf(2f, 0f)),
        )
        val hits = VectorSearchEngine.search(
            records,
            VectorQuery(vector = floatArrayOf(1f, 0f), spaceId = "space-a", topK = 10),
        )
        assertEquals(listOf("a", "b"), hits.map { it.id })

        // topK 堆被填满后仍按“分数降序、同分 id 升序”保留最优结果。
        val bounded = VectorSearchEngine.search(
            listOf(
                record("z", floatArrayOf(1f, 0f)),
                record("b", floatArrayOf(1f, 0f)),
                record("a", floatArrayOf(1f, 0f)),
                record("low", floatArrayOf(0f, 1f)),
            ),
            VectorQuery(vector = floatArrayOf(1f, 0f), spaceId = "space-a", topK = 2),
        )
        assertEquals(listOf("a", "b"), bounded.map { it.id })

        assertThrows(DimensionConflictException::class.java) {
            VectorSearchEngine.search(
                records,
                VectorQuery(vector = floatArrayOf(1f, 0f, 0f), spaceId = "space-a", topK = 1),
            )
        }
    }

    @Test fun cosineSimilarityHandlesKnownValuesAndRejectsInvalidVectors() {
        assertEquals(1f, VectorMath.cosineSimilarity(floatArrayOf(3f, 4f), floatArrayOf(6f, 8f)), 1e-5f)
        assertEquals(0f, VectorMath.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-5f)
        assertEquals(-1f, VectorMath.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f)), 1e-5f)
        assertThrows(ZeroVectorException::class.java) {
            VectorMath.cosineSimilarity(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f))
        }
        assertThrows(DimensionConflictException::class.java) {
            VectorMath.cosineSimilarity(floatArrayOf(1f), floatArrayOf(1f, 0f))
        }
    }

    @Test fun validationRejectsZeroNonFiniteDimensionAndRangeErrors() {
        assertThrows(ZeroVectorException::class.java) {
            VectorRules.validateRecord(record("zero", floatArrayOf(0f, 0f)))
        }
        assertThrows(NonFiniteVectorException::class.java) {
            VectorRules.validateRecord(record("nan", floatArrayOf(Float.NaN, 1f)))
        }
        assertThrows(NonFiniteVectorException::class.java) {
            VectorRules.validateRecord(record("inf", floatArrayOf(Float.POSITIVE_INFINITY, 1f)))
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorRules.validateRecord(record("blank", floatArrayOf(1f), spaceId = " "))
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorRules.validateRecord(record("bad-range", floatArrayOf(1f), startMs = 20L, endMs = 10L))
        }
        assertThrows(ZeroVectorException::class.java) {
            VectorSearchEngine.search(
                listOf(record("a", floatArrayOf(1f))),
                VectorQuery(vector = floatArrayOf(0f), spaceId = "space-a", topK = 1),
            )
        }
        assertThrows(NonFiniteVectorException::class.java) {
            VectorSearchEngine.search(
                listOf(record("a", floatArrayOf(1f))),
                VectorQuery(vector = floatArrayOf(Float.NaN), spaceId = "space-a", topK = 1),
            )
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorSearchEngine.search(
                listOf(record("a", floatArrayOf(1f))),
                VectorQuery(vector = floatArrayOf(1f), spaceId = "space-a", topK = 0),
            )
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorRules.validateFilter(VectorFilter(fromTime = 200L, toTime = 100L))
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorRules.validateQuery(
                VectorQuery(
                    vector = floatArrayOf(1f),
                    spaceId = "space-a",
                    topK = 1,
                    minScore = Float.NaN,
                ),
            )
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorRules.validateQuery(
                VectorQuery(
                    vector = floatArrayOf(1f),
                    spaceId = "space-a",
                    topK = 1,
                    excludeIds = listOf(" "),
                ),
            )
        }
    }

    @Test fun codecRoundTripsAndRejectsCorruptLengths() {
        val original = floatArrayOf(1.5f, -2.0f, 0.25f)
        val bytes = VectorCodec.encode(original)
        assertEquals(12, bytes.size)
        assertArrayEquals(original, VectorCodec.decode(bytes, original.size), 0f)

        assertThrows(VectorDecodingException::class.java) {
            VectorCodec.decode(bytes, 2)
        }
        assertThrows(VectorDecodingException::class.java) {
            VectorCodec.decode(bytes, 0)
        }
    }

    @Test fun storeRejectsInvalidArgumentsBeforeTouchingDatabase() {
        val store = VectorStore(File("build/tmp/vector-store-should-not-open.db"))
        assertThrows(ZeroVectorException::class.java) {
            store.upsert(record("zero", floatArrayOf(0f, 0f)))
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            store.search(VectorQuery(vector = floatArrayOf(1f), spaceId = "space-a", topK = 0))
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            store.get(" ")
        }
        assertThrows(InvalidVectorArgumentException::class.java) {
            VectorStore(File(".")).clear()
        }
        assertFalse(File("build/tmp/vector-store-should-not-open.db").exists())
    }
}
