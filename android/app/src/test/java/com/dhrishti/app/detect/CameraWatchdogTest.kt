package com.dhrishti.app.detect

import com.dhrishti.app.detect.CameraWatchdog.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraWatchdogTest {

    @Test
    fun stallAfterFramesIsReportedOnce() {
        val w = CameraWatchdog(stallMs = 1_000, startupGraceMs = 3_000).apply { start(0) }
        w.onFrame(500)
        assertNull(w.update(1_500))
        assertEquals(Event.CAMERA_STOPPED, w.update(1_501))
        assertNull(w.update(5_000))
    }

    @Test
    fun recoveryIsReported() {
        val w = CameraWatchdog(stallMs = 1_000, startupGraceMs = 3_000).apply { start(0) }
        w.onFrame(100)
        w.update(2_000)
        w.onFrame(2_100)
        assertEquals(Event.CAMERA_RECOVERED, w.update(2_100))
        assertNull(w.update(2_200))
    }

    @Test
    fun startupGraceBeforeFirstFrame() {
        val w = CameraWatchdog(stallMs = 1_000, startupGraceMs = 3_000).apply { start(10_000) }
        assertNull(w.update(12_999))
        assertEquals(Event.CAMERA_STOPPED, w.update(13_001))
    }

    @Test
    fun defaultGraceCoversModelLoad() {
        // Measured on the S20 FE: GPU model init 2.3 s + camera open 0.3 s + first
        // inference 0.13 s -> first frame ~3.4 s after "Navigation started".
        val w = CameraWatchdog().apply { start(0) }
        assertNull(w.update(4_000))
        w.onFrame(4_000)
        assertNull(w.update(4_100))
        // A camera that never opens is still reported.
        val dead = CameraWatchdog().apply { start(0) }
        assertNull(dead.update(5_999))
        assertEquals(Event.CAMERA_STOPPED, dead.update(6_001))
    }

    @Test
    fun silentWhenStopped() {
        val w = CameraWatchdog()
        assertNull(w.update(100_000))
        w.start(0)
        w.stop()
        assertNull(w.update(100_000))
    }
}
