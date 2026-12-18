package com.santhosh.phoneagent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Tamil / English / Tanglish speech in, spoken reply out. */
class VoiceManager(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    var listening = false
        private set
    /** Speculative partial transcript hook (pre-resolve app/contact). */
    var onPartial: ((String) -> Unit)? = null
    @Volatile var speaking = false
        private set

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                // Prefer Tamil voice if the phone has it, else Indian English.
                val ta = Locale("ta", "IN")
                val r = tts?.setLanguage(ta)
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale("en", "IN")
                }
                tts?.setSpeechRate(1.0f)
            }
        }
    }

    fun speak(text: String) {
        LogBus.log("Speak: $text")
        main.post {
            if (ttsReady) {
                speaking = true
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "agent-${System.currentTimeMillis()}")
            }
        }
    }

    fun speakAndThen(text: String, delayMs: Long = 1400, then: () -> Unit) {
        speak(text)
        main.postDelayed({ then() }, delayMs)
    }

    /**
     * Listen once. Tamil (ta-IN) recognises Tanglish reasonably when mixed
     * with English app names; we also request partials and pick the best.
     */
    fun listen(onResult: (String) -> Unit, onError: (String) -> Unit) {
        main.post {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                onError("Speech recognition not available on this phone")
                return@post
            }
            stopListening()
            val sr = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { listening = true }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { listening = false }
                override fun onError(error: Int) {
                    listening = false
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Puriyala machi, marupadiyum sollu"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Onnum kekala, marupadiyum sollu"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission illa"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Network problem, internet check pannu"
                        else -> "Voice error $error"
                    }
                    LogBus.log("STT error: $msg")
                    onError(msg)
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = list?.firstOrNull()?.trim().orEmpty()
                    LogBus.log("Heard: $best  (alts: ${list?.drop(1)?.joinToString(" | ")})")
                    if (best.isEmpty()) onError("Puriyala machi, marupadiyum sollu") else onResult(best)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!p.isNullOrBlank()) onPartial?.invoke(p)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ta-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ta-IN")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400)
            }
            try {
                sr.startListening(intent)
            } catch (e: Exception) {
                listening = false
                onError("Mic start aagala: ${e.message}")
            }
        }
    }

    fun stopListening() {
        try { recognizer?.stopListening() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        listening = false
    }

    /** Barge-in: stop TTS immediately so user can interrupt. */
    fun stopSpeaking() { try { tts?.stop() } catch (_: Exception) {}; speaking = false }

    fun shutdown() {
        stopListening()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
    }
}
