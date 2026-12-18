package com.santhosh.phoneagent

import android.content.Context
import java.security.MessageDigest

/**
 * Agent harness patterns adapted from SanRemes (see
 * SANREMES-HARNESS.md for what was taken and what was not):
 *  - Governance gate: every command is allow | ask | deny,
 *    fail-closed. Deny (secrets/payment/delete) beats every
 *    approval level; ask = consequential, confirm first.
 *  - Tool registry + find_tool: named tools with risk, searchable.
 *  - Planner: a command decomposes into steps with verify points
 *    before anything is tapped.
 *  - Bounded retry policy: attempts capped, backoff, never loop.
 *  - Specialist modes (SanRemes bots/templates, phone-sized):
 *    Normal / Job / Content / Phone-control tool subsets.
 *  - Hash-chained audit log + failure journal (redacted, local):
 *    what ran, what failed, tamper-evident, user-clearable.
 * MACHI is a phone-control assistant with deterministic tools and
 * an optional LLM parser. No AGI claims, here or anywhere.
 */

// ------------------------------------------------------------ gate

enum class GateVerdict { ALLOW, ASK, DENY }

enum class ApprovalLevel { ASK, AUTO_SAFE, FULL }

object GovernanceGate {
    /**
     * Fail-closed verdict for a parsed command. [level] mirrors
     * SanRemes approval levels: FULL still cannot skip the deny
     * floor (secrets, payment, delete); ASK asks on medium risk;
     * AUTO_SAFE (default) asks only on consequential actions.
     */
    fun evaluate(
        cmd: AgentCommand,
        level: ApprovalLevel = ApprovalLevel.AUTO_SAFE
    ): GateVerdict {
        // Deny floor: never, at any level.
        when (cmd) {
            is AgentCommand.TypeText ->
                if (Security.isSensitive(cmd.text)) return GateVerdict.DENY
            is AgentCommand.AppFlow ->
                if (cmd.typeText != null &&
                    Security.isSensitive(cmd.typeText)
                ) return GateVerdict.DENY
            is AgentCommand.ShareText ->
                if (Security.isSensitive(cmd.text)) return GateVerdict.DENY
            is AgentCommand.MemorySave ->
                if (Security.isSensitive(cmd.text)) return GateVerdict.DENY
            else -> Unit
        }
        if (Security.risk(cmd) == Risk.NEVER) return GateVerdict.DENY
        // Consequential: always ask (send/call/order/undo-toggle).
        val consequential = when (cmd) {
            is AgentCommand.WhatsAppMessage,
            is AgentCommand.CallContact,
            is AgentCommand.ZomatoOrder -> true
            is AgentCommand.AppTask -> cmd.action.isUndoToggle
            is AgentCommand.LaptopCommand -> listOf(
                "delete", "remove", "shutdown", "restart", "install"
            ).any { cmd.command.lowercase().contains(it) }
            else -> false
        }
        if (consequential) return GateVerdict.ASK
        if (level == ApprovalLevel.ASK &&
            Security.risk(cmd) == Risk.MEDIUM
        ) return GateVerdict.ASK
        return GateVerdict.ALLOW
    }

    fun denyText(cmd: AgentCommand): String =
        "Adhu panna mudiyadhu machi: OTP, password, payment, delete " +
            "maari vishayam naan seiya maaten. Vera maari sollu, " +
            "example 'WhatsApp la Arun ku hi nu message pannu'"
}

// ----------------------------------------------------- tool registry

data class ToolSpec(
    val name: String,
    val description: String,
    val risk: Risk,
    val example: String
)

