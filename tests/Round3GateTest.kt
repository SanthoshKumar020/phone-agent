package com.santhosh.phoneagent

/**
 * Round-3 confirm-gate wiring regressions (pure logic, JVM only —
 * no device/K13 claim).
 *
 * Production path traced 19 Dec: handleUtterance -> GovernanceGate
 * (only DENY acted on; ASK ignored) -> Brain.clarification ->
 * execute(), where WhatsApp/call/share/undo-toggle/risky-laptop
 * confirm internally but a dangerous TapText was dead-blocked at
 * top level and executed UNCONFIRMED inside Multi / AppFlow /
 * RepeatLast (clarification only inspected the outer command).
 * Security.needsConfirm had no production caller.
 *
 * Contract under test:
 *  - HIGH risk ASKs at AUTO_SAFE (and FULL: send/pay/delete/call
 *    always confirm), NEVER stays DENY at every level.
 *  - Gate ASK + confirmQuestion != null  = engine must ask that
 *    exact question before execute (confirm-then-tap).
 *  - Gate ASK + confirmQuestion == null  = execute() already
 *    confirms internally; engine must not double-ask or block.
 *  - Brain.clarification stays as the safety net for dangerous
 *    taps (incl. Multi/AppFlow/RepeatLast wrappers) until the
 *    engine hook lands; after a confirmed yes the engine bypasses
 *    it (see worker report for the exact hook).
 *  - MEDIUM/LOW at AUTO_SAFE unchanged except MemoryForget
 *    (a delete) and Zomato (an order) joining consequential ASK.
 *
 * Run (JVM, no device):
 *   export JAVA_HOME=~/workspace/.phone-agent-tools/jdk
 *   T=~/workspace/.phone-agent-tools
 *   AJ=$T/android-sdk/platforms/android-34/android.jar
 *   $T/kotlinc/bin/kotlinc -cp $AJ -d /tmp/r3gate.jar \
 *     app/src/main/java/com/santhosh/phoneagent/CanonicalIntent.kt \
 *     app/src/main/java/com/santhosh/phoneagent/CommandParser.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Security.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Brain.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Harness.kt \
 *     app/src/main/java/com/santhosh/phoneagent/VoiceLogic.kt \
 *     tests/Round3GateTest.kt
 *   $T/jdk/bin/java -cp /tmp/r3gate.jar:$AJ:$T/kotlinc/lib/kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.Round3GateTestKt
 */
private var gPassed = 0
private var gFailed = 0
private fun gcheck(name: String, cond: Boolean) {
    if (cond) { gPassed++; println("PASS $name") }
    else { gFailed++; println("FAIL $name") }
}

