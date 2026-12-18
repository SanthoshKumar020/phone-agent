package com.santhosh.phoneagent

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Tamil / English / Tanglish speech in, spoken reply out.
 *
 * Single mic owner: every listen/speak session takes the floor from
 * the process-wide MachiMic FSM (VoiceLogic.kt) with a turn ID.
 * A new command listen preempts the wake loop; TTS preempts wake
 * (own voice must not self-trigger); stale callbacks from a
 * preempted session are dropped by turn ID, never delivered.
 *
 * Streaming partials do two jobs: speculative pre-resolve via
 * [onPartial], and early intent commit — a partial that is already
 * a complete whitelist command (EarlyCommit) ends listening without
 * waiting out the endpoint silence. Slot-filling commands are
 * never early-committed.
 *
 * Barge-in: during long TTS replies a stop-phrase listener runs
 * under the SPEAK floor turn; "machi stop / vendam" (BargeInDetector,
 * echo-guarded against our own spoken text) stops TTS immediately.
 * Honest limit: SpeechRecognizer has no guaranteed AEC path, so on
 * loudspeaker this can mis-hear; it is gated to long utterances.
 *
 * Offline honesty: EXTRA_PREFER_OFFLINE + on-device recognizer
 * (API 31+) are requested, but ta-IN on-device support depends on
 * the phone's downloaded packs. If the on-device recognizer rejects
 * the language we fall back to the regular recognizer once, and log
 * it. This is not guaranteed-offline STT; that needs sherpa-onnx
 * IndicConformer (WAKE-OFFLINE.md §5).
 */
