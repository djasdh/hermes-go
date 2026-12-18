package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import android.test.AndroidTestCase
import io.github.djasdh.hermes_go.offline.media.ResourceInput
import io.github.djasdh.hermes_go.offline.media.ResourceObservationState
import io.github.djasdh.hermes_go.offline.media.ResourceSourceTypes
import io.github.djasdh.hermes_go.offline.notifications.NotificationData
import io.github.djasdh.hermes_go.offline.notifications.NotificationHistoryStore
import io.github.djasdh.hermes_go.offline.notifications.NotificationRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import io.github.djasdh.hermes_go.offline.vectors.VectorStore

/** 真机/模拟器白盒：真实 SQLite 历史、分页版本校验与 M03 向量联动清理。 */
@Suppress("DEPRECATION")
class NotificationActionsDeviceTest : AndroidTestCase() {
    private lateinit var actions: NotificationActions
    private lateinit var vectorFile: java.io.File
    private lateinit var app: Context

    override fun setUp() {
        super.setUp()
        // 为每个用例分配独立文件，绝不清空已安装应用的业务库。
        val prefix = "test-${java.util.UUID.randomUUID()}-"
        app = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = super.getDatabasePath(prefix + name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?) =
                super.openOrCreateDatabase(prefix + name, mode, factory)
            override fun deleteDatabase(name: String) = super.deleteDatabase(prefix + name)
        }
        vectorFile = app.getDatabasePath(NotificationActionContract.VECTOR_DATABASE_NAME)
        vectorFile.parentFile?.mkdirs()
        actions = NotificationActions(app)
    }

    override fun tearDown() {
        app.deleteDatabase(NotificationActionContract.DATABASE_NAME)
        app.deleteDatabase(NotificationActionContract.VECTOR_DATABASE_NAME)
        super.tearDown()
    }

    private fun data(key: String, text: String, packageName: String = "com.example"): NotificationData =
        NotificationData(
            key = key,
            packageName = packageName,
            notificationId = key.hashCode(),
            postTime = 1_000L,
            appName = "示例",
            title = "标题",
            text = text,
        )

    private fun seed(notification: NotificationData, at: Long): NotificationRecord {
        val database = app.openOrCreateDatabase(
            NotificationActionContract.DATABASE_NAME,
            Context.MODE_PRIVATE,
            null,
        )
        return try {
            NotificationHistoryStore(database).saveOrUpdate(notification, at)
        } finally {
            database.close()
        }
    }

    private fun seedVector(record: NotificationRecord, version: String) {
        VectorStore(vectorFile).upsert(
            VectorRecord(
                id = "vector-${record.recordId}",
                spaceId = "test-space",
                sourceType = NotificationActionContract.VECTOR_SOURCE_TYPE,
                sourceId = record.recordId,
                modality = "text",
                vector = floatArrayOf(1f, 0f),
                sourceTime = record.notification.postTime,
                sourceVersion = version,
                createdAt = 1_000L,
                updatedAt = 1_000L,
            ),
        )
    }

    fun testHistoryCrudVersionM10LookupAndVectorCleanup() {
        val record = seed(data("key-one", "猫粮已发货"), 1_000L)
        val page = actions.call("list", mapOf("limit" to 10))
        val item = (page["items"] as List<*>).single() as Map<*, *>
        assertEquals(NotificationActionContract.RESOURCE_KIND, item["kind"])
        assertEquals(record.recordId, item["ref"])
        assertEquals("猫粮已发货", item["text"])
        val version = item["version"] as String

        val lookup = notificationResourceLookup(app)
        val input = ResourceInput(
            sourceType = ResourceSourceTypes.NOTIFICATION,
            sourceId = record.recordId,
            version = version,
        )
        val present = lookup.lookup(input)
        assertEquals(ResourceObservationState.PRESENT, present?.state)
        assertEquals(version, present?.version)

        seedVector(record, version)
        assertEquals(1L, VectorStore(vectorFile).count())

        try {
            actions.call(
                "delete",
                mapOf(
                    "resource" to mapOf(
                        "kind" to NotificationActionContract.RESOURCE_KIND,
                        "ref" to record.recordId,
                        "version" to "stale",
                    ),
                ),
            )
            fail("过期版本不应删除记录")
        } catch (_: NotificationStaleReferenceException) {
        }
        assertEquals(1L, VectorStore(vectorFile).count())

        val deleted = actions.call(
            "delete",
            mapOf(
                "resource" to mapOf(
                    "kind" to NotificationActionContract.RESOURCE_KIND,
                    "ref" to record.recordId,
                    "version" to version,
                ),
            ),
        )
        assertEquals(true, deleted["deleted"])
        assertEquals(1L, deleted["vectors_deleted"])
        assertEquals(0L, VectorStore(vectorFile).count())

        try {
            actions.call("get", mapOf("resource" to record.recordId))
            fail("已删除记录不应可读")
        } catch (_: NotificationNotFoundException) {
        }
        assertEquals(ResourceObservationState.NOT_FOUND, lookup.lookup(input)?.state)
    }

    fun testPruneDeletesOldRecordsAndAssociatedVectors() {
        val old = seed(data("key-old", "旧通知"), 1_000L)
        val fresh = seed(data("key-fresh", "新通知"), 3_000L)
        val oldVersion = NotificationActionContract.versionOf(old)
        seedVector(old, oldVersion)
        seedVector(fresh, NotificationActionContract.versionOf(fresh))
        assertEquals(2L, VectorStore(vectorFile).count())

        val pruned = actions.call("prune", mapOf("cutoff_time" to 2_000L))
        assertEquals(1, pruned["deleted"])
        assertEquals(1L, pruned["vectors_deleted"])
        val stats = actions.call("stats", emptyMap())
        assertEquals(1L, stats["record_count"])
        assertEquals(1L, VectorStore(vectorFile).count())

        val remaining = actions.call("get", mapOf("resource" to fresh.recordId))
        assertEquals(fresh.recordId, remaining["ref"])
        val status = actions.call("status", emptyMap())
        assertEquals(NotificationActionContract.GROUP, status["group"])
        assertTrue(status.containsKey("has_access"))
        assertTrue(status.containsKey("connected"))
        assertTrue(status["coverage"] is Map<*, *>)
    }
}
