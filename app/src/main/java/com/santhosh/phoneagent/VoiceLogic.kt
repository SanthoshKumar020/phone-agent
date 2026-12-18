package com.santhosh.phoneagent

/**
 * Pure-Kotlin voice logic: mic/floor FSM (single owner), barge-in stop
 * detection, early intent commit from streaming partials, wake-phrase
 * extraction. No Android imports on purpose — unit-testable on a JVM
 * (see tests/WakeVoiceTest.kt) and shared by VoiceManager/WakeWordManager.
 *
 * Why a floor FSM at all: MainActivity, MachiService and OverlayService
 * each construct their own VoiceManager, so "one recognizer per manager"
 * never meant one mic owner. MachiMic below is the process-wide arbiter:
 * exactly one owner holds the mic/floor, preemption cancels the previous
 * session instead of letting two SpeechRecognizers fight (the classic
 * ERROR_RECOGNIZER_BUSY / clipped-speech failure).
 */

enum class MicOwner { NONE, WAKE, LISTEN, SPEAK, BARGE_IN }

enum class MicState { IDLE, WAKE_LISTENING, LISTENING, SPEAKING, BARGE_IN_LISTENING }

fun MicOwner.toState(): MicState = when (this) {
    MicOwner.NONE -> MicState.IDLE
    MicOwner.WAKE -> MicState.WAKE_LISTENING
    MicOwner.LISTEN -> MicState.LISTENING
    MicOwner.SPEAK -> MicState.SPEAKING
    MicOwner.BARGE_IN -> MicState.BARGE_IN_LISTENING
}

/**
 * Single-owner mic/floor arbiter with turn IDs.
 *
 * Preemption rules (higher wins, previous session is cancelled):
 *  - LISTEN (a real command / confirmation) preempts WAKE and BARGE_IN.
 *  - BARGE_IN (stop-phrase listener during TTS) preempts WAKE only;
 *    it never steals from LISTEN or SPEAK — it runs *for* SPEAK.
 *  - SPEAK preempts WAKE (own TTS would self-trigger the wake loop)
 *    but not LISTEN (user mid-command outranks a spoken reply;
 *    caller must stopListening() first if it really wants the floor).
 *  - WAKE preempts nobody. It is the lowest-priority tenant and
 *    resumes when the mic frees (see onFreed).
 * Same-owner re-acquire always succeeds (new session replaces old).
 */
class MicFsm {
    @Volatile var owner: MicOwner = MicOwner.NONE
        private set
    @Volatile var turnId: Long = 0L
        private set
    private var canceller: (() -> Unit)? = null

    /** Fired (outside the lock) whenever the mic becomes free. */
    @Volatile var onFreed: (() -> Unit)? = null
    /** Fired on every ownership change, for status UI / logging. */
    @Volatile var onChange: ((MicOwner, MicOwner) -> Unit)? = null

    val state: MicState get() = owner.toState()
    fun isCurrent(id: Long): Boolean = id == turnId

    private fun canPreempt(new: MicOwner, current: MicOwner): Boolean = when {
        current == MicOwner.NONE || new == current -> true
        new == MicOwner.LISTEN -> current == MicOwner.WAKE || current == MicOwner.BARGE_IN
        new == MicOwner.BARGE_IN -> current == MicOwner.WAKE
        new == MicOwner.SPEAK -> current == MicOwner.WAKE || current == MicOwner.BARGE_IN
        else -> false // WAKE preempts nobody
    }

    /**
     * Try to take the mic. Returns the new turnId, or -1 if a
     * higher-priority owner holds it. [cancel] is invoked if a later
     * preemption takes the mic away from this session; it must be
     * cheap and must not call back into acquire() synchronously.
     */
    fun acquire(newOwner: MicOwner, cancel: (() -> Unit)? = null): Long {
        var toCancel: (() -> Unit)? = null
        var prev = MicOwner.NONE
        val id: Long
        synchronized(this) {
            if (!canPreempt(newOwner, owner)) return -1L
            prev = owner
            if (prev != MicOwner.NONE && prev != newOwner) toCancel = canceller
            if (prev == newOwner) toCancel = canceller // replace own session
            owner = newOwner
            canceller = cancel
            turnId++
            id = turnId
        }
        // Cancel outside the lock: the old session's teardown may
        // legitimately call release() (which then no-ops, stale turn).
        try { toCancel?.invoke() } catch (_: Exception) {}
        if (prev != newOwner) onChange?.invoke(prev, newOwner)
        return id
    }