class VoiceManager(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    @Volatile var listening = false
        private set
    @Volatile var speaking = false
        private set
    /** Speculative partial transcript hook (pre-resolve app/contact). */
    var onPartial: ((String) -> Unit)? = null
    /** Called after a barge-in stop phrase cut TTS short. */
    var onBargeIn: (() -> Unit)? = null
    /** Barge-in listener runs for replies at least this long. */
    var bargeInMinChars = 60

    private class Session(
        val turnId: Long,
        val owner: MicOwner,
        val onResult: (String) -> Unit,
        val onError: (String) -> Unit,
        val onPartial: ((String) -> Unit)?,
        val onPreempted: (() -> Unit)?,
        val earlyCommit: Boolean
    ) {
        var recognizer: SpeechRecognizer? = null
        var usedOnDevice = false
        var retriedOnline = false
        var lastPartial = ""
        var stableCount = 0
        var finished = false
    }

    @Volatile private var session: Session? = null
    @Volatile private var speakTurnId = -1L
    @Volatile private var spokenText = ""
    @Volatile private var utteranceId = ""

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
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) = onTtsFinished(id)
                    override fun onError(id: String?) = onTtsFinished(id)
                    override fun onStop(id: String?, interrupted: Boolean) = onTtsFinished(id)
                })
            }
        }
    }

    // ---------------- TTS / barge-in ----------------

    fun speak(text: String) {
        LogBus.log("Speak: $text")
        main.post {
            // A spoken reply outranks standby wake and any barge
            // listener; a live command listen is cancelled first so
            // our own voice is never transcribed as a command.
            if (MachiMic.fsm.owner == MicOwner.LISTEN) MachiMic.fsm.forceRelease()
            val turn = MachiMic.fsm.acquire(MicOwner.SPEAK) { cancelSession() }
            if (turn < 0) {
                LogBus.log("Speak dropped: mic held by ${MachiMic.fsm.owner}")
                return@post
            }
            speakTurnId = turn
            spokenText = text
            if (!ttsReady) {
                // No TTS: free the floor immediately, don't wedge wake.
                MachiMic.fsm.release(turn)
                return@post
            }
            speaking = true
            utteranceId = "agent-$turn"
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (text.length >= bargeInMinChars || onBargeIn != null) {
                // Small delay: let TTS onset pass before listening,
                // so the first syllable of our own voice is not
                // treated as the user barging in.
                main.postDelayed({ startBargeListener(turn) }, 400)
            }
        }
    }

    fun speakAndThen(text: String, delayMs: Long = 1400, then: () -> Unit) {
        speak(text)
        val earliest = System.currentTimeMillis() + delayMs
        val deadline = earliest + 5_000
        fun poll() {
            val now = System.currentTimeMillis()
            if ((!speaking && now >= earliest) || now >= deadline) {
                stopSpeaking() // also kills any barge listener, frees mic
                then()
            } else {
                main.postDelayed({ poll() }, 200)
            }
        }
        main.postDelayed({ poll() }, delayMs)
    }

    private fun onTtsFinished(id: String?) {
        main.post {
            if (id != utteranceId) return@post
            speaking = false
            cancelSession() // barge listener, if any
            if (speakTurnId > 0) MachiMic.fsm.release(speakTurnId)
            speakTurnId = -1L
        }
    }

    /** Barge-in / manual stop: stop TTS immediately, free the floor. */
    fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) {}
        speaking = false
        cancelSession()
        if (speakTurnId > 0) MachiMic.fsm.release(speakTurnId)
        speakTurnId = -1L
    }

    private fun startBargeListener(turn: Long) {
        if (!speaking || speakTurnId != turn) return
        if (session != null) return
        val s = Session(
            turnId = turn, owner = MicOwner.BARGE_IN,
            onResult = { heard -> checkBarge(heard, turn, restart = true) },
            onError = {
                if (speaking && speakTurnId == turn) {
                    main.postDelayed({ startBargeListener(turn) }, 600)
                }
            },
            onPartial = { p -> checkBarge(p, turn, restart = false) },
            onPreempted = null,
            earlyCommit = false
        )
        session = s
        startRecognizer(s)
    }

    private fun checkBarge(heard: String, turn: Long, restart: Boolean) {
        if (speakTurnId != turn) return
        if (BargeInDetector.isStop(heard, spokenText)) {
            LogBus.log("Barge-in stop: \"$heard\"")
            stopSpeaking()
            onBargeIn?.invoke()
        } else if (restart && speaking) {
            // Recognizer endpointed on our own TTS; keep listening
            // for a real stop while the reply continues.
            main.postDelayed({ startBargeListener(turn) }, 300)
        }
    }

    // ---------------- STT sessions ----------------

    /**
     * Listen once for a command. Preempts wake/barge-in; if TTS is
     * speaking it is stopped first (user talking = barge-in).
     * [earlyCommit] ends listening as soon as a partial is a complete
     * whitelist command (see EarlyCommit); disable for confirmations
     * and dictation-like input.
     */
    fun listen(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartialOverride: ((String) -> Unit)? = null,
        earlyCommit: Boolean = true
    ) {
        main.post {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                onError("Speech recognition not available on this phone")
                return@post
            }
            if (MachiMic.fsm.owner == MicOwner.SPEAK ||
                MachiMic.fsm.owner == MicOwner.BARGE_IN
            ) stopSpeaking()
            val turn = MachiMic.fsm.acquire(MicOwner.LISTEN) { cancelSession(notifyPreempted = true) }
            if (turn < 0) {
                onError("Mic busy machi, oru nimisham")
                return@post
            }
            val s = Session(turn, MicOwner.LISTEN, onResult, onError,
                onPartialOverride, null, earlyCommit)
            session = s
            startRecognizer(s)
        }
    }

    /**
     * Standby wake-phrase listening (lowest mic priority). If the mic
     * is held by a command/TTS, [onPreempted] fires instead of an
     * error so the wake manager can resume when the mic frees.
     */
    fun listenWake(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPreempted: () -> Unit
    ) {
        main.post {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                onError("Speech recognition not available on this phone")
                return@post
            }
            val turn = MachiMic.fsm.acquire(MicOwner.WAKE) { cancelSession(notifyPreempted = true) }
            if (turn < 0) {
                onPreempted()
                return@post
            }
            val s = Session(turn, MicOwner.WAKE, onResult, onError,
                onPartial, onPreempted, earlyCommit = false)
            session = s
            startRecognizer(s)
        }
    }

    private fun startRecognizer(s: Session) {
        val sr: SpeechRecognizer = if (
            Build.VERSION.SDK_INT >= 31 && !s.retriedOnline &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
        ) {
            s.usedOnDevice = true
            SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx.applicationContext)
        } else {
            s.usedOnDevice = false
            SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
        }
        s.recognizer = sr
        listening = true
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (!isLive(s)) return
                // On-device pack missing ta-IN: one online retry,
                // same turn, instead of failing the command.
                if (s.usedOnDevice && !s.retriedOnline && Build.VERSION.SDK_INT >= 31 &&
                    (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_CLIENT)
                ) {
                    s.retriedOnline = true
                    LogBus.log("STT: on-device ta-IN unavailable (err $error), online fallback")
                    destroyRecognizer(s)
                    startRecognizer(s)
                    return
                }
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Voice clear-a kekala machi. Marupadiyum sollu, illa type pannidu — example: Instagram la VJ Siddhu vlogs ah follow pannu"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Onnum kekala, marupadiyum sollu"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission illa"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "Network problem, internet check pannu"
                    else -> "Voice error $error"
                }
                if (s.owner == MicOwner.LISTEN) LogBus.log("STT error: $msg")
                finishWithError(s, msg)
            }
            override fun onResults(results: Bundle?) {
                if (!isLive(s)) return
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = list?.firstOrNull()?.trim().orEmpty()
                if (s.owner == MicOwner.LISTEN) {
                    LogBus.log("Heard: $best  (alts: ${list?.drop(1)?.joinToString(" | ")})")
                }
                if (best.isEmpty()) finishWithError(s, "Voice clear-a kekala machi. Marupadiyum sollu, illa type pannidu — example: Instagram la VJ Siddhu vlogs ah follow pannu")
                else finishWithResult(s, best)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (!isLive(s)) return
                val p = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (p.isEmpty()) return
                val norm = VoiceText.norm(p)
                if (norm == s.lastPartial) {
                    s.stableCount++
                } else {
                    s.lastPartial = norm
                    s.stableCount = 1
                    s.onPartial?.invoke(p)
                    if (s.owner == MicOwner.LISTEN) onPartial?.invoke(p)
                }
                maybeEarlyCommit(s, p)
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
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (s.owner == MicOwner.WAKE) 800 else 600)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            finishWithError(s, "Mic start aagala: ${e.message}")
        }
    }

    /**
     * Commit a complete whitelist command from a partial: either the
     * same partial arrived twice (recognizer settled) or it stayed
     * unchanged for 350ms. Saves the endpoint silence on the fast
     * path ("scroll pannu", "youtube open pannu", "machi stop"…).
     */
    private fun maybeEarlyCommit(s: Session, partial: String) {
        if (!s.earlyCommit || s.owner != MicOwner.LISTEN) return
        if (!EarlyCommit.isComplete(partial)) return
        if (s.stableCount >= 2) {
            LogBus.log("Early commit: \"$partial\"")
            finishWithResult(s, partial)
            return
        }
        val snapshot = s.lastPartial
        main.postDelayed({
            if (isLive(s) && s.lastPartial == snapshot && EarlyCommit.isComplete(partial)) {
                LogBus.log("Early commit (stable 350ms): \"$partial\"")
                finishWithResult(s, partial)
            }
        }, 350)
    }

    private fun isLive(s: Session): Boolean =
        !s.finished && session === s &&
            (s.owner == MicOwner.BARGE_IN || MachiMic.fsm.isCurrent(s.turnId))

    private fun destroyRecognizer(s: Session) {
        val sr = s.recognizer
        s.recognizer = null
        try { sr?.stopListening() } catch (_: Exception) {}
        try { sr?.destroy() } catch (_: Exception) {}
    }

    private fun finishWithResult(s: Session, text: String) {
        if (s.finished) return
        s.finished = true
        destroyRecognizer(s)
        if (session === s) session = null
        listening = false
        if (s.owner != MicOwner.BARGE_IN) MachiMic.fsm.release(s.turnId)
        s.onResult(text)
    }

    private fun finishWithError(s: Session, msg: String) {
        if (s.finished) return
        s.finished = true
        destroyRecognizer(s)
        if (session === s) session = null
        listening = false
        if (s.owner != MicOwner.BARGE_IN) MachiMic.fsm.release(s.turnId)
        s.onError(msg)
    }

    /** Cancel this instance's live session without delivering callbacks. */
    private fun cancelSession(notifyPreempted: Boolean = false) {
        val s = session ?: return
        session = null
        s.finished = true
        listening = false
        val sr = s.recognizer
        s.recognizer = null
        main.post {
            try { sr?.cancel() } catch (_: Exception) {}
            try { sr?.destroy() } catch (_: Exception) {}
        }
        if (notifyPreempted) s.onPreempted?.invoke()
    }

    fun stopListening() {
        val s = session ?: return
        if (s.owner == MicOwner.LISTEN || s.owner == MicOwner.WAKE) {
            cancelSession()
            MachiMic.fsm.release(s.turnId)
        }
    }

    /** Stop only a standby wake session (never a live command). */
    fun stopWakeListening() {
        val s = session ?: return
        if (s.owner == MicOwner.WAKE) {
            cancelSession()
            MachiMic.fsm.release(s.turnId)
        }
    }

    fun shutdown() {
        cancelSession()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        speaking = false
        if (speakTurnId > 0) MachiMic.fsm.release(speakTurnId)
        speakTurnId = -1L
    }
}
