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
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The hands of the agent: reads the screen tree, taps, types, scrolls.
 * Only acts when AgentEngine tells it to (voice command from the user).
 *
 * Fast path: accessibility events mark a pruned snapshot dirty and a
 * debounced (50 ms, max-wait capped, off the main thread) rebuild
 * indexes it by label / content-description / resource-id / token.
 * Window-state changes rebuild immediately (prefetch: a command
 * usually follows navigation). Lookups hit the indexes first and
 * every node is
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
        val node: AccessibilityNodeInfo,
        // Precomputed at rebuild so lookups never re-normalize (regex)
        // every label on every query. Empty for password fields.
        val normLabel: String = "",
        val normDesc: String = "",
        val normResourceId: String = ""
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
        val area: Int get() = bounds.width() * bounds.height()
    }

    private val main = Handler(Looper.getMainLooper())
    private val cacheLock = Object()

    @Volatile private var snapshots: List<NodeSnapshot> = emptyList()
    @Volatile private var byLabel: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var byDesc: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var byResourceId: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var byToken: Map<String, List<NodeSnapshot>> = emptyMap()
    @Volatile private var dirty = true
    @Volatile private var firstDirtyAtMs: Long = 0L
    @Volatile private var cachedPackage: String = ""
    @Volatile private var lastEventAtMs: Long = 0L

    /** Bumped on every rebuild; lets callers tell screens apart. */
    @Volatile var snapshotGeneration: Long = 0L
        private set

    // Rebuilds run off the main thread: tree traversal must not delay
    // accessibility-event delivery or gesture dispatch on the UI thread.
    private val rebuildExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "machi-tree").apply { isDaemon = true }
    }
    private val rebuildQueued = AtomicBoolean(false)
    private val rebuildRunnable = Runnable { submitRebuild() }

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    /** Caller must hold cacheLock. */
    private fun noteDirtyLocked() {
        if (!dirty) firstDirtyAtMs = nowMs()
        dirty = true
        lastEventAtMs = nowMs()
        cacheLock.notifyAll()
    }

    /** Caller must hold cacheLock. */
    private fun clearCacheLocked(pkg: String) {
        cachedPackage = pkg
        snapshots = emptyList()
        byLabel = emptyMap(); byDesc = emptyMap()
        byResourceId = emptyMap(); byToken = emptyMap()
        dirty = false
        firstDirtyAtMs = 0L
        snapshotGeneration++
        cacheLock.notifyAll()
    }

    override fun onServiceConnected() {
        instance = this
        synchronized(cacheLock) { noteDirtyLocked() }
        scheduleRebuild(0)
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
                    clearCacheLocked(pkg)
                } else {
                    dirty = false
                    firstDirtyAtMs = 0L
                    lastEventAtMs = nowMs()
                    cacheLock.notifyAll()
                }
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
                synchronized(cacheLock) { noteDirtyLocked() }
                // Navigation: rebuild now so the tree is warm before
                // the next command lands. Bursts coalesce in
                // submitRebuild / the rebuild lock.
                val navigation =
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                scheduleRebuild(if (navigation) 0 else DEBOUNCE_MS)
            }
            else -> Unit
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        main.removeCallbacks(rebuildRunnable)
        rebuildExecutor.shutdownNow()
        synchronized(cacheLock) { cacheLock.notifyAll() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Our own action changed the screen: dirty + settle clock + rebuild. */
    private fun markDirty() {
        synchronized(cacheLock) { noteDirtyLocked() }
        scheduleRebuild()
    }

    /**
     * Coalesce bursts into one rebuild [delayMs] after the last event,
     * but never starve: during continuous scroll/streaming events the
     * rebuild still runs at most [MAX_DEBOUNCE_WAIT_MS] after the first
     * dirtying event, so settle waits cannot hang on a moving screen.
     */
    private fun scheduleRebuild(delayMs: Long = DEBOUNCE_MS) {
        val waited = if (firstDirtyAtMs > 0) nowMs() - firstDirtyAtMs else 0L
        val wait = minOf(delayMs, maxOf(0L, MAX_DEBOUNCE_WAIT_MS - waited))
        main.removeCallbacks(rebuildRunnable)
        if (wait <= 0) rebuildRunnable.run() else main.postDelayed(rebuildRunnable, wait)
    }

    /** Queue at most one background rebuild; loop while still dirty. */
    private fun submitRebuild() {
        if (!rebuildQueued.compareAndSet(false, true)) return
        try {
            rebuildExecutor.execute {
                try {
                    var rounds = 0
                    while (dirty && rounds < 3) {
                        rebuild()
                        rounds++
                    }
                } finally {
                    rebuildQueued.set(false)
                    if (dirty) submitRebuild()
                }
            }
        } catch (_: Exception) {
            // Executor shut down (service destroyed); nothing to rebuild.
            rebuildQueued.set(false)
        }
    }

    fun root(): AccessibilityNodeInfo? = rootInActiveWindow

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString() ?: ""

    // ------------------------------------------------------------ snapshot

    private fun rebuildIfDirty() {
        if (dirty) rebuild(onlyIfDirty = true)
    }

    /** Force a fresh pruned snapshot now (synchronous, capped traversal). */
    fun refreshSnapshot(): List<NodeSnapshot> {
        rebuild()
        return snapshots
    }

    /** Current pruned snapshot, rebuilding first if events dirtied it. */
    fun snapshot(): List<NodeSnapshot> {
        if (dirty) rebuild(onlyIfDirty = true)
        return snapshots
    }

    private val rebuildLock = Object()

    private fun rebuild(onlyIfDirty: Boolean = false) {
        // Worker lookups and the debounced main-thread rebuild must not
        // interleave and let an older snapshot overwrite a newer one.
        synchronized(rebuildLock) {
            // Recheck under the lock: if the background rebuild we
            // queued behind already cleared dirty, the snapshot is
            // fresh — a second full traversal here is pure latency.
            // A new event during that rebuild sets dirty again, and
            // then we do rebuild.
            if (onlyIfDirty && !dirty) return
            rebuildLocked()
        }
    }

    private fun rebuildLocked() {
        val rootNode = rootInActiveWindow
        val pkg = rootNode?.packageName?.toString().orEmpty()
        if (rootNode == null || pkg == packageName) {
            synchronized(cacheLock) { clearCacheLocked(pkg) }
            return
        }
        // Measured rebuild cost (traversal + hoisting + indexing),
        // recorded at the end; the own-package early return above
        // is not a rebuild and is not counted.
        val rebuildT0 = System.nanoTime()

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
            val className = node.className?.toString().orEmpty()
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
                            className = className,
                            bounds = Rect(bounds),
                            clickable = node.isClickable,
                            editable = node.isEditable || className.contains("EditText"),
                            scrollable = node.isScrollable,
                            password = isPassword,
                            node = node,
                            normLabel = if (isPassword) "" else normalizeKey(label),
                            normDesc = if (isPassword) "" else normalizeKey(rawDesc),
                            normResourceId = normalizeKey(resourceId)
                        )
                    )
                }
            }
            // Cap the stack itself: one node with a huge child count
            // (hostile/broken app tree) must not blow up memory
            // before the visited cap ever gets a chance to stop us.
            for (i in node.childCount - 1 downTo 0) {
                if (stack.size >= MAX_VISITED * 2) break
                node.getChild(i)?.let { stack.addLast(it to depth + 1) }
            }
        }

        // Label hoisting: an unlabelled clickable/editable/scrollable
        // wrapper inherits the smallest labelled node fully inside it,
        // so "tap Send" ranks the button itself, not just its TextView.
        for (i in out.indices) {
            val snap = out[i]
            if (snap.password || !(snap.clickable || snap.editable || snap.scrollable) ||
                snap.normLabel.isNotEmpty() || snap.normDesc.isNotEmpty()
            ) continue
            var best: NodeSnapshot? = null
            for (cand in out) {
                if (cand === snap || cand.password) continue
                if (cand.label.isEmpty() && cand.desc.isEmpty()) continue
                if (cand.bounds.left >= snap.bounds.left - 2 &&
                    cand.bounds.top >= snap.bounds.top - 2 &&
                    cand.bounds.right <= snap.bounds.right + 2 &&
                    cand.bounds.bottom <= snap.bounds.bottom + 2 &&
                    (best == null || cand.area < best!!.area)
                ) best = cand
            }
            best?.let { b ->
                val text = b.label.ifEmpty { b.desc }
                out[i] = snap.copy(label = text, normLabel = normalizeKey(text))
            }
        }

        val labelIndex = HashMap<String, MutableList<NodeSnapshot>>()
        val descIndex = HashMap<String, MutableList<NodeSnapshot>>()
        val idIndex = HashMap<String, MutableList<NodeSnapshot>>()
        val tokenIndex = HashMap<String, MutableList<NodeSnapshot>>()
        for (snap in out) {
            if (!snap.password) {
                snap.normLabel.takeIf { it.isNotEmpty() }
                    ?.let { labelIndex.getOrPut(it) { mutableListOf() }.add(snap) }
                snap.normDesc.takeIf { it.isNotEmpty() }
                    ?.let { descIndex.getOrPut(it) { mutableListOf() }.add(snap) }
                val tokens = HashSet<String>()
                snap.normLabel.split(' ').forEach { if (it.isNotEmpty()) tokens.add(it) }
                snap.normDesc.split(' ').forEach { if (it.isNotEmpty()) tokens.add(it) }
                for (token in tokens) {
                    tokenIndex.getOrPut(token) { mutableListOf() }.add(snap)
                }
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
            byToken = tokenIndex
            dirty = false
            firstDirtyAtMs = 0L
            snapshotGeneration++
            cacheLock.notifyAll()
        }
        Latency.record(Latency.Stage.TREE_REBUILD, System.nanoTime() - rebuildT0)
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
        val deadline = nowMs() + timeoutMs
        synchronized(cacheLock) {
            while (true) {
                val now = nowMs()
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

    /**
     * Park on the cache lock until [predicate] holds, waking on every
     * accessibility event/rebuild. Predicate waits beat quiet-period
     * settles: they return the moment the target exists instead of
     * waiting for the whole screen to stop moving.
     */
    private fun waitForPredicate(
        timeoutMs: Long,
        shouldContinue: () -> Boolean,
        predicate: () -> Boolean
    ): Boolean {
        val deadline = nowMs() + timeoutMs
        while (nowMs() < deadline && shouldContinue()) {
            if (predicate()) return true
            val left = deadline - nowMs()
            if (left <= 0) break
            synchronized(cacheLock) {
                try {
                    cacheLock.wait(minOf(left, 250L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return shouldContinue() && predicate()
    }

    /** Wait until [text] is findable on screen (event-driven, no polling sleep). */
    fun waitForText(
        text: String,
        timeoutMs: Long = 8000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) { findNode(text) != null }

    /** Wait until any of [texts] is findable; returns which one, or null. */
    fun waitForAnyText(
        texts: List<String>,
        timeoutMs: Long = 3000,
        shouldContinue: () -> Boolean = { true }
    ): String? {
        var found: String? = null
        waitForPredicate(timeoutMs, shouldContinue) {
            found = texts.firstOrNull { findNode(it) != null }
            found != null
        }
        return found
    }

    /** Wait until an editable field (optionally hint-matching) exists. */
    fun waitForEditable(
        hintContains: String? = null,
        timeoutMs: Long = 3000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) {
        findEditable(hintContains) != null
    }

    /** Wait until any of [texts] is findable or an editable field exists. */
    fun waitForTextOrEditable(
        texts: List<String>,
        hintContains: String? = null,
        timeoutMs: Long = 3000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) {
        texts.any { findNode(it) != null } || findEditable(hintContains) != null
    }

    fun waitForPackage(
        pkg: String,
        timeoutMs: Long = 10000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) { currentPackage() == pkg }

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
     * Indexed lookup: exact label/desc first, then token-index
     * contains/prefix, then full contains scan — preferring prefix
     * matches, clickable, smaller (more specific) nodes. Candidates
     * are revalidated; a stale hit forces one rebuild+retry. All
     * comparisons use precomputed normalized fields (no regex here).
     */
    fun findNode(query: String): AccessibilityNodeInfo? = findSnapshot(query)?.node

    private fun findSnapshot(query: String): NodeSnapshot? {
        // Measured lookup cost. Includes a synchronous rebuild when
        // the tree was dirty (that overlap is deliberate: it shows
        // which lookups pay for the rebuild).
        val t0 = System.nanoTime()
        try {
            return findSnapshotInner(query)
        } finally {
            Latency.record(Latency.Stage.LOOKUP, System.nanoTime() - t0)
        }
    }

    private fun findSnapshotInner(query: String): NodeSnapshot? {
        val q = normalizeKey(query)
        if (q.isEmpty()) return null
        repeat(2) { attempt ->
            val snaps = snapshot()
            val exact = (byLabel[q].orEmpty() + byDesc[q].orEmpty())
                .filter { !it.password }.distinct()
            val ranked = rank(q, exact.ifEmpty { containsCandidates(q, snaps) })
            val hit = ranked.firstOrNull { revalidate(it.node) }
            if (hit != null) return hit
            if (ranked.isNotEmpty() && attempt == 0) {
                // Everything indexed was stale: rebuild once and retry.
                synchronized(cacheLock) { noteDirtyLocked() }
                rebuild()
            } else {
                return null
            }
        }
        return null
    }

    private fun rank(q: String, candidates: List<NodeSnapshot>): List<NodeSnapshot> =
        candidates.sortedWith(
            compareByDescending<NodeSnapshot> {
                it.normLabel.startsWith(q) || it.normDesc.startsWith(q)
            }.thenByDescending { it.clickable }
                .thenBy { it.area }
        )

    /** Contains candidates via the token index; full scan only on miss. */
    private fun containsCandidates(q: String, snaps: List<NodeSnapshot>): List<NodeSnapshot> {
        val pool = LinkedHashSet<NodeSnapshot>()
        byToken[q.substringBefore(' ')]?.let { pool.addAll(it) }
        if (pool.isEmpty() && ' ' !in q) {
            // Partial word ("sen" -> "send"): scan token keys, not nodes.
            for ((token, list) in byToken) {
                if (token.startsWith(q) || q.startsWith(token)) pool.addAll(list)
            }
        }
        val fromPool = pool.filter {
            !it.password && (it.normLabel.contains(q) || it.normDesc.contains(q))
        }
        if (fromPool.isNotEmpty()) return fromPool
        return snaps.filter {
            !it.password && (it.normLabel.contains(q) || it.normDesc.contains(q))
        }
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

    /**
     * After [revalidate] refreshed a cached node, does it still
     * represent what the snapshot said? RecyclerView rows rebind in
     * place: same node object, new contact. If the node carries its
     * own text/description, it must still match [query] (exact or
     * contains). Unlabelled wrappers (label hoisted from a child)
     * cannot be checked this way and pass — bounds-drift checks and
     * post-tap screen verification cover those.
     */
    private fun freshIdentityMatches(
        snap: NodeSnapshot,
        query: String,
        exact: Boolean
    ): Boolean {
        val q = normalizeKey(query)
        if (q.isEmpty()) return false
        val fresh = listOf(
            snap.node.text?.toString().orEmpty(),
            snap.node.contentDescription?.toString().orEmpty()
        ).map { normalizeKey(it) }.filter { it.isNotEmpty() }
        if (fresh.isEmpty()) return true
        return if (exact) {
            q in fresh || snap.normLabel in fresh || snap.normDesc in fresh
        } else {
            fresh.any { it.contains(q) } ||
                snap.normLabel in fresh || snap.normDesc in fresh
        }
    }

    // --------------------------------------------------------------- click

    /**
     * Tap a node: revalidate, walk up to a clickable parent doing
     * ACTION_CLICK, else a 60 ms gesture tap at the node's centre.
     */
    fun clickNode(node: AccessibilityNodeInfo): Boolean =
        clickNodeInternal(node, prevalidated = false)

    private fun clickNodeInternal(node: AccessibilityNodeInfo, prevalidated: Boolean): Boolean {
        if (node.isPassword) {
            LogBus.log("Refusing to click a password field")
            return false
        }
        // findSnapshot already refreshed+checked this node moments ago;
        // a second refresh() IPC here only adds latency. Cheap local
        // guards still run so a just-hidden/own-package node is refused.
        if (prevalidated) {
            if (node.packageName?.toString() == packageName ||
                !node.isVisibleToUser || !node.isEnabled
            ) return false
        } else if (!revalidate(node)) return false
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
        val snap = findSnapshot(query) ?: run {
            if (logMiss) LogBus.log("Not found on screen: $query")
            return false
        }
        // Recycled-node guard: the refreshed node must still be the
        // thing the snapshot matched, not a rebound row.
        if (!freshIdentityMatches(snap, query, exact = false)) {
            LogBus.log("Tap '$query' refused: node identity changed")
            markDirty()
            return false
        }
        val ok = clickNodeInternal(snap.node, prevalidated = true)
        LogBus.log("Tap '$query' -> $ok")
        if (ok) markDirty()
        return ok
    }

    fun clickAnyOf(queries: List<String>): Boolean {
        for (q in queries) if (clickText(q, logMiss = false)) return true
        LogBus.log("None found on screen: ${queries.joinToString()}")
        return false
    }

    /**
     * Exact label/description match only — never a contains match.
     * WhatsApp search results list message snippets under the chat
     * title; a contains tap can hit a snippet (or the wrong chat),
     * while the chat row title matches the contact name exactly.
     * Among exact matches prefer a clickable node, then the largest
     * (the row itself over a small badge with the same text).
     */
    fun findExactSnapshot(query: String): NodeSnapshot? {
        val t0 = System.nanoTime()
        try {
            return findExactSnapshotInner(query)
        } finally {
            Latency.record(Latency.Stage.LOOKUP, System.nanoTime() - t0)
        }
    }

    private fun findExactSnapshotInner(query: String): NodeSnapshot? {
        val q = normalizeKey(query)
        if (q.isEmpty()) return null
        repeat(2) { attempt ->
            val snaps = snapshot()
            val exactSnaps = (byLabel[q].orEmpty() + byDesc[q].orEmpty())
                .filter { !it.password && !it.editable }.distinct()
            // Rank through RecoveryLogic: avatar/profile-photo nodes
            // (clickable, square, left edge, desc == contact name) are
            // excluded so an exact tap can never open the photo popup
            // instead of the chat/channel row. Wide row > title text.
            val rankedNodes = RecoveryLogic.rankExactCandidates(
                exactSnaps.map { it.toScreenNode() }, query,
                resources.displayMetrics.widthPixels
            )
            val byKey = exactSnaps.associateBy { it.toScreenNode() }
            val exact = rankedNodes.mapNotNull { byKey[it] }
                .ifEmpty { exactSnaps }
            val hit = exact.firstOrNull { revalidate(it.node) }
            if (hit != null) return hit
            if (exact.isNotEmpty() && attempt == 0) {
                synchronized(cacheLock) { noteDirtyLocked() }
                rebuild()
            } else {
                return null
            }
        }
        return null
    }

    fun isExactTextVisible(query: String): Boolean = findExactSnapshot(query) != null

    fun waitForExactText(
        text: String,
        timeoutMs: Long = 8000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) {
        findExactSnapshot(text) != null
    }

    fun clickExactText(query: String): Boolean {
        val snap = findExactSnapshot(query) ?: run {
            LogBus.log("Exact text not found on screen: $query")
            return false
        }
        if (!freshIdentityMatches(snap, query, exact = true)) {
            LogBus.log("Tap exact '$query' refused: node identity changed")
            markDirty()
            return false
        }
        val ok = clickNodeInternal(snap.node, prevalidated = true)
        LogBus.log("Tap exact '$query' -> $ok")
        if (ok) markDirty()
        return ok
    }

    fun clickExactAnyOf(queries: List<String>): Boolean {
        for (q in queries) if (clickExactText(q)) return true
        return false
    }

    // ------------------------------------------------------- self-recovery

    private fun NodeSnapshot.toScreenNode(): RecoveryLogic.ScreenNode =
        RecoveryLogic.ScreenNode(
            label = label, desc = desc, resourceId = resourceId,
            className = className,
            left = bounds.left, top = bounds.top,
            right = bounds.right, bottom = bounds.bottom,
            clickable = clickable, editable = editable
        )

    /** Current screen as pure nodes for RecoveryLogic decisions. */
    fun screenNodes(): List<RecoveryLogic.ScreenNode> =
        snapshot().filter { !it.password }.map { it.toScreenNode() }

    fun screenWidthPx(): Int = resources.displayMetrics.widthPixels

    /** Classify the WhatsApp screen (chat / profile popup / search…). */
    fun whatsAppScreenState(contact: String): RecoveryLogic.WhatsAppScreen =
        RecoveryLogic.classifyWhatsApp(
            screenNodes(), contact, screenWidthPx(), screenHeightPx()
        )

    /** Top-of-screen labels for diagnosing a missed chat header. */
    fun headerDebugLine(): String =
        screenNodes().filter { it.top in 0..(screenHeightPx() * 0.30).toInt() }
            .mapNotNull { n ->
                val t = n.label.ifBlank { n.desc }
                if (t.isBlank()) null else "'${t.take(30)}'@${n.top}"
            }.distinct().take(8).joinToString(" ")

    /**
     * Tap [contact]'s chat row at its TEXT AREA (middle band of the
     * screen at the title's height) with a gesture — never the avatar
     * on the left, whose tap opens the profile-photo popup. Gesture
     * first because ACTION_CLICK on a mis-ranked node is exactly how
     * the popup happened; the wide row's ACTION_CLICK is the fallback.
     */
    /** Two distinct exact-name rows visible: tapping either is a guess. */
    fun hasAmbiguousChatRows(contact: String): Boolean {
        val candidates = RecoveryLogic.rankChatRowCandidates(
            screenNodes(), contact, screenWidthPx()
        )
        return RecoveryLogic.distinctExactRowBands(candidates) > 1
    }

    fun clickChatRowTextArea(contact: String, attempt: Int = 0): Boolean {
        val snaps = snapshot().filter { !it.password }
        val candidates = RecoveryLogic.rankChatRowCandidates(
            snaps.map { it.toScreenNode() }, contact, screenWidthPx()
        )
        if (candidates.isEmpty()) {
            LogBus.log("Chat row not found for '$contact' (avatar-only or absent)")
            return false
        }
        if (RecoveryLogic.distinctExactRowBands(candidates) > 1) {
            LogBus.log("Chat row '$contact' ambiguous: multiple exact rows")
            return false
        }
        val byKey = snaps.associateBy { it.toScreenNode() }
        for (candidate in candidates) {
            val snap = byKey[candidate] ?: continue
            if (!revalidate(snap.node)) continue
            // Bounds drift / recycled row guard: revalidate refreshed
            // the node, so compare its FRESH identity and bounds with
            // the snapshot. A list that scrolled or rebound the row to
            // another contact since the snapshot must not be tapped
            // at the stale point (that opens the wrong chat).
            val fresh = Rect()
            snap.node.getBoundsInScreen(fresh)
            val drift = kotlin.math.abs(fresh.centerY() - candidate.centerY)
            if (drift > maxOf(60, candidate.height / 2)) {
                LogBus.log("Chat row '$contact' drifted ${drift}px, skipping")
                markDirty()
                continue
            }
            if (!freshIdentityMatches(snap, contact, exact = true)) {
                LogBus.log("Chat row '$contact' identity changed, skipping")
                markDirty()
                continue
            }
            if (fresh.centerY() !in 0..(screenHeightPx() * 0.96).toInt()) {
                LogBus.log("Chat row '$contact' centre off-screen, skipping")
                continue
            }
            val freshCandidate = candidate.copy(
                top = fresh.top, bottom = fresh.bottom,
                left = fresh.left, right = fresh.right
            )
            val (x, y) = RecoveryLogic.chatRowTapPoint(
                freshCandidate, screenWidthPx(), attempt
            )
            LogBus.log(
                "Tap chat row text area '$contact' at (${x.toInt()},${y.toInt()})" +
                    " attempt $attempt"
            )
            if (tapAt(x, y)) return true
            // Gesture dispatch refused: ACTION_CLICK only on a wide
            // row, never on a small/avatar-like node.
            if (snap.clickable && snap.bounds.width() >= screenWidthPx() * 0.6 &&
                clickNodeInternal(snap.node, prevalidated = true)
            ) {
                markDirty()
                return true
            }
        }
        return false
    }

    /**
     * Tap the message/chat quick-action inside the WhatsApp profile
     * popup, if present. Returns false when the popup has no such
     * action (caller then presses Back and retries the row).
     */
    fun clickPopupMessageAction(): Boolean {
        val snaps = snapshot().filter { !it.password }
        val action = RecoveryLogic.popupMessageAction(
            snaps.map { it.toScreenNode() }, screenWidthPx()
        ) ?: return false
        val snap = snaps.associateBy { it.toScreenNode() }[action] ?: return false
        val ok = clickNodeInternal(snap.node, prevalidated = false)
        LogBus.log("Tap popup message action -> $ok")
        if (ok) markDirty()
        return ok
    }

    fun hasPopupMessageAction(): Boolean =
        RecoveryLogic.popupMessageAction(screenNodes(), screenWidthPx()) != null

    /** Classify the YouTube screen (playing / results / channel…). */
    fun youTubeScreenState(query: String): RecoveryLogic.YouTubeScreen =
        RecoveryLogic.classifyYouTube(screenNodes(), query)

    fun hasLatestSection(): Boolean =
        RecoveryLogic.latestSectionY(screenNodes()) != null

    fun hasViewChannel(): Boolean =
        RecoveryLogic.hasViewChannel(screenNodes())

    fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

    /** Latest shelf present but clipped at bottom: scroll first. */
    fun latestNeedsScroll(query: String): Boolean =
        RecoveryLogic.latestNeedsScroll(
            screenNodes(), query, screenWidthPx(), screenHeightPx()
        )

    /**
     * Tap the first video at/below [belowY]: title text area first
     * (gesture at the middle band, title height — lands on the card),
     * then wide clickable cards. Returns the tapped label or null.
     */
    fun clickFirstVideoBelow(belowY: Int, query: String): String? {
        val snaps = snapshot().filter { !it.password }
        val nodes = snaps.map { it.toScreenNode() }
        val byKey = snaps.associateBy { it.toScreenNode() }
        val dm = resources.displayMetrics
        val titles = RecoveryLogic.rankVideoTitleCandidates(
            nodes, query, dm.widthPixels, belowY, dm.heightPixels
        )
        for (title in titles) {
            val snap = byKey[title] ?: continue
            if (!revalidate(snap.node)) continue
            // Drift/rebind guard: tap the fresh bounds only if the
            // node still shows this title and has not moved a row.
            val fresh = Rect()
            snap.node.getBoundsInScreen(fresh)
            if (kotlin.math.abs(fresh.centerY() - title.centerY) >
                maxOf(60, title.height / 2) ||
                !freshIdentityMatches(snap, title.label, exact = true)
            ) {
                LogBus.log("Video title drifted/rebound, skipping")
                markDirty()
                continue
            }
            val (x, y) = RecoveryLogic.videoTapPoint(
                title.copy(top = fresh.top, bottom = fresh.bottom),
                dm.widthPixels
            )
            LogBus.log("Tap video title '${title.label.take(60)}' at (${x.toInt()},${y.toInt()})")
            if (tapAt(x, y)) return title.label
        }
        val cards = RecoveryLogic.rankVideoCardCandidates(
            nodes, query, dm.widthPixels, dm.heightPixels, belowY
        )
        for (card in cards) {
            val snap = byKey[card] ?: continue
            if (!revalidate(snap.node)) continue
            val fresh = Rect()
            snap.node.getBoundsInScreen(fresh)
            if (kotlin.math.abs(fresh.centerY() - card.centerY) >
                maxOf(60, card.height / 2)
            ) {
                LogBus.log("Video card drifted, skipping")
                markDirty()
                continue
            }
            val (x, y) = RecoveryLogic.videoTapPoint(
                card.copy(top = fresh.top, bottom = fresh.bottom),
                dm.widthPixels
            )
            LogBus.log("Tap video card '${card.label.take(60)}' at (${x.toInt()},${y.toInt()})")
            if (tapAt(x, y)) return card.label.ifEmpty { "video" }
            if (clickNodeInternal(snap.node, prevalidated = true)) {
                markDirty()
                return card.label.ifEmpty { "video" }
            }
        }
        LogBus.log("No video candidate below y=$belowY for '$query'")
        return null
    }

    /** Tap the first video under the "Latest from …" header. */
    fun clickLatestVideo(query: String): String? {
        val y = RecoveryLogic.latestSectionY(screenNodes()) ?: return null
        return clickFirstVideoBelow(y, query)
    }

    /** Public predicate wait for recovery verification loops. */
    fun waitUntil(
        timeoutMs: Long,
        shouldContinue: () -> Boolean = { true },
        predicate: () -> Boolean
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue, predicate)

    // ---------------------------------------------------------------- type

    /** First editable field on screen (optionally matching hint/description). */
    fun findEditable(hintContains: String? = null): AccessibilityNodeInfo? {
        val editables = snapshot().filter { it.editable && !it.password }
        if (hintContains != null) {
            val hint = normalizeKey(hintContains)
            editables.firstOrNull { snap ->
                snap.normLabel.contains(hint) || snap.normDesc.contains(hint) ||
                    snap.normResourceId.contains(hint) ||
                    snap.node.hintText?.toString()
                        ?.let { normalizeKey(it).contains(hint) } == true
            }?.takeIf { revalidate(it.node) }?.let { return it.node }
            // A hint was given and nothing matches it: fail, do not
            // fall back to any field. The fallback typed into the
            // wrong box (search instead of message); callers that
            // truly accept any field call again with no hint.
            return null
        }
        editables.firstOrNull { it.node.isFocused && revalidate(it.node) }
            ?.let { return it.node }
        return editables
            .sortedByDescending { it.area }
            .firstOrNull { revalidate(it.node) }?.node
    }

    /**
     * ACTION_SET_TEXT, then read back and verify; on mismatch fall back
     * to clipboard paste (previous clipboard restored afterwards so the
     * typed text does not linger there). Password fields are refused.
     */
    fun setText(node: AccessibilityNodeInfo, text: String): Boolean =
        setTextInternal(node, text, prevalidated = false)

    private fun setTextInternal(
        node: AccessibilityNodeInfo,
        text: String,
        prevalidated: Boolean
    ): Boolean {
        if (node.isPassword) {
            LogBus.log("Refusing to type into a password field")
            return false
        }
        if (!prevalidated && !revalidate(node)) return false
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
                // Exact (trimmed) only: "contains" would bless a paste
                // that appended to an old draft, sending both texts.
                actual.trim() == expected.trim()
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
        // findEditable just revalidated this field; don't refresh again.
        return setTextInternal(field, text, prevalidated = true)
    }

    /**
     * Editable field whose hint/label/description/resource-id matches
     * one of [hints] — with NO fallback to "any editable field".
     * The fallback in [findEditable] is what typed a WhatsApp message
     * into the still-focused search box when the chat had not opened:
     * a hinted type must fail rather than land in the wrong field.
     */
    fun findEditableStrict(hints: List<String>): AccessibilityNodeInfo? {
        val wanted = hints.map { normalizeKey(it) }.filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return null
        val matches = snapshot().filter { snap ->
            snap.editable && !snap.password && wanted.any { hint ->
                snap.normLabel.contains(hint) || snap.normDesc.contains(hint) ||
                    snap.normResourceId.contains(hint) ||
                    snap.node.hintText?.toString()
                        ?.let { normalizeKey(it).contains(hint) } == true
            }
        }
        // Focused first (the field the app just opened), then largest.
        return matches.sortedWith(
            compareByDescending<NodeSnapshot> { it.node.isFocused }
                .thenByDescending { it.area }
        ).firstOrNull { revalidate(it.node) }?.node
    }

    fun hasEditableStrict(hints: List<String>): Boolean =
        findEditableStrict(hints) != null

    /**
     * Current text of a strict-hint field (e.g. the WhatsApp draft),
     * or null if the field is absent. Hint text counts as empty.
     * Used after a confirmation to check the draft survived the
     * user switching apps before tapping Send.
     */
    fun draftTextStrict(hints: List<String>): String? {
        val field = findEditableStrict(hints) ?: return null
        val text = field.text?.toString().orEmpty()
        val hint = field.hintText?.toString().orEmpty()
        return if (text == hint) "" else text
    }

    fun waitForEditableStrict(
        hints: List<String>,
        timeoutMs: Long = 3000,
        shouldContinue: () -> Boolean = { true }
    ): Boolean = waitForPredicate(timeoutMs, shouldContinue) {
        findEditableStrict(hints) != null
    }

    /**
     * Type only into a [hints]-matching field; false if none exists.
     * Retries with a FRESH node each time (log 19 Dec 10:10: search
     * field found, Type 'SanRemes' -> false, twice — the node from
     * just after tapping Search is stale / not yet focused, and
     * verify on that stale node fails even when text lands).
     * Attempt 2+ taps the field first and lets it settle; success is
     * verified on a freshly found field, not the stale node.
     */
    fun typeIntoFieldStrict(text: String, hints: List<String>): Boolean {
        for (attempt in 0..2) {
            val field = findEditableStrict(hints) ?: run {
                if (attempt == 2) {
                    LogBus.log(
                        "No strict text field for hints: ${hints.joinToString()}"
                    )
                }
                return false
            }
            if (attempt > 0) {
                field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                try { Thread.sleep(300) } catch (_: InterruptedException) { }
                markDirty()
            }
            val fresh = if (attempt > 0) {
                findEditableStrict(hints) ?: field
            } else field
            if (setTextInternal(fresh, text, prevalidated = true)) {
                return true
            }
            // Text may have landed despite stale-node verify failing.
            val landed = draftTextStrict(hints)
            if (landed != null && landed.trim() == text.trim()) {
                LogBus.log("Type '${text.take(40)}' verified on fresh field")
                markDirty()
                return true
            }
            markDirty()
        }
        return false
    }

    /**
     * IME enter/search action on a strict-hint field (API 30+), e.g.
     * submitting a YouTube search without tapping a suggestion.
     */
    fun imeEnterStrict(hints: List<String>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val field = findEditableStrict(hints) ?: return false
        val ok = field.performAction(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
        )
        LogBus.log("IME enter -> $ok")
        if (ok) markDirty()
        return ok
    }

    /**
     * Tap the first video-like row on screen (YouTube channel Videos
     * tab / search results): a wide clickable node with a real title,
     * preferring labels with views/age/duration, topmost first.
     * Navigation tabs, buttons and the channel header are excluded.
     * Returns the tapped label, or null if nothing video-like exists.
     */
    fun clickFirstVideo(query: String = ""): String? =
        clickFirstVideoBelow(0, query)

    // -------------------------------------------------------------- scroll

    /**
     * ACTION_SCROLL_FORWARD/BACKWARD on the largest scrollable that
     * accepts it (nested lists: the outer one may already be at its
     * end), gesture swipe only if no scrollable accepts the action.
     */
    private fun scroll(action: Int): Boolean {
        val candidates = snapshot().filter { it.scrollable }
            .sortedByDescending { it.area }
        for (snap in candidates) {
            if (revalidate(snap.node) && snap.node.performAction(action)) {
                markDirty()
                return true
            }
        }
        // Scrollable nodes exist but all refused the action: that is
        // end-of-list, not a cue for a blind swipe (which can seek a
        // video, pull-to-refresh, or hit a button) and which always
        // "succeeds", defeating scrollUntil's end detection. Gesture
        // only when nothing claims to be scrollable (custom views).
        if (candidates.isNotEmpty()) return false
        val dm = resources.displayMetrics
        return if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            swipe(dm.widthPixels / 2f, dm.heightPixels * 0.75f, dm.widthPixels / 2f, dm.heightPixels * 0.3f, 280)
        } else {
            swipe(dm.widthPixels / 2f, dm.heightPixels * 0.3f, dm.widthPixels / 2f, dm.heightPixels * 0.75f, 280)
        }
    }

    fun scrollForward(): Boolean = scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)

    /**
     * Aggressive vertical page scroll: a real swipe gesture.
     * ACTION_SCROLL_FORWARD on YouTube results can land on the
     * horizontal "Latest" shelf and scroll it sideways, leaving the
     * sponsored card on top and the video clipped at the bottom
     * edge (screenshot 19 Dec). A vertical swipe always moves the
     * page; ACTION_SCROLL is only the fallback if dispatch fails.
     */
    fun scrollPageDown(): Boolean {
        val dm = resources.displayMetrics
        val ok = swipe(
            dm.widthPixels * 0.5f, dm.heightPixels * 0.82f,
            dm.widthPixels * 0.5f, dm.heightPixels * 0.32f, 350
        )
        LogBus.log("Scroll page down gesture -> $ok")
        return if (ok) true else scrollForward()
    }

    /** Visible YouTube @handle for channel deep-linking, or null. */
    fun youtubeHandle(): String? =
        RecoveryLogic.youtubeHandle(screenNodes())

    fun scrollBackward(): Boolean = scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)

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
            waitForSettle(timeoutMs = 1200, quietMs = 100)
            if (!moved && screenSignature() == signature) {
                LogBus.log("scrollUntil '$text': cannot scroll further, end reached")
                return findNode(text) != null
            }
        }
        return false
    }

    private fun screenSignature(): Int {
        val snaps = snapshot()
        var hash = snaps.size
        for (snap in snaps) {
            hash = hash * 31 + snap.normLabel.hashCode()
            hash = hash * 31 + snap.normDesc.hashCode()
            // Bounds too: a list of identically-labelled rows still
            // changes signature while it is actually moving, so a
            // repeat really means end-of-list.
            hash = hash * 31 + snap.bounds.top
        }
        return hash
    }

    // ------------------------------------------------------------- gesture

    /** 60 ms gesture tap — long enough to register, short enough to feel instant. */
    fun tapAt(x: Float, y: Float): Boolean {
        // Refuse off-screen points (stale bounds of a half-scrolled
        // row): dispatch would report success and tap nothing — or
        // whatever system UI sits at the edge.
        val dm = resources.displayMetrics
        if (x < 0 || y < 0 || x > dm.widthPixels || y > dm.heightPixels) {
            LogBus.log("Tap refused off-screen (${x.toInt()},${y.toInt()})")
            return false
        }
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

    fun back(): Boolean {
        val ok = performGlobalAction(GLOBAL_ACTION_BACK)
        LogBus.log("Back -> $ok")
        if (ok) markDirty()
        return ok
    }
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null

        private const val DEBOUNCE_MS = 50L
        private const val MAX_DEBOUNCE_WAIT_MS = 120L
        private const val TAP_MS = 60L
        private const val MAX_DEPTH = 40
        private const val MAX_VISITED = 1500
        private const val MAX_SNAPSHOTS = 500
        const val PASSWORD_PLACEHOLDER = "[password field]"

        private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        private val WHITESPACE = Regex("\\s+")

        /** Lowercase, punctuation-free, single-spaced key for indexing. */
        fun normalizeKey(s: String): String = s.lowercase()
            .replace(NON_WORD, " ")
            .replace(WHITESPACE, " ")
            .trim()
    }
}
