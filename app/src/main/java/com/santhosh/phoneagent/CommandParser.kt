package com.santhosh.phoneagent

/** One parsed user intent. */
sealed class AgentCommand {
    data class OpenApp(val appName: String) : AgentCommand()
    data class WhatsAppMessage(val contact: String, val message: String) : AgentCommand()
    data class ZomatoOrder(val dish: String) : AgentCommand()
    data class ChatGptAsk(val question: String) : AgentCommand()
    /** Search YouTube for [query]; if [channel], open that channel
     *  first, then play its most [recent] video (else first result). */
    data class YouTubePlay(
        val query: String,
        val recent: Boolean = false,
        val channel: Boolean = false
    ) : AgentCommand()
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
    /**
     * Canonical app+entity+action task (any Tanglish word order):
     * Instagram follow/like, YouTube subscribe/like, generic
     * search/open in a known app. Toggle-safe in the engine.
     */
    data class AppTask(
        val app: CanonicalApp,
        val entity: String?,
        val action: CanonicalAction,
        val messageText: String? = null
    ) : AgentCommand()
    /**
     * Never a bare "Puriyala": echo what was heard, ask one targeted
     * question, offer numbered options. [pending*] slots let a picked
     * option resume the original task instead of restarting.
     */
    data class Clarify(
        val heard: String,
        val question: String,
        val options: List<String> = emptyList(),
        val pendingEntity: String? = null,
        val pendingAction: CanonicalAction? = null
    ) : AgentCommand()
    /**
     * Generic multi-step app flow, common-sense style:
     * open app -> tap described icon/button (plus/new/compose/search)
     * -> type text; or open app -> read/summarize recent items.
     * "Notes open panni plus icon click panni adhula hi machi nu
     * type pannu", "Gmail open panni recent mail enna iruku sollu".
     */
    data class AppFlow(
        val appName: String,
        val tapTarget: String? = null,
        val typeText: String? = null,
        val readRecent: Boolean = false
    ) : AgentCommand()
    /** Specialist mode switch (SanRemes bots, phone-sized). */
    data class ModeSwitch(val mode: MachiMode) : AgentCommand()
    object ListSkills : AgentCommand()
    /** "continue pannu" / "adhaye marupadiyum pannu": repeat last task. */
    object RepeatLast : AgentCommand()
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
            s.contains("machi vendaam") || s.contains("vendaam machi") ||
            s.contains("machi illa") || s.contains("illa machi") ||
            s == "never mind" || s.endsWith(" never mind")
        ) return true
        // Late negation after a completed command cluster wins even
        // in a protected context: "whatsapp la arun ku hi message
        // pannu vendam" negates the command, it is not message
        // content (content sits before "nu message pannu").
        if (Regex(
                "\\b(message pannu|order pannu|call pannu|send pannu|" +
                    "anupu|open pannu|scroll pannu) " +
                    "(vendam|vendaam|cancel|niruthu|don't|dont|illa|no|" +
                    "வேண்டாம்)$"
            ).containsMatchIn(s)
        ) return true
        val protectedContext =
            (s.contains("whatsapp") && s.contains(" ku ")) ||
                s.startsWith("type ") || s.startsWith("ezhudhu ") ||
                s.startsWith("search ") || s.contains("search pannu") ||
                s.contains("google la") || s.contains("chrome") ||
                s.contains("browser") || s.startsWith("share ") ||
                s.contains("chatgpt") || s.startsWith("remember") ||
                (s.contains(" nu type") || s.contains(" nu ezhudhu")) ||
                s.contains("routine save") || s.contains("routine kathuko") ||
                s.contains("teach routine")
        if (protectedContext) return false
        val tokens = s.split(" ")
        if (tokens.any {
                it in listOf("stop", "vendam", "vendaam", "cancel", "niruthu",
                    "niruthidu", "don't", "dont", "வேண்டாம்", "நிறுத்து")
            }
        ) return true
        // Trailing "illa"/"no" negates the command ("youtube open
        // pannu illa"); mid-sentence "illa" is self-correction
        // ("youtube illa instagram la...") and must not stop.
        if (tokens.size > 1 && tokens.last() in listOf("illa", "no")) return true
        return s in listOf("leave", "வேண்டாம்", "நிறுத்து")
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

        if (s in listOf("skills enna irukku", "skills sollu", "list skills",
                "enna skills irukku", "tools enna irukku")
        ) return AgentCommand.ListSkills
        if (s in listOf("continue pannu", "continue", "adhaye marupadiyum pannu",
                "marupadiyum pannu", "repeat pannu", "adhe pannu")
        ) return AgentCommand.RepeatLast

        // ---- Specialist mode switch ----
        Regex("^(job|content|phone|normal) mode( on)?( pannu)?$").find(s)?.let { m ->
            return AgentCommand.ModeSwitch(when (m.groupValues[1]) {
                "job" -> MachiMode.JOB
                "content" -> MachiMode.CONTENT
                "phone" -> MachiMode.PHONE
                else -> MachiMode.NORMAL
            })
        }

        // ---- Generic multi-step app flow (Notes/Gmail/any app) ----
        // Open app -> tap plus/new/compose icon -> type text, or
        // open app -> read recent mail/notes. Before canonical so
        // "Gmail open panni recent mail sollu" is a read, not search.
        parseAppFlow(raw, s)?.let { return it }

        // ---- Canonical app+entity+action (any word order) ----
        // Instagram follow/like, YouTube subscribe/like and generic
        // known-app search/open compile through the canonical schema.
        // WhatsApp/Chrome/Zomato/ChatGPT/YouTube-play keep their
        // hardened dedicated flows below.
        parseCanonical(raw)?.let { return it }

        // ---- WhatsApp ----
        if (s.contains("whatsapp") || s.contains("வாட்ஸ்அப்")) {
            parseWhatsApp(raw, s)?.let { return it }
            return AgentCommand.OpenApp("WhatsApp")
        }

        // ---- YouTube play (channel / recent video / search+play) ----
        parseYouTube(raw, s)?.let { return it }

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

        // ---- Chrome / Google / browser web search ----
        // "Chrome open panni new tamil movies lists nu" must search
        // only "new tamil movies list", never the whole command.
        parseWebSearch(raw, s)?.let { return it }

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
        if (s.startsWith("search ")||s.contains("search pannu")||s.contains("thedu")) {
            val q = cleanSearchQuery(norm(raw))
            if (q.isNotBlank()) return AgentCommand.WebSearch(q)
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
     * Generic multi-step flows (common-sense app use):
     *  Notes open panni plus icon click panni adhula hi machi nu type pannu
     *  notes la new note create panni hello nu ezhudhu
     *  Gmail open panni compose click panni hi nu type pannu
     *  Gmail open panni recent gmail ena message iruku nu sollu parthu
     *  gmail la latest mail enna irukku padichu sollu
     *  notes open panni recent note enna irukku sollu
     * Dedicated WhatsApp/YouTube/Zomato/ChatGPT/Chrome task flows
     * are not hijacked: only tap-icon+type, read-recent, and
     * Notes/Gmail/Keep typing claim here.
     */
    private fun parseAppFlow(raw: String, s: String): AgentCommand? {
        if (s.startsWith("type ") || s.startsWith("ezhudhu ") ||
            s.contains("laptop") || s.contains("computer")
        ) return null
        val dedicated = listOf(
            "whatsapp", "youtube", "zomato", "chatgpt", "chat gpt",
            "chrome", "instagram", "insta"
        ).any { s.contains(it) }

        // ---- Read recent mail / notes / messages ----
        val readApp = when {
            listOf("gmail", "inbox", "mail", "email").any { s.contains(it) } ->
                "Gmail"
            listOf("notes", "note", "keep").any {
                Regex("\\b$it\\b").containsMatchIn(s)
            } -> "Notes"
            else -> null
        }
        val recentWord = listOf(
            "recent", "latest", "pudhu", "puthu", "kadaisi", "last",
            "inbox", "new mail", "new message"
        ).any { s.contains(it) }
        val readWord = listOf(
            "enna", "ena", "sollu", "paarthu", "parthu", "paathu",
            "read", "padichu", "check", "summary", "iruku", "irukku",
            "kaatu", "show"
        ).any { Regex("\\b$it\\b").containsMatchIn(s) }
        val itemWord = listOf(
            "mail", "gmail", "email", "message", "note", "notes"
        ).any { s.contains(it) }
        if (readApp != null && recentWord && readWord && itemWord &&
            !s.contains("type pannu") && !s.contains("follow") &&
            !s.contains("message pannu")
        ) {
            return AgentCommand.AppFlow(readApp, readRecent = true)
        }
        // "inbox check pannu" / "mail check pannu"
        if (readApp == "Gmail" && s.contains("check") &&
            !s.contains("type")
        ) return AgentCommand.AppFlow("Gmail", readRecent = true)

        // ---- Tap icon/button, then type ----
        // Work on raw for typed-text casing; match case-insensitively.
        val tapType = Regex(
            "(?i)^(?:machi\\s+)?(.+?)\\s+(?:open\\s+(?:panni|pannu|pannunga)\\s+|la\\s+|le\\s+)?" +
                "(plus|new note|new|compose|search|add|create|edit|pencil|\\+)\\s*" +
                "(?:icon|button)?\\s*(?:click|tap|press|open|create)?\\s*" +
                "(?:panni|pannu|pannitu)?\\s*(?:adhula|athula|adula|adhule|ulla)?\\s*" +
                "(.+?)\\s+nu\\s+(?:type|ezhudhu|eludhu|write)\\s*(?:pannu|pannunga)?$"
        ).find(raw.trim())
        if (tapType != null) {
            val appName = cleanAppName(tapType.groupValues[1])
            val tap = tapType.groupValues[2].lowercase()
                .let { if (it == "+") "plus" else it }
            val text = tapType.groupValues[3].trim()
            if (appName.isNotEmpty() && text.isNotEmpty() &&
                appName.split(" ").size <= 3
            ) {
                return AgentCommand.AppFlow(appName, tapTarget = tap, typeText = text)
            }
        }
        // Tap icon only, no typing: "notes open panni plus icon click pannu"
        val tapOnly = Regex(
            "(?i)^(?:machi\\s+)?(.+?)\\s+(?:open\\s+(?:panni|pannu)\\s+|la\\s+|le\\s+)" +
                "(plus|new note|new|compose|search|add|create|edit|pencil|\\+)\\s*" +
                "(?:icon|button)?\\s*(?:click|tap|press)\\s*(?:pannu|panni)?$"
        ).find(raw.trim())
        if (tapOnly != null && !dedicated) {
            val appName = cleanAppName(tapOnly.groupValues[1])
            if (appName.isNotEmpty() && appName.split(" ").size <= 3) {
                return AgentCommand.AppFlow(
                    appName,
                    tapTarget = tapOnly.groupValues[2].lowercase()
                        .let { if (it == "+") "plus" else it }
                )
            }
        }
        // ---- Type in Notes/Gmail/Keep without an icon step ----
        if (!dedicated) {
            Regex(
                "(?i)^(?:machi\\s+)?(notes?|keep|google keep|gmail)\\s+" +
                    "(?:open\\s+(?:panni|pannu)\\s+|la\\s+|le\\s+)?" +
                    "(?:adhula\\s+|athula\\s+)?(.+?)\\s+nu\\s+" +
                    "(?:type|ezhudhu|eludhu|write)\\s*(?:pannu)?$"
            ).find(raw.trim())?.let { m ->
                val appName = cleanAppName(m.groupValues[1])
                val text = m.groupValues[2].trim()
                if (text.isNotEmpty()) {
                    return AgentCommand.AppFlow(appName, typeText = text)
                }
            }
            // "<text> nu notes la type pannu"
            Regex(
                "(?i)^(.+?)\\s+nu\\s+(notes?|keep|google keep|gmail)\\s+" +
                    "(?:la\\s+|le\\s+)?(?:type|ezhudhu|eludhu)\\s*(?:pannu)?$"
            ).find(raw.trim())?.let { m ->
                val text = m.groupValues[1].trim()
                if (text.isNotEmpty() && text.split(" ").size <= 12) {
                    return AgentCommand.AppFlow(
                        cleanAppName(m.groupValues[2]), typeText = text
                    )
                }
            }
        }
        // Icon+type with no app named: ask which app, with options.
        if (Regex("(?i)(plus|compose|new) (icon|button)? ?(click|tap) panni .+ nu type")
                .containsMatchIn(s)
        ) {
            return AgentCommand.Clarify(
                heard = raw.trim(),
                question = "Naan ketadhu '${raw.trim().take(80)}' machi. " +
                    "Endha app la plus click panni type panna? " +
                    "1) Notes 2) Gmail 3) WhatsApp. Number sollu, " +
                    "illa 'Notes open panni plus icon click panni hi nu " +
                    "type pannu' maari full-a sollu.",
                options = listOf("Notes", "Gmail", "WhatsApp")
            )
        }
        return null
    }

    private fun cleanAppName(rawApp: String): String {
        var app = norm(rawApp)
            .replace(Regex("\\b(machi|please|open|panni|pannu|la|le|app)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        app = when (app) {
            "note", "notes" -> "Notes"
            "keep", "google keep" -> "Keep"
            "gmail", "mail", "email", "inbox" -> "Gmail"
            else -> app.split(" ")
                .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
        }
        return app
    }

    /**
     * Route a canonical task to AppTask/Clarify, or null to fall
     * through to the dedicated flows. Claimed here:
     *  - Instagram: follow/unfollow/like/unlike/search/open-entity
     *    ("Instagram open panni VJ Siddhu vlogs page follow kudu")
     *  - YouTube: subscribe/unsubscribe/like/unlike/search-entity
     *    (play stays with parseYouTube's recovery flow)
     *  - follow/subscribe/like with entity, app implied by action
     *  - generic known app + entity + search/open/follow/like
     *  - missing entity/app for those actions -> Clarify (echo +
     *    question + options), never Unknown/Puriyala
     * Plain "instagram open pannu" stays OpenApp.
     */
    private fun parseCanonical(raw: String): AgentCommand? {
        val s = norm(raw)
        if (s.startsWith("type ") || s.startsWith("ezhudhu ") ||
            s.startsWith("tap ") || s.startsWith("click ") ||
            s.startsWith("share ") || s.startsWith("search ") ||
            s.contains("laptop") || s.contains("computer")
        ) return null
        val task = CanonicalIntent.parse(raw) ?: return null
        val app = task.app
        val action = task.action ?: return null

        val dedicatedApp = app in setOf(
            CanonicalApp.WHATSAPP, CanonicalApp.CHROME,
            CanonicalApp.ZOMATO, CanonicalApp.CHATGPT
        )
        if (dedicatedApp) return null
        if (app == CanonicalApp.YOUTUBE && action in setOf(
                CanonicalAction.PLAY, CanonicalAction.OPEN
            )
        ) return null
        if (action == CanonicalAction.OPEN && task.entity.isNullOrBlank()) {
            return null // plain app open, existing path
        }
        val claimed = when {
            app == CanonicalApp.INSTAGRAM -> true
            app == CanonicalApp.YOUTUBE -> action in setOf(
                CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE,
                CanonicalAction.LIKE, CanonicalAction.UNLIKE,
                CanonicalAction.SEARCH, CanonicalAction.FOLLOW,
                CanonicalAction.UNFOLLOW
            )
            action in setOf(
                CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW,
                CanonicalAction.LIKE, CanonicalAction.UNLIKE,
                CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE
            ) -> true
            app != null && !task.entity.isNullOrBlank() && action in setOf(
                CanonicalAction.SEARCH, CanonicalAction.OPEN,
                CanonicalAction.PLAY
            ) -> true
            else -> false
        }
        if (!claimed) return null

        if (!task.complete) {
            return AgentCommand.Clarify(
                heard = raw.trim(),
                question = task.clarifyQuestion
                    ?: CanonicalIntent.unknownClarify(raw),
                options = task.alternatives,
                pendingEntity = task.entity,
                pendingAction = action
            )
        }
        return AgentCommand.AppTask(
            app = app ?: return null,
            entity = task.entity,
            action = action,
            messageText = task.messageText
        )
    }

    /**
     * YouTube phrasings:
     *  youtube open panni <channel> channel la recent video play pannu
     *  youtube la <channel> oda latest video podu
     *  <channel> channel la pudhu video play pannu   (YouTube implied)
     *  youtube la <query> video play pannu / play <query> on youtube
     * "open panni" (not just "open pannu") must not fall through to
     * Unknown/Puriyala. Plain "youtube open pannu" stays OpenApp.
     */
    private fun parseYouTube(raw: String, s: String): AgentCommand? {
        if (s.startsWith("type ") || s.startsWith("ezhudhu ")) return null
        val hasYouTube = s.contains("youtube") || s.contains("you tube")
        val recent = Regex(
            "\\b(recent|latest|pudhu|puthu|new|kadaisi|last)\\s+video\\b" +
                "|\\bvideo\\s+(recent|latest)\\b"
        ).containsMatchIn(s)
        val channelWord = s.contains("channel")
        val playWord = Regex("\\b(play|podu|podunga)\\b").containsMatchIn(s)
        val videoWord = s.contains("video")
        val triggered = if (hasYouTube) {
            playWord || videoWord || channelWord || recent
        } else {
            channelWord && videoWord && playWord
        }
        if (!triggered) return null

        var body = norm(raw.replace(Regex("(?i)you\\s*tube"), " "))
        body = stripWhatsAppLead(body)
        body = body
            .replace(Regex("\\b(search panni|search pannu|search|thedu|thedi)\\b"), " ")
            .replace(Regex("\\b(open panni|open pannu|open pannunga|open|launch)\\b"), " ")
            .replace(Regex("\\b(recent|latest|pudhu|puthu|kadaisi|last|new)\\s+video\\b"), " ")
            .replace(Regex("\\bvideo\\s+(recent|latest)\\b"), " ")
            .replace(Regex("\\bchannel\\b"), " ")
            .replace(Regex("\\b(play pannu|play pannunga|play|podu|podunga)\\b"), " ")
            .replace(Regex("\\bvideo\\b"), " ")
            .replace(Regex("\\b(la|le|oda|udaya|in|on|adhula|athula|apram|aduthu|then|and)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        val queryNorm = clean(body)
        if (queryNorm.isEmpty() || queryNorm in listOf("music", "song")) return null

        // Recover original casing ("VJ Siddhu vlog") from the raw text.
        val wanted = queryNorm.split(" ")
        val tokens = raw.split(Regex("\\s+"))
            .map { it.trim('.', ',', '!', '?', '"', '\'') }
            .filter { it.isNotEmpty() }
        var query = queryNorm.split(" ")
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
        for (i in 0..tokens.size - wanted.size) {
            val window = tokens.subList(i, i + wanted.size)
            if (window.map { norm(it) } == wanted) {
                query = window.joinToString(" ")
                break
            }
        }
        return AgentCommand.YouTubePlay(
            query = query,
            recent = recent,
            channel = channelWord || recent
        )
    }

    /**
     * Chrome/Google/browser search phrasings — the app name and the
     * command scaffolding are never part of the query:
     *  chrome open panni new tamil movies lists nu -> new tamil movies list
     *  chrome open pannu adhula <query> nu search pannu
     *  chrome la <query> search pannu / google la <query> thedu
     *  open chrome and search <query>
     *  <query> nu chrome la search pannu
     * Plain "chrome open pannu" (no query) stays OpenApp.
     */
    private fun parseWebSearch(raw: String, s: String): AgentCommand? {
        if (s.startsWith("type ") || s.startsWith("ezhudhu ")) return null
        val browser = Regex("\\b(chrome|google chrome|browser)\\b").containsMatchIn(s)
        val googleSearch = s.contains("google la") || s.contains("google le") ||
            Regex("\\bgoogle\\b.*\\b(search|thedu)\\b").containsMatchIn(s) ||
            Regex("^google (open|search)\\b").containsMatchIn(s)
        if (!browser && !googleSearch) return null
        // A domain is a website open, not a search ("chrome la youtube.com").
        if (Regex("\\S+\\.(com|in|org|net)\\b").containsMatchIn(raw.lowercase())) return null

        var body = norm(raw)
        body = body.replace(Regex("\\b(google chrome|chrome|browser|google)\\b"), " ")
        val query = cleanSearchQuery(body)
        if (query.isEmpty()) {
            return if (browser) AgentCommand.OpenApp("Chrome") else null
        }
        return AgentCommand.WebSearch(query)
    }

    /**
     * Strip command scaffolding from a search query: leading
     * open-panni/adhula/la/search clusters and trailing
     * nu/search-pannu/thedu clusters, repeatedly. Internal query
     * words survive ("how to open bank account nu search pannu" keeps
     * "how to open bank account"). "lists" -> "list".
     */
    private fun cleanSearchQuery(body: String): String {
        var q = norm(body)
        if (q in listOf(
                "open", "open pannu", "open panni", "launch", "search",
                "search pannu", "thedu", "la", "adhula", ""
            )
        ) return ""
        val lead = Regex(
            "^(?:machi|please|pls|konjam|open panni|open pannu|open pannunga|open|launch|" +
                "adhula|athula|adula|adhule|in that|inside|ulla poi|ulla|poi|apram|" +
                "aduthu|then|and|la|le|search panni|search pannu|search|thedu|thedi)(?: +|$)"
        )
        while (true) {
            val next = q.replace(lead, "").trim()
            if (next == q) break
            q = next
        }
        // Trailing command cluster, possibly repeated ("nu search pannu").
        while (true) {
            val next = q.replace(
                Regex(
                    " +(?:nu +)?(?:la +|le +)?(?:search panni|search pannu|search|thedu|thedi|" +
                        "sollu|sollunga|kaatu|kaatunga|nu)$"
                ), ""
            ).trim()
            if (next == q) break
            q = next
        }
        q = q.replace(Regex("\\blists\\b"), "list")
        return clean(q)
    }

    /**
     * Patterns (contact and message must never swap — the message is
     * typed only inside the opened chat, the contact only into search):
     *  whatsapp la <contact> ku <message> nu message pannu
     *  whatsapp open pannu adhula <contact> ku <message> nu anupu
     *  <contact> ku whatsapp la <message> nu message pannu
     *  open whatsapp and send <message> to <contact>
     *  whatsapp la <contact> <message> nu message pannu   (no "ku")
     *  whatsapp <contact> <message>
     * A trailing "nu" is the Tanglish quotative ("hi nu sollu" = say
     * "hi"), never part of the message: "hi nu message pannu" -> "hi".
     * Only the trailing command cluster is stripped, so a message that
     * itself contains "message"/"pannu" survives intact.
     */
    private fun parseWhatsApp(raw: String, s: String): AgentCommand? {
        // Work on the normalized form; contact is title-cased back.
        var body = norm(raw.replace(Regex("(?i)whats\\s*app"), " "))
        body = stripWhatsAppLead(body)
        if (body.isEmpty()) return null

        // Recover the contact's original casing ("SanRemes", not
        // "Sanremes") from the raw utterance when it appears there.
        fun display(contact: String): String {
            val wanted = norm(contact).split(" ")
            val tokens = raw.split(Regex("\\s+"))
                .map { it.trim('.', ',', '!', '?', '"', '\'') }
                .filter { it.isNotEmpty() }
            for (i in 0..tokens.size - wanted.size) {
                val window = tokens.subList(i, i + wanted.size)
                if (window.map { norm(it) } == wanted) {
                    return window.joinToString(" ") {
                        it.replaceFirstChar { c -> c.uppercase() }
                    }
                }
            }
            return contact
        }

        // "<contact> ku <message> ..." — contact may be several words.
        Regex("^(.+?) ku (.+)$").find(body)?.let { m ->
            val contact = cleanWhatsAppContact(m.groupValues[1])
            val message = cleanWhatsAppMessage(m.groupValues[2])
            if (contact.isNotEmpty()) {
                return AgentCommand.WhatsAppMessage(display(contact), message.ifEmpty { "hi" })
            }
        }
        // English: "send hi to SanRemes" / "send a hi message to SanRemes".
        Regex("^send (?:a |an )?(.+?) to (.+)$").find(body)?.let { m ->
            val contact = cleanWhatsAppContact(m.groupValues[2])
            val message = cleanWhatsAppMessage(m.groupValues[1])
            if (contact.isNotEmpty() && message.isNotEmpty()) {
                return AgentCommand.WhatsAppMessage(display(contact), message)
            }
        }
        // English: "to SanRemes send hi message".
        Regex("^to (.+?) send (.+)$").find(body)?.let { m ->
            val contact = cleanWhatsAppContact(m.groupValues[1])
            val message = cleanWhatsAppMessage(m.groupValues[2])
            if (contact.isNotEmpty()) {
                return AgentCommand.WhatsAppMessage(display(contact), message.ifEmpty { "hi" })
            }
        }
        // No "ku": "<contact> <message> nu message pannu" / "sopna hi".
        // Contact is the first word here; multi-word names need "ku".
        val rest = cleanWhatsAppMessage(body)
        val words = rest.split(" ").filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        if (words.size == 1) {
            // "whatsapp open pannu" already stripped to empty above;
            // a lone remaining word is a contact to message "hi".
            val contact = cleanWhatsAppContact(words[0])
            return if (contact.isEmpty()) null
            else AgentCommand.WhatsAppMessage(display(contact), "hi")
        }
        val contact = cleanWhatsAppContact(words[0])
        if (contact.isEmpty()) return null
        val message = cleanWhatsAppMessage(words.drop(1).joinToString(" "))
        return AgentCommand.WhatsAppMessage(display(contact), message.ifEmpty { "hi" })
    }

    /** Leading open/location filler: "open pannu adhula", "la", "and"… */
    private fun stripWhatsAppLead(body: String): String {
        var out = body.trim()
        val lead = Regex(
            "^(?:machi|please|pls|konjam|open panni|open pannu|open pannunga|open|launch|panni|" +
                "adhula|athula|adula|adhule|adhil|in that|inside|ulla poi|ulla|" +
                "poi|apram|aduthu|then|and|la|le|ku) +"
        )
        while (true) {
            val next = out.replace(lead, "").trim()
            if (next == out) return out
            out = next
        }
    }

    private fun cleanWhatsAppContact(rawContact: String): String {
        var contact = stripWhatsAppLead(norm(rawContact))
        contact = contact
            .replace(Regex(" +(?:la|le|ku|open pannu|open)$"), "")
            .replace(Regex("\\b(?:message|msg|send|anupu|anuppu)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        contact = clean(contact)
        if (contact.isEmpty() || contact in listOf(
                "open", "la", "le", "hi", "message", "send", "adhula", "athula"
            )
        ) return ""
        return contact.split(" ")
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
    }

    /**
     * Strip exactly one trailing command cluster ("nu message pannu",
     * "nu anupu", "send pannu", "nu sollu", bare "nu"/"message") and a
     * leading "send". Internal words are kept: "message paathiya nu
     * message pannu" -> "message paathiya", "velai pannu nu sollu" ->
     * "velai pannu".
     */
    private fun cleanWhatsAppMessage(rawMessage: String): String {
        var message = stripWhatsAppLead(norm(rawMessage))
        message = message.replace(Regex("^send +"), "").trim()
        message = message.replace(
            Regex(
                " +(?:nu +)?(?:message +|msg +)?" +
                    "(?:pannu|pannunga|anupu|anuppu|send pannu|send|sollu|sollunga|kelu|kelunga)$"
            ), ""
        ).trim()
        message = message.replace(Regex(" +(?:nu|message|msg)$"), "").trim()
        return message.trim('"', '\'', ' ')
    }

    /**
     * Yes/no confirmation in Tanglish/English/Tamil.
     * Negation anywhere wins: "ok vendam" / "aama illa" / "okay but no"
     * must never count as yes — a wrong yes sends the message.
     */
    fun isYes(s: String): Boolean {
        if (isNo(s)) return false
        val tokens = norm(s).split(" ").filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        // Pure yes utterance only: every token must be yes-vocabulary.
        // A leading "seri/ok/aama" on a *command* ("seri youtube open
        // pannu", "ok delete pannu") heard by a confirmation listen
        // must never approve a pending send/order/call.
        val vocab = setOf("yes", "aama", "aamaa", "ama", "ok", "okay",
            "seri", "sari", "pannu", "send", "anupu", "anuppu", "confirm",
            "machi", "da", "ஆமா", "சரி")
        val core = setOf("yes", "aama", "aamaa", "ama", "ok", "okay",
            "seri", "sari", "pannu", "send", "anupu", "anuppu", "confirm",
            "ஆமா", "சரி")
        return tokens.all { it in vocab } && tokens.any { it in core }
    }

    fun isNo(s: String): Boolean {
        val n = norm(s)
        val tokens = n.split(" ")
        return listOf("no", "illa", "vendam", "vendaam", "cancel", "stop", "niruthu",
            "don't", "dont", "இல்லை", "வேண்டாம்").any { it in tokens }
    }
}
