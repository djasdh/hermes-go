package io.github.djasdh.hermes_go.offline.vectors

import android.content.ContentValues
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * 基于 Android 原生 SQLite 的向量库，由调用方显式指定私有数据库文件。
 *
 * 本类只保存数据库路径，不持有打开的连接、全局缓存或内存记录；每次操作独立打开、
 * 校验并建立表结构，在事务内完成读写后于 finally 中关闭连接。不同 spaceId 相互隔离。
 */
class VectorStore(private val databaseFile: File) {
    constructor(databasePath: String) : this(File(databasePath))

    fun upsert(record: VectorRecord) {
        VectorRules.validateRecord(record)
        withDatabase { db ->
            db.beginTransaction()
            try {
                upsertInTransaction(db, record)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** 批量写入在同一事务中完成；任一条校验失败或维度冲突都会整体回滚。 */
    fun upsertBatch(records: List<VectorRecord>) {
        for (record in records) VectorRules.validateRecord(record)
        if (records.isEmpty()) return
        withDatabase { db ->
            db.beginTransaction()
            try {
                for (record in records) upsertInTransaction(db, record)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun get(id: String): VectorRecord? {
        requireText(id, "id")
        return withDatabase { db ->
            db.query(
                TABLE,
                null,
                "id = ?",
                arrayOf(id),
                null,
                null,
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) readRecord(cursor) else null
            }
        }
    }

    fun search(query: VectorQuery): List<VectorHit> {
        VectorRules.validateQuery(query)
        val filter = query.filter
        if (filter?.spaceId != null && filter.spaceId != query.spaceId) return emptyList()
        return withDatabase { db ->
            // 在游标生命周期内逐条解码、打分并入堆，不把整个空间的向量保存在内存中。
            val scan = VectorSearchEngine.Scan(query)
            db.query(
                TABLE,
                null,
                "space_id = ?",
                arrayOf(query.spaceId),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) scan.accept(readRecord(cursor))
            }
            scan.finish()
        }
    }

    fun delete(id: String): Boolean {
        requireText(id, "id")
        return withDatabase { db ->
            db.delete(TABLE, "id = ?", arrayOf(id)) > 0
        }
    }

    /** 按过滤条件删除，返回删除的记录数；过滤条件为空时删除全部记录。 */
    fun deleteByFilter(filter: VectorFilter): Long {
        val (where, args) = buildFilterWhere(filter)
        return withDatabase { db ->
            db.delete(TABLE, where, args).toLong()
        }
    }

    /** 统计记录数；filter 为 null 时统计全部，否则与 deleteByFilter 使用同一过滤规则。 */
    fun count(filter: VectorFilter? = null): Long {
        val whereArgs = filter?.let { buildFilterWhere(it) }
        val where = whereArgs?.first
        val args = whereArgs?.second
        val sql = if (where == null) {
            "SELECT COUNT(*) FROM $TABLE"
        } else {
            "SELECT COUNT(*) FROM $TABLE WHERE $where"
        }
        return withDatabase { db ->
            db.rawQuery(sql, args).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            }
        }
    }

    fun getStats(): VectorStats {
        val snapshot = withDatabase { db ->
            val recordCount = scalarLong(db, "SELECT COUNT(*) FROM $TABLE")
            val sourceCount = scalarLong(
                db,
                "SELECT COUNT(*) FROM (SELECT DISTINCT source_type, source_id FROM $TABLE)",
            )
            val spaceIds = ArrayList<String>()
            db.rawQuery(
                "SELECT DISTINCT space_id FROM $TABLE ORDER BY space_id ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) spaceIds += cursor.getString(0)
            }
            Triple(recordCount, sourceCount, spaceIds)
        }
        val storageBytes = try {
            databaseFile.length()
        } catch (error: SecurityException) {
            throw VectorPermissionException("无权读取向量数据库大小：${databaseFile.path}", error)
        }
        return VectorStats(
            recordCount = snapshot.first,
            sourceCount = snapshot.second,
            storageBytes = storageBytes,
            spaceIds = snapshot.third,
        )
    }

    fun clear() {
        withDatabase { db ->
            db.delete(TABLE, null, null)
        }
    }

    private fun upsertInTransaction(db: SQLiteDatabase, record: VectorRecord) {
        checkDimensionConflict(db, record.spaceId, record.vector.size)
        val values = ContentValues()
        values.put("id", record.id)
        values.put("space_id", record.spaceId)
        values.put("source_type", record.sourceType)
        values.put("source_id", record.sourceId)
        values.put("modality", record.modality)
        values.put("vector", VectorCodec.encode(record.vector))
        values.put("dimensions", record.vector.size)
        putNullable(values, "start_ms", record.startMs)
        putNullable(values, "end_ms", record.endMs)
        putNullable(values, "source_time", record.sourceTime)
        values.putNullableString("source_version", record.sourceVersion)
        values.put("created_at", record.createdAt)
        values.put("updated_at", record.updatedAt)
        val rowId = db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        if (rowId == -1L) {
            throw VectorDatabaseException("写入向量记录失败：${record.id}")
        }
    }

    private fun checkDimensionConflict(db: SQLiteDatabase, spaceId: String, dimensions: Int) {
        // 同空间维度由写入逻辑保持唯一，只需取任意一行即可判断，避免全表 DISTINCT 扫描。
        db.rawQuery(
            "SELECT dimensions FROM $TABLE WHERE space_id = ? LIMIT 1",
            arrayOf(spaceId),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val existing = cursor.getLong(0)
                if (existing != dimensions.toLong()) {
                    throw DimensionConflictException(
                        "向量空间 $spaceId 已存在维度 $existing，不能写入维度 $dimensions",
                    )
                }
            }
        }
    }

    private fun readRecord(cursor: Cursor): VectorRecord {
        val dimensions = cursor.getInt(cursor.getColumnIndexOrThrow("dimensions"))
        val blob = cursor.getBlob(cursor.getColumnIndexOrThrow("vector"))
            ?: throw VectorDecodingException("向量记录缺少 BLOB 数据")
        return VectorRecord(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            spaceId = cursor.getString(cursor.getColumnIndexOrThrow("space_id")),
            sourceType = cursor.getString(cursor.getColumnIndexOrThrow("source_type")),
            sourceId = cursor.getString(cursor.getColumnIndexOrThrow("source_id")),
            modality = cursor.getString(cursor.getColumnIndexOrThrow("modality")),
            vector = VectorCodec.decode(blob, dimensions),
            startMs = cursor.getNullableLong("start_ms"),
            endMs = cursor.getNullableLong("end_ms"),
            sourceTime = cursor.getNullableLong("source_time"),
            sourceVersion = cursor.getNullableString("source_version"),
            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")),
        )
    }

    private fun <T> withDatabase(block: (SQLiteDatabase) -> T): T {
        val path = databaseFile.path
        if (path.isBlank()) {
            throw InvalidVectorArgumentException("数据库路径不能为空白")
        }
        if (databaseFile.isDirectory) {
            throw InvalidVectorArgumentException("数据库路径不能是目录：$path")
        }
        try {
            databaseFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw VectorDatabaseException("无法创建数据库目录：${parent.path}")
                }
            }
            val db = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
                ?: throw VectorDatabaseException("无法打开向量数据库：$path")
            try {
                ensureSchema(db)
                return block(db)
            } finally {
                db.close()
            }
        } catch (error: VectorException) {
            throw error
        } catch (error: SecurityException) {
            throw VectorPermissionException("无权访问向量数据库：$path", error)
        } catch (error: SQLException) {
            throw VectorDatabaseException("向量数据库操作失败：$path", error)
        }
    }

