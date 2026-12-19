package com.santhosh.phoneagent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Executes parsed commands step by step.
 * Safety rules (hard-coded, cannot be bypassed by voice):
 *  - Confirm (voice yes/no + overlay buttons) before sending a WhatsApp
 *    message and before adding/ordering food.
 *  - Stop before payment/checkout. Never type OTP, password, PIN or card.
 *  - Ambiguous contact names are never guessed: the user picks by voice.
 *
 * Cancellation: every utterance runs under a generation number. stop()
 * bumps the generation, interrupts the worker Future and stops
 * listening; every wait/confirm/step checks the generation, so a
 * stopped run cannot act afterwards even if it was mid-wait.
 *
 * Parent-provided APIs used here (Core.kt / MemoryManager.kt):
 *  - MemoryManager.saveRoutine(ctx, name, stepsRaw): Boolean
 *  - MemoryManager.routines(ctx): Map<String, String>  (name -> stepsRaw)
 *  - PrivacyLog.record(ctx, action, detail)
 *  - PrivacyLog.summary(ctx): String
 */
class AgentEngine(
    private val ctx: Context,
    private val voice: VoiceManager,
    /** Show Yes/No overlay; call back with the user's choice. */
    private val confirmUi: (question: String, onChoice: (Boolean) -> Unit) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var busy = false
        private set
    @Volatile private var cancelled = false
    private val generation = AtomicLong(0)
    private val activeGeneration = AtomicLong(-1)
    @Volatile private var currentFuture: Future<*>? = null

    /**
     * Dangerous tap labels the user already confirmed at the
     * GovernanceGate hook for the command now executing (the gate
     * question named every such part). The execution-point guard
     * in TapText/AppFlow consults this so one named yes is asked
     * exactly once; cleared when the top-level execute returns.
     * Routine/repeat taps were never named by the gate, so they
     * still confirm at the execution point.
     */
    @Volatile private var gateConfirmedTaps: Set<String> = emptySet()

    private fun dangerousTapLabels(cmd: AgentCommand): Set<String> =
        when (cmd) {
            is AgentCommand.TapText ->
                if (Security.isDangerousTapLabel(cmd.text))
                    setOf(cmd.text.trim().lowercase()) else emptySet()
            is AgentCommand.AppFlow ->
                cmd.tapTarget?.takeIf { Security.isDangerousTapLabel(it) }
                    ?.let { setOf(it.trim().lowercase()) } ?: emptySet()
            is AgentCommand.Multi ->
                cmd.parts.flatMap { dangerousTapLabels(it) }.toSet()
            else -> emptySet()
        }

    // ------------------------------------------------- speculative resolve
    // Streaming partials arrive while the user is still speaking.
    // Pre-warming the pruned tree / pre-resolving a contact then means
    // the final utterance executes against a warm cache instead of
    // paying tree rebuild + contacts query after endpointing.
    // Speculation NEVER acts: no tap/type/send/call happens here.
    private val speculativeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "machi-spec").apply { isDaemon = true }
    }
    private val speculativeRunning = AtomicBoolean(false)
    @Volatile private var lastPartial: String = ""
    @Volatile private var lastPartialAtMs: Long = 0L
    @Volatile private var speculativeCmd: AgentCommand? = null
    @Volatile private var speculativeAtMs: Long = 0L
    @Volatile private var speculativeContact: Pair<String, ContactResolver.Resolution>? = null
    @Volatile private var speculativeContactAtMs: Long = 0L

    init {
        // Minimal integration point: VoiceManager.onPartial exists but
        // was unwired. If the wake/STT work wires it elsewhere, chain
        // the two handlers instead of overwriting this one.
        voice.onPartial = { partial -> onPartialTranscript(partial) }
    }

    /** Partial transcript hook: throttled, deduped, off the main thread. */
    fun onPartialTranscript(partial: String) {
        if (busy) return
        val text = partial.trim()
        if (text.length < 3) return
        val now = SystemClock.elapsedRealtime()
        if (text.equals(lastPartial, ignoreCase = true) || now - lastPartialAtMs < 250) return
        lastPartial = text
        lastPartialAtMs = now
        if (!speculativeRunning.compareAndSet(false, true)) return
        try {
            speculativeExecutor.execute {
                try {
                    speculate(text)
                } finally {
                    speculativeRunning.set(false)
                }
            }
        } catch (_: Exception) {
            speculativeRunning.set(false)
        }
    }

    private fun speculate(text: String) {
        if (busy) return
        val cmd = try {
            CommandParser.parse(text)
        } catch (_: Exception) {
            return
        }
        val svc = AgentAccessibilityService.instance
        when (cmd) {
            is AgentCommand.TapText -> svc?.let { it.snapshot(); it.findNode(cmd.text) }
            is AgentCommand.ScrollUntil -> svc?.let { it.snapshot(); it.findNode(cmd.text) }
            is AgentCommand.TypeText, is AgentCommand.ReadScreen,
            is AgentCommand.ScrollDown, is AgentCommand.ScrollUp -> svc?.snapshot()
            is AgentCommand.WhatsAppMessage -> cacheSpeculativeContact(cmd.contact)
            is AgentCommand.CallContact -> cacheSpeculativeContact(cmd.name)
            else -> return
        }
        speculativeCmd = cmd
        speculativeAtMs = SystemClock.elapsedRealtime()
    }

    private fun cacheSpeculativeContact(spoken: String) {
        try {
            val resolution = DeviceContacts.resolve(ctx, spoken)
            speculativeContact = spoken.lowercase() to resolution
            speculativeContactAtMs = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            LogBus.log("Speculative contact resolve failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------ undo stack

    private data class UndoAction(val description: String, val action: () -> Boolean)

    private val undoStack = ArrayDeque<UndoAction>()

    private fun pushUndo(description: String, action: () -> Boolean) {
        synchronized(undoStack) {
            undoStack.addLast(UndoAction(description, action))
            while (undoStack.size > 20) undoStack.removeFirst()
        }
    }

    private fun doUndo() {
        val undo = synchronized(undoStack) {
            if (undoStack.isEmpty()) null else undoStack.removeLast()
        }
        if (undo == null) {
            voice.speak("Undo panna onnum illa machi")
            return
        }
        val ok = try {
            undo.action()
        } catch (_: Exception) {
            false
        }
        PrivacyLog.record(ctx, "undo", undo.description)
        voice.speak(
            if (ok) "Undo panniten machi: ${undo.description}"
            else "Adha undo panna mudiyala machi: ${undo.description}"
        )
    }

    // ------------------------------------------------------------ lifecycle

    fun stop() {
        generation.incrementAndGet()
        cancelled = true
        busy = false
        currentFuture?.cancel(true)
        // Stop means stop everything: a command queued before the
        // stop must not run later, after the next command finishes.
        TaskQueue.clear(ctx)
        voice.stopListening()
        OverlayService.clearAnnotation()
        OverlayService.dismissConfirm()
        voice.speak("Seri machi, niruthiten")
    }

    /** Stop requested from inside the worker itself: no self-interrupt. */
    private fun stopFromWorker() {
        generation.incrementAndGet()
        cancelled = true
        TaskQueue.clear(ctx)
        voice.stopListening()
        OverlayService.clearAnnotation()
        OverlayService.dismissConfirm()
        voice.speak("Seri machi, niruthiten")
    }

    private fun alive(): Boolean =
        !cancelled && activeGeneration.get() == generation.get()

    private fun checkAlive() {
        if (!alive()) throw CancellationException("stopped")
    }

    fun handleUtterance(utterance: String) {
        // Stop works even while busy — that is the whole point of it.
        if (CommandParser.isStopPhrase(utterance)) {
            stop()
            return
        }
        if (busy) {
            val queued = TaskQueue.enqueue(ctx, utterance)
            voice.speak(
                "Velai nadakkudhu machi, queue la sethiten ($queued). " +
                    "Mudinjadhum adhu seiven"
            )
            return
        }
        busy = true
        cancelled = false
        val gen = generation.incrementAndGet()
        val task = java.util.concurrent.FutureTask<Unit> {
            activeGeneration.set(gen)
            // Measured-latency stages (Latency in RecoveryLogic.kt):
            // monotonic nanoTime around the work already done here,
            // one summary log line in finally. No extra traversals,
            // no formatting on the hot path.
            Latency.beginCommand()
            val totalT0 = System.nanoTime()
            try {
                val parseT0 = System.nanoTime()
                var cmd = CommandParser.parse(utterance)
                Latency.record(Latency.Stage.PARSE, System.nanoTime() - parseT0)
                if (cmd is AgentCommand.Unknown) {
                    val llmT0 = System.nanoTime()
                    LlmParser.parse(ctx, utterance)?.let { cmd = it }
                    Latency.record(
                        Latency.Stage.PARSE_LLM, System.nanoTime() - llmT0
                    )
                }
                checkAlive()
                if (cmd == speculativeCmd &&
                    SystemClock.elapsedRealtime() - speculativeAtMs < 5000
                ) {
                    LogBus.log("Speculative partial hit: tree/contact cache warm")
                }
                LogBus.log("Command: $cmd")
                val review = ReviewBoard.review(cmd)
                LogBus.log("Plan: ${review.planner}")
                LogBus.log("Review: safety=${review.safety} verifier=${review.verifier}")
                TaskContext.remember(utterance, cmd)
                val verdict = GovernanceGate.evaluate(cmd)
                AuditLog.record(ctx, Brain.describe(cmd), verdict.name)
                if (cmd is AgentCommand.Unknown ||
                    cmd is AgentCommand.Clarify
                ) {
                    FailureJournal.record(ctx, utterance,
                        Brain.describe(cmd))
                }
                // GovernanceGate ASK hook (round 3): HIGH and
                // consequential actions the engine does not already
                // confirm internally must be asked, naming the exact
                // action+target, before execute. On yes, execute
                // directly (Brain's dangerous-tap block is the
                // pre-hook safety net, not a second gate); on no,
                // nothing runs. ASK with no question = internal
                // confirm satisfies the gate, do not double-ask.
                val gateQuestion = if (verdict == GateVerdict.ASK) {
                    GovernanceGate.confirmQuestion(cmd)
                } else null
                val clarification = when {
                    verdict == GateVerdict.DENY ->
                        GovernanceGate.denyText(cmd)
                    // Gate hook will ask naming every dangerous
                    // tap; entity clarifications still apply.
                    else -> Brain.clarification(
                        cmd, skipDangerousTapBlock = gateQuestion != null
                    )
                }
                if (clarification != null) {
                    voice.speak(clarification)
                    MemoryManager.history(ctx, utterance, clarification)
                } else if (gateQuestion != null && !confirm(gateQuestion)) {
                    voice.speak("Seri machi, pannala")
                    MemoryManager.history(ctx, utterance, "gate-confirm-no")
                } else {
                    // Top-level act only: recursive execute() calls
                    // (Multi parts, routine steps, RepeatLast) are
                    // inside this interval, not recorded separately.
                    if (gateQuestion != null) {
                        gateConfirmedTaps = dangerousTapLabels(cmd)
                    }
                    val actT0 = System.nanoTime()
                    try {
                        execute(cmd)
                    } finally {
                        gateConfirmedTaps = emptySet()
                        Latency.record(
                            Latency.Stage.ACT, System.nanoTime() - actT0
                        )
                    }
                    MemoryManager.history(ctx, utterance, Brain.describe(cmd))
                }
            } catch (_: CancellationException) {
                Thread.interrupted() // clear flag so the executor stays usable
                LogBus.log("Command stopped (generation $gen)")
            } catch (e: Exception) {
                LogBus.log("Engine error: ${e.message}")
                if (alive()) {
                    voice.speak("Sorry machi, error aachu. Marupadiyum try pannu")
                }
            } finally {
                Latency.record(Latency.Stage.TOTAL, System.nanoTime() - totalT0)
                Latency.summaryLine()?.let { LogBus.log(it) }
                // Only the current generation may clear busy; a stopped
                // run unwinding late must not unblock a newer command.
                if (generation.get() == gen) {
                    busy = false
                    // Drain the task queue in order (SanRemes queue).
                    TaskQueue.dequeue(ctx)?.let { next ->
                        main.post { handleUtterance(next) }
                    }
                }
            }
        }
        currentFuture = task
        worker.execute(task)
    }

    private fun svc(): AgentAccessibilityService? {
        val s = AgentAccessibilityService.instance
        if (s == null) {
            voice.speak("Accessibility permission on pannu machi, app la button irukku")
        }
        return s
    }

    /** Interruptible pause; only where no screen event can be waited on. */
    private fun sleep(ms: Long) {
        var left = ms
        while (left > 0) {
            checkAlive()
            val step = minOf(left, 200L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                checkAlive() // throws if this was a stop
            }
            left -= step
        }
        checkAlive()
    }

    /** Settle wait instead of a fixed sleep after an action. */
    private fun settle(timeoutMs: Long = 2500, quietMs: Long = 100) {
        val s = AgentAccessibilityService.instance
        if (s == null) {
            sleep(300)
            return
        }
        s.waitForSettle(timeoutMs, quietMs)
        checkAlive()
    }

    /** Wait until text appears on screen (or timeout). */
    private fun waitForText(text: String, timeoutMs: Long = 8000): Boolean {
        val s = AgentAccessibilityService.instance ?: return false
        val found = s.waitForText(text, timeoutMs) { alive() }
        checkAlive()
        return found
    }

    /** Click the first of [queries] that appears within [timeoutMs]. */
    private fun clickAnyOfWhenReady(
        s: AgentAccessibilityService,
        queries: List<String>,
        timeoutMs: Long = 2000
    ): Boolean {
        if (s.clickAnyOf(queries)) return true
        val found = s.waitForAnyText(queries, timeoutMs) { alive() }
        checkAlive()
        return found != null && s.clickAnyOf(queries)
    }

    private fun waitForPackage(pkg: String, timeoutMs: Long = 10000): Boolean {
        val s = AgentAccessibilityService.instance ?: return false
        val found = s.waitForPackage(pkg, timeoutMs) { alive() }
        checkAlive()
        return found
    }

    /**
     * Return to the app a task was in before a confirmation/choice.
     * The user may switch to MACHI (or anywhere) to answer; on "yes"
     * MACHI itself reopens the target app and waits for it, instead
     * of searching for buttons on the wrong screen and telling the
     * user to finish the step (WhatsApp Send bug, 19 Dec 03:21).
     */
    private fun resumeToTaskApp(capturedPkg: String) {
        val s = AgentAccessibilityService.instance ?: return
        val decision = RecoveryLogic.decideConfirmResume(
            capturedPkg, s.currentPackage(), ctx.packageName
        )
        if (decision != RecoveryLogic.ResumeAction.RELAUNCH_TARGET) return
        LogBus.log(
            "Confirm resume: screen changed to ${s.currentPackage()}, " +
                "relaunching $capturedPkg"
        )
        if (AppLauncher.launchByPackage(ctx, capturedPkg)) {
            waitForPackage(capturedPkg, 8000)
            settle(1500, quietMs = 150)
        } else {
            LogBus.log("Confirm resume: relaunch of $capturedPkg failed")
        }
        checkAlive()
    }

    /** Foreground package right now, "" if accessibility is off. */
    private fun foregroundPackage(): String =
        AgentAccessibilityService.instance?.currentPackage().orEmpty()

    /** Ask confirmation by voice AND overlay buttons. Blocks worker thread. */
    private fun confirm(question: String): Boolean {
        val taskPkg = foregroundPackage()
        // Checkpoint before answering wherever the user is: target
        // app + fingerprint + anchors, so resume re-grounds fresh.
        AgentAccessibilityService.instance?.let { svc ->
            val nodes = svc.screenNodes()
            CheckpointStore.save(ctx, Checkpoint(
                taskId = "confirm-${System.currentTimeMillis()}",
                targetPkg = taskPkg,
                pendingAction = question.take(80),
                fingerprint = ScreenFingerprint.of(taskPkg, nodes),
                anchors = SelectorPacks.forPackage(taskPkg)?.anchors
                    ?: emptyList(),
                payload = question.take(120),
                createdMs = System.currentTimeMillis()
            ))
            val (kind, act) = InterruptionClassifier.classify(
                taskPkg, taskPkg, ctx.packageName, nodes
            )
            LogBus.log("Supervisor confirm fp checkpoint, interruption=$kind/$act")
        }
        voice.speak(question)
        val lock = Object()
        // First answer wins; after close (answered / timeout / stop)
        // late overlay taps and late voice results are rejected.
        val gate = SingleAnswerGate<Boolean>()
        main.post {
            confirmUi(question) { choice ->
                if (gate.tryAnswer(choice)) {
                    synchronized(lock) { lock.notifyAll() }
                }
            }
            // Also listen for spoken yes/no once the question has
            // mostly been spoken (short questions confirm faster).
            val listenDelayMs = (900 + question.length * 35L).coerceIn(1200, 4000)
            main.postDelayed({
                // Answered by overlay tap (or stopped) before the
                // delayed listen fired: starting it now would hold
                // the mic floor and swallow the user's next command
                // — including "machi stop" — into a dead callback.
                if (!gate.closed) voice.listen(
                    onResult = { heard ->
                        val yes = CommandParser.isYes(heard)
                        val no = CommandParser.isNo(heard)
                        if ((yes || no) && gate.tryAnswer(yes)) {
                            synchronized(lock) { lock.notifyAll() }
                        }
                    },
                    onError = { /* overlay buttons still available */ },
                    // Never early-commit a confirmation: a partial
                    // like "seri, youtube open pannu vendam" must not
                    // commit as YES before the "vendam" arrives.
                    earlyCommit = false
                )
            }, listenDelayMs)
        }
        var ok = false
        try {
            synchronized(lock) {
                // Monotonic deadline: a wall-clock change (NTP sync,
                // timezone travel) must not stretch or kill the wait.
                val end = SystemClock.elapsedRealtime() + 30000
                while (gate.answer() == null &&
                    SystemClock.elapsedRealtime() < end
                ) {
                    checkAlive()
                    try {
                        lock.wait(500)
                    } catch (_: InterruptedException) {
                        checkAlive()
                    }
                }
            }
            ok = gate.answer() == true
        } finally {
            // Stop/timeout path included: never leave the mic
            // listening into a dead gate or a stale checkpoint.
            gate.close()
            voice.stopListening()
            // Voice-answered/timed-out confirms must not leave the
            // overlay panel up until auto-dismiss.
            OverlayService.dismissConfirm()
            CheckpointStore.clear(ctx)
        }
        checkAlive()
        LogBus.log("Confirm '$question' -> $ok")
        // Answered from MACHI / another screen? Go back to the
        // task's app ourselves before the caller looks for buttons.
        if (ok) resumeToTaskApp(taskPkg)
        return ok
    }

    /**
     * Voice choice among numbered options (contact disambiguation).
     * Accepts "1/2/3", "one/two", "onnu/rendu/moonu", or the name.
     * Returns the 0-based index, or null on timeout/no match.
     */
    private fun listenChoice(question: String, options: List<String>): Int? {
        val taskPkg = foregroundPackage()
        voice.speak(question)
        val lock = Object()
        val gate = SingleAnswerGate<Int>()
        var heardAny = false
        val delayMs = (1200 + question.length * 45L).coerceIn(1600, 7000)
        main.postDelayed({
            // Stopped/timed out before the delayed listen fired:
            // do not start a listen nobody is waiting on (it would
            // swallow the next command, stop phrase included).
            if (!gate.closed) voice.listen(
                onResult = { heard ->
                    val index = parseChoice(heard, options)
                    synchronized(lock) {
                        heardAny = true
                        if (index != null) gate.tryAnswer(index)
                        lock.notifyAll()
                    }
                },
                onError = {
                    synchronized(lock) { heardAny = true; lock.notifyAll() }
                },
                // Choice answers are confirmations too: no early
                // commit on a partial name/number.
                earlyCommit = false
            )
        }, delayMs)
        try {
            synchronized(lock) {
                // Monotonic deadline (wall-clock changes must not
                // stretch or kill the wait).
                val end = SystemClock.elapsedRealtime() + 25000
                while (!heardAny && SystemClock.elapsedRealtime() < end) {
                    checkAlive()
                    try {
                        lock.wait(500)
                    } catch (_: InterruptedException) {
                        checkAlive()
                    }
                }
            }
        } finally {
            gate.close()
            voice.stopListening()
        }
        checkAlive()
        val picked = gate.answer()
        LogBus.log("Voice choice -> $picked of $options")
        if (picked != null) resumeToTaskApp(taskPkg)
        return picked
    }

    private fun parseChoice(heard: String, options: List<String>): Int? {
        val h = heard.lowercase().trim()
        Regex("\\d+").find(h)?.value?.toIntOrNull()?.let { n ->
            if (n in 1..options.size) return n - 1
        }
        val numberWords = listOf(
            listOf("one", "onnu", "ondru", "first", "mudhal"),
            listOf("two", "rendu", "irandu", "second", "rendavadhu"),
            listOf("three", "moonu", "moondru", "third", "moonavadhu"),
            listOf("four", "naalu", "fourth"),
            listOf("five", "anju", "fifth")
        )
        for ((index, words) in numberWords.withIndex()) {
            if (index >= options.size) break
            if (words.any { h == it || h.startsWith("$it ") || h.endsWith(" $it") }) return index
        }
        // Or the user just said the name again. Require a clear margin:
        // options "Arun Kumar"/"Arun Vijay" + heard "Arun" scores both
        // ~0.94 — picking the first would re-guess exactly the
        // ambiguity the question was asked to resolve. No margin =
        // no pick; the caller aborts instead of messaging wrongly.
        val scored = options.withIndex()
            .map { it.index to ContactResolver.score(h, it.value) }
            .sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return null
        val second = scored.getOrNull(1)?.second ?: 0.0
        return if (best.second >= 0.80 && best.second - second >= 0.08) {
            best.first
        } else {
            null
        }
    }

    // ------------------------------------------------------- contact resolve

    private data class ResolvedContact(val name: String, val phone: String?)

    /**
     * Resolve a spoken name against device contacts. AUTO uses the
     * canonical name, ASK makes the user pick by voice, NONE falls back
     * to the raw spoken name (WhatsApp titles can differ from contacts,
     * and permission may be missing). Null = user did not pick: abort.
     */
    private fun resolveContact(spoken: String): ResolvedContact? {
        val cached = speculativeContact?.takeIf {
            it.first == spoken.lowercase() &&
                SystemClock.elapsedRealtime() - speculativeContactAtMs < 15000
        }
        // RESOLVE measures resolution compute only (cache hit shows
        // as ~0, which is the speculative win made visible); the ASK
        // voice-choice wait below is user think-time, not resolve.
        val resolveT0 = System.nanoTime()
        val resolution = if (cached != null) {
            LogBus.log("Contact '$spoken' from speculative partial cache")
            cached.second
        } else try {
            DeviceContacts.resolve(ctx, spoken)
        } catch (e: Exception) {
            Latency.record(Latency.Stage.RESOLVE, System.nanoTime() - resolveT0)
            LogBus.log("Contact resolve failed: ${e.message}")
            return ResolvedContact(spoken, null)
        }
        Latency.record(Latency.Stage.RESOLVE, System.nanoTime() - resolveT0)
        return when (resolution.decision) {
            ContactResolver.Decision.AUTO -> {
                val best = resolution.best!!.candidate
                LogBus.log("Contact '$spoken' -> '${best.displayName}' (auto)")
                ResolvedContact(best.displayName, best.phone)
            }
            ContactResolver.Decision.ASK -> {
                val options = resolution.alternatives
                    .filter { it.score >= 0.55 }.take(4)
                    .ifEmpty { listOfNotNull(resolution.best) }
                // Identical names (two Aruns, or one Arun with two
                // numbers) are indistinguishable by name alone: add
                // the number's last 4 digits so the choice is real.
                val duplicateNames = options
                    .groupBy { it.candidate.displayName.lowercase() }
                    .filterValues { it.size > 1 }.keys
                val names = options.map { opt ->
                    val c = opt.candidate
                    val last4 = ContactResolver.phoneKey(c.phone).takeLast(4)
                    if (c.displayName.lowercase() in duplicateNames &&
                        last4.isNotEmpty()
                    ) {
                        "${c.displayName} $last4"
                    } else {
                        c.displayName
                    }
                }
                val question = buildString {
                    append("Machi, ${names.size} peru match aaguranga: ")
                    names.forEachIndexed { i, name -> append("${i + 1} $name. ") }
                    append("Endha number nu sollu, illa pera sollu")
                }
                val picked = listenChoice(question, names)
                if (picked == null) {
                    voice.speak("Seri machi, yaarunu confirm aagala, anupala")
                    null
                } else {
                    val chosen = options[picked].candidate
                    PrivacyLog.record(ctx, "contact_disambiguated", chosen.displayName)
                    ResolvedContact(chosen.displayName, chosen.phone)
                }
            }
            ContactResolver.Decision.NONE -> ResolvedContact(spoken, null)
        }
    }

    // -------------------------------------------------------------- execute

    /**
     * Gate for steps the top-level hook never saw (routine steps,
     * RepeatLast re-parse): DENY blocks, ASK asks confirmQuestion
     * naming the exact action, entity clarification applies.
     * Multi parts do NOT come through here — the top-level gate
     * question already named every gate-confirm part.
     */
    private fun executeGatedStep(cmd: AgentCommand, routineDepth: Int) {
        val verdict = GovernanceGate.evaluate(cmd)
        if (verdict == GateVerdict.DENY) {
            voice.speak(GovernanceGate.denyText(cmd))
            return
        }
        val question = if (verdict == GateVerdict.ASK) {
            GovernanceGate.confirmQuestion(cmd)
        } else null
        val clarification = Brain.clarification(
            cmd, skipDangerousTapBlock = question != null
        )
        if (clarification != null) {
            voice.speak(clarification)
            return
        }
        if (question != null && !confirm(question)) {
            voice.speak("Seri machi, pannala")
            return
        }
        val previous = gateConfirmedTaps
        if (question != null) {
            gateConfirmedTaps = previous + dangerousTapLabels(cmd)
        }
        try {
            execute(cmd, routineDepth)
        } finally {
            gateConfirmedTaps = previous
        }
    }

    private fun execute(cmd: AgentCommand, routineDepth: Int = 0) {
        checkAlive()
        when (cmd) {
            is AgentCommand.Stop -> stopFromWorker()
            is AgentCommand.Undo -> doUndo()
            is AgentCommand.Back -> {
                svc()?.back()
                pushUndo("back") { false }
                voice.speak("Back poiten")
            }
            is AgentCommand.Home -> {
                svc()?.home()
                pushUndo("home") { false }
                voice.speak("Home")
            }
            is AgentCommand.ScrollDown -> {
                if (svc()?.scrollForward() == true) {
                    pushUndo("scroll down") { AgentAccessibilityService.instance?.scrollBackward() == true }
                }
            }
            is AgentCommand.ScrollUp -> {
                if (svc()?.scrollBackward() == true) {
                    pushUndo("scroll up") { AgentAccessibilityService.instance?.scrollForward() == true }
                }
            }
            is AgentCommand.ScrollUntil -> {
                val s = svc() ?: return
                val found = s.scrollUntil(cmd.text) { alive() }
                checkAlive()
                if (found) {
                    pushUndo("scroll until ${cmd.text}") {
                        AgentAccessibilityService.instance?.scrollBackward() == true
                    }
                    voice.speak("${cmd.text} vandhuruchu machi")
                } else {
                    voice.speak("${cmd.text} scroll panni paathen machi, kidaikala")
                }
            }
            is AgentCommand.ReadScreen -> readScreen()
            is AgentCommand.TapText -> {
                // Defence in depth at the execution point: Brain
                // blocks a dangerous tap only as a top-level
                // command. The same TapText inside a Multi
                // ("youtube open pannu apram send tap pannu"), a
                // routine step or a RepeatLast reaches execute()
                // directly — it must still never fire on voice
                // alone. Internal confirmed flows (WhatsApp Send)
                // tap via clickExactText, not TapText, so they are
                // not double-asked.
                if (Security.isDangerousTapLabel(cmd.text) &&
                    cmd.text.trim().lowercase() !in gateConfirmedTaps &&
                    !confirm(
                        "'${cmd.text}' tap pannava machi? " +
                            "Aama illa nu sollu, illa button press pannu"
                    )
                ) {
                    voice.speak("Seri machi, '${cmd.text}' tap pannala")
                    return
                }
                checkAlive()
                val s = svc() ?: return
                if (s.clickText(cmd.text) || VisionFallback.onTapMiss(s, cmd.text)) {
                    pushUndo("tap ${cmd.text}") {
                        AgentAccessibilityService.instance?.back() == true
                    }
                    settle(1000)
                } else {
                    voice.speak("${cmd.text} screen la illa machi")
                }
            }
            is AgentCommand.TypeText -> {
                if (isSensitive(cmd.text)) {
                    voice.speak("OTP password type panna maaten machi, neeye pannu")
                    return
                }
                val s = svc() ?: return
                val previous = s.findEditable()?.text?.toString().orEmpty()
                    .takeIf { !Security.isSensitive(it) }.orEmpty()
                if (s.typeIntoField(cmd.text)) {
                    pushUndo("type text") {
                        AgentAccessibilityService.instance?.typeIntoField(previous) == true
                    }
                } else {
                    voice.speak("Type panna box illa machi")
                }
            }
            is AgentCommand.OpenApp -> {
                val canonical = AppLauncher.canonicalApp(cmd.appName)
                if (canonical != null &&
                    !AppLauncher.isInstalled(ctx, canonical)
                ) {
                    offerAppChoices(canonical, null, CanonicalAction.OPEN)
                } else {
                    voice.speak("${cmd.appName} open pandren")
                    if (AppLauncher.openApp(ctx, cmd.appName)) {
                        pushUndo("open ${cmd.appName}") {
                            AgentAccessibilityService.instance?.home() == true
                        }
                        settle(2500)
                    } else {
                        offerUnknownAppChoices(cmd.appName)
                    }
                }
            }
            is AgentCommand.WhatsAppMessage -> whatsApp(cmd.contact, cmd.message)
            is AgentCommand.AppTask -> appTask(cmd)
            is AgentCommand.AppFlow -> appFlow(cmd)
            is AgentCommand.ListSkills -> voice.speak(SkillRegistry.spoken())
            is AgentCommand.RepeatLast -> {
                val last = TaskContext.lastUtterance
                // Depth bound, not just the direct self-check: a
                // Multi containing RepeatLast ("youtube open pannu
                // apram marupadiyum pannu") re-parses to itself, so
                // without a bound this recurses until stack overflow,
                // re-running the earlier parts every level.
                if (routineDepth >= 2) {
                    voice.speak("Marupadiyum marupadiyum panna mudiyadhu machi, niruthiten")
                } else if (last.isBlank() ||
                    CommandParser.parse(last) is AgentCommand.RepeatLast
                ) {
                    voice.speak(
                        "Continue panna onnum illa machi. Enna seiyanum " +
                            "nu sollu, example 'YouTube open pannu'"
                    )
                } else {
                    voice.speak("Seri machi, adhaye marupadiyum pandren")
                    executeGatedStep(
                        CommandParser.parse(last), routineDepth + 1
                    )
                }
            }
            is AgentCommand.ModeSwitch -> {
                MemoryManager.setPref(ctx, "mode", cmd.mode.name)
                PrivacyLog.record(ctx, "mode_switch", cmd.mode.display)
                voice.speak(cmd.mode.spoken())
            }
            is AgentCommand.Clarify -> clarify(cmd)
            is AgentCommand.YouTubePlay -> youTubePlay(cmd.query, cmd.recent, cmd.channel)
            is AgentCommand.ZomatoOrder -> zomato(cmd.dish)
            is AgentCommand.ChatGptAsk -> chatGpt(cmd.question)

            is AgentCommand.RoutineSave -> {
                if (routineDepth > 0) {
                    voice.speak("Routine kulla routine save panna mudiyadhu machi")
                } else if (Security.isSensitive(cmd.stepsRaw)) {
                    voice.speak("Adhula sensitive vishayam irukku machi, routine save panna maaten")
                } else if (MemoryManager.saveRoutine(ctx, cmd.name, cmd.stepsRaw)) {
                    pushUndo("save routine ${cmd.name}") {
                        MemoryManager.deleteRoutine(ctx, cmd.name); true
                    }
                    PrivacyLog.record(ctx, "routine_save", cmd.name)
                    voice.speak(
                        "${cmd.name} routine save panniten machi. " +
                            "'routine ${cmd.name} run pannu' nu sonna seiven"
                    )
                } else {
                    voice.speak("Routine save aagala machi")
                }
            }
            is AgentCommand.RoutineRun -> runRoutine(cmd.name, routineDepth)
            is AgentCommand.PrivacyDashboard -> {
                val summary = PrivacyLog.summary(ctx)
                LogBus.log("Privacy dashboard: $summary")
                PrivacyLog.record(ctx, "privacy_dashboard", "local")
                voice.speak(summary.take(600))
            }
            is AgentCommand.HealthCheck -> healthCheck()

            is AgentCommand.Multi -> cmd.parts.forEachIndexed { index, part ->
                checkAlive()
                execute(part, routineDepth)
                if (index < cmd.parts.lastIndex) settle(1200)
            }
            is AgentCommand.CallContact -> callContact(cmd.name)
            is AgentCommand.Reminder -> {
                val at = System.currentTimeMillis() + cmd.minutesFromNow * 60000
                val r = MemoryManager.addReminder(ctx, cmd.text, at)
                PhoneActions.scheduleReminder(ctx, r)
                pushUndo("reminder ${cmd.text}") {
                    MemoryManager.removeReminder(ctx, r.id); true
                }
                voice.speak("Reminder set machi: ${cmd.text}, ${cmd.minutesFromNow} nimisham la")
            }
            is AgentCommand.Timer -> {PhoneActions.timer(ctx,cmd.minutes);voice.speak("${cmd.minutes} nimisham timer set machi")}
            is AgentCommand.OpenWebsite -> {
                PhoneActions.openWebsite(ctx, cmd.url)
                pushUndo("open website") { AgentAccessibilityService.instance?.back() == true }
                voice.speak("Website open pandren")
            }
            is AgentCommand.WebSearch -> {
                LogBus.log("Browser plan: " +
                    BrowserPatterns.plan(cmd.query).joinToString(" -> ") { it.name })
                PhoneActions.webSearch(ctx, cmd.query)
                pushUndo("web search") { AgentAccessibilityService.instance?.back() == true }
                voice.speak("${cmd.query} search pandren")
                settle(2500, quietMs = 200)
                AgentAccessibilityService.instance?.let { dismissSafePopups(it) }
            }
            is AgentCommand.Briefing -> voice.speak(Briefing.briefing(ctx))
            is AgentCommand.Weather -> voice.speak(Briefing.weather(MemoryManager.pref(ctx,"city","Chennai")))
            is AgentCommand.News -> voice.speak(Briefing.news())
            is AgentCommand.PhoneStatus -> voice.speak(PhoneActions.status(ctx)+". "+DeviceLink.laptopStatus(ctx))
            is AgentCommand.ReadNotifications -> {val n=NotificationStore.recent(5)
                voice.speak(if(n.isEmpty())"Notification onnum illa machi, illa permission kudukaala" else n.joinToString(". "))}
            is AgentCommand.MemorySave -> {
                val saved = MemoryManager.remember(ctx, cmd.text)
                if (saved) pushUndo("remember") { MemoryManager.forget(ctx, cmd.text) > 0 }
                voice.speak(if (saved) "Nyabagam vechiten machi" else "Adhu sensitive machi, save panna maaten")
            }
            is AgentCommand.MemoryRecall -> {val f=MemoryManager.facts(ctx);val last=MemoryManager.lastHistory(ctx)
                voice.speak(buildString{if(f.isNotEmpty())append("Nyabagam irukku: "+f.takeLast(5).joinToString(", ")+". ")
                  if(last.isNotBlank())append("Last time ketadhu: $last. ")
                  if(f.isEmpty()&&last.isBlank())append("Onnum save pannala machi")})}
            is AgentCommand.MemoryForget -> {val n=MemoryManager.forget(ctx,cmd.query);voice.speak("$n memory delete panniten machi")}
            is AgentCommand.LaptopCommand -> {
                val risky=Security.isRiskyLaptopCommand(cmd.command)
                if(risky&&!confirm("Laptop la '${cmd.command}' pannava machi? Confirm pannu"))
                    voice.speak("Seri machi, laptop la pannala")
                else voice.speak(DeviceLink.sendToLaptop(ctx,cmd.command,confirmed=risky))}
            is AgentCommand.MediaControl -> {
                PhoneActions.media(ctx, cmd.action)
                val inverse = when (cmd.action) {
                    "volume_up" -> "volume_down"
                    "volume_down" -> "volume_up"
                    "next" -> "previous"
                    "previous" -> "next"
                    "play" -> "pause"
                    "pause" -> "play"
                    else -> null
                }
                if (inverse != null) pushUndo("media ${cmd.action}") {
                    PhoneActions.media(ctx, inverse); true
                }
                voice.speak("Seri machi")
            }
            is AgentCommand.Flashlight -> {
                val ok = PhoneActions.flashlight(ctx, cmd.on)
                if (ok) pushUndo("torch") { PhoneActions.flashlight(ctx, !cmd.on) }
                voice.speak(if (ok) "Torch ${if (cmd.on) "on" else "off"} machi" else "Torch work aagala machi")
            }
            is AgentCommand.OpenSettings -> {
                PhoneActions.settings(ctx, cmd.page)
                pushUndo("open settings") { AgentAccessibilityService.instance?.back() == true }
                voice.speak("Settings open pandren")
            }
            is AgentCommand.ShareText -> {if(confirm("'${cmd.text.take(120)}' share pannava machi? Aama illa nu sollu"))PhoneActions.share(ctx,cmd.text)}
            is AgentCommand.Unknown -> {
                // Never a bare "Puriyala": echo + options + examples.
                voice.speak(CanonicalIntent.unknownClarify(cmd.raw))
            }
        }
    }

    private fun runRoutine(name: String, routineDepth: Int) {
        if (routineDepth >= 2) {
            voice.speak("Routine romba deep aagudhu machi, niruthiten")
            return
        }
        val routines = MemoryManager.routines(ctx)
        val stepsRaw = routines[name]
            ?: routines.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            ?: routines.entries.firstOrNull {
                ContactResolver.normalize(it.key) == ContactResolver.normalize(name)
            }?.value
        if (stepsRaw.isNullOrBlank()) {
            val known = routines.keys.joinToString(", ")
            voice.speak(
                if (known.isEmpty()) "$name routine illa machi, munaadi teach pannu"
                else "$name routine illa machi. Irukkuradhu: $known"
            )
            return
        }
        PrivacyLog.record(ctx, "routine_run", name)
        voice.speak("$name routine start pandren machi")
        val steps = stepsRaw
            .split(Regex("(?i)\\s+(?:apram|then|aduthu)\\s+|\\s*;\\s*|\\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        for ((index, step) in steps.withIndex()) {
            checkAlive()
            val stepCmd = CommandParser.parse(step)
            if (stepCmd is AgentCommand.Unknown) {
                LogBus.log("Routine '$name': puriyadha step '$step', skip")
                continue
            }
            executeGatedStep(stepCmd, routineDepth + 1)
            if (index < steps.lastIndex) settle(1200)
        }
        voice.speak("$name routine mudinjidhu machi")
    }

    private fun healthCheck() {
        val accessibility = AgentAccessibilityService.instance != null
        val mic = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val contacts = DeviceContacts.hasPermission(ctx)
        val overlay = Settings.canDrawOverlays(ctx)
        val routineCount = try {
            MemoryManager.routines(ctx).size
        } catch (_: Exception) {
            0
        }
        val report = buildString {
            append("Health check machi. ")
            append(if (accessibility) "Accessibility on. " else "Accessibility off, on pannu. ")
            append(if (mic) "Mic permission irukku. " else "Mic permission illa. ")
            append(if (contacts) "Contacts permission irukku. " else "Contacts permission illa, peru confirm panna mudiyadhu. ")
            append(if (overlay) "Overlay permission irukku. " else "Overlay permission illa. ")
            append("$routineCount routine save aayirukku. ")
            append(if (accessibility && mic) "Ellam ok machi." else "Mela sonna permission check pannu machi.")
        }
        LogBus.log(report)
        PrivacyLog.record(ctx, "health_check", "local")
        voice.speak(report)
    }

    private fun isSensitive(text: String): Boolean {
        // Union of the local list and Security's (labeled-secret and
        // card-like patterns): typing must fail safe on either.
        val t = text.lowercase()
        return Security.isSensitive(text) ||
            listOf("otp", "password", "pin", "cvv", "card number")
                .any { t.contains(it) }
    }

    private fun readScreen() {
        val s = svc() ?: return
        val texts = s.screenTexts().filter { it.length in 2..120 }.take(12)
        if (texts.isEmpty()) voice.speak("Screen la onnum theriyala machi")
        else voice.speak("Screen la irukku: " + texts.joinToString(", "))
    }

    // ------------------------------------------- canonical app tasks
    // Instagram follow/like, YouTube subscribe/like, generic
    // app+entity+action. Toggle safety: read Following/Subscribed/
    // Liked state BEFORE tapping — tapping again would undo it.
    // Popup/stuck recovery runs before task logic every step, and a
    // missing app offers Play Store / web / cancel, never a dead end.

    private fun clarify(cmd: AgentCommand.Clarify) {
        if (cmd.options.isEmpty()) {
            voice.speak(cmd.question)
            return
        }
        val picked = listenChoice(cmd.question, cmd.options)
        val app = picked?.let { AppLauncher.canonicalApp(cmd.options[it]) }
        val action = cmd.pendingAction
        if (app != null && action != null && !cmd.pendingEntity.isNullOrBlank()) {
            execute(AgentCommand.AppTask(app, cmd.pendingEntity, action))
        } else if (picked != null) {
            voice.speak(
                "Seri machi, ${cmd.options[picked]}. Peru sollu, " +
                    "illa type pannidu, naan continue panren"
            )
        } else {
            voice.speak(
                "Seri machi, task nyabagam vechirukken: '${cmd.heard}'. " +
                    "Eppo venum naalum marupadiyum sollu, illa type pannidu"
            )
        }
    }

    /** App not installed: 1) Play Store 2) web fallback 3) cancel. */
    private fun offerAppChoices(
        app: CanonicalApp,
        entity: String?,
        action: CanonicalAction?
    ) {
        val options = listOf("Play Store install", "Website", "Cancel")
        val picked = listenChoice(
            CanonicalIntent.appMissingQuestion(app, entity), options
        )
        when (picked) {
            0 -> {
                AppLauncher.openPlayStore(ctx, app)
                PrivacyLog.record(ctx, "app_missing_play_store", app.display)
                voice.speak(
                    "Play Store open panniten machi. Install mudinjadhum " +
                        "'${app.display} la ${entity ?: ""} ${action?.tanglish ?: ""} pannu' " +
                        "nu marupadiyum sollu, continue panren"
                )
            }
            1 -> {
                AppLauncher.openUrl(ctx, app.webUrl(entity, action))
                PrivacyLog.record(ctx, "app_missing_web", app.display)
                voice.speak(
                    if (app == CanonicalApp.WHATSAPP)
                        "WhatsApp website open pandren machi, QR login neeye " +
                            "pannanum. Message anupuradhu confirm pannitu dhaan"
                    else "${app.display} website open pandren machi"
                )
            }
            else -> voice.speak("Seri machi, cancel panniten")
        }
    }

    private fun offerUnknownAppChoices(appName: String) {
        val options = listOf("Play Store search", "Google search", "Cancel")
        val picked = listenChoice(
            "Machi, '$appName' app phone la kandupidikka mudiyala. " +
                "1) Play Store la thedava? 2) Google la thedava? " +
                "3) Vendam, cancel pannidu. Number sollu.",
            options
        )
        when (picked) {
            0 -> {
                AppLauncher.openPlayStoreSearch(ctx, appName)
                voice.speak("Play Store la $appName theduren machi")
            }
            1 -> {
                PhoneActions.webSearch(ctx, "$appName app")
                voice.speak("Google la $appName theduren machi")
            }
            else -> voice.speak("Seri machi, cancel panniten")
        }
    }

    /**
     * Popup layer, checked before task logic: dismiss only exact
     * safe labels (Not now/Later/Skip/…), never Allow/Accept/Pay/
     * Subscribe/Delete. Returns false on a login/OTP wall — the
     * user does that step, then says continue.
     */
    private fun dismissSafePopups(s: AgentAccessibilityService): Boolean {
        repeat(3) {
            checkAlive()
            val labels = s.screenTexts()
            if (CanonicalIntent.isLoginWall(labels)) return false
            val dismiss = CanonicalIntent.safeDismissLabel(labels)
                ?: return true
            LogBus.log("Popup dismiss: $dismiss")
            if (!s.clickExactText(dismiss)) return true
            settle(1200, quietMs = 120)
        }
        return true
    }

    /** Left-the-app catch-all: Back once, never reset the task. */
    private fun ensureInApp(
        s: AgentAccessibilityService,
        app: CanonicalApp
    ): Boolean {
        val pkg = s.currentPackage()
        if (pkg.isEmpty() || pkg == app.pkg ||
            pkg.contains("systemui") || pkg.contains("launcher")
        ) return true
        LogBus.log("Left ${app.display} to $pkg, recovering")
        recoverByBack(s, "left ${app.display}")
        return s.currentPackage() == app.pkg
    }

    private fun appTask(cmd: AgentCommand.AppTask) {
        val app = cmd.app
        val entity = cmd.entity?.takeIf { it.isNotBlank() }
        if (!AppLauncher.isInstalled(ctx, app)) {
            offerAppChoices(app, entity, cmd.action)
            return
        }
        val s = svc() ?: return
        voice.speak(
            CanonicalTask(app, entity, cmd.action, confidence = 0.95).echo()
        )
        if (!AppLauncher.launchByPackage(ctx, app.pkg)) {
            offerAppChoices(app, entity, cmd.action)
            return
        }
        waitForPackage(app.pkg, 10000)
        settle(1500, quietMs = 150)
        checkAlive()
        if (!dismissSafePopups(s)) {
            voice.speak(
                "Puriyudhu machi, aana ${app.display} login kekudhu. " +
                    "Neeye login pannidu, mudinjadhum marupadiyum sollu, " +
                    "naan ${cmd.action.tanglish} pannidren"
            )
            return
        }
        ensureInApp(s, app)
        when (app) {
            CanonicalApp.INSTAGRAM -> instagramTask(s, entity, cmd.action)
            CanonicalApp.YOUTUBE -> youTubeSocialTask(s, entity, cmd.action)
            else -> genericAppTask(s, app, entity, cmd.action)
        }
    }

    /**
     * In-app search: tap the Search entry, type the entity into the
     * strict search field only, submit. False = no search field
     * (caller reports with options, never types into a wrong field).
     */
    private fun searchInApp(
        s: AgentAccessibilityService,
        entity: String
    ): Boolean {
        if (!s.hasEditableStrict(listOf("search"))) {
            clickAnyOfWhenReady(
                s,
                listOf("Search", "Search and explore", "Explore",
                    "Search\u2026"),
                2500
            )
            checkAlive()
            s.waitForEditableStrict(listOf("search"), 2500) { alive() }
            checkAlive()
        }
        if (!s.typeIntoFieldStrict(entity, listOf("search"))) return false
        checkAlive()
        settle(900, quietMs = 150)
        checkAlive()
        // Submit: IME search/enter first; if that is unavailable tap
        // the exact suggestion row. Typing alone leaves Instagram on
        // the Explore grid with no results (Virat Kohli bug).
        if (!s.imeEnterStrict(listOf("search"))) {
            s.waitForExactText(entity, 2000) { alive() }
            s.clickExactText(entity)
        }
        checkAlive()
        settle(1500, quietMs = 180)
        checkAlive()
        // Accounts/People tab when the app offers one (Instagram).
        if (s.isExactTextVisible("Accounts")) {
            s.clickExactText("Accounts")
            settle(1500, quietMs = 180)
            checkAlive()
        } else if (s.isExactTextVisible("People")) {
            s.clickExactText("People")
            settle(1200, quietMs = 150)
            checkAlive()
        }
        return true
    }

    /**
     * Open the entity's result row: exact-title text-area tap first
     * (never the avatar), else numbered choice among top matches.
     */
    private fun openEntityResult(
        s: AgentAccessibilityService,
        entity: String
    ): Boolean {
        if (s.waitForExactText(entity, 4000) { alive() }) {
            checkAlive()
            if (s.clickChatRowTextArea(entity, 0)) {
                settle(1800, quietMs = 150)
                checkAlive()
                return true
            }
        }
        checkAlive()
        // Closest matches: labels containing every entity token.
        val tokens = CanonicalIntent.normalize(entity).split(" ")
            .filter { it.length > 1 }
        val candidates = s.screenTexts()
            .filter { label ->
                val n = CanonicalIntent.normalize(label)
                label.length in 2..60 && tokens.isNotEmpty() &&
                    tokens.all { n.contains(it) } &&
                    CanonicalIntent.normalize(label) !=
                        CanonicalIntent.normalize(entity)
            }
            .distinct().take(3)
        if (candidates.isEmpty()) return false
        if (candidates.size == 1) {
            return s.clickChatRowTextArea(candidates[0], 0).also {
                if (it) settle(1800, quietMs = 150)
            }
        }
        val question = buildString {
            append("Machi, ${candidates.size} result theriyudhu: ")
            candidates.forEachIndexed { i, c -> append("${i + 1} $c. ") }
            append("Endha number nu sollu")
        }
        val picked = listenChoice(question, candidates) ?: return false
        val ok = s.clickChatRowTextArea(candidates[picked], 0)
        if (ok) settle(1800, quietMs = 150)
        checkAlive()
        return ok
    }

    /**
     * Toggle-safe follow/subscribe/like (+ explicit undo variants).
     * Already in the desired state -> report, NEVER tap. Undo ->
     * confirm first, then tap through the confirmation sheet.
     * Verifies the state actually changed; one Back-and-retry.
     */
    private fun toggleAction(
        s: AgentAccessibilityService,
        app: CanonicalApp,
        entity: String?,
        action: CanonicalAction
    ): Boolean {
        dismissSafePopups(s)
        val decision = CanonicalIntent.toggleDecision(action, s.screenTexts())
        LogBus.log("Toggle $action on ${app.display}: $decision")
        when (decision) {
            CanonicalIntent.ToggleDecision.ALREADY_DONE -> {
                voice.speak(CanonicalIntent.alreadyDoneText(app, entity, action))
                return true
            }
            CanonicalIntent.ToggleDecision.NOT_FOUND -> {
                voice.speak(
                    "${action.tanglish} button theriyala machi. Screen paathu " +
                        "neeye tap pannidu, illa marupadiyum sollu naan retry panren"
                )
                return false
            }
            CanonicalIntent.ToggleDecision.CONFIRM_UNDO -> {
                val who = entity ?: app.display
                if (!confirm("$who ah ${action.tanglish} pannava machi? Confirm pannu")) {
                    voice.speak("Seri machi, apdiye vechirukken")
                    return true
                }
                checkAlive()
                val tapped = when (action) {
                    CanonicalAction.UNFOLLOW ->
                        s.clickExactAnyOf(listOf("Following", "Requested"))
                    CanonicalAction.UNSUBSCRIBE ->
                        s.clickExactAnyOf(listOf("Subscribed", "Unsubscribe"))
                    else -> s.clickExactAnyOf(listOf("Liked", "Unlike")) ||
                        s.clickText("Unlike")
                }
                if (!tapped) {
                    voice.speak("Button theriyala machi, neeye paathu pannidu")
                    return false
                }
                settle(1500, quietMs = 150)
                checkAlive()
                // Confirmation sheet (Unfollow / Unsubscribe / Remove).
                s.clickExactAnyOf(
                    listOf("Unfollow", "Unsubscribe", "Remove", "Yes, unfollow")
                )
                settle(1500, quietMs = 150)
                checkAlive()
                PrivacyLog.record(ctx, "toggle_undo", "${app.display} $action")
                voice.speak("${action.tanglish} panniten machi")
                return true
            }
            CanonicalIntent.ToggleDecision.TAP -> Unit
        }
        val label = when (action) {
            CanonicalAction.FOLLOW -> "Follow"
            CanonicalAction.SUBSCRIBE -> "Subscribe"
            else -> "Like"
        }
        val tapped = if (action == CanonicalAction.LIKE) {
            s.clickExactText("Like") || s.clickText("Like")
        } else {
            s.clickExactText(label)
        }
        if (!tapped) {
            voice.speak("$label button tap panna mudiyala machi")
            return false
        }
        val verified = s.waitUntil(3500, { alive() }) {
            CanonicalIntent.toggleDecision(action, s.screenTexts()) ==
                CanonicalIntent.ToggleDecision.ALREADY_DONE
        }
        checkAlive()
        if (!verified) {
            // Popup may have eaten the tap: dismiss and re-read once.
            dismissSafePopups(s)
            val now = CanonicalIntent.toggleDecision(action, s.screenTexts())
            if (now != CanonicalIntent.ToggleDecision.ALREADY_DONE) {
                voice.speak(
                    "$label tap panniten machi, aana confirm aagala. " +
                        "Screen paaru, marupadiyum tap panna maaten"
                )
                return false
            }
        }
        PrivacyLog.record(ctx, "toggle", "${app.display} $action")
        pushUndo("${action.tanglish} ${entity ?: app.display}") { false }
        voice.speak(
            when (action) {
                CanonicalAction.FOLLOW ->
                    "${entity ?: app.display} ah follow panniten machi"
                CanonicalAction.SUBSCRIBE ->
                    "${entity ?: app.display} ku subscribe panniten machi"
                else -> "Like panniten machi"
            }
        )
        return true
    }

    private fun instagramTask(
        s: AgentAccessibilityService,
        entity: String?,
        action: CanonicalAction
    ) {
        if (entity == null) {
            voice.speak("Instagram open panniten machi")
            return
        }
        if (!searchInApp(s, entity)) {
            voice.speak(
                "Instagram search box theriyala machi. Neeye search open " +
                    "pannidu, illa marupadiyum sollu retry panren"
            )
            return
        }
        if (!openInstagramProfile(s, entity)) {
            voice.speak(
                "$entity Instagram la kidaikala machi. Peru spelling " +
                    "check panni marupadiyum sollu, illa type pannidu"
            )
            return
        }
        dismissSafePopups(s)
        ensureInApp(s, CanonicalApp.INSTAGRAM)
        when (action) {
            CanonicalAction.SEARCH, CanonicalAction.OPEN ->
                voice.speak("$entity page open panniten machi")
            CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW ->
                toggleAction(s, CanonicalApp.INSTAGRAM, entity, action)
            CanonicalAction.LIKE, CanonicalAction.UNLIKE -> {
                // Like button on profile? No — open the first post,
                // then toggle-safe like. Already-liked never re-taps.
                if (CanonicalIntent.toggleDecision(
                        action, s.screenTexts()
                    ) == CanonicalIntent.ToggleDecision.NOT_FOUND
                ) {
                    if (!openFirstGridPost(s)) {
                        voice.speak(
                            "$entity page la post open panna mudiyala machi, " +
                                "neeye oru post tap pannidu apram 'like pannu' nu sollu"
                        )
                        return
                    }
                }
                toggleAction(s, CanonicalApp.INSTAGRAM, entity, action)
            }
            else -> voice.speak("$entity page open panniten machi")
        }
    }

    /**
     * Open an Instagram profile with recovery: submit search if
     * still on Explore grid, tap Accounts tab, tap exact/verified
     * account row (text area, never avatar), verify profile screen
     * (posts/followers/Follow). Bounded attempts, Back between.
     */
    private fun openInstagramProfile(
        s: AgentAccessibilityService,
        entity: String
    ): Boolean {
        var submitted = true // searchInApp already submitted once
        var accountsTapped = false
        for (attempt in 0..RecoveryLogic.MAX_INSTAGRAM_ATTEMPTS) {
            checkAlive()
            dismissSafePopups(s)
            val state = RecoveryLogic.classifyInstagram(
                s.screenNodes(), entity
            )
            val already = CanonicalIntent.toggleDecision(
                CanonicalAction.FOLLOW, s.screenTexts()
            ) == CanonicalIntent.ToggleDecision.ALREADY_DONE &&
                state == RecoveryLogic.InstagramScreen.PROFILE
            val action = RecoveryLogic.decideInstagram(
                state, attempt, submitted, accountsTapped, already
            )
            LogBus.log("Instagram state=$state attempt=$attempt action=$action")
            when (action) {
                RecoveryLogic.InstagramAction.DONE,
                RecoveryLogic.InstagramAction.TAP_FOLLOW -> return true
                RecoveryLogic.InstagramAction.GIVE_UP -> return false
                RecoveryLogic.InstagramAction.SUBMIT_SEARCH -> {
                    if (!s.imeEnterStrict(listOf("search"))) {
                        s.clickExactText(entity)
                    }
                    submitted = true
                    settle(1500, quietMs = 180)
                }
                RecoveryLogic.InstagramAction.TAP_ACCOUNTS -> {
                    accountsTapped = s.clickExactText("Accounts") ||
                        s.clickExactText("People")
                    if (!accountsTapped) {
                        // No tab: submit again / scroll results.
                        if (!submitted) {
                            s.imeEnterStrict(listOf("search"))
                            submitted = true
                        } else {
                            s.scrollForward()
                        }
                    }
                    settle(1500, quietMs = 180)
                }
                RecoveryLogic.InstagramAction.TAP_ROW -> {
                    val rows = RecoveryLogic.rankInstagramRows(
                        s.screenNodes(), entity, s.screenWidthPx()
                    )
                    LogBus.log(
                        "Instagram rows: ${rows.map { it.label }.take(4)}"
                    )
                    var opened = false
                    for (row in rows.take(3)) {
                        checkAlive()
                        val (x, y) = RecoveryLogic.chatRowTapPoint(
                            row, s.screenWidthPx(), attempt
                        )
                        if (s.tapAt(x, y)) {
                            settle(2000, quietMs = 180)
                            checkAlive()
                            dismissSafePopups(s)
                            if (RecoveryLogic.classifyInstagram(
                                    s.screenNodes(), entity
                                ) == RecoveryLogic.InstagramScreen.PROFILE
                            ) { opened = true; break }
                            // Wrong row/screen: back to results.
                            recoverByBack(s, "instagram wrong row")
                        }
                    }
                    if (opened) return true
                    if (rows.isEmpty()) {
                        // Results may be below fold / not submitted.
                        if (!accountsTapped &&
                            s.isExactTextVisible("Accounts")
                        ) {
                            accountsTapped = s.clickExactText("Accounts")
                        } else {
                            s.scrollForward()
                        }
                        settle(1300, quietMs = 150)
                    }
                }
                RecoveryLogic.InstagramAction.BACK_AND_RETRY ->
                    recoverByBack(s, "instagram $state")
            }
        }
        return RecoveryLogic.classifyInstagram(s.screenNodes(), entity) ==
            RecoveryLogic.InstagramScreen.PROFILE
    }

    /** Tap the first large square grid post below the profile header. */
    private fun openFirstGridPost(s: AgentAccessibilityService): Boolean {
        val width = s.screenWidthPx()
        val post = s.screenNodes()
            .filter { node ->
                node.clickable && !node.editable &&
                    node.width >= width * 0.28 &&
                    node.height >= width * 0.28 &&
                    node.top > width * 0.45 &&
                    !RecoveryLogic.isAvatarLike(node, width)
            }
            .sortedWith(compareBy({ it.top }, { it.left }))
            .firstOrNull() ?: return false
        LogBus.log("Tap first grid post at (${post.centerX},${post.centerY})")
        if (!s.tapAt(post.centerX.toFloat(), post.centerY.toFloat())) {
            return false
        }
        settle(2000, quietMs = 150)
        checkAlive()
        dismissSafePopups(s)
        return CanonicalIntent.toggleDecision(
            CanonicalAction.LIKE, s.screenTexts()
        ) != CanonicalIntent.ToggleDecision.NOT_FOUND
    }

    private fun youTubeSocialTask(
        s: AgentAccessibilityService,
        entity: String?,
        action: CanonicalAction
    ) {
        if (entity == null) {
            voice.speak("YouTube open panniten machi")
            return
        }
        if (!searchInApp(s, entity)) {
            voice.speak("YouTube search box theriyala machi, marupadiyum sollu")
            return
        }
        // Submit the search (IME enter, else exact suggestion tap).
        if (!s.imeEnterStrict(listOf("search"))) {
            s.waitForExactText(entity, 2500) { alive() }
            s.clickExactText(entity)
        }
        checkAlive()
        s.waitForAnyText(
            listOf("Filters", "All", "Videos", "View channel", entity),
            5000
        ) { alive() }
        checkAlive()
        settle(1200, quietMs = 150)
        checkAlive()
        dismissSafePopups(s)
        when (action) {
            CanonicalAction.SEARCH, CanonicalAction.OPEN ->
                voice.speak("$entity YouTube la thediten machi")
            CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE,
            CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW -> {
                val subscribeAction =
                    if (action == CanonicalAction.UNFOLLOW ||
                        action == CanonicalAction.UNSUBSCRIBE
                    ) CanonicalAction.UNSUBSCRIBE
                    else CanonicalAction.SUBSCRIBE
                // Open the channel page first so the Subscribe state
                // read belongs to THIS channel, not a results card.
                val opened = s.clickExactText("View channel") ||
                    (s.waitForExactText(entity, 3000) { alive() } &&
                        s.clickChatRowTextArea(entity, 0))
                checkAlive()
                if (opened) {
                    settle(2000, quietMs = 150)
                    checkAlive()
                    dismissSafePopups(s)
                }
                toggleAction(s, CanonicalApp.YOUTUBE, entity, subscribeAction)
            }
            CanonicalAction.LIKE, CanonicalAction.UNLIKE -> {
                // Play the first video, then toggle-safe like.
                if (!playYouTubeWithRecovery(s, entity, channel = false)) {
                    voice.speak(
                        "Video play panna mudiyala machi, screen paathu " +
                            "select pannu apram 'like pannu' nu sollu"
                    )
                    return
                }
                settle(1500, quietMs = 150)
                checkAlive()
                dismissSafePopups(s)
                toggleAction(s, CanonicalApp.YOUTUBE, entity, action)
            }
            else -> voice.speak("$entity YouTube la thediten machi")
        }
    }

    private fun genericAppTask(
        s: AgentAccessibilityService,
        app: CanonicalApp,
        entity: String?,
        action: CanonicalAction
    ) {
        if (entity == null) {
            voice.speak("${app.display} open panniten machi")
            return
        }
        if (!searchInApp(s, entity)) {
            voice.speak(
                "${app.display} open panniten machi, search box theriyala. " +
                    "Neeye $entity thedidu, illa marupadiyum sollu"
            )
            return
        }
        if (!s.imeEnterStrict(listOf("search"))) {
            s.waitForExactText(entity, 2000) { alive() }
            s.clickExactText(entity)
        }
        checkAlive()
        settle(1800, quietMs = 150)
        checkAlive()
        dismissSafePopups(s)
        ensureInApp(s, app)
        when (action) {
            CanonicalAction.SEARCH ->
                voice.speak("${app.display} la $entity thediten machi")
            CanonicalAction.OPEN, CanonicalAction.PLAY -> {
                if (openEntityResult(s, entity)) {
                    voice.speak("$entity open panniten machi")
                } else {
                    voice.speak(
                        "$entity results vandhirukku machi, screen paathu " +
                            "select pannu, illa number sollu"
                    )
                }
            }
            CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW,
            CanonicalAction.LIKE, CanonicalAction.UNLIKE,
            CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE -> {
                openEntityResult(s, entity)
                dismissSafePopups(s)
                toggleAction(s, app, entity, action)
            }
            else -> voice.speak("${app.display} la $entity thediten machi")
        }
    }

    // ------------------------------------------------------------- call
    // Resolve contact/number, confirm once, then MACHI places the
    // call itself: ACTION_CALL with CALL_PHONE permission, else
    // dialer + automatic call-button tap. Never "neeye press pannu".

    private fun callContact(spoken: String) {
        val directNumber = spoken.takeIf { CallLogic.isCallableNumber(it) }
        val resolved = if (directNumber != null) {
            ResolvedContact(directNumber, directNumber)
        } else {
            resolveContact(spoken) ?: return
        }
        val number = resolved.phone?.takeIf { CallLogic.isCallableNumber(it) }
            ?: spoken.takeIf { CallLogic.isCallableNumber(it) }
        if (number == null) {
            voice.speak(
                "${resolved.name} oda number kidaikala machi. Contacts " +
                    "permission kuduthirukkiya nu paaru, illa number-a " +
                    "full-a sollu, naan call panren"
            )
            return
        }
        if (!confirm(
                "${resolved.name} ku ${CallLogic.masked(number)} number ku " +
                    "call pannava machi? Aama illa nu sollu"
            )
        ) {
            voice.speak("Seri machi, call pannala")
            return
        }
        checkAlive()
        when (PhoneActions.callNumber(ctx, number)) {
            CallLogic.CallPlan.DIRECT_CALL -> {
                PrivacyLog.record(ctx, "call_direct", resolved.name)
                voice.speak("${resolved.name} ku call pandren machi")
            }
            CallLogic.CallPlan.DIAL_AND_TAP -> {
                // No CALL_PHONE permission: dialer is open with the
                // number filled — tap the call button automatically.
                settle(2000, quietMs = 150)
                checkAlive()
                val s = AgentAccessibilityService.instance
                val tapped = s != null && tapDialCallButton(s)
                if (tapped) {
                    settle(2000, quietMs = 200)
                    checkAlive()
                    PrivacyLog.record(ctx, "call_dialer_tap", resolved.name)
                    voice.speak("${resolved.name} ku call pandren machi")
                } else {
                    voice.speak(
                        "Call permission illa machi, adhaan direct-a call " +
                            "panna mudiyala. App settings la Phone " +
                            "permission on pannidu, apram marupadiyum " +
                            "'${resolved.name} ku call pannu' nu sollu"
                    )
                }
            }
            CallLogic.CallPlan.NO_NUMBER ->
                voice.speak("Call panna mudiyala machi, number check panni sollu")
        }
        pushUndo("call ${resolved.name}") {
            AgentAccessibilityService.instance?.back() == true
        }
    }

    /** Tap the dialer's call button (label/desc/id, else bottom FAB). */
    private fun tapDialCallButton(s: AgentAccessibilityService): Boolean {
        repeat(3) { attempt ->
            checkAlive()
            // Only auto-tap inside a dialer. If ACTION_DIAL landed in
            // a chooser / another app, a labelled "call" node or an
            // unlabelled FAB there is not ours to press.
            val pkg = s.currentPackage().lowercase()
            if (!listOf("dialer", "contacts", "phone", "telecom")
                    .any { pkg.contains(it) }
            ) {
                LogBus.log("Dial auto-tap refused: foreground is $pkg")
                settle(1200, quietMs = 150)
                return@repeat
            }
            val nodes = s.screenNodes().filter { !it.editable }
            val button = nodes.filter { node ->
                CallLogic.isCallButton(node.label, node.desc, node.resourceId)
            }.sortedWith(
                compareByDescending<RecoveryLogic.ScreenNode> { it.clickable }
                    .thenByDescending { it.centerY }
            ).firstOrNull()
            if (button != null) {
                LogBus.log(
                    "Auto-tap dial call button at " +
                        "(${button.centerX},${button.centerY}) attempt $attempt"
                )
                if (s.tapAt(button.centerX.toFloat(), button.centerY.toFloat())) {
                    return true
                }
            }
            // Unlabelled round FAB bottom-centre/right = call button.
            val width = s.screenWidthPx()
            val fab = nodes.filter { node ->
                node.clickable && node.label.isBlank() && node.desc.isBlank() &&
                    node.width in (width * 0.10).toInt()..(width * 0.32).toInt() &&
                    node.height in (width * 0.10).toInt()..(width * 0.32).toInt() &&
                    node.centerX > width * 0.35
            }.maxByOrNull { it.centerY }
            if (fab != null &&
                s.tapAt(fab.centerX.toFloat(), fab.centerY.toFloat())
            ) {
                LogBus.log("Auto-tap dial FAB at (${fab.centerX},${fab.centerY})")
                return true
            }
            settle(1200, quietMs = 150)
        }
        return false
    }

    // -------------------------------------- generic multi-step flow
    // Open app -> tap plus/new/compose/search icon -> type text, or
    // open app -> read recent mail/notes aloud. Common-sense Notes
    // and Gmail handling; any app name resolves by launcher label.

    private fun appFlow(cmd: AgentCommand.AppFlow) {
        val names = when (cmd.appName.lowercase()) {
            "notes" -> listOf("Notes", "Keep", "Google Keep", "Note")
            "keep" -> listOf("Keep", "Google Keep", "Notes")
            "gmail" -> listOf("Gmail")
            else -> listOf(cmd.appName)
        }
        voice.speak("${cmd.appName} open pandren machi")
        val launched = names.any { AppLauncher.openApp(ctx, it) }
        if (!launched) {
            val canonical = AppLauncher.canonicalApp(cmd.appName)
            if (canonical != null) {
                offerAppChoices(canonical, cmd.typeText, CanonicalAction.OPEN)
            } else {
                offerUnknownAppChoices(cmd.appName)
            }
            return
        }
        pushUndo("open ${cmd.appName}") {
            AgentAccessibilityService.instance?.home() == true
        }
        settle(2500, quietMs = 150)
        checkAlive()
        val s = svc() ?: return
        if (!dismissSafePopups(s)) {
            voice.speak(
                "${cmd.appName} login kekudhu machi. Neeye login pannidu, " +
                    "mudinjadhum marupadiyum sollu, continue panren"
            )
            return
        }
        if (cmd.readRecent) {
            readRecentScreen(s, cmd.appName)
            return
        }
        if (cmd.tapTarget != null) {
            // Same execution-point guard as TapText: a dangerous
            // icon target (send/order/pay…) needs confirmation,
            // however the AppFlow was produced (parser or LLM).
            if (Security.isDangerousTapLabel(cmd.tapTarget) &&
                cmd.tapTarget.trim().lowercase() !in gateConfirmedTaps &&
                !confirm(
                    "'${cmd.tapTarget}' tap pannava machi? " +
                        "Aama illa nu sollu, illa button press pannu"
                )
            ) {
                voice.speak("Seri machi, '${cmd.tapTarget}' tap pannala")
                return
            }
            checkAlive()
            if (clickIcon(s, cmd.tapTarget)) {
                settle(1800, quietMs = 150)
                checkAlive()
                dismissSafePopups(s)
            } else if (cmd.typeText == null) {
                voice.speak(
                    "${cmd.tapTarget} icon theriyala machi. Screen paathu " +
                        "neeye tap pannidu, illa marupadiyum sollu retry panren"
                )
                return
            } else {
                LogBus.log("Icon '${cmd.tapTarget}' not found, trying type anyway")
            }
        }
        val text = cmd.typeText ?: run {
            voice.speak("${cmd.appName} ready machi")
            return
        }
        if (isSensitive(text)) {
            voice.speak("OTP password type panna maaten machi, neeye pannu")
            return
        }
        s.waitForEditable(null, 3000) { alive() }
        checkAlive()
        if (s.typeIntoField(text)) {
            pushUndo("type in ${cmd.appName}") {
                AgentAccessibilityService.instance?.typeIntoField("") == true
            }
            PrivacyLog.record(ctx, "app_flow_type", cmd.appName)
            voice.speak("${cmd.appName} la '$text' type panniten machi")
        } else {
            voice.speak(
                "Type panna box theriyala machi. Plus/new icon neeye tap " +
                    "pannidu, apram marupadiyum sollu, naan type panren"
            )
        }
    }

    /**
     * Tap a described icon/button by label/description/resource-id
     * synonyms (plus = New note/Create/Compose/FAB…). FAB fallback:
     * an unlabelled clickable square in the bottom-right is the
     * plus button in Notes/Gmail-style apps.
     */
    private fun clickIcon(
        s: AgentAccessibilityService,
        target: String
    ): Boolean {
        val hints = when (target.lowercase()) {
            "plus", "+", "add", "new", "new note", "create" -> listOf(
                "new note", "create note", "add note", "take a note",
                "compose", "create", "new", "add", "plus"
            )
            "compose" -> listOf("compose", "new mail", "new", "create")
            "search" -> listOf("search")
            "edit", "pencil" -> listOf("edit", "pencil", "write")
            else -> listOf(target.lowercase())
        }
        val idHints = listOf(
            "fab", "compose", "create", "add_note", "new_note",
            "btn_add", "add_button", "floating"
        )
        val width = s.screenWidthPx()
        val nodes = s.screenNodes().filter { !it.editable }
        val labelled = nodes.filter { node ->
            hints.any { hint ->
                node.normLabel == hint || node.normDesc == hint ||
                    node.normLabel.startsWith("$hint ") ||
                    node.normDesc.startsWith("$hint ")
            } || (target.lowercase() in setOf(
                "plus", "+", "add", "new", "new note", "create", "compose"
            ) && idHints.any { node.normId.contains(it) })
        }.sortedWith(
            compareByDescending<RecoveryLogic.ScreenNode> { it.clickable }
                .thenByDescending { it.centerY }
                .thenByDescending { it.centerX }
        )
        for (node in labelled) {
            LogBus.log(
                "Tap icon '$target' -> '${node.label.ifEmpty { node.desc }}' " +
                    "at (${node.centerX},${node.centerY})"
            )
            if (s.tapAt(node.centerX.toFloat(), node.centerY.toFloat())) {
                return true
            }
        }
        if (target.lowercase() in setOf(
                "plus", "+", "add", "new", "new note", "create", "compose"
            )
        ) {
            val fab = nodes.filter { node ->
                node.clickable && node.label.isBlank() && node.desc.isBlank() &&
                    node.width in (width * 0.10).toInt()..(width * 0.30).toInt() &&
                    node.height in (width * 0.10).toInt()..(width * 0.30).toInt() &&
                    node.centerX > width * 0.65
            }.maxByOrNull { it.centerY }
            if (fab != null) {
                LogBus.log("Tap FAB fallback at (${fab.centerX},${fab.centerY})")
                return s.tapAt(fab.centerX.toFloat(), fab.centerY.toFloat())
            }
        }
        LogBus.log("Icon '$target' not found")
        return false
    }

    /**
     * Read/summarize what's on screen (recent Gmail / notes):
     * sender/subject/snippet lines, UI chrome filtered out.
     */
    private fun readRecentScreen(
        s: AgentAccessibilityService,
        appName: String
    ) {
        settle(1500, quietMs = 200)
        checkAlive()
        dismissSafePopups(s)
        val chrome = setOf(
            "search", "search mail", "inbox", "compose", "primary",
            "promotions", "social", "updates", "forums", "starred",
            "snoozed", "sent", "drafts", "spam", "trash", "all mail",
            "notes", "reminders", "archive", "labels", "settings",
            "help", "more", "back", "menu", "navigation drawer",
            "open navigation drawer", "new note", "take a note",
            "search your notes", "search in mail", "meet", "chat",
            "unread", "important", "snooze", "delete", "mark as read"
        )
        val lines = s.screenTexts()
            .map { it.trim() }
            .filter { line ->
                line.length >= 3 &&
                    CanonicalIntent.normalize(line) !in chrome &&
                    !line.startsWith("http") &&
                    !Security.isSensitive(line)
            }
            .distinct()
            .take(14)
        if (lines.isEmpty()) {
            voice.speak(
                "$appName open panniten machi, aana recent item onnum " +
                    "theriyala. Screen paaru, illa scroll panni marupadiyum " +
                    "'recent enna irukku sollu' nu kelu"
            )
            return
        }
        PrivacyLog.record(ctx, "read_recent", appName)
        val summary = lines.joinToString(". ").take(700)
        LogBus.log("Recent $appName: $summary")
        voice.speak(
            if (appName == "Gmail")
                "Recent mail paathuten machi: $summary. " +
                    "Edhavadhu mail open panna va?"
            else "$appName la recent-a irukkuradhu machi: $summary"
        )
    }

    // ---------------------------------------------------------------- WhatsApp
    // Field hints are strict: the contact goes only into a search
    // field, the message only into the chat message box. A hinted
    // type must fail rather than fall back to whatever field is
    // focused — that fallback typed "hi nu" into WhatsApp search
    // when the chat had not opened yet.
    private val whatsAppSearchHints = listOf("search")
    private val whatsAppMessageHints = listOf("message", "entry")

    private fun whatsApp(spokenContact: String, message: String) {
        val s = svc() ?: return
        val resolved = resolveContact(spokenContact) ?: return
        val contact = resolved.name
        voice.speak("WhatsApp la $contact ku message ready pandren")
        if (!AppLauncher.openApp(ctx, "WhatsApp")) {
            offerAppChoices(CanonicalApp.WHATSAPP, contact, CanonicalAction.MESSAGE); return
        }
        waitForPackage("com.whatsapp", 10000)
        // Proceed the moment a popup or the search entry exists,
        // instead of waiting for the whole screen to go quiet.
        s.waitForAnyText(
            listOf("Not now", "Later", "Skip", "Continue",
                "Search", "Search\u2026", "Ask Meta AI or Search"),
            3000
        ) { alive() }
        checkAlive()
        // Dismiss common popups (exact labels only, never a chat row
        // or message snippet that merely contains the word).
        s.clickExactAnyOf(listOf("Not now", "Later", "Skip", "Continue"))
        checkAlive()

        if (!openWhatsAppChat(s, contact)) return
        checkAlive()

        // Chat must actually be open: a strict message box has to
        // exist before the message is typed anywhere. If we are
        // still on search / chat list, stop — never type the
        // message into the search field.
        if (!s.waitForEditableStrict(whatsAppMessageHints, 3000) { alive() }) {
            voice.speak("$contact chat open aagala machi, message type pannala")
            return
        }
        checkAlive()
        if (!s.typeIntoFieldStrict(message, whatsAppMessageHints)) {
            voice.speak("Message box illa machi")
            return
        }
        pushUndo("WhatsApp draft") {
            AgentAccessibilityService.instance
                ?.typeIntoFieldStrict("", whatsAppMessageHints) == true
        }
        if (!confirm("$contact ku '$message' anupava machi? Aama illa nu sollu, illa button press pannu")) {
            voice.speak("Seri machi, anupala. Message box la irukku, neeye paathu anupu")
            return
        }
        checkAlive()
        val sent = sendWhatsAppMessage(s, contact, message)
        if (sent) {
            PrivacyLog.record(ctx, "whatsapp_send", "WhatsApp")
            pushUndo("WhatsApp message to $contact") { false } // cannot unsend
            voice.speak("Anupitachu machi")
        } else {
            // Honest failure after bounded recovery — but the draft
            // stays in the chat and WhatsApp is left in front; MACHI
            // never just says "neeye send pannu" and walks away.
            AppLauncher.launchByPackage(ctx, "com.whatsapp")
            voice.speak(
                "$contact chat la message ready-a irukku machi, " +
                    "send button kandupudikka mudiyala. WhatsApp open " +
                    "panniten, screen paaru"
            )
        }
    }

    /**
     * Actually send a confirmed WhatsApp message, recovering from
     * screen changes: if the user answered the confirmation from
     * MACHI/another app, relaunch WhatsApp; if the chat was lost,
     * reopen it; if the draft vanished, retype the confirmed text;
     * then tap the exact Send button and verify the draft cleared.
     * Bounded attempts — never stuck, never "neeye press pannu".
     */
    private fun sendWhatsAppMessage(
        s: AgentAccessibilityService,
        contact: String,
        message: String
    ): Boolean {
        for (attempt in 0 until RecoveryLogic.MAX_SEND_ATTEMPTS) {
            checkAlive()
            val foreground = s.currentPackage() == "com.whatsapp"
            val state = if (foreground) s.whatsAppScreenState(contact)
                else RecoveryLogic.WhatsAppScreen.UNKNOWN
            val draft = if (foreground) s.draftTextStrict(whatsAppMessageHints)
                else null
            // Exact draft only: a longer draft merely containing the
            // confirmed text would send words the user never confirmed.
            val draftPresent = draft != null &&
                draft.trim() == message.trim()
            val sendVisible = foreground &&
                (s.isExactTextVisible("Send") ||
                    s.isExactTextVisible("Send message"))
            val action = RecoveryLogic.decideWhatsAppSend(
                state, attempt, foreground, draftPresent, sendVisible
            )
            LogBus.log(
                "WhatsApp send attempt=$attempt fg=$foreground state=$state " +
                    "draft=$draftPresent send=$sendVisible -> $action"
            )
            when (action) {
                RecoveryLogic.SendAction.TAP_SEND -> {
                    // Exact Send button only — a message bubble
                    // containing "send" must never be tapped.
                    val tapped = s.waitForExactText("Send", 2000) { alive() } &&
                        s.clickExactAnyOf(listOf("Send", "Send message"))
                    if (tapped) {
                        settle(1500, quietMs = 150)
                        val after = s.draftTextStrict(whatsAppMessageHints)
                        if (after.isNullOrBlank() || after != message) {
                            return true
                        }
                        LogBus.log("Send tapped but draft still present, retrying")
                    }
                }
                RecoveryLogic.SendAction.RETYPE_DRAFT -> {
                    if (s.typeIntoFieldStrict(message, whatsAppMessageHints)) {
                        settle(1200, quietMs = 120)
                    }
                }
                RecoveryLogic.SendAction.REOPEN_CHAT -> {
                    if (!openWhatsAppChat(s, contact)) return false
                    if (!s.waitForEditableStrict(whatsAppMessageHints, 3000) { alive() }) {
                        return false
                    }
                }
                RecoveryLogic.SendAction.RELAUNCH_APP -> {
                    voice.speak("WhatsApp ku thirumba poren machi")
                    if (!AppLauncher.launchByPackage(ctx, "com.whatsapp")) {
                        return false
                    }
                    waitForPackage("com.whatsapp", 8000)
                    settle(1800, quietMs = 180)
                }
                RecoveryLogic.SendAction.BACK_AND_RETRY ->
                    recoverByBack(s, "send step state=$state")
                RecoveryLogic.SendAction.GIVE_UP -> return false
            }
        }
        return false
    }

    /** Back out of a wrong screen/popup and let the tree settle. */
    private fun recoverByBack(s: AgentAccessibilityService, reason: String) {
        LogBus.log("Self-recovery: Back ($reason)")
        s.back()
        checkAlive()
        settle(1500, quietMs = 120)
        checkAlive()
    }

    /**
     * Open [contact]'s chat with self-recovery. Search the contact
     * name only, tap the chat row's TEXT AREA (never the avatar —
     * that opens the profile-photo popup, screenshot 19 Dec 02:59),
     * then VERIFY the chat actually opened. Profile popup -> tap its
     * message icon, or Back automatically and retry a different tap
     * point. Wrong/unknown screen -> Back and retry. Bounded
     * attempts: it reports failure instead of sitting stuck.
     * Returns false (after speaking) if the chat could not be opened;
     * the caller must not type the message in that case.
     */
    private fun openWhatsAppChat(
        s: AgentAccessibilityService,
        contact: String
    ): Boolean {
        var announcedRecovery = false
        for (attempt in 0..RecoveryLogic.MAX_CHAT_ATTEMPTS) {
            checkAlive()
            val state = s.whatsAppScreenState(contact)
            LogBus.log("WhatsApp state=$state attempt=$attempt contact=$contact")
            when (RecoveryLogic.decideWhatsApp(
                state, attempt, s.hasPopupMessageAction()
            )) {
                RecoveryLogic.NextAction.DONE -> return true
                RecoveryLogic.NextAction.GIVE_UP -> break
                RecoveryLogic.NextAction.TAP_POPUP_MESSAGE -> {
                    if (!announcedRecovery) {
                        voice.speak("Profile popup vandhudhu machi, recover pandren")
                        announcedRecovery = true
                    }
                    if (s.clickPopupMessageAction() &&
                        waitWhatsAppChat(s, contact, 3000)
                    ) return true
                    // Message icon did not open the chat: next loop
                    // sees the popup again and backs out instead.
                    continue
                }
                RecoveryLogic.NextAction.BACK_AND_RETRY -> {
                    if (!announcedRecovery) {
                        voice.speak("Popup la maatikichu machi, back poi retry pandren")
                        announcedRecovery = true
                    }
                    recoverByBack(s, "whatsapp $state attempt $attempt")
                    continue
                }
                RecoveryLogic.NextAction.RETRY_TEXT_TAP -> Unit // below
            }

            // Search-results / chat-list: make sure the contact is in
            // the search field (strict — never the message box), then
            // tap the row text area and verify.
            if (!ensureWhatsAppSearch(s, contact)) {
                // No search field and no visible row: maybe a dialog
                // is in the way. Back once and retry, else report.
                if (attempt < RecoveryLogic.MAX_CHAT_ATTEMPTS - 1) {
                    recoverByBack(s, "whatsapp no search field")
                    continue
                }
                break
            }
            checkAlive()
            val waitMs = if (attempt == 0) 6000L else 3000L
            if (!s.waitForExactText(contact, waitMs) { alive() }) {
                checkAlive()
                LogBus.log("WhatsApp exact row '$contact' not visible, attempt $attempt")
                continue
            }
            checkAlive()
            // Two exact-name rows on screen: tapping either is a
            // guess between two people. Fail safe and let the user
            // open the right chat; re-issuing then finds it open.
            if (s.hasAmbiguousChatRows(contact)) {
                voice.speak(
                    "Machi, $contact nu rendu peru theriyuranga. " +
                        "Correct chat-a neeye open pannidu, apram " +
                        "marupadiyum sollu, naan anupidren"
                )
                return false
            }
            if (!s.clickChatRowTextArea(contact, attempt)) {
                LogBus.log("WhatsApp row text tap failed, attempt $attempt")
                continue
            }
            checkAlive()
            // Verify: chat open, or popup (handled next loop), or
            // still on results (retry with a shifted tap point).
            if (waitWhatsAppChat(s, contact, 3000)) return true
            checkAlive()
            val after = s.whatsAppScreenState(contact)
            LogBus.log("WhatsApp after row tap state=$after attempt=$attempt")
            if (after == RecoveryLogic.WhatsAppScreen.UNKNOWN) {
                // Chat may be open under a header variant we missed;
                // log the header so the next fix is exact, and give
                // the composer a moment before deciding it is wrong.
                LogBus.log("WhatsApp header nodes: ${s.headerDebugLine()}")
                if (s.waitForEditableStrict(whatsAppMessageHints, 1500) { alive() } &&
                    s.whatsAppScreenState(contact) ==
                    RecoveryLogic.WhatsAppScreen.CHAT_OPEN
                ) return true
            }
            if (after == RecoveryLogic.WhatsAppScreen.CHAT_OPEN) return true
            // PROFILE_POPUP / SEARCH_RESULTS / UNKNOWN all loop back
            // into decideWhatsApp above — never stuck on the popup.
        }
        // Last check before reporting: recovery may have landed us
        // in the chat on the final attempt.
        if (s.whatsAppScreenState(contact) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN
        ) return true
        // Never leave the user staring at the popup we opened.
        if (s.whatsAppScreenState(contact) ==
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP
        ) {
            recoverByBack(s, "whatsapp giving up, close popup")
        }
        voice.speak("$contact chat open panna mudiyala machi, peru correct-a sollu")
        return false
    }

    /** Wait until the chat is verifiably open (message box + title). */
    private fun waitWhatsAppChat(
        s: AgentAccessibilityService,
        contact: String,
        timeoutMs: Long
    ): Boolean {
        val ok = s.waitUntil(timeoutMs, { alive() }) {
            s.whatsAppScreenState(contact) ==
                RecoveryLogic.WhatsAppScreen.CHAT_OPEN ||
                s.whatsAppScreenState(contact) ==
                RecoveryLogic.WhatsAppScreen.PROFILE_POPUP
        }
        checkAlive()
        return ok && s.whatsAppScreenState(contact) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN
    }

    /**
     * Contact name into the WhatsApp search field only. Opens search
     * first if needed. False when there is no search field and the
     * chat row is not already visible in the list.
     */
    private fun ensureWhatsAppSearch(
        s: AgentAccessibilityService,
        contact: String
    ): Boolean {
        if (!s.hasEditableStrict(whatsAppSearchHints)) {
            clickAnyOfWhenReady(
                s, listOf("Search", "Search\u2026", "Ask Meta AI or Search"), 2000
            )
            checkAlive()
            s.waitForEditableStrict(whatsAppSearchHints, 2000) { alive() }
            checkAlive()
        }
        if (s.typeIntoFieldStrict(contact, whatsAppSearchHints)) return true
        // No search field: row already visible in the chat list is
        // enough for the text-area tap that follows.
        return s.isExactTextVisible(contact)
    }

    // ----------------------------------------------------------------- YouTube
    /**
     * Open YouTube, search [query], and play a video. For a channel
     * request the exact-title channel row is opened first and its
     * Videos tab (uploads, newest first) gives the recent video;
     * otherwise the first video result plays.
     */
    private fun youTubePlay(query: String, recent: Boolean, channel: Boolean) {
        val s = svc() ?: return
        voice.speak(
            if (channel) "YouTube la $query channel theduren machi"
            else "YouTube la $query theduren machi"
        )
        if (!AppLauncher.openApp(ctx, "YouTube")) {
            offerAppChoices(CanonicalApp.YOUTUBE, query, CanonicalAction.PLAY); return
        }
        waitForPackage("com.google.android.youtube", 10000)
        s.waitForAnyText(
            listOf("Not now", "Later", "Skip", "No thanks", "Search"),
            3000
        ) { alive() }
        checkAlive()
        s.clickExactAnyOf(listOf("Not now", "Later", "No thanks"))
        checkAlive()

        // Search: tap the Search entry, type the query into the
        // strict search field only, submit with IME enter (or tap
        // the exact suggestion if IME enter is unavailable).
        if (!s.hasEditableStrict(listOf("search"))) {
            clickAnyOfWhenReady(s, listOf("Search"), 2500)
            checkAlive()
            s.waitForEditableStrict(listOf("search"), 2500) { alive() }
            checkAlive()
        }
        if (!s.typeIntoFieldStrict(query, listOf("search"))) {
            voice.speak("YouTube search box illa machi")
            return
        }
        checkAlive()
        if (!s.imeEnterStrict(listOf("search"))) {
            // Suggestion rows show the query text; exact tap submits.
            s.waitForExactText(query, 2500) { alive() }
            if (!s.clickExactText(query)) {
                voice.speak("$query search submit panna mudiyala machi")
                return
            }
        }
        checkAlive()

        // Results render: channel card, "Latest from …" shelf, chips.
        s.waitForAnyText(
            listOf("Filters", "All", "Videos", "View channel", query),
            5000
        ) { alive() }
        checkAlive()
        settle(1200, quietMs = 150)
        checkAlive()

        if (playYouTubeWithRecovery(s, query, channel)) {
            pushUndo("play YouTube video") {
                AgentAccessibilityService.instance?.back() == true
            }
            PrivacyLog.record(ctx, "youtube_play", "YouTube")
            voice.speak(
                if (recent) "Recent video play panniten machi"
                else "Video play panniten machi"
            )
        } else {
            voice.speak("Video play panna mudiyala machi, screen paathu select pannu")
        }
    }

    /**
     * Play a video from search results with self-recovery. Strategy
     * order (RecoveryLogic.decideYouTube): tap the "Latest from …"
     * video already on screen first; then channel row text area ->
     * Videos tab -> first video; then "View channel" -> Videos ->
     * first; then any first video. Playback is VERIFIED after every
     * tap; still on results / wrong screen -> Back if needed and try
     * the next strategy. Bounded attempts — never stuck on results.
     */
    private fun playYouTubeWithRecovery(
        s: AgentAccessibilityService,
        query: String,
        channel: Boolean
    ): Boolean {
        // Deep link first when the channel @handle is on the results
        // card: youtube.com/@handle/videos skips the sponsored card
        // and the clipped Latest shelf that kept defeating taps.
        if (channel) {
            val handle = s.youtubeHandle()
            if (handle != null) {
                LogBus.log("YouTube deep link $handle/videos")
                if (AppLauncher.openUrl(
                        ctx, "https://www.youtube.com/$handle/videos"
                    )
                ) {
                    checkAlive()
                    settle(2200, quietMs = 200)
                    checkAlive()
                    if (s.youTubeScreenState(query) ==
                        RecoveryLogic.YouTubeScreen.PLAYING
                    ) return true
                    if (openChannelVideosAndPlay(s, query)) return true
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
            }
        }
        var attempt = 0
        var scrollsDone = 0
        while (attempt <= RecoveryLogic.MAX_YOUTUBE_ATTEMPTS) {
            checkAlive()
            val state = s.youTubeScreenState(query)
            val action = RecoveryLogic.decideYouTube(
                state, attempt, s.hasLatestSection(),
                s.hasViewChannel(), channel,
                latestNeedsScroll = channel && s.latestNeedsScroll(query),
                scrollsDone = scrollsDone
            )
            LogBus.log("YouTube state=$state attempt=$attempt scrolls=$scrollsDone action=$action")
            when (action) {
                RecoveryLogic.YouTubeAction.DONE -> return true
                RecoveryLogic.YouTubeAction.GIVE_UP -> break
                RecoveryLogic.YouTubeAction.SCROLL_TO_LATEST -> {
                    // Sponsored ad + channel card fill the screen,
                    // Latest shelf clipped at bottom: scroll it fully
                    // into view (never tap the ad), then re-decide
                    // without consuming a strategy attempt.
                    LogBus.log("YouTube Latest clipped, scrolling down")
                    s.scrollPageDown()
                    scrollsDone++
                    checkAlive()
                    settle(1400, quietMs = 180)
                    checkAlive()
                    continue
                }
                RecoveryLogic.YouTubeAction.BACK_AND_RETRY -> {
                    recoverByBack(s, "youtube $state attempt $attempt")
                    attempt++
                    continue
                }
                RecoveryLogic.YouTubeAction.TAP_LATEST_VIDEO -> {
                    // Tap the first Latest video thumbnail/title.
                    // If nothing tappable is fully visible (clipped
                    // at bottom / ad above), scroll and retry —
                    // never tap the sponsored Watch/Sign up CTA.
                    var tappedLatest = s.clickLatestVideo(query)
                    var scrollRetry = 0
                    while (tappedLatest == null && scrollRetry < 5) {
                        LogBus.log("Latest video not tappable, scrolling")
                        s.scrollPageDown()
                        scrollRetry++
                        checkAlive()
                        settle(1400, quietMs = 180)
                        checkAlive()
                        if (s.youTubeScreenState(query) ==
                            RecoveryLogic.YouTubeScreen.PLAYING
                        ) return true
                        tappedLatest = s.clickLatestVideo(query)
                    }
                    if (tappedLatest != null &&
                        waitYouTubePlaying(s, query, 4000)
                    ) return true
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
                RecoveryLogic.YouTubeAction.TAP_CHANNEL_THEN_VIDEOS -> {
                    // Channel row TEXT AREA (never its avatar).
                    if (s.waitForExactText(query, 3000) { alive() } &&
                        s.clickChatRowTextArea(query, attempt)
                    ) {
                        checkAlive()
                        if (openChannelVideosAndPlay(s, query)) return true
                    }
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
                RecoveryLogic.YouTubeAction.TAP_VIEW_CHANNEL_THEN_VIDEOS -> {
                    if (s.clickExactText("View channel")) {
                        checkAlive()
                        if (openChannelVideosAndPlay(s, query)) return true
                    }
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
                RecoveryLogic.YouTubeAction.TAP_FIRST_VIDEO -> {
                    val tapped = if (state ==
                        RecoveryLogic.YouTubeScreen.CHANNEL_PAGE
                    ) {
                        openChannelVideosAndPlay(s, query)
                    } else {
                        // Sponsored card may occupy the top; real
                        // first video below it / below the fold.
                        var first = s.clickFirstVideo(query)
                        var scrollRetry = 0
                        while (first == null && scrollRetry < 5) {
                            s.scrollPageDown()
                            scrollRetry++
                            checkAlive()
                            settle(1400, quietMs = 180)
                            checkAlive()
                            first = s.clickFirstVideo(query)
                        }
                        first != null && waitYouTubePlaying(s, query, 4000)
                    }
                    if (tapped) return true
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
            }
            attempt++
        }
        return s.youTubeScreenState(query) ==
            RecoveryLogic.YouTubeScreen.PLAYING
    }

    /** On a channel page: Videos tab (newest first) -> first video. */
    private fun openChannelVideosAndPlay(
        s: AgentAccessibilityService,
        query: String
    ): Boolean {
        // Channel page may take a moment; if we never left results,
        // the Videos tab wait simply times out and recovery retries.
        if (s.waitForExactText("Videos", 3500) { alive() }) {
            s.clickExactText("Videos")
            checkAlive()
            settle(1500, quietMs = 150)
            checkAlive()
        }
        if (s.youTubeScreenState(query) ==
            RecoveryLogic.YouTubeScreen.PLAYING
        ) return true
        // First video may be below the fold / under a sponsored
        // card: scroll and retry, ad candidates are excluded.
        var tapped = s.clickFirstVideo(query)
        var scrollRetry = 0
        while (tapped == null && scrollRetry < 5) {
            s.scrollPageDown()
            scrollRetry++
            checkAlive()
            settle(1400, quietMs = 180)
            checkAlive()
            tapped = s.clickFirstVideo(query)
        }
        return tapped != null && waitYouTubePlaying(s, query, 4000)
    }

    /** Wait until playback is verifiable (player controls / watch UI). */
    private fun waitYouTubePlaying(
        s: AgentAccessibilityService,
        query: String,
        timeoutMs: Long
    ): Boolean {
        val ok = s.waitUntil(timeoutMs, { alive() }) {
            s.youTubeScreenState(query) ==
                RecoveryLogic.YouTubeScreen.PLAYING
        }
        checkAlive()
        LogBus.log("YouTube playing verify -> $ok")
        return ok
    }

    /**
     * After a failed strategy, get back to search results: Back only
     * when we actually navigated away (channel/unknown page). Already
     * on results = stay and let the next strategy run — Back there
     * would leave YouTube search entirely.
     */
    private fun recoverYouTubeToResults(
        s: AgentAccessibilityService,
        query: String
    ) {
        when (s.youTubeScreenState(query)) {
            RecoveryLogic.YouTubeScreen.PLAYING,
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS -> Unit
            RecoveryLogic.YouTubeScreen.CHANNEL_PAGE,
            RecoveryLogic.YouTubeScreen.UNKNOWN ->
                recoverByBack(s, "youtube return to results")
        }
        checkAlive()
        settle(1000, quietMs = 120)
        checkAlive()
    }

    // ------------------------------------------------------------------ Zomato
    private fun zomato(dish: String) {
        val s = svc() ?: return
        voice.speak("Zomato la $dish theduren")
        if (!AppLauncher.openApp(ctx, "Zomato")) {
            offerAppChoices(CanonicalApp.ZOMATO, dish, CanonicalAction.ORDER); return
        }
        waitForPackage("com.application.zomato", 12000)
        s.waitForTextOrEditable(
            listOf("Skip", "Not now", "Later", "Allow", "Continue", "Got it",
                "Search", "Search for", "Restaurant name, cuisine, or a dish"),
            timeoutMs = 4000
        ) { alive() }
        checkAlive()
        s.clickAnyOf(listOf("Skip", "Not now", "Later", "Allow", "Continue", "Got it"))

        // Tap search bar, type dish as soon as the field exists.
        clickAnyOfWhenReady(
            s, listOf("Search", "Search for", "Restaurant name, cuisine, or a dish"), 2000
        )
        s.waitForEditable("search", 2000) { alive() }
        checkAlive()
        if (!s.typeIntoField(dish, "search")) {
            if (!s.typeIntoField(dish)) {
                voice.speak("Search box illa machi, location set pannirukkiya nu paaru")
                return
            }
        }
        waitForText(dish, 6000)
        // Tap first matching dish/restaurant result.
        if (!s.clickText(dish)) {
            s.scrollForward()
            waitForText(dish, 1800)
            if (!s.clickText(dish) && !VisionFallback.onTapMiss(s, dish)) {
                voice.speak("$dish results vandhirukku machi, screen paathu select pannu")
                return
            }
        }
        // ADD / customisation sheet: act the moment either appears.
        s.waitForAnyText(listOf("ADD", "Add", "ADD +", "Add item", "Continue"), 4000) { alive() }
        checkAlive()
        val added = s.clickAnyOf(listOf("ADD", "Add", "ADD +"))
        // Customisation sheet may appear; never auto-confirm paid extras blindly.
        if (s.findNode("Add item") != null || s.findNode("Continue") != null) {
            voice.speak("Options vandhirukku machi, screen paathu select pannu. Payment varaikkum naan poga maaten")
            return
        }
        if (added) {
            pushUndo("add $dish to cart") {
                AgentAccessibilityService.instance?.back() == true
            }
            if (confirm("$dish cart la add panniten. Cart open pannava machi? Payment neeye dhaan pannanum")) {
                clickAnyOfWhenReady(
                    s, listOf("View cart", "Go to cart", "Cart", "Proceed"), 2500
                )
                voice.speak("Cart ready machi. Order place panna payment neeye confirm pannu, naan stop pandren")
            } else {
                voice.speak("Seri machi, cart la irukku")
            }
        } else {
            voice.speak("$dish page open panniten machi. ADD button paathu press pannu, payment naan panna maaten")
        }
    }

    // ----------------------------------------------------------------- ChatGPT
    private fun chatGpt(question: String) {
        val s = svc() ?: return
        voice.speak("ChatGPT la kekuren machi")
        if (!AppLauncher.openApp(ctx, "ChatGPT")) {
            offerAppChoices(CanonicalApp.CHATGPT, question, CanonicalAction.ASK); return
        }
        waitForPackage("com.openai.chatgpt", 12000)
        s.waitForTextOrEditable(
            listOf("Continue", "Skip", "Not now", "Get started", "Log in later"),
            timeoutMs = 4000
        ) { alive() }
        checkAlive()
        s.clickAnyOf(listOf("Continue", "Skip", "Not now", "Get started", "Log in later"))
        s.waitForEditable(null, 2000) { alive() }
        checkAlive()
        val before = s.screenTexts().toSet()

        val typed = s.typeIntoField(question, "message") ||
            s.typeIntoField(question, "ask") || s.typeIntoField(question)
        if (!typed) {
            voice.speak("ChatGPT la type panna box illa machi, login pannirukkiya nu paaru")
            return
        }
        var sent = clickAnyOfWhenReady(s, listOf("Send", "Send message", "Submit"), 2000)
        if (!sent) {
            // Screen may have changed while typing: return to
            // ChatGPT ourselves and try once more before reporting.
            resumeToTaskApp("com.openai.chatgpt")
            sent = clickAnyOfWhenReady(s, listOf("Send", "Send message", "Submit"), 2500)
        }
        if (!sent) {
            AppLauncher.launchByPackage(ctx, "com.openai.chatgpt")
            voice.speak(
                "Kelvi type panniten machi, send button kandupudikka " +
                    "mudiyala. ChatGPT open panniten, screen paaru"
            )
            return
        }
        pushUndo("ChatGPT question") {
            AgentAccessibilityService.instance?.back() == true
        }
        voice.speak("Kelvi anupiten, answer varudhu")
        // Wait for new long text (the answer) to appear, up to ~45s.
        // Streaming keeps firing events, so each settle timeout is a
        // chance to check; a quiet screen means streaming finished.
        var answer = ""
        // Monotonic deadline: wall-clock changes must not stretch
        // or kill the answer wait.
        val end = SystemClock.elapsedRealtime() + 45000
        while (SystemClock.elapsedRealtime() < end) {
            checkAlive()
            settle(3500, quietMs = 900)
            val now = s.screenTexts()
            val fresh = now.filter {
                it !in before && it.length > 40 &&
                    !it.contains(question, ignoreCase = true)
            }
            if (fresh.isNotEmpty()) {
                answer = fresh.maxByOrNull { it.length } ?: ""
                // Give streaming a little more time, then take the longest.
                settle(6000, quietMs = 1200)
                val later = s.screenTexts().filter {
                    it !in before && it.length > 40 && !it.contains(question, ignoreCase = true)
                }
                if (later.isNotEmpty()) answer = later.maxByOrNull { it.length } ?: answer
                break
            }
        }
        if (answer.isBlank()) {
            voice.speak("Answer innum varala machi, screen paaru")
        } else {
            LogBus.log("ChatGPT answer: ${answer.take(500)}")
            voice.speak(answer.take(600))
        }
    }
}
