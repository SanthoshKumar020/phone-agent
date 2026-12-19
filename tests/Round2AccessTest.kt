package com.santhosh.phoneagent

/**
 * Round-2 accessibility edge cases: wrong-chat classification,
 * wrong-contact ambiguity, duplicate chat rows, short-prefix and
 * honorific-only contact names, multi-number contacts, app-name
 * substring traps.
 *
 * Run (JVM, no device):
 *   kotlinc -cp android.jar -include-runtime -d /tmp/r2.jar \
 *     app/src/main/java/com/santhosh/phoneagent/{ContactResolver,RecoveryLogic,AppLauncher,CanonicalIntent,Core}.kt \
 *     tests/Round2AccessTest.kt
 *   java -cp /tmp/r2.jar:android.jar com.santhosh.phoneagent.Round2AccessTestKt
 */
private var passed = 0
private var failed = 0

private fun acheck(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

private fun node(
    label: String = "", desc: String = "", id: String = "",
    cls: String = "", l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0,
    clickable: Boolean = false, editable: Boolean = false
) = RecoveryLogic.ScreenNode(label, desc, id, cls, l, t, r, b, clickable, editable)

private fun cand(id: Long, name: String, phone: String? = null) =
    ContactResolver.ContactCandidate(id, name, phone)

fun main() {
    val W = 1080
    val msgBox = node(desc = "Message", id = "com.whatsapp:id/entry",
        cls = "android.widget.EditText",
        l = 40, t = 2100, r = 880, b = 2230, editable = true)

    // ---- Wrong chat already open must NEVER classify as the target chat.
    // WhatsApp left open in Priya's chat; user asks to message Arun.
    val wrongChat = listOf(
        node(label = "Priya", l = 200, t = 100, r = 500, b = 170),
        node(label = "Arun", l = 120, t = 900, r = 300, b = 970), // bubble text
        msgBox
    )
    acheck("wrong-chat-not-chat-open",
        RecoveryLogic.classifyWhatsApp(wrongChat, "Arun", W) !=
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    acheck("wrong-chat-recovers-by-back",
        RecoveryLogic.decideWhatsApp(
            RecoveryLogic.classifyWhatsApp(wrongChat, "Arun", W), 0, false) ==
            RecoveryLogic.NextAction.BACK_AND_RETRY)
    // No title at all (variant/number title): fail safe, not DONE.
    val noTitleChat = listOf(
        node(label = "+91 98765 43210", l = 200, t = 100, r = 700, b = 170),
        msgBox
    )
    acheck("untitled-chat-not-done",
        RecoveryLogic.classifyWhatsApp(noTitleChat, "Arun", W) !=
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // Right chat: exact title in the top band + message box.
    val rightChat = listOf(
        node(label = "Arun", l = 200, t = 100, r = 500, b = 170), msgBox
    )
    acheck("right-chat-open",
        RecoveryLogic.classifyWhatsApp(rightChat, "Arun", W) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // K13 screenshot 19 Dec 10:10: chat open, Message box visible,
    // but title at ~430px on a 2400px screen (large header avatar
    // above it) fell below the old fixed 360px band -> UNKNOWN loop.
    val tallChat = listOf(
        node(desc = "SanRemes", cls = "android.widget.ImageView",
            l = 390, t = 130, r = 690, b = 430, clickable = true),
        node(label = "SanRemes", l = 380, t = 440, r = 700, b = 510),
        node(label = "Morning machi v4.8 ready", l = 60, t = 560, r = 900, b = 700),
        msgBox
    )
    acheck("tall-screen-chat-open",
        RecoveryLogic.classifyWhatsApp(tallChat, "SanRemes", W, 2400) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // Header variant: name + contact-info suffix in desc.
    val variantChat = listOf(
        node(desc = "SanRemes, tap here for contact info",
            l = 380, t = 440, r = 700, b = 510),
        msgBox
    )
    acheck("header-variant-chat-open",
        RecoveryLogic.classifyWhatsApp(variantChat, "SanRemes", W, 2400) ==
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // Wrong chat on tall screen: Priya header, Arun bubble lower.
    val tallWrong = listOf(
        node(label = "Priya", l = 380, t = 440, r = 700, b = 510),
        node(label = "Arun", l = 120, t = 900, r = 300, b = 970),
        msgBox
    )
    acheck("tall-wrong-chat-not-open",
        RecoveryLogic.classifyWhatsApp(tallWrong, "Arun", W, 2400) !=
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // Name merely mentioned in header band of another chat: no.
    val mentionChat = listOf(
        node(label = "Priya and Arun group", l = 200, t = 440, r = 800, b = 510),
        msgBox
    )
    acheck("header-mention-not-open",
        RecoveryLogic.classifyWhatsApp(mentionChat, "Arun", W, 2400) !=
            RecoveryLogic.WhatsAppScreen.CHAT_OPEN)
    // Search results still classify as search (no message box).
    val search = listOf(
        node(label = "Arun", id = "com.whatsapp:id/search_input",
            cls = "android.widget.EditText",
            l = 120, t = 90, r = 820, b = 190, editable = true),
        node(label = "Arun", l = 210, t = 420, r = 520, b = 480)
    )
    acheck("search-still-search",
        RecoveryLogic.classifyWhatsApp(search, "Arun", W) ==
            RecoveryLogic.WhatsAppScreen.SEARCH_RESULTS)

    // ---- Duplicate exact chat rows = ambiguity, never auto-pick.
    val rowA = node(label = "Arun", l = 0, t = 380, r = 1080, b = 580,
        clickable = true)
    val titleA = node(label = "Arun", l = 210, t = 420, r = 520, b = 480)
    val rowB = node(label = "Arun", l = 0, t = 600, r = 1080, b = 800,
        clickable = true)
    val titleB = node(label = "Arun", l = 210, t = 640, r = 520, b = 700)
    val dupRanked = RecoveryLogic.rankChatRowCandidates(
        listOf(rowA, titleA, rowB, titleB), "Arun", W)
    acheck("dup-rows-two-bands",
        RecoveryLogic.distinctExactRowBands(dupRanked) == 2)
    val singleRanked = RecoveryLogic.rankChatRowCandidates(
        listOf(rowA, titleA), "Arun", W)
    acheck("single-row-one-band",
        RecoveryLogic.distinctExactRowBands(singleRanked) == 1)

    // ---- ContactResolver wrong-contact edges.
    // Honorific-only contact name must stay reachable.
    acheck("honorific-name-normalize",
        ContactResolver.normalize("Anna") == "anna")
    acheck("honorific-name-resolves",
        ContactResolver.resolve("Anna", listOf(cand(1, "Anna")))
            .decision == ContactResolver.Decision.AUTO)
    acheck("honorific-still-stripped",
        ContactResolver.normalize("Arun anna") == "arun")
    // Truncated/short spoken prefix must ASK, never AUTO.
    acheck("one-letter-asks",
        ContactResolver.resolve("A", listOf(cand(1, "Arun Kumar")))
            .decision != ContactResolver.Decision.AUTO)
    acheck("two-letter-asks",
        ContactResolver.resolve("Ar", listOf(cand(1, "Arun Kumar")))
            .decision != ContactResolver.Decision.AUTO)
    // Same person, two genuinely different numbers: ASK (pick number).
    val multi = ContactResolver.resolve("Arun", listOf(
        cand(1, "Arun", "+91 98765 43210"),
        cand(1, "Arun", "+91 87654 32109")
    ))
    acheck("multi-number-asks", multi.decision == ContactResolver.Decision.ASK)
    acheck("multi-number-options-kept", multi.alternatives.size == 2)
    // Same number in two formats is one number: AUTO is fine.
    val sameNumber = ContactResolver.resolve("Arun", listOf(
        cand(1, "Arun", "+91 98765 43210"),
        cand(1, "Arun", "9876543210")
    ))
    acheck("same-number-format-auto",
        sameNumber.decision == ContactResolver.Decision.AUTO)
    // Two different people, same name: ASK (pre-existing rule, re-pin).
    acheck("same-name-two-people-asks",
        ContactResolver.resolve("Arun", listOf(
            cand(1, "Arun", "9876543210"), cand(2, "Arun", "8765432109")))
            .decision == ContactResolver.Decision.ASK)
    // Exact vs sounds-alike different person: ASK.
    acheck("exact-vs-phonetic-asks",
        ContactResolver.resolve("Arun", listOf(
            cand(1, "Arun"), cand(2, "Aarun")))
            .decision == ContactResolver.Decision.ASK)

    // ---- AppLauncher known-name matching traps.
    acheck("app-empty-no-match", AppLauncher.knownMatch("") == null)
    acheck("app-one-letter-no-match", AppLauncher.knownMatch("a") == null)
    acheck("app-in-no-instagram", AppLauncher.knownMatch("in") == null)
    acheck("app-pay-not-gpay",
        AppLauncher.knownMatch("pay") != "com.google.android.apps.nbu.paisa.user")
    acheck("app-whatsapp-exact",
        AppLauncher.knownMatch("whatsapp") == "com.whatsapp")
    acheck("app-whats-prefix",
        AppLauncher.knownMatch("whats") == "com.whatsapp")
    acheck("app-spoken-longer",
        AppLauncher.knownMatch("whatsapp app") == "com.whatsapp")

    println("ROUND2_ACCESS passed=$passed failed=$failed")
    if (failed > 0) throw AssertionError("$failed checks failed")
}
