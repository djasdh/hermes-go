package io.github.djasdh.hermes_go.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesBridgeProtocolTest {
    @Test
    fun parsesResultErrorAndEvent() {
        val result = HermesBridgeProtocol.parse(
            """{"type":"result","id":"kotlin-1","result":{"connected":true}}""",
        ) as HermesBridgeFrame.Result
        assertEquals("kotlin-1", result.id)
        assertTrue((result.value as Map<*, *>)["connected"] == true)

        val failure = HermesBridgeProtocol.parse(
            """{"type":"error","id":"kotlin-2","error":{"code":"CONNECT_FAILED","message":"no gateway","data":{"state":"absent"}}}""",
        ) as HermesBridgeFrame.Failure
        assertEquals("kotlin-2", failure.id)
        assertEquals("CONNECT_FAILED", failure.code)
        assertEquals("no gateway", failure.message)
        assertEquals("absent", (failure.data as Map<*, *>)["state"])

        val event = HermesBridgeProtocol.parse(
            """{"type":"event","event":"connection.state","data":{"state":"connected","profileId":"default"}}""",
        ) as HermesBridgeFrame.Event
        assertEquals("connection.state", event.name)
        assertEquals("connected", (event.data as Map<*, *>)["state"])
        assertNull(event.id)
    }

    @Test
    fun ignoresMalformedFrames() {
        assertNull(HermesBridgeProtocol.parse("not json"))
        assertNull(HermesBridgeProtocol.parse("""{"type":"result"}"""))
        assertNull(HermesBridgeProtocol.parse("""{"type":"event"}"""))
    }

    @Test
    fun encodesCallWithAndWithoutParams() {
        val encoded = JSONObject(
            HermesBridgeProtocol.encodeCall(
                "kotlin-7",
                "desktop.request",
                JSONObject().put("method", "session.interrupt"),
            ),
        )
        assertEquals("call", encoded.getString("type"))
        assertEquals("kotlin-7", encoded.getString("id"))
        assertEquals("desktop.request", encoded.getString("method"))
        assertEquals("session.interrupt", encoded.getJSONObject("params").getString("method"))

        val bare = JSONObject(HermesBridgeProtocol.encodeCall("kotlin-8", "status", null))
        assertEquals(false, bare.has("params"))
    }
}
