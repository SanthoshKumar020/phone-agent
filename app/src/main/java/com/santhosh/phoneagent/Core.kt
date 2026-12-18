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
