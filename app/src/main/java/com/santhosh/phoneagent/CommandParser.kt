package com.santhosh.phoneagent

/** One parsed user intent. */
sealed class AgentCommand {
    data class OpenApp(val appName: String) : AgentCommand()
    data class WhatsAppMessage(val contact: String, val message: String) : AgentCommand()
    data class ZomatoOrder(val dish: String) : AgentCommand()
    data class ChatGptAsk(val question: String) : AgentCommand()
    data class TapText(val text: String) : AgentCommand()
    data class TypeText(val text: String) : AgentCommand()
    object ScrollDown : AgentCommand()
    object ScrollUp : AgentCommand()
    object Back : AgentCommand()
    object Home : AgentCommand()
    object ReadScreen : AgentCommand()
    object Stop : AgentCommand()
    object Undo : AgentCommand()
    /** Teach a routine: [stepsRaw] is kept verbatim, split at run time. */
    data class RoutineSave(val name: String, val stepsRaw: String) : AgentCommand()
    data class RoutineRun(val name: String) : AgentCommand()
    object PrivacyDashboard : AgentCommand()
    object HealthCheck : AgentCommand()
    data class ScrollUntil(val text: String) : AgentCommand()
    data class CallContact(val name:String):AgentCommand()
    data class Reminder(val text:String,val minutesFromNow:Long):AgentCommand()
    data class Timer(val minutes:Long):AgentCommand()
    data class OpenWebsite(val url:String):AgentCommand()
    data class WebSearch(val query:String):AgentCommand()
    object Briefing:AgentCommand(); object Weather:AgentCommand(); object News:AgentCommand()
    object PhoneStatus:AgentCommand(); object ReadNotifications:AgentCommand()
    data class MemorySave(val text:String):AgentCommand()
    object MemoryRecall:AgentCommand()
    data class MemoryForget(val query:String):AgentCommand()
    data class LaptopCommand(val command:String):AgentCommand()
    data class MediaControl(val action:String):AgentCommand()
    data class Flashlight(val on:Boolean):AgentCommand()
    data class OpenSettings(val page:String):AgentCommand()
    data class ShareText(val text:String):AgentCommand()
    data class Multi(val parts:List<AgentCommand>):AgentCommand()
    data class Unknown(val raw: String) : AgentCommand()
}

/**
 * Local Tanglish/English/Tamil-script command parser.
 * Works fully offline; LLM (if API key set) is only a fallback.
 *
 * Examples:
 *  "WhatsApp la Sopna ku hi message pannu"
 *  "whatsapp Sopna hi"
 *  "Zomato la dosa order pannu"
 *  "ChatGPT la how to cook idly nu kelu"
 *  "YouTube open pannu" / "open youtube"
 *  "scroll pannu", "back po", "home po", "screen la enna irukku"
 *  "machi stop" / "vendam" / "cancel pannu"  (stop, anywhere)
 *  "undo pannu", "privacy dashboard kaatu", "health check pannu"
 *  "scroll until Settings" / "Settings varum varai scroll pannu"
 *  Teach: "routine save morning: youtube open pannu apram scroll pannu"
 *         "machi routine kathuko morning steps youtube open pannu"
 *         "morning routine save pannu: youtube open pannu"
 *  Run:   "routine morning run pannu" / "run routine morning"
 *         "morning routine pannu"
 */
object CommandParser {

