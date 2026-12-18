package io.github.djasdh.hermes_go.offline.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTextCodecTest {

    @Test
    fun textLinesRoundTripPreservesEmptyUnicodeAndDelimiters() {
        val lines = listOf("第一行", "", "带:冒号和\n换行", "emoji 😀")
        val encoded = NotificationTextLinesCodec.encode(lines)
        assertEquals(lines, NotificationTextLinesCodec.decode(encoded))
        assertEquals(emptyList<String>(), NotificationTextLinesCodec.decode(NotificationTextLinesCodec.encode(emptyList())))
    }

    @Test
    fun corruptTextLinesAreRejectedWithDecodeError() {
        for (raw in listOf("abc", ":hello", "-1:a", "5:abc", "x:abc", "3:abc2:x")) {
            assertThrows(NotificationDecodeException::class.java) {
                NotificationTextLinesCodec.decode(raw)
            }
        }
    }

    @Test
    fun searchTextIsLowercaseAndCoversVisibleFields() {
        val data = NotificationData(
            key = "k",
            packageName = "com.example",
            notificationId = 1,
            postTime = 1L,
            appName = "不应进入关键词字段",
            title = "Hello 标题",
            text = "BODY",
            bigText = "Big",
            subText = "Sub",
            textLines = listOf("LineOne", "第二行"),
        )
        val search = NotificationSearchText.build(data)
        assertTrue(search.contains("hello 标题"))
        assertTrue(search.contains("body"))
        assertTrue(search.contains("big"))
        assertTrue(search.contains("sub"))
        assertTrue(search.contains("lineone"))
        assertTrue(search.contains("第二行"))
        assertFalse(search.contains("不应进入关键词字段"))
    }
}