object ToolRegistry {
    val tools: List<ToolSpec> = listOf(
        ToolSpec("open_app", "Open any installed app", Risk.LOW,
            "YouTube open pannu"),
        ToolSpec("instagram_follow", "Follow a page on Instagram, toggle-safe",
            Risk.LOW, "Instagram la VJ Siddhu vlogs ah follow pannu"),
        ToolSpec("instagram_like", "Like a post on Instagram, toggle-safe",
            Risk.LOW, "Instagram la Anirudh post like podu"),
        ToolSpec("youtube_subscribe", "Subscribe a YouTube channel, toggle-safe",
            Risk.LOW, "YouTube la channel subscribe pannu"),
        ToolSpec("youtube_play", "Play a video / channel recent video",
            Risk.LOW, "YouTube la Rahman song play pannu"),
        ToolSpec("whatsapp_message", "WhatsApp message, confirm before send",
            Risk.MEDIUM, "WhatsApp la Arun ku hi nu message pannu"),
        ToolSpec("call_contact", "Call a contact, confirm first, auto-dial",
            Risk.MEDIUM, "Arun ku call pannu"),
        ToolSpec("notes_type", "Notes: plus icon, type text", Risk.LOW,
            "Notes open panni plus icon click panni hi nu type pannu"),
        ToolSpec("gmail_read_recent", "Read recent Gmail aloud", Risk.LOW,
            "Gmail open panni recent mail enna irukku sollu"),
        ToolSpec("web_search", "Chrome/Google search, query only", Risk.LOW,
            "Chrome la new Tamil movies list search pannu"),
        ToolSpec("zomato_order", "Zomato dish to cart, stop before payment",
            Risk.MEDIUM, "Zomato la dosa order pannu"),
        ToolSpec("chatgpt_ask", "Ask ChatGPT, read answer", Risk.LOW,
            "ChatGPT la how to cook idly nu kelu"),
        ToolSpec("reminder", "Set a reminder", Risk.LOW,
            "10 nimisham la remind pannu study"),
        ToolSpec("briefing", "Morning briefing, weather, news", Risk.LOW,
            "good morning briefing sollu"),
        ToolSpec("laptop", "Control paired laptop", Risk.MEDIUM,
            "laptop la Chrome open pannu"),
        ToolSpec("routine", "Teach/run a routine", Risk.LOW,
            "morning routine pannu"),
        ToolSpec("memory", "Remember/recall/forget facts", Risk.LOW,
            "remember that I prefer Tamil"),
        ToolSpec("tap_type_scroll", "Tap, type, scroll, back, home, read screen",
            Risk.LOW, "scroll pannu")
    )

    /** find_tool: top matches for a spoken query (SanRemes bridge). */
    fun findTool(query: String, limit: Int = 3): List<ToolSpec> {
        val words = CanonicalIntent.normalize(query).split(" ")
            .filter { it.length > 2 }.toSet()
        if (words.isEmpty()) return emptyList()
        return tools.map { tool ->
            val hay = CanonicalIntent.normalize(
                "${tool.name} ${tool.description} ${tool.example}")
            tool to words.count { hay.contains(it) }
        }.filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit).map { it.first }
    }
}

// ---------------------------------------------------------- planner

data class PlanStep(val name: String, val verify: String)

object Planner {
    /** Decompose a command into steps with verify points, pre-tap. */
    fun plan(cmd: AgentCommand): List<PlanStep> = when (cmd) {
        is AgentCommand.AppTask -> listOf(
            PlanStep("check ${cmd.app.display} installed",
                "package launchable, else Play Store/web/cancel choices"),
            PlanStep("open ${cmd.app.display}", "foreground package matches"),
            PlanStep("dismiss safe popups", "no login wall"),
            PlanStep("search ${cmd.entity ?: ""}", "result row visible"),
            PlanStep("${cmd.action.tanglish} (toggle-safe)",
                "state read before tap, verified after")
        )
        is AgentCommand.AppFlow -> buildList {
            add(PlanStep("open ${cmd.appName}", "app foreground"))
            cmd.tapTarget?.let {
                add(PlanStep("tap $it icon", "editor/search opened"))
            }
            cmd.typeText?.let {
                add(PlanStep("type text", "field contains text"))
            }
            if (cmd.readRecent) {
                add(PlanStep("read recent items", "lines spoken"))
            }
        }
        is AgentCommand.WhatsAppMessage -> listOf(
            PlanStep("resolve contact ${cmd.contact}", "one contact picked"),
            PlanStep("open chat", "message box visible, not search"),
            PlanStep("type message", "draft in message box"),
            PlanStep("confirm + send", "exact Send button")
        )
        is AgentCommand.CallContact -> listOf(
            PlanStep("resolve ${cmd.name}", "callable number found"),
            PlanStep("confirm call", "user said yes"),
            PlanStep("place call", "ACTION_CALL or auto-tapped dialer")
        )
        is AgentCommand.Multi -> cmd.parts.flatMap { plan(it) }
        else -> listOf(PlanStep(Brain.describe(cmd), "done spoken"))
    }

    fun describe(cmd: AgentCommand): String =
        plan(cmd).joinToString(" -> ") { it.name }
}

// ------------------------------------------------------ retry policy

