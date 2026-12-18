package com.santhosh.phoneagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Macro cache: (package, screenHash, label) -> bounds.
 *
 * Once the agent has successfully located a labelled element on a
 * given screen of a given app (fuzzy Set-of-Marks match or a vision
 * pick), the next visit to the same screen can tap it directly —
 * no tree search, no screenshot, no model call.
 *
 * Safety rules (this is a blind tap, so it is deliberately strict):
 *  - Lookup is exact on the normalised label. No fuzzy macro taps.
 *  - The screen hash covers the set of visible labels/resource-ids,
 *    so a different screen (or a materially changed one) misses.
 *  - Entries expire after [TTL_MS] and the cache is LRU-capped.
 *  - The caller must still sanity-check the bounds against the live
 *    snapshot before tapping (see VisionFallback.tryMacroTap); a
 *    stale entry that fails that check is evicted, never tapped.
 *
 * Persistence: SharedPreferences JSON, local only. Labels and bounds
 * only — never typed text, never password-field content (password
 * nodes are excluded upstream and refused here by label check).
 * Pure logic (hashing, keying, LRU) has no Android dependency beyond
 * persistence, so it is JVM-testable (tests/VisionMacroTest.kt).
 */
object MacroCache {

    /** Android-free bounds so the cache logic runs in plain JVM tests. */
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        fun isSane(screenW: Int, screenH: Int): Boolean =
            width >= 8 && height >= 8 &&
                left >= -width / 2 && top >= -height / 2 &&
                right <= screenW + width / 2 && bottom <= screenH + height / 2 &&
                centerX in 0..screenW && centerY in 0..screenH
    }

    data class Entry(
        val pkg: String,
        val screenHash: String,
        val label: String,          // normalised
        val bounds: Bounds,
        var hits: Int = 0,
        var lastUsedMs: Long = 0L,
        val createdMs: Long = 0L
    )

    const val MAX_ENTRIES = 200
    const val TTL_MS = 30L * 24 * 60 * 60 * 1000   // 30 days

    // Access-ordered map = LRU. All access synchronised on `this`.
    private val entries = LinkedHashMap<String, Entry>(64, 0.75f, true)
    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false

    private fun key(pkg: String, screenHash: String, label: String): String =
        "$pkg|$screenHash|${normalizeLabel(label)}"

    /** Same normalisation family as the accessibility index. */
    fun normalizeLabel(s: String): String = s.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * Stable hash of a screen's identity: the sorted set of visible
     * labels + resource-ids. Bounds are deliberately excluded (minor
     * layout shifts should not bust the cache; the bounds sanity
     * check at tap time covers real moves). Volatile-looking tokens
     * (pure numbers, times, counts) are dropped so a clock/badge
     * change does not change the screen identity.
     */
    fun screenHash(labelsAndIds: Collection<String>): String {
        val tokens = labelsAndIds
            .map { normalizeLabel(it) }
            .filter { it.isNotEmpty() && !it.all { c -> c.isDigit() || c == ' ' } }
            .toSortedSet()
        // FNV-1a 64-bit: stable across runs/processes, no dependency.
        var hash = -3750763034362895579L            // offset basis
        val prime = 1099511628211L
        for (token in tokens) {
            for (c in token) {
                hash = hash xor c.code.toLong()
                hash *= prime
            }
            hash = hash xor 0xFFL
            hash *= prime
        }
        return java.lang.Long.toHexString(hash)
    }

    /** Call once with any Context (the accessibility service works). */
    @Synchronized
    fun init(ctx: Context) {
        if (loaded) return
        appContext = ctx.applicationContext
        loadLocked()
        loaded = true
    }

    @Synchronized
    fun lookup(pkg: String, screenHash: String, label: String, nowMs: Long = System.currentTimeMillis()): Entry? {
        if (pkg.isEmpty() || screenHash.isEmpty()) return null
        val k = key(pkg, screenHash, label)
        val entry = entries[k] ?: return null
        if (nowMs - entry.createdMs > TTL_MS) {
            entries.remove(k)
            saveLocked()
            return null
        }
        entry.hits++
        entry.lastUsedMs = nowMs
        return entry
    }

    @Synchronized
    fun learn(
        pkg: String,
        screenHash: String,
        label: String,
        bounds: Bounds,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val normalised = normalizeLabel(label)
        if (pkg.isEmpty() || screenHash.isEmpty() || normalised.isEmpty()) return false
        // Word-level check: "shopping" must not trip the "pin" rule.
        val words = normalised.split(' ').toSet()
        if ("password" in words || "otp" in words || "pin" in words) return false
        if (bounds.width < 8 || bounds.height < 8) return false
        val k = key(pkg, screenHash, normalised)
        val existing = entries[k]
        entries[k] = Entry(
            pkg = pkg,
            screenHash = screenHash,
            label = normalised,
            bounds = bounds,
            hits = existing?.hits ?: 0,
            lastUsedMs = nowMs,
            createdMs = existing?.createdMs ?: nowMs
        )
        while (entries.size > MAX_ENTRIES) {
            // Eldest in access order = least recently used.
            entries.remove(entries.keys.first())
        }
        saveLocked()
        return true
    }

    @Synchronized
    fun evict(pkg: String, screenHash: String, label: String) {
        if (entries.remove(key(pkg, screenHash, label)) != null) saveLocked()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        saveLocked()
    }

    @Synchronized
    fun size(): Int = entries.size

    /** Test/diagnostic view; does not affect LRU order. */
    @Synchronized
    fun snapshotEntries(): List<Entry> = entries.values.toList()

    // -------------------------------------------------------- persistence

    private fun prefs() = appContext?.getSharedPreferences("machi_macro_cache", Context.MODE_PRIVATE)

    private fun loadLocked() {
        val raw = try {
            prefs()?.getString("entries", null)
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val arr = JSONArray(raw)
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val created = o.optLong("created", now)
                if (now - created > TTL_MS) continue
                val b = o.optJSONArray("bounds") ?: continue
                if (b.length() != 4) continue
                val entry = Entry(
                    pkg = o.optString("pkg"),
                    screenHash = o.optString("hash"),
                    label = o.optString("label"),
                    bounds = Bounds(b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3)),
                    hits = o.optInt("hits"),
                    lastUsedMs = o.optLong("used", created),
                    createdMs = created
                )
                if (entry.pkg.isNotEmpty() && entry.label.isNotEmpty()) {
                    entries[key(entry.pkg, entry.screenHash, entry.label)] = entry
                }
            }
            while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        } catch (_: Exception) {
            // Corrupt cache is disposable: start empty, never crash.
            entries.clear()
        }
    }

    private fun saveLocked() {
        val p = prefs() ?: return
        try {
            val arr = JSONArray()
            for (e in entries.values) {
                arr.put(
                    JSONObject()
                        .put("pkg", e.pkg)
                        .put("hash", e.screenHash)
                        .put("label", e.label)
                        .put(
                            "bounds",
                            JSONArray()
                                .put(e.bounds.left).put(e.bounds.top)
                                .put(e.bounds.right).put(e.bounds.bottom)
                        )
                        .put("hits", e.hits)
                        .put("used", e.lastUsedMs)
                        .put("created", e.createdMs)
                )
            }
            p.edit().putString("entries", arr.toString()).apply()
        } catch (_: Exception) {
            // Persistence is best-effort; in-memory cache still works.
        }
    }
}

/**
 * Parses an LLM/VLM Set-of-Marks answer. Accepts a bare number,
 * JSON like {"mark": 7} / {"index": 7}, or a number embedded in a
 * short sentence. Returns null for "none"/0/out-of-range/garbage —
 * the caller must never tap on an unparseable answer.
 */
object VisionPickParser {
    fun parse(answer: String?, markCount: Int): Int? {
        if (answer.isNullOrBlank() || markCount <= 0) return null
        val text = answer.trim()
        val json = Regex("\"(?:mark|index|number)\"\\s*:\\s*(\\d+)").find(text)
        val candidate = json?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("\\b(\\d{1,3})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        return candidate.takeIf { it in 1..markCount }
    }
}
