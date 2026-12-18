package com.santhosh.phoneagent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Display

/**
 * Vision fallback for tap misses, in escalating order:
 *  1. Macro cache — (package, screenHash, label) -> bounds learned
 *     from a previous success on this exact screen. No search.
 *  2. Fuzzy Set-of-Marks — numbered clickable/editable nodes (labels
 *     hoisted from contained text) matched by label score.
 *  3. Screenshot + SoM — API 30+ AccessibilityService.takeScreenshot,
 *     annotated with numbered boxes, for an LLM/VLM pick via
 *     [requestVisionPick] / [requestVisionPickText]. No model is
 *     wired in and nothing leaves the device from here; the caller
 *     supplies the picker (user's own free key).
 *
 * Refusals (never guessed around):
 *  - FLAG_SECURE windows: takeScreenshot fails with
 *    ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> [CaptureResult.SecureWindow].
 *    An all-black frame (some OEMs) is treated the same way.
 *  - A password field on screen: no screenshot is taken at all.
 *  - Android < 11: no screenshot API -> tree-only fallback.
 * Every located target is highlighted on the overlay before/while
 * it is tapped, and the status pill says what is happening.
 */
object VisionFallback {

    data class Mark(
        val index: Int,
        val label: String,
        val desc: String,
        val resourceId: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean = false
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
        val displayText: String
            get() = label.ifEmpty { desc }
                .ifEmpty { resourceId.substringAfterLast('/') }
    }

    /** Why a screenshot did or did not happen. */
    sealed class CaptureResult {
        data class Success(val bitmap: Bitmap) : CaptureResult()
        /** FLAG_SECURE window (banking, DRM, incognito…). Refused. */
        object SecureWindow : CaptureResult()
        /** Frame came back (near-)all black: secure or blank. Refused. */
        object SecureOrBlank : CaptureResult()
        /** Password field visible: screenshot not even attempted. */
        object RefusedSensitive : CaptureResult()
        /** Android < 11 (API 30): takeScreenshot does not exist. */
        object UnsupportedApi : CaptureResult()
        /** Android rate-limits screenshots; retry shortly. */
        object TooFrequent : CaptureResult()
        data class Failed(val errorCode: Int) : CaptureResult()
    }

    @Volatile var lastCaptureResult: String = "none"
        private set
    @Volatile private var lastCaptureAtMs = 0L

    // ------------------------------------------------------------ marks

    /**
     * Numbered marks for an LLM/VLM pick: clickable/editable nodes
     * first-class, with labels hoisted from text contained inside
     * them (the common icon+label button shape), plus labelled
     * nodes that are not inside any clickable. Reading order, capped.
     */
    fun marks(svc: AgentAccessibilityService, cap: Int = 60): List<Mark> {
        val snaps = svc.snapshot().filter {
            !it.password && it.bounds.width() > 0 && it.bounds.height() > 0
        }
        val interactive = snaps.filter { it.clickable || it.editable }
        val labelled = snaps.filter {
            !it.clickable && !it.editable &&
                (it.label.isNotEmpty() || it.desc.isNotEmpty())
        }
        fun contains(outer: Rect, inner: Rect): Boolean =
            outer.contains(inner.centerX(), inner.centerY())

        val consumed = HashSet<AgentAccessibilityService.NodeSnapshot>()
        val raw = ArrayList<Mark>()
        for (node in interactive) {
            var label = node.label
            var desc = node.desc
            if (label.isEmpty() && desc.isEmpty()) {
                // Hoist the smallest contained label into this button.
                val inner = labelled
                    .filter { contains(node.bounds, it.bounds) }
                    .minByOrNull { it.bounds.width() * it.bounds.height() }
                if (inner != null) {
                    label = inner.label
                    desc = inner.desc
                    consumed.add(inner)
                }
            }
            raw.add(
                Mark(0, label, desc, node.resourceId, Rect(node.bounds),
                    node.clickable, node.editable)
            )
        }
        for (node in labelled) {
            if (node in consumed) continue
            // Label inside some clickable that already has its own
            // text: numbering both would double-count one target.
            if (interactive.any { contains(it.bounds, node.bounds) }) continue
            raw.add(
                Mark(0, node.label, node.desc, node.resourceId,
                    Rect(node.bounds), clickable = false)
            )
        }
        return raw
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .take(cap)
            .mapIndexed { i, m -> m.copy(index = i + 1) }
    }

