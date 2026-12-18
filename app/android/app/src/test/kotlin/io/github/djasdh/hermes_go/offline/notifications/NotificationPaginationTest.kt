package io.github.djasdh.hermes_go.offline.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class NotificationPaginationTest {

    @Test
    fun cursorRoundTripsForBothSorts() {
        for (sort in NotificationSort.ALL) {
            val token = NotificationCursors.encode(sort, 12_345L, "record-abc")
            assertEquals(
                NotificationCursorPosition(12_345L, "record-abc"),
                NotificationCursors.decode(token, sort),
            )
        }
    }

    @Test
    fun cursorRejectsWrongSortMalformedAndOutOfRangeValues() {
        val newest = NotificationCursors.encode(NotificationSort.NEWEST, 100L, "r1")
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.decode(newest, NotificationSort.OLDEST)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.decode("not base64 !!", NotificationSort.NEWEST)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.decode("", NotificationSort.NEWEST)
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.encode("bad", 1L, "r")
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.encode(NotificationSort.NEWEST, -1L, "r")
        }
        assertThrows(NotificationArgumentException::class.java) {
            NotificationCursors.encode(NotificationSort.NEWEST, 1L, " ")
        }

        val badCases = listOf(
            "2\nnewest\n100\nr1",
            "1\nunknown\n100\nr1",
            "1\nnewest\nabc\nr1",
            "1\nnewest\n-5\nr1",
            "1\nnewest\n100\n ",
            "1\nnewest\n100",
        )
        for (raw in badCases) {
            val token = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.toByteArray(Charsets.UTF_8))
            assertThrows(NotificationArgumentException::class.java) {
                NotificationCursors.decode(token, NotificationSort.NEWEST)
            }
        }
    }
}
