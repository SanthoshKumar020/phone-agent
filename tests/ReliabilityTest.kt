package com.santhosh.phoneagent

/**
 * Worker 6 reliability tests: Tanglish parser edges, stop interrupt,
 * confirmation (negation wins), contact disambiguation, FSM
 * transitions / stale turns, security risk gates.
 *
 * Run (JVM, no device):
 *   kotlinc -cp android.jar -d /tmp/classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/{CommandParser,ContactResolver,Core,Security,RecoveryLogic}.kt \
 *     tests/ReliabilityTest.kt
 *   java -cp /tmp/classes.jar:android.jar:kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.ReliabilityTestKt
 */
private var passed = 0
private var failed = 0

private fun rcheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

private fun parse(s: String) = CommandParser.parse(s)

fun main() {
    // ---------- Tanglish parser: navigation / apps ----------
    rcheck("open-app-tanglish", parse("YouTube open pannu") == AgentCommand.OpenApp("youtube"))
    rcheck("open-app-english", parse("open youtube") == AgentCommand.OpenApp("youtube"))
    rcheck("bare-app", parse("youtube") == AgentCommand.OpenApp("youtube"))
    rcheck("scroll-down-keela", parse("keela scroll pannu") == AgentCommand.ScrollDown)
    rcheck("scroll-up-mela", parse("mela scroll pannu") == AgentCommand.ScrollUp)
    rcheck("scroll-up-english", parse("scroll up") == AgentCommand.ScrollUp)
    rcheck("back-pinnadi", parse("pinnadi po") == AgentCommand.Back)
    rcheck("home-po", parse("home po") == AgentCommand.Home)
    rcheck("read-screen", parse("screen la enna irukku") == AgentCommand.ReadScreen)
    rcheck("tap-english", parse("tap save") == AgentCommand.TapText("save"))
    rcheck("tap-tanglish", parse("save click pannu") == AgentCommand.TapText("save"))
    rcheck("type-preserves-case", parse("type Hello World") == AgentCommand.TypeText("Hello World"))
    rcheck("website-bare-domain", parse("youtube.com open pannu") ==
        AgentCommand.OpenWebsite("https://youtube.com"))
    rcheck("website-open-domain", parse("open youtube.com") ==
        AgentCommand.OpenWebsite("https://youtube.com"))
    rcheck("settings-wifi", parse("settings wifi open pannu") == AgentCommand.OpenSettings("wifi"))
    rcheck("empty-unknown", parse("") is AgentCommand.Unknown)
    rcheck("blank-unknown", parse("   ") is AgentCommand.Unknown)
    rcheck("filler-only-unknown", parse("machi") is AgentCommand.Unknown)
    rcheck("long-unknown", parse("sing a song for me please now") is AgentCommand.Unknown)

    // ---------- Tanglish parser: tasks ----------
    val wa = parse("WhatsApp la Arun ku naalaiku meeting irukku nu message pannu")
    rcheck("whatsapp-contact", wa is AgentCommand.WhatsAppMessage && wa.contact == "Arun")
    rcheck("whatsapp-short", parse("whatsapp arun hi") ==
        AgentCommand.WhatsAppMessage("Arun", "hi"))
    rcheck("whatsapp-open-is-app", parse("whatsapp open pannu") ==
        AgentCommand.OpenApp("WhatsApp"))
    // Screenshot bug: "hi nu" was searched in WhatsApp instead of
    // opening the SanRemes chat and typing "hi" in the message box.
    // Contact and message must extract cleanly in every phrasing.
    for ((utterance, expected) in listOf(
        "WhatsApp la SanRemes ku hi nu message pannu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "WhatsApp open pannu adhula SanRemes ku hi nu message pannu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "WhatsApp open pannu SanRemes ku hi message anupu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "open whatsapp and in that to SanRemes send hi message" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "open whatsapp and send hi to SanRemes" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "SanRemes ku WhatsApp la hi nu message pannu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "WhatsApp la SanRemes hi nu message pannu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "WhatsApp la SanRemes ku hi nu sollu" to
            AgentCommand.WhatsAppMessage("SanRemes", "hi"),
        "WhatsApp la Karthik Raja ku hi nu anupu" to
            AgentCommand.WhatsAppMessage("Karthik Raja", "hi"),
        "WhatsApp la Arun ku naalaiku meeting irukku nu message pannu" to
            AgentCommand.WhatsAppMessage("Arun", "naalaiku meeting irukku"),
        "WhatsApp la Arun ku message paathiya nu message pannu" to
            AgentCommand.WhatsAppMessage("Arun", "message paathiya"),
        "WhatsApp la Arun ku velai pannu nu sollu" to
            AgentCommand.WhatsAppMessage("Arun", "velai pannu"),
        "WhatsApp la Arun ku vendam nu message pannu" to
            AgentCommand.WhatsAppMessage("Arun", "vendam"),
        "WhatsApp la Arun ku stop nu message pannu" to
            AgentCommand.WhatsAppMessage("Arun", "stop")
    )) {
        rcheck("whatsapp-variant[$utterance]", parse(utterance) == expected)
    }
    // YouTube channel/recent-video: "open panni" used to fall to
    // Unknown ("Puriyala machi").
    for ((utterance, expected) in listOf(
        "YouTube open panni VJ Siddhu vlog channel la recent video play pannu" to
            AgentCommand.YouTubePlay("VJ Siddhu vlog", recent = true, channel = true),
        "YouTube la VJ Siddhu vlog channel oda latest video play pannu" to
            AgentCommand.YouTubePlay("VJ Siddhu vlog", recent = true, channel = true),
        "YouTube la VJ Siddhu vlog recent video podu" to
            AgentCommand.YouTubePlay("VJ Siddhu vlog", recent = true, channel = true),
        "VJ Siddhu vlog channel la pudhu video play pannu" to
            AgentCommand.YouTubePlay("VJ Siddhu vlog", recent = true, channel = true),
        "YouTube open pannu apram VJ Siddhu vlog channel la recent video play pannu" to
            AgentCommand.Multi(listOf(
                AgentCommand.OpenApp("youtube"),
                AgentCommand.YouTubePlay("VJ Siddhu vlog", recent = true, channel = true)
            )),
        "YouTube la python tutorial video play pannu" to
            AgentCommand.YouTubePlay("python tutorial", recent = false, channel = false),
        "play lofi beats on youtube" to
            AgentCommand.YouTubePlay("lofi beats", recent = false, channel = false)
    )) {
        rcheck("youtube-variant[$utterance]", parse(utterance) == expected)
    }
    rcheck("youtube-open-stays-app", parse("YouTube open pannu") ==
        AgentCommand.OpenApp("youtube"))
    rcheck("zomato-dish", parse("Zomato la masala dosa order pannu") ==
        AgentCommand.ZomatoOrder("masala dosa"))
    rcheck("chatgpt-question", parse("ChatGPT la how to cook idly nu kelu") ==
        AgentCommand.ChatGptAsk("how to cook idly"))
    rcheck("call-tanglish", parse("Arun ku call pannu") == AgentCommand.CallContact("arun"))
    rcheck("call-english", parse("call Arun") == AgentCommand.CallContact("arun"))
    rcheck("timer", parse("timer 5 minutes") == AgentCommand.Timer(5))
    rcheck("reminder-hours", (parse("remind me in 2 hours to study")
        as AgentCommand.Reminder).minutesFromNow == 120L)
    rcheck("reminder-nimisham", (parse("10 nimisham la remind pannu study")
        as AgentCommand.Reminder).minutesFromNow == 10L)
    rcheck("torch-on", parse("torch on pannu") == AgentCommand.Flashlight(true))
    rcheck("torch-off", parse("torch off pannu") == AgentCommand.Flashlight(false))
    rcheck("volume-tanglish", parse("satham adhigam") == AgentCommand.MediaControl("volume_up"))
    rcheck("media-next", parse("next song") == AgentCommand.MediaControl("next"))
    rcheck("weather-tanglish", parse("mazhai varuma") == AgentCommand.Weather)
    rcheck("news", parse("news sollu") == AgentCommand.News)
    rcheck("battery-status", parse("battery evlo irukku") == AgentCommand.PhoneStatus)
    rcheck("notifications", parse("notification kaatu") == AgentCommand.ReadNotifications)
    rcheck("memory-recall", parse("enna nyabagam irukku") == AgentCommand.MemoryRecall)
    rcheck("memory-forget", parse("marandhudu address") == AgentCommand.MemoryForget("address"))
    rcheck("search-tanglish", parse("google la python jobs search pannu") is AgentCommand.WebSearch)
    // Chrome bug: whole command was searched. App + open-panni + nu
    // scaffolding must strip, query only.
    for ((utterance, expected) in listOf(
        "Chrome open panni new tamil movies lists nu" to
            AgentCommand.WebSearch("new tamil movies list"),
        "chrome open pannu adhula new tamil movies list nu search pannu" to
            AgentCommand.WebSearch("new tamil movies list"),
        "chrome la python jobs search pannu" to
            AgentCommand.WebSearch("python jobs"),
        "google la python jobs search pannu" to
            AgentCommand.WebSearch("python jobs"),
        "google open panni best biryani near me nu thedu" to
            AgentCommand.WebSearch("best biryani near me"),
        "open chrome and search new tamil movies list" to
            AgentCommand.WebSearch("new tamil movies list"),
        "new tamil movies list nu chrome la search pannu" to
            AgentCommand.WebSearch("new tamil movies list"),
        "browser open panni weather tomorrow nu" to
            AgentCommand.WebSearch("weather tomorrow"),
        "chrome la how to open bank account nu search pannu" to
            AgentCommand.WebSearch("how to open bank account"),
        "search pannu new tamil movies lists" to
            AgentCommand.WebSearch("new tamil movies list"),
        "search new tamil movies list" to
            AgentCommand.WebSearch("new tamil movies list")
    )) {
        rcheck("websearch-variant[$utterance]", parse(utterance) == expected)
    }
    rcheck("chrome-open-stays-app", parse("chrome open pannu") ==
        AgentCommand.OpenApp("Chrome"))
    rcheck("chrome-bare-open-app", parse("open chrome") ==
        AgentCommand.OpenApp("Chrome"))
    rcheck("share", parse("share hello machi") == AgentCommand.ShareText("hello machi"))
    rcheck("multi-apram", (parse("YouTube open pannu apram scroll pannu")
        as AgentCommand.Multi).parts.size == 2)
    rcheck("routine-save", parse("routine save morning: youtube open pannu apram scroll pannu") ==
        AgentCommand.RoutineSave("morning", "youtube open pannu apram scroll pannu"))
    rcheck("routine-run-tanglish", parse("morning routine pannu") ==
        AgentCommand.RoutineRun("morning"))
    rcheck("routine-run-english", parse("routine morning run pannu") ==
        AgentCommand.RoutineRun("morning"))
    rcheck("scroll-until-tanglish", parse("Settings varum varai scroll pannu") ==
        AgentCommand.ScrollUntil("settings"))
    rcheck("scroll-until-english", parse("scroll until settings") ==
        AgentCommand.ScrollUntil("settings"))
    rcheck("undo-last", parse("last action undo") == AgentCommand.Undo)
    rcheck("privacy-kaatu", parse("privacy kaatu") == AgentCommand.PrivacyDashboard)
    rcheck("health-ellam-ok", parse("ellam ok va") == AgentCommand.HealthCheck)

    // ---------- Laptop routing must not leak to phone intents ----------
    rcheck("laptop-open", parse("laptop la chrome open pannu") is AgentCommand.LaptopCommand)
    rcheck("laptop-screen", parse("laptop la screen la enna irukku") is AgentCommand.LaptopCommand)
    rcheck("computer-screen", parse("computer la screen la enna irukku") is AgentCommand.LaptopCommand)
    rcheck("laptop-scroll", parse("laptop la scroll pannu") is AgentCommand.LaptopCommand)
    rcheck("laptop-whatsapp", parse("laptop la whatsapp open pannu") is AgentCommand.LaptopCommand)

    // ---------- Stop interrupt: anywhere, but not message content ----------
    for (s in listOf("stop", "machi stop", "stop machi", "vendam", "vendaam machi",
        "cancel pannu", "niruthu", "youtube open pannu vendam", "leave", "வேண்டாம்")) {
        rcheck("stop[$s]", parse(s) == AgentCommand.Stop && CommandParser.isStopPhrase(s))
    }
    rcheck("stop-not-in-whatsapp-body",
        parse("WhatsApp la Arun ku vendam nu message pannu") is AgentCommand.WhatsAppMessage)
    rcheck("stop-word-in-whatsapp-body",
        parse("WhatsApp la Arun ku stop nu message pannu") is AgentCommand.WhatsAppMessage)
    rcheck("strong-stop-beats-whatsapp",
        CommandParser.isStopPhrase("WhatsApp la Arun ku hi message pannu machi stop"))
    rcheck("stop-not-in-type", parse("type stop") == AgentCommand.TypeText("stop"))
    rcheck("stop-not-in-search", parse("google la stop search pannu") is AgentCommand.WebSearch)
    rcheck("stop-not-in-routine-teach",
        parse("routine save x: youtube open pannu") is AgentCommand.RoutineSave)
    rcheck("no-stop-empty", !CommandParser.isStopPhrase(""))

    // ---------- Confirmation: yes/no, negation always wins ----------
    for (s in listOf("yes", "aama machi", "ok", "seri pannu", "confirm pannu",
        "send pannu", "ஆமா")) {
        rcheck("confirm-yes[$s]", CommandParser.isYes(s) && !CommandParser.isNo(s))
    }
    for (s in listOf("no", "illa", "vendam", "இல்லை")) {
        rcheck("confirm-no[$s]", CommandParser.isNo(s) && !CommandParser.isYes(s))
    }
    // Ambiguous / negated answers must never count as yes (send safety).
    for (s in listOf("ok vendam", "aama illa", "okay but no", "seri illa vendam")) {
        rcheck("confirm-negation-wins[$s]", !CommandParser.isYes(s) && CommandParser.isNo(s))
    }
    rcheck("confirm-garbage-neither",
        !CommandParser.isYes("enna sollra") && !CommandParser.isNo("enna sollra"))

    // ---------- Contact disambiguation ----------
    fun cand(id: Long, name: String) = ContactResolver.ContactCandidate(id, name)
    val karthiks = listOf(cand(1, "Karthik Kumar"), cand(2, "Karthik Raja"), cand(3, "Arun"))
    rcheck("contact-ambiguous-ask",
        ContactResolver.resolve("Karthik", karthiks).decision == ContactResolver.Decision.ASK)
    rcheck("contact-exact-auto",
        ContactResolver.resolve("Arun", karthiks).decision == ContactResolver.Decision.AUTO)
    rcheck("contact-full-name-auto",
        ContactResolver.resolve("Karthik Raja", karthiks).decision == ContactResolver.Decision.AUTO)
    rcheck("contact-word-order-auto",
        ContactResolver.resolve("Raja Karthik", karthiks).decision == ContactResolver.Decision.AUTO)
    rcheck("contact-none", ContactResolver.resolve("Zebra", karthiks).decision ==
        ContactResolver.Decision.NONE)
    rcheck("contact-empty-none", ContactResolver.resolve("", karthiks).decision ==
        ContactResolver.Decision.NONE)
    rcheck("contact-no-candidates-none", ContactResolver.resolve("Arun", emptyList()).decision ==
        ContactResolver.Decision.NONE)
    // Same display name, different people: always ask, never guess.
    val twins = listOf(cand(1, "Arun Kumar"), cand(2, "Arun Kumar"))
    rcheck("contact-same-name-ask",
        ContactResolver.resolve("Arun Kumar", twins).decision == ContactResolver.Decision.ASK)
    // Tanglish spelling variants + honorifics.
    rcheck("contact-phonetic-sopna",
        ContactResolver.resolve("Sopna", listOf(cand(1, "Sobna"))).decision ==
            ContactResolver.Decision.AUTO)
    rcheck("contact-phonetic-long-vowel",
        ContactResolver.resolve("Kaarthik", listOf(cand(1, "Karthik Raja"))).decision ==
            ContactResolver.Decision.AUTO)
    rcheck("contact-honorific-stripped",
        ContactResolver.normalize("Arun anna") == "arun")
    rcheck("contact-normalize-punct",
        ContactResolver.normalize("  Arun-Kumar, S. ") == "arun kumar s")
    // Duplicate candidate ids (same contact, several numbers) rank once.
    val dupIds = listOf(cand(5, "Arun Kumar"), cand(5, "Arun Kumar"), cand(6, "Arun Kumar"))
    rcheck("contact-rank-dedupes-id",
        ContactResolver.rank("Arun Kumar", dupIds).map { it.candidate.id } == listOf(5L, 6L))
    rcheck("contact-rank-skips-blank",
        ContactResolver.rank("Arun", listOf(cand(1, ""), cand(2, "Arun")))
            .map { it.candidate.id } == listOf(2L))
    rcheck("contact-rank-limit",
        ContactResolver.rank("Arun", (1L..10L).map { cand(it, "Arun $it") }, limit = 3).size == 3)
    rcheck("levenshtein", ContactResolver.levenshtein("kitten", "sitting") == 3)
    rcheck("edit-similarity-exact", ContactResolver.editSimilarity("arun", "arun") == 1.0)

    // ---------- FSM transitions / stale turns ----------
    MachiStatus.state = MachiState.OFFLINE
    rcheck("fsm-illegal-blocked", !MachiStatus.transition(MachiState.EXECUTING) &&
        MachiStatus.state == MachiState.OFFLINE)
    rcheck("fsm-self-ok", MachiStatus.transition(MachiState.OFFLINE))
    val happyPath = listOf(
        MachiState.INITIALIZING, MachiState.STANDBY, MachiState.WAKE_VERIFY,
        MachiState.WAKE_WORD_DETECTED, MachiState.LISTENING, MachiState.ENDPOINTING,
        MachiState.THINKING, MachiState.WAITING_FOR_CONFIRMATION,
        MachiState.EXECUTING, MachiState.SPEAKING, MachiState.STANDBY)
    rcheck("fsm-happy-path", happyPath.all { MachiStatus.transition(it) } &&
        MachiStatus.state == MachiState.STANDBY)
    rcheck("fsm-standby-to-executing-illegal-skip",
        MachiStatus.transition(MachiState.EXECUTING)) // STANDBY->EXECUTING is allowed (typed cmd)
    rcheck("fsm-executing-to-wake-illegal",
        !MachiStatus.transition(MachiState.WAKE_VERIFY) &&
            MachiStatus.state == MachiState.EXECUTING)
    rcheck("fsm-error-recovery", MachiStatus.transition(MachiState.ERROR) &&
        MachiStatus.transition(MachiState.STANDBY))
    rcheck("fsm-paused-call", MachiStatus.transition(MachiState.PAUSED_CALL) &&
        !MachiStatus.transition(MachiState.LISTENING) &&
        MachiStatus.transition(MachiState.STANDBY))
    rcheck("fsm-offline-from-standby", MachiStatus.transition(MachiState.OFFLINE))
    val t1 = MachiStatus.newTurn()
    val t2 = MachiStatus.newTurn()
    rcheck("fsm-turn-monotonic", t2 > t1)
    rcheck("fsm-stale-turn-dropped", !MachiStatus.isCurrent(t1) && MachiStatus.isCurrent(t2))

    // ---------- Security risk gates ----------
    rcheck("risk-whatsapp-medium",
        Security.risk(AgentCommand.WhatsAppMessage("Arun", "hi")) == Risk.MEDIUM)
    rcheck("risk-open-low", Security.risk(AgentCommand.OpenApp("YouTube")) == Risk.LOW)
    rcheck("risk-type-otp-never",
        Security.risk(AgentCommand.TypeText("otp 123456")) == Risk.NEVER)
    rcheck("risk-type-plain-medium",
        Security.risk(AgentCommand.TypeText("hello")) == Risk.MEDIUM)
    rcheck("sensitive-card-digits", Security.isSensitive("4111 1111 1111 1111"))
    rcheck("sensitive-password", Security.isSensitive("my password is hunter2"))
    rcheck("not-sensitive-plain", !Security.isSensitive("naalaiku meeting irukku"))
    rcheck("needs-confirm-whatsapp",
        Security.needsConfirm(AgentCommand.WhatsAppMessage("Arun", "hi")))
    rcheck("needs-confirm-open-no", !Security.needsConfirm(AgentCommand.OpenApp("YouTube")))
    rcheck("needs-confirm-laptop",
        Security.needsConfirm(AgentCommand.LaptopCommand("chrome open pannu")))

    // ---------- Self-recovery: WhatsApp avatar popup ----------
    // Screenshot 19 Dec 02:59: exact-name tap hit the avatar, profile
    // photo popup opened, flow stuck. Avatar must never rank, tap
    // point must be the row text area, popup must classify + recover.
    fun node(
        label: String = "", desc: String = "", id: String = "",
        cls: String = "", l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0,
        clickable: Boolean = false, editable: Boolean = false
    ) = RecoveryLogic.ScreenNode(label, desc, id, cls, l, t, r, b, clickable, editable)
    val W = 1080
    val avatar = node(desc = "SanRemes", cls = "android.widget.ImageView",
        l = 24, t = 400, r = 174, b = 550, clickable = true)
    val title = node(label = "SanRemes", cls = "android.widget.TextView",
        l = 210, t = 420, r = 520, b = 480)
    val row = node(label = "SanRemes", cls = "android.view.ViewGroup",
        l = 0, t = 380, r = 1080, b = 580, clickable = true)
    val snippet = node(label = "...WhatsApp la Sopna ku hi message pannu",
        l = 210, t = 490, r = 900, b = 545)
    rcheck("recovery-avatar-detected", RecoveryLogic.isAvatarLike(avatar, W))
    rcheck("recovery-title-not-avatar", !RecoveryLogic.isAvatarLike(title, W))
    rcheck("recovery-row-not-avatar", !RecoveryLogic.isAvatarLike(row, W))
    val ranked = RecoveryLogic.rankChatRowCandidates(
        listOf(avatar, snippet, title, row), "SanRemes", W)
    rcheck("recovery-avatar-never-ranked", avatar !in ranked)
    rcheck("recovery-snippet-never-ranked", snippet !in ranked)
    rcheck("recovery-wide-row-first", ranked.firstOrNull() == row)
    val rankedNoRow = RecoveryLogic.rankChatRowCandidates(
        listOf(avatar, title), "SanRemes", W)
    rcheck("recovery-title-only-candidate", rankedNoRow == listOf(title))
    for (attempt in 0..2) {
        val (x, y) = RecoveryLogic.chatRowTapPoint(title, W, attempt)
        rcheck("recovery-tap-text-area-$attempt",
            RecoveryLogic.tapXInSafeBand(x, W) && x > avatar.right &&
                y.toInt() == title.centerY)
    }
    val retryXs = (0..2).map { RecoveryLogic.chatRowTapPoint(title, W, it).first }
    rcheck("recovery-retry-tap-shifts", retryXs.distinct().size == 3)
    // Exact-tap ranking (YouTube channel etc.) also excludes avatar.
    rcheck("recovery-exact-excludes-avatar",
        RecoveryLogic.rankExactCandidates(listOf(avatar, title), "SanRemes", W)
            .firstOrNull() == title)
    // Popup screen as in the screenshot: search behind, big photo,
    // message + info icons, no message box.
    val popupNodes = listOf(
        node(label = "SanRemes", cls = "android.widget.EditText",
            id = "com.whatsapp:id/search_input", l = 120, t = 90, r = 820, b = 190,
            editable = true),
        node(label = "Chats", l = 48, t = 430, r = 200, b = 490),
        node(label = "SanRemes", cls = "android.widget.TextView",
            l = 130, t = 560, r = 420, b = 620),
        node(desc = "SanRemes", cls = "android.widget.ImageView",
            id = "com.whatsapp:id/profile_photo",
            l = 110, t = 540, r = 970, b = 1400, clickable = true),
        node(desc = "Message", cls = "android.widget.ImageButton",
            l = 330, t = 1430, r = 450, b = 1550, clickable = true),
        node(desc = "Info", cls = "android.widget.ImageButton",
            l = 640, t = 1430, r = 760, b = 1550, clickable = true)
    )
    rcheck("recovery-popup-classified",
        RecoveryLogic.classifyWhatsApp(popupNodes, "SanRemes", W) ==
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP)
    rcheck("recovery-popup-message-action",
        RecoveryLogic.popupMessageAction(popupNodes, W)?.desc == "Message")
    rcheck("recovery-popup-tap-message-first",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP, 0, true) ==
            RecoveryLogic.NextAction.TAP_POPUP_MESSAGE)
    rcheck("recovery-popup-then-back",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP, 1, true) ==
            RecoveryLogic.NextAction.BACK_AND_RETRY)
    rcheck("recovery-popup-no-icon-back",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP, 0, false) ==
            RecoveryLogic.NextAction.BACK_AND_RETRY)
    rcheck("recovery-bounded-give-up",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP,
            RecoveryLogic.MAX_CHAT_ATTEMPTS, true) ==
            RecoveryLogic.NextAction.GIVE_UP)
    // Chat open / search / chat-list classification.
    val chatNodes = listOf(
        node(label = "SanRemes", l = 200, t = 100, r = 500, b = 170),
        node(desc = "Message", id = "com.whatsapp:id/entry",
            cls = "android.widget.EditText",
            l = 40, t = 2100, r = 880, b = 2230, editable = true)
    )
    rcheck("recovery-chat-open",
        RecoveryLogic.classifyWhatsApp(chatNodes, "SanRemes", W) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    rcheck("recovery-chat-done",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN, 0, false) ==
            RecoveryLogic.NextAction.DONE)
    val searchNodes = listOf(
        node(label = "SanRemes", id = "com.whatsapp:id/search_input",
            cls = "android.widget.EditText",
            l = 120, t = 90, r = 820, b = 190, editable = true),
        avatar, title, snippet
    )
    rcheck("recovery-search-results",
        RecoveryLogic.classifyWhatsApp(searchNodes, "SanRemes", W) ==
            RecoveryLogic.WhatsAppScreen.SEARCH_RESULTS)
    rcheck("recovery-search-retry-text",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.SEARCH_RESULTS, 0, false) ==
            RecoveryLogic.NextAction.RETRY_TEXT_TAP)
    val homeNodes = listOf(
        node(desc = "Search", l = 900, t = 90, r = 1020, b = 210, clickable = true),
        node(label = "Chats", l = 80, t = 2250, r = 240, b = 2320),
        node(label = "Updates", l = 340, t = 2250, r = 520, b = 2320),
        node(label = "Calls", l = 820, t = 2250, r = 960, b = 2320)
    )
    rcheck("recovery-chat-list-home-not-unknown",
        RecoveryLogic.classifyWhatsApp(homeNodes, "SanRemes", W) ==
            RecoveryLogic.WhatsAppScreen.CHAT_LIST)
    rcheck("recovery-unknown-back-then-give-up",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.WhatsAppScreen.UNKNOWN, 0, false) ==
            RecoveryLogic.NextAction.BACK_AND_RETRY &&
            RecoveryLogic.decideWhatsApp(
                RecoveryLogic.WhatsAppScreen.UNKNOWN,
                RecoveryLogic.MAX_CHAT_ATTEMPTS, false) ==
                RecoveryLogic.NextAction.GIVE_UP)
    // "Messages" header is not a popup message action.
    rcheck("recovery-messages-header-not-action",
        RecoveryLogic.popupMessageAction(
            listOf(node(label = "Messages", l = 48, t = 300, r = 300, b = 360,
                clickable = true)), W) == null)

    // ---------- Self-recovery: YouTube Latest shelf ----------
    // Screenshot: channel card + "Latest from..." video visible, not
    // tapped, stuck on results. Latest video must rank first, channel
    // card excluded, playback verified, strategies bounded.
    val ytResults = listOf(
        node(label = "VJ Siddhu vlog", id = "com.google.android.youtube:id/search_edit_text",
            cls = "android.widget.EditText",
            l = 140, t = 80, r = 900, b = 180, editable = true),
        node(label = "All", l = 40, t = 220, r = 160, b = 300, clickable = true),
        node(label = "Filters", desc = "Filters",
            l = 900, t = 220, r = 1040, b = 300, clickable = true),
        // Channel card
        node(label = "VJ Siddhu vlog", cls = "android.view.ViewGroup",
            l = 0, t = 340, r = 1080, b = 640, clickable = true),
        node(desc = "VJ Siddhu vlog", cls = "android.widget.ImageView",
            l = 40, t = 380, r = 220, b = 560, clickable = true),
        node(label = "Subscribe", l = 760, t = 460, r = 1020, b = 560,
            clickable = true),
        node(label = "View channel", l = 40, t = 660, r = 420, b = 740,
            clickable = true),
        // Latest shelf
        node(label = "Latest from VJ Siddhu vlog",
            l = 40, t = 800, r = 900, b = 880),
        node(label = "Chennai street food tour full vlog episode",
            l = 40, t = 1250, r = 1000, b = 1400),
        node(label = "VJ Siddhu vlog • 120K views • 2 days ago",
            l = 40, t = 1410, r = 900, b = 1480),
        node(label = "Older video title that should not win first",
            l = 40, t = 1900, r = 1000, b = 2050)
    )
    rcheck("yt-results-classified",
        RecoveryLogic.classifyYouTube(ytResults, "VJ Siddhu vlog") ==
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS)
    rcheck("yt-latest-section-found",
        RecoveryLogic.latestSectionY(ytResults) == 880)
    rcheck("yt-view-channel-found", RecoveryLogic.hasViewChannel(ytResults))
    val ytTitles = RecoveryLogic.rankVideoTitleCandidates(
        ytResults, "VJ Siddhu vlog", W,
        RecoveryLogic.latestSectionY(ytResults)!!)
    rcheck("yt-latest-video-first",
        ytTitles.firstOrNull()?.label ==
            "Chennai street food tour full vlog episode")
    rcheck("yt-views-line-not-title",
        ytTitles.none { it.label.contains("views") })
    rcheck("yt-channel-name-not-title",
        ytTitles.none { it.normLabel == "vj siddhu vlog" })
    val ytCards = RecoveryLogic.rankVideoCardCandidates(
        ytResults, "VJ Siddhu vlog", W, 2400, 0)
    rcheck("yt-channel-card-excluded",
        ytCards.none { it.normLabel == "vj siddhu vlog" })
    rcheck("yt-decide-latest-first",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 0,
            hasLatest = true, hasViewChannel = true, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.TAP_LATEST_VIDEO)
    rcheck("yt-decide-view-channel-second",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 1,
            hasLatest = true, hasViewChannel = true, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.TAP_VIEW_CHANNEL_THEN_VIDEOS)
    rcheck("yt-decide-no-latest-channel",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 0,
            hasLatest = false, hasViewChannel = false, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.TAP_CHANNEL_THEN_VIDEOS)
    rcheck("yt-decide-bounded",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS,
            RecoveryLogic.MAX_YOUTUBE_ATTEMPTS,
            hasLatest = true, hasViewChannel = true, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.GIVE_UP)
    val ytPlaying = listOf(
        node(desc = "Pause", l = 480, t = 400, r = 600, b = 520, clickable = true),
        node(label = "Chennai street food tour full vlog episode",
            l = 40, t = 700, r = 1000, b = 850),
        node(desc = "Like", l = 40, t = 900, r = 200, b = 1000, clickable = true),
        node(desc = "Share", l = 300, t = 900, r = 460, b = 1000, clickable = true),
        node(label = "Subscribe", l = 700, t = 900, r = 1020, b = 1000,
            clickable = true)
    )
    rcheck("yt-playing-classified",
        RecoveryLogic.classifyYouTube(ytPlaying, "VJ Siddhu vlog") ==
            RecoveryLogic.YouTubeScreen.PLAYING)
    rcheck("yt-playing-done",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.PLAYING, 0,
            hasLatest = false, hasViewChannel = false, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.DONE)
    val ytChannel = listOf(
        node(label = "VJ Siddhu vlog", l = 300, t = 300, r = 800, b = 380),
        node(label = "Subscribe", l = 40, t = 500, r = 1040, b = 620,
            clickable = true),
        node(label = "Videos", l = 200, t = 700, r = 400, b = 780, clickable = true),
        node(label = "Playlists", l = 450, t = 700, r = 700, b = 780,
            clickable = true),
        node(label = "Community", l = 750, t = 700, r = 1040, b = 780,
            clickable = true)
    )
    rcheck("yt-channel-page-classified",
        RecoveryLogic.classifyYouTube(ytChannel, "VJ Siddhu vlog") ==
            RecoveryLogic.YouTubeScreen.CHANNEL_PAGE)
    rcheck("yt-unknown-back-retry",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.UNKNOWN, 0,
            hasLatest = false, hasViewChannel = false, channelRequest = true) ==
            RecoveryLogic.YouTubeAction.BACK_AND_RETRY)
    val (ytX, ytY) = RecoveryLogic.videoTapPoint(ytTitles.first(), W)
    rcheck("yt-tap-point-safe-band",
        RecoveryLogic.tapXInSafeBand(ytX, W) &&
            ytY.toInt() == ytTitles.first().centerY)

    // Sponsored ad top + channel card + Latest clipped at bottom
    // (screenshot 19 Dec): ad never tapped, scroll to Latest first.
    val ytAdResults = listOf(
        node(label = "vj siddhu vlogs", cls = "android.widget.EditText",
            l = 140, t = 80, r = 900, b = 180, editable = true),
        // Sponsored card
        node(label = "Amazing product offer video title here",
            l = 40, t = 300, r = 1000, b = 430),
        node(label = "Sponsored", l = 40, t = 450, r = 300, b = 520),
        node(label = "Watch", l = 40, t = 560, r = 500, b = 660,
            clickable = true),
        node(label = "Sign up", l = 540, t = 560, r = 1040, b = 660,
            clickable = true),
        // Channel card
        node(label = "Vj Siddhu Vlogs", l = 300, t = 900, r = 900, b = 1000),
        node(label = "View channel", l = 540, t = 1100, r = 1040, b = 1200,
            clickable = true),
        // Latest shelf clipped at bottom (H=2400)
        node(label = "Latest from Vj Siddhu Vlogs",
            l = 40, t = 2050, r = 900, b = 2140),
        node(label = "London pocket full vlog episode one title",
            l = 40, t = 2320, r = 1000, b = 2470)
    )
    rcheck("yt-ad-title-excluded",
        RecoveryLogic.rankVideoTitleCandidates(
            ytAdResults, "vj siddhu vlogs", W, 0, 2400)
            .none { it.label.contains("Amazing product") })
    rcheck("yt-ad-cta-never-candidate",
        RecoveryLogic.rankVideoTitleCandidates(
            ytAdResults, "vj siddhu vlogs", W, 0, 2400)
            .none { it.normLabel in setOf("watch", "sign up") } &&
        RecoveryLogic.rankVideoCardCandidates(
            ytAdResults, "vj siddhu vlogs", W, 2400, 0)
            .none { it.normLabel in setOf("watch", "sign up") })
    rcheck("yt-latest-clipped-needs-scroll",
        RecoveryLogic.latestNeedsScroll(
            ytAdResults, "vj siddhu vlogs", W, 2400))
    rcheck("yt-decide-scroll-to-latest",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 0,
            hasLatest = true, hasViewChannel = true,
            channelRequest = true, latestNeedsScroll = true,
            scrollsDone = 0) ==
            RecoveryLogic.YouTubeAction.SCROLL_TO_LATEST)
    rcheck("yt-decide-scroll-aggressive-to-5",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 0,
            hasLatest = true, hasViewChannel = true,
            channelRequest = true, latestNeedsScroll = true,
            scrollsDone = 4) ==
            RecoveryLogic.YouTubeAction.SCROLL_TO_LATEST)
    rcheck("yt-decide-scroll-bounded-then-tap",
        RecoveryLogic.decideYouTube(
            RecoveryLogic.YouTubeScreen.SEARCH_RESULTS, 0,
            hasLatest = true, hasViewChannel = true,
            channelRequest = true, latestNeedsScroll = true,
            scrollsDone = 5) ==
            RecoveryLogic.YouTubeAction.TAP_LATEST_VIDEO)
    // Deep-link handle from the channel card; emails never match.
    rcheck("yt-handle-extracted",
        RecoveryLogic.youtubeHandle(listOf(
            node(label = "@VjSiddhuVlog", l = 300, t = 1500, r = 700, b = 1580)
        )) == "@VjSiddhuVlog")
    rcheck("yt-handle-email-rejected",
        RecoveryLogic.youtubeHandle(listOf(
            node(label = "mail me at a@b.com please", l = 0, t = 0, r = 900, b = 80)
        )) == null)
    // After scrolling, Latest title fully visible -> tappable, no scroll.
    val ytScrolled = listOf(
        node(label = "Latest from Vj Siddhu Vlogs",
            l = 40, t = 300, r = 900, b = 390),
        node(label = "London pocket full vlog episode one title",
            l = 40, t = 900, r = 1000, b = 1050)
    )
    rcheck("yt-latest-visible-no-scroll",
        !RecoveryLogic.latestNeedsScroll(
            ytScrolled, "vj siddhu vlogs", W, 2400))
    rcheck("yt-latest-visible-title-first",
        RecoveryLogic.rankVideoTitleCandidates(
            ytScrolled, "vj siddhu vlogs", W, 390, 2400)
            .firstOrNull()?.label ==
            "London pocket full vlog episode one title")

    // Confirmation resume (19 Dec 03:21): answered from MACHI ->
    // relaunch WhatsApp; still in WhatsApp -> stay; task started in
    // MACHI itself -> stay; unknown captured -> stay.
    rcheck("resume-from-machi-relaunches-whatsapp",
        RecoveryLogic.decideConfirmResume(
            "com.whatsapp", "com.santhosh.phoneagent",
            "com.santhosh.phoneagent") ==
            RecoveryLogic.ResumeAction.RELAUNCH_TARGET)
    rcheck("resume-still-in-whatsapp-stays",
        RecoveryLogic.decideConfirmResume(
            "com.whatsapp", "com.whatsapp",
            "com.santhosh.phoneagent") ==
            RecoveryLogic.ResumeAction.STAY)
    rcheck("resume-task-in-machi-stays",
        RecoveryLogic.decideConfirmResume(
            "com.santhosh.phoneagent", "com.whatsapp",
            "com.santhosh.phoneagent") ==
            RecoveryLogic.ResumeAction.STAY)
    rcheck("resume-unknown-captured-stays",
        RecoveryLogic.decideConfirmResume(
            "", "com.santhosh.phoneagent",
            "com.santhosh.phoneagent") ==
            RecoveryLogic.ResumeAction.STAY)
    rcheck("resume-other-app-relaunches",
        RecoveryLogic.decideConfirmResume(
            "com.instagram.android", "com.android.chrome",
            "com.santhosh.phoneagent") ==
            RecoveryLogic.ResumeAction.RELAUNCH_TARGET)
    // WhatsApp send recovery decisions.
    rcheck("send-not-foreground-relaunches",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.UNKNOWN, 0,
            foreground = false, draftPresent = false,
            sendVisible = false) ==
            RecoveryLogic.SendAction.RELAUNCH_APP)
    rcheck("send-chat-draft-send-visible-taps",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN, 0,
            foreground = true, draftPresent = true,
            sendVisible = true) ==
            RecoveryLogic.SendAction.TAP_SEND)
    rcheck("send-draft-lost-retypes",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN, 1,
            foreground = true, draftPresent = false,
            sendVisible = false) ==
            RecoveryLogic.SendAction.RETYPE_DRAFT)
    rcheck("send-chat-lost-reopens",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.CHAT_LIST, 1,
            foreground = true, draftPresent = false,
            sendVisible = false) ==
            RecoveryLogic.SendAction.REOPEN_CHAT)
    rcheck("send-popup-backs-out",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.PROFILE_POPUP, 1,
            foreground = true, draftPresent = false,
            sendVisible = false) ==
            RecoveryLogic.SendAction.BACK_AND_RETRY)
    rcheck("send-bounded-give-up",
        RecoveryLogic.decideWhatsAppSend(
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN,
            RecoveryLogic.MAX_SEND_ATTEMPTS,
            foreground = true, draftPresent = true,
            sendVisible = true) ==
            RecoveryLogic.SendAction.GIVE_UP)

    // Instagram Virat Kohli: explore grid -> submit -> Accounts ->
    // verified row -> profile -> follow verify.
    val igExplore = listOf(
        node(label = "Search", cls = "android.widget.EditText",
            l = 40, t = 100, r = 1040, b = 200, editable = true),
        node(label = "Virat Kohli", l = 40, t = 220, r = 600, b = 300)
    )
    rcheck("ig-explore-or-results-classified",
        RecoveryLogic.classifyInstagram(igExplore, "Virat Kohli") ==
            RecoveryLogic.InstagramScreen.SEARCH_RESULTS)
    rcheck("ig-decide-accounts-tab",
        RecoveryLogic.decideInstagram(
            RecoveryLogic.InstagramScreen.SEARCH_RESULTS, 0,
            submitted = true, accountsTapped = false,
            alreadyFollowing = false) ==
            RecoveryLogic.InstagramAction.TAP_ACCOUNTS)
    val igAccounts = listOf(
        node(label = "Accounts", l = 300, t = 250, r = 600, b = 330,
            clickable = true),
        node(label = "virat.kohli", l = 300, t = 450, r = 800, b = 530),
        node(label = "Virat Kohli Verified", l = 300, t = 540, r = 900, b = 620),
        node(label = "virat fan page official", l = 300, t = 750, r = 900, b = 830)
    )
    rcheck("ig-accounts-classified",
        RecoveryLogic.classifyInstagram(igAccounts, "Virat Kohli") ==
            RecoveryLogic.InstagramScreen.ACCOUNTS)
    rcheck("ig-verified-row-first",
        RecoveryLogic.rankInstagramRows(igAccounts, "Virat Kohli", W)
            .firstOrNull()?.label == "Virat Kohli Verified")
    val igProfile = listOf(
        node(label = "virat.kohli", l = 300, t = 200, r = 800, b = 280),
        node(label = "Posts", l = 100, t = 500, r = 300, b = 580),
        node(label = "Followers", l = 400, t = 500, r = 650, b = 580),
        node(label = "Following", l = 700, t = 500, r = 950, b = 580),
        node(label = "Follow", l = 40, t = 700, r = 520, b = 800,
            clickable = true)
    )
    rcheck("ig-profile-classified",
        RecoveryLogic.classifyInstagram(igProfile, "Virat Kohli") ==
            RecoveryLogic.InstagramScreen.PROFILE)
    rcheck("ig-decide-tap-follow-on-profile",
        RecoveryLogic.decideInstagram(
            RecoveryLogic.InstagramScreen.PROFILE, 0,
            submitted = true, accountsTapped = true,
            alreadyFollowing = false) ==
            RecoveryLogic.InstagramAction.TAP_FOLLOW)
    rcheck("ig-decide-already-following-done",
        RecoveryLogic.decideInstagram(
            RecoveryLogic.InstagramScreen.PROFILE, 0,
            submitted = true, accountsTapped = true,
            alreadyFollowing = true) ==
            RecoveryLogic.InstagramAction.DONE)

    // Supervisor: fingerprint/settle/interruption/loop/packs/
    // checkpoint/macro/reflector (original code, research ideas).
    val fp1 = ScreenFingerprint.of("com.whatsapp", igProfile)
    val fp2 = ScreenFingerprint.of("com.whatsapp", igProfile)
    rcheck("sup-fingerprint-stable", fp1 == fp2 && fp1.length == 16)
    val settle = SettleTracker(quietMs = 350)
    settle.start(1000); settle.onEvent(1200)
    rcheck("sup-settle-not-yet", !settle.isSettled(1400))
    rcheck("sup-settle-quiet", settle.isSettled(1700))
    rcheck("sup-never-tap-allow", InterruptionClassifier.neverTap("Allow"))
    rcheck("sup-never-tap-signup", InterruptionClassifier.neverTap("Sign up"))
    val (igKind, igAct) = InterruptionClassifier.classify(
        "com.android.vending", "com.instagram.android",
        "com.santhosh.phoneagent", igProfile)
    rcheck("sup-unexpected-package-back-relaunch",
        igKind == Interruption.UNEXPECTED_PACKAGE &&
            igAct == SupervisorAction.BACK_AND_RELAUNCH)
    val loop = LoopDetector()
    loop.record("a", "tap"); loop.record("a", "tap")
    rcheck("sup-loop-detected", loop.record("a", "tap"))
    rcheck("sup-selector-pack-whatsapp",
        SelectorPacks.forPackage("com.whatsapp")?.anchors
            ?.contains("message") == true)
    val cp = Checkpoint("t1", "com.whatsapp", "send", fp1,
        listOf("message"), "hi", 1000)
    rcheck("sup-checkpoint-roundtrip",
        Checkpoint.deserialize(cp.serialize()) == cp)
    rcheck("sup-checkpoint-expiry",
        cp.isExpired(1000 + Checkpoint.EXPIRY_MS + 1))
    rcheck("sup-macro-validate-ok",
        MacroReplay.validate(Macro("m", "com.whatsapp",
            listOf(MacroStep("tap_exact", "Search")))))
    rcheck("sup-macro-validate-never-tap",
        !MacroReplay.validate(Macro("m", "com.whatsapp",
            listOf(MacroStep("tap_exact", "Allow")))))
    rcheck("sup-reflector-no-effect",
        Reflector.reflect(fp1, fp1, "com.whatsapp", "com.whatsapp",
            false).first == ReflectVerdict.NO_EFFECT)
    rcheck("sup-reflector-success",
        Reflector.reflect(fp1, "other", "com.whatsapp", "com.whatsapp",
            false).first == ReflectVerdict.SUCCESS)

    println("RELIABILITY_KOTLIN: $passed passed, $failed failed")
    if (failed > 0) throw AssertionError("$failed reliability checks failed")
    println("ALL_RELIABILITY_TESTS_OK")
}