    private fun norm(s: String): String = s.lowercase()
        .replace(Regex("[.,!?]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private val filler = listOf(
        "machi", "please", "pls", "konjam", "appo", "ipo", "ippo", "enakku", "enaku",
        "pannu", "pannunga", "seiyu", "sei", "kodu", "sollu", "da", "di"
    )

    /**
     * Stop phrases anywhere in the utterance: "machi stop", "vendam",
     * "cancel pannu", "youtube open pannu vendam"…
     * Protected contexts where the word is content, not a command —
     * a WhatsApp message body, typed/searched/shared text, a routine
     * being taught — do not stop, unless the strong "machi stop /
     * stop machi" phrase is present.
     */
    fun isStopPhrase(rawInput: String): Boolean {
        val s = norm(rawInput)
        if (s.isEmpty()) return false
        if (s.contains("machi stop") || s.contains("stop machi") ||
            s.contains("machi vendam") || s.contains("vendam machi") ||
            s.contains("machi vendaam") || s.contains("vendaam machi")
        ) return true
        val protectedContext =
            (s.contains("whatsapp") && s.contains(" ku ")) ||
                s.startsWith("type ") || s.startsWith("ezhudhu ") ||
                s.startsWith("search ") || s.contains("search pannu") ||
                s.contains("google la") || s.startsWith("share ") ||
                s.contains("chatgpt") || s.startsWith("remember") ||
                s.contains("routine save") || s.contains("routine kathuko") ||
                s.contains("teach routine")
        if (protectedContext) return false
        val tokens = s.split(" ")
        return tokens.any {
            it in listOf("stop", "vendam", "vendaam", "cancel", "niruthu", "niruthidu")
        } || s in listOf("leave", "வேண்டாம்", "நிறுத்து")
    }

    fun parse(rawInput: String): AgentCommand {
        val raw = rawInput.trim()
        val s = norm(raw)
        if (s.isEmpty()) return AgentCommand.Unknown(raw)

        if (isStopPhrase(raw)) return AgentCommand.Stop

        // ---- Undo / privacy / health (before generic app-open) ----
        if (!s.startsWith("type ") && Regex(
                "^(machi )?(undo|undo pannu|undo sei|last (action|step) undo|reverse pannu|thirumba edu)$"
            ).matches(s)
        ) return AgentCommand.Undo
        if (s.contains("privacy dashboard") || s.contains("privacy report") ||
            s.contains("privacy kaatu") || s.contains("enna data save") ||
            s.contains("data enna save") || s.contains("enna ellam save pannirukka")
        ) return AgentCommand.PrivacyDashboard
        if (s.contains("health check") || s.contains("system check") ||
            s.contains("self test") || s.contains("diagnostics") ||
            s.contains("ellam ok va") || s.contains("ellam sariya") ||
            s == "status check" || s.contains("machi health")
        ) return AgentCommand.HealthCheck

        // ---- Routines: teach before multi-split, steps stay verbatim ----
        parseRoutineSave(raw, s)?.let { return it }
        parseRoutineRun(s)?.let { return it }

        // ---- Scroll until a text appears (before generic scroll) ----
        parseScrollUntil(raw, s)?.let { return it }

        // Multi-step: "youtube open pannu apram scroll pannu"
        for (sep in listOf(" apram ", " then ", " aduthu ")) {
            if (s.contains(sep)) {
                val parts = raw.split(Regex("(?i) apram | then | aduthu ")).map { parse(it.trim()) }
                    .filter { it !is AgentCommand.Unknown }
                if (parts.size >= 2) return AgentCommand.Multi(parts)
            }
        }
        // Laptop commands route to the PC before any phone-screen intent
        // ("laptop la screen la enna irukku" is not the phone screen).
        if (s.contains("laptop la") || s.contains("computer la") || s.contains("pc la") ||
            listOf("laptop", "computer").any { s.startsWith(it) }
        ) {
            val cmd = raw.replace(Regex("(?i)\\b(laptop|computer|pc)\\b\\s*(la|le)?"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (cmd.isNotBlank()) return AgentCommand.LaptopCommand(cmd)
        }
        if (s.contains("back") || s.contains("pinnaadi") || s.contains("pinnadi")) return AgentCommand.Back
        if (s == "home" || s.contains("home po") || s.contains("home screen")) return AgentCommand.Home
        // Up before down: "mela scroll pannu" also contains "scroll pannu".
        if (s.contains("scroll up") || s.contains("mela scroll") || s.contains("mel scroll")) {
            return AgentCommand.ScrollUp
        }
        if (s.contains("scroll down") || s.contains("keela scroll") || s == "scroll" ||
            s.contains("scroll pannu") || s.contains("keezha po")
        ) return AgentCommand.ScrollDown
        if (s.contains("screen la enna") || s.contains("read screen") || s.contains("enna irukku screen")) {
            return AgentCommand.ReadScreen
        }

        // ---- WhatsApp ----
        if (s.contains("whatsapp") || s.contains("வாட்ஸ்அப்")) {
            parseWhatsApp(raw, s)?.let { return it }
            return AgentCommand.OpenApp("WhatsApp")
        }

        // ---- Zomato ----
        if (s.contains("zomato") || s.contains("ஸொமாட்டோ")) {
            var dish = s
                .replace("zomato", " ")
                .replace(Regex("\\b(la|le|order|pannu|pannunga|vaangu|vangu|search|thedu|enakku|enaku|oru|konjam)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (dish.isEmpty()) dish = "dosa"
            return AgentCommand.ZomatoOrder(dish)
        }

        // ---- ChatGPT ----
        if (s.contains("chatgpt") || s.contains("chat gpt")) {
            var q = raw
                .replace(Regex("(?i)chat\\s*gpt"), " ")
                .replace(Regex("(?i)\\b(la|le|nu|kita|kitta)\\b"), " ")
                .replace(Regex("(?i)\\b(kelu|kelunga|ask|type pannu|type|search pannu)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (q.isEmpty()) q = "hello"
            return AgentCommand.ChatGptAsk(q)
        }

        // ---- Phase 4-9 advanced intents ----
        if (listOf("laptop la","computer la","pc la","laptop","computer").any{s.startsWith(it)} || s.contains("laptop la")||s.contains("computer la")) {
            val cmd=raw.replace(Regex("(?i)\\b(laptop|computer|pc)\\b\\s*(la|le)?")," ").replace(Regex("\\s+")," ").trim()
            if(cmd.isNotBlank()) return AgentCommand.LaptopCommand(cmd)
        }
        if (s.contains("good morning")||s.contains("briefing")||s.contains("iniki enna")||s.contains("today summary")||s.contains("daily summary"))
            return AgentCommand.Briefing
        if (s.contains("weather")||s.contains("mazhai varuma")||s.contains("climate epdi")) return AgentCommand.Weather
        if (s.contains("news")||s.contains("seidhi")||s.contains("important news")) return AgentCommand.News
        if (s.contains("battery")||s.contains("phone status")||s.contains("storage evlo")||s.contains("time enna")||s.contains("date enna")||s.contains("mani enna"))
            return AgentCommand.PhoneStatus
        if (s.contains("notification")) return AgentCommand.ReadNotifications
        if (s.startsWith("remember")||s.contains("nyabagam vechuko")||s.contains("remember that")) {
            val t=raw.replace(Regex("(?i)remember( that)?|nyabagam vechuko"),"").trim()
            if(t.isNotBlank())return AgentCommand.MemorySave(t)
        }
        if (s.contains("enna nyabagam")||s.contains("what do you remember")||s.contains("yesterday enna ketten")||s.contains("last time enna"))
            return AgentCommand.MemoryRecall
        if (s.startsWith("forget")||s.contains("marandhudu")) {
            return AgentCommand.MemoryForget(raw.replace(Regex("(?i)forget|marandhudu|that"),"").trim())
        }
        // Reminder: "remind me in 10 minutes to study" / "10 nimisham la remind pannu study"
        if (s.contains("remind")||s.contains("nyabaga paduthu")) {
            val mins=Regex("(\\d+)\\s*(minute|min|nimisham|nimisam|hour|mani neram)").find(s)
            var m=mins?.groupValues?.get(1)?.toLongOrNull()?:60L
            if(mins?.groupValues?.get(2)?.startsWith("hour")==true||mins?.groupValues?.get(2)=="mani neram")m*=60
            var text=raw.replace(Regex("(?i)remind me|remind pannu|remind|nyabaga paduthu|in \\d+ (minutes?|hours?)|\\d+ (nimisham|nimisam) la|tomorrow morning|naalaiku kaalaila|to "), " ")
                .replace(Regex("\\s+")," ").trim()
            if(s.contains("tomorrow")||s.contains("naalaiku"))m=12*60
            return AgentCommand.Reminder(text.ifBlank{"reminder"},m)
        }
        if (s.contains("timer")) { val m=Regex("(\\d+)").find(s)?.groupValues?.get(1)?.toLongOrNull()?:5
            return AgentCommand.Timer(m) }
        if (s.contains("torch")||s.contains("flashlight")||s.contains("light podu")||s.contains("light off")) {
            return AgentCommand.Flashlight(!(s.contains("off")||s.contains("niruthu")))
        }
        if (s.contains("music pause")||s.contains("pause pannu")||s.contains("next song")||s.contains("previous song")||s.contains("music play")||s.contains("volume up")||s.contains("volume down")||s.contains("satham adhigam")||s.contains("satham kammi")) {
            val a=when{ s.contains("next")->"next"; s.contains("previous")->"previous"
              s.contains("volume up")||s.contains("satham adhigam")->"volume_up"
              s.contains("volume down")||s.contains("satham kammi")->"volume_down"
              s.contains("play")->"play"; else->"pause"}
            return AgentCommand.MediaControl(a)
        }
        Regex("^(call|phone pannu) (.+)$").find(s)?.let{return AgentCommand.CallContact(clean(it.groupValues[2]))}
        Regex("^(.+?) (ku|kita) call pannu$").find(s)?.let{return AgentCommand.CallContact(clean(it.groupValues[1]))}
        if (s.contains("settings open")||s.startsWith("settings")) {
            val page=listOf("wifi","bluetooth","battery","display","sound","accessibility").firstOrNull{s.contains(it)}?:""
            return AgentCommand.OpenSettings(page)
        }
        // Search raw, not normed s: norm() strips the dot in "youtube.com".
        Regex("(https?://\\S+|www\\.\\S+|\\S+\\.(com|in|org|net))").find(raw.lowercase())?.let{
            var u=it.groupValues[1]; if(!u.startsWith("http"))u="https://$u"; return AgentCommand.OpenWebsite(u)}
        if (s.startsWith("search ")||s.contains("google la")||s.contains("search pannu")) {
            var q=raw.replace(Regex("(?i)google la|search pannu|search|thedu")," ").replace(Regex("\\s+")," ").trim()
            if(q.isNotBlank())return AgentCommand.WebSearch(q)
        }
        if (s.startsWith("share ")) return AgentCommand.ShareText(raw.substring(6).trim())

        // ---- Tap ----
        Regex("^(tap|click|press) (.+)$").find(s)?.let {
            return AgentCommand.TapText(clean(it.groupValues[2]))
        }
        Regex("^(.+?) (tap|click) pannu$").find(s)?.let {
            return AgentCommand.TapText(clean(it.groupValues[1]))
        }

        // ---- Type ----
        Regex("^(type|ezhudhu|eludhu) (.+)$").find(s)?.let {
            return AgentCommand.TypeText(raw.substringAfter(' ', "").trim().ifEmpty { it.groupValues[2] })
        }

        // ---- Open app ----
        Regex("^(open|launch) (.+)$").find(s)?.let {
            return AgentCommand.OpenApp(clean(it.groupValues[2]))
        }
        Regex("^(.+?) (open|launch) pannu$").find(s)?.let {
            return AgentCommand.OpenApp(clean(it.groupValues[1]))
        }
        Regex("^(.+?) open$").find(s)?.let {
            return AgentCommand.OpenApp(clean(it.groupValues[1]))
        }

        // Bare app name, e.g. "youtube"
        if (s.split(" ").size <= 3 && filler.none { s == it }) {
            return AgentCommand.OpenApp(clean(s))
        }
        return AgentCommand.Unknown(raw)
    }

    private fun clean(s: String): String {
        var out = " $s "
        for (f in filler) out = out.replace(" $f ", " ")
        return out.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Teach-a-routine phrasings (name may be several words; the steps
     * after ':' / 'steps' / 'save pannu' are kept verbatim):
     *  routine save morning: youtube open pannu apram scroll pannu
     *  teach routine morning steps youtube open pannu
     *  machi routine kathuko morning: youtube open pannu
     *  routine morning save pannu youtube open pannu
     *  morning routine save pannu: youtube open pannu
     *  save routine morning: youtube open pannu
     */
    private fun parseRoutineSave(raw: String, s: String): AgentCommand? {
        if (!s.contains("routine")) return null
        val patterns = listOf(
            Regex("(?i)^(?:machi\\s+)?(?:teach\\s+|save\\s+|create\\s+)?routine\\s+(?:save|create|teach|kathuko|kathukko)\\s+(.+?)\\s*(?::|\\bsteps?\\b)\\s*(.+)$"),
            Regex("(?i)^(?:machi\\s+)?routine\\s+(.+?)\\s+(?:save|create)\\s+pannu\\s*:?\\s*(.+)$"),
            Regex("(?i)^(?:machi\\s+)?(.+?)\\s+routine\\s+(?:save|create)\\s+pannu\\s*:?\\s*(.+)$"),
            Regex("(?i)^(?:machi\\s+)?(?:save|create|teach)\\s+routine\\s+(.+?)\\s*(?::|\\bsteps?\\b)\\s*(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(raw.trim()) ?: continue
            val name = clean(norm(match.groupValues[1]))
            val steps = match.groupValues[2].trim()
            if (name.isNotEmpty() && steps.isNotEmpty()) {
                return AgentCommand.RoutineSave(name, steps)
            }
        }
        return null
    }

    /**
     * Run-a-routine phrasings:
     *  routine morning run pannu / routine morning start pannu
     *  run routine morning / start routine morning
     *  morning routine pannu / morning routine run pannu
     *  routine morning   (bare)
     */
    private fun parseRoutineRun(s: String): AgentCommand? {
        if (!s.contains("routine")) return null
        // An incomplete teach phrase must not turn into a run.
        if (listOf("save", "teach", "kathuko", "kathukko").any { s.contains(it) }) return null
        val patterns = listOf(
            Regex("^(?:machi )?(?:run|start|execute) routine (.+)$"),
            Regex("^(?:machi )?routine (.+?) (?:run|start|execute|sei)(?: pannu| pannunga)?$"),
            Regex("^(?:machi )?(.+?) routine (?:run|start|execute)(?: pannu| pannunga)?$"),
            Regex("^(?:machi )?(.+?) routine pannu$"),
            Regex("^(?:machi )?routine (.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(s) ?: continue
            val name = clean(match.groupValues[1])
                .replace(Regex("\\b(save|create|teach|kathuko)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (name.isNotEmpty()) return AgentCommand.RoutineRun(name)
        }
        return null
    }

    /**
     * Scroll-until phrasings:
     *  scroll until Settings / scroll to Settings
     *  Settings varum varai scroll pannu
     *  Settings theriyum varai keela scroll pannu
     *  scroll pannu Settings varum varai
     */
    private fun parseScrollUntil(raw: String, s: String): AgentCommand? {
        if (!s.contains("scroll")) return null
        Regex("(?i)^(?:machi\\s+)?scroll\\s+(?:until|to)\\s+(.+?)(?:\\s+pannu)?$").find(raw.trim())
            ?.let {
                val text = clean(norm(it.groupValues[1]))
                if (text.isNotEmpty() && text !in listOf("top", "bottom", "down", "up")) {
                    return AgentCommand.ScrollUntil(text)
                }
            }
        Regex("^(.+?) (?:varum|theriyum|kidaikkum) varai (?:keela |keezha )?scroll(?: pannu)?$").find(s)
            ?.let {
                val text = clean(it.groupValues[1])
                if (text.isNotEmpty()) return AgentCommand.ScrollUntil(text)
            }
        Regex("^(?:keela |keezha )?scroll pannu (.+?) (?:varum|theriyum|kidaikkum) varai$").find(s)
            ?.let {
                val text = clean(it.groupValues[1])
                if (text.isNotEmpty()) return AgentCommand.ScrollUntil(text)
            }
        return null
    }

    /**
     * Patterns:
     *  whatsapp la <contact> ku <message> message pannu
     *  whatsapp la <contact> ku <message> anupu / send pannu
     *  whatsapp <contact> <message>
     *  <contact> ku whatsapp la <message> ...
     */
    private fun parseWhatsApp(raw: String, s: String): AgentCommand? {
        // Remove the word whatsapp + location filler, keep original casing for contact/message.
        var body = raw
            .replace(Regex("(?i)whats\\s*app"), " ")
            .replace(Regex("\\s+"), " ").trim()
        val bodyNorm = norm(body)

        val kuIdx = bodyNorm.indexOf(" ku ")
        if (kuIdx > 0) {
            val before = body.substring(0, kuIdx).trim()
            var after = body.substring(kuIdx + 4).trim()
            after = after
                .replace(Regex("(?i)\\b(message|msg|anupu|anuppu|send|pannu|pannunga|sollu)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            val contact = clean(norm(before).replace(Regex("\\b(la|le)\\b"), " "))
                .split(" ").joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
            if (contact.isNotEmpty()) {
                return AgentCommand.WhatsAppMessage(contact, after.ifEmpty { "hi" })
            }
        }
        // "whatsapp sopna hi" -> contact = first word, rest = message.
        // "whatsapp open pannu" is an app open, not a message to "Open".
        val words = clean(bodyNorm).split(" ")
            .filter { it.isNotEmpty() && it !in listOf("open", "launch") }
        if (words.size >= 2) {
            val contact = words[0].replaceFirstChar { it.uppercase() }
            val msg = words.drop(1).joinToString(" ")
                .replace(Regex("\\b(message|msg|anupu|send)\\b"), "").trim()
            return AgentCommand.WhatsAppMessage(contact, msg.ifEmpty { "hi" })
        }
        if (words.size == 1) {
            return AgentCommand.WhatsAppMessage(
                words[0].replaceFirstChar { it.uppercase() }, "hi"
            )
        }
        return null
    }

    /**
     * Yes/no confirmation in Tanglish/English/Tamil.
     * Negation anywhere wins: "ok vendam" / "aama illa" / "okay but no"
     * must never count as yes — a wrong yes sends the message.
     */
    fun isYes(s: String): Boolean {
        if (isNo(s)) return false
        val n = norm(s)
        return listOf("yes", "aama", "aamaa", "ama", "ok", "okay", "seri", "sari", "pannu",
            "send pannu", "anupu", "confirm", "ஆமா", "சரி").any { n == it || n.startsWith("$it ") }
    }

    fun isNo(s: String): Boolean {
        val n = norm(s)
        val tokens = n.split(" ")
        return listOf("no", "illa", "vendam", "vendaam", "cancel", "stop", "niruthu",
            "இல்லை", "வேண்டாம்").any { it in tokens }
    }
}
