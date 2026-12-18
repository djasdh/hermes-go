package io.github.djasdh.hermes_go.offline.actions

import io.github.djasdh.hermes_go.offline.notifications.NotificationArgumentException
import io.github.djasdh.hermes_go.offline.notifications.NotificationData
import io.github.djasdh.hermes_go.offline.notifications.NotificationFilter
import io.github.djasdh.hermes_go.offline.notifications.NotificationPage
import io.github.djasdh.hermes_go.offline.notifications.NotificationPermissionException
import io.github.djasdh.hermes_go.offline.notifications.NotificationQuery
import io.github.djasdh.hermes_go.offline.notifications.NotificationRecord
import io.github.djasdh.hermes_go.offline.notifications.NotificationSort
import io.github.djasdh.hermes_go.offline.notifications.NotificationStates
import io.github.djasdh.hermes_go.offline.notifications.NotificationStats
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationActionsTest {

    private fun data(
        key: String = "0|com.example|42|tag|100",
        packageName: String = "com.example",
        id: Int = 42,
        postTime: Long = 1_000L,
        title: String? = "标题",
        text: String? = "正文",
        ongoing: Boolean = false,
    ) = NotificationData(
        key = key,
        packageName = packageName,
        notificationId = id,
        postTime = postTime,
        appName = "示例",
        tag = "tag",
        channelId = "messages",
        category = "msg",
        groupKey = "group",
        title = title,
        text = text,
        bigText = "大文本",
        subText = "副标题",
        textLines = listOf("第一行", "第二行"),
        whenTime = postTime + 10,
        ongoing = ongoing,
        groupSummary = false,
    )

    private class FakeHistoryGateway : NotificationHistoryGateway {
        val records = LinkedHashMap<String, NotificationRecord>()

        private fun nextId(): String = UUID.randomUUID().toString()

        override fun saveOrUpdate(notification: NotificationData, timestamp: Long): NotificationRecord {
            val existing = records.values.firstOrNull {
                it.state == NotificationStates.ACTIVE && it.notification.key == notification.key
            }
            if (existing != null) {
                val updated = existing.copy(
                    notification = notification,
                    lastSeenAt = timestamp,
                    updatedAt = timestamp,
                    removedAt = null,
                    updateCount = existing.updateCount + 1,
                    state = NotificationStates.ACTIVE,
                )
                records[existing.recordId] = updated
                return updated
            }
            val created = NotificationRecord(
                recordId = nextId(),
                notification = notification,
                firstSeenAt = timestamp,
                lastSeenAt = timestamp,
                updatedAt = timestamp,
                removedAt = null,
                updateCount = 1,
                state = NotificationStates.ACTIVE,
            )
            records[created.recordId] = created
            return created
        }

        override fun markRemoved(notificationKey: String, timestamp: Long): Boolean {
            val existing = records.values.firstOrNull {
                it.state == NotificationStates.ACTIVE && it.notification.key == notificationKey
            } ?: return false
            records[existing.recordId] = existing.copy(
                state = NotificationStates.REMOVED,
                removedAt = timestamp,
                updatedAt = timestamp,
            )
            return true
        }

        override fun get(recordId: String): NotificationRecord? = records[recordId]

        private fun matches(record: NotificationRecord, filter: NotificationFilter?): Boolean {
            if (filter == null) return true
            val n = record.notification
            filter.packageNames?.let { if (n.packageName !in it) return false }
            filter.channelIds?.let { if (n.channelId !in it) return false }
            filter.categories?.let { if (n.category !in it) return false }
            filter.states?.let { if (record.state !in it) return false }
            filter.fromTime?.let { if (n.postTime < it) return false }
            filter.toTime?.let { if (n.postTime >= it) return false }
            val keyword = filter.keyword?.trim().orEmpty()
            if (keyword.isNotEmpty()) {
                val haystack = listOfNotNull(n.title, n.text, n.bigText, n.subText)
                    .plus(n.textLines)
                    .joinToString("\n")
                if (!haystack.contains(keyword, ignoreCase = true)) return false
            }
            if (!filter.includeOngoing && n.ongoing) return false
            if (!filter.includeGroupSummary && n.groupSummary) return false
            return true
        }

        override fun query(query: NotificationQuery): NotificationPage {
            val sorted = records.values.filter { matches(it, query.filter) }.sortedWith(
                if (query.sort == NotificationSort.NEWEST) {
                    compareByDescending<NotificationRecord> { it.lastSeenAt }.thenBy { it.recordId }
                } else {
                    compareBy<NotificationRecord> { it.lastSeenAt }.thenBy { it.recordId }
                },
            )
            val offset = query.cursor?.toIntOrNull() ?: 0
            val page = sorted.drop(offset).take(query.limit)
            val hasMore = sorted.size > offset + query.limit
            return NotificationPage(
                items = page,
                nextCursor = if (hasMore) (offset + query.limit).toString() else null,
                hasMore = hasMore,
            )
        }

        override fun delete(recordId: String): Boolean = records.remove(recordId) != null

        override fun deleteMatching(
            filter: NotificationFilter?,
            cutoffTime: Long?,
            deleteAll: Boolean,
        ): List<String> {
            val ids = records.values.filter { record ->
                if (deleteAll) return@filter true
                if (!matches(record, filter)) return@filter false
                cutoffTime == null || record.lastSeenAt < cutoffTime
            }.map { it.recordId }
            ids.forEach(records::remove)
            return ids
        }

        override fun getStats(): NotificationStats {
            val values = records.values
            return NotificationStats(
                recordCount = values.size.toLong(),
                packageCount = values.map { it.notification.packageName }.distinct().size.toLong(),
                storageBytes = values.size.toLong() * 100L,
                oldestTime = values.minOfOrNull { it.firstSeenAt },
                newestTime = values.maxOfOrNull { it.lastSeenAt },
            )
        }

        override fun findActiveByKeys(keys: Collection<String>): Map<String, NotificationRecord> {
            val wanted = keys.toSet()
            return records.values
                .filter { it.state == NotificationStates.ACTIVE && it.notification.key in wanted }
                .associateBy { it.notification.key }
        }
    }

    private class FakeVectorCleaner : NotificationVectorCleaner {
        val calls = ArrayList<List<String>>()
        var failure: RuntimeException? = null

        override fun deleteBySourceIds(sourceIds: Collection<String>): Long {
            failure?.let { throw it }
            val ids = sourceIds.toList()
            calls += ids
            return ids.size.toLong()
        }
    }

    private class FakeEnvironment(
        override var hasAccess: Boolean = true,
        override var isConnected: Boolean = true,
        override var coverage: NotificationCoverageState = NotificationCoverageState(),
        var active: List<NotificationData> = emptyList(),
        override val history: FakeHistoryGateway = FakeHistoryGateway(),
        override val vectors: FakeVectorCleaner = FakeVectorCleaner(),
        var time: Long = 1_000_000L,
    ) : NotificationActionEnvironment {
        override fun activeNotifications(): List<NotificationData> = active
        override fun now(): Long = time
    }

    @Test
    fun statusReportsPermissionConnectionAndCoverageGaps() {
        val env = FakeEnvironment(
            hasAccess = true,
            isConnected = false,
            coverage = NotificationCoverageState(
                startedAt = 100L,
                lastConnectedAt = 200L,
                lastDisconnectedAt = 300L,
                gaps = listOf(NotificationCoverageGap(300L, null)),
            ),
        )
        val actions = NotificationActions(env)
        val result = actions.call("notifications.status", emptyMap())
        assertEquals("notifications", result["group"])
        assertEquals(true, result["has_access"])
        assertEquals(false, result["connected"])
        assertEquals(false, result["recording"])
        assertEquals("granted", result["permission"])
        val coverage = result["coverage"] as Map<*, *>
        assertEquals(100L, coverage["started_at"])
        assertEquals(200L, coverage["last_connected_at"])
        assertEquals(300L, coverage["last_disconnected_at"])
        val gap = (coverage["gaps"] as List<*>).single() as Map<*, *>
        assertEquals(300L, gap["start"])
        assertNull(gap["end"])
    }

    @Test
    fun activeRequiresPermissionAndConnectionAndMapsCapturedHistory() {
        val env = FakeEnvironment()
        val now = 5_000L
        val first = data(key = "first", text = "第一条")
        val second = data(key = "second", text = "第二条")
        val record = env.history.saveOrUpdate(first, now)
        env.active = listOf(first, second)

        assertThrows(NotificationPermissionException::class.java) {
            val denied = FakeEnvironment(hasAccess = false)
            NotificationActions(denied).call("active", emptyMap())
        }
        assertThrows(NotificationUnavailableException::class.java) {
            val disconnected = FakeEnvironment(isConnected = false)
            NotificationActions(disconnected).call("active", emptyMap())
        }

        val page = NotificationActions(env).call("active", emptyMap())
        val items = page["items"] as List<*>
        assertEquals(1, items.size)
        assertNull(page["next_cursor"])
        val item = items.single() as Map<*, *>
        assertEquals("notification", item["kind"])
        assertEquals(record.recordId, item["ref"])
        assertEquals("第一条", item["text"])
    }

    @Test
    fun listAndGetReturnSnakeCaseSnapshotsAndValidateReferences() {
        val env = FakeEnvironment()
        val first = env.history.saveOrUpdate(data(key = "one", text = "第一条"), 1_000L)
        val second = env.history.saveOrUpdate(data(key = "two", text = "第二条"), 2_000L)
        val actions = NotificationActions(env)

        val page = actions.call("list", mapOf("limit" to 1, "sort" to "newest"))
        assertEquals(setOf("items", "next_cursor"), page.keys)
        val firstPage = page["items"] as List<*>
        assertEquals(1, firstPage.size)
        val firstItem = firstPage.single() as Map<*, *>
        assertEquals("notification", firstItem["kind"])
        assertEquals(second.recordId, firstItem["ref"])
        assertEquals(second.recordId, firstItem["record_id"])
        assertNotNull(firstItem["version"] as String)
        assertEquals("com.example", firstItem["package_name"])
        assertEquals("第二条", firstItem["text"])
        assertEquals(listOf("第一行", "第二行"), firstItem["text_lines"])
        val cursor = page["next_cursor"] as String
        val next = actions.call("list", mapOf("limit" to 1, "cursor" to cursor))
        val nextItem = (next["items"] as List<*>).single() as Map<*, *>
        assertEquals(first.recordId, nextItem["ref"])
        assertNull(next["next_cursor"])

        val byString = actions.call("get", mapOf("resource" to first.recordId))
        assertEquals(first.recordId, byString["ref"])
        val hidden = actions.call("get", mapOf("resource" to first.recordId, "include_content" to false))
        assertFalse(hidden.containsKey("text"))
        assertFalse(hidden.containsKey("title"))
        assertEquals(first.recordId, hidden["ref"])
        val byPrefixed = actions.call("get", mapOf("resource" to "notification:${first.recordId}"))
        assertEquals(first.recordId, byPrefixed["ref"])
        val resource = mapOf(
            "kind" to "notification",
            "ref" to first.recordId,
            "version" to firstItemVersion(actions, first.recordId),
        )
        assertEquals(first.recordId, actions.call("notifications.get", mapOf("resource" to resource))["ref"])

        assertThrows(NotificationArgumentException::class.java) {
            actions.call("get", mapOf("resource" to mapOf("kind" to "image", "ref" to first.recordId)))
        }
        assertThrows(NotificationArgumentException::class.java) {
            actions.call("get", emptyMap())
        }
        assertThrows(NotificationNotFoundException::class.java) {
            actions.call("get", mapOf("resource" to "missing"))
        }
        assertThrows(NotificationStaleReferenceException::class.java) {
            actions.call(
                "get",
                mapOf(
                    "resource" to mapOf(
                        "kind" to "notification",
                        "ref" to first.recordId,
                        "version" to "stale",
                    ),
                ),
            )
        }
    }

    private fun firstItemVersion(actions: NotificationActions, recordId: String): String =
        actions.call("get", mapOf("resource" to recordId))["version"] as String

    @Test
    fun deleteValidatesVersionDeletesHistoryAndCleansVectors() {
        val env = FakeEnvironment()
        val record = env.history.saveOrUpdate(data(text = "待删除"), 1_000L)
        val actions = NotificationActions(env)
        val version = actions.call("get", mapOf("resource" to record.recordId))["version"] as String

        assertThrows(NotificationStaleReferenceException::class.java) {
            actions.call(
                "delete",
                mapOf(
                    "resource" to mapOf(
                        "kind" to "notification",
                        "ref" to record.recordId,
                        "version" to "old",
                    ),
                ),
            )
        }
        assertTrue(env.history.records.containsKey(record.recordId))
        assertTrue(env.vectors.calls.isEmpty())

        val result = actions.call(
            "delete",
            mapOf(
                "resource" to mapOf(
                    "kind" to "notification",
                    "ref" to record.recordId,
                    "version" to version,
                ),
            ),
        )
        assertEquals(true, result["deleted"])
        assertEquals(record.recordId, result["ref"])
        assertEquals(1L, result["vectors_deleted"])
        assertFalse(env.history.records.containsKey(record.recordId))
        assertEquals(listOf(listOf(record.recordId)), env.vectors.calls)

        assertThrows(NotificationNotFoundException::class.java) {
            actions.call("delete", mapOf("resource" to record.recordId))
        }
    }

    @Test
    fun pruneSupportsCutoffFilterAndClearThenCleansVectors() {
        val env = FakeEnvironment()
        val old = env.history.saveOrUpdate(data(key = "old", packageName = "com.a"), 1_000L)
        env.history.saveOrUpdate(data(key = "middle", packageName = "com.b"), 2_000L)
        val latest = env.history.saveOrUpdate(data(key = "latest", packageName = "com.a"), 3_000L)
        val actions = NotificationActions(env)

        assertThrows(NotificationArgumentException::class.java) {
            actions.call("prune", emptyMap())
        }

        val byCutoff = actions.call("prune", mapOf("cutoff_time" to 2_000L))
        assertEquals(1, byCutoff["deleted"])
        assertEquals(1L, byCutoff["vectors_deleted"])
        assertFalse(env.history.records.containsKey(old.recordId))
        assertEquals(listOf(listOf(old.recordId)), env.vectors.calls)

        val byFilter = actions.call("prune", mapOf("package_names" to listOf("com.a")))
        assertEquals(1, byFilter["deleted"])
        assertFalse(env.history.records.containsKey(latest.recordId))
        assertTrue(env.history.records.isNotEmpty())

        val cleared = actions.call("prune", mapOf("all" to true))
        assertEquals(1, cleared["deleted"])
        assertTrue(env.history.records.isEmpty())
        assertEquals(1L, cleared["vectors_deleted"])
    }

    @Test
    fun statsMapsAllFieldsAndUnknownActionIsRejected() {
        val env = FakeEnvironment()
        env.history.saveOrUpdate(data(packageName = "com.a"), 1_000L)
        env.history.saveOrUpdate(data(key = "other", packageName = "com.b"), 2_000L)
        val actions = NotificationActions(env)
        val stats = actions.call("stats", emptyMap())
        assertEquals(2L, stats["record_count"])
        assertEquals(2L, stats["package_count"])
        assertEquals(200L, stats["storage_bytes"])
        assertEquals(1_000L, stats["oldest_time"])
        assertEquals(2_000L, stats["newest_time"])

        assertThrows(NotificationArgumentException::class.java) {
            actions.call("unknown", emptyMap())
        }
    }

    @Test
    fun vectorCleanupFailureIsReportedWithTypedException() {
        val env = FakeEnvironment()
        val record = env.history.saveOrUpdate(data(), 1_000L)
        env.vectors.failure = NotificationVectorCleanupException("清理失败")
        assertThrows(NotificationVectorCleanupException::class.java) {
            NotificationActions(env).call("delete", mapOf("resource" to record.recordId))
        }
        assertFalse(env.history.records.containsKey(record.recordId))
    }

    @Test
    fun coverageStateTracksConnectDisconnectGapsAndRoundTripsCodec() {
        val initial = NotificationCoverageState()
        val connected = initial.connected(1_000L)
        assertEquals(1_000L, connected.startedAt)
        assertEquals(1_000L, connected.lastConnectedAt)
        assertTrue(connected.gaps.isEmpty())

        val disconnected = connected.disconnected(2_000L)
        assertEquals(2_000L, disconnected.lastDisconnectedAt)
        assertEquals(listOf(NotificationCoverageGap(2_000L, null)), disconnected.gaps)

        val repeated = disconnected.disconnected(2_500L)
        assertEquals(1, repeated.gaps.size)

        val reconnected = repeated.connected(3_000L)
        assertEquals(1_000L, reconnected.startedAt)
        assertEquals(3_000L, reconnected.lastConnectedAt)
        assertEquals(listOf(NotificationCoverageGap(2_000L, 3_000L)), reconnected.gaps)

        val encoded = NotificationCoverageCodec.encode(reconnected)
        assertEquals(reconnected, NotificationCoverageCodec.decode(encoded))
        assertEquals(initial, NotificationCoverageCodec.decode(null))
        assertEquals(initial, NotificationCoverageCodec.decode("not-a-valid-state"))
    }

    @Test
    fun ingestorUpdatesInPlaceRemovesKeepsAndRepostsAsNewRecord() {
        val env = FakeEnvironment()
        val ingestor = NotificationIngestor(env.history) { 100L }
        val first = ingestor.posted(data(text = "第一次"))
        val updated = ingestor.posted(data(text = "更新后"), 200L)
        assertEquals(first.recordId, updated.recordId)
        assertEquals(2, updated.updateCount)
        assertEquals("更新后", updated.notification.text)
        assertEquals(1, env.history.records.size)

        assertTrue(ingestor.removed(updated.notification.key, 300L))
        val removed = env.history.records.getValue(first.recordId)
        assertEquals(NotificationStates.REMOVED, removed.state)
        assertEquals(300L, removed.removedAt)

        val reposted = ingestor.posted(data(text = "重发"), 400L)
        assertTrue(reposted.recordId != first.recordId)
        assertEquals(2, env.history.records.size)
        assertEquals(1, reposted.updateCount)
        assertEquals(NotificationStates.ACTIVE, reposted.state)
    }

    @Test
    fun seedActiveSkipsUnchangedRecordsButUpdatesChangedOnes() {
        val env = FakeEnvironment()
        val ingestor = NotificationIngestor(env.history) { 500L }
        val seeded = ingestor.seedActive(listOf(data(key = "seed", text = "原内容")), 500L).single()
        val unchanged = ingestor.seedActive(listOf(data(key = "seed", text = "原内容")), 600L).single()
        assertEquals(seeded.recordId, unchanged.recordId)
        assertEquals(1, unchanged.updateCount)
        assertEquals(500L, unchanged.lastSeenAt)

        val changed = ingestor.seedActive(listOf(data(key = "seed", text = "新内容")), 700L).single()
        assertEquals(seeded.recordId, changed.recordId)
        assertEquals(2, changed.updateCount)
        assertEquals("新内容", changed.notification.text)
    }
}
