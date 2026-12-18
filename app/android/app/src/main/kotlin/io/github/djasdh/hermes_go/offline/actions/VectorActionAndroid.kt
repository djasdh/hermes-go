package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.djasdh.hermes_go.offline.models.AudioInput
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.vectors.VectorCodec
import io.github.djasdh.hermes_go.offline.vectors.VectorFilter
import io.github.djasdh.hermes_go.offline.vectors.VectorHit
import io.github.djasdh.hermes_go.offline.vectors.VectorQuery
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStats
import io.github.djasdh.hermes_go.offline.vectors.VectorStore
import java.io.File
import java.lang.reflect.InvocationTargetException

internal object AndroidVectorActionRuntime {
    fun create(context: Context): VectorActionCore {
        val databaseFile = VectorActions.databaseFile(context)
        val repository = VectorStoreRepository(VectorStore(databaseFile))
        val catalog = SqliteEmbeddingCatalog(databaseFile)
        val media = ReflectiveMediaInputSource(context)
        val engine = ModelEmbeddingEngine(VectorActions.modelFile(context).absolutePath)
        return VectorActionCore(
            repository = repository,
            catalog = catalog,
            media = media,
            engine = engine,
            clock = System::currentTimeMillis,
            newRef = ::defaultEmbeddingRef,
        )
    }
}

internal class VectorStoreRepository(private val store: VectorStore) : VectorRepository {
    override fun upsert(record: VectorRecord) = store.upsert(record)
    override fun upsertBatch(records: List<VectorRecord>) = store.upsertBatch(records)
    override fun get(id: String): VectorRecord? = store.get(id)
    override fun search(query: VectorQuery): List<VectorHit> = store.search(query)
    override fun delete(id: String): Boolean = store.delete(id)
    override fun deleteByFilter(filter: VectorFilter): Long = store.deleteByFilter(filter)
    override fun count(filter: VectorFilter?): Long = store.count(filter)
    override fun getStats(): VectorStats = store.getStats()
    override fun clear() = store.clear()
}

/**
 * 同包 MediaActions 由媒体组提供：`MediaActions(context).image(resource:Any?)` /
 * `.audio(resource:Any?)` 返回 M01 的 ImageInput / AudioInput。
 * 这里用反射桥接，保证本组可独立编译，合并后直接调用同一实现，不另建媒体解码逻辑。
 */
internal class ReflectiveMediaInputSource(private val context: Context) : MediaInputSource {
    override fun image(resource: Any?): ImageInput {
        val result = invoke("image", resource)
        return result as? ImageInput
            ?: throw VectorActionException(VectorActionError.MEDIA_UNAVAILABLE, "媒体动作未返回 M01 图片输入")
    }

    override fun audio(resource: Any?): AudioInput {
        val result = invoke("audio", resource)
        return result as? AudioInput
            ?: throw VectorActionException(VectorActionError.MEDIA_UNAVAILABLE, "媒体动作未返回 M01 音频输入")
    }

