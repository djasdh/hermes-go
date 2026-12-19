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

internal object AndroidVectorActionRuntime {
    fun create(context: Context): VectorActionRuntime {
        val app = context.applicationContext ?: context
        OfflineRuntimes.attach(app)
        val databaseFile = VectorActions.databaseFile(app)
        val repository = VectorStoreRepository(VectorStore(databaseFile))
        val catalog = SqliteEmbeddingCatalog(databaseFile)
        val media = DirectMediaInputSource(app)
        val modelPath = VectorActions.modelFile(app).absolutePath
        val core = VectorActionCore(
            repository = repository,
            catalog = catalog,
            media = media,
            // 真正引擎由 OfflineRuntimes 按操作租用；此占位仅满足无租约注入时的构造契约。
            engine = ModelEmbeddingEngine(modelPath),
            clock = System::currentTimeMillis,
            newRef = ::defaultEmbeddingRef,
            resolveHit = { hit ->
                val ref = mapOf("kind" to sourceKind(hit.sourceType, hit.sourceId), "ref" to hit.sourceId,
                    "version" to hit.sourceVersion)
                try {
                    PhoneActions.call(app, "resources", mapOf("action" to "resolve", "resource" to ref))
                        .filterKeys { it in setOf("kind", "ref", "version", "source_ref", "source_version") }
                } catch (_: PhoneActionException) {
                    null
                }
            },
            engineLease = {
                val lease = OfflineRuntimes.acquireEmbedding(modelPath)
                object : EmbeddingEngineLease {
                    override val engine: EmbeddingEngine get() = lease.value
                    override fun close() {
                        lease.close()
                    }
                }
            },
        )
        return VectorActionRuntime(core = core, release = {})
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

/** 直接调用同包 MediaActions 的 M01 输入接口；不缓存媒体内容或引用。 */
internal class DirectMediaInputSource(
    private val actions: MediaActions,
    private val avatar: (Any?) -> ImageInput = actions::image,
) : MediaInputSource {
    constructor(context: Context) : this(MediaActions(context), { PeopleActions(context).image(it) })

    override fun image(resource: Any?): ImageInput {
        val ref = resource as? String ?: (resource as? Map<*, *>)?.get("ref") as? String
        return if (ref?.startsWith("contact-photo:") == true) avatar(resource)
        else actions.image(resource)
    }

    override fun audio(resource: Any?): AudioInput = actions.audio(resource)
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
