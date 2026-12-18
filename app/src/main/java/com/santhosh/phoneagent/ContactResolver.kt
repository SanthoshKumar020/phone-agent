package com.santhosh.phoneagent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

typealias ContactCandidate = ContactResolver.ContactCandidate

/**
 * Contact name resolution for Tanglish voice input.
 *
 * [ContactResolver] is pure (no Android types) so it can be unit-tested
 * on the JVM: normalization, Tamil/Tanglish phonetic folding and fuzzy
 * scoring, plus the decision policy:
 *  - AUTO  best score >= 0.86 and clearly ahead of the runner-up
 *  - ASK   a plausible match exists but it is close/ambiguous — the
 *          engine must ask the user to choose by voice, never guess
 *  - NONE  nothing plausible; caller falls back to the raw spoken name
 *
 * [DeviceContacts] is the thin Android side: one READ_CONTACTS query,
 * ranked in memory (phonetic variants would never match a SQL LIKE).
 */
object ContactResolver {

    data class ContactCandidate(
        val id: Long,
        val displayName: String,
        val phone: String? = null,
        val lookupKey: String? = null
    )

    data class ScoredContact(
        val candidate: ContactCandidate,
        val score: Double,
        val reason: String
    )

    enum class Decision { AUTO, ASK, NONE }

    data class Resolution(
        val decision: Decision,
        val best: ScoredContact?,
        val alternatives: List<ScoredContact>
    )

    private val honorifics = setOf(
        "anna", "akka", "sir", "madam", "machi", "bro", "thambi", "thangachi",
        "uncle", "aunty", "auntie", "mr", "mrs", "ms", "dr"
    )

    /** Lowercase, strip accents/punctuation/honorifics, single-space. */
    fun normalize(name: String): String {
        val noAccents = Normalizer.normalize(name, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        val cleaned = noAccents.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val allTokens = cleaned.split(" ").filter { it.isNotEmpty() }
        val tokens = allTokens.filter { it !in honorifics }
        // A contact actually named "Anna"/"Machi" must stay reachable:
        // stripping honorifics may never erase the whole name.
        return (tokens.ifEmpty { allTokens }).joinToString(" ")
    }

    /**
     * Tanglish spelling-variant folding: Arun/Aarun, Sopna/Sobna,
     * Karthik/Kaarthik, Vijay/Vijai, Shobika/Sobika, Priya/Priyaa…
     */
    fun phoneticFold(normalized: String): String {
        var s = " $normalized "
        // Multi-letter sounds first, longest before shorter.
        s = s.replace("zh", "l")
            .replace("ph", "f")
            .replace("bh", "b").replace("dh", "d").replace("gh", "g")
            .replace("kh", "k").replace("th", "t").replace("ch", "c")
            .replace("sh", "s").replace("ng", "n")
        // Long vowels and diphthongs collapse to their short forms.
        s = s.replace("aa", "a").replace("ee", "i").replace("oo", "u")
            .replace("ai", "ay").replace("ei", "ay").replace("au", "av")
        // Voicing / letter swaps common in Tanglish typing. Tamil
        // transliteration freely swaps p/b, t/d, k/g, c/j (Sopna/Sobna).
        s = s.replace('z', 's').replace('w', 'v').replace('q', 'k')
            .replace('p', 'b').replace('t', 'd').replace('k', 'g').replace('c', 'j')
        // Collapse doubled letters (Karthikk -> Karthik after th->t etc.).
        s = s.replace(Regex("(.)\\1+"), "$1")
        return s.trim().replace(Regex("\\s+"), " ")
    }

    /** Coarse phonetic key: first letter + consonant skeleton per token. */
    fun phoneticKey(name: String): String =
        phoneticFold(normalize(name)).split(" ")
            .filter { it.isNotEmpty() }
            .joinToString(" ") { token ->
                if (token.length <= 2) token
                else token[0] + token.drop(1).filter { it !in "aeiouy" }
            }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }

