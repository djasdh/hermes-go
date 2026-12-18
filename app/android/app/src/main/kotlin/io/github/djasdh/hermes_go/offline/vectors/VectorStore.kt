package io.github.djasdh.hermes_go.offline.vectors

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File

/** 每次调用独立打开私有库；所有操作使用同一套 SQLite 实现，兼容原有小端 Float32 表。 */
class VectorStore(private val databaseFile: File) {
    constructor(databasePath: String) : this(File(databasePath))

    fun upsert(record: VectorRecord) = upsertBatch(listOf(record))

    fun upsertBatch(records: List<VectorRecord>) {
        records.forEach(VectorRules::validateRecord)
        if (records.isEmpty()) return
        withDatabase { db ->
            db.transaction(write = true) {
                db.prepare(
                    """INSERT OR REPLACE INTO vectors
                       (id, space_id, source_type, source_id, modality, vector, dimensions,
                        start_ms, end_ms, source_time, source_version, created_at, updated_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ).use { stmt ->
                    for (record in records) {
                        db.checkDimensions(record.spaceId, record.vector.size)
                        stmt.bindText(1, record.id)
                        stmt.bindText(2, record.spaceId)
                        stmt.bindText(3, record.sourceType)
                        stmt.bindText(4, record.sourceId)
                        stmt.bindText(5, record.modality)
                        stmt.bindBlob(6, VectorCodec.encode(record.vector))
                        stmt.bindInt(7, record.vector.size)
                        stmt.bindNullableLong(8, record.startMs)
                        stmt.bindNullableLong(9, record.endMs)
                        stmt.bindNullableLong(10, record.sourceTime)
                        if (record.sourceVersion == null) stmt.bindNull(11) else stmt.bindText(11, record.sourceVersion)
                        stmt.bindLong(12, record.createdAt)
                        stmt.bindLong(13, record.updatedAt)
                        stmt.step()
                        stmt.reset()
                    }
                }
            }
        }
    }

    fun get(id: String): VectorRecord? {
        requireId(id)
        return withDatabase { db ->
            db.prepare(
                """SELECT space_id, source_type, source_id, modality, vector, dimensions,
                          start_ms, end_ms, source_time, source_version, created_at, updated_at
                   FROM vectors WHERE id = ?""",
            ).use { stmt ->
                stmt.bindText(1, id)
                if (!stmt.step()) return@use null
                VectorRecord(
                    id = id, spaceId = stmt.getText(0), sourceType = stmt.getText(1),
                    sourceId = stmt.getText(2), modality = stmt.getText(3),
                    vector = VectorCodec.decode(stmt.getBlob(4), stmt.getInt(5)),
                    startMs = stmt.nullableLong(6), endMs = stmt.nullableLong(7),
                    sourceTime = stmt.nullableLong(8), sourceVersion = if (stmt.isNull(9)) null else stmt.getText(9),
                    createdAt = stmt.getLong(10), updatedAt = stmt.getLong(11),
                )
            }
        }
    }

    fun search(query: VectorQuery): List<VectorHit> {
        VectorRules.validateQuery(query)
        val filter = query.filter ?: VectorFilter()
        if (filter.spaceId != null && filter.spaceId != query.spaceId) return emptyList()
        val where = conditions(filter.copy(spaceId = query.spaceId), query.excludeIds)
        return withDatabase { db ->
            db.transaction(write = false) {
                db.checkDimensions(query.spaceId, query.vector.size)
                // 先过滤，再用 sqlite-vec 的原生距离函数排序。阈值在截取后检查，避免重复算距离。
                db.prepare(
                    """SELECT id, source_type, source_id, modality, start_ms, end_ms, source_time,
                              vec_distance_cosine(vector, ?) AS distance, source_version
                       FROM vectors WHERE ${where.sql}
                       ORDER BY distance, id LIMIT ?""",
                ).use { stmt ->
                    stmt.bindBlob(1, VectorCodec.encode(query.vector))
                    where.bind(stmt, 2)
                    stmt.bindInt(where.args.size + 2, query.topK)
                    buildList {
                        while (stmt.step()) {
                            if (stmt.isNull(7)) throw VectorDecodingException("向量余弦距离不可计算")
                            val score = (1.0 - stmt.getDouble(7)).coerceIn(-1.0, 1.0).toFloat()
                            if (query.minScore != null && score < query.minScore) break
                            add(VectorHit(
                                id = stmt.getText(0), sourceType = stmt.getText(1), sourceId = stmt.getText(2),
                                modality = stmt.getText(3), startMs = stmt.nullableLong(4),
                                endMs = stmt.nullableLong(5), sourceTime = stmt.nullableLong(6), score = score,
                                sourceVersion = if (stmt.isNull(8)) null else stmt.getText(8),
                            ))
                        }
                    }
                }
            }
        }
    }

    fun delete(id: String): Boolean {
        requireId(id)
        return deleteWhere(Conditions("id = ?", listOf(id))) > 0
    }

    fun deleteByFilter(filter: VectorFilter): Long = deleteWhere(conditions(filter))

    fun clear() {
        deleteByFilter(VectorFilter())
    }

    private fun deleteWhere(where: Conditions): Long = withDatabase { db ->
        db.prepare("DELETE FROM vectors WHERE ${where.sql}").use { stmt ->
            where.bind(stmt)
            stmt.step()
        }
        db.scalar("SELECT changes()")
    }

    fun count(filter: VectorFilter? = null): Long {
        val where = conditions(filter ?: VectorFilter())
        return withDatabase { db -> db.scalar("SELECT count(*) FROM vectors WHERE ${where.sql}", where) }
    }

    fun getStats(): VectorStats = withDatabase { db ->
        db.transaction(write = false) {
            val spaces = db.prepare("SELECT DISTINCT space_id FROM vectors ORDER BY space_id").use { stmt ->
                buildList { while (stmt.step()) add(stmt.getText(0)) }
            }
            VectorStats(
                recordCount = db.scalar("SELECT count(*) FROM vectors"),
                sourceCount = db.scalar("SELECT count(*) FROM (SELECT DISTINCT source_type, source_id FROM vectors)"),
                storageBytes = databaseFile.length(), spaceIds = spaces,
            )
        }
    }

    private fun SQLiteConnection.checkDimensions(spaceId: String, dimensions: Int) {
        prepare("SELECT dimensions FROM vectors WHERE space_id = ? LIMIT 1").use { stmt ->
            stmt.bindText(1, spaceId)
            if (stmt.step() && stmt.getLong(0) != dimensions.toLong()) {
                throw DimensionConflictException("向量空间 $spaceId 已存在维度 ${stmt.getLong(0)}，与 $dimensions 不一致")
            }
        }
    }

    private fun SQLiteConnection.scalar(sql: String, where: Conditions? = null): Long = prepare(sql).use { stmt ->
        where?.bind(stmt)
        check(stmt.step())
        stmt.getLong(0)
    }

    private class Conditions(val sql: String, val args: List<String>) {
        fun bind(stmt: SQLiteStatement, start: Int = 1) {
            args.forEachIndexed { index, value -> stmt.bindText(start + index, value) }
        }
    }

    private fun conditions(filter: VectorFilter, excluded: List<String> = emptyList()): Conditions {
        VectorRules.validateFilter(filter)
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        fun match(column: String, values: List<String>?) {
            if (values == null) return
            clauses += if (values.isEmpty()) "0" else "$column IN (${values.joinToString { "?" }})"
            args += values
        }
        filter.spaceId?.let { clauses += "space_id = ?"; args += it }
        match("source_type", filter.sourceTypes)
        match("source_id", filter.sourceIds)
        match("modality", filter.modalities)
        filter.fromTime?.let { clauses += "source_time >= ?"; args += it.toString() }
        filter.toTime?.let { clauses += "source_time < ?"; args += it.toString() }
        if (excluded.isNotEmpty()) {
            clauses += "id NOT IN (${excluded.joinToString { "?" }})"
            args += excluded
        }
        return Conditions(clauses.joinToString(" AND ").ifEmpty { "1" }, args)
    }

    private fun <T> SQLiteConnection.transaction(write: Boolean, block: () -> T): T {
        execSQL(if (write) "BEGIN IMMEDIATE" else "BEGIN")
        try {
            val result = block()
            execSQL("COMMIT")
            return result
        } catch (error: Throwable) {
            runCatching { execSQL("ROLLBACK") }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun <T> withDatabase(block: (SQLiteConnection) -> T): T {
        val path = databaseFile.path
        if (path.isBlank()) throw InvalidVectorArgumentException("数据库路径不能为空白")
        if (databaseFile.isDirectory) throw InvalidVectorArgumentException("数据库路径不能是目录：$path")
        try {
            databaseFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw VectorDatabaseException("无法创建数据库目录：${parent.path}")
                }
            }
            val driver = BundledSQLiteDriver()
            driver.addExtension("libhermes_vec.so", "sqlite3_vec_init")
            return driver.open(databaseFile.absolutePath).use { db ->
                db.execSQL("PRAGMA busy_timeout = 5000")
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS vectors (
                        id TEXT PRIMARY KEY NOT NULL, space_id TEXT NOT NULL,
                        source_type TEXT NOT NULL, source_id TEXT NOT NULL, modality TEXT NOT NULL,
                        vector BLOB NOT NULL, dimensions INTEGER NOT NULL,
                        start_ms INTEGER, end_ms INTEGER, source_time INTEGER, source_version TEXT,
                        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
                    )""",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_vectors_space ON vectors(space_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_vectors_space_time ON vectors(space_id, source_time)")
                block(db)
            }
        } catch (error: SecurityException) {
            throw VectorPermissionException("无权访问向量数据库：$path", error)
        } catch (error: SQLiteException) {
            throw VectorDatabaseException("向量数据库操作失败：$path", error)
        }
    }

    private fun SQLiteStatement.bindNullableLong(index: Int, value: Long?) {
        if (value == null) bindNull(index) else bindLong(index, value)
    }

    private fun SQLiteStatement.nullableLong(index: Int): Long? = if (isNull(index)) null else getLong(index)

    private fun requireId(id: String) {
        if (id.isBlank()) throw InvalidVectorArgumentException("id 不能为空白")
    }
}
