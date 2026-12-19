package com.santhosh.phoneagent

/**
 * Round-3 overlay annotation + pause-gate regression tests for the
 * pure-logic parts extracted into Core.kt (ConfirmGate, ConfirmText,
 * AnnotationGate). Android-bound surface code in OverlayService /
 * MainActivity (window add/remove, dialog show/dismiss, rotation)
 * cannot run here — no device, no Robolectric in this build — and
 * is covered by code review only (see worker report). This file
 * must never claim device/K13 verification.
 *
 * Run (JVM, no device):
 *   export JAVA_HOME=~/workspace/.phone-agent-tools/jdk
 *   export PATH=$JAVA_HOME/bin:$PATH
 *   T=~/workspace/.phone-agent-tools
 *   AJ=$T/android-sdk/platforms/android-34/android.jar
 *   $T/kotlinc/bin/kotlinc -cp $AJ -d /tmp/r3classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/Core.kt \
 *     tests/Round3OverlayTest.kt
 *   $T/jdk/bin/java -cp /tmp/r3classes.jar:$AJ:$T/kotlinc/lib/kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.Round3OverlayTestKt
 */
private var passed = 0
private var failed = 0

private fun ocheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

fun main() {
    // ---------- ConfirmGate: single answer, first wins ----------
    // Reachable: voice answer + button tap race in AgentEngine.confirm;
    // the surface must never deliver two answers for one question.
    run {
        val gate = ConfirmGate()
        val answers = mutableListOf<Boolean>()
        val gen = gate.begin { answers.add(it) }
        ocheck("gate-pending-after-begin", gate.isPending())
        ocheck("gate-first-answer-accepted", gate.answer(gen, true))
        ocheck("gate-second-answer-refused", !gate.answer(gen, false))
        ocheck("gate-delivered-once-true", answers == listOf(true))
        ocheck("gate-not-pending-after-answer", !gate.isPending())
    }

    // ---------- ConfirmGate: supersede answers old question NO ----------
    // Reachable: showConfirm removed the old panel without answering
    // its onChoice; the old engine confirm hung to its 30s timeout.
    // A replaced question must resolve immediately as "no".
    run {
        val gate = ConfirmGate()
        val oldAnswers = mutableListOf<Boolean>()
        val newAnswers = mutableListOf<Boolean>()
        val oldGen = gate.begin { oldAnswers.add(it) }
        val newGen = gate.begin { newAnswers.add(it) }
        ocheck("gate-supersede-answers-old-no", oldAnswers == listOf(false))
        ocheck("gate-supersede-new-pending", gate.isPending() && newAnswers.isEmpty())
        // Stale surface (old panel button / old auto-dismiss) must not
        // answer the NEW question: tapping ✓Aama on a leftover panel
        // for question A must never confirm question B (send/delete).
        ocheck("gate-stale-gen-answer-refused", !gate.answer(oldGen, true))
        ocheck("gate-stale-gen-new-untouched", newAnswers.isEmpty() && gate.isPending())
        ocheck("gate-new-gen-answer-accepted", gate.answer(newGen, true))
        ocheck("gate-new-delivered-true", newAnswers == listOf(true))
    }

    // ---------- ConfirmGate: dismiss/timeout/destroy default NO ----------
    // Cancel (Stop button), auto-dismiss and service destroy all
    // route through dismiss(); it must answer false, exactly once.
    run {
        val gate = ConfirmGate()
        val answers = mutableListOf<Boolean>()
        gate.begin { answers.add(it) }
        ocheck("gate-dismiss-accepted", gate.dismiss())
        ocheck("gate-dismiss-answers-no", answers == listOf(false))
        ocheck("gate-dismiss-twice-refused", !gate.dismiss())
        ocheck("gate-dismiss-no-pending-refused", !ConfirmGate().dismiss())
    }

    // ---------- ConfirmGate: throwing callback isolated ----------
    // A callback that throws (dead activity, engine lock issue) must
    // not break the gate or swallow the supersede "no" for others.
    run {
        val gate = ConfirmGate()
        gate.begin { throw RuntimeException("callback boom") }
        var threw = false
        try { gate.begin { } } catch (_: Throwable) { threw = true }
        ocheck("gate-supersede-throwing-callback-isolated", !threw)
        threw = false
        try { gate.dismiss() } catch (_: Throwable) { threw = true }
        ocheck("gate-dismiss-after-throw-ok", !threw && !gate.isPending())
    }

    // ---------- ConfirmGate: auto-dismiss bound ----------
    // Engine confirm times out as "no" at 30s; the surface must not
    // stay tappable meaningfully past that (tap would look accepted
    // while the engine already gave up).
    ocheck("gate-auto-dismiss-within-engine-timeout",
        ConfirmGate.AUTO_DISMISS_MS in 1..30_000L)

    // ---------- ConfirmText: blank question is not answerable ----------
    // A blank/control-only question must never render an empty panel
    // with a ✓Aama button; caller answers "no" without showing it.
    ocheck("text-blank-not-answerable", !ConfirmText.isAnswerable(""))
    ocheck("text-spaces-not-answerable", !ConfirmText.isAnswerable("   \n  "))
    ocheck("text-control-only-not-answerable",
        !ConfirmText.isAnswerable("\u0001\u0002\u202E"))
    ocheck("text-real-question-answerable",
        ConfirmText.isAnswerable("Arun ku 'hi' anupava machi?"))

    // ---------- ConfirmText: sanitize spoofing characters ----------
    // Confirm text embeds screen/user-derived content (message body).
    // Control chars and bidi overrides can visually reorder/spoof
    // what the user thinks they are confirming; strip them, keep
    // ordinary newlines.
    run {
        val dirty = "Arun ku '\u202Ehi\u202C\u0007' anupava?\r\n\r\n\r\n\r\nConfirm pannu"
        val clean = ConfirmText.sanitize(dirty)
        ocheck("text-strips-bidi-and-control",
            clean.none { it == '\u202E' || it == '\u202C' || it == '\u0007' })
        ocheck("text-collapses-blank-lines", !clean.contains("\n\n\n"))
        ocheck("text-keeps-content", clean.contains("Arun") && clean.contains("anupava"))
    }

    // ---------- ConfirmText: length cap keeps buttons reachable ----------
    // Unbounded message text in a wrap-content bottom panel can push
    // the ✓/✕ row off-screen. Display is capped with a visible
    // truncation marker (full text is spoken by the engine).
    run {
        val long = "x".repeat(5000)
        val clean = ConfirmText.sanitize(long)
        ocheck("text-capped", clean.length <= ConfirmText.MAX_CHARS + 80)
        ocheck("text-truncation-marked", clean.contains("…"))
        val short = "Sopna ku hi anupava machi?"
        ocheck("text-short-unchanged", ConfirmText.sanitize(short) == short)
    }

    // ---------- AnnotationGate: duration clamp ----------
    // Caller-supplied durations are unclamped today: a huge value
    // leaves a stale target box over a changed screen indefinitely.
    ocheck("annot-clamp-max", AnnotationGate.clampDuration(60_000) == 8_000L)
    ocheck("annot-clamp-min-visible", AnnotationGate.clampDuration(50) == 300L)
    ocheck("annot-clamp-normal", AnnotationGate.clampDuration(2_500) == 2_500L)
    ocheck("annot-nonpositive-rejected", AnnotationGate.clampDuration(0) == 0L &&
        AnnotationGate.clampDuration(-5) == 0L)

    // ---------- AnnotationGate: expiry / restore-after-capture ----------
    // restoreAfterCapture must not resurrect boxes whose expiry
    // passed while hidden for a screenshot.
    run {
        val gate = AnnotationGate()
        val gen = gate.show(2_500, nowMs = 1_000)
        ocheck("annot-show-returns-gen", gen != null)
        ocheck("annot-live-before-expiry", gate.isLive(3_499))
        ocheck("annot-dead-at-expiry", !gate.isLive(3_500))
        ocheck("annot-dead-after-expiry", !gate.isLive(99_000))
        ocheck("annot-show-nonpositive-null", gate.show(0, nowMs = 1_000) == null)
    }

    // ---------- AnnotationGate: clear / stale clear runnable ----------
    // Cancel/destroy/rotation clear immediately; a delayed clear
    // runnable from an older annotation must not wipe a newer one.
    run {
        val gate = AnnotationGate()
        val gen1 = gate.show(6_000, nowMs = 0)!!
        gate.clear()
        ocheck("annot-clear-kills", !gate.isLive(100))
        val gen2 = gate.show(6_000, nowMs = 200)!!
        ocheck("annot-stale-clear-refused", !gate.clearIfCurrent(gen1))
        ocheck("annot-new-survives-stale-clear", gate.isLive(300))
        ocheck("annot-current-clear-accepted", gate.clearIfCurrent(gen2))
        ocheck("annot-current-clear-kills", !gate.isLive(300))
    }

    println("Round3Overlay: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