fun main() {
    val dangerous = listOf("send", "delete", "pay", "pay now",
        "place order", "order", "call", "buy", "buy now", "remove",
        "uninstall", "transfer", "confirm payment", "make payment")

    // ---- HIGH asks at AUTO_SAFE and FULL, never silently allows ----
    for (label in dangerous) {
        val cmd = AgentCommand.TapText(label)
        gcheck("gate-high-ask-auto[$label]",
            GovernanceGate.evaluate(cmd) == GateVerdict.ASK)
        gcheck("gate-high-ask-full[$label]",
            GovernanceGate.evaluate(cmd, ApprovalLevel.FULL) ==
                GateVerdict.ASK)
        gcheck("gate-high-ask-asklevel[$label]",
            GovernanceGate.evaluate(cmd, ApprovalLevel.ASK) ==
                GateVerdict.ASK)
    }
    gcheck("gate-appflow-dangerous-ask",
        GovernanceGate.evaluate(
            AgentCommand.AppFlow("Gmail", tapTarget = "send")) ==
            GateVerdict.ASK)
    // Dangerous tap smuggled inside Multi must not launder to ALLOW.
    val multiTap = AgentCommand.Multi(listOf(
        AgentCommand.OpenApp("youtube"), AgentCommand.TapText("send")))
    gcheck("gate-multi-dangerous-ask",
        GovernanceGate.evaluate(multiTap) == GateVerdict.ASK)
    val multiWa = AgentCommand.Multi(listOf(
        AgentCommand.OpenApp("youtube"),
        AgentCommand.WhatsAppMessage("Arun", "hi")))
    gcheck("gate-multi-whatsapp-ask",
        GovernanceGate.evaluate(multiWa) == GateVerdict.ASK)

    // ---- NEVER stays DENY at every level, incl. inside Multi ----
    for (level in ApprovalLevel.values()) {
        gcheck("gate-never-deny[$level]",
            GovernanceGate.evaluate(
                AgentCommand.TypeText("otp 123456"), level) ==
                GateVerdict.DENY)
        gcheck("gate-never-multi-deny[$level]",
            GovernanceGate.evaluate(AgentCommand.Multi(listOf(
                AgentCommand.OpenApp("youtube"),
                AgentCommand.ShareText("my password is x"))), level) ==
                GateVerdict.DENY)
    }

    // ---- Consequential MEDIUM: delete + order join send/call ----
    gcheck("gate-memory-forget-ask",
        GovernanceGate.evaluate(AgentCommand.MemoryForget("address")) ==
            GateVerdict.ASK)
    gcheck("gate-zomato-ask",
        GovernanceGate.evaluate(AgentCommand.ZomatoOrder("dosa")) ==
            GateVerdict.ASK)
    gcheck("gate-whatsapp-ask",
        GovernanceGate.evaluate(
            AgentCommand.WhatsAppMessage("Arun", "hi")) == GateVerdict.ASK)
    gcheck("gate-call-ask",
        GovernanceGate.evaluate(AgentCommand.CallContact("arun")) ==
            GateVerdict.ASK)
    // Laptop risky words: gate list must cover engine's confirm list
    // (close/move/rename were ALLOW at the gate, confirm in engine).
    for (w in listOf("delete", "remove", "close", "shutdown",
        "restart", "install", "move", "rename")) {
        gcheck("gate-laptop-risky-ask[$w]",
            GovernanceGate.evaluate(
                AgentCommand.LaptopCommand("$w chrome")) ==
                GateVerdict.ASK)
    }

    // ---- MEDIUM/LOW unchanged at AUTO_SAFE ----
    gcheck("gate-open-allow",
        GovernanceGate.evaluate(AgentCommand.OpenApp("youtube")) ==
            GateVerdict.ALLOW)
    gcheck("gate-scroll-allow",
        GovernanceGate.evaluate(AgentCommand.ScrollDown) ==
            GateVerdict.ALLOW)
    gcheck("gate-tap-save-allow-auto",
        GovernanceGate.evaluate(AgentCommand.TapText("save")) ==
            GateVerdict.ALLOW)
    gcheck("gate-type-allow-auto",
        GovernanceGate.evaluate(AgentCommand.TypeText("hello")) ==
            GateVerdict.ALLOW)
    gcheck("gate-follow-allow",
        GovernanceGate.evaluate(AgentCommand.AppTask(
            CanonicalApp.INSTAGRAM, "anirudh",
            CanonicalAction.FOLLOW)) == GateVerdict.ALLOW)
    gcheck("gate-routine-allow-auto",
        GovernanceGate.evaluate(AgentCommand.RoutineRun("morning")) ==
            GateVerdict.ALLOW)
    // ASK level still asks on MEDIUM (needsConfirm wiring).
    gcheck("gate-type-ask-at-asklevel",
        GovernanceGate.evaluate(AgentCommand.TypeText("hello"),
            ApprovalLevel.ASK) == GateVerdict.ASK)
    gcheck("gate-tap-save-ask-at-asklevel",
        GovernanceGate.evaluate(AgentCommand.TapText("save"),
            ApprovalLevel.ASK) == GateVerdict.ASK)

    // ---- Brain safety net: wrappers cannot bypass dangerous tap ----
    gcheck("brain-blocks-tap-send",
        Brain.clarification(AgentCommand.TapText("send")) != null)
    gcheck("brain-blocks-multi-tap-send",
        Brain.clarification(multiTap) != null)
    gcheck("brain-blocks-appflow-send",
        Brain.clarification(
            AgentCommand.AppFlow("Gmail", tapTarget = "send")) != null)
    gcheck("brain-allows-multi-safe",
        Brain.clarification(AgentCommand.Multi(listOf(
            AgentCommand.OpenApp("youtube"),
            AgentCommand.ScrollDown))) == null)
    gcheck("brain-allows-appflow-plus",
        Brain.clarification(AgentCommand.AppFlow(
            "Notes", tapTarget = "plus", typeText = "hi")) == null)
    // RepeatLast of a blocked dangerous tap must stay blocked:
    // TaskContext remembers the utterance before clarification ran.
    TaskContext.remember("tap send", AgentCommand.TapText("send"))
    gcheck("brain-blocks-repeat-dangerous",
        Brain.clarification(AgentCommand.RepeatLast) != null)
    TaskContext.remember("youtube open pannu",
        AgentCommand.OpenApp("youtube"))
    gcheck("brain-allows-repeat-safe",
        Brain.clarification(AgentCommand.RepeatLast) == null)
    TaskContext.lastUtterance = ""
    gcheck("brain-repeat-empty-null",
        Brain.clarification(AgentCommand.RepeatLast) == null)

    // ---- Confirmation answer discipline (round-2, do not regress) ----
    for (s in listOf("aama", "yes", "seri", "ok machi", "aama pannu",
        "confirm pannu")) {
        gcheck("isyes-pure[$s]", CommandParser.isYes(s))
    }
    for (s in listOf("seri youtube open pannu", "ok delete pannu",
        "aama illa", "ok vendam", "youtube open pannu", "", "machi",
        "seri youtube open pannu vendam")) {
        gcheck("isyes-reject[$s]", !CommandParser.isYes(s))
    }
    // Confirm listens never early-commit: dangerous/confirm partials
    // are not complete whitelist commands.
    for (s in listOf("tap send", "send pannu", "aama send pannu",
        "delete pannu", "pay pannu")) {
        gcheck("earlycommit-never[$s]", !EarlyCommit.isComplete(s))
    }

    // ---- confirmQuestion: exact action+target, or null ----
    // Dangerous tap: gate asks, naming the exact label.
    for (label in dangerous) {
        val q = GovernanceGate.confirmQuestion(AgentCommand.TapText(label))
        gcheck("confirm-q-tap[$label]",
            q != null && q.contains("'$label'") && q.contains("illa"))
    }
    val qFlow = GovernanceGate.confirmQuestion(
        AgentCommand.AppFlow("Gmail", tapTarget = "send"))
    gcheck("confirm-q-appflow",
        qFlow != null && qFlow.contains("'Gmail'") &&
            qFlow.contains("'send'"))
    val qZomato = GovernanceGate.confirmQuestion(
        AgentCommand.ZomatoOrder("masala dosa"))
    gcheck("confirm-q-zomato",
        qZomato != null && qZomato.contains("'masala dosa'") &&
            qZomato.contains("payment"))
    val qForget = GovernanceGate.confirmQuestion(
        AgentCommand.MemoryForget("address"))
    gcheck("confirm-q-forget",
        qForget != null && qForget.contains("'address'") &&
            qForget.contains("delete"))
    // Internally-confirmed ASK commands: gate question null, so the
    // engine hook neither double-asks nor blocks them.
    for ((name, cmd) in listOf(
        "whatsapp" to AgentCommand.WhatsAppMessage("Arun", "hi"),
        "call" to AgentCommand.CallContact("arun"),
        "share" to AgentCommand.ShareText("hello"),
        "unfollow" to AgentCommand.AppTask(CanonicalApp.INSTAGRAM,
            "anirudh", CanonicalAction.UNFOLLOW),
        "laptop-delete" to AgentCommand.LaptopCommand("delete file")
    )) {
        gcheck("confirm-q-internal-null[$name]",
            GovernanceGate.evaluate(cmd) == GateVerdict.ASK &&
                GovernanceGate.confirmQuestion(cmd) == null &&
                Security.confirmsInternally(cmd))
    }
    // ALLOW/DENY: nothing to ask.
    gcheck("confirm-q-allow-null",
        GovernanceGate.confirmQuestion(
            AgentCommand.OpenApp("youtube")) == null)
    gcheck("confirm-q-deny-null",
        GovernanceGate.confirmQuestion(
            AgentCommand.TypeText("otp 123456")) == null)
    gcheck("confirm-q-tap-save-null-auto",
        GovernanceGate.confirmQuestion(
            AgentCommand.TapText("save")) == null)
    // Multi: one question naming EVERY gate-confirm part; parts
    // that confirm internally are not named (no double ask).
    val qMulti = GovernanceGate.confirmQuestion(AgentCommand.Multi(
        listOf(AgentCommand.TapText("send"),
            AgentCommand.TapText("delete"))))
    gcheck("confirm-q-multi-names-both",
        qMulti != null && qMulti.contains("'send'") &&
            qMulti.contains("'delete'"))
    val qMultiWa = GovernanceGate.confirmQuestion(multiWa)
    gcheck("confirm-q-multi-whatsapp-null", qMultiWa == null)
    val qMultiMixed = GovernanceGate.confirmQuestion(
        AgentCommand.Multi(listOf(
            AgentCommand.WhatsAppMessage("Arun", "hi"),
            AgentCommand.TapText("pay"))))
    gcheck("confirm-q-multi-mixed-names-tap-only",
        qMultiMixed != null && qMultiMixed.contains("'pay'") &&
            !qMultiMixed.contains("Arun"))
    gcheck("gate-confirm-actions-count",
        GovernanceGate.gateConfirmActions(AgentCommand.Multi(listOf(
            AgentCommand.TapText("send"),
            AgentCommand.TapText("delete")))).size == 2)
    // needsConfirm is the risk layer under the gate: every gate ASK
    // at AUTO_SAFE is needsConfirm, and LOW never is.
    for (cmd in listOf(AgentCommand.TapText("send"),
        AgentCommand.ZomatoOrder("dosa"),
        AgentCommand.MemoryForget("address"),
        AgentCommand.WhatsAppMessage("Arun", "hi"))) {
        gcheck("needsconfirm-covers-ask[${cmd.javaClass.simpleName}]",
            Security.needsConfirm(cmd) &&
                GovernanceGate.evaluate(cmd) == GateVerdict.ASK)
    }
    gcheck("needsconfirm-low-no",
        !Security.needsConfirm(AgentCommand.OpenApp("youtube")) &&
            !Security.confirmsInternally(AgentCommand.TapText("send")))

    println("Round3GateTest: $gPassed passed, $gFailed failed")
    if (gFailed > 0) throw AssertionError("$gFailed failures")
    println("ALL_ROUND3_GATE_TESTS_OK")
}