    private fun ensureSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                id TEXT PRIMARY KEY NOT NULL,
                space_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                source_id TEXT NOT NULL,
                modality TEXT NOT NULL,
                vector BLOB NOT NULL,
                dimensions INTEGER NOT NULL,
                start_ms INTEGER,
                end_ms INTEGER,
                source_time INTEGER,
                source_version TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vectors_space ON $TABLE(space_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vectors_space_time ON $TABLE(space_id, source_time)")
    }

    /** 由过滤条件生成 deleteByFilter 和 count 共用的 WHERE 片段与绑定参数。 */
    private fun buildFilterWhere(filter: VectorFilter): Pair<String?, Array<String>?> {
        VectorRules.validateFilter(filter)
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        filter.spaceId?.let {
            clauses += "space_id = ?"
            args += it
        }
        appendInClause(clauses, args, "source_type", filter.sourceTypes)
        appendInClause(clauses, args, "source_id", filter.sourceIds)
        appendInClause(clauses, args, "modality", filter.modalities)
        filter.fromTime?.let {
            clauses += "(source_time IS NOT NULL AND source_time >= ?)"
            args += it.toString()
        }
        filter.toTime?.let {
            clauses += "(source_time IS NOT NULL AND source_time < ?)"
            args += it.toString()
        }
        val where = if (clauses.isEmpty()) null else clauses.joinToString(" AND ")
        return where to args.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    private fun appendInClause(
        clauses: MutableList<String>,
        args: MutableList<String>,
        column: String,
        values: List<String>?,
    ) {
        values ?: return
        if (values.isEmpty()) {
            clauses += "0"
            return
        }
        clauses += "$column IN (${values.joinToString(", ") { "?" }})"
        args += values
    }

    private fun scalarLong(db: SQLiteDatabase, sql: String): Long {
        db.rawQuery(sql, null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    private fun putNullable(values: ContentValues, key: String, value: Long?) {
        if (value == null) values.putNull(key) else values.put(key, value)
    }

    private fun ContentValues.putNullableString(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun Cursor.getNullableLong(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.getNullableString(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private fun requireText(value: String, label: String) {
        if (value.isBlank()) {
            throw InvalidVectorArgumentException("$label 不能为空白")
        }
    }

    private companion object {
        const val TABLE = "vectors"
    }
}
