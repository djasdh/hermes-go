package io.github.djasdh.hermes_go.offline.notifications

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NotificationFilterSqlTest {

    @Test
    fun nullFilterMatchesEverythingWithoutArguments() {
        val clause = NotificationSqlFilter.build(null)
        assertEquals("1", clause.sql)
        assertArrayEquals(emptyArray<String>(), clause.args)
    }

    @Test
    fun fullFilterBuildsParameterizedConditionsAndEscapesKeyword() {
        val filter = NotificationFilter(
            packageNames = listOf("com.a", "com.b"),
            channelIds = listOf("ch1"),
            categories = listOf("msg"),
            states = listOf(NotificationStates.ACTIVE, NotificationStates.REMOVED),
            fromTime = 1_000L,
            toTime = 2_000L,
            keyword = "Hello 50%_",
            includeOngoing = false,
            includeGroupSummary = false,
        )
        val clause = NotificationSqlFilter.build(filter)
        assertEquals(
            "package_name IN (?, ?) AND channel_id IN (?) AND category IN (?) " +
                "AND state IN (?, ?) AND post_time >= ? AND post_time < ? " +
                "AND search_text LIKE ? ESCAPE '\\' AND ongoing = 0 AND group_summary = 0",
            clause.sql,
        )
        assertArrayEquals(
            arrayOf(
                "com.a", "com.b", "ch1", "msg",
                NotificationStates.ACTIVE, NotificationStates.REMOVED,
                "1000", "2000", "%hello 50\\%\\_%",
            ),
            clause.args,
        )
    }

    @Test
    fun emptyListMatchesNothingAndBlankKeywordIsIgnored() {
        val empty = NotificationFilter(packageNames = emptyList())
        val emptyClause = NotificationSqlFilter.build(empty)
        assertEquals("0", emptyClause.sql)
        assertEquals(0, emptyClause.args.size)

        val blankKeyword = NotificationFilter(keyword = "   ", includeOngoing = true, includeGroupSummary = true)
        val blankClause = NotificationSqlFilter.build(blankKeyword)
        assertEquals("1", blankClause.sql)
        assertEquals(0, blankClause.args.size)
    }

    @Test
    fun likeEscapingCoversBackslashPercentAndUnderscore() {
        assertEquals("a\\\\b\\%c\\_d", NotificationSqlFilter.escapeLike("a\\b%c_d"))
        assertThrows(NotificationArgumentException::class.java) {
            NotificationFilter(states = listOf("bogus"))
        }
    }
}
