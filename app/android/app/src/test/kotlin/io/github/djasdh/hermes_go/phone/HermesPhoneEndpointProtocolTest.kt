package io.github.djasdh.hermes_go.phone

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HermesPhoneEndpointProtocolTest {
    private class FakeHost : PhoneCallHost {
        val admissions = ArrayList<PhoneCaller?>()
        val calls = ArrayList<Triple<PhoneCaller, String, Map<String, Any?>>>()
        val ends = ArrayList<Triple<String, String, String>>()
        var launches = 0
        var output: (String, Map<String, Any?>) -> ToolOutput = { _, _ -> ToolOutput("ok") }
        var runError: Exception? = null
        var endFailure: String? = null

        override fun beginLaunch() {
            launches++
        }

        override fun admit(caller: PhoneCaller): PhoneCallAdmission {
            admissions += caller
            return PhoneCallAdmission { name, args ->
                calls += Triple(caller, name, args)
                runError?.let { throw it }
                output(name, args)
            }
        }

        override fun endRun(sessionId: String, runId: String, completion: String): String? {
            ends += Triple(sessionId, runId, completion)
            return endFailure
        }

        override fun endLaunch() = Unit
    }

    private class FakeChannel(private val lines: ArrayDeque<String>) : PhoneBridgeChannel {
        val written = ArrayList<String>()
        var closed = false

        override fun readLine(maxBytes: Int, timeoutMs: Int): String? {
            val line = lines.removeFirstOrNull() ?: return null
            if (line.toByteArray(Charsets.UTF_8).size > maxBytes) throw PhoneBridgeFrameTooLarge()
            return line
        }

        override fun writeLine(line: String) {
            written += line
        }

        override fun close() {
            closed = true
        }
    }

    private fun map(text: String): Map<*, *> = Json.parse(text) as Map<*, *>

    private fun callLine(
        id: Int,
        name: String,
        arguments: String = "{}",
        meta: String? = null,
    ): String {
        val metaPart = if (meta == null) "" else ""","_meta":$meta"""
        return """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$arguments$metaPart}}"""
    }

    private fun callerMeta(
        session: String = "sess-1",
        run: String = "run-1",
        call: String = "call-1",
        lifecycle: Int = 1,
        key: String = "hermes-go/phone-caller",
    ): String =
        """{"$key":{"v":1,"sessionId":"$session","runId":"$run","callId":"$call","runLifecycle":$lifecycle}}"""

    @Test fun helloRequiresVersionOneAndExactToken() {
        assertTrue(PhoneBridgeProtocol.helloOk("""{"hermesPhone":1,"token":"secret"}""", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("""{"hermesPhone":1,"token":"other"}""", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("""{"hermesPhone":2,"token":"secret"}""", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("""{"token":"secret"}""", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("""{"hermesPhone":1,"token":123}""", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("not json", "secret"))
        assertFalse(PhoneBridgeProtocol.helloOk("""{"hermesPhone":1,"token":""}""", ""))
    }

    @Test fun toolsCallPreservesCallerTextAndImageBlocks() {
        val host = FakeHost()
        host.output = { _, _ -> ToolOutput("屏幕 s1", isError = false, image = byteArrayOf(1, 2, 3), imageMime = "image/png") }
        val request = callLine(
            id = 7,
            name = "screen",
            arguments = """{"image":true,"n":2,"background":false}""",
            meta = callerMeta(),
        )
        val response = map(PhoneBridgeProtocol.handle(request, host)!!)
        assertEquals("2.0", response["jsonrpc"])
        assertEquals(7L, response["id"])
        assertFalse(response.containsKey("error"))

        val caller = host.admissions.single()!!
        assertEquals("sess-1", caller.sessionId)
        assertEquals("run-1", caller.runId)
        assertEquals("call-1", caller.callId)
        assertEquals(1, caller.runLifecycle)
        assertEquals("screen", host.calls.single().second)
        assertEquals(mapOf("image" to true, "n" to 2L, "background" to false), host.calls.single().third)

        val result = response["result"] as Map<*, *>
        assertEquals(false, result["isError"])
        val content = result["content"] as List<*>
        assertEquals(2, content.size)
        val text = content[0] as Map<*, *>
        assertEquals("text", text["type"])
        assertEquals("屏幕 s1", text["text"])
        val image = content[1] as Map<*, *>
        assertEquals("image", image["type"])
        assertEquals("image/png", image["mimeType"])
        assertEquals(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), image["data"])
    }

    @Test fun acceptsLegacyAliasAndRejectsMalformedCallerMetadata() {
        val host = FakeHost()
        val alias = PhoneBridgeProtocol.handle(
            callLine(1, "apps", meta = callerMeta(key = "hermes-go/phone-caller")), host,
        )!!
        assertFalse(alias.contains("error"))
        assertEquals("sess-1", host.admissions.single()!!.sessionId)

        val bad = map(PhoneBridgeProtocol.handle(
            callLine(2, "apps", meta = """{"hermes-go/phone-caller":{"v":2}}"""), host,
        )!!)
        val error = bad["error"] as Map<*, *>
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), error["code"])
        assertEquals(1, host.admissions.size)
        assertEquals(1, host.calls.size)

        val badMeta = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"apps","_meta":"x"}}""",
            host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), (badMeta["error"] as Map<*, *>)["code"])
    }

    @Test fun connectionHandlesContinuousRequestsAndRunEnd() {
        var count = 0
        val host = FakeHost().apply {
            output = { _, _ -> ToolOutput("reply-${++count}") }
        }
        val channel = FakeChannel(ArrayDeque(listOf(
            """{"hermesPhone":1,"token":"tok"}""",
            callLine(1, "screen", meta = callerMeta(call = "c1")),
            "",
            callLine(2, "apps", meta = callerMeta(call = "c2")),
            """{"jsonrpc":"2.0","id":3,"method":"hermes-go/phone-run-end","params":{"v":1,"sessionId":"sess-1","runId":"run-1","completion":"unknown"}}""",
        )))
        PhoneBridgeConnection(channel, "tok", host).serve()

        assertEquals(3, channel.written.size)
        assertTrue(channel.closed)
        assertEquals(listOf(1L, 2L, 3L), channel.written.map { map(it)["id"] })
        assertEquals(2, host.calls.size)
        val firstResult = map(channel.written[0])["result"] as Map<*, *>
        assertEquals("reply-1", ((firstResult["content"] as List<*>)[0] as Map<*, *>)["text"])
        assertFalse(channel.written[2].contains("error"))
        assertEquals(Triple("sess-1", "run-1", "unknown"), host.ends.single())
    }

    @Test fun connectionRejectsBadHelloBeforeReadingRequests() {
        val host = FakeHost()
        val channel = FakeChannel(ArrayDeque(listOf(
            """{"hermesPhone":1,"token":"wrong"}""",
            callLine(1, "apps", meta = callerMeta()),
        )))
        PhoneBridgeConnection(channel, "tok", host).serve()
        assertTrue(channel.written.isEmpty())
        assertTrue(host.admissions.isEmpty())
        assertTrue(channel.closed)
    }

    @Test fun connectionClosesOnOversizedFrameWithoutDispatch() {
        val host = FakeHost()
        val huge = "x".repeat(200)
        val channel = FakeChannel(ArrayDeque(listOf(
            """{"hermesPhone":1,"token":"tok"}""",
            callLine(1, "apps", meta = callerMeta()) + " ".repeat(200),
        )))
        PhoneBridgeConnection(channel, "tok", host, maxFrameBytes = huge.length + 10).serve()
        assertTrue(host.admissions.isEmpty())
        assertTrue(channel.written.isEmpty())
        assertTrue(channel.closed)
    }

    @Test fun protocolReportsJsonRpcErrorsAndNeverDispatchesInvalidRequests() {
        val host = FakeHost()
        val parse = map(PhoneBridgeProtocol.handle("{broken", host)!!)
        assertNull(parse["id"])
        assertEquals(PhoneBridgeProtocol.PARSE_ERROR.toLong(), (parse["error"] as Map<*, *>)["code"])

        val notObject = map(PhoneBridgeProtocol.handle("[]", host)!!)
        assertEquals(PhoneBridgeProtocol.INVALID_REQUEST.toLong(), (notObject["error"] as Map<*, *>)["code"])

        val unknown = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", host,
        )!!)
        assertEquals(PhoneBridgeProtocol.METHOD_NOT_FOUND.toLong(), (unknown["error"] as Map<*, *>)["code"])

        assertNull(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","method":"tools/call","params":{"name":"apps"}}""", host,
        ))

        val missingName = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"arguments":{}}}""", host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), (missingName["error"] as Map<*, *>)["code"])

        val badArgs = map(PhoneBridgeProtocol.handle(
            callLine(3, "apps", arguments = "[]"), host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), (badArgs["error"] as Map<*, *>)["code"])
        for (invalid in listOf(callLine(4, "apps"), callLine(5, "apps", meta = callerMeta(lifecycle = 0)),
            callLine(6, "focus_text", meta = callerMeta()), callLine(7, "apps", """{"x":1,"x":2}""", callerMeta()))) {
            assertTrue(map(PhoneBridgeProtocol.handle(invalid, host)!!).containsKey("error"))
        }
        assertTrue(host.admissions.isEmpty())
    }

    @Test fun runEndValidationCapacityAndHostFailures() {
        val host = FakeHost()
        val invalidVersion = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":1,"method":"hermes-go/phone-run-end","params":{"v":2,"sessionId":"s","runId":"r"}}""",
            host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), (invalidVersion["error"] as Map<*, *>)["code"])
        val invalidCompletion = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":2,"method":"hermes-go/phone-run-end","params":{"v":1,"sessionId":"s","runId":"r","completion":"done"}}""",
            host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INVALID_PARAMS.toLong(), (invalidCompletion["error"] as Map<*, *>)["code"])
        assertTrue(host.ends.isEmpty())

        host.endFailure = "容量满"
        val capacity = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":3,"method":"hermes-go/phone-run-end","params":{"v":1,"sessionId":"s","runId":"r","completion":"completed"}}""",
            host,
        )!!)
        val error = capacity["error"] as Map<*, *>
        assertEquals(PhoneBridgeProtocol.SERVER_ERROR.toLong(), error["code"])
        assertEquals("容量满", error["message"])

        host.endFailure = null
        val accepted = map(PhoneBridgeProtocol.handle(
            """{"jsonrpc":"2.0","id":4,"method":"hermes-go/phone-run-end","params":{"v":1,"sessionId":"s","runId":"r"}}""",
            host,
        )!!)
        assertEquals(emptyMap<String, Any?>(), accepted["result"])
        assertEquals(Triple("s", "r", "unknown"), host.ends.last())

        host.runError = IllegalStateException("boom")
        val failedRun = map(PhoneBridgeProtocol.handle(
            callLine(5, "tap", meta = callerMeta()), host,
        )!!)
        assertEquals(PhoneBridgeProtocol.INTERNAL_ERROR.toLong(), (failedRun["error"] as Map<*, *>)["code"])
    }

    @Test fun acceptedRefusalStillReturnsStructuredToolError() {
        val host = FakeHost().apply {
            output = { _, _ -> ToolOutput("主开关已关", isError = true) }
        }
        val response = map(PhoneBridgeProtocol.handle(callLine(1, "apps", meta = callerMeta()), host)!!)
        val result = response["result"] as Map<*, *>
        assertEquals(true, result["isError"])
        val text = ((result["content"] as List<*>)[0] as Map<*, *>)["text"]
        assertEquals("主开关已关", text)
    }

    @Test fun responseOverFrameLimitBecomesProtocolError() {
        val host = FakeHost().apply { output = { _, _ -> ToolOutput("x".repeat(100)) } }
        val response = map(PhoneBridgeProtocol.handle(callLine(9, "apps", meta = callerMeta()), host, maxFrameBytes = 32)!!)
        val error = response["error"] as Map<*, *>
        assertEquals(PhoneBridgeProtocol.INTERNAL_ERROR.toLong(), error["code"])
        assertTrue((error["message"] as String).isNotBlank())
    }

    @Test fun lineReaderEnforcesFrameSizeNewlinesAndTimeout() {
        val input = ByteArrayInputStream("a\r\nb\n最后\n".toByteArray(Charsets.UTF_8))
        val reader = PhoneBridgeLineReader(input)
        assertEquals("a", reader.readLine(16))
        assertEquals("b", reader.readLine(16))
        assertEquals("最后", reader.readLine(16))
        assertNull(reader.readLine(16))

        val trailing = PhoneBridgeLineReader(ByteArrayInputStream("tail".toByteArray(Charsets.UTF_8)))
        org.junit.Assert.assertThrows(IOException::class.java) { trailing.readLine(10) }

        val tooLong = PhoneBridgeLineReader(ByteArrayInputStream("12345\n".toByteArray(Charsets.UTF_8)))
        try {
            tooLong.readLine(4)
            fail("expected frame too large")
        } catch (_: PhoneBridgeFrameTooLarge) {
        }

        var ticks = 0
        val slow = PhoneBridgeLineReader(
            object : InputStream() {
                override fun read(): Int = 'x'.code
                override fun read(b: ByteArray): Int = throw AssertionError("armTimeout should expire first")
            },
            clockNanos = { if (ticks++ == 0) 0L else 500_000_000L },
        )
        try {
            slow.readLine(100, timeoutMs = 100)
            fail("expected timeout")
        } catch (_: PhoneBridgeReadTimeout) {
        }
    }
}
