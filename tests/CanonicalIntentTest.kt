package com.santhosh.phoneagent

/**
 * Canonical Tanglish intent tests: any word order, Instagram
 * follow/like, YouTube subscribe/like, generic app+entity+action,
 * multi-step Notes/Gmail flows, never-Puriyala clarifications,
 * toggle safety, popup dismiss lexicon, stuck detection.
 *
 * Run (JVM, no device):
 *   kotlinc -cp android.jar -d /tmp/classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/{CommandParser,CanonicalIntent,ContactResolver,Core,Security,RecoveryLogic,Harness,Brain}.kt \
 *     tests/CanonicalIntentTest.kt
 *   java -cp /tmp/classes.jar:android.jar:kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.CanonicalIntentTestKt
 */
private var cPassed = 0
private var cFailed = 0

private fun ccheck(name: String, cond: Boolean) {
    if (cond) { cPassed++; println("PASS $name") }
    else { cFailed++; println("FAIL $name") }
}

private fun cparse(s: String) = CommandParser.parse(s)

private fun isAppTask(
    cmd: AgentCommand, app: CanonicalApp,
    action: CanonicalAction, entityPart: String
): Boolean = cmd is AgentCommand.AppTask && cmd.app == app &&
    cmd.action == action &&
    (cmd.entity ?: "").lowercase().contains(entityPart.lowercase())

