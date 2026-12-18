package com.santhosh.phoneagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque

/**
 * The hands of the agent: reads the screen tree, taps, types, scrolls.
 * Only acts when AgentEngine tells it to (voice command from the user).
 *
 * Fast path: accessibility events mark a pruned snapshot dirty and a
 * 50 ms-debounced rebuild indexes it by label / content-description /
 * resource-id. Lookups hit the indexes first and every node is
 * revalidated (refresh + visible + enabled + bounds + not our own
 * package) immediately before it is clicked or typed into, so a stale
 * cached node can never be acted on blindly.
 *
 * Privacy: our own package is never snapshotted or clicked, and the
 * text of password fields is never indexed, logged or spoken — it is
 * replaced by a "[password field]" placeholder.
 */
class AgentAccessibilityService : AccessibilityService() {

    /** One pruned, indexed node. [node] is revalidated before any action. */
    data class NodeSnapshot(
        val label: String,
        val desc: String,
        val resourceId: String,
        val className: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val password: Boolean,
        val node: AccessibilityNodeInfo
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
    }

    private val main = Handler(Looper.getMainLooper())
    private val cacheLock = Object()

    @Volatile private var snapshots: List<NodeSnapshot> = emptyList()
    @Volatile private var byLabel: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var byDesc: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var byResourceId: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var dirty = true
    @Volatile private var cachedPackage: String = ""
    @Volatile private var lastEventAtMs: Long = 0L

    /** Bumped on every rebuild; lets callers tell screens apart. */
    @Volatile var snapshotGeneration: Long = 0L
        private set

    private val rebuildRunnable = Runnable { rebuildIfDirty() }

