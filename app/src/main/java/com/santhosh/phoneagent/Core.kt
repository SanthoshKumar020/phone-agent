package com.santhosh.phoneagent

import android.content.Context
import android.content.SharedPreferences

/** Simple in-app log shown on MainActivity and spoken status. */
object LogBus {
    private val lines = mutableListOf<String>()
    var listener: ((String) -> Unit)? = null

    @Synchronized
    fun log(msg: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg"
        lines.add(line)
        if (lines.size > 200) lines.removeAt(0)
        listener?.invoke(lines.joinToString("\n"))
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
