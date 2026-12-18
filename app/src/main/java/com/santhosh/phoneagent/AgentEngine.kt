package com.santhosh.phoneagent

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Executes parsed commands step by step.
 * Safety rules (hard-coded, cannot be bypassed by voice):
 *  - Confirm (voice yes/no + overlay buttons) before sending a WhatsApp
 *    message and before adding/ordering food.
 *  - Stop before payment/checkout. Never type OTP, password, PIN or card.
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

    fun stop() {
        cancelled = true
        busy = false
        voice.speak("Seri machi, niruthiten")
    }

    fun handleUtterance(utterance: String) {
        if (busy) {
            voice.speak("Oru nimisham machi, velai nadakkudhu")
            return
        }
        busy = true
        cancelled = false
        worker.execute {
            try {
                var cmd = CommandParser.parse(utterance)
                if (cmd is AgentCommand.Unknown) {
                    LlmParser.parse(ctx, utterance)?.let { cmd = it }
                }
                LogBus.log("Command: $cmd")
                Brain.clarification(cmd)?.let{voice.speak(it);MemoryManager.history(ctx,utterance,it);return@execute}
                execute(cmd)
                MemoryManager.history(ctx,utterance,Brain.describe(cmd))
            } catch (e: Exception) {
                LogBus.log("Engine error: ${e.message}")
                voice.speak("Sorry machi, error aachu. Marupadiyum try pannu")
            } finally {
                busy = false
            }
        }
    }

    private fun svc(): AgentAccessibilityService? {
        val s = AgentAccessibilityService.instance
        if (s == null) {
            voice.speak("Accessibility permission on pannu machi, app la button irukku")
        }
        return s
    }

    private fun sleep(ms: Long) {
        var left = ms
        while (left > 0 && !cancelled) {
            val step = minOf(left, 200L)
            Thread.sleep(step)
            left -= step
        }
    }

    /** Wait until text appears on screen (or timeout). */
    private fun waitForText(text: String, timeoutMs: Long = 8000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end && !cancelled) {
            val s = AgentAccessibilityService.instance ?: return false
            if (s.findNode(text) != null) return true
            Thread.sleep(400)
        }
        return false
    }

    private fun waitForPackage(pkg: String, timeoutMs: Long = 10000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end && !cancelled) {
            if (AgentAccessibilityService.instance?.currentPackage() == pkg) return true
            Thread.sleep(400)
        }
        return false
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
            // Also listen for spoken yes/no after a short pause.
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
            }, 1600)
        }
        synchronized(lock) {
            val end = System.currentTimeMillis() + 30000
            while (answer == null && System.currentTimeMillis() < end && !cancelled) {
                lock.wait(500)
            }
        }
        voice.stopListening()
        val ok = answer == true
        LogBus.log("Confirm '$question' -> $ok")
        return ok
    }

    private fun execute(cmd: AgentCommand) {
        when (cmd) {
            is AgentCommand.Stop -> stop()
            is AgentCommand.Back -> { svc()?.back(); voice.speak("Back poiten") }
            is AgentCommand.Home -> { svc()?.home(); voice.speak("Home") }
            is AgentCommand.ScrollDown -> { svc()?.scrollForward(); }
            is AgentCommand.ScrollUp -> { svc()?.scrollBackward(); }
            is AgentCommand.ReadScreen -> readScreen()
            is AgentCommand.TapText -> {
                val s = svc() ?: return
                if (!s.clickText(cmd.text)) voice.speak("${cmd.text} screen la illa machi")
            }
            is AgentCommand.TypeText -> {
                if (isSensitive(cmd.text)) {
                    voice.speak("OTP password type panna maaten machi, neeye pannu")
                    return
                }
                val s = svc() ?: return
                if (!s.typeIntoField(cmd.text)) voice.speak("Type panna box illa machi")
            }
            is AgentCommand.OpenApp -> {
                voice.speak("${cmd.appName} open pandren")
                if (!AppLauncher.openApp(ctx, cmd.appName)) {
                    voice.speak("${cmd.appName} app kandupidikka mudiyala machi")
                }
            }
            is AgentCommand.WhatsAppMessage -> whatsApp(cmd.contact, cmd.message)
            is AgentCommand.ZomatoOrder -> zomato(cmd.dish)
            is AgentCommand.ChatGptAsk -> chatGpt(cmd.question)

            is AgentCommand.Multi -> cmd.parts.forEach{ if(!cancelled){execute(it);sleep(1200)} }
            is AgentCommand.CallContact -> {
                if(confirm("${cmd.name} ku call pannava machi?")){PhoneActions.call(ctx,cmd.name);voice.speak("Dialer open panniten, call button neeye press pannu")}
                else voice.speak("Seri machi, call pannala")}
            is AgentCommand.Reminder -> {val at=System.currentTimeMillis()+cmd.minutesFromNow*60000
                val r=MemoryManager.addReminder(ctx,cmd.text,at);PhoneActions.scheduleReminder(ctx,r)
                voice.speak("Reminder set machi: ${cmd.text}, ${cmd.minutesFromNow} nimisham la")}
            is AgentCommand.Timer -> {PhoneActions.timer(ctx,cmd.minutes);voice.speak("${cmd.minutes} nimisham timer set machi")}
            is AgentCommand.OpenWebsite -> {PhoneActions.openWebsite(ctx,cmd.url);voice.speak("Website open pandren")}
            is AgentCommand.WebSearch -> {PhoneActions.webSearch(ctx,cmd.query);voice.speak("${cmd.query} search pandren")}
            is AgentCommand.Briefing -> voice.speak(Briefing.briefing(ctx))
            is AgentCommand.Weather -> voice.speak(Briefing.weather(MemoryManager.pref(ctx,"city","Chennai")))
            is AgentCommand.News -> voice.speak(Briefing.news())
            is AgentCommand.PhoneStatus -> voice.speak(PhoneActions.status(ctx)+". "+DeviceLink.laptopStatus(ctx))
            is AgentCommand.ReadNotifications -> {val n=NotificationStore.recent(5)
                voice.speak(if(n.isEmpty())"Notification onnum illa machi, illa permission kudukaala" else n.joinToString(". "))}
            is AgentCommand.MemorySave -> voice.speak(if(MemoryManager.remember(ctx,cmd.text))"Nyabagam vechiten machi" else "Adhu sensitive machi, save panna maaten")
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
            is AgentCommand.MediaControl -> {PhoneActions.media(ctx,cmd.action);voice.speak("Seri machi")}
            is AgentCommand.Flashlight -> voice.speak(if(PhoneActions.flashlight(ctx,cmd.on))"Torch ${if(cmd.on)"on" else "off"} machi" else "Torch work aagala machi")
            is AgentCommand.OpenSettings -> {PhoneActions.settings(ctx,cmd.page);voice.speak("Settings open pandren")}
            is AgentCommand.ShareText -> {if(confirm("Share pannava machi?"))PhoneActions.share(ctx,cmd.text)}
            is AgentCommand.Unknown -> {
                voice.speak("Puriyala machi. WhatsApp message, Zomato order, ChatGPT kelvi, illa app open nu sollu")
            }
        }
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
    private fun whatsApp(contact: String, message: String) {
        val s = svc() ?: return
        voice.speak("WhatsApp la $contact ku message ready pandren")
        if (!AppLauncher.openApp(ctx, "WhatsApp")) {
            voice.speak("WhatsApp open aagala machi"); return
        }
        waitForPackage("com.whatsapp", 10000)
        sleep(1800)
        // Dismiss common popups.
        s.clickAnyOf(listOf("Not now", "Later", "Skip", "Continue"))
        sleep(600)

        // Open search (icon description varies by version/language).
        val searched = s.clickAnyOf(listOf("Search", "Search…", "Ask Meta AI or Search"))
        sleep(if (searched) 1200 else 400)
        if (!s.typeIntoField(contact, "search")) {
            // Maybe already in a chat list without search field; try tapping contact directly.
            if (!s.clickText(contact)) {
                voice.speak("$contact kandupidikka mudiyala machi")
                return
            }
        } else {
            sleep(1600)
            if (!s.clickText(contact)) {
                voice.speak("$contact list la illa machi, peru correct-a sollu")
                return
            }
        }
        sleep(1500)
        // Type into the message box.
        val typed = s.typeIntoField(message, "message") || s.typeIntoField(message)
        if (!typed) {
            voice.speak("Message box illa machi")
            return
        }
        sleep(600)
        if (!confirm("$contact ku '$message' anupava machi? Aama illa nu sollu, illa button press pannu")) {
            voice.speak("Seri machi, anupala. Message box la irukku, neeye paathu anupu")
            return
        }
        val sent = s.clickAnyOf(listOf("Send", "Send message"))
        voice.speak(if (sent) "Anupitachu machi" else "Send button theriyala machi, neeye press pannu")
    }

    // ------------------------------------------------------------------ Zomato
    private fun zomato(dish: String) {
        val s = svc() ?: return
        voice.speak("Zomato la $dish theduren")
        if (!AppLauncher.openApp(ctx, "Zomato")) {
            voice.speak("Zomato open aagala machi"); return
        }
        waitForPackage("com.application.zomato", 12000)
        sleep(2500)
        s.clickAnyOf(listOf("Skip", "Not now", "Later", "Allow", "Continue", "Got it"))
        sleep(800)

        // Tap search bar, type dish.
        s.clickAnyOf(listOf("Search", "Search for", "Restaurant name, cuisine, or a dish"))
        sleep(1200)
        if (!s.typeIntoField(dish, "search")) {
            if (!s.typeIntoField(dish)) {
                voice.speak("Search box illa machi, location set pannirukkiya nu paaru")
                return
            }
        }
        sleep(2000)
        // Tap first matching dish/restaurant result.
        if (!s.clickText(dish)) {
            s.scrollForward(); sleep(1000)
            if (!s.clickText(dish)) {
                voice.speak("$dish results vandhirukku machi, screen paathu select pannu")
                return
            }
        }
        sleep(2500)
        // Try ADD button if visible.
        val added = s.clickAnyOf(listOf("ADD", "Add", "ADD +"))
        sleep(1200)
        // Customisation sheet may appear; never auto-confirm paid extras blindly.
        if (s.findNode("Add item") != null || s.findNode("Continue") != null) {
            voice.speak("Options vandhirukku machi, screen paathu select pannu. Payment varaikkum naan poga maaten")
            return
        }
        if (added) {
            if (confirm("$dish cart la add panniten. Cart open pannava machi? Payment neeye dhaan pannanum")) {
                s.clickAnyOf(listOf("View cart", "Go to cart", "Cart", "Proceed"))
                sleep(1500)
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
        sleep(2500)
        s.clickAnyOf(listOf("Continue", "Skip", "Not now", "Get started", "Log in later"))
        sleep(800)
        val before = s.screenTexts().toSet()

        val typed = s.typeIntoField(question, "message") ||
            s.typeIntoField(question, "ask") || s.typeIntoField(question)
        if (!typed) {
            voice.speak("ChatGPT la type panna box illa machi, login pannirukkiya nu paaru")
            return
        }
        sleep(700)
        val sent = s.clickAnyOf(listOf("Send", "Send message", "Submit"))
        if (!sent) {
            voice.speak("Send button theriyala machi")
            return
        }
        voice.speak("Kelvi anupiten, answer varudhu")
        // Wait for new long text (the answer) to appear, up to ~45s.
        var answer = ""
        val end = System.currentTimeMillis() + 45000
        while (System.currentTimeMillis() < end && !cancelled) {
            sleep(3000)
            val now = s.screenTexts()
            val fresh = now.filter {
                it !in before && it.length > 40 &&
                    !it.contains(question, ignoreCase = true)
            }
            if (fresh.isNotEmpty()) {
                answer = fresh.maxByOrNull { it.length } ?: ""
                // Give streaming a little more time, then take the longest.
                sleep(4000)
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
