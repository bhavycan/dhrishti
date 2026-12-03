package com.dhrishti.app.ble

/** Forward sensor zone, as seen by the wearer. */
enum class Zone { LEFT, CENTER, RIGHT }

enum class GroundStatus {
    NORMAL, RAISED, DROP, PAUSED, INVALID, NOT_ENOUGH_SAMPLES,
    /** The downward beam is cut much shorter than any step: something low right in front. */
    OBSTACLE,
    UNKNOWN;

    companion object {
        fun fromCode(code: Int): GroundStatus = when (code) {
            0 -> NORMAL
            1 -> RAISED
            2 -> DROP
            3 -> PAUSED
            4 -> INVALID
            5 -> NOT_ENOUGH_SAMPLES
            6 -> OBSTACLE
            else -> UNKNOWN
        }
    }
}

enum class Posture {
    STANDING, FORWARD, BACKWARD, UNKNOWN;

    companion object {
        fun fromCode(code: Int): Posture = when (code) {
            0 -> STANDING
            1 -> FORWARD
            2 -> BACKWARD
            else -> UNKNOWN
        }
    }
}

/**
 * One 20-byte packet from the chest unit (DHRISHTI_PLAN.md §6.3, little-endian).
 * Must match firmware/dhrishti_esp32/packet.h.
 *
 * Distances are in mm; 0 means "no valid reading".
 */
data class SensorPacket(
    val seq: Int,
    val fwdValid: Boolean,
    val downValid: Boolean,
    val mpuValid: Boolean,
    val groundPaused: Boolean,
    val walking: Boolean,
    val groundStatus: GroundStatus,
    val leftMm: Int,
    val centerMm: Int,
    val rightMm: Int,
    val groundRawMm: Int,
    val groundAvgMm: Int,
    val posture: Posture,
    val fwdAgeMs: Int,
    val angleDeg: Float,
    val espMillis: Int,
) {
    /** Distance for a zone in mm, or null if there is no valid forward reading. */
    fun zoneMm(zone: Zone): Int? {
        if (!fwdValid) return null
        val mm = when (zone) {
            Zone.LEFT -> leftMm
            Zone.CENTER -> centerMm
            Zone.RIGHT -> rightMm
        }
        return if (mm > 0) mm else null
    }

    sealed interface ParseResult {
        data class Ok(val packet: SensorPacket) : ParseResult
        data class VersionMismatch(val version: Int) : ParseResult
        data class TooShort(val size: Int) : ParseResult
    }

    companion object {
        const val VERSION = 1
        const val SIZE = 20

        private const val FLAG_FWD_VALID = 1 shl 0
        private const val FLAG_DOWN_VALID = 1 shl 1
        private const val FLAG_MPU_VALID = 1 shl 2
        private const val FLAG_GROUND_PAUSED = 1 shl 3
        private const val FLAG_WALKING = 1 shl 4

        private fun ByteArray.u8(off: Int): Int = this[off].toInt() and 0xFF
        private fun ByteArray.u16(off: Int): Int = u8(off) or (u8(off + 1) shl 8)
        private fun ByteArray.i16(off: Int): Int = u16(off).toShort().toInt()

        fun parse(b: ByteArray): ParseResult {
            if (b.size < SIZE) return ParseResult.TooShort(b.size)
            val version = b.u8(0)
            if (version != VERSION) return ParseResult.VersionMismatch(version)

            val flags = b.u8(2)
            return ParseResult.Ok(
                SensorPacket(
                    seq = b.u8(1),
                    fwdValid = flags and FLAG_FWD_VALID != 0,
                    downValid = flags and FLAG_DOWN_VALID != 0,
                    mpuValid = flags and FLAG_MPU_VALID != 0,
                    groundPaused = flags and FLAG_GROUND_PAUSED != 0,
                    walking = flags and FLAG_WALKING != 0,
                    groundStatus = GroundStatus.fromCode(b.u8(3)),
                    leftMm = b.u16(4),
                    centerMm = b.u16(6),
                    rightMm = b.u16(8),
                    groundRawMm = b.u16(10),
                    groundAvgMm = b.u16(12),
                    posture = Posture.fromCode(b.u8(14)),
                    fwdAgeMs = b.u8(15) * 10,
                    angleDeg = b.i16(16) / 10f,
                    espMillis = b.u16(18),
                )
            )
        }
    }
}