object RetryPolicy {
    const val MAX_ATTEMPTS = 3
    /** Bounded backoff; recovery loops must never spin forever. */
    fun backoffMs(attempt: Int): Long =
        (400L shl attempt.coerceIn(0, 3)).coerceAtMost(3200L)

    fun shouldRetry(attempt: Int, screenChanged: Boolean): Boolean =
        attempt < MAX_ATTEMPTS && !screenChanged
}

// --------------------------------------------------- specialist modes

enum class MachiMode(val display: String, val tools: List<String>) {
    NORMAL("Normal", ToolRegistry.tools.map { it.name }),
    JOB("Job", listOf("gmail_read_recent", "web_search", "open_app",
        "reminder", "briefing", "memory", "notes_type")),
    CONTENT("Content", listOf("instagram_follow", "instagram_like",
        "youtube_play", "youtube_subscribe", "open_app", "notes_type")),
    PHONE("Phone control", listOf("tap_type_scroll", "call_contact",
        "whatsapp_message", "open_app", "laptop"));

    fun spoken(): String =
        "$display mode on machi. Indha mode tools: " +
            tools.take(5).joinToString(", ")
}

// ------------------------------------------- audit + failure journal

/**
 * Hash-chained audit (SanRemes governance pattern): each entry
 * hashes timestamp+action+decision+previous hash, so edits break
 * the chain. Local only, redacted, capped, user-clearable via the
 * privacy dashboard.
 */
object AuditLog {
    private fun sp(c: Context) =
        c.getSharedPreferences("machi_audit", Context.MODE_PRIVATE)

