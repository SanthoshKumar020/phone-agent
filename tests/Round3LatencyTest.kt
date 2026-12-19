package com.santhosh.phoneagent

/**
 * Round-3 latency instrumentation + confirm-gate tests for the
 * pure-logic parts in RecoveryLogic.kt (Latency recorder,
 * SingleAnswerGate). The recorder takes durations as plain Longs —
 * callers measure with System.nanoTime() on device — so aggregation,
 * percentile and formatting logic is fully JVM-testable here. No
 * latency number in this file is a device measurement; they are
 * synthetic inputs checking the maths. Android-bound wiring
 * (AgentEngine / AgentAccessibilityService timestamps) cannot run
 * here and is covered by code review only.
 *
 * Run (JVM, no device):
 *   export JAVA_HOME=~/workspace/.phone-agent-tools/jdk
 *   export PATH=$JAVA_HOME/bin:$PATH
 *   T=~/workspace/.phone-agent-tools
 *   AJ=$T/android-sdk/platforms/android-34/android.jar
 *   $T/kotlinc/bin/kotlinc -cp $AJ -d /tmp/r3classes.jar \
 *     app/src/main/java/com/santhosh/phoneagent/RecoveryLogic.kt \
 *     tests/Round3LatencyTest.kt
 *   $T/jdk/bin/java -cp /tmp/r3classes.jar:$AJ:$T/kotlinc/lib/kotlin-stdlib.jar \
 *     com.santhosh.phoneagent.Round3LatencyTestKt
 */
private var passed = 0
private var failed = 0

private fun lcheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

private fun ms(v: Long): Long = v * 1_000_000L

