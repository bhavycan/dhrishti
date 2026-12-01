package com.dhrishti.app.ble

import com.dhrishti.app.ble.LinkAnnouncer.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkAnnouncerTest {

    private val grace = 4_000L

    @Test
    fun connectAnnouncedOnceThenQuiet() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace).apply { start(0) }
        assertNull(a.update(stale = true, nowMs = 100))
        assertEquals(Event.SENSOR_CONNECTED, a.update(stale = false, nowMs = 1_000))
        assertNull(a.update(stale = false, nowMs = 1_050))
        assertNull(a.update(stale = false, nowMs = 9_000))
    }

    @Test
    fun disconnectAnnouncedOnceThenRecovery() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace).apply { start(0) }
        a.update(stale = false, nowMs = 500)
        assertEquals(Event.SENSOR_DISCONNECTED, a.update(stale = true, nowMs = 2_000))
        assertNull(a.update(stale = true, nowMs = 2_100))
        assertNull(a.update(stale = true, nowMs = 20_000))
        assertEquals(Event.SENSOR_CONNECTED, a.update(stale = false, nowMs = 21_000))
    }

    @Test
    fun notConnectedAnnouncedOnceAfterGrace() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace).apply { start(1_000) }
        assertNull(a.update(stale = true, nowMs = 1_000 + grace - 1))
        assertEquals(Event.SENSOR_NOT_CONNECTED, a.update(stale = true, nowMs = 1_000 + grace))
        assertNull(a.update(stale = true, nowMs = 1_000 + grace + 10_000))
    }

    @Test
    fun noNotConnectedIfItConnectsWithinGrace() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace).apply { start(0) }
        assertEquals(Event.SENSOR_CONNECTED, a.update(stale = false, nowMs = 1_000))
        assertEquals(Event.SENSOR_DISCONNECTED, a.update(stale = true, nowMs = 2_000))
        // Already said "disconnected"; don't also say "not connected" later.
        assertNull(a.update(stale = true, nowMs = 2_000 + grace * 3))
    }

    @Test
    fun restartResetsEverything() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace).apply { start(0) }
        a.update(stale = true, nowMs = grace)            // "not connected" spent
        a.start(100_000)
        assertNull(a.update(stale = true, nowMs = 100_000 + grace - 1))
        assertEquals(Event.SENSOR_NOT_CONNECTED, a.update(stale = true, nowMs = 100_000 + grace))
    }

    @Test
    fun silentWhenNotStarted() {
        val a = LinkAnnouncer(notConnectedGraceMs = grace)
        assertNull(a.update(stale = false, nowMs = 1_000))
        assertNull(a.update(stale = true, nowMs = 100_000))
    }
}