    private fun invoke(methodName: String, resource: Any?): Any? {
        val clazz = try {
            Class.forName("io.github.djasdh.hermes_go.offline.actions.MediaActions")
        } catch (error: ClassNotFoundException) {
            throw VectorActionException(
                VectorActionError.MEDIA_UNAVAILABLE,
                "媒体动作 MediaActions 尚未接入",
                error,
            )
        }
        val instance = try {
            clazz.getConstructor(Context::class.java).newInstance(context)
        } catch (error: Throwable) {
            throw VectorActionException(
                VectorActionError.MEDIA_UNAVAILABLE,
                "无法创建媒体动作：${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
        val method = try {
            clazz.getMethod(methodName, Any::class.java)
        } catch (error: NoSuchMethodException) {
            throw VectorActionException(
                VectorActionError.MEDIA_UNAVAILABLE,
                "媒体动作缺少 $methodName(resource) 方法",
                error,
            )
        }
        return try {
            method.invoke(instance, resource)
        } catch (error: InvocationTargetException) {
            val cause = error.targetException
            if (cause is VectorActionException) throw cause
            throw VectorActionException(
                VectorActionError.MEDIA_UNAVAILABLE,
                cause?.message ?: "媒体资源读取失败",
                cause,
            )
        } catch (error: Throwable) {
            throw VectorActionException(
                VectorActionError.MEDIA_UNAVAILABLE,
                error.message ?: "媒体资源读取失败",
                error,
            )
        }
    }
}

/** 与 M03 `vectors` 表同库的临时 embedding 引用表；不保存原始媒体或文本正文。 */
internal class SqliteEmbeddingCatalog(private val databaseFile: File) : EmbeddingCatalog {
    override fun save(record: EmbeddingObjectRecord) {
        withDatabase { db ->
            db.prepare(
                """INSERT OR REPLACE INTO embedding_objects
                   (ref, version, space_id, dimensions, modality, model_id, model_version, vector,
                    source_type, source_id, source_version, start_ms, end_ms, source_time,
                    created_at, expires_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            ).use { stmt ->
                stmt.bindText(1, record.ref)
                stmt.bindText(2, record.version)
                stmt.bindText(3, record.spaceId)
                stmt.bindInt(4, record.dimensions)
                stmt.bindText(5, record.modality)
                stmt.bindText(6, record.modelId)
                stmt.bindText(7, record.modelVersion)
                stmt.bindBlob(8, VectorCodec.encode(record.vector))
                stmt.bindNullableText(9, record.sourceType)
                stmt.bindNullableText(10, record.sourceId)
                stmt.bindNullableText(11, record.sourceVersion)
                stmt.bindNullableLong(12, record.startMs)
                stmt.bindNullableLong(13, record.endMs)
                stmt.bindNullableLong(14, record.sourceTime)
                stmt.bindLong(15, record.createdAt)
                stmt.bindLong(16, record.expiresAt)
                stmt.step()
            }
        }
    }

    override fun get(ref: String): EmbeddingObjectRecord? = withDatabase { db ->
        db.prepare(
            """SELECT version, space_id, dimensions, modality, model_id, model_version, vector,
                      source_type, source_id, source_version, start_ms, end_ms, source_time,
                      created_at, expires_at
               FROM embedding_objects WHERE ref = ?""",
        ).use { stmt ->
            stmt.bindText(1, ref)
            if (!stmt.step()) return@use null
            val dimensions = stmt.getInt(2)
            EmbeddingObjectRecord(
                ref = ref,
                version = stmt.getText(0),
                spaceId = stmt.getText(1),
                dimensions = dimensions,
                modality = stmt.getText(3),
                modelId = stmt.getText(4),
                modelVersion = stmt.getText(5),
                vector = VectorCodec.decode(stmt.getBlob(6), dimensions),
                sourceType = stmt.nullableText(7),
                sourceId = stmt.nullableText(8),
                sourceVersion = stmt.nullableText(9),
                startMs = stmt.nullableLong(10),
                endMs = stmt.nullableLong(11),
                sourceTime = stmt.nullableLong(12),
                createdAt = stmt.getLong(13),
                expiresAt = stmt.getLong(14),
            )
        }
    }

    override fun delete(ref: String): Boolean = withDatabase { db ->
        db.prepare("DELETE FROM embedding_objects WHERE ref = ?").use { stmt ->
            stmt.bindText(1, ref)
            stmt.step()
        }
        db.scalar("SELECT changes()") > 0L
    }

    override fun deleteExpired(now: Long): Int = withDatabase { db ->
        db.prepare("DELETE FROM embedding_objects WHERE expires_at <= ?").use { stmt ->
            stmt.bindLong(1, now)
            stmt.step()
        }
        db.scalar("SELECT changes()").toInt()
    }

    private fun <T> withDatabase(block: (SQLiteConnection) -> T): T {
        val path = databaseFile.path
        if (path.isBlank()) {
            throw VectorActionException(VectorActionError.INVALID_ARGUMENT, "数据库路径不能为空白")
        }
        if (databaseFile.isDirectory) {
            throw VectorActionException(VectorActionError.INVALID_ARGUMENT, "数据库路径不能是目录")
        }
        try {
            databaseFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw VectorActionException(VectorActionError.STORAGE_ERROR, "无法创建数据库目录：${parent.path}")
                }
            }
            val driver = BundledSQLiteDriver()
            return driver.open(databaseFile.absolutePath).use { db ->
                db.execSQL("PRAGMA busy_timeout = 5000")
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS embedding_objects (
                        ref TEXT PRIMARY KEY NOT NULL,
                        version TEXT NOT NULL,
                        space_id TEXT NOT NULL,
                        dimensions INTEGER NOT NULL,
                        modality TEXT NOT NULL,
                        model_id TEXT NOT NULL,
                        model_version TEXT NOT NULL,
                        vector BLOB NOT NULL,
                        source_type TEXT,
                        source_id TEXT,
                        source_version TEXT,
                        start_ms INTEGER,
                        end_ms INTEGER,
                        source_time INTEGER,
                        created_at INTEGER NOT NULL,
                        expires_at INTEGER NOT NULL
                    )""",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_embedding_objects_expires ON embedding_objects(expires_at)")
                block(db)
            }
        } catch (error: VectorActionException) {
            throw error
        } catch (error: SecurityException) {
            throw VectorActionException(VectorActionError.PERMISSION_DENIED, "无权访问向量库：$path", error)
        } catch (error: SQLiteException) {
            throw VectorActionException(VectorActionError.STORAGE_ERROR, "SQLite 操作失败：$path", error)
        }
    }

    private fun SQLiteConnection.scalar(sql: String): Long = prepare(sql).use { stmt ->
        check(stmt.step())
        stmt.getLong(0)
    }

    private fun SQLiteStatement.bindNullableText(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindText(index, value)
    }

    private fun SQLiteStatement.bindNullableLong(index: Int, value: Long?) {
        if (value == null) bindNull(index) else bindLong(index, value)
    }

    private fun SQLiteStatement.nullableText(index: Int): String? =
        if (isNull(index)) null else getText(index)

    private fun SQLiteStatement.nullableLong(index: Int): Long? =
        if (isNull(index)) null else getLong(index)
}
