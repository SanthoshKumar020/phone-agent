package com.santhosh.phoneagent

/**
 * Round-3 interrupt/steer/takeover regression tests for the pure-logic
 * parts: SpeakGate + TakeoverDetector (Supervisor.kt), and the
 * confirmation/stop semantics MachiService now relies on
 * (CommandParser.isYes/isNo/isStopPhrase, BargeInDetector).
 *
 * Android-bound wiring (VoiceManager stopSpeaking invalidating the
 * gate, MachiService onBargeIn -> engine.stop(), wake-resume delay,
 * onDestroy stopping the engine) cannot run here — no device, no
 * Robolectric in this build — and is covered by code review only
 * (see worker report). This file must never claim device/K13
 * verification. TakeoverDetector is NOT yet wired to accessibility
 * events (that feed lives in AgentAccessibilityService.kt, another
 * lane); these tests pin the classifier contract for that wiring.
 *
 * Run (JVM, no device):
 *   export JAVA_HOME=~/workspace/.phone-agent-tools/jdk
 *   export PATH=$JAVA_HOME/bin:$PATH
 *   T=~/workspace/.phone-agent-tools
 *   AJ=$T/android-sdk/platforms/android-34/android.jar
 *   $T/kotlinc/bin/kotlinc -cp $AJ -d /tmp/r3classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/VoiceLogic.kt \
 *     app/src/main/java/com/santhosh/phoneagent/CanonicalIntent.kt \
 *     app/src/main/java/com/santhosh/phoneagent/CommandParser.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Security.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Brain.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Harness.kt \
 *     app/src/main/java/com/santhosh/phoneagent/RecoveryLogic.kt \
 *     app/src/main/java/com/santhosh/phoneagent/Supervisor.kt \
 *     tests/Round3InterruptTest.kt
 *   $T/jdk/bin/java -cp /tmp/r3classes.jar:$AJ:$T/kotlinc/lib/kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.Round3InterruptTestKt
 */
private var passed = 0
private var failed = 0

private fun icheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

