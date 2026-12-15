package io.github.djasdh.hermes_go.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesRuntimeStatusTest {
    @Test
    fun bridgeReadyMovesToStartingThenConnectedMovesToRunning() {
        val initial = HermesRuntimeStatus(phase = HermesRuntimePhase.STARTING)
        val ready = initial.reduce(
            HermesBridgeFrame.Event("bridge.ready", mapOf("protocolVersion" to 1)),
        )
        assertTrue(ready.bridgeReady)
        assertEquals(HermesRuntimePhase.STARTING, ready.phase)

        val connected = ready.reduce(
            HermesBridgeFrame.Event(
                "connection.state",
                mapOf(
                    "state" to "connected",
                    "canonical" to true,
                    "profileId" to "default",
                    "instanceId" to "instance-1",
                ),
            ),
        )
        assertEquals(HermesRuntimePhase.RUNNING, connected.phase)
        assertEquals("connected", connected.connection)
        assertEquals(true, connected.canonical)
        assertEquals("default", connected.profileId)
        assertEquals("instance-1", connected.instanceId)
        assertFalse(connected.toMap()["bridgeReady"] != true)
    }

    @Test
    fun unrelatedEventsAreIgnored() {
        val initial = HermesRuntimeStatus(phase = HermesRuntimePhase.RUNNING, connection = "connected")
        val next = initial.reduce(HermesBridgeFrame.Event("gateway.event", mapOf("type" to "message.delta")))
        assertEquals(initial, next)
    }
}
