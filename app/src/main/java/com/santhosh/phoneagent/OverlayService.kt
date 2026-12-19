package com.santhosh.phoneagent

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
 * Floating overlay over other apps (Skydive-style annotation layer):
 *  - Mic bubble: tap = listen, tap while busy / long-press = STOP.
 *  - Status pill: what the agent is doing right now, with a visible
 *    ■ Stop button (interrupt without voice). Fed explicitly via
 *    [status] and, between explicit updates, by polling MachiStatus
 *    so wake-word runs are annotated too.
 *  - Annotation layer: full-screen, non-touchable canvas drawing a
 *    target highlight box (+ label) and/or numbered Set-of-Marks
 *    badges at accessibility bounds. Auto-expires; never blocks taps.
 *  - Yes/No confirmation panel when the engine asks.
 *
 * The annotation/status views are hidden before a screenshot is
 * taken ([hideForCapture]) so they never pollute a vision frame.
 * Everything is a no-op (logged once) when overlay permission is
 * missing or this service is not running — callers never crash.
 *
 * Honest limit: this is on-device annotation, not a remote live
 * screen stream. Streaming the screen elsewhere would need
 * MediaProjection consent + a transport; that is not built here.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var bubble: TextView? = null
    private var confirmPanel: LinearLayout? = null
    private var statusPill: LinearLayout? = null
    private var statusText: TextView? = null
    private var annotationView: AnnotationView? = null
    private lateinit var voice: VoiceManager
    private lateinit var engine: AgentEngine

    private val main = Handler(Looper.getMainLooper())
    /** Pause gate: single-answer, supersede/dismiss/destroy = "no". */
    private val confirmGate = ConfirmGate()
    /** Annotation lifetime: clamped duration, expiry, generation. */
    private val annotationGate = AnnotationGate()
    /** hideForCapture callback owed to the vision caller. */
    private var pendingCapture: (() -> Unit)? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    @Volatile private var destroyed = false
    @Volatile private var explicitStatusUntilMs = 0L
    @Volatile private var pollOwnsPill = false
    @Volatile private var hiddenForCapture = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        voice = VoiceManager(this)
        engine = AgentEngine(this, voice) { question, onChoice ->
            showConfirm(question, onChoice)
        }
        // Barge-in stops the task, not just the TTS (round 3).
        voice.onBargeIn = { if (!destroyed) engine.stop() }
        if (Settings.canDrawOverlays(this)) {
            showBubble()
            main.postDelayed(statusPoll, POLL_MS)
        } else LogBus.log("Overlay permission missing")
    }

    override fun onDestroy() {
        destroyed = true
        // A pending confirmation resolves "no" NOW, not at the
        // engine's 30s timeout with its buttons already gone; a
        // pending capture callback is owed, not dropped with the
        // handler queue (vision caller would hang).
        confirmGate.dismiss()
        annotationGate.clear()
        pendingCapture?.let { pendingCapture = null; try { it() } catch (_: Exception) {} }
        main.removeCallbacksAndMessages(null)
        removeView(bubble); bubble = null
        removeView(confirmPanel); confirmPanel = null
        removeView(statusPill); statusPill = null; statusText = null
        removeView(annotationView); annotationView = null
        // lateinit-safe: onCreate may have failed before voice init.
        // Stop the task too, not just voice (same bug as MachiService).
        if (::engine.isInitialized) try { engine.stop() } catch (_: Exception) {}
        if (::voice.isInitialized) try { voice.shutdown() } catch (_: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation: annotation bounds are screen coordinates from the
        // old orientation — drawing them now circles the wrong
        // thing. Clear; the next action re-annotates fresh. Bubble
        // is clamped back on-screen. Confirm panel stays (its
        // question is still valid; buttons remain reachable).
        clearAnnotation()
        val params = bubbleParams
        val view = bubble
        if (params != null && view != null) {
            val dm = resources.displayMetrics
            params.x = params.x.coerceIn(0, (dm.widthPixels - dp(64)).coerceAtLeast(0))
            params.y = params.y.coerceIn(0, (dm.heightPixels - dp(64)).coerceAtLeast(0))
            try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
        }
    }

    private fun removeView(v: View?) {
        if (v != null && ::wm.isInitialized) try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, gravity: Int, extraFlags: Int = 0): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or extraFlags,
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }
    }

    // ------------------------------------------------------------- bubble

    private fun showBubble() {
        val size = dp(64)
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
        bubbleParams = params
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
                        // Interrupt wins: long-press always stops, and a
                        // plain tap while the agent is working stops it
                        // too — starting a second listen mid-run helps
                        // nobody.
                        if (held > 700 || engine.busy) interrupt()
                        else listenOnce()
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

    /** Visible interrupt: stop engine, clear annotation, say so. */
    fun interrupt() {
        engine.stop()
        setBubble("🎤")
        clearAnnotation()
        // Cancel must also kill the pause surface: a live ✓Aama
        // panel lingering after Stop invites confirming a cancelled
        // send/delete. Dismiss answers "no".
        dismissConfirm()
        showStatus("■ Niruthiten machi", autoHideMs = 2500)
    }

    /**
     * Remove the confirm panel, answering any pending question
     * "no". Engine should also call this (companion facade) when a
     * confirmation resolves by voice/timeout, so the panel never
     * outlives its question.
     */
    fun dismissConfirm() {
        main.post {
            removeView(confirmPanel); confirmPanel = null
            confirmGate.dismiss()
        }
    }

    fun listenOnce() {
        if (destroyed) return
        setBubble("👂")
        showStatus("👂 Sollu machi…", autoHideMs = 15000)
        voice.speak("Sollu machi")
        // Small delay so TTS does not get picked up by the mic.
        // main handler, not bubble?.postDelayed: with no bubble
        // (overlay permission missing) the listen silently never ran.
        main.postDelayed({
            if (destroyed) return@postDelayed
            voice.listen(
                onResult = { heard ->
                    setBubble("⚙️")
                    showStatus("⚙️ \"$heard\"", autoHideMs = 20000)
                    engine.handleUtterance(heard)
                    bubble?.postDelayed({ setBubble("🎤") }, 3000)
                },
                onError = { msg ->
                    setBubble("🎤")
                    clearStatus()
                    voice.speak(msg)
                }
            )
        }, 900)
    }

    // --------------------------------------------------------- status pill

    private fun ensureStatusPill(): Boolean {
        if (statusPill != null) return true
        if (!Settings.canDrawOverlays(this)) return false
        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxWidth = (resources.displayMetrics.widthPixels * 0.62).toInt()
            setPadding(dp(14), dp(8), dp(8), dp(8))
        }
        val stop = Button(this).apply {
            text = "■ Stop"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#D94848"))
            }
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { interrupt() }
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#E618171D"))
                setStroke(2, Color.parseColor("#592EFF"))
            }
            addView(label)
            addView(stop)
        }
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { y = dp(36) }
        return try {
            wm.addView(pill, params)
            statusPill = pill
            statusText = label
            true
        } catch (e: Exception) {
            LogBus.log("Status pill failed: ${e.message}")
            false
        }
    }

    private val hideStatusRunnable = Runnable {
        if (System.currentTimeMillis() >= explicitStatusUntilMs) {
            statusPill?.visibility = View.GONE
            pollOwnsPill = false
        }
    }

    /** Show what the agent is doing; auto-hides after [autoHideMs]. */
    fun showStatus(text: String, autoHideMs: Long = 12000) {
        main.post {
            // Posted before destroy, executed after: adding a window
            // from a dead service leaks / BadToken-crashes.
            if (destroyed || !ensureStatusPill()) return@post
            explicitStatusUntilMs = System.currentTimeMillis() + autoHideMs
            pollOwnsPill = false
            statusText?.text = text
            if (!hiddenForCapture) statusPill?.visibility = View.VISIBLE
            main.removeCallbacks(hideStatusRunnable)
            main.postDelayed(hideStatusRunnable, autoHideMs)
        }
    }

    fun clearStatus() {
        main.post {
            explicitStatusUntilMs = 0L
            pollOwnsPill = false
            main.removeCallbacks(hideStatusRunnable)
            statusPill?.visibility = View.GONE
        }
    }

    /**
     * Live annotation between explicit updates: mirror the FSM state
     * + last command (wake-word runs never call showStatus). Cheap
     * 700 ms poll, only touches the view when the text changes.
     */
    private val statusPoll = object : Runnable {
        override fun run() {
            try {
                val now = System.currentTimeMillis()
                if (now >= explicitStatusUntilMs) {
                    val state = MachiStatus.state
                    val busyState = state == MachiState.EXECUTING ||
                        state == MachiState.THINKING ||
                        state == MachiState.LISTENING ||
                        state == MachiState.WAITING_FOR_CONFIRMATION ||
                        state == MachiState.WAKE_WORD_DETECTED
                    if (busyState) {
                        val cmd = MachiStatus.lastCommand.take(48)
                        val text = when (state) {
                            MachiState.LISTENING -> "👂 Kekuren machi…"
                            MachiState.WAITING_FOR_CONFIRMATION -> "❓ Confirm pannu machi"
                            else -> if (cmd.isEmpty()) "⚙️ Velai nadakkudhu…"
                            else "⚙️ \"$cmd\""
                        }
                        if (ensureStatusPill() && statusText?.text != text) {
                            statusText?.text = text
                        }
                        if (!hiddenForCapture) statusPill?.visibility = View.VISIBLE
                        pollOwnsPill = true
                    } else if (pollOwnsPill) {
                        statusPill?.visibility = View.GONE
                        pollOwnsPill = false
                    }
                }
            } catch (_: Exception) {
            }
            main.postDelayed(this, POLL_MS)
        }
    }

    // ------------------------------------------------------ annotation

    /** One drawn box: numbered SoM badge, or a labelled highlight. */
    data class AnnotationBox(val bounds: Rect, val label: String, val number: Int?)

    private class AnnotationView(ctx: Context) : View(ctx) {
        var boxes: List<AnnotationBox> = emptyList()
            set(value) {
                field = value
                invalidate()
            }

        private val density = resources.displayMetrics.density
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isFakeBoldText = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            for (box in boxes) {
                val r = RectF(box.bounds)
                if (r.width() <= 0 || r.height() <= 0) continue
                val isMark = box.number != null
                boxPaint.color = if (isMark) Color.parseColor("#592EFF")
                else Color.parseColor("#FFB300")
                boxPaint.strokeWidth = (if (isMark) 2f else 3.5f) * density
                canvas.drawRoundRect(r, 10f * density, 10f * density, boxPaint)
                if (isMark) {
                    // Number badge at the box's top-left corner.
                    textPaint.textSize = 13f * density
                    val text = box.number.toString()
                    val tw = textPaint.measureText(text)
                    val badgeW = tw + 12f * density
                    val badgeH = 20f * density
                    val bx = r.left.coerceAtLeast(0f)
                    val by = (r.top - badgeH).coerceAtLeast(0f)
                    fillPaint.color = Color.parseColor("#592EFF")
                    canvas.drawRoundRect(
                        RectF(bx, by, bx + badgeW, by + badgeH),
                        6f * density, 6f * density, fillPaint
                    )
                    canvas.drawText(text, bx + 6f * density, by + 15f * density, textPaint)
                } else if (box.label.isNotEmpty()) {
                    // Label chip above the box (below if no room).
                    textPaint.textSize = 13f * density
                    val text = box.label.take(40)
                    val tw = textPaint.measureText(text)
                    val chipW = tw + 16f * density
                    val chipH = 24f * density
                    val cx = r.left.coerceIn(0f, (width - chipW).coerceAtLeast(0f))
                    val cy = if (r.top > chipH + 4f * density) r.top - chipH - 4f * density
                    else r.bottom + 4f * density
                    fillPaint.color = Color.parseColor("#E618171D")
                    canvas.drawRoundRect(
                        RectF(cx, cy, cx + chipW, cy + chipH),
                        8f * density, 8f * density, fillPaint
                    )
                    canvas.drawText(text, cx + 8f * density, cy + 17f * density, textPaint)
                }
            }
        }
    }

    private fun ensureAnnotationView(): Boolean {
        if (annotationView != null) return true
        if (!Settings.canDrawOverlays(this)) return false
        val view = AnnotationView(this)
        val params = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            Gravity.TOP or Gravity.START,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        ).apply { x = 0; y = 0 }
        return try {
            wm.addView(view, params)
            annotationView = view
            true
        } catch (e: Exception) {
            LogBus.log("Annotation layer failed: ${e.message}")
            false
        }
    }

    private fun showBoxes(boxes: List<AnnotationBox>, durationMs: Long) {
        main.post {
            if (destroyed || !ensureAnnotationView()) return@post
            // Clamped lifetime: a caller asking for 60s must not
            // leave a stale target box over a changed screen.
            val gen = annotationGate.show(durationMs, System.currentTimeMillis())
                ?: return@post
            annotationView?.boxes = boxes
            if (!hiddenForCapture) annotationView?.visibility = View.VISIBLE
            main.postDelayed({
                // Generation-guarded: this expiry must not wipe a
                // newer annotation shown in the meantime.
                if (annotationGate.clearIfCurrent(gen)) {
                    annotationView?.boxes = emptyList()
                    annotationView?.visibility = View.GONE
                }
            }, AnnotationGate.clampDuration(durationMs))
        }
    }

    /** Highlight one target (screen-coord bounds) with a label chip. */
    fun highlight(bounds: Rect, label: String, durationMs: Long = 2500) {
        showBoxes(listOf(AnnotationBox(Rect(bounds), label, null)), durationMs)
    }

    /** Numbered Set-of-Marks badges over clickable nodes. */
    fun showMarks(marks: List<VisionFallback.Mark>, durationMs: Long = 6000) {
        showBoxes(
            marks.map { AnnotationBox(Rect(it.bounds), it.displayText, it.index) },
            durationMs
        )
    }

    fun clearAnnotation() {
        main.post {
            annotationGate.clear()
            annotationView?.boxes = emptyList()
            annotationView?.visibility = View.GONE
        }
    }

    // -------------------------------------------------- screenshot hygiene

    /**
     * Hide status + annotation, wait one compositor beat, then call
     * back — so a vision screenshot shows the app, not our overlay.
     * Pair with [restoreAfterCapture]. Bubble stays (it is the user's
     * interrupt handle) but is small and in a corner.
     */
    fun hideForCapture(onHidden: () -> Unit) {
        main.post {
            if (destroyed) { onHidden(); return@post }
            hiddenForCapture = true
            annotationView?.visibility = View.GONE
            statusPill?.visibility = View.GONE
            // Superseded capture is owed its callback now (views are
            // already hidden), never dropped; onDestroy flushes the
            // latest one. Exactly one invocation per call.
            pendingCapture?.let { try { it() } catch (_: Exception) {} }
            pendingCapture = onHidden
            main.postDelayed({
                if (pendingCapture === onHidden) {
                    pendingCapture = null
                    onHidden()
                }
            }, 120)
        }
    }

    fun restoreAfterCapture() {
        main.post {
            hiddenForCapture = false
            // Never resurrect boxes whose expiry passed while hidden.
            if (annotationView?.boxes?.isNotEmpty() == true &&
                annotationGate.isLive(System.currentTimeMillis())) {
                annotationView?.visibility = View.VISIBLE
            } else if (!annotationGate.isLive(System.currentTimeMillis())) {
                annotationView?.boxes = emptyList()
                annotationView?.visibility = View.GONE
            }
            if (System.currentTimeMillis() < explicitStatusUntilMs || pollOwnsPill) {
                statusPill?.visibility = View.VISIBLE
            }
        }
    }

    // ------------------------------------------------------------ confirm

    private fun showConfirm(question: String, onChoice: (Boolean) -> Unit) {
        // Window/view work is main-thread only, whatever thread the
        // engine asked from. Destroyed service answers "no" — a
        // confirmation must never default to yes.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { showConfirm(question, onChoice) }
            return
        }
        if (destroyed) { onChoice(false); return }
        // Blank/control-only question: never render an empty panel
        // with a ✓Aama button — fail safe "no" without showing it.
        if (!ConfirmText.isAnswerable(question)) {
            LogBus.log("Confirm question blank/unanswerable — answering no")
            onChoice(false); return
        }
        // Superseding answers the previous question "no" at once
        // (its waiter must not hang to the engine timeout), and the
        // generation ties this panel's buttons/auto-dismiss to THIS
        // question only — a stale surface cannot confirm a newer
        // send/delete.
        val gen = confirmGate.begin(onChoice)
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
        // Fixed header the question content cannot imitate, then
        // the sanitized/capped question naming the exact action +
        // target (full text is spoken; cap keeps buttons on-panel).
        panel.addView(TextView(this).apply {
            text = "⚠ Confirm pannu machi — idhu dhaan nadakkum:"
            setTextColor(Color.parseColor("#FFB300"))
            textSize = 14f
            setPadding(0, 0, 0, 12)
        })
        panel.addView(TextView(this).apply {
            text = ConfirmText.sanitize(question)
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 10
            ellipsize = android.text.TextUtils.TruncateAt.END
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
                if (confirmPanel === panel) {
                    removeView(panel); confirmPanel = null
                }
                confirmGate.answer(gen, value)
            }
        }
        row.addView(choiceButton("✓ Aama", "#2E9260", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = 16 }
        })
        row.addView(choiceButton("✕ Vendaam", "#D94848", false).apply {
            layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
        })
        panel.addView(row)
        val width = (resources.displayMetrics.widthPixels * 0.88).toInt()
        val params = overlayParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { y = 180 }
        confirmPanel = panel
        try { wm.addView(panel, params) } catch (e: Exception) {
            LogBus.log("Confirm panel failed: ${e.message}")
            confirmPanel = null
            confirmGate.answer(gen, false)
            return
        }
        // Auto-dismiss as "no" within the engine's 30s timeout, via
        // the main handler (a detached view's postDelayed may never
        // run) and generation-guarded (never dismisses a newer
        // question's panel). First answer wins; never auto-yes.
        main.postDelayed({
            if (confirmPanel === panel) {
                removeView(panel); confirmPanel = null
            }
            confirmGate.answer(gen, false)
        }, ConfirmGate.AUTO_DISMISS_MS)
    }

    companion object {
        @Volatile var instance: OverlayService? = null
        private const val POLL_MS = 700L

        // Static facade for vision/engine code: safe no-ops when the
        // overlay service is not running or permission is missing.
        fun status(text: String, autoHideMs: Long = 12000) {
            instance?.showStatus(text, autoHideMs)
        }

        fun clearStatus() = instance?.clearStatus()

        fun highlight(bounds: Rect, label: String, durationMs: Long = 2500) {
            instance?.highlight(bounds, label, durationMs)
        }

        fun showMarks(marks: List<VisionFallback.Mark>, durationMs: Long = 6000) {
            instance?.showMarks(marks, durationMs)
        }

        fun clearAnnotation() = instance?.clearAnnotation()

        /** Kill the pause surface (pending question answers "no"). */
        fun dismissConfirm() = instance?.dismissConfirm()

        fun hideForCapture(onHidden: () -> Unit) {
            val svc = instance
            if (svc == null) onHidden() else svc.hideForCapture(onHidden)
        }

        fun restoreAfterCapture() = instance?.restoreAfterCapture()
    }
}
