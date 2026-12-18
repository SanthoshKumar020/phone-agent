package com.santhosh.phoneagent

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * Vision fallback hook for tap misses.
 *
 * Builds a Set-of-Marks (SoM) list from the accessibility snapshot —
 * numbered, labelled elements with centre coordinates — and pairs it
 * with a screenshot (API 30+). A vision model can later be plugged
 * into [requestVisionPick]: it receives the bitmap + SoM prompt and
 * answers with a mark index, which [tapMark] executes. Until a model
 * is wired in, [onTapMiss] only auto-taps a mark whose label is a
 * near-certain fuzzy match, and otherwise just captures + logs the
 * SoM list so the miss is diagnosable. It never guesses a tap.
 */
object VisionFallback {

    data class Mark(
        val index: Int,
        val label: String,
        val desc: String,
        val resourceId: String,
        val bounds: Rect,
        val clickable: Boolean
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
        val displayText: String
            get() = label.ifEmpty { desc }.ifEmpty { resourceId.substringAfterLast('/') }
    }

    /** Numbered marks from the pruned snapshot, reading order, capped. */
    fun marks(svc: AgentAccessibilityService, cap: Int = 80): List<Mark> =
        svc.snapshot()
            .filter { snap ->
                !snap.password &&
                    snap.bounds.width() > 0 && snap.bounds.height() > 0 &&
                    (snap.label.isNotEmpty() || snap.desc.isNotEmpty() ||
                        snap.resourceId.isNotEmpty() || snap.clickable)
            }
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .take(cap)
            .mapIndexed { i, snap ->
                Mark(
                    index = i + 1,
                    label = snap.label,
                    desc = snap.desc,
                    resourceId = snap.resourceId,
                    bounds = Rect(snap.bounds),
                    clickable = snap.clickable
                )
            }

    /** SoM list as text, ready to send to a vision model with the screenshot. */
    fun somPrompt(marks: List<Mark>, query: String): String = buildString {
        append("The screenshot has these numbered elements (Set-of-Marks):\n")
        for (m in marks) {
            append("[${m.index}] \"${m.displayText}\"")
            if (m.desc.isNotEmpty() && m.desc != m.label) append(" desc=\"${m.desc}\"")
            if (m.resourceId.isNotEmpty()) append(" id=${m.resourceId.substringAfterLast('/')}")
            append(" at (${m.centerX},${m.centerY})")
            if (m.clickable) append(" clickable")
            append('\n')
        }
        append("Which number should be tapped for \"$query\"? Answer with the number only, or 0 if none.")
    }

    /** Capture screenshot + marks together so coordinates line up. */
    fun capture(
        svc: AgentAccessibilityService,
        onResult: (Bitmap?, List<Mark>) -> Unit
    ) {
        val currentMarks = marks(svc)
        svc.captureScreenshot { bitmap -> onResult(bitmap, currentMarks) }
    }

    fun tapMark(svc: AgentAccessibilityService, marks: List<Mark>, index: Int): Boolean {
        val mark = marks.firstOrNull { it.index == index } ?: run {
            LogBus.log("Vision mark $index not in SoM list (${marks.size} marks)")
            return false
        }
        LogBus.log("Vision tap [${mark.index}] '${mark.displayText}' at (${mark.centerX},${mark.centerY})")
        return svc.tapAt(mark.centerX.toFloat(), mark.centerY.toFloat())
    }

    /**
     * Hook for a future vision model: captures the screenshot and hands
     * bitmap + SoM prompt to [pick]; [pick] answers a mark index (or
     * null/0 for none) and the tap is executed. No network call is
     * made here — wiring a model (user's own free key) is the caller's
     * job, and the bitmap is recycled after [pick] returns.
     */
    fun requestVisionPick(
        svc: AgentAccessibilityService,
        query: String,
        pick: (Bitmap?, String, List<Mark>) -> Int?,
        onDone: (Boolean) -> Unit
    ) {
        capture(svc) { bitmap, currentMarks ->
            var tapped = false
            try {
                val index = pick(bitmap, somPrompt(currentMarks, query), currentMarks)
                if (index != null && index > 0) {
                    tapped = tapMark(svc, currentMarks, index)
                } else {
                    LogBus.log("Vision pick for '$query': none")
                }
            } catch (e: Exception) {
                LogBus.log("Vision pick failed: ${e.message}")
            } finally {
                try {
                    bitmap?.recycle()
                } catch (_: Exception) {
                }
            }
            onDone(tapped)
        }
    }

    /**
     * Called by the engine when a normal tap misses. Tries a
     * near-certain fuzzy mark match (>= 0.88, clear margin); otherwise
     * captures screenshot + SoM for diagnosis / a future vision model
     * and returns false so the engine can tell the user honestly.
     */
    fun onTapMiss(svc: AgentAccessibilityService, query: String): Boolean {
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
            return tapMark(svc, currentMarks, best.first.index)
        }
        LogBus.log(
            "Tap miss '$query': no safe SoM match (${currentMarks.size} marks), " +
                "capturing screenshot for vision fallback"
        )
        capture(svc) { bitmap, capturedMarks ->
            LogBus.log(
                "Vision fallback captured: bitmap=${bitmap?.width}x${bitmap?.height}, " +
                    "${capturedMarks.size} marks for '$query'"
            )
            try {
                bitmap?.recycle()
            } catch (_: Exception) {
            }
        }
        return false
    }
}
