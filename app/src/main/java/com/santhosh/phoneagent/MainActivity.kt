package com.santhosh.phoneagent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var voice: VoiceManager
    private lateinit var engine: AgentEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voice = VoiceManager(this)
        engine = AgentEngine(this, voice) { question, onChoice ->
            // If overlay is running it shows buttons; here use a dialog.
            val overlay = OverlayService.instance
            if (overlay != null) {
                // Engine was created with this callback only for in-app use;
                // overlay service has its own engine for bubble commands.
            }
            android.app.AlertDialog.Builder(this)
                .setTitle("Confirm pannu machi")
                .setMessage(question)
                .setPositiveButton("✓ Aama") { _, _ -> onChoice(true) }
                .setNegativeButton("✕ Vendaam") { _, _ -> onChoice(false) }
                .setCancelable(false)
                .show()
        }
        buildUi()
        LogBus.listener = { text -> runOnUiThread { logView.text = text } }
        logView.text = LogBus.all()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        LogBus.listener = null
        voice.shutdown()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val acc = AgentAccessibilityService.instance != null
        val overlay = Settings.canDrawOverlays(this)
        statusView.text = buildString {
            appendLine("Phone Agent — voice control")
            appendLine()
            appendLine("${if (mic) "✓" else "✕"} 1. Mic permission")
            appendLine("${if (acc) "✓" else "✕"} 2. Accessibility (tap/type control)")
            appendLine("${if (overlay) "✓" else "✕"} 3. Floating bubble permission")
            appendLine()
            append("Ellame ✓ aana, bubble start panni 🎤 tap panni pesu.")
        }
    }

    private fun bigButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            setPadding(24, 28, 24, 28)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 18 }
            setOnClickListener { onClick() }
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 48)
            setBackgroundColor(Color.WHITE)
        }
        statusView = TextView(this).apply { textSize = 17f; setTextColor(Color.parseColor("#18171D")) }
        root.addView(statusView)

        root.addView(bigButton("1. Mic permission kodu") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        })
        root.addView(bigButton("2. Accessibility ON pannu") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this,
                "Installed apps → Phone Agent Control → ON pannu",
                Toast.LENGTH_LONG).show()
        })
        root.addView(bigButton("3. Floating bubble permission kodu") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"))
            )
        })
        root.addView(bigButton("🎤 Bubble start pannu") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "First bubble permission kodu machi", Toast.LENGTH_SHORT).show()
            } else {
                startService(Intent(this, OverlayService::class.java))
                Toast.makeText(this, "Bubble vandhiruchu. Tap panni pesu!", Toast.LENGTH_SHORT).show()
                moveTaskToBack(true)
            }
        })
        root.addView(bigButton("🎤 Ippo pesu (test command)") {
            voice.speak("Sollu machi")
            statusView.postDelayed({
                voice.listen(
                    onResult = { heard ->
                        Toast.makeText(this, "Heard: $heard", Toast.LENGTH_LONG).show()
                        engine.handleUtterance(heard)
                    },
                    onError = { msg -> voice.speak(msg) }
                )
            }, 900)
        })
        root.addView(bigButton("⏹ Stop") { engine.stop() })

        val help = TextView(this).apply {
            textSize = 15f
            setPadding(0, 36, 0, 0)
            setTextColor(Color.parseColor("#353241"))
            text = """
                Example commands:
                • "WhatsApp la Sopna ku hi message pannu"
                • "Zomato la dosa order pannu"
                • "ChatGPT la how to cook idly nu kelu"
                • "YouTube open pannu"
                • "Scroll pannu" / "Back po" / "Home po"
                • "Screen la enna irukku"

                Safety: message anupa / order panna munnadi confirm kekum.
                Payment, OTP, password eppovum neeye dhaan.
            """.trimIndent()
        }
        root.addView(help)

        // Optional free LLM key (fallback parser only).
        val keyLabel = TextView(this).apply {
            text = "\nOptional: free LLM API key (Groq etc.) — illana local parser dhaan work aagum"
            textSize = 14f
        }
        root.addView(keyLabel)
        val keyInput = EditText(this).apply {
            hint = "API key paste pannu (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.apiKey(this@MainActivity))
        }
        root.addView(keyInput)
        root.addView(bigButton("API key save pannu") {
            Prefs.setApiKey(this, keyInput.text.toString())
            Toast.makeText(this, "Saved machi", Toast.LENGTH_SHORT).show()
        })

        val logLabel = TextView(this).apply {
            text = "\nLog:"
            textSize = 14f
        }
        root.addView(logLabel)
        logView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#5F5F69"))
        }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }
}