fun main() {
    // ---------- formatDuration ----------
    lcheck("fmt-zero", Latency.formatDuration(0) == "0us")
    lcheck("fmt-negative-clamped", Latency.formatDuration(-5_000) == "0us")
    lcheck("fmt-micro", Latency.formatDuration(45_000) == "45us")
    lcheck("fmt-sub-ms", Latency.formatDuration(999_999) == "999us")
    lcheck("fmt-1ms", Latency.formatDuration(ms(1)) == "1.0ms")
    lcheck("fmt-ms-tenth", Latency.formatDuration(12_340_000) == "12.3ms")
    lcheck("fmt-ms-rounds-up", Latency.formatDuration(12_360_000) == "12.4ms")
    lcheck("fmt-999ms", Latency.formatDuration(ms(999)) == "999.0ms")
    lcheck("fmt-1s", Latency.formatDuration(ms(1_000)) == "1.0s")
    lcheck("fmt-seconds", Latency.formatDuration(ms(12_340)) == "12.3s")

    // ---------- empty recorder ----------
    Latency.reset()
    lcheck("empty-summary-null", Latency.summaryLine() == null)
    lcheck("empty-stats-null", Latency.stats(Latency.Stage.PARSE) == null)

    // ---------- negative durations are ignored (clock anomaly guard) ----------
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, -1_000)
    lcheck("negative-ignored-stats", Latency.stats(Latency.Stage.PARSE) == null)
    lcheck("negative-ignored-summary", Latency.summaryLine() == null)

    // ---------- zero duration is a real sample ----------
    Latency.record(Latency.Stage.PARSE, 0)
    lcheck("zero-counted", Latency.stats(Latency.Stage.PARSE)?.count == 1L)
    lcheck(
        "zero-in-summary",
        Latency.summaryLine() ==
            "Latency measured: parse=0us"
    )

    // ---------- per-command slots + summary format ----------
    Latency.reset()
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, 400_000)
    Latency.record(Latency.Stage.RESOLVE, 12_300_000)
    Latency.record(Latency.Stage.ACT, ms(2_100))
    Latency.record(Latency.Stage.TOTAL, ms(2_300))
    lcheck(
        "summary-command-stages",
        Latency.summaryLine() ==
            "Latency measured: parse=400us resolve=12.3ms act=2.1s " +
            "total=2.3s (act/total incl. waits+confirm)"
    )

    // llm stage appears between parse and resolve when present.
    Latency.reset()
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, ms(1))
    Latency.record(Latency.Stage.PARSE_LLM, ms(800))
    Latency.record(Latency.Stage.TOTAL, ms(900))
    lcheck(
        "summary-llm-stage",
        Latency.summaryLine() ==
            "Latency measured: parse=1.0ms llm=800.0ms total=900.0ms " +
            "(act/total incl. waits+confirm)"
    )

    // beginCommand clears slots (a command with no resolve must not
    // inherit the previous command's resolve number) but keeps
    // cumulative aggregates.
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, ms(2))
    Latency.record(Latency.Stage.TOTAL, ms(3))
    lcheck(
        "begin-clears-slots",
        Latency.summaryLine() ==
            "Latency measured: parse=2.0ms total=3.0ms " +
            "(act/total incl. waits+confirm)"
    )
    lcheck(
        "begin-keeps-aggregates",
        Latency.stats(Latency.Stage.PARSE)?.count == 2L
    )

    // Recording a command stage twice in one command: slot shows the
    // last, aggregate counts both.
    Latency.reset()
    Latency.beginCommand()
    Latency.record(Latency.Stage.RESOLVE, ms(5))
    Latency.record(Latency.Stage.RESOLVE, ms(7))
    lcheck(
        "slot-last-wins",
        Latency.summaryLine() == "Latency measured: resolve=7.0ms"
    )
    lcheck(
        "aggregate-counts-both",
        Latency.stats(Latency.Stage.RESOLVE)?.count == 2L
    )

    // ---------- aggregates: count/avg/min/max/percentiles ----------
    Latency.reset()
    for (v in 1L..64L) Latency.record(Latency.Stage.TREE_REBUILD, ms(v))
    val tree = Latency.stats(Latency.Stage.TREE_REBUILD)
    lcheck("agg-count", tree?.count == 64L)
    lcheck("agg-min", tree?.minNs == ms(1))
    lcheck("agg-max", tree?.maxNs == ms(64))
    // avg of 1..64 = 32.5ms
    lcheck("agg-avg", tree?.avgNs == 32_500_000L)
    // nearest-rank: p50 -> 32nd of 64, p95 -> 61st of 64
    lcheck("agg-p50", tree?.p50Ns == ms(32))
    lcheck("agg-p95", tree?.p95Ns == ms(61))

    // Ring holds only the last 64 samples for percentiles, while
    // count/min/max/avg stay cumulative over all samples.
    Latency.reset()
    for (v in 1L..100L) Latency.record(Latency.Stage.LOOKUP, ms(v))
    val lookup = Latency.stats(Latency.Stage.LOOKUP)
    lcheck("ring-count-cumulative", lookup?.count == 100L)
    lcheck("ring-min-cumulative", lookup?.minNs == ms(1))
    lcheck("ring-max-cumulative", lookup?.maxNs == ms(100))
    lcheck("ring-avg-cumulative", lookup?.avgNs == 50_500_000L)
    // last 64 samples are 37..100: p50 -> 32nd = 68, p95 -> 61st = 97
    lcheck("ring-p50-last64", lookup?.p50Ns == ms(68))
    lcheck("ring-p95-last64", lookup?.p95Ns == ms(97))

    // Single sample: every percentile is that sample.
    Latency.reset()
    Latency.record(Latency.Stage.LOOKUP, ms(4))
    val single = Latency.stats(Latency.Stage.LOOKUP)
    lcheck(
        "single-sample-percentiles",
        single?.p50Ns == ms(4) && single?.p95Ns == ms(4) &&
            single?.avgNs == ms(4)
    )

    // ---------- summary with background aggregates ----------
    Latency.reset()
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, 400_000)
    Latency.record(Latency.Stage.TOTAL, ms(50))
    // tree_rebuild: 100 samples avg 3.2ms is hard to hand-build;
    // use 2 samples 2.0/4.4 -> avg 3.2, p95 = max = 4.4, n=2.
    Latency.record(Latency.Stage.TREE_REBUILD, ms(2))
    Latency.record(Latency.Stage.TREE_REBUILD, 4_400_000)
    Latency.record(Latency.Stage.LOOKUP, 300_000)
    lcheck(
        "summary-with-aggregates",
        Latency.summaryLine() ==
            "Latency measured: parse=400us total=50.0ms " +
            "(act/total incl. waits+confirm) | " +
            "tree_rebuild avg=3.2ms p95=4.4ms n=2 | " +
            "lookup avg=300us p95=300us n=1"
    )

    // Aggregates alone (no command slots) still summarise, no
    // dangling separator.
    Latency.reset()
    Latency.record(Latency.Stage.TREE_REBUILD, ms(3))
    lcheck(
        "summary-aggregates-only",
        Latency.summaryLine() ==
            "Latency measured: tree_rebuild avg=3.0ms p95=3.0ms n=1"
    )

    // Background stages never occupy a per-command slot: after
    // beginCommand they still show as aggregates, not as a
    // this-command value.
    Latency.beginCommand()
    Latency.record(Latency.Stage.PARSE, ms(1))
    lcheck(
        "background-not-a-slot",
        Latency.summaryLine() ==
            "Latency measured: parse=1.0ms | " +
            "tree_rebuild avg=3.0ms p95=3.0ms n=1"
    )

    // ---------- concurrent recording loses nothing ----------
    Latency.reset()
    val threads = (1..8).map {
        Thread {
            repeat(1_000) { Latency.record(Latency.Stage.LOOKUP, 1_000) }
        }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join(10_000) }
    lcheck(
        "concurrent-record-count",
        Latency.stats(Latency.Stage.LOOKUP)?.count == 8_000L
    )
    lcheck(
        "concurrent-record-avg",
        Latency.stats(Latency.Stage.LOOKUP)?.avgNs == 1_000L
    )

    // ---------- SingleAnswerGate ----------
    val gate = SingleAnswerGate<Boolean>()
    lcheck("gate-starts-unanswered", gate.answer() == null && !gate.closed)
    lcheck("gate-first-wins", gate.tryAnswer(true))
    lcheck("gate-second-rejected", !gate.tryAnswer(false))
    lcheck("gate-answer-kept", gate.answer() == true)
    gate.close()
    lcheck("gate-closed-flag", gate.closed)
    lcheck("gate-after-close-rejected", !gate.tryAnswer(false))
    lcheck("gate-answer-survives-close", gate.answer() == true)

    // Close before any answer (timeout / stop): late overlay tap or
    // late voice result must not resurrect the confirmation.
    val gate2 = SingleAnswerGate<Int>()
    gate2.close()
    gate2.close() // idempotent
    lcheck("gate-close-first-rejects", !gate2.tryAnswer(1))
    lcheck("gate-close-first-unanswered", gate2.answer() == null)

    // false is a real answer, distinct from unanswered.
    val gate3 = SingleAnswerGate<Boolean>()
    lcheck("gate-false-accepted", gate3.tryAnswer(false))
    lcheck("gate-false-answer", gate3.answer() == false)
    lcheck("gate-false-blocks-yes", !gate3.tryAnswer(true))

    // Concurrent answers: exactly one winner.
    val gate4 = SingleAnswerGate<Int>()
    val wins = java.util.concurrent.atomic.AtomicInteger(0)
    val racers = (1..16).map { i ->
        Thread { if (gate4.tryAnswer(i)) wins.incrementAndGet() }
    }
    racers.forEach { it.start() }
    racers.forEach { it.join(10_000) }
    lcheck("gate-concurrent-one-winner", wins.get() == 1)
    lcheck("gate-concurrent-answer-set", gate4.answer() != null)

    println("Round3LatencyTest: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