    /** 0..1 edit similarity of two already-normalized strings. */
    fun editSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val dist = levenshtein(a, b)
        return 1.0 - dist.toDouble() / max(a.length, b.length).toDouble()
    }

    private fun tokenScore(queryToken: String, nameToken: String): Double {
        if (queryToken == nameToken) return 1.0
        // Initials: "s" matches "santhosh".
        if (queryToken.length == 1 && nameToken.startsWith(queryToken)) return 0.85
        if (nameToken.length == 1 && queryToken.startsWith(nameToken)) return 0.85
        var score = editSimilarity(queryToken, nameToken)
        if (phoneticKey(queryToken) == phoneticKey(nameToken)) score = max(score, 0.92)
        if (nameToken.startsWith(queryToken) || queryToken.startsWith(nameToken)) {
            score = max(score, 0.88)
        }
        return score
    }

    /**
     * 0..1 match score of a spoken [query] against a contact [name].
     * Takes the best of whole-string, phonetic and token-aligned views
     * so word order ("Arun S" vs "S Arun") does not hurt.
     */
    fun score(query: String, name: String): Double {
        val q = normalize(query)
        val n = normalize(name)
        if (q.isEmpty() || n.isEmpty()) return 0.0
        if (q == n) return 1.0

        var best = editSimilarity(q, n)
        var reasonBoost = 0.0

        val qFold = phoneticFold(q)
        val nFold = phoneticFold(n)
        if (qFold == nFold) best = max(best, 0.97)
        else best = max(best, editSimilarity(qFold, nFold) * 0.98)

        if (phoneticKey(q) == phoneticKey(n)) best = max(best, 0.93)

        // Token-aligned: each query token vs its best name token.
        val qTokens = q.split(" ")
        val nTokens = n.split(" ")
        if (qTokens.toSet() == nTokens.toSet()) {
            best = max(best, 0.98)
        } else {
            val avg = qTokens.map { qt -> nTokens.maxOf { nt -> tokenScore(qt, nt) } }
                .average()
            // A single spoken first name matching one token of a longer
            // contact name is a strong (but not certain) signal.
            val singleTokenMatch = qTokens.size == 1 && nTokens.size > 1
            best = max(best, if (singleTokenMatch) avg * 0.94 else avg * 0.99)
        }

        // Prefix boost only for a real prefix (>= 3 chars): a truncated
        // "A"/"Ar" from STT must ASK, never AUTO-pick the sole Ar* name.
        if (min(q.length, n.length) >= 3 &&
            (n.startsWith(q) || q.startsWith(n))) reasonBoost = 0.90
        return min(1.0, max(best, reasonBoost))
    }

    private fun reasonFor(query: String, name: String, score: Double): String {
        val q = normalize(query); val n = normalize(name)
        return when {
            q == n -> "exact"
            phoneticFold(q) == phoneticFold(n) -> "phonetic spelling variant"
            phoneticKey(q) == phoneticKey(n) -> "sounds the same"
            q.split(" ").toSet() == n.split(" ").toSet() -> "same words, other order"
            score >= 0.85 -> "very close spelling"
            score >= 0.62 -> "possible match"
            else -> "weak match"
        }
    }

    /** Last-10-digits phone key: +91 98765… and 98765… are one number. */
    fun phoneKey(phone: String?): String =
        phone?.filter { it.isDigit() }?.takeLast(10).orEmpty()

    /** Rank [candidates] for [query], best first, capped at [limit]. */
    fun rank(
        query: String,
        candidates: List<ContactCandidate>,
        limit: Int = 5
    ): List<ScoredContact> {
        // Dedup by contact + number, not contact alone: dropping a
        // second number here silently auto-picks whichever number the
        // cursor happened to return first.
        val seen = HashSet<String>()
        return candidates
            .filter {
                it.displayName.isNotBlank() &&
                    seen.add("${it.id}|${phoneKey(it.phone)}")
            }
            .map { c ->
                val s = score(query, c.displayName)
                ScoredContact(c, s, reasonFor(query, c.displayName, s))
            }
            .filter { it.score >= 0.45 }
            .sortedWith(
                compareByDescending<ScoredContact> { it.score }
                    .thenBy { it.candidate.displayName.lowercase() }
            )
            .take(limit)
    }

    /**
     * Decision policy. Two different contacts with the same normalized
     * name always ASK, however exact the match — messaging the wrong
     * person is worse than one extra question.
     */
    fun decide(ranked: List<ScoredContact>): Resolution {
        val best = ranked.firstOrNull()
            ?: return Resolution(Decision.NONE, null, emptyList())
        if (best.score < 0.62) return Resolution(Decision.NONE, best, ranked)
        // Margin is measured against the best OTHER person; extra
        // numbers of the same contact are handled separately below.
        val second = ranked.firstOrNull { it.candidate.id != best.candidate.id }
        val sameNameTie = second != null &&
            normalize(second.candidate.displayName) == normalize(best.candidate.displayName)
        // Same contact, two genuinely different numbers: which number
        // to call/message is the user's call, never cursor order.
        val multiNumber = ranked.any {
            it.candidate.id == best.candidate.id &&
                phoneKey(it.candidate.phone).isNotEmpty() &&
                phoneKey(it.candidate.phone) != phoneKey(best.candidate.phone)
        }
        val clearMargin = second == null || second.score < 0.70 ||
            best.score - second.score >= 0.08
        return if (best.score >= 0.86 && clearMargin && !sameNameTie &&
            !multiNumber) {
            Resolution(Decision.AUTO, best, ranked)
        } else {
            Resolution(Decision.ASK, best, ranked)
        }
    }

    fun resolve(query: String, candidates: List<ContactCandidate>): Resolution =
        decide(rank(query, candidates))
}

/** Android side: read phone contacts once, rank with [ContactResolver]. */
object DeviceContacts {

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * All contacts that have a phone number (capped), one row per
     * contact id + number. Empty when permission is missing — the
     * caller then falls back to the raw spoken name.
     */
    fun loadCandidates(ctx: Context, cap: Int = 2000): List<ContactCandidate> {
        if (!hasPermission(ctx)) return emptyList()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY
        )
        val out = ArrayList<ContactCandidate>()
        val seen = HashSet<String>()
        try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(projection[0])
                val nameIdx = cursor.getColumnIndex(projection[1])
                val numberIdx = cursor.getColumnIndex(projection[2])
                val lookupIdx = cursor.getColumnIndex(projection[3])
                while (cursor.moveToNext() && out.size < cap) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    if (name.isEmpty()) continue
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else name.hashCode().toLong()
                    val number = if (numberIdx >= 0) cursor.getString(numberIdx)?.trim() else null
                    if (!seen.add("$id|${number.orEmpty()}")) continue
                    out.add(
                        ContactCandidate(
                            id = id,
                            displayName = name,
                            phone = number?.takeIf { it.isNotEmpty() },
                            lookupKey = if (lookupIdx >= 0) cursor.getString(lookupIdx) else null
                        )
                    )
                }
            }
        } catch (e: Exception) {
            LogBus.log("Contacts query failed: ${e.message}")
            return emptyList()
        }
        return out
    }

    fun resolve(ctx: Context, query: String): ContactResolver.Resolution =
        ContactResolver.resolve(query, loadCandidates(ctx))
}
