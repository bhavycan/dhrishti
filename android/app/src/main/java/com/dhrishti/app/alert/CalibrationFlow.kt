package com.dhrishti.app.alert

import com.dhrishti.app.ble.CommandReply
import com.dhrishti.app.ble.CommandReply.Command
import com.dhrishti.app.ble.CommandReply.Status

/**
 * "Calibrate ground" (plan §6.4, extended with tilt compensation) as a state machine
 * driven by the navigation loop. Two steps:
 *
 * 1. **Stand** straight and still: the unit averages the floor distance (the baseline).
 * 2. **Lean** slightly forward and hold: from the two (distance, lean) pairs the unit
 *    learns the sensor's mount angle and height, so leaning while walking no longer
 *    looks like a step.
 *
 * Each command is sent only after its spoken instruction has finished (for the lean,
 * after a short settle time to actually lean), so the wearer is in position during
 * the unit's 2 s average. Loop-thread only; speaking is the caller's job.
 */
class CalibrationFlow {

    enum class Action { NONE, SEND_STAND, SEND_LEAN, TIMED_OUT }

    enum class Outcome {
        /** Both steps done: tilt-compensated ground detection. */
        OK,
        /** Firmware without the lean step: baseline only (old behaviour). */
        OK_STANDING_ONLY,
        /**
         * The regular (MPU) stand step wasn't possible, so the unit's sensor-only fallback
         * saved the baseline; no lean step, no tilt compensation.
         */
        OK_FALLBACK,
        NOT_STILL, NO_GROUND, UNSTABLE, OUT_OF_RANGE, UNSUPPORTED,
        /** Stand step saved, lean step failed. */
        LEAN_FAILED,
    }

    data class Result(val outcome: Outcome, val baselineMm: Int)

    sealed interface Step {
        /** The stand step succeeded: speak the lean instruction now. */
        data object LeanInstruction : Step
        data class Done(val result: Result) : Step
    }

    private enum class Phase { IDLE, INSTRUCT_STAND, WAIT_STAND, INSTRUCT_LEAN, WAIT_LEAN }

    private var phase = Phase.IDLE
    private var phaseStartMs = 0L
    /** Lean step: since when speech has been quiet (null while speaking). */
    private var quietSinceMs: Long? = null

    val active: Boolean get() = phase != Phase.IDLE

    /** @return false if a calibration is already running. */
    fun begin(nowMs: Long): Boolean {
        if (active) return false
        enter(Phase.INSTRUCT_STAND, nowMs)
        return true
    }

    fun tick(nowMs: Long, speaking: Boolean): Action {
        val elapsed = nowMs - phaseStartMs
        return when (phase) {
            Phase.IDLE -> Action.NONE
            Phase.INSTRUCT_STAND ->
                if ((elapsed >= MIN_INSTRUCTION_MS && !speaking) || elapsed >= MAX_INSTRUCTION_MS) {
                    enter(Phase.WAIT_STAND, nowMs)
                    Action.SEND_STAND
                } else {
                    Action.NONE
                }
            Phase.INSTRUCT_LEAN -> {
                quietSinceMs = if (speaking) null else quietSinceMs ?: nowMs
                val quiet = quietSinceMs
                val settled = elapsed >= MIN_INSTRUCTION_MS && quiet != null && nowMs - quiet >= LEAN_SETTLE_MS
                if (settled || elapsed >= MAX_INSTRUCTION_MS + LEAN_SETTLE_MS) {
                    enter(Phase.WAIT_LEAN, nowMs)
                    Action.SEND_LEAN
                } else {
                    Action.NONE
                }
            }
            Phase.WAIT_STAND, Phase.WAIT_LEAN ->
                if (elapsed >= REPLY_TIMEOUT_MS) {
                    phase = Phase.IDLE
                    Action.TIMED_OUT
                } else {
                    Action.NONE
                }
        }
    }

    /** @return what to do next once a final reply for the current step arrives, else null. */
    fun onReply(reply: CommandReply, nowMs: Long): Step? {
        if (!reply.isFinal) return null
        return when {
            phase == Phase.WAIT_STAND && reply.command == Command.CALIBRATE_GROUND ->
                when (reply.status) {
                    Status.OK -> {
                        enter(Phase.INSTRUCT_LEAN, nowMs)
                        Step.LeanInstruction
                    }
                    // The unit couldn't use its MPU: the lean step would need it, skip it.
                    Status.OK_FALLBACK -> finish(Outcome.OK_FALLBACK, reply.baselineMm)
                    else -> finish(standFailure(reply.status), reply.baselineMm)
                }
            phase == Phase.WAIT_LEAN && reply.command == Command.CALIBRATE_LEAN ->
                finish(
                    when (reply.status) {
                        Status.OK -> Outcome.OK
                        Status.UNKNOWN_COMMAND -> Outcome.OK_STANDING_ONLY
                        else -> Outcome.LEAN_FAILED
                    },
                    reply.baselineMm,
                )
            else -> null
        }
    }

    fun cancel() {
        phase = Phase.IDLE
    }

    private fun enter(p: Phase, nowMs: Long) {
        phase = p
        phaseStartMs = nowMs
        quietSinceMs = null
    }

    private fun finish(outcome: Outcome, baselineMm: Int): Step {
        phase = Phase.IDLE
        return Step.Done(Result(outcome, baselineMm))
    }

    private fun standFailure(status: Status): Outcome = when (status) {
        Status.FAIL_MOVING -> Outcome.NOT_STILL
        Status.FAIL_NO_GROUND -> Outcome.NO_GROUND
        Status.FAIL_UNSTABLE -> Outcome.UNSTABLE
        Status.FAIL_OUT_OF_RANGE -> Outcome.OUT_OF_RANGE
        else -> Outcome.UNSUPPORTED
    }

    companion object {
        /** Speech is marked as speaking on request; this just guards the first tick. */
        const val MIN_INSTRUCTION_MS = 300L
        /** Send even if the speech engine never reports the end (TTS problem). */
        const val MAX_INSTRUCTION_MS = 6_000L
        /** After the lean instruction ends, time to actually lean and hold before measuring. */
        const val LEAN_SETTLE_MS = 800L
        /** The unit averages for 2 s; allow for BLE latency and a busy loop. */
        const val REPLY_TIMEOUT_MS = 4_000L
    }
}