    /** SoM list as text, ready to send to a vision model with the screenshot. */
    fun somPrompt(
        marks: List<Mark>,
        query: String,
        screenW: Int = 0,
        screenH: Int = 0
    ): String = buildString {
        append("The screenshot has numbered boxes (Set-of-Marks). Elements:\n")
        for (m in marks) {
            append("[${m.index}] \"${m.displayText.ifEmpty { "(unlabelled)" }}\"")
            if (m.desc.isNotEmpty() && m.desc != m.label) append(" desc=\"${m.desc}\"")
            if (m.resourceId.isNotEmpty()) {
                append(" id=${m.resourceId.substringAfterLast('/')}")
            }
            append(" at (${m.centerX},${m.centerY})")
            if (screenW > 0 && screenH > 0) {
                append(" norm(${m.centerX * 1000 / screenW},${m.centerY * 1000 / screenH})")
            }
            if (m.clickable) append(" clickable")
            if (m.editable) append(" editable")
            append('\n')
        }
        append(
            "Which number should be tapped for \"$query\"? " +
                "Answer as JSON {\"mark\": <number>}, or {\"mark\": 0} if none."
        )
    }

    /**
     * Draw the numbered boxes onto a copy of the screenshot so the
     * numbers in [somPrompt] actually exist in the image a VLM sees.
     * Caller owns the returned bitmap (and the original).
     */
    fun annotateScreenshot(bitmap: Bitmap, marks: List<Mark>): Bitmap {
        val annotated = try {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        } catch (_: Exception) {
            null
        } ?: return bitmap
        val canvas = Canvas(annotated)
        val scale = (bitmap.width / 1080f).coerceAtLeast(0.6f)
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#592EFF")
            strokeWidth = 4f * scale
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#592EFF")
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            isFakeBoldText = true
            textSize = 40f * scale
        }
        for (m in marks) {
            val r = RectF(m.bounds)
            if (r.width() <= 0 || r.height() <= 0) continue
            canvas.drawRoundRect(r, 12f * scale, 12f * scale, boxPaint)
            val text = m.index.toString()
            val badgeW = textPaint.measureText(text) + 20f * scale
            val badgeH = 52f * scale
            val bx = r.left.coerceAtLeast(0f)
            val by = (r.top - badgeH).coerceAtLeast(0f)
            canvas.drawRoundRect(
                RectF(bx, by, bx + badgeW, by + badgeH),
                10f * scale, 10f * scale, fillPaint
            )
            canvas.drawText(text, bx + 10f * scale, by + 40f * scale, textPaint)
        }
        return annotated
    }

    // ------------------------------------------------------- macro cache

    /** Identity of the current screen for the macro cache. */
    fun screenHash(svc: AgentAccessibilityService): String =
        MacroCache.screenHash(
            svc.snapshot()
                .filter { !it.password }
                .flatMap { listOf(it.label, it.desc, it.resourceId) }
        )

    private fun learnMacro(svc: AgentAccessibilityService, query: String, mark: Mark) {
        try {
            MacroCache.init(svc)
            val pkg = svc.currentPackage()
            val hash = screenHash(svc)
            val bounds = MacroCache.Bounds(
                mark.bounds.left, mark.bounds.top, mark.bounds.right, mark.bounds.bottom
            )
            // Learn under both the asked phrase and the element's own
            // label, so either phrasing hits next time.
            MacroCache.learn(pkg, hash, query, bounds)
            if (mark.displayText.isNotEmpty()) {
                MacroCache.learn(pkg, hash, mark.displayText, bounds)
            }
        } catch (e: Exception) {
            LogBus.log("Macro learn failed: ${e.message}")
        }
    }

    /**
     * Direct tap from the macro cache. Validated against the live
     * snapshot (a node must still cover the cached centre and look
     * like the same element); a stale entry is evicted, not tapped.
     */
    fun tryMacroTap(svc: AgentAccessibilityService, query: String): Boolean {
        return try {
            MacroCache.init(svc)
            val pkg = svc.currentPackage()
            val hash = screenHash(svc)
            val entry = MacroCache.lookup(pkg, hash, query) ?: return false
            val dm = svc.resources.displayMetrics
            if (!entry.bounds.isSane(dm.widthPixels, dm.heightPixels)) {
                MacroCache.evict(pkg, hash, query)
                return false
            }
            val cx = entry.bounds.centerX
            val cy = entry.bounds.centerY
            val stillThere = svc.snapshot().any { snap ->
                !snap.password && snap.bounds.contains(cx, cy) &&
                    ((snap.clickable || snap.editable) ||
                        ContactResolver.score(
                            entry.label,
                            snap.label.ifEmpty { snap.desc }
                        ) >= 0.6)
            }
            if (!stillThere) {
                LogBus.log("Macro stale for '$query' on $pkg, evicting")
                MacroCache.evict(pkg, hash, query)
                return false
            }
            val rect = Rect(entry.bounds.left, entry.bounds.top,
                entry.bounds.right, entry.bounds.bottom)
            OverlayService.highlight(rect, "⚡ $query")
            OverlayService.status("⚡ \"$query\" (macro, hit ${entry.hits})", 4000)
            val ok = svc.tapAt(cx.toFloat(), cy.toFloat())
            LogBus.log("Macro tap '$query' on $pkg at ($cx,$cy) -> $ok")
            if (!ok) MacroCache.evict(pkg, hash, query)
            ok
        } catch (e: Exception) {
            LogBus.log("Macro tap failed: ${e.message}")
            false
        }
    }

    // -------------------------------------------------------- screenshot

    /**
     * Screenshot with a typed result. Hides our overlay annotation
     * first, refuses secure/sensitive screens (see class doc), and
     * rate-limits itself to 1/s (Android enforces its own interval
     * too). Callback runs on the main thread; caller owns and must
     * recycle a Success bitmap.
     */
    fun captureDetailed(
        svc: AgentAccessibilityService,
        onResult: (CaptureResult, List<Mark>) -> Unit
    ) {
        val currentMarks = marks(svc)
        fun deliver(result: CaptureResult) {
            lastCaptureResult = result.javaClass.simpleName
            OverlayService.restoreAfterCapture()
            onResult(result, currentMarks)
        }
        if (svc.snapshot().any { it.password }) {
            LogBus.log("Screenshot refused: password field on screen")
            deliver(CaptureResult.RefusedSensitive)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            LogBus.log("Screenshot needs Android 11+ (API 30)")
            deliver(CaptureResult.UnsupportedApi)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastCaptureAtMs < 1000) {
            deliver(CaptureResult.TooFrequent)
            return
        }
        lastCaptureAtMs = now
        OverlayService.hideForCapture {
            try {
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    svc.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(
                            result: AccessibilityService.ScreenshotResult
                        ) {
                            var bitmap: Bitmap? = null
                            try {
                                val wrapped = Bitmap.wrapHardwareBuffer(
                                    result.hardwareBuffer, result.colorSpace
                                )
                                bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                    ?: wrapped
                            } catch (e: Exception) {
                                LogBus.log("Screenshot decode failed: ${e.message}")
                            } finally {
                                try {
                                    result.hardwareBuffer.close()
                                } catch (_: Exception) {
                                }
                            }
                            when {
                                bitmap == null ->
                                    deliver(CaptureResult.Failed(-1))
                                isNearAllBlack(bitmap) -> {
                                    LogBus.log(
                                        "Screenshot refused: all-black frame " +
                                            "(FLAG_SECURE or blank screen)"
                                    )
                                    try { bitmap.recycle() } catch (_: Exception) {}
                                    deliver(CaptureResult.SecureOrBlank)
                                }
                                else -> deliver(CaptureResult.Success(bitmap))
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val mapped = when (errorCode) {
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                                    CaptureResult.SecureWindow
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                                    CaptureResult.TooFrequent
                                else -> CaptureResult.Failed(errorCode)
                            }
                            LogBus.log(
                                "Screenshot failed, error $errorCode -> " +
                                    mapped.javaClass.simpleName
                            )
                            deliver(mapped)
                        }
                    }
                )
            } catch (e: Exception) {
                LogBus.log("Screenshot failed: ${e.message}")
                deliver(CaptureResult.Failed(-1))
            }
        }
    }

    /** Sampled all-black check; dark mode is not pure black everywhere. */
    private fun isNearAllBlack(bitmap: Bitmap): Boolean {
        return try {
            val stepX = (bitmap.width / 32).coerceAtLeast(1)
            val stepY = (bitmap.height / 32).coerceAtLeast(1)
            var sampled = 0
            var black = 0
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    val p = bitmap.getPixel(x, y)
                    sampled++
                    if (Color.red(p) < 8 && Color.green(p) < 8 && Color.blue(p) < 8) {
                        black++
                    }
                    x += stepX
                }
                y += stepY
            }
            sampled > 0 && black.toDouble() / sampled > 0.99
        } catch (_: Exception) {
            false // hardware bitmap etc.: don't block on a failed check
        }
    }

    /** Legacy capture: bitmap or null, marks captured alongside. */
    fun capture(
        svc: AgentAccessibilityService,
        onResult: (Bitmap?, List<Mark>) -> Unit
    ) {
        captureDetailed(svc) { result, currentMarks ->
            onResult((result as? CaptureResult.Success)?.bitmap, currentMarks)
        }
    }

    // ------------------------------------------------------------- tapping

    fun tapMark(svc: AgentAccessibilityService, marks: List<Mark>, index: Int): Boolean {
        val mark = marks.firstOrNull { it.index == index } ?: run {
            LogBus.log("Vision mark $index not in SoM list (${marks.size} marks)")
            return false
        }
        LogBus.log(
            "Vision tap [${mark.index}] '${mark.displayText}' " +
                "at (${mark.centerX},${mark.centerY})"
        )
        OverlayService.highlight(mark.bounds, "[${mark.index}] ${mark.displayText}")
        OverlayService.status("👆 \"${mark.displayText}\"", 4000)
        val ok = svc.tapAt(mark.centerX.toFloat(), mark.centerY.toFloat())
        if (ok && mark.displayText.isNotEmpty()) {
            learnMacro(svc, mark.displayText, mark)
        }
        return ok
    }

    /**
     * Hook for a vision model: captures + annotates the screenshot,
     * hands bitmap + SoM prompt to [pick], executes its mark index.
     * No network call here — wiring a model (user's own free key) is
     * the caller's job. Bitmaps are recycled after [pick] returns.
     * On a refused screenshot [pick] is not called and onDone(false).
     */
    fun requestVisionPick(
        svc: AgentAccessibilityService,
        query: String,
        pick: (Bitmap?, String, List<Mark>) -> Int?,
        onDone: (Boolean) -> Unit
    ) {
        OverlayService.status("📸 Screen paakuren: \"$query\"", 15000)
        captureDetailed(svc) { result, currentMarks ->
            if (result !is CaptureResult.Success) {
                OverlayService.status(refusalText(result), 5000)
                LogBus.log("Vision pick '$query': ${result.javaClass.simpleName}")
                onDone(false)
                return@captureDetailed
            }
            val bitmap = result.bitmap
            val annotated = annotateScreenshot(bitmap, currentMarks)
            var tapped = false
            try {
                val index = pick(
                    annotated,
                    somPrompt(currentMarks, query, bitmap.width, bitmap.height),
                    currentMarks
                )
                if (index != null && index > 0) {
                    tapped = tapMark(svc, currentMarks, index)
                    if (tapped) {
                        currentMarks.firstOrNull { it.index == index }
                            ?.let { learnMacro(svc, query, it) }
                    }
                } else {
                    LogBus.log("Vision pick for '$query': none")
                    OverlayService.showMarks(currentMarks)
                }
            } catch (e: Exception) {
                LogBus.log("Vision pick failed: ${e.message}")
            } finally {
                try { if (annotated !== bitmap) annotated.recycle() } catch (_: Exception) {}
                try { bitmap.recycle() } catch (_: Exception) {}
            }
            onDone(tapped)
        }
    }

    /** Same as [requestVisionPick] for models that answer in text/JSON. */
    fun requestVisionPickText(
        svc: AgentAccessibilityService,
        query: String,
        pick: (Bitmap?, String, List<Mark>) -> String?,
        onDone: (Boolean) -> Unit
    ) {
        requestVisionPick(
            svc, query,
            pick = { bitmap, prompt, currentMarks ->
                VisionPickParser.parse(pick(bitmap, prompt, currentMarks), currentMarks.size)
            },
            onDone = onDone
        )
    }

    private fun refusalText(result: CaptureResult): String = when (result) {
        is CaptureResult.SecureWindow, is CaptureResult.SecureOrBlank ->
            "🔒 Secure screen machi, screenshot edukka mudiyadhu"
        is CaptureResult.RefusedSensitive ->
            "🔒 Password screen machi, screenshot edukka maaten"
        is CaptureResult.UnsupportedApi ->
            "📵 Indha Android la screenshot illa machi"
        is CaptureResult.TooFrequent ->
            "⏳ Konjam wait pannu machi"
        else -> "⚠️ Screen paakka mudiyala machi"
    }

    /**
     * Called by the engine when a normal tap misses. Macro cache,
     * then a near-certain fuzzy SoM match (>= 0.88, clear margin);
     * otherwise shows the numbered marks on screen, captures for
     * diagnosis / a future vision model, and returns false so the
     * engine can tell the user honestly. It never guesses a tap.
     */
    fun onTapMiss(svc: AgentAccessibilityService, query: String): Boolean {
        OverlayService.status("🔍 \"$query\" theduren…", 8000)
        if (tryMacroTap(svc, query)) return true

        val currentMarks = marks(svc)
        val scored = currentMarks
            .map { it to ContactResolver.score(query, it.displayText) }
            .sortedByDescending { it.second }
        val best = scored.firstOrNull()
        val secondScore = scored.getOrNull(1)?.second ?: 0.0
        if (best != null && best.second >= 0.88 && best.second - secondScore >= 0.08) {
            LogBus.log(
                "Tap miss '$query': fuzzy SoM match [${best.first.index}] " +
                    "'${best.first.displayText}' score=${"%.2f".format(best.second)}"
            )
            val ok = tapMark(svc, currentMarks, best.first.index)
            if (ok) learnMacro(svc, query, best.first)
            return ok
        }
        LogBus.log(
            "Tap miss '$query': no safe SoM match (${currentMarks.size} marks), " +
                "showing marks + capturing for vision fallback"
        )
        OverlayService.showMarks(currentMarks)
        captureDetailed(svc) { result, capturedMarks ->
            when (result) {
                is CaptureResult.Success -> {
                    LogBus.log(
                        "Vision fallback captured: " +
                            "${result.bitmap.width}x${result.bitmap.height}, " +
                            "${capturedMarks.size} marks for '$query' " +
                            "(no VLM wired; marks shown on screen)"
                    )
                    OverlayService.status(
                        "🤔 \"$query\" kandupidikka mudiyala machi", 5000
                    )
                    try { result.bitmap.recycle() } catch (_: Exception) {}
                }
                else -> OverlayService.status(refusalText(result), 5000)
            }
        }
        return false
    }
}
