package com.dhrishti.app.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardProfileTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // Built by hand from firmware/dhrishti_esp32/packet.h (little-endian).
    @Test
    fun parsesRowsAndSignedLean() {
        val p = ForwardProfile.parse(
            bytes(
                0x01, 0x01, // version 1, lean valid
                0x9C, 0xFF, // lean x10 = -100 -> -10.0 deg
                0x00, 0x00, 0x00, 0x00, 0xA0, 0x0F, 0x50, 0x0C, // rows 0-3: 0, 0, 4000, 3152
                0xD0, 0x07, 0xE8, 0x03, 0xF4, 0x01, 0x01, 0x00, // rows 4-7: 2000, 1000, 500, 1
            ),
        )!!
        assertTrue(p.leanValid)
        assertEquals(-10.0f, p.leanDeg, 0.001f)
        assertArrayEquals(intArrayOf(0, 0, 4000, 3152, 2000, 1000, 500, 1), p.rowsMm)
    }

    @Test
    fun leanInvalidFlag() {
        val p = ForwardProfile.parse(ByteArray(20).also { it[0] = 1; it[2] = 25 })!!
        assertFalse(p.leanValid)
        assertEquals(2.5f, p.leanDeg, 0.001f)
    }

    @Test
    fun rejectsShortOrUnknownVersion() {
        assertNull(ForwardProfile.parse(ByteArray(19).also { it[0] = 1 }))
        assertNull(ForwardProfile.parse(ByteArray(20).also { it[0] = 2 }))
    }
}