    /** Release only if [id] is still the live turn (stale-safe). */
    fun release(id: Long): Boolean {
        var freed = false
        var prev = MicOwner.NONE
        synchronized(this) {
            if (id != turnId || owner == MicOwner.NONE) return false
            prev = owner
            owner = MicOwner.NONE
            canceller = null
            freed = true
        }
        if (freed) {
            onChange?.invoke(prev, MicOwner.NONE)
            try { onFreed?.invoke() } catch (_: Exception) {}
        }
        return freed
    }

    /** Force-release whoever holds the mic (Stop button / shutdown). */
    fun forceRelease() {
        var toCancel: (() -> Unit)? = null
        var prev = MicOwner.NONE
        synchronized(this) {
            prev = owner
            toCancel = canceller
            owner = MicOwner.NONE
            canceller = null
            turnId++ // invalidate every outstanding callback
        }
        try { toCancel?.invoke() } catch (_: Exception) {}
        if (prev != MicOwner.NONE) {
            onChange?.invoke(prev, MicOwner.NONE)
            try { onFreed?.invoke() } catch (_: Exception) {}
        }
    }
}

/** Process-wide mic arbiter shared by every VoiceManager instance. */
object MachiMic {
    val fsm = MicFsm()
}

/** Shared text normalisation for voice matching (Tanglish + Tamil script). */
object VoiceText {
    fun norm(s: String): String = s.lowercase()
        .replace(Regex("[.,!?;:'\"()]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/**
 * Barge-in stop detection from a streaming partial while TTS speaks.
 *
 * Hard constraint, stated plainly: with Android SpeechRecognizer there
 * is no guaranteed AEC path, so the mic hears our own TTS. Two guards
 * keep that from self-interrupting:
 *  1. Strong phrases ("machi stop", "stop machi", "machi vendam"…)
 *     always count — our own replies never say them.
 *  2. Bare stop words ("stop", "vendam", "niruthu"…) count only as the
 *     *entire* partial AND only if that word is not in the text being
 *     spoken (the confirmation prompt literally says "vendaam na illa
 *     sollu" — hearing ourselves say it must not cancel ourselves).
 */
object BargeInDetector {
    private val strong = listOf(
        "machi stop", "stop machi", "machi vendam", "vendam machi",
        "machi vendaam", "vendaam machi", "machi niruthu", "niruthu machi",
        "machi illa", "illa machi",
        "மச்சி நிறுத்து", "நிறுத்து மச்சி"
    )
    private val bare = setOf(
        "stop", "vendam", "vendaam", "niruthu", "niruthidu", "cancel",
        // "illa"/"don't" as the whole partial = no. Echo guard below
        // still protects us: the confirm prompt itself says "illa",
        // and hearing ourselves say it must not cancel ourselves.
        "illa", "don t", "dont", "never mind",
        "வேண்டாம்", "நிறுத்து"
    )

    fun isStop(partial: String, spokenText: String): Boolean {
        val p = VoiceText.norm(partial)
        if (p.isEmpty()) return false
        if (strong.any { p.contains(it) }) return true
        if (p in bare) {
            val spokenTokens = VoiceText.norm(spokenText).split(" ").toSet()
            // Tamil-script bare words: norm() keeps them; spoken Tanglish
            // prompts won't contain them, so they pass this guard.
            return p !in spokenTokens
        }
        return false
    }
}

/**
 * Early intent commit: decide, from a streaming partial, whether the
 * utterance is already a *complete, unambiguous* command so listening
 * can end ~one endpoint-silence (~400–600ms) early.
 *
 * Deliberately a whitelist, not "parser returned non-Unknown":
 *  - Slot-filling commands (WhatsApp message, Zomato dish, ChatGPT
 *    question, type/search/share text, call contact, reminder) are
 *    NEVER committed from a partial — the slot may still be coming.
 *  - Bare words are never committed: a confirmation "aama" parses as
 *    OpenApp("aama") in CommandParser, and committing that would be
 *    a live bug, not a speedup.
 *  - Open-app commits only on the closed form "<app> open pannu" /
 *    "open <app>" with a known-complete verb ending, and only after
 *    the partial is stable (caller enforces stability; see
 *    VoiceManager: same partial twice, or unchanged for 350ms).
 */
object EarlyCommit {
    private val completePatterns = listOf(
        Regex("^(machi )?(scroll pannu|scroll down|scroll up|keela scroll|mela scroll|keezha po)$"),
        Regex("^(machi )?(back po|back|pinnaadi po|pinnadi po|home po|home screen)$"),
        Regex("^(machi )?(stop|vendam|vendaam|niruthu|cancel pannu|machi stop|stop machi)$"),
        Regex("^(machi )?(screen la enna irukku|read screen|enna irukku screen la)$"),
        Regex("^(machi )?(torch|flashlight) (on|off)( pannu)?$"),
        Regex("^(machi )?(music pause|pause pannu|next song|previous song|music play|volume up|volume down)$"),
        Regex("^(machi )?(battery evlo irukku|phone status|time enna|date enna)$")
    )
    private val slotMarkers = listOf(
        "whatsapp", "whats app", "zomato", "chatgpt", "chat gpt", "type ",
        "ezhudhu", "search", "google la", "share ", "call pannu", "remind",
        "timer", " ku ", "message", "order", "kelu", "routine", "laptop",
        "remember"
    )
    /**
     * Tokens that must never ride along in an early commit:
     * negation ("illa youtube open pannu" = do NOT open), confirmation
     * words ("seri youtube open pannu" heard by a confirmation listen
     * would read as yes to a pending send/order/call), dangerous verbs
     * smuggled into the app-name slot ("open gmail and delete"), and
     * multi-step joiners (the rest of the sentence is still coming).
     */
    private val rejectTokens = setOf(
        "illa", "no", "not", "never", "don't", "dont", "vendam", "vendaam",
        "cancel", "seri", "sari", "ok", "okay", "aama", "aamaa", "yes",
        "send", "anupu", "anuppu", "pay", "delete", "call", "buy",
        "remove", "uninstall", "install", "transfer", "follow",
        "unfollow", "subscribe", "unsubscribe", "like", "share",
        "and", "apram", "then", "aduthu"
    )
    /**
     * Open-app early-commits only for a known app name, exactly.
     * WhatsApp/Zomato/ChatGPT/payment apps are deliberately absent:
     * their utterances carry slots, so they wait for the final
     * transcript. An unknown app also waits — the final parse still
     * opens it, just without the speed shortcut.
     */
    private val knownApps = setOf(
        "youtube", "you tube", "yt", "instagram", "insta", "ig",
        "chrome", "google chrome", "browser", "spotify", "telegram",
        "swiggy", "amazon", "flipkart", "linkedin", "gmail", "maps",
        "google maps", "notes", "note", "keep", "settings", "camera",
        "gallery", "photos", "phone", "messages", "clock", "calculator",
        "calendar", "drive", "files", "play store", "contacts"
    )

    private fun isKnownAppOpen(p: String): Boolean {
        val body = p.removePrefix("machi ")
        for (verb in listOf("open", "launch")) {
            if (body.startsWith("$verb ") &&
                body.removePrefix("$verb ") in knownApps
            ) return true
            if (body.endsWith(" $verb pannu") &&
                body.removeSuffix(" $verb pannu") in knownApps
            ) return true
        }
        return false
    }

    /** True if [partial] is a complete whitelist command. */
    fun isComplete(partial: String): Boolean {
        val p = VoiceText.norm(partial)
        if (p.length < 3) return false
        if (slotMarkers.any { p.contains(it) }) return false
        // Exact stop forms commit immediately (rejectTokens below
        // would otherwise block "cancel pannu" / "vendam").
        if (completePatterns[2].matches(p)) return true
        if (p.split(" ").any { it in rejectTokens }) return false
        return completePatterns.any { it.matches(p) } || isKnownAppOpen(p)
    }
}

/**
 * Wake-phrase extraction from a transcript (fallback engine + verifier).
 * Returns the trailing command after the wake phrase, or null if no
 * wake phrase is present. "machi" alone wakes only at the start or as
 * the whole utterance — mid-sentence "machi" is how the user talks
 * *about* the assistant, and waking on it is a false-accept factory.
 */
object WakePhrase {
    private val phrases = listOf("hey machi", "hi machi", "hello machi", "ஹே மச்சி", "மச்சி")

    fun extract(heard: String): String? {
        val h = VoiceText.norm(heard)
        if (h.isEmpty()) return null
        for (phrase in phrases) {
            val idx = h.indexOf(phrase)
            if (idx < 0) continue
            val isBareMachi = phrase == "மச்சி"
            if (isBareMachi && idx != 0 && h != phrase) continue
            val rest = h.substring(idx + phrase.length).trim().trim(',', ' ')
            return rest
        }
        // Latin bare "machi" only as first word / whole utterance.
        if (h == "machi") return ""
        if (h.startsWith("machi ")) return h.removePrefix("machi ").trim()
        return null
    }
}