    override fun onServiceConnected() {
        instance = this
        dirty = true
        scheduleRebuild()
        LogBus.log("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) {
            // Our own UI (overlay / main screen): drop any stale snapshot
            // of another app so it can never be clicked, but never
            // snapshot ourselves.
            synchronized(cacheLock) {
                if (cachedPackage != pkg) {
                    cachedPackage = pkg
                    snapshots = emptyList()
                    byLabel = emptyMap(); byDesc = emptyMap(); byResourceId = emptyMap()
                    snapshotGeneration++
                }
                dirty = false
                lastEventAtMs = System.currentTimeMillis()
                cacheLock.notifyAll()
            }
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SELECTED -> {
                synchronized(cacheLock) {
                    dirty = true
                    lastEventAtMs = System.currentTimeMillis()
                    cacheLock.notifyAll()
                }
                scheduleRebuild()
            }
            else -> Unit
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        main.removeCallbacks(rebuildRunnable)
        synchronized(cacheLock) { cacheLock.notifyAll() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Our own action changed the screen: dirty + settle clock + rebuild. */
    private fun markDirty() {
        synchronized(cacheLock) {
            dirty = true
            lastEventAtMs = System.currentTimeMillis()
            cacheLock.notifyAll()
        }
        scheduleRebuild()
    }

    /** Coalesce bursts of events into one rebuild 50 ms after the last. */
    private fun scheduleRebuild() {
        main.removeCallbacks(rebuildRunnable)
        main.postDelayed(rebuildRunnable, DEBOUNCE_MS)
    }

    fun root(): AccessibilityNodeInfo? = rootInActiveWindow

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString() ?: ""

    // ------------------------------------------------------------ snapshot

    private fun rebuildIfDirty() {
        if (dirty) rebuild()
    }

    /** Force a fresh pruned snapshot now (synchronous, capped traversal). */
    fun refreshSnapshot(): List<NodeSnapshot> {
        rebuild()
        return snapshots
    }

    /** Current pruned snapshot, rebuilding first if events dirtied it. */
    fun snapshot(): List<NodeSnapshot> {
        if (dirty) rebuild()
        return snapshots
    }

    private val rebuildLock = Object()

    private fun rebuild() {
        // Worker lookups and the debounced main-thread rebuild must not
        // interleave and let an older snapshot overwrite a newer one.
        synchronized(rebuildLock) { rebuildLocked() }
    }

    private fun rebuildLocked() {
        val rootNode = rootInActiveWindow
        val pkg = rootNode?.packageName?.toString().orEmpty()
        if (rootNode == null || pkg == packageName) {
            synchronized(cacheLock) {
                cachedPackage = pkg
                snapshots = emptyList()
                byLabel = emptyMap(); byDesc = emptyMap(); byResourceId = emptyMap()
                dirty = false
                snapshotGeneration++
                cacheLock.notifyAll()
            }
            return
        }

        val out = ArrayList<NodeSnapshot>(128)
        val seen = HashSet<String>()
        // Iterative DFS: no recursion depth surprises on deep trees.
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(rootNode to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_VISITED && out.size < MAX_SNAPSHOTS) {
            val (node, depth) = stack.removeLast()
            visited++
            if (depth > MAX_DEPTH) continue
            val nodePkg = node.packageName?.toString().orEmpty()
            if (nodePkg == packageName) continue
            // Prune invisible subtrees (off-screen list rows etc.), but
            // always descend from the root itself.
            if (depth > 0 && !node.isVisibleToUser) continue

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isPassword = node.isPassword
            val rawText = if (isPassword) "" else node.text?.toString()?.trim().orEmpty()
            val rawDesc = if (isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val label = if (isPassword) PASSWORD_PLACEHOLDER else rawText
            val resourceId = node.viewIdResourceName?.trim().orEmpty()
            val interactive = node.isClickable || node.isEditable || node.isScrollable ||
                node.isCheckable || node.isLongClickable
            val keep = bounds.width() > 0 && bounds.height() > 0 &&
                (label.isNotEmpty() || rawDesc.isNotEmpty() || resourceId.isNotEmpty() || interactive)
            if (keep) {
                val key = "$label|$rawDesc|$resourceId|${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
                if (seen.add(key)) {
                    out.add(
                        NodeSnapshot(
                            label = label,
                            desc = rawDesc,
                            resourceId = resourceId,
                            className = node.className?.toString().orEmpty(),
                            bounds = Rect(bounds),
                            clickable = node.isClickable,
                            editable = node.isEditable ||
                                node.className?.toString()?.contains("EditText") == true,
                            scrollable = node.isScrollable,
                            password = isPassword,
                            node = node
                        )
                    )
                }
            }
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let { stack.addLast(it to depth + 1) }
            }
        }

        val labelIndex = HashMap<String, MutableList<NodeSnapshot>>()
        val descIndex = HashMap<String, MutableList<NodeSnapshot>>()
        val idIndex = HashMap<String, MutableList<NodeSnapshot>>()
        for (snap in out) {
            if (!snap.password) {
                normalizeKey(snap.label).takeIf { it.isNotEmpty() }
                    ?.let { labelIndex.getOrPut(it) { mutableListOf() }.add(snap) }
                normalizeKey(snap.desc).takeIf { it.isNotEmpty() }
                    ?.let { descIndex.getOrPut(it) { mutableListOf() }.add(snap) }
            }
            if (snap.resourceId.isNotEmpty()) {
                idIndex.getOrPut(snap.resourceId.lowercase()) { mutableListOf() }.add(snap)
                // Also index the short id ("send_button") after the slash.
                val short = snap.resourceId.substringAfterLast('/').lowercase()
                if (short.isNotEmpty() && short != snap.resourceId.lowercase()) {
                    idIndex.getOrPut(short) { mutableListOf() }.add(snap)
                }
            }
        }

        synchronized(cacheLock) {
            cachedPackage = pkg
            snapshots = out
            byLabel = labelIndex
            byDesc = descIndex
            byResourceId = idIndex
            dirty = false
            snapshotGeneration++
            cacheLock.notifyAll()
        }
    }

    /** Pruned nodes only (visible, labelled or interactive). */
    fun allNodes(): List<AccessibilityNodeInfo> = snapshot().map { it.node }

    /** All visible text + content descriptions, from the pruned cache. */
    fun screenTexts(): List<String> {
        val texts = LinkedHashSet<String>()
        for (snap in snapshot()) {
            if (snap.password) continue
            snap.label.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            snap.desc.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
        }
        return texts.toList()
    }

    // ------------------------------------------------------------- waiting

    /**
     * Event-driven settle wait: returns true once no accessibility event
     * has arrived for [quietMs] and the debounced rebuild has run.
     * No fixed sleep — the worker parks on the cache lock and is woken
     * by events/rebuilds, re-checking only at the quiet deadline.
     */
    fun waitForSettle(timeoutMs: Long = 2500, quietMs: Long = 150): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rebuildIfDirty()
            return !dirty
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(cacheLock) {
            while (true) {
                val now = System.currentTimeMillis()
                val quietFor = now - lastEventAtMs
                if (!dirty && quietFor >= quietMs) return true
                if (now >= deadline) return !dirty
                val waitMs = minOf(deadline - now, maxOf(10L, quietMs - quietFor))
                try {
                    cacheLock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
    }

    /** Wait until [text] is findable on screen (settle-driven, no polling sleep). */
    fun waitForText(
        text: String,
        timeoutMs: Long = 8000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && shouldContinue()) {
            if (findNode(text) != null) return true
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            // Park until the next event/rebuild or a short slice, whichever first.
            synchronized(cacheLock) {
                try {
                    cacheLock.wait(minOf(left, 400L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return findNode(text) != null
    }

    fun waitForPackage(
        pkg: String,
        timeoutMs: Long = 10000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && shouldContinue()) {
            if (currentPackage() == pkg) return true
            synchronized(cacheLock) {
                try {
                    cacheLock.wait(250L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return currentPackage() == pkg
    }

    // -------------------------------------------------------------- lookup

    fun findByResourceId(id: String): AccessibilityNodeInfo? {
        snapshot()
        val candidates = byResourceId[id.lowercase()].orEmpty()
        return candidates.firstOrNull { revalidate(it.node) }?.node
    }

    fun findByDesc(desc: String): AccessibilityNodeInfo? {
        snapshot()
        val candidates = byDesc[normalizeKey(desc)].orEmpty()
        return candidates.firstOrNull { revalidate(it.node) }?.node
    }

    /**
     * Indexed lookup: exact label/desc first, then prefix, then
     * contains — preferring clickable, smaller (more specific) nodes.
     * Candidates are revalidated; a stale hit forces one rebuild+retry.
     */
    fun findNode(query: String): AccessibilityNodeInfo? {
        val q = normalizeKey(query)
        if (q.isEmpty()) return null
        repeat(2) { attempt ->
            val snaps = snapshot()
            val exact = (byLabel[q].orEmpty() + byDesc[q].orEmpty())
                .filter { !it.password }
            val ranked = when {
                exact.isNotEmpty() -> exact
                else -> snaps.filter { snap ->
                    !snap.password && (normalizeKey(snap.label).contains(q) ||
                        normalizeKey(snap.desc).contains(q))
                }.sortedWith(
                    compareByDescending<NodeSnapshot> {
                        normalizeKey(it.label).startsWith(q) || normalizeKey(it.desc).startsWith(q)
                    }.thenByDescending { it.clickable }
                        .thenBy { it.bounds.width() * it.bounds.height() }
                )
            }
            val hit = ranked.firstOrNull { revalidate(it.node) }
            if (hit != null) return hit.node
            if (ranked.isNotEmpty() && attempt == 0) {
                // Everything indexed was stale: rebuild once and retry.
                dirty = true
                rebuild()
            } else {
                return null
            }
        }
        return null
    }

    /**
     * A cached node is only trustworthy if it still refreshes, is
     * visible + enabled, has real bounds and is not our own package.
     */
    fun revalidate(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (node.packageName?.toString() == packageName) return false
            if (!node.refresh()) return false
            if (node.packageName?.toString() == packageName) return false
            if (!node.isVisibleToUser || !node.isEnabled) return false
            val r = Rect()
            node.getBoundsInScreen(r)
            r.width() > 0 && r.height() > 0
        } catch (_: Exception) {
            false
        }
    }

    // --------------------------------------------------------------- click

    /**
     * Tap a node: revalidate, walk up to a clickable parent doing
     * ACTION_CLICK, else a 60 ms gesture tap at the node's centre.
     */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) {
            LogBus.log("Refusing to click a password field")
            return false
        }
        if (!revalidate(node)) return false
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 8) {
            if (cur.packageName?.toString() == packageName) return false
            if (cur.isClickable && cur.isEnabled && cur.isVisibleToUser &&
                cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) return true
            cur = cur.parent
            hops++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            return tapAt(r.centerX().toFloat(), r.centerY().toFloat())
        }
        return false
    }

    fun clickText(query: String): Boolean = clickText(query, logMiss = true)

    private fun clickText(query: String, logMiss: Boolean): Boolean {
        val node = findNode(query) ?: run {
            if (logMiss) LogBus.log("Not found on screen: $query")
            return false
        }
        val ok = clickNode(node)
        LogBus.log("Tap '$query' -> $ok")
        if (ok) markDirty()
        return ok
    }

    fun clickAnyOf(queries: List<String>): Boolean {
        for (q in queries) if (clickText(q, logMiss = false)) return true
        LogBus.log("None found on screen: ${queries.joinToString()}")
        return false
    }

    // ---------------------------------------------------------------- type

    /** First editable field on screen (optionally matching hint/description). */
    fun findEditable(hintContains: String? = null): AccessibilityNodeInfo? {
        val editables = snapshot().filter { it.editable && !it.password }
        if (hintContains != null) {
            val hint = hintContains.lowercase()
            editables.firstOrNull { snap ->
                snap.label.lowercase().contains(hint) ||
                    snap.desc.lowercase().contains(hint) ||
                    snap.resourceId.lowercase().contains(hint) ||
                    snap.node.hintText?.toString()?.lowercase()?.contains(hint) == true
            }?.takeIf { revalidate(it.node) }?.let { return it.node }
        }
        editables.firstOrNull { it.node.isFocused && revalidate(it.node) }
            ?.let { return it.node }
        return editables
            .sortedByDescending { it.bounds.width() * it.bounds.height() }
            .firstOrNull { revalidate(it.node) }?.node
    }

    /**
     * ACTION_SET_TEXT, then read back and verify; on mismatch fall back
     * to clipboard paste (previous clipboard restored afterwards so the
     * typed text does not linger there). Password fields are refused.
     */
    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (node.isPassword) {
            LogBus.log("Refusing to type into a password field")
            return false
        }
        if (!revalidate(node)) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) &&
            verifyText(node, text)
        if (!ok) ok = pasteText(node, text) && verifyText(node, text)
        LogBus.log("Type '${text.take(40)}' -> $ok")
        if (ok) markDirty()
        return ok
    }

    private fun verifyText(node: AccessibilityNodeInfo, expected: String): Boolean {
        return try {
            node.refresh()
            val actual = node.text?.toString().orEmpty()
            if (expected.isEmpty()) {
                // Cleared field shows empty text or its hint.
                actual.isEmpty() || actual == node.hintText?.toString()
            } else {
                actual == expected || actual.contains(expected)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun pasteText(node: AccessibilityNodeInfo, text: String): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val previous = try {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (_: Exception) {
            null
        }
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("machi", text))
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            // Select existing content so paste replaces instead of appends.
            val sel = Bundle()
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            sel.putInt(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                node.text?.length ?: 0
            )
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Exception) {
            false
        } finally {
            try {
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("machi", previous.orEmpty())
                )
            } catch (_: Exception) {
                // Clipboard may be restricted; nothing more we can do.
            }
        }
    }

    fun typeIntoField(text: String, hintContains: String? = null): Boolean {
        val field = findEditable(hintContains) ?: run {
            LogBus.log("No text field found")
            return false
        }
        return setText(field, text)
    }

    // -------------------------------------------------------------- scroll

    private fun scrollableNode(): AccessibilityNodeInfo? =
        snapshot().filter { it.scrollable }
            .sortedByDescending { it.bounds.width() * it.bounds.height() }
            .firstOrNull { revalidate(it.node) }?.node

    fun scrollForward(): Boolean {
        val scrollable = scrollableNode()
        if (scrollable != null &&
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        ) {
            markDirty()
            return true
        }
        val dm = resources.displayMetrics
        return swipe(dm.widthPixels / 2f, dm.heightPixels * 0.75f, dm.widthPixels / 2f, dm.heightPixels * 0.3f, 280)
    }

    fun scrollBackward(): Boolean {
        val scrollable = scrollableNode()
        if (scrollable != null &&
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        ) {
            markDirty()
            return true
        }
        val dm = resources.displayMetrics
        return swipe(dm.widthPixels / 2f, dm.heightPixels * 0.3f, dm.widthPixels / 2f, dm.heightPixels * 0.75f, 280)
    }

    /**
     * Scroll (ACTION_SCROLL_FORWARD, gesture fallback) until [text] is
     * on screen. Stops at [maxScrolls], when a screen signature repeats
     * (visited/end detection), or when scrolling stops changing the
     * screen. Returns true only if the text was actually found.
     */
    fun scrollUntil(
        text: String,
        maxScrolls: Int = 12,
        forward: Boolean = true,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        val visited = HashSet<Int>()
        var scrolls = 0
        while (shouldContinue()) {
            if (findNode(text) != null) return true
            val signature = screenSignature()
            if (!visited.add(signature)) {
                LogBus.log("scrollUntil '$text': screen repeated, end reached")
                return false
            }
            if (scrolls >= maxScrolls) {
                LogBus.log("scrollUntil '$text': gave up after $scrolls scrolls")
                return false
            }
            val moved = if (forward) scrollForward() else scrollBackward()
            scrolls++
            waitForSettle(timeoutMs = 1500, quietMs = 150)
            if (!moved && screenSignature() == signature) {
                LogBus.log("scrollUntil '$text': cannot scroll further, end reached")
                return findNode(text) != null
            }
        }
        return false
    }

    private fun screenSignature(): Int {
        val texts = screenTexts()
        var hash = texts.size
        for (t in texts) hash = hash * 31 + t.hashCode()
        return hash
    }

    // ------------------------------------------------------------- gesture

    /** 60 ms gesture tap — long enough to register, short enough to feel instant. */
    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, TAP_MS))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        if (ok) markDirty()
        return ok
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        if (ok) markDirty()
        return ok
    }

    // ---------------------------------------------------------- screenshot

    fun screenshotSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /**
     * Screenshot hook (API 30+ AccessibilityService.takeScreenshot).
     * Needs `android:canTakeScreenshot="true"` in the service config.
     * Delivers a software Bitmap copy (hardware buffer closed), or null
     * on older Android / failure. Callback runs on the main thread.
     * The caller owns the bitmap and should recycle it.
     */
    fun captureScreenshot(onResult: (Bitmap?) -> Unit) {
        if (!screenshotSupported()) {
            LogBus.log("Screenshot needs Android 11+ (API 30)")
            main.post { onResult(null) }
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var bitmap: Bitmap? = null
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer, result.colorSpace
                            )
                            bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false) ?: wrapped
                        } catch (e: Exception) {
                            LogBus.log("Screenshot decode failed: ${e.message}")
                        } finally {
                            try {
                                result.hardwareBuffer.close()
                            } catch (_: Exception) {
                            }
                        }
                        onResult(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        LogBus.log("Screenshot failed, error $errorCode")
                        onResult(null)
                    }
                }
            )
        } catch (e: Exception) {
            LogBus.log("Screenshot failed: ${e.message}")
            main.post { onResult(null) }
        }
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null

        private const val DEBOUNCE_MS = 50L
        private const val TAP_MS = 60L
        private const val MAX_DEPTH = 40
        private const val MAX_VISITED = 1500
        private const val MAX_SNAPSHOTS = 500
        const val PASSWORD_PLACEHOLDER = "[password field]"

        /** Lowercase, punctuation-free, single-spaced key for indexing. */
        fun normalizeKey(s: String): String = s.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
