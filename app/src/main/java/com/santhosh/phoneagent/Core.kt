package com.santhosh.phoneagent

import android.content.Context
import android.content.SharedPreferences

/** Simple in-app log shown on MainActivity and spoken status. */
object LogBus {
    private val lines = mutableListOf<String>()
    var listener: ((String) -> Unit)? = null

    fun log(msg: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg"
        val snapshot: String
        synchronized(this) {
            lines.add(line)
            if (lines.size > 200) lines.removeAt(0)
            snapshot = lines.joinToString("\n")
        }
        // Listener runs OUTSIDE the lock and exception-isolated: a
        // slow/throwing UI listener must never block or crash the
        // thread that was only trying to log (engine worker,
        // recognizer callback). Regression: tests/Round2CrashTest.kt.
        try { listener?.invoke(snapshot) } catch (_: Throwable) {}
    }

    @Synchronized
    fun all(): String = lines.joinToString("\n")
}

object Prefs {
    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("phone_agent", Context.MODE_PRIVATE)

    fun apiKey(ctx: Context): String = sp(ctx).getString("llm_api_key", "") ?: ""
    fun setApiKey(ctx: Context, v: String) = sp(ctx).edit().putString("llm_api_key", v.trim()).apply()

    /** OpenAI-compatible chat completions endpoint. Default Groq (free tier). */
    fun llmUrl(ctx: Context): String =
        sp(ctx).getString("llm_url", "https://api.groq.com/openai/v1/chat/completions")
            ?: "https://api.groq.com/openai/v1/chat/completions"
    fun setLlmUrl(ctx: Context, v: String) = sp(ctx).edit().putString("llm_url", v.trim()).apply()

    fun llmModel(ctx: Context): String =
        sp(ctx).getString("llm_model", "llama-3.3-70b-versatile") ?: "llama-3.3-70b-versatile"
    fun setLlmModel(ctx: Context, v: String) = sp(ctx).edit().putString("llm_model", v.trim()).apply()
}

/** Explicit assistant FSM: single owner decides mic/floor. Turn IDs drop stale callbacks. */
enum class MachiState{OFFLINE,INITIALIZING,STANDBY,WAKE_VERIFY,WAKE_WORD_DETECTED,LISTENING,ENDPOINTING,THINKING,EXECUTING,WAITING_FOR_CONFIRMATION,SPEAKING,PAUSED_CALL,ERROR}
object MachiStatus{
 @Volatile var state=MachiState.OFFLINE; @Volatile var lastCommand=""
 @Volatile var turnId=0L; private val allowed=mapOf(
  MachiState.OFFLINE to setOf(MachiState.INITIALIZING,MachiState.STANDBY),
  MachiState.INITIALIZING to setOf(MachiState.STANDBY,MachiState.ERROR,MachiState.OFFLINE),
  MachiState.STANDBY to setOf(MachiState.WAKE_VERIFY,MachiState.WAKE_WORD_DETECTED,MachiState.LISTENING,MachiState.EXECUTING,MachiState.OFFLINE,MachiState.PAUSED_CALL),
  MachiState.WAKE_VERIFY to setOf(MachiState.WAKE_WORD_DETECTED,MachiState.STANDBY,MachiState.ERROR),
  MachiState.WAKE_WORD_DETECTED to setOf(MachiState.LISTENING,MachiState.THINKING,MachiState.EXECUTING,MachiState.SPEAKING,MachiState.STANDBY),
  MachiState.LISTENING to setOf(MachiState.ENDPOINTING,MachiState.THINKING,MachiState.EXECUTING,MachiState.STANDBY,MachiState.ERROR),
  MachiState.ENDPOINTING to setOf(MachiState.THINKING,MachiState.EXECUTING,MachiState.STANDBY),
  MachiState.THINKING to setOf(MachiState.EXECUTING,MachiState.SPEAKING,MachiState.WAITING_FOR_CONFIRMATION,MachiState.ERROR,MachiState.STANDBY),
  MachiState.EXECUTING to setOf(MachiState.SPEAKING,MachiState.WAITING_FOR_CONFIRMATION,MachiState.LISTENING,MachiState.STANDBY,MachiState.ERROR),
  MachiState.WAITING_FOR_CONFIRMATION to setOf(MachiState.EXECUTING,MachiState.LISTENING,MachiState.SPEAKING,MachiState.STANDBY,MachiState.ERROR),
  MachiState.SPEAKING to setOf(MachiState.LISTENING,MachiState.STANDBY,MachiState.EXECUTING,MachiState.ERROR),
  MachiState.PAUSED_CALL to setOf(MachiState.STANDBY,MachiState.OFFLINE),
  MachiState.ERROR to setOf(MachiState.STANDBY,MachiState.OFFLINE,MachiState.INITIALIZING))
 @Synchronized fun transition(next:MachiState):Boolean{
   if(state==next)return true
   if(allowed[state]?.contains(next)!=true){LogBus.log("FSM blocked $state -> $next");return false}
   state=next;LogBus.log("State: $next");return true}
 @Synchronized fun newTurn():Long{turnId++;return turnId}
 fun isCurrent(id:Long)=id==turnId
}
/**
 * Pause-before-send/delete gate for one confirmation surface
 * (overlay panel or in-app dialog). Pure logic, JVM-testable:
 * tests/Round3OverlayTest.kt.
 *
 * Invariants: exactly one answer per question (first wins);
 * beginning a new question answers the superseded one "no"
 * immediately instead of orphaning its waiter; dismiss (cancel /
 * auto-dismiss timeout / destroy) always answers "no", never yes;
 * a stale surface from an older generation cannot answer the
 * current question; a throwing callback is isolated.
 */
