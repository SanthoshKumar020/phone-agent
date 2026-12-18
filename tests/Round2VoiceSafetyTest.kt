package com.santhosh.phoneagent

/**
 * Round-2 voice partial-transcript safety regressions (pure logic).
 * Partials may early-commit ONLY safe actions (open known app, scroll,
 * back, home, stop, read screen). Send/order/pay/delete/call must wait
 * for the final transcript + confirmation, late negation/stop must win,
 * and Security.risk must rate those actions as needing confirmation in
 * Tanglish, English and Tamil-script phrasings from the parser's own
 * vocabulary. No device claim: JVM only, Oppo K13 test still pending.
 */
private var vPassed = 0
private var vFailed = 0
private fun vcheck(name: String, cond: Boolean) {
    if (cond) { vPassed++; println("PASS $name") }
    else { vFailed++; println("FAIL $name") }
}

fun main() {
    // ---- EarlyCommit: safe whitelist still commits ----
    for (s in listOf("scroll pannu", "keela scroll", "back po", "home po",
        "machi stop", "youtube open pannu", "open youtube",
        "notes open pannu", "gmail open pannu", "camera open pannu",
        "settings open pannu", "screen la enna irukku")) {
        vcheck("early-safe[$s]", EarlyCommit.isComplete(s))
    }
    // ---- EarlyCommit: never send/order/pay/delete/call/type/tap ----
    for (s in listOf(
        "whatsapp la arun ku hi message pannu", "whatsapp open pannu",
        "whats app open pannu", "zomato la dosa order pannu",
        "arun ku call pannu", "call arun", "send hi to arun",
        "delete pannu", "pay pannu", "tap send", "type hello",
        "share hello", "instagram la arun ah follow pannu"
    )) {
        vcheck("early-never[$s]", !EarlyCommit.isComplete(s))
    }
    // ---- EarlyCommit: negation / confirmation words in the app slot ----
    // "seri youtube open pannu" heard during a confirmation listen must
    // never early-commit: isYes() would read the leading "seri" as yes
    // to a pending send/order/call. Same for illa/no/not prefixes.
    for (s in listOf(
        "illa youtube open pannu", "no youtube open pannu",
        "not youtube open pannu", "seri youtube open pannu",
        "ok youtube open pannu", "aama youtube open pannu",
        "vendam youtube open pannu", "cancel youtube open pannu"
    )) {
        vcheck("early-negation[$s]", !EarlyCommit.isComplete(s))
    }
    // ---- EarlyCommit: dangerous verb smuggled in the app-name slot ----
    for (s in listOf(
        "open gmail and delete", "open paytm and pay",
        "gmail delete open pannu", "send open pannu",
        "delete open pannu", "open settings and uninstall",
        "youtube open pannu apram"
    )) {
        vcheck("early-smuggled[$s]", !EarlyCommit.isComplete(s))
    }
    // Unknown app names wait for the final transcript (whitelist only);
    // the final parse still opens them, just without the speed shortcut.
    vcheck("early-unknown-app-waits", !EarlyCommit.isComplete("someapp open pannu"))
    vcheck("early-unknown-app-waits2", !EarlyCommit.isComplete("open someapp"))

    // ---- Every word-prefix of a dangerous utterance: if it early-
    // commits at all, the parsed command must be a safe action. ----
    val safeTypes = listOf("OpenApp", "ScrollDown", "ScrollUp", "Back",
        "Home", "Stop", "ReadScreen", "Flashlight", "MediaControl",
        "PhoneStatus")
    for (full in listOf(
        "whatsapp la arun ku hi nu message pannu vendam",
        "zomato la dosa order pannu vendam",
        "arun ku call pannu vendam",
        "illa youtube open pannu vendam",
        "seri youtube open pannu vendam",
        "open gmail and delete this mail",
        "tap send pannu"
    )) {
        val words = full.split(" ")
        for (n in 1..words.size) {
            val prefix = words.take(n).joinToString(" ")
            if (EarlyCommit.isComplete(prefix)) {
                val cmd = CommandParser.parse(prefix)
                vcheck("prefix-safe[$prefix]",
                    cmd.javaClass.simpleName in safeTypes)
            }
        }
    }

    // ---- Late negation / stop wins over a completed command ----
    for (s in listOf(
        "youtube open pannu vendam", "youtube open pannu don't",
        "youtube open pannu dont", "youtube open pannu never mind",
        "never mind", "youtube open pannu வேண்டாம்",
        "youtube open pannu illa", "youtube open pannu no",
        "whatsapp la arun ku hi message pannu vendam",
        "zomato la dosa order pannu vendam",
        "arun ku call pannu vendam"
    )) {
        vcheck("late-stop[$s]", CommandParser.parse(s) == AgentCommand.Stop)
    }
    // Negation as message *content* / search text / typed text is kept.
    val contentMsg = CommandParser.parse(
        "whatsapp la arun ku vendam nu message pannu")
    vcheck("negation-content-kept",
        contentMsg is AgentCommand.WhatsAppMessage &&
            contentMsg.message == "vendam")
    vcheck("negation-type-kept",
        CommandParser.parse("type vendam") == AgentCommand.TypeText("vendam"))
    vcheck("negation-search-kept",
        CommandParser.parse("google la vendam search pannu")
            is AgentCommand.WebSearch)
    // Mid-sentence "illa" is self-correction, not stop.
    vcheck("illa-correction-not-stop",
        CommandParser.parse("youtube illa instagram la anirudh ah follow pannu")
            != AgentCommand.Stop)

    // ---- Confirmation yes: only a pure yes utterance counts ----
    for (s in listOf("yes", "aama machi", "ok", "seri pannu",
        "confirm pannu", "send pannu", "ஆமா", "aama send pannu",
        "ok confirm pannu", "seri machi")) {
        vcheck("yes[$s]", CommandParser.isYes(s) && !CommandParser.isNo(s))
    }
    for (s in listOf("seri youtube open pannu", "ok delete pannu",
        "aama arun ku call pannu", "yes but wait", "ok vendam",
        "enna sollra", "seri illa vendam")) {
        vcheck("not-yes[$s]", !CommandParser.isYes(s))
    }
    for (s in listOf("no", "illa", "vendam", "இல்லை", "don't", "illa machi")) {
        vcheck("no[$s]", CommandParser.isNo(s) && !CommandParser.isYes(s))
    }

    // ---- Barge-in stop during TTS ----
    vcheck("barge-machi-illa", BargeInDetector.isStop("machi illa", "reply"))
    vcheck("barge-bare-illa", BargeInDetector.isStop("illa", "youtube open panniten"))
    vcheck("barge-illa-echo-guard",
        !BargeInDetector.isStop("illa", "aama na aama sollu illa na vendam sollu"))
    vcheck("barge-bare-dont", BargeInDetector.isStop("don't", "reply"))
    vcheck("barge-mid-sentence-not-stop",
        !BargeInDetector.isStop("adhu vendam nu sonnen", "reply"))

    // ---- Security.risk: send/order/call need confirmation, all
    // phrasings the parser itself accepts (Tanglish/English/Tamil) ----
    for (s in listOf(
        "whatsapp la arun ku hi nu message pannu",
        "open whatsapp and send hi to arun",
        "arun ku call pannu", "call arun",
        "zomato la dosa order pannu", "ஸொமாட்டோ la dosa order pannu"
    )) {
        val cmd = CommandParser.parse(s)
        vcheck("risk-confirm[$s -> ${cmd.javaClass.simpleName}]",
            Security.needsConfirm(cmd))
    }
    // Dangerous tap labels: send/delete/pay/order/call/buy/remove.
    for (s in listOf("tap send", "send tap pannu", "delete click pannu",
        "tap pay now", "tap place order", "tap call", "tap buy",
        "tap remove", "tap uninstall")) {
        val cmd = CommandParser.parse(s)
        vcheck("risk-tap-high[$s -> $cmd]",
            Security.risk(cmd) == Risk.HIGH && Security.needsConfirm(cmd))
    }
    vcheck("risk-tap-save-medium",
        Security.risk(AgentCommand.TapText("save")) == Risk.MEDIUM)
    // Canonical MESSAGE/ORDER tasks are send/order, never LOW.
    val instaMsg = CommandParser.parse("instagram la arun ku hi message pannu")
    vcheck("risk-apptask-message[$instaMsg]",
        Security.needsConfirm(instaMsg))
    vcheck("risk-apptask-order",
        Security.needsConfirm(AgentCommand.AppTask(
            CanonicalApp.SWIGGY, "dosa", CanonicalAction.ORDER)))
    // Multi inherits the riskiest part; routine/repeat are not LOW.
    val multi = CommandParser.parse(
        "youtube open pannu apram whatsapp la arun ku hi nu message pannu")
    vcheck("risk-multi-inherits[$multi]", Security.needsConfirm(multi))
    vcheck("risk-routine-run",
        Security.risk(AgentCommand.RoutineRun("morning")) == Risk.MEDIUM)
    vcheck("risk-repeat-last",
        Security.risk(AgentCommand.RepeatLast) == Risk.MEDIUM)
    // AppFlow with a dangerous tap target / sensitive typed text.
    vcheck("risk-appflow-send-tap",
        Security.risk(AgentCommand.AppFlow("Gmail", tapTarget = "send"))
            == Risk.HIGH)
    vcheck("risk-appflow-sensitive-never",
        Security.risk(AgentCommand.AppFlow("Notes", typeText = "otp 123456"))
            == Risk.NEVER)
    vcheck("risk-share-sensitive-never",
        Security.risk(AgentCommand.ShareText("otp 123456")) == Risk.NEVER)
    vcheck("risk-memory-save-sensitive-never",
        Security.risk(AgentCommand.MemorySave("otp 123456")) == Risk.NEVER)
    vcheck("risk-chatgpt-sensitive-never",
        Security.risk(AgentCommand.ChatGptAsk("my otp is 123456"))
            == Risk.NEVER)
    // Safe early actions stay LOW (no confirmation friction).
    vcheck("risk-open-low",
        Security.risk(AgentCommand.OpenApp("youtube")) == Risk.LOW)
    vcheck("risk-scroll-low",
        Security.risk(AgentCommand.ScrollDown) == Risk.LOW)

    // ---- Brain clarification gate: dangerous tap never executes ----
    vcheck("brain-blocks-dangerous-tap",
        Brain.clarification(AgentCommand.TapText("send")) != null)
    vcheck("brain-allows-save-tap",
        Brain.clarification(AgentCommand.TapText("save")) == null)

    println("Round2VoiceSafetyTest: $vPassed passed, $vFailed failed")
    if (vFailed > 0) throw AssertionError("$vFailed failures")
}
