package com.santhosh.phoneagent

/**
 * Canonical Tanglish intent schema (research: machi-tanglish-intent).
 *
 * Every app task is the same four slots, in ANY word order:
 *   {app, entity, action, message_text} + confidence + missing slots.
 * "Instagram open panni VJ Siddhu vlogs page follow kudu",
 * "VJ Siddhu vlogs ah insta la follow pannu" and
 * "Follow pannu machi, insta la vj siddhu vlogs ah" must all compile
 * to the same task. Slots are extracted independently (app aliases,
 * action-stem lexicon, Tamil case suffixes), never positionally and
 * never one regex per sentence.
 *
 * Pure logic, no Android dependencies: JVM-testable. The engine only
 * executes a task whose required slots are present; otherwise it
 * speaks [CanonicalTask.clarifyQuestion] — echo what was heard, ask
 * one targeted question, offer options. Bare "Puriyala" is banned.
 */

enum class CanonicalApp(
    val display: String,
    val pkg: String,
    val aliases: List<String>
) {
    INSTAGRAM("Instagram", "com.instagram.android",
        listOf("instagram", "insta", "ig")),
    YOUTUBE("YouTube", "com.google.android.youtube",
        listOf("youtube", "you tube", "yt")),
    WHATSAPP("WhatsApp", "com.whatsapp",
        listOf("whatsapp", "whats app", "wa")),
    CHROME("Chrome", "com.android.chrome",
        listOf("google chrome", "chrome", "browser")),
    ZOMATO("Zomato", "com.application.zomato", listOf("zomato")),
    CHATGPT("ChatGPT", "com.openai.chatgpt",
        listOf("chatgpt", "chat gpt", "gpt")),
    SPOTIFY("Spotify", "com.spotify.music", listOf("spotify")),
    TELEGRAM("Telegram", "org.telegram.messenger", listOf("telegram")),
    SWIGGY("Swiggy", "in.swiggy.android", listOf("swiggy")),
    AMAZON("Amazon", "in.amazon.mShop.android.shopping", listOf("amazon")),
    FLIPKART("Flipkart", "com.flipkart.android", listOf("flipkart")),
    LINKEDIN("LinkedIn", "com.linkedin.android", listOf("linkedin")),
    GMAIL("Gmail", "com.google.android.gm", listOf("gmail")),
    MAPS("Google Maps", "com.google.android.apps.maps",
        listOf("google maps", "maps"));

    /** Web fallback when the app is not installed (never a dead end). */
    fun webUrl(entity: String?, action: CanonicalAction?): String {
        val q = java.net.URLEncoder.encode(entity.orEmpty(), "UTF-8")
        return when (this) {
            INSTAGRAM -> if (!entity.isNullOrBlank() && !entity.contains(' '))
                "https://www.instagram.com/${entity.removePrefix("@")}/"
            else "https://www.instagram.com/explore/search/keyword/?q=$q"
            YOUTUBE -> "https://www.youtube.com/results?search_query=$q"
            WHATSAPP -> "https://web.whatsapp.com/"
            CHROME -> "https://www.google.com/search?q=$q"
            ZOMATO -> "https://www.zomato.com/search?q=$q"
            CHATGPT -> "https://chatgpt.com/?q=$q"
            SPOTIFY -> "https://open.spotify.com/search/$q"
            TELEGRAM -> "https://web.telegram.org/"
            SWIGGY -> "https://www.swiggy.com/search?query=$q"
            AMAZON -> "https://www.amazon.in/s?k=$q"
            FLIPKART -> "https://www.flipkart.com/search?q=$q"
            LINKEDIN -> "https://www.linkedin.com/search/results/all/?keywords=$q"
            GMAIL -> "https://mail.google.com/"
            MAPS -> "https://www.google.com/maps/search/$q"
        }
    }

    fun playStoreUrl(): String =
        "https://play.google.com/store/apps/details?id=$pkg"
}

