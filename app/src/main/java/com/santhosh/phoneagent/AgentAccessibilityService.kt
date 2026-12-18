package com.santhosh.phoneagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The hands of the agent: reads the screen tree, taps, types, scrolls.
 * Only acts when AgentEngine tells it to (voice command from the user).
 */
class AgentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        LogBus.log("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We poll the tree on demand; no event handling needed.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun root(): AccessibilityNodeInfo? = rootInActiveWindow

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString() ?: ""

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 40 || out.size > 600) return
        out.add(node)
        for (i in 0 until node.childCount) collect(node.getChild(i), out, depth + 1)
    }

    fun allNodes(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        collect(root(), out)
        return out
    }

    /** All visible text + content descriptions on screen. */
    fun screenTexts(): List<String> {
        val texts = LinkedHashSet<String>()
        for (n in allNodes()) {
            n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
        }
        return texts.toList()
    }

    private fun matches(node: AccessibilityNodeInfo, query: String): Boolean {
        val q = query.lowercase().trim()
        val t = node.text?.toString()?.lowercase()?.trim() ?: ""
        val d = node.contentDescription?.toString()?.lowercase()?.trim() ?: ""
        return t == q || d == q || t.contains(q) || d.contains(q)
    }

    fun findNode(query: String): AccessibilityNodeInfo? {
        val nodes = allNodes()
        // Prefer exact, clickable matches.
        nodes.firstOrNull {
            val t = it.text?.toString()?.trim()?.lowercase()
            val d = it.contentDescription?.toString()?.trim()?.lowercase()
            (t == query.lowercase() || d == query.lowercase())
        }?.let { return it }
        return nodes.firstOrNull { matches(it, query) }
    }

    /** Tap a node, walking up to a clickable parent; falls back to gesture tap at its centre. */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            hops++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) return tapAt(r.centerX().toFloat(), r.centerY().toFloat())
        return false
    }

    fun clickText(query: String): Boolean {
        val node = findNode(query) ?: run {
            LogBus.log("Not found on screen: $query")
            return false
        }
        val ok = clickNode(node)
        LogBus.log("Tap '$query' -> $ok")
        return ok
    }

    fun clickAnyOf(queries: List<String>): Boolean {
        for (q in queries) if (clickText(q)) return true
        return false
    }

    /** First editable field on screen (optionally matching hint/description). */
    fun findEditable(hintContains: String? = null): AccessibilityNodeInfo? {
        val editables = allNodes().filter { it.isEditable || it.className?.toString()?.contains("EditText") == true }
        if (hintContains != null) {
            editables.firstOrNull {
                (it.text?.toString()?.lowercase()?.contains(hintContains.lowercase()) == true) ||
                    (it.contentDescription?.toString()?.lowercase()?.contains(hintContains.lowercase()) == true) ||
                    (it.hintText?.toString()?.lowercase()?.contains(hintContains.lowercase()) == true)
            }?.let { return it }
        }
        // Prefer the focused one, else the largest (usually the message box).
        editables.firstOrNull { it.isFocused }?.let { return it }
        return editables.maxByOrNull {
            val r = Rect(); it.getBoundsInScreen(r); r.width() * r.height()
        }
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        LogBus.log("Type '${text.take(40)}' -> $ok")
        return ok
    }

    fun typeIntoField(text: String, hintContains: String? = null): Boolean {
        val field = findEditable(hintContains) ?: run {
            LogBus.log("No text field found")
            return false
        }
        return setText(field, text)
    }

    fun scrollForward(): Boolean {
        val scrollable = allNodes().firstOrNull { it.isScrollable }
        if (scrollable != null &&
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        ) return true
        val dm = resources.displayMetrics
        return swipe(dm.widthPixels / 2f, dm.heightPixels * 0.75f, dm.widthPixels / 2f, dm.heightPixels * 0.3f, 350)
    }

    fun scrollBackward(): Boolean {
        val scrollable = allNodes().firstOrNull { it.isScrollable }
        if (scrollable != null &&
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        ) return true
        val dm = resources.displayMetrics
        return swipe(dm.widthPixels / 2f, dm.heightPixels * 0.3f, dm.widthPixels / 2f, dm.heightPixels * 0.75f, 350)
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
    }
}
