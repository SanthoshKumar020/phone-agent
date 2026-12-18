package com.santhosh.phoneagent

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Floating mic bubble over other apps.
 * Tap = listen for a command. Long-press = stop.
 * Also shows Yes/No confirmation buttons when the agent asks.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: TextView? = null
    private var confirmPanel: LinearLayout? = null
    private lateinit var voice: VoiceManager
    private lateinit var engine: AgentEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        voice = VoiceManager(this)
        engine = AgentEngine(this, voice) { question, onChoice ->
            showConfirm(question, onChoice)
        }
        if (Settings.canDrawOverlays(this)) showBubble()
        else LogBus.log("Overlay permission missing")
    }

    override fun onDestroy() {
        removeView(bubble); bubble = null
        removeView(confirmPanel); confirmPanel = null
        voice.shutdown()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun overlayParams(w: Int, h: Int, gravity: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }
    }

    private fun showBubble() {
        val size = (64 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = "🎤"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#592EFF"))
                setStroke(3, Color.WHITE)
            }
        }
        val params = overlayParams(size, size, Gravity.TOP or Gravity.END).apply {
            x = 24; y = 300
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var downTime = 0L; var moved = false
        tv.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    downTime = System.currentTimeMillis(); moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (downX - ev.rawX).toInt() // END gravity: invert X
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    try { wm.updateViewLayout(tv, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val held = System.currentTimeMillis() - downTime
                        if (held > 700) {
                            engine.stop()
                            setBubble("🎤")
                        } else {
                            listenOnce()
                        }
                    }
                    true
                }
                else -> false
            }
        }
        bubble = tv
        try { wm.addView(tv, params) } catch (e: Exception) {
            LogBus.log("Bubble add failed: ${e.message}")
        }
    }

    private fun setBubble(text: String) {
        bubble?.post { bubble?.text = text }
    }

    fun listenOnce() {
        setBubble("👂")
        voice.speak("Sollu machi")
        // Small delay so TTS does not get picked up by the mic.
        bubble?.postDelayed({
            voice.listen(
                onResult = { heard ->
                    setBubble("⚙️")
                    engine.handleUtterance(heard)
                    bubble?.postDelayed({ setBubble("🎤") }, 3000)
                },
                onError = { msg ->
                    setBubble("🎤")
                    voice.speak(msg)
                }
            )
        }, 900)
    }

    private fun showConfirm(question: String, onChoice: (Boolean) -> Unit) {
        removeView(confirmPanel)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 28)
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(Color.parseColor("#18171D"))
                setStroke(2, Color.parseColor("#592EFF"))
            }
        }
        panel.addView(TextView(this).apply {
            text = question
            setTextColor(Color.WHITE)
            textSize = 16f
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        }
        fun choiceButton(label: String, color: String, value: Boolean) = Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 28f; setColor(Color.parseColor(color))
            }
            setOnClickListener {
                removeView(confirmPanel); confirmPanel = null
                onChoice(value)
            }
        }
        row.addView(choiceButton("✓ Aama", "#2E9260", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = 16 }
        })
        row.addView(choiceButton("✕ Vendaam", "#D94848", false).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        panel.addView(row)
        val width = (resources.displayMetrics.widthPixels * 0.88).toInt()
        val params = overlayParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { y = 180 }
        confirmPanel = panel
        try { wm.addView(panel, params) } catch (e: Exception) {
            LogBus.log("Confirm panel failed: ${e.message}")
            onChoice(false)
        }
        // Auto-dismiss after 30s (engine also times out as "no").
        panel.postDelayed({
            if (confirmPanel === panel) { removeView(panel); confirmPanel = null }
        }, 31000)
    }

    companion object {
        @Volatile var instance: OverlayService? = null
    }
}
