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
/**
 * onError message delivered to a LISTEN session preempted by a newer
 * mic owner. Callers that have a parallel answer path (MachiService
 * confirm fallback vs the engine's own confirm listen) must treat
 * this as "someone else is listening now", not as a user answer.
 */
const val VOICE_PREEMPTED_MSG = "Mic vera velai ku poachu machi"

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
    /**
     * Called after a barge-in stop phrase cut TTS short. Owners must
     * wire this to actually stop the task (MachiService wires
     * engine.stop()); without it barge-in only silences TTS while
     * the task keeps acting — it was unwired everywhere before
     * round 3.
     */
    var onBargeIn: (() -> Unit)? = null
    /**
     * Barge-in listener runs for replies at least this long. Short
     * status chirps ("YouTube open pandren") get no listener:
     * recognizer spin-up + own-voice echo risk outweigh interrupting
     * a ~1s utterance, and the wake loop covers stop during silent
     * execution. Confirm/choice questions and long replies clear 40.
     */
    var bargeInMinChars = 40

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
        /** Locale fallback chain index: ta-IN -> en-IN -> en-US. */
        var localeIndex = 0
        var ready = false
        var lastPartial = ""
        var stableCount = 0
        /** When [lastPartial] was first seen; early-commit grace clock. */
        var lastPartialSinceMs = 0L
        var finished = false
    }

    @Volatile private var session: Session? = null
    @Volatile private var speakTurnId = -1L
    @Volatile private var spokenText = ""
    @Volatile private var utteranceId = ""
    /** Set by shutdown(); a dead manager must never take the mic/TTS floor again. */
    @Volatile private var shutDown = false
    /**
     * Latest-speak-wins generation; stale speak/poll work drops
     * itself. stopSpeaking() invalidates it, so a speakAndThen
     * continuation pending at barge-in/manual-stop time never fires
     * (round 3: previously only a newer speak() superseded it, so
     * "vendam" during the confirm question still started the
     * confirm listen afterwards).
     */
    private val speakGate = SpeakGate()

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (shutDown) {
                // Init finished after shutdown(): don't resurrect a
                // shut-down engine as "ready" (speak() would then
                // hold the SPEAK floor forever with no onDone).
                try { tts?.shutdown() } catch (_: Exception) {}
                return@TextToSpeech
            }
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
        if (shutDown) return
        LogBus.log("Speak: $text")
        val gen = speakGate.next()
        main.post {
            if (shutDown || !speakGate.isCurrent(gen)) return@post // superseded/stopped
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
            val rc = try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            } catch (_: Exception) { TextToSpeech.ERROR }
            if (rc != TextToSpeech.SUCCESS) {
                // Engine rejected it: no onDone will ever arrive, so
                // free the floor now instead of wedging wake/listen.
                speaking = false
                utteranceId = ""
                speakTurnId = -1L
                MachiMic.fsm.release(turn)
                return@post
            }
            // Length gate only: wiring onBargeIn must not suddenly
            // spawn a recognizer for every short status chirp.
            if (text.length >= bargeInMinChars) {
                // Small delay: let TTS onset pass before listening,
                // so the first syllable of our own voice is not
                // treated as the user barging in.
                main.postDelayed({ startBargeListener(turn) }, 400)
            }
        }
    }

    fun speakAndThen(text: String, delayMs: Long = 1400, then: () -> Unit) {
        if (shutDown) return
        speak(text)
        val gen = speakGate.current()
        val earliest = System.currentTimeMillis() + delayMs
        val deadline = earliest + 5_000
        fun poll() {
            // Superseded by a newer speak(), stopped (barge-in /
            // manual stopSpeaking invalidates the gate), or shut
            // down: this continuation must not fire listen/confirm
            // callbacks after the user already said stop.
            if (shutDown || !speakGate.isCurrent(gen)) return
            val now = System.currentTimeMillis()
            if ((!speaking && now >= earliest) || now >= deadline) {
                stopSpeaking() // also kills any barge listener, frees mic
                try { then() } catch (e: Exception) {
                    LogBus.log("speakAndThen continuation failed: ${e.message}")
                }
            } else {
                main.postDelayed({ poll() }, 200)
            }
        }
        main.postDelayed({ poll() }, delayMs)
    }

    private fun onTtsFinished(id: String?) {
        main.post {
            if (id.isNullOrEmpty() || id != utteranceId) return@post
            speaking = false
            utteranceId = ""
            // Only the barge listener belongs to this utterance. A
            // command LISTEN started after stopSpeaking() must never
            // be cancelled by a late TTS onDone/onStop.
            if (session?.owner == MicOwner.BARGE_IN) cancelSession()
            if (speakTurnId > 0) MachiMic.fsm.release(speakTurnId)
            speakTurnId = -1L
        }
    }

    /**
     * Barge-in / manual stop: stop TTS immediately, free the floor,
     * and invalidate the speak gate so no pending speakAndThen
     * continuation (confirm/command listen) fires after the stop.
     * The speakAndThen poll itself calls this right before firing
     * its continuation in the same invocation, so the natural-
     * finish path is unaffected.
     */
    fun stopSpeaking() {
        speakGate.invalidate()
        try { tts?.stop() } catch (_: Exception) {}
        speaking = false
        utteranceId = "" // late onDone for this utterance is now stale
        if (session?.owner == MicOwner.BARGE_IN) cancelSession()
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
            // Owner's stop handler must not crash the recognizer callback.
            try { onBargeIn?.invoke() } catch (e: Exception) {
                LogBus.log("onBargeIn failed: ${e.message}")
            }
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
        if (shutDown) { onError("Voice manager shut down"); return }
        main.post {
            if (shutDown) { onError("Voice manager shut down"); return@post }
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
        if (shutDown) { onError("Voice manager shut down"); return }
        main.post {
            if (shutDown) { onError("Voice manager shut down"); return@post }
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

    companion object {
        /** Tamil first (Tanglish), then Indian English, then US. */
        val LOCALES = listOf("ta-IN", "en-IN", "en-US")
    }

    private fun localeOf(s: Session): String =
        LOCALES[s.localeIndex.coerceIn(0, LOCALES.lastIndex)]

    /**
     * Retry this session with the next fallback: on-device -> online
     * first, then next locale. True if a retry was started. Wake
     * sessions cycle back to ta-IN (standby must never die on one
     * locale); command listens exhaust the chain then report.
     */
    private fun retryFallback(s: Session, why: String): Boolean {
        if (s.usedOnDevice && !s.retriedOnline) {
            s.retriedOnline = true
            LogBus.log("STT fallback online ($why, ${localeOf(s)})")
            destroyRecognizer(s); startRecognizer(s); return true
        }
        if (s.localeIndex < LOCALES.lastIndex) {
            s.localeIndex++
            LogBus.log("STT fallback locale ${localeOf(s)} ($why)")
            destroyRecognizer(s); startRecognizer(s); return true
        }
        if (s.owner == MicOwner.WAKE) {
            s.localeIndex = 0; s.retriedOnline = false
            destroyRecognizer(s)
            // Standby cycle must breathe, not hammer the recognizer.
            main.postDelayed({ if (isLive(s)) startRecognizer(s) }, 700)
            return true
        }
        return false
    }

    private fun startRecognizer(s: Session) {
        // create*SpeechRecognizer can throw (no service / OEM bug);
        // an uncaught throw here would leave the session + mic floor
        // held forever with no callback to the caller.
        val sr: SpeechRecognizer = try {
            if (
                Build.VERSION.SDK_INT >= 31 && !s.retriedOnline &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
            ) {
                s.usedOnDevice = true
                SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx.applicationContext)
            } else {
                s.usedOnDevice = false
                SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            }
        } catch (e: Exception) {
            finishWithError(s, "Mic start aagala: ${e.message}")
            return
        }
        s.recognizer = sr
        listening = true
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                listening = true; s.ready = true
                VoiceStatus.listening(s.owner.name, localeOf(s))
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (!isLive(s)) return
                // Locale/device fallback: ta-IN on-device pack may be
                // missing or deaf on this phone — try online, then
                // en-IN, then en-US before giving up (wake cycles).
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                ) {
                    // Command listen: only fall back on language/
                    // client errors immediately; no-match gets ONE
                    // locale switch (user may speak English), not all.
                    val mayRetry = s.owner == MicOwner.WAKE ||
                        error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                        s.localeIndex < 1
                    if (mayRetry && retryFallback(s, "err $error")) return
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
                    s.lastPartialSinceMs = System.currentTimeMillis()
                    // Speculative hooks must never crash the recognizer callback.
                    try { s.onPartial?.invoke(p) } catch (_: Exception) {}
                    if (s.owner == MicOwner.LISTEN) {
                        try { onPartial?.invoke(p) } catch (_: Exception) {}
                    }
                }
                maybeEarlyCommit(s, p)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeOf(s))
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeOf(s))
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Prefer-offline only for the on-device attempt; forcing
            // it online can make the recognizer fail silently.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, s.usedOnDevice)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (s.owner == MicOwner.WAKE) 800 else 600)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400)
        }
        s.ready = false
        VoiceStatus.listening(s.owner.name, localeOf(s))
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            finishWithError(s, "Mic start aagala: ${e.message}")
            return
        }
        // Watchdog: recognizer that never becomes ready (OEM service
        // wedged) must error + restart, not sit IDLE forever.
        main.postDelayed({
            if (isLive(s) && !s.ready && s.recognizer === sr) {
                LogBus.log("STT watchdog: no onReady in 6s (${localeOf(s)}), restarting")
                if (!retryFallback(s, "watchdog")) {
                    finishWithError(s, "Mic ready aagala machi, marupadiyum try pannu")
                }
            }
        }, 6000)
    }

    /**
     * Commit a complete whitelist command from a partial, but never
     * sooner than 350ms after that exact partial was first seen —
     * on BOTH paths. The same-partial-twice path alone could commit
     * almost instantly, before a late "vendam" lands ("youtube open
     * pannu … vendam"); the 350ms floor is the negation-grace window
     * (any new word changes lastPartial and voids the pending
     * commit). Still saves most of the 600ms endpoint silence.
     * Residual, stated plainly: a "vendam" after a >350ms pause can
     * still arrive post-commit for safe actions (open/scroll/back);
     * slot/dangerous commands are never early-committed at all
     * (EarlyCommit whitelist), and confirm listens pass
     * earlyCommit=false.
     */
    private fun maybeEarlyCommit(s: Session, partial: String) {
        if (!s.earlyCommit || s.owner != MicOwner.LISTEN) return
        if (!EarlyCommit.isComplete(partial)) return
        if (s.stableCount >= 2 &&
            System.currentTimeMillis() - s.lastPartialSinceMs >= 350
        ) {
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
        if (s.owner == MicOwner.LISTEN) VoiceStatus.heard(text)
        destroyRecognizer(s)
        if (session === s) session = null
        listening = false
        if (s.owner != MicOwner.BARGE_IN) MachiMic.fsm.release(s.turnId)
        // Caller bugs (engine throw) must not crash the recognizer
        // callback thread; session/floor are already cleaned up.
        try { s.onResult(text) } catch (e: Exception) {
            LogBus.log("Voice onResult failed: ${e.message}")
        }
    }

    private fun finishWithError(s: Session, msg: String) {
        if (s.finished) return
        s.finished = true
        if (s.owner == MicOwner.LISTEN) VoiceStatus.error(msg)
        destroyRecognizer(s)
        if (session === s) session = null
        listening = false
        if (s.owner != MicOwner.BARGE_IN) MachiMic.fsm.release(s.turnId)
        try { s.onError(msg) } catch (e: Exception) {
            LogBus.log("Voice onError failed: ${e.message}")
        }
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
        if (notifyPreempted) {
            val preempted = s.onPreempted
            if (preempted != null) {
                try { preempted() } catch (_: Exception) {}
            } else if (s.owner == MicOwner.LISTEN) {
                // A preempted command/confirm listen has no
                // onPreempted hook; without this its caller waits
                // forever (e.g. speak() force-releasing a pending
                // confirmation listen). WAKE sessions always pass
                // onPreempted, so they never get a spurious error.
                try { s.onError(VOICE_PREEMPTED_MSG) } catch (_: Exception) {}
            }
        }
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
        shutDown = true
        speakGate.invalidate() // drop pending speak/poll work
        // Release a live LISTEN/WAKE floor too: cancelling only the
        // recognizer left MachiMic owned by this dead manager, so a
        // later SPEAK (which cannot preempt LISTEN) was dropped
        // forever. BARGE_IN shares the speak turn, released below.
        val s = session
        cancelSession()
        if (s != null && s.owner != MicOwner.BARGE_IN) MachiMic.fsm.release(s.turnId)
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        ttsReady = false
        speaking = false
        utteranceId = ""
        if (speakTurnId > 0) MachiMic.fsm.release(speakTurnId)
        speakTurnId = -1L
    }
}
