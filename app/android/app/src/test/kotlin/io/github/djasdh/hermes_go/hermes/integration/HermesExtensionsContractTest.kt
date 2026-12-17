package io.github.djasdh.hermes_go.hermes.integration

import io.github.djasdh.hermes_go.hermes.contract.HermesExtensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesExtensionsContractTest {
    @Test
    fun desktopProjectionMatchesPinnedNotificationSamples() {
        val cases = HermesFixtures.desktopCases()
        assertTrue("固定样本不能为空", cases.isNotEmpty())
        for (case in cases) {
            val extensions = HermesExtensions()
            if (case.valid) {
                val projected = extensions.desktop(case.input)
                assertEquals(case.name, case.expected, projected)
                assertEquals(case.name, case.expected.keys, projected.keys)
                assertTrue("${case.name}: desktop 投影不含 extensions", "extensions" !in projected)
            } else {
                assertThrows(case.name, IllegalArgumentException::class.java) {
                    extensions.desktop(case.input)
                }
            }
        }
    }

    @Test
    fun extendRoundTripsLiveUpdateAndHidesMalformedExtensionsFromRead() {
        val extensions = HermesExtensions()
        val live = mapOf(
            "shortText" to "执行中",
            "ongoing" to true,
            "promote" to true,
            "percent" to 42,
            "startedAt" to 1765840000123L,
        )
        val card = extensions.extend(
            mapOf(
                "title" to "Hermes Go",
                "body" to "正在运行",
                "kind" to "activity",
                "sessionId" to "sess-1",
                "actions" to listOf(mapOf("id" to "interrupt", "text" to "停止任务")),
            ),
            "hermes-go.android.live-update",
            1,
            live,
        )
        val data = extensions.read(card, "hermes-go.android.live-update")
            ?: error("live-update 扩展应可读取")
        assertEquals("执行中", data["shortText"])
        assertEquals(true, data["ongoing"])
        assertEquals(true, data["promote"])
        assertEquals(42, data["percent"])
        assertEquals(1765840000123L, data["startedAt"])
        assertEquals(card["title"], extensions.desktop(card)["title"])

        // 再次以相同数据扩展必须幂等，不覆盖其它字段。
        val again = extensions.extend(card, "hermes-go.android.live-update", 1, live)
        assertEquals(card, again)

        // 相同命名空间不同版本/数据必须拒绝。
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(card, "hermes-go.android.live-update", 1, live + ("percent" to 43))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(card, "hermes-go.android.live-update", 2, live)
        }

        // 未知命名空间结构保留，但 read 永远返回 null。
        val withUnknown = extensions.extend(card, "com.example.demo", 3, mapOf("flag" to true))
        assertNull(extensions.read(withUnknown, "com.example.demo"))
        assertNull(extensions.read(card, "missing.namespace"))
    }

    @Test
    fun knownExtensionValidationRejectsOutOfRangeOrWrongTypes() {
        val extensions = HermesExtensions()
        val base = mapOf("title" to "t")
        fun extend(data: Map<String, Any?>) =
            extensions.extend(base, "hermes-go.android.live-update", 1, data)

        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("shortText" to 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("ongoing" to "true"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("promote" to 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("percent" to -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("percent" to 101))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("percent" to Double.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("startedAt" to -1L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extend(mapOf("startedAt" to 1.5))
        }
        // 边界值必须接受，且读取时保留原始数值类型。
        val edges = extend(mapOf<String, Any?>("percent" to 0, "startedAt" to 0L))
        assertEquals(0, extensions.read(edges, "hermes-go.android.live-update")?.get("percent"))
        val upper = extend(mapOf<String, Any?>("percent" to 100, "startedAt" to Long.MAX_VALUE))
        assertEquals(100, extensions.read(upper, "hermes-go.android.live-update")?.get("percent"))
    }

    @Test
    fun readReturnsNullForCorruptedExtensionsWithoutThrowing() {
        val extensions = HermesExtensions()
        val namespaces = listOf(
            mapOf("extensions" to "not-an-object"),
            mapOf("extensions" to mapOf("bad namespace!" to mapOf("version" to 1, "data" to emptyMap<String, Any?>()))),
            mapOf("extensions" to mapOf("hermes-go.android.live-update" to mapOf("version" to 2, "data" to emptyMap<String, Any?>()))),
            mapOf("extensions" to mapOf("hermes-go.android.live-update" to mapOf("version" to 1, "data" to mapOf("percent" to 200)))),
            mapOf("extensions" to mapOf("hermes-go.android.live-update" to mapOf("version" to 1, "data" to mapOf("shortText" to false)))),
            mapOf("extensions" to mapOf("hermes-go.android.live-update" to mapOf("version" to 1, "data" to "bad"))),
        )
        for (input in namespaces) {
            assertNull(extensions.read(input, "hermes-go.android.live-update"))
        }
    }

    @Test
    fun deepOrUnsupportedDataIsRejectedInsteadOfLeakingObjects() {
        val extensions = HermesExtensions()
        var nested: Any = "leaf"
        repeat(40) { nested = mapOf("child" to nested) }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(
                mapOf("title" to "t"),
                "com.example.deep",
                1,
                mapOf("root" to nested),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(
                mapOf("title" to "t"),
                "com.example.bad",
                1,
                mapOf("instance" to StringBuilder("mutable")),
            )
        }
    }
}
