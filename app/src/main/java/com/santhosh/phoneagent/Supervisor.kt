package com.santhosh.phoneagent

import android.content.Context
import java.security.MessageDigest

/**
 * Supervisor layer (original implementation, ideas from mobile-agent
 * research report 19 Dec — no third-party code copied; licenses of
 * referenced repos noted in REPORT-SUPERVISOR.md): screen
 * fingerprint + settle tracking, interruption classifier, loop
 * detection, per-app selector packs, confirmation checkpoints,
 * macro replay hooks, planner/reflector verdicts.
 */
object ScreenFingerprint {
    /** Stable hash ignoring volatile digits (times, counts, views). */
    fun of(pkg: String, nodes: List<RecoveryLogic.ScreenNode>): String {
        val parts = nodes.filter { !it.editable }
            .flatMap { listOf(it.normLabel, it.normDesc, it.normId) }
            .map { it.replace(Regex("\\d+"), "#").trim() }
            .filter { it.length >= 2 }
            .distinct().sorted().take(60)
        val dialog = nodes.any {
            it.className.contains("Dialog") || it.normId.contains("dialog")
        }
        val raw = pkg + "|" + dialog + "|" + parts.joinToString(",")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}

/** Settle = no UI events for [quietMs]; never fixed sleep alone. */
class SettleTracker(private val quietMs: Long = 350) {
    private var lastEventMs: Long = 0
    private var startedMs: Long = 0
    fun start(nowMs: Long) { startedMs = nowMs; lastEventMs = nowMs }
    fun onEvent(nowMs: Long) { lastEventMs = nowMs }
    fun isSettled(nowMs: Long, minWaitMs: Long = 250): Boolean =
        nowMs - startedMs >= minWaitMs && nowMs - lastEventMs >= quietMs
    fun isTimedOut(nowMs: Long, timeoutMs: Long): Boolean =
        nowMs - startedMs >= timeoutMs
}

enum class Interruption {
    NONE, SAFE_DISMISS, AD, LOGIN_TAKEOVER, PERMISSION,
    PAYMENT, UNEXPECTED_PACKAGE, KEYBOARD
}

enum class SupervisorAction {
    PROCEED, DISMISS_SAFE, WAIT, TAKEOVER, BACK_AND_RELAUNCH
}

object InterruptionClassifier {
    private val NEVER_TAP = setOf(
        "allow", "install", "subscribe", "pay", "buy", "accept all",
        "accept", "delete", "send", "call", "sign up", "watch",
        "visit advertiser", "get offer"
    )
    private val SAFE_DISMISS = setOf(
        "not now", "later", "skip", "no thanks", "close", "dismiss",
        "maybe later", "remind me later"
    )
    private val LOGIN = listOf(
        "log in", "login", "sign in", "enter otp", "verification code",
        "captcha", "password"
    )
    private val PAYMENT = listOf(
        "pay now", "payment", "upi", "card number", "cvv", "pin"
    )

    fun neverTap(label: String): Boolean =
        RecoveryLogic.normalize(label) in NEVER_TAP

    fun safeDismissLabel(nodes: List<RecoveryLogic.ScreenNode>): String? =
        nodes.firstOrNull {
            !it.editable && it.clickable &&
                (it.normLabel in SAFE_DISMISS || it.normDesc in SAFE_DISMISS)
        }?.let { it.label.ifBlank { it.desc } }

