package fr.kakito.hacamerasatellite.audio

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Thin wrapper over Android on-device TTS (no Google services required:
 * any installed platform TTS engine works; if none is installed, speak()
 * calls are silently dropped and the feature list says so).
 *
 * Used for instant local announcements (motion events) and for the
 * LAN POST /speak endpoint. Utterances before init completes are queued
 * (bounded) and flushed on ready.
 */
class LocalTts(context: Context) {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    @Volatile var isReady: Boolean = false
        private set
    @Volatile var hasEngine: Boolean = false
        private set

    private val pending = ConcurrentLinkedQueue<String>()

    init {
        try {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val result = tts?.setLanguage(Locale.getDefault())
                    hasEngine = result != TextToSpeech.LANG_NOT_SUPPORTED &&
                        result != TextToSpeech.LANG_MISSING_DATA
                    isReady = hasEngine
                    if (isReady) {
                        while (true) {
                            val text = pending.poll() ?: break
                            speakNow(text)
                        }
                    } else {
                        pending.clear()
                        Log.w(TAG, "no usable TTS language/engine on this device")
                    }
                } else {
                    Log.w(TAG, "TTS init failed: $status")
                    pending.clear()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "TTS unavailable (${t.javaClass.simpleName})")
        }
    }

    fun speak(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (!isReady) {
            if (pending.size < MAX_PENDING) pending.add(trimmed)
            return
        }
        speakNow(trimmed)
    }

    private fun speakNow(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "ha-satellite-${System.nanoTime()}")
        } catch (t: Throwable) {
            Log.w(TAG, "speak failed (${t.javaClass.simpleName})")
        }
    }

    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        isReady = false
    }

    companion object {
        private const val TAG = "LocalTts"
        private const val MAX_PENDING = 8
    }
}
