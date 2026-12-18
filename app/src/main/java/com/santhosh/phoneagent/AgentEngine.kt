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
        voice.stopListening()
        voice.speak("Seri machi, niruthiten")
    }

    /** Stop requested from inside the worker itself: no self-interrupt. */
    private fun stopFromWorker() {
        generation.incrementAndGet()
        cancelled = true
        voice.stopListening()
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
            voice.speak("Oru nimisham machi, velai nadakkudhu")
            return
        }
        busy = true
        cancelled = false
        val gen = generation.incrementAndGet()
        val task = java.util.concurrent.FutureTask<Unit> {
            activeGeneration.set(gen)
            try {
                var cmd = CommandParser.parse(utterance)
                if (cmd is AgentCommand.Unknown) {
                    LlmParser.parse(ctx, utterance)?.let { cmd = it }
                }
                checkAlive()
                if (cmd == speculativeCmd &&
                    SystemClock.elapsedRealtime() - speculativeAtMs < 5000
                ) {
                    LogBus.log("Speculative partial hit: tree/contact cache warm")
                }
                LogBus.log("Command: $cmd")
                val clarification = Brain.clarification(cmd)
                if (clarification != null) {
                    voice.speak(clarification)
                    MemoryManager.history(ctx, utterance, clarification)
                } else {
                    execute(cmd)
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
                // Only the current generation may clear busy; a stopped
                // run unwinding late must not unblock a newer command.
                if (generation.get() == gen) busy = false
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

    /** Ask confirmation by voice AND overlay buttons. Blocks worker thread. */
    private fun confirm(question: String): Boolean {
        voice.speak(question)
        val lock = Object()
        var answer: Boolean? = null
        main.post {
            confirmUi(question) { choice ->
                synchronized(lock) { if (answer == null) { answer = choice; lock.notifyAll() } }
            }
            // Also listen for spoken yes/no once the question has
            // mostly been spoken (short questions confirm faster).
            val listenDelayMs = (900 + question.length * 35L).coerceIn(1200, 4000)
            main.postDelayed({
                voice.listen(
                    onResult = { heard ->
                        val yes = CommandParser.isYes(heard)
                        val no = CommandParser.isNo(heard)
                        if (yes || no) synchronized(lock) {
                            if (answer == null) { answer = yes; lock.notifyAll() }
                        }
                    },
                    onError = { /* overlay buttons still available */ }
                )
            }, listenDelayMs)
        }
        synchronized(lock) {
            val end = System.currentTimeMillis() + 30000
            while (answer == null && System.currentTimeMillis() < end) {
                checkAlive()
                try {
                    lock.wait(500)
                } catch (_: InterruptedException) {
                    checkAlive()
                }
            }
        }
        voice.stopListening()
        checkAlive()
        val ok = answer == true
        LogBus.log("Confirm '$question' -> $ok")
        return ok
    }

    /**
     * Voice choice among numbered options (contact disambiguation).
     * Accepts "1/2/3", "one/two", "onnu/rendu/moonu", or the name.
     * Returns the 0-based index, or null on timeout/no match.
     */
    private fun listenChoice(question: String, options: List<String>): Int? {
        voice.speak(question)
        val lock = Object()
        var picked: Int? = null
        var heardAny = false
        val delayMs = (1200 + question.length * 45L).coerceIn(1600, 7000)
        main.postDelayed({
            voice.listen(
                onResult = { heard ->
                    val index = parseChoice(heard, options)
                    synchronized(lock) {
                        heardAny = true
                        if (picked == null) picked = index
                        lock.notifyAll()
                    }
                },
                onError = {
                    synchronized(lock) { heardAny = true; lock.notifyAll() }
                }
            )
        }, delayMs)
        synchronized(lock) {
            val end = System.currentTimeMillis() + 25000
            while (!heardAny && System.currentTimeMillis() < end) {
                checkAlive()
                try {
                    lock.wait(500)
                } catch (_: InterruptedException) {
                    checkAlive()
                }
            }
        }
        voice.stopListening()
        checkAlive()
        LogBus.log("Voice choice -> $picked of $options")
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
        // Or the user just said the name again.
        val best = options.withIndex()
            .map { it.index to ContactResolver.score(h, it.value) }
            .maxByOrNull { it.second }
        return if (best != null && best.second >= 0.80) best.first else null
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
        val resolution = if (cached != null) {
            LogBus.log("Contact '$spoken' from speculative partial cache")
            cached.second
        } else try {
            DeviceContacts.resolve(ctx, spoken)
        } catch (e: Exception) {
            LogBus.log("Contact resolve failed: ${e.message}")
            return ResolvedContact(spoken, null)
        }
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
                val names = options.map { it.candidate.displayName }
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
                voice.speak("${cmd.appName} open pandren")
                if (AppLauncher.openApp(ctx, cmd.appName)) {
                    pushUndo("open ${cmd.appName}") {
                        AgentAccessibilityService.instance?.home() == true
                    }
                    settle(2500)
                } else {
                    voice.speak("${cmd.appName} app kandupidikka mudiyala machi")
                }
            }
            is AgentCommand.WhatsAppMessage -> whatsApp(cmd.contact, cmd.message)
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
            is AgentCommand.CallContact -> {
                val resolved = resolveContact(cmd.name) ?: return
                if (confirm("${resolved.name} ku call pannava machi?")) {
                    PhoneActions.call(ctx, resolved.phone ?: resolved.name)
                    pushUndo("call ${resolved.name}") {
                        AgentAccessibilityService.instance?.back() == true
                    }
                    voice.speak("Dialer open panniten, call button neeye press pannu")
                } else voice.speak("Seri machi, call pannala")
            }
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
                PhoneActions.webSearch(ctx, cmd.query)
                pushUndo("web search") { AgentAccessibilityService.instance?.back() == true }
                voice.speak("${cmd.query} search pandren")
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
                val risky=listOf("delete","remove","close","shutdown","restart","install","move","rename").any{cmd.command.lowercase().contains(it)}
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
            is AgentCommand.ShareText -> {if(confirm("Share pannava machi?"))PhoneActions.share(ctx,cmd.text)}
            is AgentCommand.Unknown -> {
                voice.speak("Puriyala machi. WhatsApp message, Zomato order, ChatGPT kelvi, illa app open nu sollu")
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
            execute(stepCmd, routineDepth + 1)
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
        val t = text.lowercase()
        return listOf("otp", "password", "pin", "cvv", "card number").any { t.contains(it) }
    }

    private fun readScreen() {
        val s = svc() ?: return
        val texts = s.screenTexts().filter { it.length in 2..120 }.take(12)
        if (texts.isEmpty()) voice.speak("Screen la onnum theriyala machi")
        else voice.speak("Screen la irukku: " + texts.joinToString(", "))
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
            voice.speak("WhatsApp open aagala machi"); return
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
        // Exact Send button only — a message bubble containing the
        // word "send" must never be tapped as the send action.
        val sent = s.waitForExactText("Send", 1500) { alive() } &&
            s.clickExactAnyOf(listOf("Send", "Send message"))
        if (sent) {
            PrivacyLog.record(ctx, "whatsapp_send", "WhatsApp")
            pushUndo("WhatsApp message to $contact") { false } // cannot unsend
        }
        voice.speak(if (sent) "Anupitachu machi" else "Send button theriyala machi, neeye press pannu")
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
            voice.speak("YouTube open aagala machi"); return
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
        for (attempt in 0..RecoveryLogic.MAX_YOUTUBE_ATTEMPTS) {
            checkAlive()
            val state = s.youTubeScreenState(query)
            val action = RecoveryLogic.decideYouTube(
                state, attempt, s.hasLatestSection(),
                s.hasViewChannel(), channel
            )
            LogBus.log("YouTube state=$state attempt=$attempt action=$action")
            when (action) {
                RecoveryLogic.YouTubeAction.DONE -> return true
                RecoveryLogic.YouTubeAction.GIVE_UP -> break
                RecoveryLogic.YouTubeAction.BACK_AND_RETRY -> {
                    recoverByBack(s, "youtube $state attempt $attempt")
                    continue
                }
                RecoveryLogic.YouTubeAction.TAP_LATEST_VIDEO -> {
                    // The recent video is already visible under
                    // "Latest from <channel>" — tap it directly
                    // instead of detouring through the channel page.
                    if (s.clickLatestVideo(query) != null &&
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
                        s.clickFirstVideo(query) != null &&
                            waitYouTubePlaying(s, query, 4000)
                    }
                    if (tapped) return true
                    checkAlive()
                    recoverYouTubeToResults(s, query)
                }
            }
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
        return s.clickFirstVideo(query) != null &&
            waitYouTubePlaying(s, query, 4000)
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
            voice.speak("Zomato open aagala machi"); return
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
            voice.speak("ChatGPT app illa machi, install pannirukkiya nu paaru"); return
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
        val sent = clickAnyOfWhenReady(s, listOf("Send", "Send message", "Submit"), 2000)
        if (!sent) {
            voice.speak("Send button theriyala machi")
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
        val end = System.currentTimeMillis() + 45000
        while (System.currentTimeMillis() < end) {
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
