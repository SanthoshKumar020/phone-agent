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
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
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
    /** Our LogBus listener, so onDestroy clears only our own. */
    private var logListener: ((String) -> Unit)? = null
    /** Pause gate for the in-app confirm dialog (same rules as overlay). */
    private val confirmGate = ConfirmGate()
    private var confirmDialog: android.app.AlertDialog? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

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
            // Engine asks async; if the user already left/finished
            // this activity, showing a dialog BadToken-crashes.
            // Answer "no" instead — confirmation never defaults yes.
            // Blank question likewise: no empty dialog with ✓Aama.
            if (isFinishing || isDestroyed ||
                !ConfirmText.isAnswerable(question)) {
                onChoice(false); return@AgentEngine
            }
            // Supersede answers the old question "no" at once; the
            // generation ties this dialog to THIS question only.
            val gen = confirmGate.begin(onChoice)
            confirmDialog?.dismiss()
            try {
                val dialog = android.app.AlertDialog.Builder(this)
                    .setTitle("⚠ Confirm pannu machi — idhu dhaan nadakkum")
                    .setMessage(ConfirmText.sanitize(question))
                    .setPositiveButton("✓ Aama") { _, _ ->
                        confirmGate.answer(gen, true)
                    }
                    .setNegativeButton("✕ Vendaam") { _, _ ->
                        confirmGate.answer(gen, false)
                    }
                    .setCancelable(false)
                    .create()
                confirmDialog = dialog
                dialog.show()
                // Auto-dismiss as "no" within the engine's 30s
                // timeout: a dialog left up after the engine gave
                // up makes a late ✓Aama tap look accepted when
                // nothing was sent.
                mainHandler.postDelayed({
                    if (confirmDialog === dialog) {
                        dialog.dismiss(); confirmDialog = null
                    }
                    confirmGate.answer(gen, false)
                }, ConfirmGate.AUTO_DISMISS_MS)
            } catch (_: Exception) { confirmGate.answer(gen, false) }
        }
        // Barge-in stops the task, not just the TTS (round 3).
        voice.onBargeIn = { if (!isDestroyed) engine.stop() }
        buildUi()
        val listener: (String) -> Unit = { text -> runOnUiThread { logView.text = text } }
        logListener = listener
        LogBus.listener = listener
        logView.text = LogBus.all()
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            refreshStatus()
            mainHandler.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        mainHandler.removeCallbacks(statusTicker)
        mainHandler.postDelayed(statusTicker, 1000)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(statusTicker)
        super.onPause()
    }

    override fun onDestroy() {
        // Pending confirmation resolves "no" now (rotation/leaving
        // must not leave a live ✓Aama or hang the engine waiter),
        // and the dialog window must not leak.
        confirmGate.dismiss()
        confirmDialog?.dismiss(); confirmDialog = null
        mainHandler.removeCallbacksAndMessages(null)
        // Rotation: old onDestroy can run after the new activity
        // installed its listener — clear only if it is still ours.
        if (LogBus.listener === logListener) LogBus.listener = null
        logListener = null
        if (::engine.isInitialized) try { engine.stop() } catch (_: Exception) {}
        if (::voice.isInitialized) try { voice.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun refreshStatus() {
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val acc = AgentAccessibilityService.instance != null
        val overlay = Settings.canDrawOverlays(this)
        statusView.text = buildString {
            appendLine("MACHI AI — Hey Machi")
            appendLine()
            appendLine("${if (mic) "✓" else "✕"} 1. Mic permission")
            appendLine("${if (acc) "✓" else "✕"} 2. Accessibility (tap/type control)")
            appendLine("State: ${MachiStatus.state}  Last: ${MachiStatus.lastCommand}")
            appendLine(WakeWordManager.statusLine(this@MainActivity))
            appendLine("Mic: ${MachiMic.fsm.state} (${MachiMic.fsm.owner})")
            appendLine(VoiceStatus.line)
            if (VoiceStatus.lastHeard.isNotBlank()) {
                appendLine("Last heard: ${VoiceStatus.lastHeard}")
            }
            appendLine()
            append("Health: "+HealthCheck.items(this@MainActivity).count{it.ok}+"/"+HealthCheck.items(this@MainActivity).size+" ok. Start MACHI, apram Hey Machi sollu.")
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
            setBackgroundColor(Color.parseColor("#070B18"))
        }
        statusView = TextView(this).apply { textSize = 17f; setTextColor(Color.parseColor("#E6F6FF")) }
        root.addView(statusView)

        root.addView(bigButton("1. Mic permission kodu") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.CALL_PHONE,Manifest.permission.READ_CONTACTS), 1)
        })
        root.addView(bigButton("2. Accessibility ON pannu") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this,
                "Installed apps → Phone Agent Control → ON pannu",
                Toast.LENGTH_LONG).show()
        })
        root.addView(bigButton("3. Battery optimise OFF (settings)") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"))
            )
        })
        root.addView(bigButton("▶ Start MACHI (Hey Machi)") {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO,android.Manifest.permission.POST_NOTIFICATIONS,android.Manifest.permission.CALL_PHONE,android.Manifest.permission.READ_CONTACTS),2)
            // Permission grant is async: starting the mic-type FGS
            // before RECORD_AUDIO is granted throws on Android 14+.
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this,"Mic permission kodu machi, apram marupadiyum Start tap pannu",Toast.LENGTH_LONG).show()
                return@bigButton
            }
            try {
                startForegroundService(Intent(this,MachiService::class.java))
                VoiceStatus.idle("start aagudhu…")
                Toast.makeText(this,"🎤 MACHI listening start. Hey Machi sollu!",Toast.LENGTH_LONG).show()
                statusView.postDelayed({ refreshStatus() }, 1200)
            } catch (e: Exception) {
                Toast.makeText(this,"MACHI start aagala: ${e.message}",Toast.LENGTH_LONG).show()
            }
        })
        root.addView(bigButton("🎤 Ippo pesu (test command)") {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO), 1
                )
                Toast.makeText(this,
                    "Mic permission kodu machi, apram marupadiyum Ippo pesu tap pannu",
                    Toast.LENGTH_LONG).show()
                return@bigButton
            }
            // Listen directly: speaking first held the mic floor and
            // the recognizer heard our own TTS / timed out.
            MachiStatus.transition(MachiState.LISTENING)
            VoiceStatus.listening("LISTEN", VoiceStatus.locale)
            refreshStatus()
            Toast.makeText(this, "🎤 Pesu machi…", Toast.LENGTH_SHORT).show()
            voice.listen(
                onResult = { heard ->
                    runOnUiThread {
                        Toast.makeText(this, "Heard: $heard",
                            Toast.LENGTH_LONG).show()
                        refreshStatus()
                    }
                    engine.handleUtterance(heard)
                },
                onError = { msg ->
                    runOnUiThread {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        refreshStatus()
                    }
                    LogBus.log("Ippo pesu error: $msg")
                }
            )
        })
        root.addView(bigButton("⏹ Stop MACHI") { engine.stop(); stopService(Intent(this,MachiService::class.java)) })

        // Type-and-tap testing: same intent pipeline as voice.
        val typeLabel = TextView(this).apply {
            text = "\n⌨️ Type panni test pannu (voice illama)"
            textSize = 16f
            setTextColor(Color.parseColor("#9ADFFF"))
        }
        root.addView(typeLabel)
        val commandInput = EditText(this).apply {
            hint = "Command type pannu: YouTube open pannu"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#7A8AA6"))
            textSize = 16f
            setPadding(24, 28, 24, 28)
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        root.addView(commandInput)
        fun runTyped(cmd: String) {
            val c = cmd.trim()
            if (c.isEmpty()) {
                Toast.makeText(this, "Command type pannu machi", Toast.LENGTH_SHORT).show()
                return
            }
            Toast.makeText(this, "▶ $c", Toast.LENGTH_SHORT).show()
            // A typed stop is a cancel, not a new command: stop,
            // clear annotation + pause surface (pending = "no"),
            // and do not re-dispatch it into the pipeline. A mere
            // "vendam" inside a message ("vendam nu message pannu")
            // is content, not a stop — isStopPhrase decides.
            if (CommandParser.isStopPhrase(c)) {
                engine.stop()
                OverlayService.clearAnnotation()
                OverlayService.dismissConfirm()
                confirmGate.dismiss()
                confirmDialog?.dismiss(); confirmDialog = null
                refreshStatus()
                return
            }
            engine.handleUtterance(c)
            refreshStatus()
        }
        commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                runTyped(commandInput.text.toString()); commandInput.text.clear(); true
            } else false
        }
        root.addView(bigButton("▶ Command anupu") {
            runTyped(commandInput.text.toString()); commandInput.text.clear()
        })
        val chips = listOf(
            "▶ YouTube" to "YouTube open pannu",
            "⬇ Scroll" to "Scroll pannu",
            "⏹ Stop" to "machi stop",
            "☀️ Briefing" to "good morning briefing sollu",
            "🔋 Battery" to "Battery evlo irukku",
            "🔦 Torch" to "Torch on pannu",
            "◀ Back" to "Back po",
            "🏠 Home" to "Home po",
            "📰 News" to "News sollu",
            "🌦 Weather" to "Weather epdi irukku",
            "👀 Screen" to "Screen la enna irukku",
            "💬 WhatsApp" to "WhatsApp open pannu"
        )
        var chipRow: LinearLayout? = null
        chips.forEachIndexed { i, (label, cmd) ->
            if (i % 3 == 0) {
                chipRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 14 }
                }
                root.addView(chipRow)
            }
            chipRow!!.addView(Button(this).apply {
                text = label
                textSize = 13f
                setPadding(8, 18, 8, 18)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = 10 }
                setOnClickListener { runTyped(cmd) }
            })
        }


        // Phase 6-9: laptop pairing, briefing, memory, notifications
        val laptopLabel=TextView(this).apply{text="\n💻 Laptop pairing (same WiFi, Windows agent run pannu)";setTextColor(Color.parseColor("#9ADFFF"))}
        root.addView(laptopLabel)
        val ipInput=EditText(this).apply{hint="Laptop IP (eg 192.168.1.10)";setText(DeviceLink.laptopIp(this@MainActivity));setTextColor(Color.WHITE)}
        root.addView(ipInput)
        val codeInput=EditText(this).apply{hint="Pairing code (agent screen la irukkum)";setTextColor(Color.WHITE)}
        root.addView(codeInput)
        root.addView(bigButton("Laptop pair pannu"){Thread{val r=DeviceLink.pair(this,ipInput.text.toString(),codeInput.text.toString())
            runOnUiThread{Toast.makeText(this,r,Toast.LENGTH_LONG).show();voice.speak(r);refreshStatus()}}.start()})
        root.addView(bigButton("Phone server start (laptop→phone)"){
            Toast.makeText(this,DeviceLink.startPhoneServer(this,engine)+" Token: "+DeviceLink.phoneToken(this),Toast.LENGTH_LONG).show()})
        root.addView(bigButton("🩺 Health check (ColorOS)") {
            val msg = HealthCheck.summary(this) + "\n" + HealthCheck.lastExitReason(this)
            logView.text = msg; voice.speak(HealthCheck.summary(this))
            android.app.AlertDialog.Builder(this).setTitle("MACHI Health")
                .setMessage(HealthCheck.items(this).joinToString("\n") {
                    (if (it.ok) "✓ " else "✕ ") + it.label + if (it.ok) "" else "\n   " + it.fix })
                .setPositiveButton("Battery settings") { _, _ -> HealthCheck.openBatterySettings(this) }
                .setNegativeButton("App settings") { _, _ -> HealthCheck.openAppSettings(this) }
                .setNeutralButton("OK", null).show()
        })
        root.addView(bigButton("🔒 Privacy dashboard") {
            val events = PrivacyLog.events(this)
            android.app.AlertDialog.Builder(this).setTitle("Privacy — veliya ponadhu")
                .setMessage(if (events.isEmpty()) "Onnum veliya pogala machi. Local commands phone laye."
                    else events.takeLast(20).joinToString("\n"))
                .setPositiveButton("OK", null)
                .setNegativeButton("Log clear pannu") { _, _ ->
                    // Pause before delete: name exactly what goes.
                    val n = PrivacyLog.events(this).size
                    android.app.AlertDialog.Builder(this)
                        .setTitle("⚠ Privacy log delete pannava?")
                        .setMessage("$n log entries ellame delete aagum machi. " +
                            "Thirumba varadhu. Nejama delete pannava?")
                        .setPositiveButton("Delete pannu") { _, _ ->
                            PrivacyLog.clear(this)
                            Toast.makeText(this, "Privacy log delete aachu",
                                Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("✕ Vendaam", null)
                        .show()
                }
                .show()
        })
        val qrInput = EditText(this).apply { hint = "QR payload paste pannu: machi://pair?ip=..&code=.."; setTextColor(Color.WHITE) }
        root.addView(qrInput)
        root.addView(bigButton("QR payload la pair pannu") {
            Thread { val r = DeviceLink.pairFromQr(this, qrInput.text.toString())
                runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show(); voice.speak(r); refreshStatus() } }.start()
        })
        root.addView(bigButton("☀️ Morning briefing sollu"){Thread{val b=Briefing.briefing(this);runOnUiThread{voice.speak(b);logView.text=b}}.start()})
        root.addView(bigButton("🔔 Notification access kodu"){
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))})
        root.addView(bigButton("🧠 Memory paaru / delete"){
            val facts=MemoryManager.facts(this);val rems=MemoryManager.reminders(this)
            android.app.AlertDialog.Builder(this).setTitle("MACHI Memory")
             .setMessage("Facts:\n"+(if(facts.isEmpty())"illa" else facts.joinToString("\n"))+
               "\n\nReminders:\n"+(if(rems.isEmpty())"illa" else rems.joinToString("\n"){it.text}))
             .setPositiveButton("OK",null)
             .setNegativeButton("Ellame delete"){_,_->
               // Pause before permanent delete: second surface
               // naming exactly what will be lost. One tap on a
               // list dialog must never wipe all memory.
               android.app.AlertDialog.Builder(this)
                .setTitle("⚠ Ellame delete pannava machi?")
                .setMessage("${facts.size} facts + ${rems.size} reminders " +
                    "ellame permanent-a delete aagum. Thirumba varadhu. " +
                    "Nejama delete pannava?")
                .setPositiveButton("Delete pannu"){_,_->
                    MemoryManager.clearAll(this)
                    Toast.makeText(this,"Memory delete aachu",Toast.LENGTH_SHORT).show()}
                .setNegativeButton("✕ Vendaam",null)
                .show()}
             .show()})

        val help = TextView(this).apply {
            textSize = 15f
            setPadding(0, 36, 0, 0)
            setTextColor(Color.parseColor("#9ADFFF"))
            text = """
                Example commands:
                • "WhatsApp la Sopna ku hi message pannu"
                • "Zomato la dosa order pannu"
                • "ChatGPT la how to cook idly nu kelu"
                • "YouTube open pannu"
                • "Scroll pannu" / "Back po" / "Home po"
                • "Screen la enna irukku"
                • "Hey Machi, good morning briefing sollu"
                • "Remind me in 10 minutes to study Python"
                • "Laptop la Chrome open pannu"
                • "Weather epdi irukku" / "News sollu"
                • "Remember that I prefer Tamil"
                • "Battery evlo irukku" / "Torch on pannu"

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