    fun classify(
        pkg: String,
        targetPkg: String,
        ownPkg: String,
        nodes: List<RecoveryLogic.ScreenNode>
    ): Pair<Interruption, SupervisorAction> {
        val labels = nodes.filter { !it.editable }
            .flatMap { listOf(it.normLabel, it.normDesc) }
        if (pkg.isNotEmpty() && targetPkg.isNotEmpty() &&
            pkg != targetPkg && pkg != ownPkg &&
            !pkg.contains("systemui") && !pkg.contains("launcher") &&
            !pkg.contains("inputmethod") && !pkg.contains("keyboard")
        ) {
            return when {
                pkg.contains("permissioncontroller") ||
                    labels.any { it == "allow" } ->
                    Interruption.PERMISSION to SupervisorAction.TAKEOVER
                else -> Interruption.UNEXPECTED_PACKAGE to
                    SupervisorAction.BACK_AND_RELAUNCH
            }
        }
        if (labels.any { l -> LOGIN.any { l.contains(it) } } &&
            nodes.any { it.editable }
        ) return Interruption.LOGIN_TAKEOVER to SupervisorAction.TAKEOVER
        if (labels.any { l -> PAYMENT.any { l == it || l.startsWith("$it ") } })
            return Interruption.PAYMENT to SupervisorAction.TAKEOVER
        if (nodes.any { RecoveryLogic.isAdMarker(it) })
            return Interruption.AD to SupervisorAction.WAIT
        if (safeDismissLabel(nodes) != null)
            return Interruption.SAFE_DISMISS to SupervisorAction.DISMISS_SAFE
        return Interruption.NONE to SupervisorAction.PROCEED
    }
}

/** Same fingerprint+action repeated, or A-B-A-B oscillation = loop. */
class LoopDetector(private val maxRepeats: Int = 3) {
    private val history = mutableListOf<Pair<String, String>>()
    fun record(fingerprint: String, action: String): Boolean {
        history.add(fingerprint to action)
        if (history.size > 24) history.removeAt(0)
        val same = history.takeLast(maxRepeats)
        if (same.size == maxRepeats &&
            same.all { it == same.first() }
        ) return true
        val last4 = history.takeLast(4)
        return last4.size == 4 && last4[0] == last4[2] &&
            last4[1] == last4[3] && last4[0] != last4[1]
    }
    fun reset() = history.clear()
    fun size(): Int = history.size
}

/** Versioned per-app selector pack: anchors + lexicons only. */
data class SelectorPack(
    val pkg: String,
    val version: Int,
    val anchors: List<String>,
    val safeDismiss: List<String>,
    val neverTap: List<String>
)

object SelectorPacks {
    private val packs = listOf(
        SelectorPack("com.whatsapp", 1,
            listOf("search", "chats", "message"),
            listOf("not now", "later", "skip"),
            listOf("allow", "pay", "delete", "call")),
        SelectorPack("com.google.android.youtube", 1,
            listOf("search", "home", "subscriptions", "latest from"),
            listOf("not now", "later", "no thanks", "skip"),
            listOf("watch", "sign up", "subscribe", "install")),
        SelectorPack("com.instagram.android", 1,
            listOf("search", "explore", "accounts", "follow", "following"),
            listOf("not now", "later", "skip"),
            listOf("allow", "sign up", "follow", "delete")),
        SelectorPack("com.android.chrome", 1,
            listOf("search", "address"),
            listOf("no thanks", "later", "skip"),
            listOf("allow", "accept all", "install")),
        SelectorPack("com.application.zomato", 1,
            listOf("search", "add", "cart"),
            listOf("not now", "later", "skip"),
            listOf("pay", "place order", "allow")),
        SelectorPack("com.openai.chatgpt", 1,
            listOf("message", "ask", "send"),
            listOf("continue", "skip", "not now", "log in later"),
            listOf("pay", "subscribe", "allow"))
    )
    fun forPackage(pkg: String): SelectorPack? =
        packs.firstOrNull { it.pkg == pkg }
    fun all(): List<SelectorPack> = packs
}

/**
 * Confirmation checkpoint persisted before leaving the target app;
 * on approve, resume re-grounds on the fresh tree (never stale
 * coordinates) and expires after [EXPIRY_MS].
 */
data class Checkpoint(
    val taskId: String,
    val targetPkg: String,
    val pendingAction: String,
    val fingerprint: String,
    val anchors: List<String>,
    val payload: String,
    val createdMs: Long
) {
    fun isExpired(nowMs: Long): Boolean = nowMs - createdMs > EXPIRY_MS
    fun serialize(): String = listOf(
        taskId, targetPkg, pendingAction, fingerprint,
        anchors.joinToString(","), payload.replace("|", "/"),
        createdMs.toString()
    ).joinToString("|")

    companion object {
        const val EXPIRY_MS = 5 * 60 * 1000L
        fun deserialize(raw: String?): Checkpoint? {
            val p = raw?.split("|") ?: return null
            if (p.size != 7) return null
            return Checkpoint(
                p[0], p[1], p[2], p[3],
                p[4].split(",").filter { it.isNotBlank() },
                p[5], p[6].toLongOrNull() ?: return null
            )
        }
    }
}

object CheckpointStore {
    private fun sp(c: Context) =
        c.getSharedPreferences("machi_checkpoint", Context.MODE_PRIVATE)
    fun save(c: Context, cp: Checkpoint) =
        sp(c).edit().putString("pending", cp.serialize()).apply()
    fun load(c: Context): Checkpoint? =
        Checkpoint.deserialize(sp(c).getString("pending", null))
    fun clear(c: Context) = sp(c).edit().clear().apply()
}

/** Macro replay hooks: selector steps only, no coordinates, no LLM. */
data class MacroStep(val action: String, val selector: String)
data class Macro(val name: String, val pkg: String, val steps: List<MacroStep>)

object MacroReplay {
    private val ALLOWED = setOf(
        "tap_exact", "type_search", "scroll", "back", "wait_text"
    )
    fun validate(macro: Macro): Boolean =
        macro.steps.isNotEmpty() && macro.steps.all {
            it.action in ALLOWED && it.selector.isNotBlank() &&
                !InterruptionClassifier.neverTap(it.selector)
        }
    fun nextStep(macro: Macro, index: Int): MacroStep? =
        macro.steps.getOrNull(index)
}

/**
 * Latest-speak-wins generation gate (pure logic, JVM-testable).
 * VoiceManager takes [next] on every speak(); a speakAndThen
 * continuation captures [current] and must drop itself when the
 * gate has moved on. [invalidate] is the stop path: barge-in /
 * manual stopSpeaking() invalidates, so a pending continuation
 * (confirm listen, command listen) can never fire after the user
 * already said stop — previously stopSpeaking() left the
 * generation untouched and the continuation fired anyway.
 */
class SpeakGate {
    private val gen = java.util.concurrent.atomic.AtomicLong(0)
    fun next(): Long = gen.incrementAndGet()
    fun current(): Long = gen.get()
    fun isCurrent(g: Long): Boolean = g == gen.get()
    fun invalidate() { gen.incrementAndGet() }
}

enum class TakeoverEvent { CLICK, SCROLL, TEXT_CHANGE, FOCUS, WINDOW }

/**
 * User-touch takeover classifier (pure logic, JVM-testable).
 *
 * The agent's own taps/scrolls generate the same accessibility
 * CLICKED/SCROLLED events as the user's fingers, so timing against
 * the agent's own recorded actions is the only discriminator
 * available without touch-exploration mode (which would change how
 * the user's touches are delivered — not safe to enable blind).
 * Rules, deliberately conservative (a false positive stops a task
 * the user wanted; a false negative lets the agent fight the user
 * for one more step, and voice/overlay stop still work):
 *  - only while the agent is busy, only in another app's package;
 *  - CLICK counts only if no agent action in the last
 *    [agentActionWindowMs] (the agent's own click echo lands fast);
 *  - SCROLL needs two events within [scrollPairMs], both at least
 *    [scrollAgentWindowMs] after the last agent action (agent
 *    scroll gestures stream SCROLLED events);
 *  - TEXT_CHANGE/FOCUS/WINDOW never count (agent typing/navigation
 *    generates all three).
 * Wiring contract for AgentAccessibilityService (cross-lane, not
 * yet wired): call [recordAgentAction] immediately before every
 * performAction/gesture dispatch, feed CLICKED/SCROLLED events to
 * [onEvent] with engine.busy, and on true call
 * MachiService.onUserTakeover(). [reset] at each new task.
 * Residual risk, stated plainly: an agent click echo delayed past
 * the window (slow app) reads as takeover and stops the task —
 * fail-safe direction, needs K13 timing verification.
 */
class TakeoverDetector(
    private val agentActionWindowMs: Long = 900,
    private val scrollAgentWindowMs: Long = 1500,
    private val scrollPairMs: Long = 1200
) {
    private var lastAgentActionMs: Long? = null
    private var lastUserScrollMs: Long? = null

    @Synchronized fun recordAgentAction(nowMs: Long) {
        lastAgentActionMs = nowMs
    }

    @Synchronized fun reset() {
        lastAgentActionMs = null
        lastUserScrollMs = null
    }

    @Synchronized fun onEvent(
        event: TakeoverEvent,
        pkg: String,
        ownPkg: String,
        busy: Boolean,
        nowMs: Long
    ): Boolean {
        if (!busy || pkg.isBlank() || pkg == ownPkg) return false
        if (pkg.contains("systemui") || pkg.contains("launcher") ||
            pkg.contains("inputmethod") || pkg.contains("keyboard")
        ) return false
        val sinceAgent = lastAgentActionMs?.let { nowMs - it }
        return when (event) {
            TakeoverEvent.CLICK ->
                sinceAgent == null || sinceAgent > agentActionWindowMs
            TakeoverEvent.SCROLL -> {
                if (sinceAgent != null && sinceAgent <= scrollAgentWindowMs) {
                    false
                } else {
                    val prev = lastUserScrollMs
                    lastUserScrollMs = nowMs
                    prev != null && nowMs - prev <= scrollPairMs
                }
            }
            TakeoverEvent.TEXT_CHANGE, TakeoverEvent.FOCUS,
            TakeoverEvent.WINDOW -> false
        }
    }
}

/** Planner/reflector: did the action have the expected effect? */
enum class ReflectVerdict { SUCCESS, NO_EFFECT, WRONG_SCREEN, LOOP }

object Reflector {
    fun reflect(
        beforeFingerprint: String,
        afterFingerprint: String,
        expectedPkg: String,
        actualPkg: String,
        loopDetected: Boolean
    ): Pair<ReflectVerdict, String> = when {
        loopDetected -> ReflectVerdict.LOOP to
            "same screen+action repeated; replan or ask user"
        expectedPkg.isNotEmpty() && actualPkg.isNotEmpty() &&
            expectedPkg != actualPkg -> ReflectVerdict.WRONG_SCREEN to
            "back and relaunch $expectedPkg, re-ground selectors"
        beforeFingerprint == afterFingerprint ->
            ReflectVerdict.NO_EFFECT to
                "try alternate locator tier once, then replan"
        else -> ReflectVerdict.SUCCESS to "verify post-condition, continue"
    }
}
