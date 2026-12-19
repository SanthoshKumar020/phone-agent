package com.santhosh.phoneagent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer

/**
 * "Hey Machi" wake word — engine abstraction + selection.
 *
 * Engine choice (full argument + integration steps: WAKE-OFFLINE.md):
 *  1. sherpa-onnx KWS (Zipformer transducer, open-vocabulary keywords
 *     from a text file, Apache-2.0 stack, ~5MB int8, no training, no
 *     key) — the intended ship engine. NOT linked in this build: it
 *     needs the sherpa-onnx AAR (build.gradle change, outside this
 *     file's scope) plus model files in assets/sherpa-kws/. The engine
 *     below detects both honestly and reports exactly what is missing
 *     instead of pretending to listen.
 *  2. openWakeWord — best long-term false-accept if we train our own
 *     "hey machi" classifier (synthetic TTS + augmentation). Needs
 *     ONNX Runtime + melspectrogram/embedding models + a trained
 *     classifier; pretrained heads are CC-BY-NC-SA (non-commercial),
 *     so no pretrained head may ship in a paid MACHI. Also not linked.
 *  3. Porcupine — excellent accuracy/CPU, but custom phrase = console
 *     model + access key, commercial terms for shipping; free tier
 *     is not a shipping plan. No key/model in repo, none invented.
 *  4. SpeechRecognizer keyword loop — the only engine that runs
 *     today. Online-biased (EXTRA_PREFER_OFFLINE is a hint, ta-IN
 *     on-device may not exist on the K13), higher battery, restarts
 *     per utterance. It is a fallback, not "offline wake".
 *
 * Selection is availability-driven, in that priority order, and the
 * reason for every skip is logged + shown in MainActivity status.
 */

data class WakeEvent(
    val keyword: String,
    val trailingCommand: String,
    val engineId: String,
    val atMs: Long = System.currentTimeMillis()
)

data class WakeAvailability(
    val available: Boolean,
    val offline: Boolean,
    val reason: String
)

interface WakeEngine {
    val id: String
    val displayName: String
    val isOffline: Boolean
    /** True while this engine actually holds / is cycling the mic. */
    val isActive: Boolean
    fun availability(ctx: Context): WakeAvailability
    fun start(onWake: (WakeEvent) -> Unit)
    fun stop()
    fun release() {}
}

private fun assetNames(ctx: Context, dir: String): List<String> =
    try { ctx.assets.list(dir)?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }

private fun classPresent(name: String): Boolean =
    try { Class.forName(name); true } catch (_: Throwable) { false }

/**
 * sherpa-onnx KeywordSpotter engine — detection + honest gating.
 * The decode loop itself is documented in WAKE-OFFLINE.md §3; it is
 * not compiled here because the AAR is not a dependency of this
 * build and inventing JNI signatures against an unpinned version
 * would be worse than an explicit stub. When the AAR + model land,
 * availability() flips and only start()/stop() need the loop body.
 */
class SherpaOnnxWakeEngine(private val ctx: Context) : WakeEngine {
    override val id = "sherpa-onnx-kws"
    override val displayName = "sherpa-onnx KWS (offline)"
    override val isOffline = true
    override val isActive = false

    override fun availability(ctx: Context): WakeAvailability {
        val files = assetNames(ctx, "sherpa-kws")
        val missing = mutableListOf<String>()
        if (files.none { it.contains("encoder") && it.endsWith(".onnx") }) missing += "encoder*.onnx"
        if (files.none { it.contains("decoder") && it.endsWith(".onnx") }) missing += "decoder*.onnx"
        if (files.none { it.contains("joiner") && it.endsWith(".onnx") }) missing += "joiner*.onnx"
        if ("tokens.txt" !in files) missing += "tokens.txt"
        if ("keywords.txt" !in files) missing += "keywords.txt (generate: WAKE-OFFLINE.md §2)"
        if (missing.isNotEmpty()) {
            return WakeAvailability(false, true,
                "model files missing in assets/sherpa-kws/: ${missing.joinToString(", ")}")
        }
        // Class name from sherpa-onnx Kotlin API examples; verify
        // against the pinned AAR version when linking (WAKE-OFFLINE §3).
        if (!classPresent("com.k2fsa.sherpa.onnx.KeywordSpotter")) {
            return WakeAvailability(false, true,
                "model present but sherpa-onnx AAR not linked in this build")
        }
        return WakeAvailability(false, true,
            "AAR + model present; decode loop not yet wired (WAKE-OFFLINE.md §3)")
    }

    override fun start(onWake: (WakeEvent) -> Unit) {
        LogBus.log("Wake: sherpa-onnx unavailable — ${availability(ctx).reason}")
    }
    override fun stop() {}
}

/** openWakeWord engine — same honest gating; see WAKE-OFFLINE.md §4. */
class OpenWakeWordEngine(private val ctx: Context) : WakeEngine {
    override val id = "openwakeword"
    override val displayName = "openWakeWord (offline, own-trained)"
    override val isOffline = true
    override val isActive = false