class ConfirmGate {
    private var pending: ((Boolean) -> Unit)? = null
    private var generation = 0L

    /** Start a question; returns its generation. Superseded = "no". */
    fun begin(onChoice: (Boolean) -> Unit): Long {
        val superseded: ((Boolean) -> Unit)?
        val gen: Long
        synchronized(this) {
            superseded = pending
            pending = onChoice
            generation++
            gen = generation
        }
        // Outside the lock, isolated: a dead-activity/engine callback
        // must not break the new question.
        try { superseded?.invoke(false) } catch (_: Throwable) {}
        return gen
    }

    /** Answer only if [gen] is still the live question. */
    fun answer(gen: Long, value: Boolean): Boolean {
        val cb: (Boolean) -> Unit
        synchronized(this) {
            if (gen != generation) return false
            cb = pending ?: return false
            pending = null
        }
        try { cb(value) } catch (_: Throwable) {}
        return true
    }

    /** Cancel/timeout/destroy: current question resolves "no". */
    fun dismiss(): Boolean {
        val gen = synchronized(this) { generation }
        return answer(gen, false)
    }

    @Synchronized fun isPending(): Boolean = pending != null

    companion object {
        /** Surface auto-dismiss; engine confirm times out "no" at 30s,
         *  so the buttons must not outlive it and look accepted. */
        const val AUTO_DISMISS_MS = 30_000L
    }
}

/**
 * Confirm-question display text. The question embeds user/screen-
 * derived content (message body, contact name) — untrusted for
 * display purposes: control/bidi characters could visually spoof
 * what is being confirmed, and unbounded length can push the
 * ✓/✕ buttons off the panel. Full text is spoken by the engine;
 * the surface shows this sanitized, capped version under a fixed
 * header the content cannot imitate.
 */
object ConfirmText {
    const val MAX_CHARS = 700

    fun sanitize(question: String): String {
        val cleaned = buildString {
            for (ch in question) {
                when {
                    ch == '\r' -> append('\n')
                    ch == '\n' -> append('\n')
                    // ISO controls + bidi overrides/isolates + BOM:
                    // display spoofing, never legitimate in a question.
                    ch.isISOControl() -> Unit
                    ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
                        ch == '\uFEFF' -> Unit
                    else -> append(ch)
                }
            }
        }.replace(Regex("\n{3,}"), "\n\n").trim()
        return if (cleaned.length <= MAX_CHARS) cleaned
        else cleaned.take(MAX_CHARS) +
            "\n… (meedhi full-a voice la solliyachu machi, screen layum paaru)"
    }

