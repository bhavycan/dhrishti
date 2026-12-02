package com.dhrishti.app.alert

import com.dhrishti.app.ble.CommandReply

/**
 * "Calibrate ground" (plan §6.4) as a small state machine driven by the navigation
 * loop: speak the instruction, send the command once the instruction has been
 * spoken (so the wearer is already standing still during the unit's 2 s average),
 * then wait for the unit's final reply or time out.
 *
 * Loop-thread only. Speaking the phrases is the caller's job.
 */
class CalibrationFlow {

    enum class Action { NONE, SEND_COMMAND, TIMED_OUT }

    enum class Outcome { OK, NOT_STILL, NO_GROUND, UNSTABLE, OUT_OF_RANGE, UNSUPPORTED }

    data class Result(val outcome: Outcome, val baselineMm: Int)

    private enum class Phase { IDLE, INSTRUCTING, WAITING_REPLY }

    private var phase = Phase.IDLE
    private var phaseStartMs = 0L

    val active: Boolean get() = phase != Phase.IDLE

    /** @return false if a calibration is already running. */
    fun begin(nowMs: Long): Boolean {
        if (active) return false
        phase = Phase.INSTRUCTING
        phaseStartMs = nowMs
        return true
    }

    fun tick(nowMs: Long, speaking: Boolean): Action {
        val elapsed = nowMs - phaseStartMs
        return when (phase) {
            Phase.IDLE -> Action.NONE
            Phase.INSTRUCTING ->
                if ((elapsed >= MIN_INSTRUCTION_MS && !speaking) || elapsed >= MAX_INSTRUCTION_MS) {
                    phase = Phase.WAITING_REPLY
                    phaseStartMs = nowMs
                    Action.SEND_COMMAND
                } else {
                    Action.NONE
                }
            Phase.WAITING_REPLY ->
                if (elapsed >= REPLY_TIMEOUT_MS) {
                    phase = Phase.IDLE
                    Action.TIMED_OUT
                } else {
                    Action.NONE
                }
        }
    }

    /** @return the result once the unit sends its final calibration reply, else null. */
    fun onReply(reply: CommandReply): Result? {
        if (phase != Phase.WAITING_REPLY) return null
        if (reply.command != CommandReply.Command.CALIBRATE_GROUND || !reply.isFinal) return null
        phase = Phase.IDLE
        val outcome = when (reply.status) {
            CommandReply.Status.OK -> Outcome.OK
            CommandReply.Status.FAIL_MOVING -> Outcome.NOT_STILL
            CommandReply.Status.FAIL_NO_GROUND -> Outcome.NO_GROUND
            CommandReply.Status.FAIL_UNSTABLE -> Outcome.UNSTABLE
            CommandReply.Status.FAIL_OUT_OF_RANGE -> Outcome.OUT_OF_RANGE
            CommandReply.Status.STARTED, // excluded by isFinal
            CommandReply.Status.UNKNOWN_COMMAND,
            CommandReply.Status.OTHER -> Outcome.UNSUPPORTED
        }
        return Result(outcome, reply.baselineMm)
    }

    fun cancel() {
        phase = Phase.IDLE
    }

    companion object {
        /** Speech is marked as speaking on request; this just guards the first tick. */
        const val MIN_INSTRUCTION_MS = 300L
        /** Send even if the speech engine never reports the end (TTS problem). */
        const val MAX_INSTRUCTION_MS = 6_000L
        /** The unit averages for 2 s; allow for BLE latency and a busy loop. */
        const val REPLY_TIMEOUT_MS = 4_000L
    }
}
