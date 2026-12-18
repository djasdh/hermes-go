package io.github.djasdh.hermes_go.offline.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationModelsTest {

    private fun sample(
        key: String = "0|com.example|42|tag|100",
        title: String = "标题",
        text: String = "正文",
    ) = NotificationData(
        key = key,
        packageName = "com.example",
        notificationId = 42,
        postTime = 1_000L,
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
        whenTime = 2_000L,
        ongoing = true,
        groupSummary = false,
    )

    @Test
    fun validModelsAndEventFactoriesKeepContractFields() {
        val data = sample()
        val posted = NotificationEvents.posted(data, 3_000L)
        assertEquals(NotificationEventTypes.POSTED, posted.type)
        assertEquals(data, posted.notification)
        assertEquals(data.key, posted.notificationKey)
        assertEquals(3_000L, posted.timestamp)

        val removed = NotificationEvents.removed(data.key, 4_000L, removalReason = 2)
        assertEquals(NotificationEventTypes.REMOVED, removed.type)
        assertNull(removed.notification)
        assertEquals(data.key, removed.notificationKey)
        assertEquals(2, removed.removalReason)

        val connected = NotificationEvents.connected(5_000L)
        assertEquals(NotificationEventTypes.CONNECTED, connected.type)
        assertNull(connected.notification)
        assertNull(connected.notificationKey)

        val record = NotificationRecord(
            recordId = "record-1",
            notification = data,
            firstSeenAt = 3_000L,
            lastSeenAt = 4_000L,
            updatedAt = 4_000L,
        )
        assertEquals(NotificationStates.ACTIVE, record.state)
        assertEquals(1, record.updateCount)
        assertNull(record.removedAt)
    }

    @Test
    fun notificationRejectsBlankIdentityAndNegativeTime() {
        assertThrows(NotificationArgumentException::class.java) { sample(key = " ") }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationData(key = "k", packageName = " ", notificationId = 1, postTime = 1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationData(key = "k", packageName = "p", notificationId = 1, postTime = -1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationData(key = "k", packageName = "p", notificationId = 1, postTime = 1L, whenTime = -5L)
        }
    }

    @Test
    fun eventValidationRejectsWrongCombinations() {
        val data = sample()
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvent(type = "unknown", timestamp = 1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvent(type = NotificationEventTypes.POSTED, timestamp = 1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvent(
                type = NotificationEventTypes.POSTED,
                timestamp = 1L,
                notification = data,
                notificationKey = "另一个键",
            )
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvents.removed("", 1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvent(
                type = NotificationEventTypes.REMOVED,
                timestamp = 1L,
                notificationKey = data.key,
                notification = sample(key = "不同键"),
            )
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvent(
                type = NotificationEventTypes.CONNECTED,
                timestamp = 1L,
                notificationKey = data.key,
            )
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationEvents.connected(-1L)
        }
    }

    @Test
    fun recordRejectsInvalidIdentityStateAndCount() {
        val data = sample()
        assertThrows(NotificationArgumentException::class.java) {
            NotificationRecord(" ", data, 1L, 1L, 1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationRecord("r", data, 1L, 1L, 1L, state = "deleted")
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationRecord("r", data, 1L, 1L, 1L, updateCount = 0)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationRecord("r", data, 1L, 1L, 1L, removedAt = -1L)
        }
    }

    @Test
    fun filterAndQueryRejectInvalidParameters() {
        val ok = NotificationFilter(
            packageNames = listOf("com.example"),
            states = listOf(NotificationStates.ACTIVE),
            fromTime = 100L,
            toTime = 200L,
            keyword = " hello ",
        )
        assertEquals(listOf("com.example"), ok.packageNames)

        assertThrows(NotificationArgumentException::class.java) {
            NotificationFilter(fromTime = 200L, toTime = 100L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationFilter(states = listOf("active", "unknown"))
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationFilter(packageNames = listOf(""))
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationFilter(fromTime = -1L)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationQuery(limit = 0)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationQuery(limit = NotificationValidation.MAX_QUERY_LIMIT + 1)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationQuery(limit = 10, sort = "random")
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationQuery(limit = 10, cursor = "  ")
        }
    }

    @Test
    fun filterDefaultsIncludeOngoingAndGroupSummary() {
        val filter = NotificationFilter()
        assertTrue(filter.includeOngoing)
        assertTrue(filter.includeGroupSummary)
        assertEquals(NotificationQuery(limit = 10), NotificationQuery(limit = 10, sort = NotificationSort.NEWEST))
    }
}