    override fun availability(ctx: Context): WakeAvailability {
        val files = assetNames(ctx, "openwakeword")
        val missing = listOf("melspectrogram.onnx", "embedding_model.onnx", "hey_machi.onnx")
            .filter { it !in files }
        if (missing.isNotEmpty()) {
            return WakeAvailability(false, true,
                "missing assets/openwakeword/: ${missing.joinToString(", ")} " +
                    "(hey_machi.onnx must be trained by us; pretrained heads are CC-BY-NC-SA)")
        }
        if (!classPresent("ai.onnxruntime.OrtEnvironment")) {
            return WakeAvailability(false, true, "models present but ONNX Runtime not linked")
        }
        return WakeAvailability(false, true, "models + runtime present; pipeline not yet wired")
    }

    override fun start(onWake: (WakeEvent) -> Unit) {
        LogBus.log("Wake: openWakeWord unavailable — ${availability(ctx).reason}")
    }
    override fun stop() {}
}

/** Porcupine — no key, no .ppn in repo; never invent either. */
class PorcupineWakeEngine(private val ctx: Context) : WakeEngine {
    override val id = "porcupine"
    override val displayName = "Porcupine (offline, commercial)"
    override val isOffline = true
    override val isActive = false

    override fun availability(ctx: Context): WakeAvailability {
        val hasModel = assetNames(ctx, "").any { it.endsWith(".ppn") }
        return WakeAvailability(false, true,
            if (hasModel) "model present but SDK + access key not configured (commercial terms)"
            else "no .ppn model / access key; commercial licence needed to ship")
    }

    override fun start(onWake: (WakeEvent) -> Unit) {
        LogBus.log("Wake: Porcupine unavailable — ${availability(ctx).reason}")
    }
    override fun stop() {}
}

/**
 * Fallback engine that runs today: SpeechRecognizer loop through
 * VoiceManager (single mic owner via MachiMic, WAKE priority).
 * Fires on partials too, so "hey machi youtube open pannu" in one
 * breath wakes without waiting for endpoint silence; the trailing
 * command rides along in the WakeEvent.
 */
