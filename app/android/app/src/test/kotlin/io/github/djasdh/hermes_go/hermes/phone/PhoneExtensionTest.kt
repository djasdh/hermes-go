package io.github.djasdh.hermes_go.hermes.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneExtensionTest {
    private fun status(
        revision: Any?,
        tasks: List<Map<String, Any?>>,
        enabled: Any? = true,
        selectedTaskId: Any? = null,
        taskProtocol: Any? = 1,
    ): Map<String, Any?> = linkedMapOf(
        "statusRevision" to revision,
        "enabled" to enabled,
        "taskProtocol" to taskProtocol,
        "selectedTaskId" to selectedTaskId,
        "background" to mapOf("mode" to "off", "ready" to false),
        "tasks" to tasks,
    )

    private fun task(
        id: Any? = 7L,
        sessionId: Any? = "session-a",
        active: Any? = true,
        paused: Any? = false,
        app: Any? = "微信",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "sessionId" to sessionId,
        "active" to active,
        "paused" to paused,
        "app" to app,
        "stopped" to false,
        "retiring" to false,
        "runId" to "run-1",
        "generation" to 3L,
    ) + extra

    @Test fun acceptsStrictlyNewerRevisionsAndRejectsStaleOrDuplicate() {
        val extension = PhoneExtension()
        assertTrue(extension.accept(status(1L, listOf(task(id = 7L)))))
        assertFalse(extension.accept(status(1L, listOf(task(id = 8L)))))
        assertTrue(extension.accept(status(2, listOf(task(id = 8L)))))
        assertFalse(extension.accept(status(1L, listOf(task(id = 9L)))))
        assertFalse(extension.accept(status(2L, listOf(task(id = 9L)))))

        val view = extension.forSession("session-a")
        assertNotNull(view)
        assertEquals(8L, view!!.taskId)
        assertEquals(2L, view.data["statusRevision"])
    }

    @Test fun rejectsMissingMalformedOrNonPositiveRevisions() {
        val extension = PhoneExtension()
        val tasks = listOf(task())
        assertFalse(extension.accept(status(null, tasks)))
        assertFalse(extension.accept(status(0L, tasks)))
        assertFalse(extension.accept(status(-3L, tasks)))
        assertFalse(extension.accept(status("4", tasks)))
        assertFalse(extension.accept(status(1.5, tasks)))
        assertNull(extension.forSession("session-a"))
        assertTrue(extension.accept(status(1L, tasks)))
    }

    @Test fun resetForgetsStatusAndAllowsLowerRevisionAgain() {
        val extension = PhoneExtension()
        assertTrue(extension.accept(status(10L, listOf(task()))))
        assertNotNull(extension.forSession("session-a"))
        extension.reset()
        assertNull(extension.forSession("session-a"))
        assertTrue(extension.accept(status(1L, listOf(task(id = 11L)))))
        assertEquals(11L, extension.forSession("session-a")!!.taskId)
    }

    @Test fun forSessionUsesExactSessionAndRealActiveTaskIdOnly() {
        val extension = PhoneExtension()
        val tasks = listOf(
            task(id = 1L, sessionId = "session-a", active = false, app = "旧任务"),
            task(id = 2L, sessionId = "session-a", active = true, app = "当前主屏"),
            task(id = 3L, sessionId = "session-b", active = true, app = "别人的"),
            task(id = 4L, sessionId = null, active = true, app = "旧版"),
            task(id = 5L, sessionId = "session-a", active = true, app = "已停止", extra = mapOf("stopped" to true)),
        )
        assertTrue(extension.accept(status(5L, tasks, selectedTaskId = 3L)))

        val view = extension.forSession("session-a")
        assertNotNull(view)
        assertEquals(2L, view!!.taskId)
        assertEquals(3L, extension.forSession("session-b")!!.taskId)
        assertNull(extension.forSession("session-c"))
        assertNull(extension.forSession(""))
    }

    @Test fun prefersNewestRealActiveTaskWhenSameSessionHasMoreThanOne() {
        val extension = PhoneExtension()
        val tasks = listOf(
            task(id = 12, sessionId = "session-a"),
            task(id = 21L, sessionId = "session-a"),
        )
        assertTrue(extension.accept(status(1L, tasks)))
        assertEquals(21L, extension.forSession("session-a")!!.taskId)
    }

    @Test fun ignoresTasksWhenExplicitProtocolIsUnsupported() {
        val extension = PhoneExtension()
        assertTrue(extension.accept(status(1L, listOf(task()), taskProtocol = 0)))
        assertNull(extension.forSession("session-a"))
        assertTrue(extension.accept(status(2L, listOf(task()), taskProtocol = null)))
        assertNotNull(extension.forSession("session-a"))
    }

    @Test fun labelAndActionsReflectRealPausedBackgroundAndAvailabilityState() {
        val extension = PhoneExtension()

        assertTrue(extension.accept(status(1L, listOf(task(app = "  微信\n\t聊天  ")))))
        val main = extension.forSession("session-a")!!
        assertFalse(main.paused)
        assertEquals("主屏 · 微信 聊天", main.label)
        assertEquals(listOf("pause", "stop"), main.actions)

        assertTrue(extension.accept(status(2L, listOf(task(
            id = 8L,
            paused = true,
            app = "相机",
            extra = mapOf("backgroundSlot" to true),
        )))))
        val background = extension.forSession("session-a")!!
        assertTrue(background.paused)
        assertEquals("后台屏 · 相机", background.label)
        assertEquals(listOf("resume", "stop", "takeover"), background.actions)

        assertTrue(extension.accept(status(3L, listOf(task(
            id = 9L,
            app = "地图",
            extra = mapOf("parkedDisplay" to mapOf("taskId" to 9L)),
        )), enabled = false)))
        val unavailable = extension.forSession("session-a")!!
        assertEquals("后台屏 · 地图", unavailable.label)
        assertEquals(listOf("pause", "stop"), unavailable.actions)
    }

    @Test fun dataCarriesDetachedPhoneExtensionMetadataAndCannotMutateAcceptedSnapshot() {
        val extension = PhoneExtension()
        val waitingApp = linkedMapOf<String, Any?>("kind" to "known", "packageName" to "com.example")
        val original = linkedMapOf<String, Any?>(
            "id" to 7L,
            "sessionId" to "session-a",
            "active" to true,
            "paused" to false,
            "app" to "示例",
            "runId" to "run-1",
            "backgroundSlot" to false,
            "waitingForApp" to waitingApp,
        )
        assertTrue(extension.accept(status(4L, listOf(original), selectedTaskId = 7L)))

        waitingApp["packageName"] = "com.evil"
        original["active"] = false
        original["sessionId"] = "session-b"

        val view = extension.forSession("session-a")!!
        assertEquals(7L, view.taskId)
        assertEquals(4L, view.data["statusRevision"])
        assertEquals(true, view.data["enabled"])
        assertEquals(true, view.data["selected"])
        assertEquals(false, view.data["backgroundSlot"])
        assertEquals(7L, view.data["taskId"])
        assertEquals("run-1", view.data["runId"])
        val waiting = view.data["waitingForApp"] as Map<*, *>
        assertEquals("com.example", waiting["packageName"])
        val background = view.data["background"] as Map<*, *>
        assertEquals("off", background["mode"])

        @Suppress("UNCHECKED_CAST")
        (view.data["waitingForApp"] as MutableMap<String, Any?>)["packageName"] = "com.changed"
        val again = extension.forSession("session-a")!!
        assertEquals("com.example", (again.data["waitingForApp"] as Map<*, *>)["packageName"])
    }

    @Test fun missingOrMalformedTaskListYieldsNoView() {
        val extension = PhoneExtension()
        assertTrue(extension.accept(linkedMapOf("statusRevision" to 1L, "tasks" to "bad")))
        assertNull(extension.forSession("session-a"))
        assertTrue(extension.accept(linkedMapOf(
            "statusRevision" to 2L,
            "taskProtocol" to 1,
            "tasks" to listOf(mapOf("id" to 0L, "sessionId" to "session-a", "active" to true)),
        )))
        assertNull(extension.forSession("session-a"))
    }
}
