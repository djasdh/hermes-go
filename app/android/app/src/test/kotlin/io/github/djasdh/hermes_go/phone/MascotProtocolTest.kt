package io.github.djasdh.hermes_go.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `phone_mascot` 桥接协议：不占手机任务准入，但保留调用归属与帧上限。 */
class MascotProtocolTest {
    private class FakeHost : PhoneCallHost {
        val admitted = ArrayList<PhoneCaller>()
        val mascotCalls = ArrayList<Pair<PhoneCaller, Map<String, Any?>>>()
        var output = ToolOutput("""{"ok":true,"visible":true}""")

        override fun beginLaunch() = Unit
        override fun admit(caller: PhoneCaller): PhoneCallAdmission {
            admitted += caller
            return PhoneCallAdmission { _, _ -> error("mascot must not enter task admission") }
        }
        override fun endRun(sessionId: String, runId: String, completion: String): String? = null
        override fun endLaunch() = Unit
        override fun mascot(caller: PhoneCaller, args: Map<String, Any?>): ToolOutput {
            mascotCalls += caller to args
            return output
        }
    }

    private fun callLine(name: String, arguments: String, caller: String? = "sess-1", runLifecycle: Int = 1): String {
        val meta = if (caller == null) "" else
            ""","_meta":{"hermes-go/phone-caller":{"v":1,"sessionId":"$caller","runId":"run-1","callId":"call-9","runLifecycle":$runLifecycle}}"""
        return """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"$name","arguments":$arguments$meta}}"""
    }

    @Test fun mascotCallSkipsTaskAdmissionAndKeepsStructuredResult() {
        val host = FakeHost()
        val line = PhoneBridgeProtocol.handle(
            callLine("mascot", """{"action":"show","text":"你好"}"""), host,
        )!!
        val response = Json.parse(line) as Map<*, *>
        assertEquals(11L, response["id"])
        assertFalse(response.containsKey("error"))
        assertTrue(host.admitted.isEmpty())
        assertEquals(1, host.mascotCalls.size)
        val caller = host.mascotCalls.single().first
        assertEquals("sess-1", caller.sessionId)
        assertEquals("run-1", caller.runId)
        assertEquals("call-9", caller.callId)
        assertEquals(mapOf("action" to "show", "text" to "你好"), host.mascotCalls.single().second)
        val result = response["result"] as Map<*, *>
        assertEquals(false, result["isError"])
        val text = ((result["content"] as List<*>).single() as Map<*, *>)["text"]
        assertEquals("""{"ok":true,"visible":true}""", text)
    }

    @Test fun mascotErrorAndArgumentsArePassedThroughWithoutAdmission() {
        val host = FakeHost().apply { output = ToolOutput("""{"ok":false,"reason":"invalid"}""", isError = true) }
        val response = Json.parse(PhoneBridgeProtocol.handle(
            callLine("mascot", """{"action":"hide","extra":1}"""), host,
        )!!) as Map<*, *>
        val result = response["result"] as Map<*, *>
        assertEquals(true, result["isError"])
        assertTrue(host.admitted.isEmpty())
        assertEquals(mapOf("action" to "hide", "extra" to 1L), host.mascotCalls.single().second)
    }

    @Test fun mascotRequiresBoundCallerMetadataAndRejectsLegacyLifecycle() {
        val host = FakeHost()
        for (line in listOf(
            callLine("mascot", """{"action":"status"}""", caller = null),
            callLine("mascot", """{"action":"status"}""", runLifecycle = 0),
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"mascot","arguments":{}}}""",
        )) {
            val response = Json.parse(PhoneBridgeProtocol.handle(line, host)!!) as Map<*, *>
            val error = response["error"] as Map<*, *>
            assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), error["code"])
        }
        assertTrue(host.mascotCalls.isEmpty())
        assertTrue(host.admitted.isEmpty())
    }
}
