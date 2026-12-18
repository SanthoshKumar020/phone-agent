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

    fun parse(rawInput: String): AgentCommand {
        val raw = rawInput.trim()
        val s = norm(raw)
        if (s.isEmpty()) return AgentCommand.Unknown(raw)

        if (s in listOf("stop", "niruthu", "niruthidu", "cancel", "vendaam", "vendam", "leave")) {
            return AgentCommand.Stop
        }
        if (s.contains("back") || s.contains("pinnaadi") || s.contains("pinnadi")) return AgentCommand.Back
        if (s == "home" || s.contains("home po") || s.contains("home screen")) return AgentCommand.Home
        if (s.contains("scroll down") || s.contains("keela scroll") || s == "scroll" ||
            s.contains("scroll pannu") || s.contains("keezha po")
        ) return AgentCommand.ScrollDown
        if (s.contains("scroll up") || s.contains("mela scroll") || s.contains("mel scroll")) {
            return AgentCommand.ScrollUp
        }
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
        // "whatsapp sopna hi" -> contact = first word, rest = message
        val words = clean(bodyNorm).split(" ").filter { it.isNotEmpty() }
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

    /** Yes/no confirmation in Tanglish/English/Tamil. */
    fun isYes(s: String): Boolean {
        val n = norm(s)
        return listOf("yes", "aama", "aamaa", "ama", "ok", "okay", "seri", "sari", "pannu",
            "send pannu", "anupu", "confirm", "ஆமா", "சரி").any { n == it || n.startsWith("$it ") }
    }

    fun isNo(s: String): Boolean {
        val n = norm(s)
        return listOf("no", "illa", "vendam", "vendaam", "cancel", "stop", "niruthu",
            "இல்லை", "வேண்டாம்").any { n == it || n.startsWith("$it ") }
    }
}