enum class CanonicalAction {
    OPEN, SEARCH, FOLLOW, UNFOLLOW, LIKE, UNLIKE,
    SUBSCRIBE, UNSUBSCRIBE, MESSAGE, PLAY, ASK, ORDER;

    val tanglish: String
        get() = when (this) {
            OPEN -> "open"; SEARCH -> "search"; FOLLOW -> "follow"
            UNFOLLOW -> "unfollow"; LIKE -> "like"; UNLIKE -> "like edu"
            SUBSCRIBE -> "subscribe"; UNSUBSCRIBE -> "unsubscribe"
            MESSAGE -> "message"; PLAY -> "play"; ASK -> "kelvi"
            ORDER -> "order"
        }

    /** Toggle actions must read current state before tapping. */
    val isToggle: Boolean
        get() = this in setOf(FOLLOW, LIKE, SUBSCRIBE)
    val isUndoToggle: Boolean
        get() = this in setOf(UNFOLLOW, UNLIKE, UNSUBSCRIBE)
}

data class CanonicalTask(
    val app: CanonicalApp?,
    val entity: String?,
    val action: CanonicalAction?,
    val messageText: String? = null,
    val confidence: Double = 0.0,
    val missingSlots: List<String> = emptyList(),
    val alternatives: List<String> = emptyList(),
    val clarifyQuestion: String? = null,
    val inferredApp: Boolean = false,
    val raw: String = ""
) {
    val complete: Boolean get() = missingSlots.isEmpty() && action != null

    /** Tanglish echo spoken while executing / confirming. */
    fun echo(): String = buildString {
        append("Seri machi")
        app?.let { append(", ${it.display} la") }
        entity?.takeIf { it.isNotBlank() }?.let { append(" $it ah") }
        action?.let { append(" ${it.tanglish} panren") }
        append(".")
    }
}

object CanonicalIntent {

    // ---------------------------------------------------------- lexicon

    /** Action stems: English stem + Tamil verbalizer, all spellings. */
    private val actionStems: List<Pair<CanonicalAction, List<String>>> = listOf(
        CanonicalAction.UNFOLLOW to listOf("unfollow"),
        CanonicalAction.UNSUBSCRIBE to listOf("unsubscribe"),
        CanonicalAction.FOLLOW to listOf("follow"),
        CanonicalAction.SUBSCRIBE to listOf("subscribe", "bell"),
        CanonicalAction.LIKE to listOf("like", "heart"),
        CanonicalAction.MESSAGE to listOf("message", "msg", "anupu", "anuppu", "anuppunga"),
        CanonicalAction.ORDER to listOf("order", "vaangu", "vangu"),
        CanonicalAction.PLAY to listOf("play"),
        CanonicalAction.ASK to listOf("kelu", "kelunga", "ask", "explain"),
        CanonicalAction.SEARCH to listOf("search", "thedu", "thedi", "kandupidi", "kandupuddi"),
        CanonicalAction.OPEN to listOf("open", "thora", "thorandhu", "thorakku", "launch")
    )

    /** Tamil-script function words -> roman keys (entity stays verbatim). */
    private val tamilScript = mapOf(
        "பண்ணு" to "pannu", "பண்ணுங்க" to "pannunga", "பண்ணி" to "panni",
        "ஓபன்" to "open", "திற" to "thora", "தேடு" to "thedu",
        "அனுப்பு" to "anupu", "சொல்லு" to "sollu", "கேளு" to "kelu",
        "ல" to "la", "கு" to "ku", "அ" to "ah", "நு" to "nu",
        "இன்ஸ்டாகிராம்" to "instagram", "யூடியூப்" to "youtube",
        "வாட்ஸ்அப்" to "whatsapp", "குரோம்" to "chrome",
        "ஃபாலோ" to "follow", "லைக்" to "like"
    )

