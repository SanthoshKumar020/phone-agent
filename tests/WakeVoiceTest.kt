package com.santhosh.phoneagent

// Pure-logic tests for VoiceLogic.kt (no Android). Run with kotlinc:
//   kotlinc app/src/main/java/com/santhosh/phoneagent/VoiceLogic.kt \
//           tests/WakeVoiceTest.kt -include-runtime -d /tmp/waketest.jar
//   java -jar /tmp/waketest.jar
fun wcheck(name: String, cond: Boolean) {
    println((if (cond) "PASS " else "FAIL ") + name)
    if (!cond) throw AssertionError(name)
}

fun main() {
    // Mic FSM: single owner, preemption order, stale release no-op.
    val fsm = MicFsm()
    var wakeCancelled = false
    val wakeTurn = fsm.acquire(MicOwner.WAKE) { wakeCancelled = true }
    wcheck("wake-acquires", wakeTurn > 0 && fsm.owner == MicOwner.WAKE)
    wcheck("wake-cannot-preempt-self-priority", fsm.acquire(MicOwner.WAKE) > 0)
    val listenTurn = fsm.acquire(MicOwner.LISTEN)
    wcheck("listen-preempts-wake", listenTurn > 0 && fsm.owner == MicOwner.LISTEN)
    wcheck("stale-release-noop", !fsm.release(wakeTurn) && fsm.owner == MicOwner.LISTEN)
    wcheck("speak-cannot-preempt-listen", fsm.acquire(MicOwner.SPEAK) == -1L)
    wcheck("wake-cannot-preempt-listen", fsm.acquire(MicOwner.WAKE) == -1L)
    var freed = 0
    fsm.onFreed = { freed++ }
    wcheck("release-frees", fsm.release(listenTurn) && fsm.owner == MicOwner.NONE && freed == 1)
    val speakTurn = fsm.acquire(MicOwner.SPEAK)
    wcheck("speak-acquires-free", speakTurn > 0)
    wcheck("wake-cannot-preempt-speak", fsm.acquire(MicOwner.WAKE) == -1L)
    fsm.forceRelease()
    wcheck("force-release", fsm.owner == MicOwner.NONE && !fsm.isCurrent(speakTurn))

    // Barge-in: strong phrases always, bare words echo-guarded.
    wcheck("barge-strong", BargeInDetector.isStop("machi stop", "long reply text"))
    wcheck("barge-strong-vendam", BargeInDetector.isStop("hey machi vendam", "reply"))
    wcheck("barge-bare", BargeInDetector.isStop("vendam", "youtube open panniten"))
    wcheck("barge-echo-guard", !BargeInDetector.isStop("vendaam", "aama na aama sollu vendaam na illa sollu"))
    wcheck("barge-not-stop", !BargeInDetector.isStop("youtube open pannu", "reply"))
    wcheck("barge-mid-sentence-bare", !BargeInDetector.isStop("adhu vendam nu sonnen", "reply"))

    // Early commit: whitelist complete commands only.
    wcheck("early-scroll", EarlyCommit.isComplete("scroll pannu"))
    wcheck("early-open", EarlyCommit.isComplete("youtube open pannu"))
    wcheck("early-stop", EarlyCommit.isComplete("machi stop"))
    wcheck("early-no-whatsapp", !EarlyCommit.isComplete("whatsapp la arun ku hi message pannu"))
    wcheck("early-no-slot-open", !EarlyCommit.isComplete("whatsapp open pannu"))
    wcheck("early-no-bare-yes", !EarlyCommit.isComplete("aama"))
    wcheck("early-no-partial-open", !EarlyCommit.isComplete("youtube open"))
    wcheck("early-no-zomato", !EarlyCommit.isComplete("zomato la dosa order pannu"))

    // Wake phrase extraction.
    wcheck("wake-trailing", WakePhrase.extract("hey machi youtube open pannu") == "youtube open pannu")
    wcheck("wake-bare", WakePhrase.extract("hey machi") == "")
    wcheck("wake-machi-first", WakePhrase.extract("machi scroll pannu") == "scroll pannu")
    wcheck("wake-mid-machi-no", WakePhrase.extract("avan machi nu sonnan") == null)
    wcheck("wake-none", WakePhrase.extract("youtube open pannu") == null)

    println("ALL_WAKE_VOICE_TESTS_OK")
}
