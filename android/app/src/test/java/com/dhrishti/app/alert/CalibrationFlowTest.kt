package com.dhrishti.app.alert

import com.dhrishti.app.ble.CommandReply
import com.dhrishti.app.ble.CommandReply.Command
import com.dhrishti.app.ble.CommandReply.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationFlowTest {

    private fun reply(status: Status, baseline: Int = 1500, command: Command = Command.CALIBRATE_GROUND) =
        CommandReply(command, status, baseline)

    /** Begin at t=0, speech done at t=2000 -> command sent; returns the flow. */
    private fun sent(): CalibrationFlow {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertEquals(CalibrationFlow.Action.SEND_COMMAND, f.tick(2_000, speaking = false))
        return f
    }

    @Test
    fun waitsForTheInstructionToBeSpokenBeforeSending() {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertTrue(f.active)
        assertEquals(CalibrationFlow.Action.NONE, f.tick(1_000, speaking = true))
        assertEquals(CalibrationFlow.Action.SEND_COMMAND, f.tick(1_500, speaking = false))
        // Sent only once.
        assertEquals(CalibrationFlow.Action.NONE, f.tick(1_520, speaking = false))
    }

    @Test
    fun doesNotSendBeforeSpeechHasHadTimeToStart() {
        val f = CalibrationFlow()
        f.begin(0)
        assertEquals(CalibrationFlow.Action.NONE, f.tick(100, speaking = false))
    }

    @Test
    fun sendsAnywayIfSpeechNeverEnds() {
        val f = CalibrationFlow()
        f.begin(0)
        assertEquals(CalibrationFlow.Action.NONE, f.tick(5_000, speaking = true))
        assertEquals(CalibrationFlow.Action.SEND_COMMAND, f.tick(CalibrationFlow.MAX_INSTRUCTION_MS, speaking = true))
    }

    @Test
    fun secondBeginWhileActiveIsRejected() {
        val f = CalibrationFlow()
        assertTrue(f.begin(0))
        assertFalse(f.begin(10))
    }

    @Test
    fun startedReplyIsNotTheResult() {
        val f = sent()
        assertNull(f.onReply(reply(Status.STARTED)))
        assertTrue(f.active)
    }

    @Test
    fun okReplyFinishesWithTheNewBaseline() {
        val f = sent()
        f.onReply(reply(Status.STARTED))
        val r = f.onReply(reply(Status.OK, baseline = 1487))!!
        assertEquals(CalibrationFlow.Outcome.OK, r.outcome)
        assertEquals(1487, r.baselineMm)
        assertFalse(f.active)
    }

    @Test
    fun failuresMapToOutcomes() {
        val expected = mapOf(
            Status.FAIL_MOVING to CalibrationFlow.Outcome.NOT_STILL,
            Status.FAIL_NO_GROUND to CalibrationFlow.Outcome.NO_GROUND,
            Status.FAIL_UNSTABLE to CalibrationFlow.Outcome.UNSTABLE,
            Status.FAIL_OUT_OF_RANGE to CalibrationFlow.Outcome.OUT_OF_RANGE,
            Status.UNKNOWN_COMMAND to CalibrationFlow.Outcome.UNSUPPORTED,
        )
        for ((status, outcome) in expected) {
            val r = sent().onReply(reply(status))!!
            assertEquals(outcome, r.outcome)
        }
    }

    @Test
    fun noReplyTimesOut() {
        val f = sent() // sent at t=2000
        assertEquals(CalibrationFlow.Action.NONE, f.tick(2_000 + CalibrationFlow.REPLY_TIMEOUT_MS - 1, speaking = false))
        assertEquals(CalibrationFlow.Action.TIMED_OUT, f.tick(2_000 + CalibrationFlow.REPLY_TIMEOUT_MS, speaking = false))
        assertFalse(f.active)
    }

    @Test
    fun repliesAreIgnoredWhenNotWaiting() {
        val f = CalibrationFlow()
        assertNull(f.onReply(reply(Status.OK)))           // idle
        f.begin(0)
        assertNull(f.onReply(reply(Status.OK)))           // still instructing, command not sent yet
        assertTrue(f.active)
    }

    @Test
    fun baselineReportIsNotACalibrationResult() {
        val f = sent()
        assertNull(f.onReply(reply(Status.OK, command = Command.REPORT_BASELINE)))
        assertTrue(f.active)
    }

    @Test
    fun cancelEndsTheFlow() {
        val f = sent()
        f.cancel()
        assertFalse(f.active)
        assertNull(f.onReply(reply(Status.OK)))
        assertTrue(f.begin(10_000))
    }
}