    /** Verb markers / filler / suffixes carrying no slot. */
    private val scaffolding = setOf(
        "pannu", "panu", "paannu", "pannunga", "pannidu", "pannitu",
        "panni", "panniten", "sei", "seiyu", "sey", "seidu", "podu",
        "podunga", "podhu", "kudu", "kudunga", " kodu", "kodu",
        "machi", "da", "di", "please", "pls", "konjam", "seekiram",
        "apram", "approm", "aduthu", "then", "and", "seri", "sari",
        "ok", "okay", "ipo", "ippo", "enakku", "enaku", "enna",
        "la", "le", "il", "ula", "ah", "ai", "a", "ku", "kku", "ukku",
        "kitta", "kita", "oda", "nu", "endru", "adhula", "athula",
        "adula", "adhule", "ulla", "poi", "in", "on", "to", "the",
        "page", "profile", "account", "channel", "video", "song",
        "paattu", "pattu", "recent", "latest", "pudhu", "puthu",
        "new", "oru", "that", "this", "adhai", "athai", "idha"
    )

    fun normalize(raw: String): String {
        var s = raw.lowercase()
        for ((ta, roman) in tamilScript) s = s.replace(ta, " $roman ")
        s = s.replace(Regex("[.,!?;:'\"()\\[\\]]"), " ")
        s = s.replace("-", " ") // instagram-la -> instagram la
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Split a glued Tamil suffix: instagramla -> instagram,
     * anirudhah -> anirudh, ammaku -> amma. Only for app aliases and
     * longer tokens, so names like "kamala" survive intact.
     */
    private fun stripGluedSuffix(token: String): String {
        for (suffix in listOf("kitta", "kku", "ukku", "ula", "la", "ah", "ku")) {
            if (token.length > suffix.length + 2 && token.endsWith(suffix)) {
                val stem = token.dropLast(suffix.length)
                val isApp = CanonicalApp.values().any { stem in it.aliases }
                if (isApp || token.length >= 8) return stem
            }
        }
        return token
    }

    private fun tokens(raw: String): List<String> =
        normalize(raw).split(" ").filter { it.isNotEmpty() }
            .map { stripGluedSuffix(it) }

    /** Self-correction: keep the final intent ("youtube illa, insta la X"). */
    private fun correctedSegment(raw: String): String {
        val s = normalize(raw)
        for (marker in listOf(" illa ", " maathu ", " adhukku badhila ", " wait ")) {
            val idx = s.lastIndexOf(marker)
            if (idx > 0) {
                val after = s.substring(idx + marker.length)
                val afterTokens = tokens(after)
                if (detectApp(afterTokens) != null ||
                    detectAction(afterTokens) != null
                ) return after
            }
        }
        return raw
    }

    private fun detectApp(tokens: List<String>): CanonicalApp? {
        // Multi-word aliases first ("chat gpt", "you tube", "whats app").
        val joined = tokens.joinToString(" ")
        for (app in CanonicalApp.values()) {
            for (alias in app.aliases) {
                if (alias.contains(' ') &&
                    (" $joined ").contains(" $alias ")
                ) return app
            }
        }
        for (token in tokens) {
            for (app in CanonicalApp.values()) {
                if (token in app.aliases) return app
            }
        }
        // ASR confusions, only with supporting context.
        if ("instant" in tokens && detectAction(tokens) == CanonicalAction.FOLLOW)
            return CanonicalApp.INSTAGRAM
        if ("tomato" in tokens &&
            tokens.any { it in setOf("order", "dosa", "biryani", "food", "saapadu") }
        ) return CanonicalApp.ZOMATO
        // Bare "google" = Chrome search unless another app was named.
        if ("google" in tokens) return CanonicalApp.CHROME
        return null
    }

    private fun detectAction(tokens: List<String>): CanonicalAction? {
        // "like edu" = unlike, checked before plain like.
        if ("like" in tokens && tokens.any { it in setOf("edu", "eduthudu", "remove") })
            return CanonicalAction.UNLIKE
        for ((action, stems) in actionStems) {
            if (tokens.any { it in stems }) return action
        }
        // "video/song podu" = play it (like/follow/subscribe podu
        // already matched their stems above).
        if (tokens.any { it in setOf("podu", "podunga", "podhu") } &&
            tokens.any { it in setOf("video", "song", "paattu", "pattu") }
        ) return CanonicalAction.PLAY
        return null
    }

    /** App implied by the action alone (confidence one tier lower). */
    private fun impliedApp(action: CanonicalAction?): CanonicalApp? = when (action) {
        CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW -> CanonicalApp.INSTAGRAM
        CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE,
        CanonicalAction.PLAY -> CanonicalApp.YOUTUBE
        CanonicalAction.MESSAGE -> CanonicalApp.WHATSAPP
        CanonicalAction.ORDER -> CanonicalApp.ZOMATO
        CanonicalAction.ASK -> CanonicalApp.CHATGPT
        else -> null
    }

    /**
     * Entity = what is left after removing app aliases, action stems
     * and scaffolding. Original casing recovered from the raw text.
     * For MESSAGE, "<contact> ku <message> nu" splits entity/message.
     */
    private fun extractEntity(
        raw: String,
        tokens: List<String>,
        app: CanonicalApp?,
        action: CanonicalAction?
    ): Pair<String?, String?> {
        if (action == CanonicalAction.MESSAGE) {
            val ku = tokens.indexOfFirst { it in setOf("ku", "kku", "ukku") }
            if (ku > 0) {
                val contact = cleanEntityTokens(tokens.subList(0, ku), app, action)
                val message = tokens.subList(ku + 1, tokens.size)
                    .takeWhile { it != "nu" }
                    .filter { it !in scaffolding }
                    .joinToString(" ")
                if (contact.isNotEmpty()) {
                    return displayCase(raw, contact) to message.ifEmpty { null }
                }
            }
        }
        val entity = cleanEntityTokens(tokens, app, action)
        return (if (entity.isEmpty()) null else displayCase(raw, entity)) to null
    }

    private fun cleanEntityTokens(
        tokens: List<String>,
        app: CanonicalApp?,
        action: CanonicalAction?
    ): String {
        val aliasTokens = CanonicalApp.values()
            .flatMap { it.aliases }.flatMap { it.split(" ") }.toSet() +
            setOf("google", "instant", "tomato")
        val stemTokens = actionStems.flatMap { it.second }.toSet()
        return tokens.filter { token ->
            token !in aliasTokens && token !in stemTokens &&
                token !in scaffolding && token.length > 1
        }.joinToString(" ")
    }

    /** Recover "VJ Siddhu vlogs" casing from the raw utterance. */
    private fun displayCase(raw: String, entityNorm: String): String {
        val wanted = entityNorm.split(" ")
        val rawTokens = raw.split(Regex("\\s+"))
            .map { it.trim('.', ',', '!', '?', '"', '\'', '-') }
            .filter { it.isNotEmpty() }
        for (i in 0..rawTokens.size - wanted.size) {
            val window = rawTokens.subList(i, i + wanted.size)
            if (window.map { stripGluedSuffix(normalize(it)) } == wanted) {
                return window.joinToString(" ")
            }
        }
        return entityNorm.split(" ")
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
    }

    /**
     * Compile an utterance to the canonical schema, or null when it is
     * not an app task at all (no app and no app-action) — the caller
     * then falls through to the rest of the parser.
     */
    fun parse(rawInput: String): CanonicalTask? {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return null
        val segment = correctedSegment(raw)
        val tokens = tokens(segment)
        if (tokens.isEmpty()) return null

        var app = detectApp(tokens)
        var action = detectAction(tokens)
        if (app == null && action == null) return null
        // "open pannu" with an entity but no app is the generic
        // open-app path, not a canonical task.
        if (app == null && action == CanonicalAction.OPEN) return null
        if (app == null && action == CanonicalAction.SEARCH) return null

        val (entity, messageText) = extractEntity(segment, tokens, app, action)
        var inferred = false
        if (app == null) {
            app = impliedApp(action)
            inferred = app != null
        }
        if (action == null && app != null) {
            // App + entity, no verb: open/search the entity in the app.
            action = if (entity != null) CanonicalAction.SEARCH
                     else CanonicalAction.OPEN
        }

        val missing = mutableListOf<String>()
        val needsEntity = action in setOf(
            CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW,
            CanonicalAction.LIKE, CanonicalAction.UNLIKE,
            CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE,
            CanonicalAction.MESSAGE, CanonicalAction.PLAY,
            CanonicalAction.ORDER, CanonicalAction.ASK,
            CanonicalAction.SEARCH
        )
        if (needsEntity && entity.isNullOrBlank()) missing.add("entity")
        if (app == null) missing.add("app")
        if (action == CanonicalAction.MESSAGE && messageText.isNullOrBlank() &&
            entity != null
        ) {
            // Message body defaults to "hi" in the WhatsApp flow;
            // not a missing slot worth blocking on.
        }

        val confidence = when {
            missing.isNotEmpty() -> 0.55
            inferred -> 0.78
            else -> 0.95
        }
        val alternatives = if ("app" in missing) {
            listOf("Instagram", "YouTube", "WhatsApp")
        } else emptyList()
        val clarify = if (missing.isEmpty()) null
            else clarifyFor(raw, app, entity, action, missing)
        return CanonicalTask(
            app = app, entity = entity, action = action,
            messageText = messageText, confidence = confidence,
            missingSlots = missing, alternatives = alternatives,
            clarifyQuestion = clarify, inferredApp = inferred, raw = raw
        )
    }

    /** Echo + one targeted question + options/example. Never bare. */
    fun clarifyFor(
        raw: String,
        app: CanonicalApp?,
        entity: String?,
        action: CanonicalAction?,
        missing: List<String>
    ): String {
        val heard = raw.trim().take(80)
        return when {
            "entity" in missing && app == null &&
                action == CanonicalAction.LIKE ->
                "Naan ketadhu '$heard' machi. Screen la ippo irukkuradha " +
                    "like panna va, illa oru page/video va? " +
                    "'Instagram la Anirudh post like pannu' maari sollu."
            "entity" in missing && app != null && action != null ->
                "Naan ketadhu '$heard' machi. ${app.display} open pandren, " +
                    "aana yaara ${action.tanglish} panna? Peru sollu, illa " +
                    "'${app.display} la Anirudh ah ${action.tanglish} pannu' " +
                    "maari sollu."
            "app" in missing && entity != null && action != null ->
                "Naan ketadhu '$heard' machi. $entity ah ${action.tanglish} " +
                    "panna va? Enga — 1) Instagram 2) YouTube 3) WhatsApp? " +
                    "Number sollu."
            "entity" in missing && action != null ->
                "Naan ketadhu '$heard' machi. Yaara ${action.tanglish} " +
                    "panna? Peru sollu, illa 'Instagram la Anirudh ah " +
                    "${action.tanglish} pannu' maari sollu."
            else -> unknownClarify(raw)
        }
    }

    /** The never-Puriyala fallback: echo, options, example phrasings. */
    fun unknownClarify(raw: String): String {
        val heard = raw.trim().take(80)
        return "Naan ketadhu '$heard' machi, adha eppadi seiyanum nu " +
            "confirm panna mudiyala. Indha maari sollu paaralam: " +
            "1) 'Instagram la VJ Siddhu vlogs ah follow pannu' " +
            "2) 'YouTube la Rahman song play pannu' " +
            "3) 'WhatsApp la Arun ku hi nu message pannu' " +
            "4) 'Chrome la new Tamil movies list search pannu'. " +
            "Illa peru type pannidu, naan continue panren."
    }

    /** App-not-installed: exactly 3 choices, pending task preserved. */
    fun appMissingQuestion(app: CanonicalApp, entity: String?): String {
        val what = entity?.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
        return "Machi, ${app.display} phone la illa. " +
            "1) Play Store la install pannava? " +
            "2) Chrome la ${app.display} website la$what paakava? " +
            "3) Vendam, cancel pannidu. Number sollu."
    }

    // --------------------------------------------------- toggle safety

    enum class ToggleDecision { TAP, ALREADY_DONE, CONFIRM_UNDO, NOT_FOUND }

    /**
     * Follow/like/subscribe are state-setting, not taps: read the
     * current button state first. Already Following/Subscribed/Liked
     * -> NEVER tap (that would unfollow/unsubscribe/unlike).
     * Undo actions only on explicit words + caller confirmation.
     */
    fun toggleDecision(
        action: CanonicalAction,
        visibleLabels: List<String>
    ): ToggleDecision {
        val labels = visibleLabels.map { normalize(it) }.filter { it.isNotEmpty() }
        fun has(vararg wanted: String) = labels.any { label ->
            wanted.any { label == it || label.startsWith("$it ") }
        }
        return when (action) {
            CanonicalAction.FOLLOW -> when {
                has("following", "requested", "follow back") ->
                    ToggleDecision.ALREADY_DONE
                has("follow") -> ToggleDecision.TAP
                else -> ToggleDecision.NOT_FOUND
            }
            CanonicalAction.UNFOLLOW -> when {
                has("following", "requested") -> ToggleDecision.CONFIRM_UNDO
                has("follow") -> ToggleDecision.ALREADY_DONE
                else -> ToggleDecision.NOT_FOUND
            }
            CanonicalAction.SUBSCRIBE -> when {
                has("subscribed", "unsubscribe") -> ToggleDecision.ALREADY_DONE
                has("subscribe") -> ToggleDecision.TAP
                else -> ToggleDecision.NOT_FOUND
            }
            CanonicalAction.UNSUBSCRIBE -> when {
                has("subscribed", "unsubscribe") -> ToggleDecision.CONFIRM_UNDO
                has("subscribe") -> ToggleDecision.ALREADY_DONE
                else -> ToggleDecision.NOT_FOUND
            }
            CanonicalAction.LIKE -> when {
                has("liked", "unlike", "remove like") ->
                    ToggleDecision.ALREADY_DONE
                has("like") -> ToggleDecision.TAP
                else -> ToggleDecision.NOT_FOUND
            }
            CanonicalAction.UNLIKE -> when {
                has("liked", "unlike", "remove like") ->
                    ToggleDecision.CONFIRM_UNDO
                has("like") -> ToggleDecision.ALREADY_DONE
                else -> ToggleDecision.NOT_FOUND
            }
            else -> ToggleDecision.NOT_FOUND
        }
    }

    fun alreadyDoneText(app: CanonicalApp, entity: String?,
                        action: CanonicalAction): String {
        val who = entity?.takeIf { it.isNotBlank() } ?: app.display
        return when (action) {
            CanonicalAction.FOLLOW, CanonicalAction.UNFOLLOW ->
                "$who ah already follow pannirukka machi, marupadiyum tap pannala"
            CanonicalAction.SUBSCRIBE, CanonicalAction.UNSUBSCRIBE ->
                "$who ku already subscribe pannirukka machi, tap pannala"
            CanonicalAction.LIKE, CanonicalAction.UNLIKE ->
                "Already like pannirukka machi, marupadiyum tap pannala"
            else -> "Already pannirukka machi"
        }
    }

    // ------------------------------------------------ popup / stuck

    /** Safe popup dismiss labels — exact match only. */
    val safeDismissLabels = listOf(
        "Not now", "Later", "Skip", "No thanks", "Maybe later",
        "Close", "Dismiss", "Got it", "Continue"
    )

    /** Never tap these as a "dismiss": consent, money, destruction. */
    private val forbiddenDismiss = setOf(
        "allow", "accept", "agree", "i agree", "subscribe",
        "start trial", "pay", "delete", "open app", "install",
        "turn on", "enable", "yes", "ok"
    )

    fun safeDismissLabel(visibleLabels: List<String>): String? {
        for (label in visibleLabels) {
            val n = normalize(label)
            if (n in forbiddenDismiss) continue
            safeDismissLabels.firstOrNull { normalize(it) == n }
                ?.let { return it }
        }
        return null
    }

    /** Login/OTP/CAPTCHA wall: pause for the user, never type secrets. */
    fun isLoginWall(visibleLabels: List<String>): Boolean {
        val labels = visibleLabels.map { normalize(it) }
        val login = labels.any {
            it == "log in" || it == "login" || it == "sign in" ||
                it.startsWith("log in ") || it.contains("enter otp") ||
                it.contains("verification code") || it.contains("captcha")
        }
        val content = labels.any {
            it == "follow" || it == "following" || it == "subscribe" ||
                it == "subscribed" || it == "search"
        }
        return login && !content
    }

    /** Screen fingerprint for stuck detection (package + texts). */
    fun screenHash(pkg: String, visibleLabels: List<String>): Int {
        var h = pkg.hashCode()
        for (label in visibleLabels.take(40)) {
            h = h * 31 + normalize(label).hashCode()
        }
        return h
    }

    /** Same screen after the same action 3x, or A->B->A loop = stuck. */
    fun isStuck(history: List<Int>): Boolean {
        if (history.size >= 3 &&
            history.takeLast(3).distinct().size == 1
        ) return true
        if (history.size >= 4) {
            val last4 = history.takeLast(4)
            if (last4[0] == last4[2] && last4[1] == last4[3] &&
                last4[0] != last4[1]
            ) return true
        }
        return false
    }
}

/**
 * Call-flow decisions (pure, testable). After the user confirms,
 * MACHI places the call itself: ACTION_CALL when CALL_PHONE is
 * granted, otherwise dialer + automatic call-button tap. It never
 * asks the user to press the dial button.
 */
object CallLogic {
    enum class CallPlan { DIRECT_CALL, DIAL_AND_TAP, NO_NUMBER }

