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
            HermesBridgeFrame.Event("bridge.ready", mapOf("protocolVersion" to 2)),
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
                    "epoch" to "a6f03483-481d-4dee-9a64-2220312132cf",
                ),
            ),
        )
        assertEquals(HermesRuntimePhase.RUNNING, connected.phase)
        assertEquals("connected", connected.connection)
        assertEquals(true, connected.canonical)
        assertEquals("default", connected.profileId)
        assertEquals("instance-1", connected.instanceId)
        assertEquals("a6f03483-481d-4dee-9a64-2220312132cf", connected.toMap()["epoch"])
        val dropped = connected.reduce(HermesBridgeFrame.Event("connection.state", mapOf("state" to "reconnecting")))
        assertEquals(null, dropped.toMap()["epoch"])
        assertFalse(connected.toMap()["bridgeReady"] != true)
    }

    @Test
    fun phoneCatalogIsScopedToTheConnectedEpoch() {
        fun notice(epoch: String, type: String) = HermesBridgeFrame.Event(
            "desktop.notice", mapOf("type" to type, "epoch" to epoch, "reason" to "plugin_unavailable"),
        )
        val connected = HermesRuntimeStatus(phase = HermesRuntimePhase.RUNNING, connection = "connected", epoch = "a")
        val missing = connected.reduce(notice("a", "phone.catalog.unavailable"))
        assertEquals("plugin_unavailable", missing.toMap()["phoneCatalog"])
        assertEquals("connected", missing.connection)
        val next = missing.reduce(HermesBridgeFrame.Event("connection.state", mapOf("state" to "connected", "epoch" to "b")))
        assertEquals(null, next.toMap()["phoneCatalog"])
        assertEquals(next, next.reduce(notice("a", "phone.catalog.unavailable")))
        assertEquals("registered", next.reduce(notice("b", "phone.catalog.registered")).phoneCatalog)
    }

    @Test
    fun unrelatedEventsAreIgnored() {
        val initial = HermesRuntimeStatus(phase = HermesRuntimePhase.RUNNING, connection = "connected")
        val next = initial.reduce(HermesBridgeFrame.Event("desktop.changed", mapOf("session_id" to "s")))
        assertEquals(initial, next)
    }
}
