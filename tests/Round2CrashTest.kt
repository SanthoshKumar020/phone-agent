package com.santhosh.phoneagent

/**
 * Round-2 crash/race regression tests for the pure-logic parts of
 * Core.kt (LogBus, MachiStatus). Android-bound fixes in
 * MachiService/MainActivity/OverlayService/VoiceManager/
 * WakeWordManager cannot run here — no device, no Robolectric in
 * this build — and are covered by code review only (see worker
 * report). This file must never claim device verification.
 *
 * Run (JVM, no device):
 *   export JAVA_HOME=~/workspace/.phone-agent-tools/jdk
 *   export PATH=$JAVA_HOME/bin:$PATH
 *   T=~/workspace/.phone-agent-tools
 *   AJ=$T/android-sdk/platforms/android-34/android.jar
 *   $T/kotlinc/bin/kotlinc -cp $AJ -d /tmp/r2classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/Core.kt \
 *     tests/Round2CrashTest.kt
 *   $T/jdk/bin/java -cp /tmp/r2classes.jar:$AJ:$T/kotlinc/lib/kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.Round2CrashTestKt
 */
private var passed = 0
private var failed = 0

private fun ccheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

fun main() {
    // ---------- LogBus: a throwing listener must not crash the logger ----------
    // Reachable: MainActivity's listener touches a TextView; any
    // listener exception used to propagate into whatever thread was
    // logging (engine worker, recognizer callback) and crash it.
    LogBus.listener = { throw RuntimeException("listener boom") }
    var threw = false
    try { LogBus.log("round2 listener-throw probe") } catch (_: Throwable) { threw = true }
    ccheck("logbus-throwing-listener-no-crash", !threw)
    LogBus.listener = null

    // ---------- LogBus: listener must not run under the LogBus lock ----------
    // If the listener blocks (slow UI work), other threads calling
    // all()/log() must not be stuck behind it.
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    LogBus.listener = {
        entered.countDown()
        release.await(5, java.util.concurrent.TimeUnit.SECONDS)
    }
    val logger = Thread { LogBus.log("round2 lock probe") }
    logger.start()
    val listenerEntered = entered.await(5, java.util.concurrent.TimeUnit.SECONDS)
    val reader = Thread { LogBus.all() }
    reader.start()
    reader.join(2000)
    val readerDoneWhileListenerBlocked = !reader.isAlive
    release.countDown()
    logger.join(5000)
    reader.join(5000)
    LogBus.listener = null
    ccheck("logbus-listener-entered", listenerEntered)
    ccheck("logbus-listener-not-under-lock", readerDoneWhileListenerBlocked)

    // ---------- LogBus: cap + content survive ----------
    repeat(250) { LogBus.log("round2 filler $it") }
    val all = LogBus.all()
    ccheck("logbus-capped-200", all.lines().size == 200)
    ccheck("logbus-keeps-newest", all.contains("round2 filler 249"))
    ccheck("logbus-drops-oldest", !all.contains("round2 filler 0]") &&
        !all.lines().any { it.endsWith("round2 filler 0") })

    // ---------- LogBus: concurrent logging loses nothing structural ----------
    LogBus.listener = null
    val threads = (1..8).map { t ->
        Thread { repeat(100) { LogBus.log("round2 conc $t-$it") } }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join(10000) }
    ccheck("logbus-concurrent-capped", LogBus.all().lines().size == 200)

    // ---------- MachiStatus FSM ----------
    MachiStatus.state = MachiState.OFFLINE
    ccheck("fsm-offline-to-initializing", MachiStatus.transition(MachiState.INITIALIZING))
    ccheck("fsm-self-transition-ok", MachiStatus.transition(MachiState.INITIALIZING))
    ccheck("fsm-invalid-blocked", !MachiStatus.transition(MachiState.EXECUTING) &&
        MachiStatus.state == MachiState.INITIALIZING)
    ccheck("fsm-initializing-to-standby", MachiStatus.transition(MachiState.STANDBY))
    ccheck("fsm-standby-to-wake", MachiStatus.transition(MachiState.WAKE_WORD_DETECTED))
    ccheck("fsm-wake-to-executing", MachiStatus.transition(MachiState.EXECUTING))
    ccheck("fsm-executing-to-confirm", MachiStatus.transition(MachiState.WAITING_FOR_CONFIRMATION))
    ccheck("fsm-confirm-to-standby", MachiStatus.transition(MachiState.STANDBY))
    ccheck("fsm-standby-to-offline", MachiStatus.transition(MachiState.OFFLINE))

    // Turn IDs: stale turn is never current after a newer turn starts.
    val t1 = MachiStatus.newTurn()
    ccheck("turn-current", MachiStatus.isCurrent(t1))
    val t2 = MachiStatus.newTurn()
    ccheck("turn-stale-dropped", !MachiStatus.isCurrent(t1) && MachiStatus.isCurrent(t2) && t2 > t1)

    println("ROUND2_CRASH_KOTLIN: $passed passed, $failed failed")
    if (failed > 0) throw AssertionError("$failed round2 crash tests failed")
    println("ALL_ROUND2_CRASH_TESTS_OK")
}