    /** Blank/control-only questions must never show a ✓Aama button. */
    fun isAnswerable(question: String): Boolean = sanitize(question).isNotBlank()
}

/**
 * Annotation (target box / Set-of-Marks) lifetime. Pure logic,
 * JVM-testable: durations are clamped so a stale box cannot sit
 * over a changed screen indefinitely; expiry is checkable so
 * restore-after-capture cannot resurrect dead boxes; generation
 * guards a delayed clear runnable from wiping a newer annotation.
 */
class AnnotationGate {
    private var generation = 0L
    private var expiresAtMs = 0L

    /** Begin showing; null when [durationMs] is non-positive. */
    @Synchronized
    fun show(durationMs: Long, nowMs: Long): Long? {
        val clamped = clampDuration(durationMs)
        if (clamped == 0L) return null
        generation++
        expiresAtMs = nowMs + clamped
        return generation
    }

    @Synchronized
    fun clear() {
        generation++
        expiresAtMs = 0L
    }

    /** Delayed expiry runnable: clear only its own generation. */
    @Synchronized
    fun clearIfCurrent(gen: Long): Boolean {
        if (gen != generation) return false
        expiresAtMs = 0L
        return true
    }

    @Synchronized
    fun isLive(nowMs: Long): Boolean = expiresAtMs > nowMs

    companion object {
        const val MIN_MS = 300L
        const val MAX_MS = 8_000L
        fun clampDuration(durationMs: Long): Long =
            if (durationMs <= 0) 0L else durationMs.coerceIn(MIN_MS, MAX_MS)
    }
}

/** Live voice status for UI: what mic is doing, last heard/error. */
object VoiceStatus {
    @Volatile var line: String = "Voice: innum start pannala"
    @Volatile var lastHeard: String = ""
    @Volatile var lastError: String = ""
    @Volatile var locale: String = "ta-IN"
    fun listening(owner: String, locale: String) {
        this.locale = locale
        line = "🎤 Listening ($owner, $locale) — pesu machi"
    }
    fun heard(text: String) {
        lastHeard = text; lastError = ""
        line = "Heard: $text"
    }
    fun error(msg: String) {
        lastError = msg
        line = "Voice error: $msg"
    }
    fun idle(note: String) { line = "Voice: $note" }
}

/** Privacy dashboard log: what left device, when, where. Local only, user-clearable. */
object PrivacyLog{
 private fun sp(c:Context)=c.getSharedPreferences("machi_privacy",Context.MODE_PRIVATE)
 fun record(c:Context,what:String,dest:String){try{
   val a=org.json.JSONArray(sp(c).getString("events","[]"))
   a.put(org.json.JSONObject().put("at",System.currentTimeMillis()).put("what",what.take(120)).put("dest",dest.take(80)))
   while(a.length()>100)a.remove(0);sp(c).edit().putString("events",a.toString()).apply()}catch(_:Exception){}}
 fun events(c:Context):List<String>{return try{val a=org.json.JSONArray(sp(c).getString("events","[]"))
   (0 until a.length()).map{val o=a.optJSONObject(it);val t=java.text.SimpleDateFormat("d MMM h:mm a",java.util.Locale.ENGLISH).format(java.util.Date(o?.optLong("at")?:0))
   "$t — ${o?.optString("what").orEmpty()} → ${o?.optString("dest").orEmpty()}"}}catch(_:Exception){emptyList()}}
 fun clear(c:Context)=sp(c).edit().clear().apply()
 fun summary(c:Context):String{val e=events(c);return if(e.isEmpty())
   "Privacy machi: innum edhuvum veliya pogala. Local commands phone laye dhaan."
   else "Privacy log machi, last ${minOf(e.size,5)}: "+e.takeLast(5).joinToString(". ")}
}
