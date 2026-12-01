package com.dhrishti.app.audio

import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import kotlin.math.PI
import kotlin.math.sin

/** Parking-sensor beep rate from the nearest forward distance (plan §7.6). Later = closer. */
enum class ToneBand(val periodMs: Long?) {
    SILENT(null),
    SLOW(800),
    MEDIUM(350),
    FAST(150),
    CONTINUOUS(null);

    fun closerThan(other: ToneBand) = ordinal > other.ordinal

    companion object {
        fun forDistance(mm: Int?): ToneBand = when {
            mm == null || mm > 2000 -> SILENT
            mm > 1200 -> SLOW
            mm > 600 -> MEDIUM
            mm >= 300 -> FAST
            else -> CONTINUOUS
        }
    }
}

/** What the tone should do now: nearest valid forward zone, its band, pitch and side. */
data class ToneTarget(val band: ToneBand, val zone: Zone, val distanceMm: Int, val freqHz: Float) {
    val pan: Pair<Float, Float> get() = pan(zone)

    companion object {
        const val FREQ_NORMAL_HZ = 880f
        /** Builder's call: higher pitch under 0.6 m so "near" is unmistakable. */
        const val FREQ_NEAR_HZ = 1200f
        const val NEAR_MM = 600

        /** @param packet a fresh packet, or null when the sensor is stale (tone goes silent). */
        fun from(packet: SensorPacket?): ToneTarget? {
            if (packet == null) return null
            val nearest = Zone.entries
                .mapNotNull { z -> packet.zoneMm(z)?.let { z to it } }
                .minByOrNull { it.second } ?: return null
            val (zone, mm) = nearest
            return ToneTarget(ToneBand.forDistance(mm), zone, mm, if (mm < NEAR_MM) FREQ_NEAR_HZ else FREQ_NORMAL_HZ)
        }

        /** (left gain, right gain): LEFT -> left ear, CENTER -> both, RIGHT -> right ear. */
        fun pan(zone: Zone): Pair<Float, Float> = when (zone) {
            Zone.LEFT -> 1f to 0f
            Zone.CENTER -> 1f to 1f
            Zone.RIGHT -> 0f to 1f
        }
    }
}

/**
 * Beep timing. When the band gets closer the next beep is due *now* (keeps the
 * < 150 ms reaction even at the 800 ms rate); when it gets farther the next gap
 * simply uses the longer period.
 */
class BeepPlanner {
    private var band = ToneBand.SILENT
    private var lastBeepMs = Long.MIN_VALUE / 2
    private var immediate = false

    fun update(newBand: ToneBand) {
        if (newBand.closerThan(band)) immediate = true
        band = newBand
    }

    /** True if a beep should start at [nowMs]; records it. */
    fun beepDue(nowMs: Long): Boolean {
        val period = band.periodMs ?: return false
        if (immediate || nowMs - lastBeepMs >= period) {
            lastBeepMs = nowMs
            immediate = false
            return true
        }
        return false
    }
}

/**
 * Stereo 16-bit PCM generator for beeps, the continuous tone and the ground-hazard
 * double tone. Every gain change ramps over [FADE_MS], so there are no clicks.
 * Not thread-safe: owned by the audio thread.
 */
class ToneSynth(private val sampleRate: Int) {

    /** Halve the volume while speech is playing. */
    var ducked = false

    private val fadeStep = 1f / (sampleRate * FADE_MS / 1000f)
    private var phase = 0.0
    private var gainL = 0f
    private var gainR = 0f

    private var beepFreq = ToneTarget.FREQ_NORMAL_HZ
    private var beepL = 0f
    private var beepR = 0f
    private var beepRemaining = 0

    private var continuous = false
    private var contFreq = ToneTarget.FREQ_NEAR_HZ
    private var contL = 0f
    private var contR = 0f

    private var hazardPos = -1 // samples into the hazard pattern, -1 = off
    private val hazardToneSamples = ms(HAZARD_TONE_MS)
    private val hazardGapSamples = ms(HAZARD_GAP_MS)
    private val hazardTotalSamples = ms(HAZARD_TOTAL_MS)

    private fun ms(m: Int) = sampleRate * m / 1000

    fun startBeep(freqHz: Float, left: Float, right: Float, durationMs: Int = BEEP_MS) {
        beepFreq = freqHz
        beepL = left
        beepR = right
        beepRemaining = ms(durationMs)
    }

    fun setContinuous(on: Boolean, freqHz: Float, left: Float, right: Float) {
        continuous = on
        contFreq = freqHz
        contL = left
        contR = right
    }

    fun startHazard() {
        hazardPos = 0
    }

    /** Fill [out] with [frames] interleaved stereo frames (L, R, L, R, …). */
    fun render(out: ShortArray, frames: Int) {
        val duck = if (ducked) DUCK_GAIN else 1f
        for (i in 0 until frames) {
            var freq: Float
            var tL: Float
            var tR: Float
            if (hazardPos >= 0) {
                val on = hazardPos < hazardToneSamples ||
                    (hazardPos >= hazardToneSamples + hazardGapSamples && hazardPos < hazardTotalSamples)
                freq = HAZARD_FREQ_HZ
                tL = if (on) 1f else 0f
                tR = tL
                hazardPos++
                if (hazardPos >= hazardTotalSamples) hazardPos = -1
                if (beepRemaining > 0) beepRemaining-- // beeps are skipped, not delayed
            } else if (continuous) {
                freq = contFreq
                tL = contL
                tR = contR
            } else if (beepRemaining > 0) {
                freq = beepFreq
                tL = beepL
                tR = beepR
                beepRemaining--
            } else {
                freq = beepFreq
                tL = 0f
                tR = 0f
            }

            gainL = approach(gainL, tL * duck)
            gainR = approach(gainR, tR * duck)

            val s = if (gainL == 0f && gainR == 0f) 0.0 else sin(phase)
            phase += 2.0 * PI * freq / sampleRate
            if (phase > 2.0 * PI) phase -= 2.0 * PI

            out[2 * i] = (AMPLITUDE * gainL * s).toInt().toShort()
            out[2 * i + 1] = (AMPLITUDE * gainR * s).toInt().toShort()
        }
    }

    private fun approach(current: Float, target: Float): Float = when {
        current < target -> minOf(current + fadeStep, target)
        current > target -> maxOf(current - fadeStep, target)
        else -> current
    }

    companion object {
        const val AMPLITUDE = 12_000 // of 32767: loud enough, headroom for ducking/mixing
        const val BEEP_MS = 60
        const val FADE_MS = 5
        const val DUCK_GAIN = 0.5f
        const val HAZARD_FREQ_HZ = 300f
        const val HAZARD_TONE_MS = 120
        const val HAZARD_GAP_MS = 80
        const val HAZARD_TOTAL_MS = HAZARD_TONE_MS * 2 + HAZARD_GAP_MS
    }
}
