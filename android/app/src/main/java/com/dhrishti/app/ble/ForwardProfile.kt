package com.dhrishti.app.ble

/**
 * The vertical profile straight ahead, sent after each forward frame (~15 Hz) on its
 * own characteristic. Must match `packForwardProfile` in firmware/dhrishti_esp32/packet.h.
 *
 * @param leanValid the MPU6050 is working, so [leanDeg] can be used.
 * @param leanDeg signed forward(+)/backward(-) lean from standing, degrees.
 * @param rowsMm 8 distances in mm, row 0 = top of the sensor's view; 0 = no valid zone.
 *   Each is the nearest valid zone of the two center columns, all rows.
 */
data class ForwardProfile(
    val leanValid: Boolean,
    val leanDeg: Float,
    val rowsMm: IntArray,
) {
    override fun equals(other: Any?): Boolean =
        other is ForwardProfile && leanValid == other.leanValid && leanDeg == other.leanDeg &&
            rowsMm.contentEquals(other.rowsMm)

    override fun hashCode(): Int = (leanValid.hashCode() * 31 + leanDeg.hashCode()) * 31 + rowsMm.contentHashCode()

    companion object {
        const val VERSION = 1
        const val SIZE = 20
        const val ROWS = 8
        private const val FLAG_LEAN_VALID = 1

        /** null if too short or an unknown version. */
        fun parse(b: ByteArray): ForwardProfile? {
            if (b.size < SIZE || (b[0].toInt() and 0xFF) != VERSION) return null
            fun u16(off: Int) = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
            return ForwardProfile(
                leanValid = (b[1].toInt() and FLAG_LEAN_VALID) != 0,
                leanDeg = u16(2).toShort() / 10f,
                rowsMm = IntArray(ROWS) { u16(4 + 2 * it) },
            )
        }
    }
}
