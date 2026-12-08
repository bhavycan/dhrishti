package com.dhrishti.app.alert

import com.dhrishti.app.alert.CalibrationFlow.Action
import com.dhrishti.app.alert.CalibrationFlow.Outcome
import com.dhrishti.app.alert.CalibrationFlow.Step
import com.dhrishti.app.ble.CommandReply
import com.dhrishti.app.ble.CommandReply.Command
import com.dhrishti.app.ble.CommandReply.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationFlowTest {

    private fun stand(status: Status, baseline: Int = 1500) = CommandReply(Command.CALIBRATE_GROUND, status, baseline)
    private fun lean(status: Status, baseline: Int = 1500) = CommandReply(Command.CALIBRATE_LEAN, status, baseline)

    /** Begin at t=0; stand instruction spoken by t=2000 -> stand command sent. */
    private fun standSent(): CalibrationFlow {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertEquals(Action.SEND_STAND, f.tick(2_000, speaking = false))
        return f
    }

    /** ...stand OK at t=4000 -> lean instruction; spoken until 6000, held still -> lean command at 6800. */
    private fun leanSent(): CalibrationFlow {
        val f = standSent()
        assertNull(f.onReply(stand(Status.STARTED), 2_050))
        assertEquals(Step.LeanInstruction, f.onReply(stand(Status.OK), 4_000))
        assertEquals(Action.NONE, f.tick(5_000, speaking = true))
        assertEquals(Action.NONE, f.tick(6_000, speaking = false)) // speech just ended: give time to lean
        assertEquals(Action.SEND_LEAN, f.tick(6_000 + CalibrationFlow.LEAN_SETTLE_MS, speaking = false))
        return f
    }

    // ------------------------------------------------------------------ stand step

    @Test
    fun waitsForTheStandInstructionToBeSpoken() {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertTrue(f.active)
        assertEquals(Action.NONE, f.tick(1_000, speaking = true))
        assertEquals(Action.SEND_STAND, f.tick(1_500, speaking = false))
        assertEquals(Action.NONE, f.tick(1_520, speaking = false)) // only once
    }

    @Test
    fun doesNotSendBeforeSpeechHasHadTimeToStart() {
        val f = CalibrationFlow()
        f.begin(0)
        assertEquals(Action.NONE, f.tick(100, speaking = false))
    }

    @Test
    fun sendsAnywayIfSpeechNeverEnds() {
        val f = CalibrationFlow()
        f.begin(0)
        assertEquals(Action.SEND_STAND, f.tick(CalibrationFlow.MAX_INSTRUCTION_MS, speaking = true))
    }

    @Test
    fun secondBeginWhileActiveIsRejected() {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertFalse(f.begin(10))
    }

    @Test
    fun standFailuresEndTheFlow() {
        val expected = mapOf(
            Status.FAIL_MOVING to Outcome.NOT_STILL,
            Status.FAIL_NO_GROUND to Outcome.NO_GROUND,
            Status.FAIL_UNSTABLE to Outcome.UNSTABLE,
            Status.FAIL_OUT_OF_RANGE to Outcome.OUT_OF_RANGE,
            Status.UNKNOWN_COMMAND to Outcome.UNSUPPORTED,
        )
        for ((status, outcome) in expected) {
            val f = standSent()
            assertEquals(Step.Done(CalibrationFlow.Result(outcome, 1500)), f.onReply(stand(status), 3_000))
            assertFalse(f.active)
        }
    }

    @Test
    fun fallbackStandStepSkipsTheLeanStep() {
        val f = standSent()
        assertEquals(
            Step.Done(CalibrationFlow.Result(Outcome.OK_FALLBACK, 1520)),
            f.onReply(stand(Status.OK_FALLBACK, 1520), 4_000),
        )
        assertFalse(f.active)
        assertEquals(Action.NONE, f.tick(8_000, speaking = false)) // no lean command
    }

    @Test
    fun noStandReplyTimesOut() {
        val f = standSent() // sent at 2000
        assertEquals(Action.NONE, f.tick(2_000 + CalibrationFlow.REPLY_TIMEOUT_MS - 1, speaking = false))
        assertEquals(Action.TIMED_OUT, f.tick(2_000 + CalibrationFlow.REPLY_TIMEOUT_MS, speaking = false))
        assertFalse(f.active)
    }

    // ------------------------------------------------------------------ lean step

    @Test
    fun leanCommandWaitsUntilTheWearerHadTimeToLean() {
        val f = standSent()
        f.onReply(stand(Status.OK), 4_000)
        assertEquals(Action.NONE, f.tick(4_100, speaking = false)) // instruction not yet started
        assertEquals(Action.NONE, f.tick(5_000, speaking = true))
        assertEquals(Action.NONE, f.tick(5_500, speaking = false))
        // Speech starts again (e.g. repeated) -> the settle time restarts.
        assertEquals(Action.NONE, f.tick(5_600, speaking = true))
        assertEquals(Action.NONE, f.tick(5_700 + CalibrationFlow.LEAN_SETTLE_MS - 1, speaking = false))
        assertEquals(Action.SEND_LEAN, f.tick(6_600 + CalibrationFlow.LEAN_SETTLE_MS, speaking = false))
    }

    @Test
    fun leanOkFinishesWithTheBaseline() {
        val f = leanSent()
        assertNull(f.onReply(lean(Status.STARTED), 6_900))
        assertEquals(Step.Done(CalibrationFlow.Result(Outcome.OK, 1487)), f.onReply(lean(Status.OK, 1487), 8_900))
        assertFalse(f.active)
    }

    @Test
    fun leanFailureKeepsTheStandingCalibration() {
        for (status in listOf(Status.FAIL_LEAN, Status.FAIL_MOVING, Status.FAIL_UNSTABLE, Status.FAIL_OUT_OF_RANGE, Status.FAIL_NO_GROUND)) {
            val f = leanSent()
            assertEquals(Step.Done(CalibrationFlow.Result(Outcome.LEAN_FAILED, 1500)), f.onReply(lean(status), 8_900))
        }
    }

    @Test
    fun olderFirmwareWithoutLeanStepIsCalibratedStandingOnly() {
        val f = leanSent()
        assertEquals(
            Step.Done(CalibrationFlow.Result(Outcome.OK_STANDING_ONLY, 1500)),
            f.onReply(lean(Status.UNKNOWN_COMMAND), 7_000),
        )
    }

    @Test
    fun noLeanReplyTimesOut() {
        val f = leanSent() // lean sent at 6800
        assertEquals(Action.TIMED_OUT, f.tick(6_800 + CalibrationFlow.REPLY_TIMEOUT_MS, speaking = false))
        assertFalse(f.active)
    }

    // ------------------------------------------------------------------ stray replies

    @Test
    fun repliesForTheOtherStepOrWhenIdleAreIgnored() {
        val f = CalibrationFlow()
        assertNull(f.onReply(stand(Status.OK), 0))                // idle
        f.begin(0)
        assertNull(f.onReply(stand(Status.OK), 10))               // stand not sent yet
        f.tick(2_000, speaking = false)
        assertNull(f.onReply(lean(Status.OK), 2_100))             // waiting for stand, not lean
        assertNull(f.onReply(CommandReply(Command.REPORT_BASELINE, Status.OK, 1600), 2_200))
        assertTrue(f.active)
    }

    @Test
    fun cancelEndsTheFlow() {
        val f = leanSent()
        f.cancel()
        assertFalse(f.active)
        assertNull(f.onReply(lean(Status.OK), 9_000))
        assertTrue(f.begin(10_000))
    }
}
