package com.dhrishti.app.alert

import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.Posture
import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import com.dhrishti.app.detect.Box
import com.dhrishti.app.detect.Detection
import com.dhrishti.app.fusion.FusedObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertSchedulerTest {

    // ------------------------------------------------------------------ helpers

    private fun packet(
        left: Int = 0, center: Int = 0, right: Int = 0,
        ground: GroundStatus = GroundStatus.NORMAL,
        paused: Boolean = false,
    ) = SensorPacket(
        seq = 0, fwdValid = true, downValid = true, mpuValid = true, groundPaused = paused, walking = false,
        groundStatus = ground, leftMm = left, centerMm = center, rightMm = right,
        groundRawMm = 1600, groundAvgMm = 1600, posture = Posture.STANDING, fwdAgeMs = 0, angleDeg = 0f, espMillis = 0,
    )

    private fun obj(label: String, dir: Zone, distance: Int? = null, zones: Set<Zone> = emptySet()) = FusedObject(
        detection = Detection(0, label, 0.9f, Box(0f, 0f, 1f, 1f)),
        direction = dir, sensorZones = zones, distanceMm = distance,
    )

    /** Drives the scheduler like the app: a packet every 50 ms, polling after each. */
    private class Harness {
        val s = AlertScheduler(EnglishPhrases)
        var now = 0L
        var speakingUntil = 0L
        val spoken = mutableListOf<Utterance>()

        val speaking get() = now < speakingUntil

        /** Feed [n] packets 50 ms apart; returns what was said meanwhile. */
        fun packets(p: SensorPacket, n: Int = 1, objects: List<FusedObject>? = null): List<String> {
            val said = mutableListOf<String>()
            repeat(n) {
                now += 50
                s.onPacket(p)
                if (objects != null) s.onObjects(objects, now)
                poll()?.let { said += it.text }
            }
            return said
        }

        fun poll(): Utterance? {
            val u = s.poll(now, speaking) ?: return null
            spoken += u
            speakingUntil = now + 1_000 // every utterance "takes" 1 s
            return u
        }

        fun advance(ms: Long) {
            now += ms
        }

        fun finishSpeech() {
            if (now < speakingUntil) now = speakingUntil
        }
    }

    // ------------------------------------------------------------------ phrasing

    @Test
    fun distancePhrasing() {
        val p = EnglishPhrases
        assertEquals("very close", p.distance(0))
        assertEquals("very close", p.distance(499))
        assertEquals("0.5 meters", p.distance(500))
        assertEquals("0.5 meters", p.distance(749))
        assertEquals("1 meter", p.distance(750))
        assertEquals("1 meter", p.distance(1249))
        assertEquals("1.5 meters", p.distance(1250))
        assertEquals("2 meters", p.distance(1900))
    }

    @Test
    fun objectPhrases() {
        val p = EnglishPhrases
        assertEquals("Person, center, 1.5 meters", p.objectAlert("person", Zone.CENTER, 1500))
        assertEquals("Car, right", p.objectAlert("car", Zone.RIGHT, null))
        assertEquals("Dining table, left, very close", p.objectAlert("dining table", Zone.LEFT, 300))
        assertEquals("Obstacle, left, 1 meter", p.objectAlert(null, Zone.LEFT, 1000))
    }

    // ------------------------------------------------------------------ obstacles

    @Test
    fun obstacleNeedsThreeConsecutivePackets() {
        val h = Harness()
        assertTrue(h.packets(packet(center = 1000), n = 2).isEmpty())
        assertEquals(listOf("Obstacle, center, 1 meter"), h.packets(packet(center = 1000)))
    }

    @Test
    fun obstacleDebounceResetsOnGap() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 2)
        h.packets(packet(center = 0))                           // gap
        assertTrue(h.packets(packet(center = 1000), n = 2).isEmpty())
        assertEquals(1, h.packets(packet(center = 1000)).size)
    }

    @Test
    fun obstacleBeyondThresholdIsSilent() {
        val h = Harness()
        assertTrue(h.packets(packet(center = 1600), n = 20).isEmpty())
    }

    @Test
    fun obstacleCooldownFourSecondsThenRepeat() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)
        // 3.9 s later, still there, same band: silent.
        assertTrue(h.packets(packet(center = 1000), n = 78).isEmpty())
        // At 4 s: repeated.
        assertEquals(listOf("Obstacle, center, 1 meter"), h.packets(packet(center = 1000), n = 2))
    }

    @Test
    fun obstacleCloserBandReannouncesImmediately() {
        val h = Harness()
        assertEquals(listOf("Obstacle, center, 1.5 meters"), h.packets(packet(center = 1400), n = 3))
        h.finishSpeech()
        // 1.4 m -> 0.9 m: band >1 m -> 0.5..1 m, inside the 4 s cooldown.
        assertEquals(listOf("Obstacle, center, 1 meter"), h.packets(packet(center = 900), n = 1))
        h.finishSpeech()
        assertEquals(listOf("Obstacle, center, very close"), h.packets(packet(center = 400), n = 1))
    }

    @Test
    fun fartherBandDoesNotReannounce() {
        val h = Harness()
        h.packets(packet(center = 400), n = 3)
        h.finishSpeech()
        assertTrue(h.packets(packet(center = 1300), n = 10).isEmpty())
    }

    @Test
    fun nearestObstacleWinsAndSideIsLowerPriority() {
        val h = Harness()
        // Right is nearer but center is P1, side is P2.
        assertEquals(listOf("Obstacle, center, 1.5 meters"), h.packets(packet(center = 1400, right = 600), n = 3))
        h.finishSpeech()
        assertEquals(listOf("Obstacle, right, 0.5 meters"), h.packets(packet(center = 1400, right = 600), n = 1))
    }

    @Test
    fun blockedAheadInsteadOfThreeAlerts() {
        val h = Harness()
        assertEquals(listOf("Blocked ahead"), h.packets(packet(left = 900, center = 800, right = 1000), n = 3))
        h.finishSpeech()
        // No follow-up "Obstacle, …" for the same zones right after.
        assertTrue(h.packets(packet(left = 900, center = 800, right = 1000), n = 20).isEmpty())
    }

    @Test
    fun notBlockedWhenOneZoneIsBeyondOneMeter() {
        val h = Harness()
        assertEquals(listOf("Obstacle, center, 1 meter"), h.packets(packet(left = 900, center = 800, right = 1100), n = 3))
    }

    // ------------------------------------------------------------------ low obstacle (downward sensor)

    @Test
    fun lowObstacleSeenOnlyByDownwardSensorIsAnObstacleNotAStep() {
        val h = Harness()
        // Forward sensor sees nothing; the downward beam is cut short by something low in front.
        assertEquals(listOf("Obstacle, center, very close"), h.packets(packet(ground = GroundStatus.OBSTACLE), n = 2))
        val u = h.spoken.single()
        assertEquals(Priority.P0, u.priority)
        assertTrue(u.flush)
        assertNull(u.hazard) // no step hazard tone
    }

    @Test
    fun lowObstacleIsDebouncedLikeOtherGroundHazards() {
        val h = Harness()
        assertTrue(h.packets(packet(ground = GroundStatus.OBSTACLE), n = 1).isEmpty())
    }

    @Test
    fun lowObstacleNotRepeatedWithinGroundCooldown() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.OBSTACLE), n = 2)
        h.finishSpeech()
        assertTrue(h.packets(packet(ground = GroundStatus.OBSTACLE), n = 20).isEmpty()) // 1 s later
    }

    @Test
    fun lowObstacleLeftToForwardSensorWhenItAlreadySeesSomethingClose() {
        val h = Harness()
        // The forward sensor sees it at 0.8 m: its own alert ("…1 meter") covers it.
        val said = h.packets(packet(center = 800, ground = GroundStatus.OBSTACLE), n = 6)
        assertEquals(listOf("Obstacle, center, 1 meter"), said)
    }

    @Test
    fun lowObstacleAlertCoversTheForwardCenterZone() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.OBSTACLE), n = 2)
        h.finishSpeech()
        // Right after, the forward sensor picks it up farther than "very close": not said again.
        assertTrue(h.packets(packet(center = 1200), n = 10).isEmpty())
    }

    @Test
    fun staleSensorResetsDebounceAndSuppresses() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 2)
        h.s.onSensorStale()
        assertTrue(h.packets(packet(center = 1000), n = 2).isEmpty())
    }

    @Test
    fun obstaclesStillAnnouncedWhileBending() {
        val h = Harness()
        assertEquals(1, h.packets(packet(center = 1000, ground = GroundStatus.PAUSED, paused = true), n = 3).size)
    }

    // ------------------------------------------------------------------ ground hazards (P0)

    @Test
    fun dropNeedsTwoPacketsAndInterruptsSpeech() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)            // "Obstacle, center…" now speaking
        assertTrue(h.speaking)
        assertTrue(h.packets(packet(center = 1000, ground = GroundStatus.DROP)).isEmpty())
        val u = h.packets(packet(center = 1000, ground = GroundStatus.DROP))
        assertEquals(listOf("Step down ahead"), u)
        val last = h.spoken.last()
        assertEquals(Priority.P0, last.priority)
        assertTrue(last.flush)
        assertEquals(GroundStatus.DROP, last.hazard)
    }

    @Test
    fun raisedSurface() {
        val h = Harness()
        assertEquals(listOf("Step up ahead"), h.packets(packet(ground = GroundStatus.RAISED), n = 2))
    }

    @Test
    fun groundHazardSaidOnceWhileItPersists() {
        val h = Harness()
        assertEquals(listOf("Step down ahead"), h.packets(packet(ground = GroundStatus.DROP), n = 2))
        // Standing at the edge for ~9.9 s more: silent (it was every 3 s before).
        assertTrue(h.packets(packet(ground = GroundStatus.DROP), n = 196).isEmpty())
    }

    @Test
    fun persistingGroundHazardRepeatsAfterTenSeconds() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.DROP), n = 2)                          // said at 0.1 s
        assertTrue(h.packets(packet(ground = GroundStatus.DROP), n = 199).isEmpty())  // to 10.05 s
        assertEquals(listOf("Step down ahead"), h.packets(packet(ground = GroundStatus.DROP), n = 1)) // 10.1 s
    }

    @Test
    fun groundHazardRearmsAfterOneSecondClear() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.RAISED), n = 2)
        h.packets(packet(ground = GroundStatus.NORMAL), n = 20) // 1 s of normal floor
        assertEquals(listOf("Step up ahead"), h.packets(packet(ground = GroundStatus.RAISED), n = 2))
    }

    @Test
    fun briefGapDoesNotRearmGroundHazard() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.RAISED), n = 2)
        h.packets(packet(ground = GroundStatus.NORMAL), n = 10) // only 0.5 s: sway, not a new step
        assertTrue(h.packets(packet(ground = GroundStatus.RAISED), n = 20).isEmpty())
    }

    @Test
    fun lowObstacleAlsoSaidOnce() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.OBSTACLE), n = 2)
        h.finishSpeech()
        assertTrue(h.packets(packet(ground = GroundStatus.OBSTACLE), n = 150).isEmpty()) // ~7.5 s more
    }

    @Test
    fun groundIgnoredWhenNotClassified() {
        val h = Harness()
        for (g in listOf(GroundStatus.PAUSED, GroundStatus.INVALID, GroundStatus.NOT_ENOUGH_SAMPLES, GroundStatus.NORMAL)) {
            assertTrue(h.packets(packet(ground = g), n = 10).isEmpty())
        }
    }

    @Test
    fun dropDebounceBrokenByOtherStatus() {
        val h = Harness()
        h.packets(packet(ground = GroundStatus.DROP))
        h.packets(packet(ground = GroundStatus.RAISED))
        assertTrue(h.packets(packet(ground = GroundStatus.DROP)).isEmpty())
    }

    // ------------------------------------------------------------------ objects

    @Test
    fun centerObjectAnnouncedWithDistance() {
        val h = Harness()
        val o = listOf(obj("person", Zone.CENTER, 1500, setOf(Zone.CENTER)))
        assertEquals(listOf("Person, center, 1.5 meters"), h.packets(packet(), objects = o))
    }

    @Test
    fun objectCooldownAndCloserException() {
        val h = Harness()
        h.packets(packet(), objects = listOf(obj("person", Zone.CENTER, 2500, setOf(Zone.CENTER))))
        h.finishSpeech()
        // Same object, same band (>2 m): quiet for 4 s.
        assertTrue(h.packets(packet(), n = 40, objects = listOf(obj("person", Zone.CENTER, 2400, setOf(Zone.CENTER)))).isEmpty())
        // 2 m -> 1 m band: immediately.
        assertEquals(
            listOf("Person, center, 1 meter"),
            h.packets(packet(), objects = listOf(obj("person", Zone.CENTER, 1000, setOf(Zone.CENTER)))),
        )
    }

    @Test
    fun namedBeatsUnnamedForTheSameZone() {
        val h = Harness()
        val chair = listOf(obj("chair", Zone.CENTER, 1000, setOf(Zone.CENTER)))
        val said = h.packets(packet(center = 1000), n = 3, objects = chair)
        assertEquals(listOf("Chair, center, 1 meter"), said)
        h.finishSpeech()
        // Neither "Obstacle, center" now, nor right after the chair leaves the camera view.
        assertTrue(h.packets(packet(center = 1000), n = 10, objects = chair).isEmpty())
        assertTrue(h.packets(packet(center = 1000), n = 10, objects = emptyList()).isEmpty())
    }

    @Test
    fun obstacleInOtherZoneStillAnnouncedWithObject() {
        val h = Harness()
        val chair = listOf(obj("chair", Zone.LEFT, 700, setOf(Zone.LEFT)))
        val said = mutableListOf<String>()
        said += h.packets(packet(left = 700, center = 1200), n = 3, objects = chair)
        h.finishSpeech()
        said += h.packets(packet(left = 700, center = 1200), n = 1, objects = chair)
        // The (already stable) chair is said on the first packet; the center obstacle once
        // its 3-packet debounce is done. Never "Obstacle, left" for the chair's zone.
        assertEquals(listOf("Chair, left, 0.5 meters", "Obstacle, center, 1 meter"), said)
    }

    // ------------------------------------------------------------------ stairs up (forward profile)

    @Test
    fun stairsUpSaidOnceWhileTheyLast() {
        val h = Harness()
        h.s.stairsUpAhead = true
        assertEquals(listOf("Stairs up ahead"), h.packets(packet(), n = 1))
        h.finishSpeech()
        assertTrue(h.packets(packet(), n = 100).isEmpty()) // 5 s: not again
    }

    @Test
    fun stairsUpRepeatsAfterTenSeconds() {
        val h = Harness()
        h.s.stairsUpAhead = true
        h.packets(packet())
        h.finishSpeech()
        val said = h.packets(packet(), n = 200) // 10 s
        assertEquals(listOf("Stairs up ahead"), said)
    }

    @Test
    fun stairsUpRearmsAfterOneSecondGone() {
        val h = Harness()
        h.s.stairsUpAhead = true
        h.packets(packet())
        h.finishSpeech()
        h.s.stairsUpAhead = false
        h.packets(packet(), n = 22) // 1.1 s gone
        h.s.stairsUpAhead = true
        assertEquals(listOf("Stairs up ahead"), h.packets(packet()))
    }

    @Test
    fun stairsUpNotSaidWhenNotDetected() {
        val h = Harness()
        assertTrue(h.packets(packet(), n = 20).isEmpty())
    }

    @Test
    fun stairsUpInsteadOfCenterObstacle() {
        val h = Harness()
        h.s.stairsUpAhead = true
        val said = h.packets(packet(center = 1200), n = 3).toMutableList()
        h.finishSpeech()
        said += h.packets(packet(center = 1200), n = 20)
        assertEquals(listOf("Stairs up ahead"), said)
    }

    @Test
    fun staleSensorClearsStairsUp() {
        val h = Harness()
        h.s.stairsUpAhead = true
        h.s.onSensorStale()
        assertNull(h.poll())
    }

    // ------------------------------------------------------------------ object names switch

    @Test
    fun objectNamesOffSaysNothingForCameraObjects() {
        val h = Harness()
        h.s.objectNamesEnabled = false
        val person = listOf(obj("person", Zone.CENTER, 1500, setOf(Zone.CENTER)))
        assertTrue(h.packets(packet(), n = 10, objects = person).isEmpty())
    }

    @Test
    fun objectNamesOffLeavesTheSensorAlertForThatZone() {
        val h = Harness()
        h.s.objectNamesEnabled = false
        val chair = listOf(obj("chair", Zone.CENTER, 1000, setOf(Zone.CENTER)))
        // Not "Chair…", and the chair no longer hides the forward sensor's own alert.
        assertEquals(listOf("Obstacle, center, 1 meter"), h.packets(packet(center = 1000), n = 3, objects = chair))
    }

    @Test
    fun turningObjectNamesOnAnnouncesWhatIsInViewNow() {
        val h = Harness()
        h.s.objectNamesEnabled = false
        val person = listOf(obj("person", Zone.CENTER, 1500, setOf(Zone.CENTER)))
        assertTrue(h.packets(packet(), n = 5, objects = person).isEmpty())
        h.s.objectNamesEnabled = true
        assertEquals(listOf("Person, center, 1.5 meters"), h.packets(packet(), objects = person))
    }

    @Test
    fun farSideObjectIsNotAnnouncedButPersonIs() {
        val h = Harness()
        assertTrue(h.packets(packet(), n = 5, objects = listOf(obj("chair", Zone.LEFT, 3000, setOf(Zone.LEFT)))).isEmpty())
        assertEquals(listOf("Person, left"), h.packets(packet(), objects = listOf(obj("person", Zone.LEFT, null))))
    }

    @Test
    fun objectPriorityThenNearest() {
        val h = Harness()
        val objs = listOf(
            obj("person", Zone.LEFT, 800, setOf(Zone.LEFT)),
            obj("chair", Zone.CENTER, 1800, setOf(Zone.CENTER)),
            obj("dog", Zone.CENTER, 1200, setOf(Zone.CENTER)),
        )
        assertEquals(listOf("Dog, center, 1 meter"), h.packets(packet(), objects = objs))
    }

    // ------------------------------------------------------------------ queueing / staleness

    @Test
    fun nothingNonUrgentWhileSpeakingAndOnlyOneFollows() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)
        assertTrue(h.speaking)
        val objs = listOf(obj("person", Zone.RIGHT, null), obj("car", Zone.LEFT, null))
        assertTrue(h.packets(packet(center = 1000), n = 5, objects = objs).isEmpty())
        h.finishSpeech()
        assertEquals(1, h.packets(packet(center = 1000), objects = objs).size)
        assertTrue(h.speaking)
    }

    @Test
    fun alertThatWentAwayWhileSpeakingIsDropped() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)
        h.packets(packet(center = 1000), n = 2, objects = listOf(obj("person", Zone.RIGHT, null)))
        // The person leaves before the current utterance ends.
        h.packets(packet(center = 1000), n = 2, objects = emptyList())
        h.finishSpeech()
        assertNull(h.poll())
    }

    @Test
    fun staleCameraObjectsAreIgnored() {
        val h = Harness()
        h.s.onObjects(listOf(obj("person", Zone.CENTER, null)), h.now)
        h.advance(AlertScheduler.OBJECT_MAX_AGE_MS + 1)
        assertNull(h.poll())
    }

    @Test
    fun resetClearsCooldowns() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)
        h.finishSpeech()
        h.s.reset()
        assertEquals(1, h.packets(packet(center = 1000), n = 3).size)
    }

    @Test
    fun nonUrgentIsNotFlushed() {
        val h = Harness()
        h.packets(packet(center = 1000), n = 3)
        assertFalse(h.spoken.single().flush)
        assertNull(h.spoken.single().hazard)
    }
}