class SpeechRecognizerWakeEngine(
    private val ctx: Context,
    private val voice: VoiceManager
) : WakeEngine {
    override val id = "speech-recognizer"
    override val displayName = "SpeechRecognizer loop (fallback, online-biased)"
    override val isOffline = false
    @Volatile override var isActive = false
        private set

    @Volatile private var desired = false
    private var onWake: ((WakeEvent) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var consecutiveErrors = 0
    /** Bumped on every start/stop/fire; stale delayed loop()s drop out. */
    @Volatile private var generation = 0L

    override fun availability(ctx: Context): WakeAvailability =
        if (SpeechRecognizer.isRecognitionAvailable(ctx)) {
            WakeAvailability(true, false,
                "runs today; needs network unless ta-IN on-device pack exists")
        } else {
            WakeAvailability(false, false, "no speech recognition service on this phone")
        }

    override fun start(onWake: (WakeEvent) -> Unit) {
        this.onWake = onWake
        desired = true
        consecutiveErrors = 0
        if (!isActive) loop()
    }

    override fun stop() {
        desired = false
        generation++ // invalidate any delayed loop() already queued
        isActive = false
        voice.stopWakeListening()
    }

    private fun fire(heard: String): Boolean {
        val trailing = WakePhrase.extract(heard) ?: return false
        desired = false
        generation++
        isActive = false
        voice.stopWakeListening()
        LogBus.log("Wake[$id]: \"$heard\" -> cmd=\"$trailing\"")
        // A throwing wake callback must not crash the recognizer
        // callback; wake is already stopped either way.
        try { onWake?.invoke(WakeEvent("hey machi", trailing, id)) }
        catch (e: Exception) { LogBus.log("Wake callback failed: ${e.message}") }
        return true
    }

    private fun loop() {
        if (!desired) { isActive = false; return }
        isActive = true
        val gen = generation
        voice.listenWake(
            onPartial = { p -> if (desired && gen == generation) fire(p) },
            onResult = { heard ->
                consecutiveErrors = 0
                if (desired && gen == generation && !fire(heard)) {
                    // Stop+start inside the delay must not let this
                    // stale loop preempt the fresh wake session.
                    main.postDelayed({ if (gen == generation) loop() }, 250)
                }
            },
            onError = { msg ->
                if (!desired || gen != generation) { isActive = false; return@listenWake }
                consecutiveErrors++
                // Network errors in standby are expected offline;
                // back off instead of hammering the recognizer.
                val delay = when {
                    msg.contains("Network", ignoreCase = true) ->
                        minOf(8_000L, 2_000L * consecutiveErrors)
                    consecutiveErrors > 5 -> 3_000L
                    else -> 700L
                }
                VoiceStatus.error("wake: $msg (retry ${delay / 1000}s)")
                LogBus.log("Wake[$id] standby error x$consecutiveErrors: $msg (retry ${delay}ms)")
                main.postDelayed({ if (gen == generation) loop() }, delay)
            },
            onPreempted = {
                // Command/TTS took the mic. Stay desired; resume via
                // onFreed AND a timed retry (onFreed can be replaced
                // by another manager, leaving wake dead IDLE).
                isActive = false
                val gen = generation
                main.postDelayed({
                    if (desired && gen == generation && !isActive) loop()
                }, 1200)
            }
        )
    }
}

/**
 * Owns engine selection + desired-running state. Public API kept
 * compatible with MachiService: WakeWordManager(ctx, voice) { cmd },
 * start(), stop(). The callback receives the trailing command after
 * the wake phrase ("" if the user said only "hey machi").
 */
class WakeWordManager(
    private val ctx: Context,
    private val voice: VoiceManager,
    private val onWake: (String) -> Unit
) : WakeEngine {
    override val id = "wake-manager"
    override val displayName = "Wake manager"
    override val isOffline: Boolean get() = activeEngine?.isOffline ?: false
    override val isActive: Boolean get() = activeEngine?.isActive ?: false

    private val engines: List<WakeEngine> = listOf(
        SherpaOnnxWakeEngine(ctx),
        OpenWakeWordEngine(ctx),
        PorcupineWakeEngine(ctx),
        SpeechRecognizerWakeEngine(ctx, voice)
    )
    @Volatile private var activeEngine: WakeEngine? = null
    @Volatile private var desiredRunning = false
    private val main = Handler(Looper.getMainLooper())
    /** Our MachiMic.onFreed hook, so stop() clears only our own. */
    private var freedCallback: (() -> Unit)? = null

    val activeEngineId: String get() = activeEngine?.id ?: "none"

    override fun availability(ctx: Context): WakeAvailability {
        val picked = pick()
        return picked?.second
            ?: WakeAvailability(false, false, "no wake engine available")
    }

    private fun pick(): Pair<WakeEngine, WakeAvailability>? {
        for (engine in engines) {
            val a = engine.availability(ctx)
            if (a.available) return engine to a
        }
        return null
    }

    /** One-line status for MainActivity / logs, without starting anything. */
    fun statusLine(): String {
        val picked = pick()
        val active = activeEngine
        return when {
            active != null && desiredRunning ->
                "Wake: ${active.displayName} [${if (active.isOffline) "offline" else "online-biased"}]" +
                    if (active.isActive) " listening" else " standby (mic busy)"
            picked != null ->
                "Wake: ${picked.first.displayName} ready [${if (picked.second.offline) "offline" else "online-biased"}] — ${picked.second.reason}"
            else -> "Wake: no engine available"
        }
    }

    override fun start(onWake: (WakeEvent) -> Unit) = start()

    fun start() {
        desiredRunning = true
        // Resume after mic frees (command/TTS preempted the wake loop).
        val cb: () -> Unit = {
            if (desiredRunning && activeEngine?.isActive != true) {
                main.postDelayed({ if (desiredRunning) startEngine() }, 400)
            }
        }
        freedCallback = cb
        MachiMic.fsm.onFreed = cb
        startEngine()
    }

    private fun startEngine() {
        if (!desiredRunning) return
        val current = activeEngine
        if (current != null && current.isActive) return
        val picked = pick()
        if (picked == null) {
            LogBus.log("Wake: NO engine available — " +
                engines.joinToString(" | ") { "${it.id}: ${it.availability(ctx).reason}" })
            lastStatus = "Wake: no engine available"
            return
        }
        // Log why higher-priority (offline) engines were skipped, once
        // per selection, so "why is wake online?" is never a mystery.
        for (engine in engines) {
            if (engine === picked.first) break
            LogBus.log("Wake: skip ${engine.id} — ${engine.availability(ctx).reason}")
        }
        activeEngine = picked.first
        lastStatus = statusLine()
        LogBus.log("Wake: using ${picked.first.id} (${picked.second.reason})")
        picked.first.start { event ->
            desiredRunning = false
            MachiStatus.transition(MachiState.WAKE_VERIFY)
            onWake(event.trailingCommand)
        }
        lastStatus = statusLine()
    }

    override fun stop() {
        desiredRunning = false
        // Clear the global onFreed hook only if it is still ours —
        // a newer service's manager may already have replaced it,
        // and clearing theirs would silently kill wake resume.
        if (MachiMic.fsm.onFreed === freedCallback) MachiMic.fsm.onFreed = null
        freedCallback = null
        activeEngine?.stop()
        lastStatus = "Wake: stopped"
    }

    override fun release() {
        stop()
        engines.forEach { it.release() }
    }

    companion object {
        @Volatile var lastStatus: String = "Wake: not started"

        /** Status without constructing a manager (MainActivity). */
        fun statusLine(ctx: Context): String {
            val probe = listOf(
                SherpaOnnxWakeEngine(ctx),
                OpenWakeWordEngine(ctx),
                PorcupineWakeEngine(ctx)
            )
            val offlineReady = probe.firstOrNull { it.availability(ctx).available }
            return if (offlineReady != null) {
                "Wake: ${offlineReady.displayName} [offline]"
            } else {
                "Wake: SpeechRecognizer fallback [online-biased]; offline KWS not linked yet (WAKE-OFFLINE.md)"
            }
        }
    }
}
