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

    private var ready = false
    /** Only the latest request made before TTS is ready is kept; older ones are stale. */
    private var pendingBeforeReady: String? = null
    private val ids = AtomicInteger()

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        onInit(status)
    }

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
                _speaking.value = tts.isSpeaking
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                _speaking.value = false
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _speaking.value = false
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
    fun speak(text: String, flush: Boolean = false) {
        if (!ready) {
            pendingBeforeReady = text
            return
        }
        Log.d("say: \"$text\" flush=$flush")
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts.speak(text, mode, Bundle(), "u${ids.incrementAndGet()}")
    }

    fun stop() {
        if (ready) tts.stop()
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }

    companion object {
        const val SPEECH_RATE = 1.3f
    }
}
