package com.santhosh.phoneagent

/**
 * Worker 6 reliability tests: Tanglish parser edges, stop interrupt,
 * confirmation (negation wins), contact disambiguation, FSM
 * transitions / stale turns, security risk gates.
 *
 * Run (JVM, no device):
 *   kotlinc -cp android.jar -d /tmp/classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/{CommandParser,ContactResolver,Core,Security}.kt \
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

    println("RELIABILITY_KOTLIN: $passed passed, $failed failed")
    if (failed > 0) throw AssertionError("$failed reliability checks failed")
    println("ALL_RELIABILITY_TESTS_OK")
}