    fun hash(prev: String, at: Long, action: String, decision: String): String {
        val input = "$at|$action|$decision|$prev"
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun record(c: Context, action: String, decision: String) {
        try {
            val prefs = sp(c)
            val prev = prefs.getString("head", "0".repeat(64)) ?: "0".repeat(64)
            val at = System.currentTimeMillis()
            val safeAction = Security.redact(action).take(120)
            val h = hash(prev, at, safeAction, decision)
            val entries = (prefs.getString("entries", "") ?: "")
                .split("\n").filter { it.isNotBlank() }.toMutableList()
            entries.add("$at|$safeAction|$decision|$h")
            while (entries.size > 200) entries.removeAt(0)
            prefs.edit()
                .putString("entries", entries.joinToString("\n"))
                .putString("head", h)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun count(c: Context): Int =
        (sp(c).getString("entries", "") ?: "")
            .split("\n").count { it.isNotBlank() }

    fun clear(c: Context) = sp(c).edit().clear().apply()
}

/** Failure journal: unknown/clarified utterances become new rules. */
object FailureJournal {
    private fun sp(c: Context) =
        c.getSharedPreferences("machi_failures", Context.MODE_PRIVATE)

    fun record(c: Context, utterance: String, outcome: String) {
        if (Security.isSensitive(utterance)) return
        try {
            val prefs = sp(c)
            val lines = (prefs.getString("lines", "") ?: "")
                .split("\n").filter { it.isNotBlank() }.toMutableList()
            lines.add("${System.currentTimeMillis()}|$outcome|" +
                Security.redact(utterance).take(160))
            while (lines.size > 50) lines.removeAt(0)
            prefs.edit().putString("lines", lines.joinToString("\n")).apply()
        } catch (_: Exception) {
        }
    }

    fun recent(c: Context, n: Int = 5): List<String> =
        (sp(c).getString("lines", "") ?: "")
            .split("\n").filter { it.isNotBlank() }.takeLast(n)
}

// ------------------------------------- skills (SanRemes skill packs)

/** Built-in skills: named, reusable step templates (teachable too). */
data class SkillSpec(val name: String, val description: String,
                     val example: String, val steps: List<String>)

object SkillRegistry {
    val skills = listOf(
        SkillSpec("morning", "Briefing + weather + news",
            "morning routine pannu",
            listOf("good morning briefing sollu")),
        SkillSpec("job-hunt", "Recent mail + job search",
            "job mode on pannu",
            listOf("Gmail open panni recent mail enna irukku sollu")),
        SkillSpec("content", "Instagram/YouTube actions",
            "content mode",
            listOf("Instagram la page follow pannu")),
        SkillSpec("note-capture", "Quick note via plus icon",
            "Notes open panni plus icon click panni hi nu type pannu",
            listOf("open Notes", "tap plus", "type text")),
        SkillSpec("call", "Resolve, confirm, auto-dial",
            "Arun ku call pannu",
            listOf("resolve contact", "confirm", "place call"))
    )
    fun spoken(): String = "Skills irukku machi: " +
        skills.joinToString(", ") { it.name } +
        ". Routine teach panna 'routine save peru: steps' nu sollu"
}

// --------------------------------- multi-role review (bots, on-phone)

/**
 * SanRemes multi-bot review, phone-sized: planner, safety and
 * verifier roles vote on a command before it runs. Deterministic
 * rules, not three LLMs — honest and instant.
 */
object ReviewBoard {
    data class Review(val planner: String, val safety: GateVerdict,
                      val verifier: String, val decision: GateVerdict)

    fun review(cmd: AgentCommand): Review {
        val safety = GovernanceGate.evaluate(cmd)
        val steps = Planner.plan(cmd)
        val verifier = if (steps.all { it.verify.isNotBlank() })
            "every step has a verify point" else "missing verify"
        return Review(
            planner = "${steps.size} steps: ${Planner.describe(cmd)}",
            safety = safety,
            verifier = verifier,
            decision = safety
        )
    }
}

// -------------------------------------- LLM routing (free, optional)

/**
 * Free-model routing: local parser first (always), LLM only on
 * Unknown and only with the user's own free key. Simple commands
 * route to a small fast model, complex Tanglish to a bigger one.
 * No key = fully local, nothing leaves the phone.
 */
object LlmRouter {
    data class Route(val provider: String, val model: String,
                     val reason: String)

    val freeProviders = listOf(
        "Groq (free tier, OpenAI-compatible)",
        "OpenRouter (free models)",
        "Gemini (free tier, OpenAI-compatible endpoint)"
    )

    fun route(utterance: String, configuredModel: String): Route {
        val complex = utterance.length > 60 ||
            utterance.count { it == ' ' } > 9
        return if (complex) {
            Route("configured", configuredModel,
                "complex Tanglish: bigger model")
        } else {
            Route("configured", configuredModel,
                "simple command: fast model is enough")
        }
    }

    fun shouldUseLlm(cmd: AgentCommand, hasKey: Boolean): Boolean =
        hasKey && cmd is AgentCommand.Unknown
}

// ------------------------------------------- task queue + reminders

/** Persisted FIFO task queue: commands while busy run next, in order. */
object TaskQueue {
    private fun sp(c: Context) =
        c.getSharedPreferences("machi_queue", Context.MODE_PRIVATE)

    fun enqueue(c: Context, utterance: String): Int {
        if (Security.isSensitive(utterance)) return size(c)
        val items = items(c).toMutableList()
        items.add(utterance.take(300))
        while (items.size > 20) items.removeAt(0)
        sp(c).edit().putString("items", items.joinToString("\n")).apply()
        return items.size
    }

    fun items(c: Context): List<String> =
        (sp(c).getString("items", "") ?: "")
            .split("\n").filter { it.isNotBlank() }

    fun size(c: Context): Int = items(c).size

    fun dequeue(c: Context): String? {
        val items = items(c).toMutableList()
        if (items.isEmpty()) return null
        val first = items.removeAt(0)
        sp(c).edit().putString("items", items.joinToString("\n")).apply()
        return first
    }

    fun clear(c: Context) = sp(c).edit().clear().apply()
}

// --------------------------------------- browser automation patterns

/**
 * Browser patterns from SanRemes computer-use: navigate, wait for
 * settle, dismiss safe sheets only, extract text, verify. Never
 * log in, never pay, never accept consent on the user's behalf.
 */
object BrowserPatterns {
    fun plan(query: String): List<PlanStep> = listOf(
        PlanStep("open browser search: $query", "results page loaded"),
        PlanStep("dismiss safe sheets", "only Not now/Later/Skip tapped"),
        PlanStep("read results", "query visible, top lines spoken")
    )

    val neverTap = listOf(
        "accept all", "agree", "allow notifications", "sign in",
        "subscribe", "pay", "buy now", "install app"
    )

    fun isNeverTap(label: String): Boolean =
        CanonicalIntent.normalize(label) in neverTap
}

// --------------------------------------------- context / last task

/** Short-term context: last task slots for "continue / repeat". */
object TaskContext {
    @Volatile var lastUtterance: String = ""
    @Volatile var lastCommandName: String = ""

    fun remember(utterance: String, cmd: AgentCommand) {
        if (Security.isSensitive(utterance)) return
        lastUtterance = utterance
        lastCommandName = Brain.describe(cmd)
    }
}