fun main() {
    // ---- The reported bug: Instagram follow said "Puriyala" ----
    val bug = cparse("Instagram open panni vj siddhu vlogs page follow kudu")
    ccheck("ig-follow-bug", isAppTask(
        bug, CanonicalApp.INSTAGRAM, CanonicalAction.FOLLOW, "siddhu"))

    // ---- Any word order compiles to the same task ----
    for (utterance in listOf(
        "Instagram la vj siddhu vlogs ah follow pannu",
        "vj siddhu vlogs ah insta la follow pannu",
        "Follow pannu machi insta la vj siddhu vlogs ah",
        "insta open panni vj siddhu vlogs ah search panni follow pannu",
        "IG la vj siddhu vlogs follow podu",
        "instagramla vj siddhu vlogs follow pannu",
        "vj siddhu vlogs page ah instagram la follow kudu",
        "follow vj siddhu vlogs on instagram"
    )) {
        ccheck("ig-follow-order[$utterance]", isAppTask(
            cparse(utterance), CanonicalApp.INSTAGRAM,
            CanonicalAction.FOLLOW, "siddhu"))
    }
    // Entity casing preserved.
    ccheck("ig-entity-case",
        (bug as? AgentCommand.AppTask)?.entity?.contains("vj") == true)
    // Self-correction keeps final intent.
    ccheck("correction-final-app", isAppTask(
        cparse("youtube illa instagram la anirudh ah follow pannu"),
        CanonicalApp.INSTAGRAM, CanonicalAction.FOLLOW, "anirudh"))
    // Implied app from action.
    ccheck("follow-implies-instagram", isAppTask(
        cparse("anirudh ah follow pannu"),
        CanonicalApp.INSTAGRAM, CanonicalAction.FOLLOW, "anirudh"))
    ccheck("subscribe-implies-youtube", isAppTask(
        cparse("vj siddhu vlogs channel subscribe pannu"),
        CanonicalApp.YOUTUBE, CanonicalAction.SUBSCRIBE, "siddhu"))

    // ---- Instagram like / search / open ----
    ccheck("ig-like", isAppTask(
        cparse("Instagram la anirudh post like podu"),
        CanonicalApp.INSTAGRAM, CanonicalAction.LIKE, "anirudh"))
    ccheck("ig-search", isAppTask(
        cparse("insta la anirudh ah search pannu"),
        CanonicalApp.INSTAGRAM, CanonicalAction.SEARCH, "anirudh"))
    ccheck("ig-open-stays-app",
        cparse("instagram open pannu") == AgentCommand.OpenApp("instagram"))
    ccheck("ig-unfollow", isAppTask(
        cparse("instagram la anirudh ah unfollow pannu"),
        CanonicalApp.INSTAGRAM, CanonicalAction.UNFOLLOW, "anirudh"))

    // ---- YouTube subscribe / like (play flow unchanged) ----
    for (utterance in listOf(
        "YouTube la vj siddhu vlogs channel subscribe pannu",
        "vj siddhu vlogs ah youtube la subscribe podu",
        "youtube open panni vj siddhu vlogs subscribe pannu",
        "subscribe pannu machi youtube la vj siddhu vlogs"
    )) {
        ccheck("yt-subscribe[$utterance]", isAppTask(
            cparse(utterance), CanonicalApp.YOUTUBE,
            CanonicalAction.SUBSCRIBE, "siddhu"))
    }
    ccheck("yt-like", isAppTask(
        cparse("youtube la rahman song video like podu"),
        CanonicalApp.YOUTUBE, CanonicalAction.LIKE, "rahman"))
    ccheck("yt-play-unchanged",
        cparse("YouTube open panni VJ Siddhu vlog channel la recent video play pannu")
            is AgentCommand.YouTubePlay)
    ccheck("yt-open-stays-app",
        cparse("youtube open pannu") == AgentCommand.OpenApp("youtube"))

    // ---- Generic app+entity+action ----
    ccheck("spotify-search", isAppTask(
        cparse("spotify la rahman song search pannu"),
        CanonicalApp.SPOTIFY, CanonicalAction.SEARCH, "rahman"))
    ccheck("telegram-search", isAppTask(
        cparse("telegram la arun ah search pannu"),
        CanonicalApp.TELEGRAM, CanonicalAction.SEARCH, "arun"))
    ccheck("amazon-search", isAppTask(
        cparse("amazon la headphones search pannu"),
        CanonicalApp.AMAZON, CanonicalAction.SEARCH, "headphones"))

    // ---- Never Puriyala: missing slots clarify with echo+options ----
    val noEntity = cparse("instagram follow pannu")
    ccheck("clarify-missing-entity", noEntity is AgentCommand.Clarify &&
        noEntity.question.contains("Instagram") &&
        noEntity.question.lowercase().contains("yaara"))
    val followAlone = cparse("follow pannu")
    ccheck("clarify-follow-alone", followAlone is AgentCommand.Clarify)
    val likeAlone = cparse("like podu")
    ccheck("clarify-like-alone", likeAlone is AgentCommand.Clarify &&
        likeAlone.question.contains("like"))
    val subscribeAlone = cparse("subscribe pannu")
    ccheck("clarify-subscribe-alone",
        subscribeAlone is AgentCommand.Clarify)
    // Unknown still parses Unknown, but the spoken fallback echoes
    // the utterance and offers numbered example options.
    val unknownText = CanonicalIntent.unknownClarify("sing a song for me")
    ccheck("unknown-echo-options",
        unknownText.contains("sing a song for me") &&
            unknownText.contains("1)") && unknownText.contains("follow"))
    ccheck("no-bare-puriyala",
        !unknownText.startsWith("Puriyala") &&
            !(noEntity as AgentCommand.Clarify).question
                .startsWith("Puriyala"))

    // ---- Canonical schema slots / confidence ----
    val schema = CanonicalIntent.parse(
        "Instagram open panni vj siddhu vlogs page follow kudu")
    ccheck("schema-slots", schema != null &&
        schema.app == CanonicalApp.INSTAGRAM &&
        schema.action == CanonicalAction.FOLLOW &&
        schema.entity?.lowercase()?.contains("siddhu") == true &&
        schema.complete && schema.confidence >= 0.85)
    val inferred = CanonicalIntent.parse("anirudh ah follow pannu")
    ccheck("schema-inferred-confidence", inferred != null &&
        inferred.inferredApp && inferred.confidence < 0.85 &&
        inferred.confidence >= 0.60)
    val missing = CanonicalIntent.parse("instagram follow pannu")
    ccheck("schema-missing-entity", missing != null &&
        "entity" in missing.missingSlots &&
        missing.clarifyQuestion != null)

    // ---- App-not-installed choices ----
    val missingQ = CanonicalIntent.appMissingQuestion(
        CanonicalApp.INSTAGRAM, "vj siddhu vlogs")
    ccheck("app-missing-3-choices",
        missingQ.contains("1)") && missingQ.contains("2)") &&
            missingQ.contains("3)") && missingQ.contains("Play Store"))
    ccheck("web-fallback-ig",
        CanonicalApp.INSTAGRAM.webUrl("vjsiddhu", CanonicalAction.FOLLOW)
            .contains("instagram.com/vjsiddhu"))
    ccheck("web-fallback-yt",
        CanonicalApp.YOUTUBE.webUrl("rahman", CanonicalAction.SEARCH)
            .contains("youtube.com/results"))
    ccheck("play-store-url",
        CanonicalApp.INSTAGRAM.playStoreUrl()
            .contains("com.instagram.android"))

    // ---- Toggle safety: already done never taps ----
    ccheck("toggle-following-already",
        CanonicalIntent.toggleDecision(
            CanonicalAction.FOLLOW, listOf("Following", "Message")
        ) == CanonicalIntent.ToggleDecision.ALREADY_DONE)
    ccheck("toggle-requested-already",
        CanonicalIntent.toggleDecision(
            CanonicalAction.FOLLOW, listOf("Requested")
        ) == CanonicalIntent.ToggleDecision.ALREADY_DONE)
    ccheck("toggle-follow-tap",
        CanonicalIntent.toggleDecision(
            CanonicalAction.FOLLOW, listOf("Follow", "Message")
        ) == CanonicalIntent.ToggleDecision.TAP)
    ccheck("toggle-subscribed-already",
        CanonicalIntent.toggleDecision(
            CanonicalAction.SUBSCRIBE, listOf("Subscribed")
        ) == CanonicalIntent.ToggleDecision.ALREADY_DONE)
    ccheck("toggle-subscribe-tap",
        CanonicalIntent.toggleDecision(
            CanonicalAction.SUBSCRIBE, listOf("Subscribe")
        ) == CanonicalIntent.ToggleDecision.TAP)
    ccheck("toggle-liked-already",
        CanonicalIntent.toggleDecision(
            CanonicalAction.LIKE, listOf("Liked", "Share")
        ) == CanonicalIntent.ToggleDecision.ALREADY_DONE)
    ccheck("toggle-like-tap",
        CanonicalIntent.toggleDecision(
            CanonicalAction.LIKE, listOf("Like", "Share")
        ) == CanonicalIntent.ToggleDecision.TAP)
    ccheck("toggle-unfollow-confirm",
        CanonicalIntent.toggleDecision(
            CanonicalAction.UNFOLLOW, listOf("Following")
        ) == CanonicalIntent.ToggleDecision.CONFIRM_UNDO)
    ccheck("toggle-not-found",
        CanonicalIntent.toggleDecision(
            CanonicalAction.FOLLOW, listOf("Posts", "Followers")
        ) == CanonicalIntent.ToggleDecision.NOT_FOUND)

    // ---- Popup dismiss lexicon: safe only, never consent/money ----
    ccheck("popup-safe-not-now",
        CanonicalIntent.safeDismissLabel(
            listOf("Turn on notifications", "Not now")) == "Not now")
    ccheck("popup-never-allow",
        CanonicalIntent.safeDismissLabel(
            listOf("Allow", "Deny")) == null)
    ccheck("popup-never-accept-pay",
        CanonicalIntent.safeDismissLabel(
            listOf("Accept", "Pay now", "Subscribe")) == null)
    ccheck("login-wall-detected",
        CanonicalIntent.isLoginWall(listOf("Log in", "Sign up")))
    ccheck("login-wall-not-profile",
        !CanonicalIntent.isLoginWall(
            listOf("Follow", "Search", "Log in")))

    // ---- Stuck detection ----
    ccheck("stuck-same-3x", CanonicalIntent.isStuck(listOf(7, 7, 7)))
    ccheck("stuck-loop-abab", CanonicalIntent.isStuck(listOf(1, 2, 1, 2)))
    ccheck("not-stuck-progress", !CanonicalIntent.isStuck(listOf(1, 2, 3)))

    // ---- Multi-step: Notes plus icon + type (reported bug) ----
    val notes = cparse(
        "Notes open panni plus icon click panni adhula hi machi nu type pannu")
    ccheck("notes-plus-type", notes is AgentCommand.AppFlow &&
        notes.appName == "Notes" && notes.tapTarget == "plus" &&
        notes.typeText == "hi machi")
    for ((utterance, app, tap, text) in listOf(
        listOf("notes la new note create panni hello nu ezhudhu",
            "Notes", "new note", "hello"),
        listOf("Notes open panni + icon tap panni shopping list nu type pannu",
            "Notes", "plus", "shopping list"),
        listOf("Gmail open panni compose click panni hi sir nu type pannu",
            "Gmail", "compose", "hi sir"),
        listOf("keep open panni plus click panni reminder note nu type pannu",
            "Keep", "plus", "reminder note")
    )) {
        val cmd = cparse(utterance)
        ccheck("flow-tap-type[$utterance]", cmd is AgentCommand.AppFlow &&
            cmd.appName.equals(app, ignoreCase = true) &&
            cmd.tapTarget == tap && cmd.typeText == text)
    }
    ccheck("notes-type-only",
        (cparse("notes open panni hi machi nu type pannu")
            as? AgentCommand.AppFlow)?.typeText == "hi machi")
    ccheck("notes-type-reversed",
        (cparse("hi machi nu notes la type pannu")
            as? AgentCommand.AppFlow)?.typeText == "hi machi")
    ccheck("notes-open-stays-app",
        cparse("notes open pannu") is AgentCommand.OpenApp)
    ccheck("type-hi-plain",
        cparse("type hi") == AgentCommand.TypeText("hi"))

    // ---- Read recent Gmail / notes (reported bug) ----
    val gmail = cparse(
        "Gmail open panni recent gmail ena message iruku nu sollu parthu")
    ccheck("gmail-read-recent", gmail is AgentCommand.AppFlow &&
        gmail.appName == "Gmail" && gmail.readRecent)
    for (utterance in listOf(
        "gmail la latest mail enna irukku padichu sollu",
        "Gmail open panni inbox check pannu",
        "recent mail enna vandhirukku gmail la sollu"
    )) {
        val cmd = cparse(utterance)
        ccheck("gmail-read[$utterance]", cmd is AgentCommand.AppFlow &&
            cmd.readRecent)
    }
    val notesRead = cparse("notes open panni recent note enna irukku sollu")
    ccheck("notes-read-recent", notesRead is AgentCommand.AppFlow &&
        notesRead.appName == "Notes" && notesRead.readRecent)
    ccheck("gmail-open-stays-app",
        cparse("gmail open pannu") is AgentCommand.OpenApp)

    // ---- Dedicated flows not hijacked ----
    ccheck("whatsapp-unchanged",
        cparse("WhatsApp la SanRemes ku hi nu message pannu") ==
            AgentCommand.WhatsAppMessage("SanRemes", "hi"))
    ccheck("chrome-unchanged",
        cparse("Chrome open panni new tamil movies lists nu") ==
            AgentCommand.WebSearch("new tamil movies list"))
    ccheck("zomato-unchanged",
        cparse("Zomato la masala dosa order pannu") ==
            AgentCommand.ZomatoOrder("masala dosa"))


    // ---- Call flow: auto-dial, never ask user to press dial ----
    ccheck("call-parse-name",
        cparse("Arun ku call pannu") == AgentCommand.CallContact("arun"))
    ccheck("call-parse-number",
        cparse("call 9876543210") is AgentCommand.CallContact)
    ccheck("call-normalize",
        CallLogic.normalizeNumber("+91 98765-43210") == "+919876543210")
    ccheck("call-callable", CallLogic.isCallableNumber("98765 43210") &&
        !CallLogic.isCallableNumber("Arun") &&
        !CallLogic.isCallableNumber("123"))
    ccheck("call-plan-direct",
        CallLogic.plan(true, "9876543210") == CallLogic.CallPlan.DIRECT_CALL)
    ccheck("call-plan-dial-tap",
        CallLogic.plan(false, "9876543210") ==
            CallLogic.CallPlan.DIAL_AND_TAP)
    ccheck("call-plan-no-number",
        CallLogic.plan(true, "Arun") == CallLogic.CallPlan.NO_NUMBER)
    ccheck("call-masked", CallLogic.masked("+919876543210") == "…3210")
    ccheck("call-button-label",
        CallLogic.isCallButton("", "Call", "com.android.dialer:id/fab"))
    ccheck("call-button-not-end",
        !CallLogic.isCallButton("", "End call", "id/end_call"))

    // ---- SanRemes harness: gate, registry, planner, modes ----
    ccheck("gate-deny-otp",
        GovernanceGate.evaluate(AgentCommand.TypeText("otp 123456")) ==
            GateVerdict.DENY)
    ccheck("gate-deny-full-access-too",
        GovernanceGate.evaluate(
            AgentCommand.TypeText("my password is x"),
            ApprovalLevel.FULL) == GateVerdict.DENY)
    ccheck("gate-ask-whatsapp",
        GovernanceGate.evaluate(
            AgentCommand.WhatsAppMessage("Arun", "hi")) == GateVerdict.ASK)
    ccheck("gate-ask-call",
        GovernanceGate.evaluate(AgentCommand.CallContact("arun")) ==
            GateVerdict.ASK)
    ccheck("gate-allow-follow",
        GovernanceGate.evaluate(AgentCommand.AppTask(
            CanonicalApp.INSTAGRAM, "anirudh", CanonicalAction.FOLLOW)) ==
            GateVerdict.ALLOW)
    ccheck("gate-ask-unfollow",
        GovernanceGate.evaluate(AgentCommand.AppTask(
            CanonicalApp.INSTAGRAM, "anirudh", CanonicalAction.UNFOLLOW)) ==
            GateVerdict.ASK)
    ccheck("find-tool-follow",
        ToolRegistry.findTool("instagram follow page")
            .any { it.name == "instagram_follow" })
    ccheck("find-tool-gmail",
        ToolRegistry.findTool("gmail recent mail")
            .any { it.name == "gmail_read_recent" })
    ccheck("planner-apptask-steps",
        Planner.plan(AgentCommand.AppTask(
            CanonicalApp.INSTAGRAM, "anirudh", CanonicalAction.FOLLOW))
            .size >= 4)
    ccheck("planner-notes-flow",
        Planner.describe(AgentCommand.AppFlow(
            "Notes", tapTarget = "plus", typeText = "hi"))
            .contains("tap plus"))
    ccheck("retry-bounded",
        RetryPolicy.shouldRetry(0, false) &&
            !RetryPolicy.shouldRetry(RetryPolicy.MAX_ATTEMPTS, false) &&
            RetryPolicy.backoffMs(10) <= 3200)
    ccheck("mode-parse-job",
        cparse("job mode on pannu") ==
            AgentCommand.ModeSwitch(MachiMode.JOB))
    ccheck("mode-parse-content",
        cparse("content mode") ==
            AgentCommand.ModeSwitch(MachiMode.CONTENT))
    ccheck("audit-hash-chain",
        AuditLog.hash("0".repeat(64), 1L, "AppTask", "ALLOW") !=
            AuditLog.hash("0".repeat(64), 1L, "AppTask", "DENY"))


    ccheck("skills-list", cparse("skills enna irukku") ==
        AgentCommand.ListSkills)
    ccheck("repeat-last", cparse("continue pannu") ==
        AgentCommand.RepeatLast)
    ccheck("review-board-deny",
        ReviewBoard.review(AgentCommand.TypeText("otp 123456")).decision ==
            GateVerdict.DENY)
    ccheck("llm-router-local-first",
        !LlmRouter.shouldUseLlm(AgentCommand.OpenApp("youtube"), true) &&
            LlmRouter.shouldUseLlm(AgentCommand.Unknown("x y z"), true) &&
            !LlmRouter.shouldUseLlm(AgentCommand.Unknown("x y z"), false))
    ccheck("browser-never-tap",
        BrowserPatterns.isNeverTap("Accept all") &&
            !BrowserPatterns.isNeverTap("Not now"))
    ccheck("skill-registry", SkillRegistry.skills.isNotEmpty() &&
        SkillRegistry.spoken().contains("morning"))

    println("CANONICAL_KOTLIN: $cPassed passed, $cFailed failed")
    if (cFailed > 0) throw AssertionError("$cFailed canonical checks failed")
    println("ALL_CANONICAL_TESTS_OK")
}
