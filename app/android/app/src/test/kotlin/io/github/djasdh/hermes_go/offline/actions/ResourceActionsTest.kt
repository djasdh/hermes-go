package io.github.djasdh.hermes_go.offline.actions

import org.junit.Assert.*
import org.junit.Test

class ResourceActionsTest {
    private val resource = mapOf("kind" to "image", "ref" to "image:1", "version" to "2")
    private val actions = ResourceActions { input ->
        when (input) {
            "image:missing" -> throw PhoneActionException("NOT_FOUND", "已删除")
            "image:denied" -> throw SecurityException()
            else -> resource
        }
    }

    @Test fun batchPreservesPartialFailuresAndDuplicates() {
        val result = actions.call(mapOf("action" to "resolve_batch", "resources" to listOf(
            resource, "image:missing", resource, "image:denied", resource + ("version" to "1"),
        )))
        val rows = (result["items"] as List<*>).map { it as Map<*, *> }
        assertEquals(listOf(true, false, true, false, false), rows.map { it["ok"] })
        assertEquals(listOf("NOT_FOUND", "PERMISSION_DENIED", "CHANGED"), rows.mapNotNull {
            (it["error"] as? Map<*, *>)?.get("code")
        })
        assertEquals(resource, rows[2]["resource"])
    }

    @Test fun deniedDoesNotImplyDeletion() {
        fun validate(ref: String) = actions.call(mapOf("action" to "validate", "resource" to ref))
        assertNull(validate("image:denied")["exists"])
        assertEquals(false, validate("image:missing")["exists"])
        assertEquals(true, validate("image:1")["valid"])
    }

    @Test fun cannotResolveAPathOrRelabelAnObject() {
        for (input in listOf("file:///data/x", "content://other/1", resource + ("kind" to "contact"))) {
            val error = assertThrows(PhoneActionException::class.java) {
                actions.call(mapOf("action" to "resolve", "resource" to input))
            }
            assertEquals("INVALID_ARGUMENT", error.code)
        }
    }
}