fun main() {
    // ---------- SpeakGate: stop must invalidate pending continuations ----------
    // Reachable bug: VoiceManager.stopSpeaking() (barge-in / bubble
    // takeover listen) did not bump the speak generation, so a pending
    // speakAndThen poll still fired its continuation afterwards — e.g.
    // user says "vendam" during the confirm question, TTS stops, then
    // the confirm listen starts anyway and can take a later "aama" as
    // YES. stopSpeaking() now invalidates the gate; the poll drops.
    val gate = SpeakGate()
    val g1 = gate.next()
    icheck("gate-next-is-current", gate.isCurrent(g1) && gate.current() == g1)
    val g2 = gate.next()
    icheck("gate-newer-supersedes", !gate.isCurrent(g1) && gate.isCurrent(g2) && g2 > g1)
    gate.invalidate()
    icheck("gate-invalidate-drops-pending", !gate.isCurrent(g2))
    val g3 = gate.next()
    icheck("gate-usable-after-invalidate", gate.isCurrent(g3) && g3 > g2)
    // Concurrent next() must hand out unique generations.
    val gens = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
    val threads = (1..8).map { Thread { repeat(100) { gens.add(gate.next()) } } }
    threads.forEach { it.start() }
    threads.forEach { it.join(10000) }
    icheck("gate-concurrent-unique", gens.size == 800)

    // ---------- Confirmation answer semantics (MachiService fallback) ----------
    // Reachable bug: MachiService's voice-confirm fallback used
    // substring matching (contains "aama"/"yes"), so "aama vendam" /
    // "yes illa" answered YES to a pending send/order/call. It now
    // uses CommandParser.isYes (pure-yes utterance only, round-2 fix).
    icheck("confirm-aama-yes", CommandParser.isYes("aama"))
    icheck("confirm-yes-machi-yes", CommandParser.isYes("yes machi"))
    icheck("confirm-aama-vendam-not-yes", !CommandParser.isYes("aama vendam"))
    icheck("confirm-yes-illa-not-yes", !CommandParser.isYes("yes illa"))
    icheck("confirm-seri-command-not-yes", !CommandParser.isYes("seri youtube open pannu"))
    icheck("confirm-vendam-is-no", CommandParser.isNo("vendam"))
    icheck("confirm-aama-not-no", !CommandParser.isNo("aama"))

    // ---------- Stop phrase while busy (steer path entry) ----------
    // AgentEngine.handleUtterance checks this before the busy queue,
    // so a wake-delivered stop interrupts instead of queueing.
    icheck("stop-machi-stop", CommandParser.isStopPhrase("machi stop"))
    icheck("stop-vendam-machi", CommandParser.isStopPhrase("vendam machi"))
    icheck("stop-normal-command-not-stop", !CommandParser.isStopPhrase("youtube open pannu"))

    // ---------- Barge-in detector contract ----------
    icheck("barge-strong-phrase",
        BargeInDetector.isStop("machi stop", "screen la irukku machi"))
    icheck("barge-echo-guard-illa",
        !BargeInDetector.isStop("illa", "aama na aama sollu vendaam na illa sollu"))
    icheck("barge-bare-vendam-not-in-spoken",
        BargeInDetector.isStop("vendam", "youtube open pandren machi"))

    // ---------- TakeoverDetector: user touch vs agent's own actions ----------
    // Agent taps/scrolls generate the same accessibility CLICKED/
    // SCROLLED events as user touches; the only discriminator
    // available is timing vs the agent's own recorded actions.
    val own = "com.santhosh.phoneagent"
    val wa = "com.whatsapp"

    // User click while busy, agent has not acted recently = takeover.
    var d = TakeoverDetector()
    icheck("takeover-click-busy-no-agent-action",
        d.onEvent(TakeoverEvent.CLICK, wa, own, busy = true, nowMs = 10_000))
    // Same click while idle is just the user using their phone.
    d = TakeoverDetector()
    icheck("takeover-click-idle-ignored",
        !d.onEvent(TakeoverEvent.CLICK, wa, own, busy = false, nowMs = 10_000))
    // Click right after the agent's own tap is the agent's event echo.
    d = TakeoverDetector()
    d.recordAgentAction(10_000)
    icheck("takeover-click-agent-echo-ignored",
        !d.onEvent(TakeoverEvent.CLICK, wa, own, busy = true, nowMs = 10_400))
    // Click well after the agent's last action = user grabbed it.
    icheck("takeover-click-after-window",
        d.onEvent(TakeoverEvent.CLICK, wa, own, busy = true, nowMs = 12_000))
    // Our own overlay/app clicks and system UI never count.
    d = TakeoverDetector()
    icheck("takeover-own-pkg-ignored",
        !d.onEvent(TakeoverEvent.CLICK, own, own, busy = true, nowMs = 10_000))
    icheck("takeover-systemui-ignored",
        !d.onEvent(TakeoverEvent.CLICK, "com.android.systemui", own, busy = true, nowMs = 10_000))
    icheck("takeover-blank-pkg-ignored",
        !d.onEvent(TakeoverEvent.CLICK, "", own, busy = true, nowMs = 10_000))
    // Text/focus/window events are generated by agent typing and
    // navigation; they must never stop the task by themselves.
    d = TakeoverDetector()
    icheck("takeover-text-ignored",
        !d.onEvent(TakeoverEvent.TEXT_CHANGE, wa, own, busy = true, nowMs = 10_000))
    icheck("takeover-focus-ignored",
        !d.onEvent(TakeoverEvent.FOCUS, wa, own, busy = true, nowMs = 10_000))
    icheck("takeover-window-ignored",
        !d.onEvent(TakeoverEvent.WINDOW, wa, own, busy = true, nowMs = 10_000))
    // Scroll: a single scroll event is too weak (agent scroll gestures
    // stream events); two user scrolls clear of agent actions = takeover.
    d = TakeoverDetector()
    icheck("takeover-scroll-single-ignored",
        !d.onEvent(TakeoverEvent.SCROLL, wa, own, busy = true, nowMs = 10_000))
    icheck("takeover-scroll-pair",
        d.onEvent(TakeoverEvent.SCROLL, wa, own, busy = true, nowMs = 10_600))
    // Scrolls inside the agent-action window never accumulate.
    d = TakeoverDetector()
    d.recordAgentAction(10_000)
    icheck("takeover-scroll-agent-window-1",
        !d.onEvent(TakeoverEvent.SCROLL, wa, own, busy = true, nowMs = 10_500))
    icheck("takeover-scroll-agent-window-2",
        !d.onEvent(TakeoverEvent.SCROLL, wa, own, busy = true, nowMs = 11_000))
    // Reset clears agent-action + scroll history (new task).
    d.reset()
    icheck("takeover-reset-clears-scroll-history",
        !d.onEvent(TakeoverEvent.SCROLL, wa, own, busy = true, nowMs = 20_000))

    println("ROUND3_INTERRUPT_KOTLIN: $passed passed, $failed failed")
    if (failed > 0) throw AssertionError("$failed round3 interrupt tests failed")
    println("ALL_ROUND3_INTERRUPT_TESTS_OK")
}