    /** Keep + and digits; drop spaces/dashes/brackets. */
    fun normalizeNumber(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val trimmed = raw.trim()
        val plus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        return if (plus && digits.isNotEmpty()) "+$digits" else digits
    }

    fun isCallableNumber(raw: String?): Boolean {
        val n = normalizeNumber(raw)
        val digits = n.removePrefix("+")
        return digits.length in 7..15 && digits.all { it.isDigit() }
    }

    fun plan(hasCallPermission: Boolean, number: String?): CallPlan = when {
        !isCallableNumber(number) -> CallPlan.NO_NUMBER
        hasCallPermission -> CallPlan.DIRECT_CALL
        else -> CallPlan.DIAL_AND_TAP
    }

    /** Spoken confirmation shows only the last 4 digits. */
    fun masked(number: String?): String {
        val n = normalizeNumber(number)
        return if (n.length <= 4) n else "…${n.takeLast(4)}"
    }

    /** Call-button labels/descriptions in dialer UIs (exact-ish). */
    val callButtonLabels = listOf(
        "call", "dial", "voice call", "call button", "make call"
    )
    val callButtonIdHints = listOf(
        "dialpad_floating_action_button", "floating_action_button",
        "call_button", "btn_call", "dial_button", "fab"
    )

    fun isCallButton(label: String, desc: String, resourceId: String): Boolean {
        val l = CanonicalIntent.normalize(label)
        val d = CanonicalIntent.normalize(desc)
        val id = resourceId.lowercase()
        if (l in listOf("end call", "decline", "reject") ||
            d in listOf("end call", "decline", "reject")
        ) return false
        return l in callButtonLabels || d in callButtonLabels ||
            d.startsWith("call ") ||
            callButtonIdHints.any { id.contains(it) }
    }
}
