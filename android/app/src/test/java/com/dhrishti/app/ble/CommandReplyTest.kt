package com.dhrishti.app.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandReplyTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // Built by hand from firmware/dhrishti_esp32/packet.h (little-endian baseline).
    @Test
    fun parsesCalibrationOk() {
        val r = CommandReply.parse(bytes(0x01, 0x01, 0x52, 0x06))!! // 0x0652 = 1618 mm
        assertEquals(CommandReply.Command.CALIBRATE_GROUND, r.command)
        assertEquals(CommandReply.Status.OK, r.status)
        assertEquals(1618, r.baselineMm)
        assertTrue(r.isFinal)
    }

    @Test
    fun startedIsNotFinal() {
        val r = CommandReply.parse(bytes(0x01, 0x00, 0x40, 0x06))!!
        assertEquals(CommandReply.Status.STARTED, r.status)
        assertFalse(r.isFinal)
    }

    @Test
    fun parsesEveryFailureStatus() {
        val expected = mapOf(
            2 to CommandReply.Status.FAIL_MOVING,
            3 to CommandReply.Status.FAIL_NO_GROUND,
            4 to CommandReply.Status.FAIL_UNSTABLE,
            5 to CommandReply.Status.FAIL_OUT_OF_RANGE,
            6 to CommandReply.Status.UNKNOWN_COMMAND,
        )
        for ((code, status) in expected) {
            val r = CommandReply.parse(bytes(0x01, code, 0x40, 0x06))!!
            assertEquals(status, r.status)
            assertTrue(r.isFinal)
        }
    }

    @Test
    fun parsesBaselineReport() {
        val r = CommandReply.parse(bytes(0x02, 0x01, 0x40, 0x06))!! // 1600 mm
        assertEquals(CommandReply.Command.REPORT_BASELINE, r.command)
        assertEquals(1600, r.baselineMm)
    }

    @Test
    fun baselineIsUnsigned() {
        val r = CommandReply.parse(bytes(0x02, 0x01, 0xC4, 0x09))!! // 0x09C4 = 2500
        assertEquals(2500, r.baselineMm)
    }

    @Test
    fun unknownCodesAreKeptNotDropped() {
        val r = CommandReply.parse(bytes(0x7F, 0x63, 0x00, 0x00))!!
        assertEquals(CommandReply.Command.OTHER, r.command)
        assertEquals(CommandReply.Status.OTHER, r.status)
    }

    @Test
    fun tooShortIsNull() {
        assertNull(CommandReply.parse(bytes(0x01, 0x01, 0x40)))
        assertNull(CommandReply.parse(ByteArray(0)))
    }

    @Test
    fun commandBytesMatchFirmware() {
        assertEquals(0x01.toByte(), CommandReply.Command.CALIBRATE_GROUND.code)
        assertEquals(0x02.toByte(), CommandReply.Command.REPORT_BASELINE.code)
        assertEquals(0x03.toByte(), CommandReply.Command.CALIBRATE_LEAN.code)
    }

    @Test
    fun parsesLeanReplies() {
        val ok = CommandReply.parse(bytes(0x03, 0x01, 0x40, 0x06))!!
        assertEquals(CommandReply.Command.CALIBRATE_LEAN, ok.command)
        assertEquals(CommandReply.Status.OK, ok.status)
        val bad = CommandReply.parse(bytes(0x03, 0x07, 0x40, 0x06))!!
        assertEquals(CommandReply.Status.FAIL_LEAN, bad.status)
        assertTrue(bad.isFinal)
    }

    @Test
    fun parsesFallbackStandReply() {
        val r = CommandReply.parse(bytes(0x01, 0x08, 0x40, 0x06))!!
        assertEquals(CommandReply.Command.CALIBRATE_GROUND, r.command)
        assertEquals(CommandReply.Status.OK_FALLBACK, r.status)
        assertEquals(0x0640, r.baselineMm)
        assertTrue(r.isFinal)
    }
}
