package com.santhosh.phoneagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * OPTIONAL free-LLM fallback. Only used when the user pastes their own
 * free API key (Groq / Gemini OpenAI-compatible / OpenRouter free, etc.)
 * in the app. No key = fully local parser, nothing leaves the phone.
 */
object LlmParser {

    fun parse(ctx: Context, utterance: String): AgentCommand? {
        val key = Prefs.apiKey(ctx)
        if (key.isEmpty()) return null
        val route = LlmRouter.route(utterance, Prefs.llmModel(ctx))
        LogBus.log("LLM route: ${route.model} (${route.reason})")
        return try {
            val prompt = """
                Convert this Tanglish/English phone voice command to JSON only, no explanation.
                Allowed shapes:
                {"type":"open_app","app":"YouTube"}
                {"type":"whatsapp","contact":"Sopna","message":"hi"}
                {"type":"zomato","dish":"dosa"}
                {"type":"chatgpt","question":"how to cook idly"}
                {"type":"app_task","app":"instagram","entity":"VJ Siddhu vlogs","action":"follow"}
                {"type":"app_task","app":"youtube","entity":"channel name","action":"subscribe"}
                {"type":"app_flow","app":"Notes","tap":"plus","text":"hi machi"}
                {"type":"app_flow","app":"Gmail","read_recent":true}
                {"type":"tap","text":"Search"}
                {"type":"type","text":"hello"}
                {"type":"scroll_down"} {"type":"scroll_up"} {"type":"back"} {"type":"home"}
                {"type":"read_screen"} {"type":"unknown"}
                Command: "$utterance"
            """.trimIndent()

            val body = JSONObject().apply {
                put("model", Prefs.llmModel(ctx))
                put("temperature", 0)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user"); put("content", prompt)
                    })
                })
            }

            val conn = URL(Prefs.llmUrl(ctx)).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                LogBus.log("LLM HTTP $code: ${text.take(200)}")
                return null
            }
            val content = JSONObject(text)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val jsonText = content.substringAfter('{').let { "{$it" }
                .substringBeforeLast('}') + "}"
            val j = JSONObject(jsonText)
            when (j.optString("type")) {
                "open_app" -> AgentCommand.OpenApp(j.optString("app"))
                "whatsapp" -> AgentCommand.WhatsAppMessage(
                    j.optString("contact"), j.optString("message", "hi"))
                "zomato" -> AgentCommand.ZomatoOrder(j.optString("dish", "dosa"))
                "chatgpt" -> AgentCommand.ChatGptAsk(j.optString("question"))
                "tap" -> AgentCommand.TapText(j.optString("text"))
                "type" -> AgentCommand.TypeText(j.optString("text"))
                "scroll_down" -> AgentCommand.ScrollDown
                "scroll_up" -> AgentCommand.ScrollUp
                "back" -> AgentCommand.Back
                "home" -> AgentCommand.Home
                "read_screen" -> AgentCommand.ReadScreen
                "laptop" -> AgentCommand.LaptopCommand(j.optString("command"))
                "reminder" -> AgentCommand.Reminder(j.optString("text"),j.optLong("minutes",60))
                "search" -> AgentCommand.WebSearch(j.optString("query"))
                "briefing" -> AgentCommand.Briefing
                "app_task" -> {
                    val app = AppLauncher.canonicalApp(j.optString("app"))
                    val action = try {
                        CanonicalAction.valueOf(
                            j.optString("action").uppercase())
                    } catch (_: Exception) { null }
                    if (app != null && action != null) {
                        AgentCommand.AppTask(
                            app, j.optString("entity").ifBlank { null },
                            action)
                    } else null
                }
                "app_flow" -> AgentCommand.AppFlow(
                    j.optString("app"),
                    tapTarget = j.optString("tap").ifBlank { null },
                    typeText = j.optString("text").ifBlank { null },
                    readRecent = j.optBoolean("read_recent", false))
                else -> null
            }
        } catch (e: Exception) {
            LogBus.log("LLM parse failed: ${e.message}")
            null
        }
    }
}
