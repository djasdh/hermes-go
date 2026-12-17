package io.github.djasdh.hermes_go.hermes.contract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesExtensionsTest {
    private val extensions = HermesExtensions()

    @Test fun optionalNamespaceRequiresRegistrationAndExactVersion() {
        val name = "test.display"
        val card = extensions.extend(mapOf("title" to "测试"), name, 2, mapOf("mode" to "compact"))
        assertNull(extensions.read(card, name))
        extensions.register(name, 2) { require(it["mode"] is String) }
        assertEquals(2, extensions.capabilities()[name])
        assertEquals("compact", extensions.read(card, name)?.get("mode"))
        assertThrows(IllegalArgumentException::class.java) { extensions.register(name, 3) {} }
        assertEquals(mapOf("title" to "测试"), extensions.desktop(card))
    }

    @Test fun desktopProjectsOnlyStandardFieldsAndActionFields() {
        val input = linkedMapOf<String, Any?>(
            "title" to "Hermes",
            "body" to "done",
            "silent" to false,
            "kind" to "activity",
            "sessionId" to "s1",
            "focusSessionId" to "s2",
            "tag" to "tag",
            "icon" to "/icon.png",
            "activate" to "/chat",
            "notifyId" to "n1",
            "actions" to listOf(
                linkedMapOf("id" to "open", "text" to "打开", "activate" to "/chat", "extra" to 1),
                linkedMapOf("id" to "dismiss", "text" to "关闭"),
            ),
            "extensions" to mapOf("x.y" to mapOf("version" to 1, "data" to mapOf("a" to 1))),
            "unknown" to "drop",
        )
        val projected = extensions.desktop(input)
        assertEquals(
            linkedMapOf<String, Any?>(
                "title" to "Hermes",
                "body" to "done",
                "silent" to false,
                "kind" to "activity",
                "sessionId" to "s1",
                "focusSessionId" to "s2",
                "tag" to "tag",
                "icon" to "/icon.png",
                "activate" to "/chat",
                "notifyId" to "n1",
                "actions" to listOf(
                    linkedMapOf("id" to "open", "text" to "打开", "activate" to "/chat"),
                    linkedMapOf("id" to "dismiss", "text" to "关闭"),
                ),
            ),
            projected,
        )
        assertEquals("drop", input["unknown"])
    }

    @Test fun desktopOmitsNullsAndRejectsWrongTypes() {
        assertEquals(emptyMap<String, Any?>(), extensions.desktop(mapOf("title" to null, "body" to null)))
        assertThrows(IllegalArgumentException::class.java) { extensions.desktop(mapOf("title" to 1)) }
        assertThrows(IllegalArgumentException::class.java) { extensions.desktop(mapOf("silent" to "true")) }
        assertThrows(IllegalArgumentException::class.java) { extensions.desktop(mapOf("actions" to "bad")) }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.desktop(mapOf("actions" to listOf(mapOf("id" to "x"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.desktop(mapOf("actions" to listOf(mapOf("id" to "x", "text" to "y", "activate" to 1))))
        }
    }

    @Test fun extendPreservesUnknownExtensionsAndRoundTripsBuiltins() {
        val phone = mapOf<String, Any?>(
            "taskId" to 7L,
            "statusRevision" to 12L,
            "enabled" to true,
            "selected" to true,
            "backgroundSlot" to false,
            "sessionId" to "s1",
            "paused" to false,
            "extra" to listOf(1L, "x", null),
        )
        val live = mapOf<String, Any?>(
            "shortText" to "执行中",
            "ongoing" to true,
            "promote" to true,
            "startedAt" to 100L,
            "percent" to 25,
        )
        val unknown = mapOf("version" to 2L, "data" to mapOf("opaque" to true))
        val base = mapOf<String, Any?>(
            "title" to "Hermes",
            "body" to "working",
            "silent" to true,
            "actions" to listOf(mapOf("id" to "open", "text" to "查看")),
            "extensions" to mapOf("other.ext" to unknown),
        )
        val withPhone = extensions.extend(base, "hermes-go.phone", 1, phone)
        val withLive = extensions.extend(withPhone, "hermes-go.android.live-update", 1, live)

        assertEquals("Hermes", withLive["title"])
        assertEquals(phone, extensions.read(withLive, "hermes-go.phone"))
        assertEquals(live, extensions.read(withLive, "hermes-go.android.live-update"))
        assertNull(extensions.read(withLive, "other.ext"))
        assertEquals(unknown, (withLive["extensions"] as Map<*, *>)["other.ext"])
        assertNull((base["extensions"] as Map<*, *>)["hermes-go.phone"])
    }

    @Test fun unknownNamespacesCanBeForwardedButNeverReadOrExecuted() {
        val data = mapOf("rpc" to "must.not.execute", "value" to 1L)
        val forwarded = extensions.extend(emptyMap(), "third.party", 3, data)
        val entry = (forwarded["extensions"] as Map<*, *>)["third.party"] as Map<*, *>
        assertEquals(3, entry["version"])
        assertEquals(data, entry["data"])
        assertNull(extensions.read(forwarded, "third.party"))
        assertEquals(emptyMap<String, Any?>(), extensions.desktop(forwarded))
    }

    @Test fun extendDetectsConflictsAndRejectsBadEnvelopes() {
        val base = extensions.extend(emptyMap(), "hermes-go.phone", 1, mapOf("taskId" to 1L))
        assertTrue(extensions.extend(base, "hermes-go.phone", 1, mapOf("taskId" to 1L))["extensions"] is Map<*, *>)
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(base, "hermes-go.phone", 1, mapOf("taskId" to 2L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(base, "hermes-go.phone", 2, mapOf("taskId" to 1L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.android.live-update", 2, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "", 1, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "bad namespace", 1, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "third.party", 0, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(
                mapOf("extensions" to mapOf("third.party" to mapOf("version" to 2, "data" to emptyMap<String, Any?>()))),
                "third.party",
                3,
                emptyMap(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(mapOf("extensions" to "bad"), "third.party", 1, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(
                mapOf("extensions" to mapOf("hermes-go.phone" to mapOf("version" to 2, "data" to emptyMap<String, Any?>()))),
                "hermes-go.android.live-update",
                1,
                emptyMap(),
            )
        }
    }

    @Test fun builtinsValidateKnownFieldsAndJsonShapes() {
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.phone", 1, mapOf("taskId" to 0L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.phone", 1, mapOf("paused" to "no"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.android.live-update", 1, mapOf("ongoing" to 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.android.live-update", 1, mapOf("percent" to 101))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "hermes-go.android.live-update", 1, mapOf("startedAt" to -1L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "third.party", 1, mapOf("bad" to Double.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "third.party", 1, mapOf("bad" to Any()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "third.party", 1, mapOf("bad" to mapOf(1 to "non-string key")))
        }
        var deep: Any? = 1L
        repeat(40) { deep = mapOf("n" to deep) }
        assertThrows(IllegalArgumentException::class.java) {
            extensions.extend(emptyMap(), "third.party", 1, mapOf("deep" to deep))
        }
    }

    @Test fun readReturnsNullForWrongVersionMissingOrCorruptData() {
        val wrongVersion = mapOf(
            "extensions" to mapOf(
                "hermes-go.phone" to mapOf("version" to 2, "data" to mapOf("taskId" to 1L)),
                "hermes-go.android.live-update" to mapOf("version" to 1, "data" to mapOf("percent" to 200)),
            ),
        )
        assertNull(extensions.read(wrongVersion, "hermes-go.phone"))
        assertNull(extensions.read(wrongVersion, "hermes-go.android.live-update"))
        assertNull(extensions.read(emptyMap(), "hermes-go.phone"))
        assertNull(extensions.read(mapOf("extensions" to "bad"), "hermes-go.phone"))
    }
}
