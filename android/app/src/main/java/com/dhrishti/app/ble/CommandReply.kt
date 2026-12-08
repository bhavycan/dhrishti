package com.dhrishti.app.ble

/**
 * A reply notified by the chest unit on the command characteristic (plan §6.4).
 * Format, from firmware/dhrishti_esp32/packet.h:
 *   [command, status, baselineMm lo, baselineMm hi]
 * [baselineMm] is always the unit's current ground baseline (after the command).
 */
data class CommandReply(
    val command: Command,
    val status: Status,
    val baselineMm: Int,
) {
    enum class Command(val code: Byte) {
        CALIBRATE_GROUND(0x01),
        REPORT_BASELINE(0x02),
        /** Second calibration step: lean slightly forward; teaches the unit its tilt model. */
        CALIBRATE_LEAN(0x03),
        OTHER(0x00),
    }

    enum class Status(val code: Int) {
        STARTED(0),
        OK(1),
        FAIL_MOVING(2),
        FAIL_NO_GROUND(3),
        FAIL_UNSTABLE(4),
        FAIL_OUT_OF_RANGE(5),
        UNKNOWN_COMMAND(6),
        /** Lean step: not leaning forward the right amount (about 5-20 degrees). */
        FAIL_LEAN(7),
        /** Stand step saved by the unit's sensor-only fallback (MPU not usable): baseline only, no lean step. */
        OK_FALLBACK(8),
        OTHER(-1),
    }

    /** Calibration sends STARTED first, then exactly one final status. */
    val isFinal: Boolean get() = status != Status.STARTED

    companion object {
        const val SIZE = 4

        fun parse(bytes: ByteArray): CommandReply? {
            if (bytes.size < SIZE) return null
            val command = Command.entries.firstOrNull { it != Command.OTHER && it.code == bytes[0] } ?: Command.OTHER
            val statusCode = bytes[1].toInt() and 0xFF
            val status = Status.entries.firstOrNull { it.code == statusCode } ?: Status.OTHER
            val baseline = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
            return CommandReply(command, status, baseline)
        }
    }
}
