package io.github.djasdh.hermes_go.offline.vectors

import android.database.sqlite.SQLiteDatabase
import android.test.AndroidTestCase
import java.io.File
import java.util.Random

/** 必须在安装后的 APK 中运行：验证扩展加载、原库兼容以及 SQL 检索语义。 */
@Suppress("DEPRECATION")
class VectorStoreDeviceTest : AndroidTestCase() {
    private lateinit var file: File
    private lateinit var store: VectorStore

    override fun setUp() {
        super.setUp()
        file = File.createTempFile("vector-test", ".db", context.cacheDir)
        store = VectorStore(file)
    }

    override fun tearDown() {
        SQLiteDatabase.deleteDatabase(file)
        super.tearDown()
    }

    private fun item(id: String, values: FloatArray = floatArrayOf(1f, 0f)) = VectorRecord(
        id, "space", "video", "media:1", "frame", values, 100, 200, 10, "v1", 1, 2,
    )

    fun testLegacyBlobAndFilteredRanking() {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""CREATE TABLE vectors (id TEXT PRIMARY KEY NOT NULL, space_id TEXT NOT NULL,
                source_type TEXT NOT NULL, source_id TEXT NOT NULL, modality TEXT NOT NULL,
                vector BLOB NOT NULL, dimensions INTEGER NOT NULL, start_ms INTEGER, end_ms INTEGER,
                source_time INTEGER, source_version TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""")
            db.execSQL("""INSERT INTO vectors VALUES ('legacy','space','video','media:1','frame',
                X'0000803F00000000',2,100,200,10,'v1',1,2)""")
        }
        val query = VectorQuery(floatArrayOf(1f, 0f), "space", 2)
        assertEquals("legacy", store.search(query).single().id)
        assertEquals("v1", store.search(query).single().sourceVersion)
        val records = listOf(
            item("legacy"), item("b"), item("a'"), item("hidden").copy(sourceTime = null),
            item("end").copy(sourceTime = 20), item("wrong").copy(modality = "audio"),
            item("other", floatArrayOf(1f)).copy(spaceId = "other"), item("negative", floatArrayOf(-1f, 0f)),
        )
        store.upsertBatch(records.drop(1))
        val filter = VectorFilter(listOf("video"), listOf("media:1"), listOf("frame"), "space", 10, 20)
        val filtered = query.copy(filter = filter, excludeIds = listOf("b"), minScore = 0f, topK = 5)
        assertEquals(VectorSearchEngine.search(records, filtered), store.search(filtered))
        assertEquals(4L, store.count(filter))
        assertTrue(store.search(query.copy(filter = VectorFilter(sourceIds = emptyList()))).isEmpty())
        assertEquals(4L, store.deleteByFilter(filter))
        assertEquals(4L, store.getStats().recordCount)
        assertNull(store.get("legacy"))
    }

    fun testTransactionRollbackAndReplacement() {
        store.upsert(item("old"))
        try {
            store.upsertBatch(listOf(item("new"), item("bad", floatArrayOf(1f))))
            fail("同空间维度不一致应回滚整批")
        } catch (_: DimensionConflictException) {
            assertNull(store.get("new"))
        }
        val replacement = item("old", floatArrayOf(0f, 1f)).copy(sourceVersion = null, sourceTime = null)
        store.upsert(replacement)
        val result = store.get("old")!!
        assertTrue(result.vector.contentEquals(replacement.vector))
        assertNull(result.sourceVersion)
        assertEquals(0f, store.search(VectorQuery(floatArrayOf(1f, 0f), "space", 1)).single().score, 0.00001f)
        assertTrue(store.delete("old"))
        assertFalse(store.delete("old"))
    }

    fun testWideSearchAndNarrowFilter() {
        val random = Random(42)
        val records = List(1024) { i ->
            item("$i", FloatArray(768) { random.nextFloat() - 0.5f }).copy(sourceTime = i.toLong())
        }
        store.upsertBatch(records)
        for (filter in listOf(null, VectorFilter(fromTime = 100, toTime = 200))) {
            val query = VectorQuery(records[102].vector, "space", 10, filter = filter)
            val expected = VectorSearchEngine.search(records, query)
            val actual = store.search(query)
            assertEquals(expected.map { it.id }, actual.map { it.id })
            expected.zip(actual).forEach { (a, b) -> assertEquals(a.score, b.score, 0.00001f) }
        }
        store.clear()
        assertEquals(0L, store.count())
    }

    @android.test.suitebuilder.annotation.LargeTest
    fun testOldVectorInHundredThousandRows() {
        val random = Random(42)
        lateinit var target: FloatArray
        val start = android.os.SystemClock.elapsedRealtime()
        repeat(100) { batch ->
            store.upsertBatch(List(1000) { offset ->
                val id = batch * 1000 + offset
                val vector = FloatArray(768) { random.nextFloat() - 0.5f }
                if (id == 102) target = vector
                item(id.toString(), vector).copy(sourceType = if (id % 2 == 0) "photo" else "video", sourceTime = id.toLong())
            })
        }
        android.util.Log.i("VectorStoreTest", "写入耗时 ${android.os.SystemClock.elapsedRealtime() - start} ms，${store.getStats()}")
        val narrow = VectorFilter(sourceTypes = listOf("photo"), fromTime = 100, toTime = 200)
        for (filter in listOf(null, narrow)) {
            val query = VectorQuery(target, "space", 10, filter = filter)
            repeat(4) {
                val before = android.os.SystemClock.elapsedRealtime()
                val hits = store.search(query)
                android.util.Log.i("VectorStoreTest", "过滤=${filter != null}，查询耗时 ${android.os.SystemClock.elapsedRealtime() - before} ms")
                assertEquals(10, hits.size)
                assertEquals("102", hits.first().id)
                if (filter != null) assertTrue(hits.all { it.sourceType == "photo" && it.sourceTime!! in 100L..199L })
            }
        }
    }
}
