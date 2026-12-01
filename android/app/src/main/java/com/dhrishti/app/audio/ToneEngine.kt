package com.dhrishti.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import com.dhrishti.app.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams the proximity tone to a low-latency stereo AudioTrack on its own thread
 * (plan §7.6). Inputs are set from any thread; the audio thread picks them up within
 * one chunk (5 ms), so sensor -> tone change stays well inside the 150 ms budget.
 */
class ToneEngine {

    @Volatile private var target: ToneTarget? = null
    @Volatile var ducked = false
    private val hazardRequested = AtomicBoolean(false)

    @Volatile private var running = false
    private var thread: Thread? = null

    /** Latest target from a fresh packet; null = silent (no obstacle, or sensor stale). */
    fun setTarget(t: ToneTarget?) {
        target = t
    }

    /** Low double tone for a ground drop (alongside "Step down ahead"). */
    fun playHazard() {
        hazardRequested.set(true)
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "DhrishtiTone").apply { start() }
    }

    @Synchronized
    fun stop() {
        running = false
        thread?.join(500)
        thread = null
        target = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val sampleRate = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC).takeIf { it > 0 } ?: 48_000
        val chunkFrames = sampleRate * CHUNK_MS / 1000
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(maxOf(minBytes, chunkFrames * 4 * 2))
                .build()
        } catch (e: Exception) {
            Log.e("ToneEngine: AudioTrack failed", e)
            running = false
            return
        }

        Log.i("ToneEngine: ${sampleRate} Hz, chunk ${chunkFrames} frames, buffer ${track.bufferSizeInFrames} frames")
        val synth = ToneSynth(sampleRate)
        val planner = BeepPlanner()
        val buf = ShortArray(chunkFrames * 2)
        track.play()
        try {
            while (running) {
                val t = target
                val band = t?.band ?: ToneBand.SILENT
                planner.update(band)
                synth.ducked = ducked
                if (hazardRequested.getAndSet(false)) synth.startHazard()

                if (t != null && band == ToneBand.CONTINUOUS) {
                    synth.setContinuous(true, t.freqHz, t.pan.first, t.pan.second)
                } else {
                    synth.setContinuous(false, 0f, 0f, 0f)
                    if (t != null && planner.beepDue(SystemClock.elapsedRealtime())) {
                        synth.startBeep(t.freqHz, t.pan.first, t.pan.second)
                    }
                }
                synth.render(buf, chunkFrames)
                track.write(buf, 0, buf.size) // blocking: paced by the audio clock
            }
        } finally {
            track.stop()
            track.release()
        }
    }

    companion object {
        private const val CHUNK_MS = 5
    }
}
