package com.dhrishti.app.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.dhrishti.app.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thin wrapper over Android TextToSpeech (plan §7.6).
 *
 * Day 1 version: speak now (flush) or after the current utterance (add).
 * The AlertScheduler (Day 3) owns priorities, cooldowns and the one-pending rule;
 * this class only says what it is told.
 */
class SpeechEngine(context: Context) {

    private val _speaking = MutableStateFlow(false)
    /** True while an utterance is playing (used for tone ducking). */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    @Volatile private var ready = false
    /** Only the latest request made before TTS is ready is kept; older ones are stale. */
    private var pendingBeforeReady: String? = null
    private val ids = AtomicInteger()
    @Volatile private var lastId: String? = null

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        onInit(status)
    }

    @Synchronized
    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.e("TTS init failed: $status")
            return
        }
        val locale = listOf(Locale.forLanguageTag("en-IN"), Locale.US).firstOrNull {
            tts.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE
        } ?: Locale.US
        tts.language = locale
        tts.setSpeechRate(SPEECH_RATE)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastId) _speaking.value = false
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == lastId) _speaking.value = false
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == lastId) _speaking.value = false
            }
        })
        ready = true
        Log.i("TTS ready, locale=$locale")
        pendingBeforeReady?.let { speak(it, flush = true) }
        pendingBeforeReady = null
    }

    /**
     * @param flush true interrupts whatever is being said (safety messages).
     */
    /** Thread-safe. */
    @Synchronized
    fun speak(text: String, flush: Boolean = false) {
        if (!ready) {
            pendingBeforeReady = text
            return
        }
        Log.d("say: \"$text\" flush=$flush")
        // Mark busy now, not when the engine calls onStart (~100 ms later), so the
        // scheduler can't slip a second utterance in between.
        _speaking.value = true
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val id = "u${ids.incrementAndGet()}"
        lastId = id
        if (tts.speak(text, mode, Bundle(), id) != TextToSpeech.SUCCESS) _speaking.value = false
    }

    val isSpeaking: Boolean get() = _speaking.value

    fun stop() {
        if (ready) tts.stop()
        _speaking.value = false
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }

    companion object {
        const val SPEECH_RATE = 1.3f
    }
}
