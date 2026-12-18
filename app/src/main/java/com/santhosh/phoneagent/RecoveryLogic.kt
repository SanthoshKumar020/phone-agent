package com.santhosh.phoneagent

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Self-recovery IQ: pure screen-state classification + next-action
 * decisions, no Android dependencies so it is JVM-testable.
 *
 * The bug this exists for (screenshot, 19 Dec 02:59): tapping the
 * exact contact name in WhatsApp search ranked the clickable avatar
 * (content-description == contact name, square, left edge) above the
 * chat-row title, so the profile-photo popup opened and the flow
 * declared failure and stayed stuck on the popup. Rules learned:
 *  1. Never tap an avatar/profile-photo node for a chat row.
 *  2. Tap the text area of the row (middle of the screen width at the
 *     title's height), never the left-edge photo.
 *  3. Verify the expected screen after every tap. If a popup/dialog
 *     or the wrong screen appears, recover automatically: use the
 *     popup's message action if present, otherwise Back and retry a
 *     different strategy. Bounded attempts — never stuck, never loop.
 */
object RecoveryLogic {

    /** Android-free view of one pruned accessibility node. */
    data class ScreenNode(
        val label: String = "",
        val desc: String = "",
        val resourceId: String = "",
        val className: String = "",
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val editable: Boolean = false
    ) {
        val width: Int get() = max(0, right - left)
        val height: Int get() = max(0, bottom - top)
        val area: Long get() = width.toLong() * height.toLong()
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val normLabel: String get() = normalize(label)
        val normDesc: String get() = normalize(desc)
        val normId: String get() = resourceId.lowercase()
    }

    enum class WhatsAppScreen { CHAT_OPEN, PROFILE_POPUP, SEARCH_RESULTS, CHAT_LIST, UNKNOWN }

    enum class NextAction {
        DONE, TAP_POPUP_MESSAGE, BACK_AND_RETRY, RETRY_TEXT_TAP, GIVE_UP
    }

    const val MAX_CHAT_ATTEMPTS = 3

    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE = Regex("\\s+")

    fun normalize(s: String): String = s.lowercase()
        .replace(NON_WORD, " ").replace(WHITESPACE, " ").trim()

    // ------------------------------------------------------------- avatar

    private val AVATAR_ID_HINTS = listOf(
        "avatar", "profile_photo", "profilephoto", "contact_photo",
        "display_picture", "profile_picture", "photo_view", "dp_view"
    )

    /**
     * True for a profile-photo/avatar node: tapping it opens the photo
     * popup instead of the chat. Detected by resource-id, or by shape:
     * image-like, roughly square, small, hugging the left edge.
     */
    fun isAvatarLike(node: ScreenNode, screenWidth: Int): Boolean {
        if (node.editable || node.width <= 0 || node.height <= 0) return false
        if (AVATAR_ID_HINTS.any { node.normId.contains(it) }) return true
        val imageLike = node.className.contains("ImageView") ||
            node.className.contains("ImageButton") ||
            node.normId.contains("image") || node.normId.contains("icon")
        val squareish = abs(node.width - node.height) <= max(node.width, node.height) * 0.45
        val small = screenWidth <= 0 || node.width <= screenWidth * 0.26
        val leftEdge = screenWidth <= 0 || node.left <= screenWidth * 0.08
        // A labelled square image at the left edge is an avatar even if
        // its class is a custom view: chat titles are wide text, the
        // photo is the only square thing in that corner of a row.
        return squareish && small && leftEdge &&
            (imageLike || node.clickable) &&
            node.width >= 40
    }

    // --------------------------------------------------------- chat row

    /**
     * Exact-title candidates for [contact], best first, avatars
     * excluded. A wide clickable row wins, then the title text itself;
     * a message snippet (label merely contains the name) never matches
     * because the match is exact.
     */
    fun rankChatRowCandidates(
        nodes: List<ScreenNode>,
        contact: String,
        screenWidth: Int
    ): List<ScreenNode> {
        val q = normalize(contact)
        if (q.isEmpty()) return emptyList()
        return nodes.filter { node ->
            !node.editable && node.width > 0 && node.height > 0 &&
                (node.normLabel == q || node.normDesc == q) &&
                !isAvatarLike(node, screenWidth)
        }.sortedWith(
            compareByDescending<ScreenNode> {
                // The row itself: wide + clickable.
                it.clickable && screenWidth > 0 && it.width >= screenWidth * 0.6
            }.thenByDescending {
                // The title text (label match beats description match).
                it.normLabel == q && !it.className.contains("Image")
            }.thenByDescending { it.clickable }
                .thenByDescending { it.area }
        )
    }

    /**
     * Where to tap a chat row: the text area — horizontally the middle
     * band of the screen (clear of the avatar on the left and the
     * time/pin/badge on the right), vertically the title's centre.
     * [attempt] shifts the x fraction so a retry is a genuinely
     * different tap, not the same failing point again.
     */
    fun chatRowTapPoint(
        candidate: ScreenNode,
        screenWidth: Int,
        attempt: Int = 0
    ): Pair<Float, Float> {
        val fractions = listOf(0.45f, 0.58f, 0.36f)
        val fraction = fractions[attempt.coerceIn(0, fractions.lastIndex)]
        val width = if (screenWidth > 0) screenWidth else max(candidate.right, 1)
        var x = width * fraction
        // Never inside the avatar zone, never on the far-right edge.
        x = x.coerceIn(width * 0.30f, width * 0.78f)
        // If the candidate is the wide row, stay inside its bounds.
        if (candidate.width >= width * 0.6) {
            x = x.coerceIn(
                candidate.left + width * 0.28f,
                candidate.right - width * 0.10f
            )
        }
        return x to candidate.centerY.toFloat()
    }

    // ------------------------------------------------------ popup detect

    private val POPUP_MESSAGE_HINTS = listOf(
        "message", "chat", "send message", "message contact"
    )
    private val POPUP_INFO_HINTS = listOf(
        "info", "view contact", "contact info", "profile info", "details"
    )

    /**
     * The message/chat quick-action icon inside the profile-photo
     * popup (bottom bar of the popup card), or null. Small clickable,
     * non-editable, labelled message/chat — never the "Messages"
     * search-results header (not clickable / plural header text) and
     * never an editable message box.
     */
    fun popupMessageAction(nodes: List<ScreenNode>, screenWidth: Int): ScreenNode? {
        return nodes.filter { node ->
            node.clickable && !node.editable && node.width > 0 &&
                (screenWidth <= 0 || node.width <= screenWidth * 0.35) &&
                POPUP_MESSAGE_HINTS.any { hint ->
                    node.normDesc == hint || node.normLabel == hint ||
                        node.normDesc.startsWith("$hint ") ||
                        node.normId.contains("message") ||
                        node.normId.contains("chat_btn") ||
                        node.normId.contains("btn_chat")
                } &&
                node.normDesc != "messages" && node.normLabel != "messages"
        }.sortedWith(
            compareByDescending<ScreenNode> { it.centerY } // popup bar is low
                .thenBy { it.centerX }
        ).firstOrNull()
    }

    private fun hasPopupInfoAction(nodes: List<ScreenNode>, screenWidth: Int): Boolean =
        nodes.any { node ->
            node.clickable && !node.editable &&
                (screenWidth <= 0 || node.width <= screenWidth * 0.35) &&
                POPUP_INFO_HINTS.any { hint ->
                    node.normDesc == hint || node.normLabel == hint ||
                        node.normId.contains("info")
                }
        }

    /** A big photo card: wide, tall, image-like — the popup picture. */
    private fun hasLargePhotoCard(nodes: List<ScreenNode>, screenWidth: Int): Boolean =
        screenWidth > 0 && nodes.any { node ->
            !node.editable &&
                node.width >= screenWidth * 0.55 &&
                node.height >= screenWidth * 0.45 &&
                (node.className.contains("Image") ||
                    node.normId.contains("photo") ||
                    node.normId.contains("image") ||
                    node.normId.contains("profile"))
        }

    private fun isMessageBox(node: ScreenNode): Boolean =
        node.editable &&
            listOf("message", "entry").any { hint ->
                node.normLabel.contains(hint) || node.normDesc.contains(hint) ||
                    node.normId.contains(hint)
            } && !node.normId.contains("search") &&
            !node.normDesc.contains("search")

    private fun isSearchBox(node: ScreenNode): Boolean =
        node.editable &&
            (node.normLabel.contains("search") || node.normDesc.contains("search") ||
                node.normId.contains("search"))

    /**
     * Classify the WhatsApp screen from the pruned tree. The profile
     * popup is recognised by: no message box, plus a large photo card
     * or the popup's message/info quick actions, with the contact name
     * visible. Search results behind the popup do not mask it.
     */
    fun classifyWhatsApp(
        nodes: List<ScreenNode>,
        contact: String,
        screenWidth: Int
    ): WhatsAppScreen {
        val q = normalize(contact)
        val contactVisible = q.isNotEmpty() && nodes.any {
            !it.editable && (it.normLabel == q || it.normDesc == q)
        }
        val messageBox = nodes.any { isMessageBox(it) }
        if (messageBox && contactVisible) return WhatsAppScreen.CHAT_OPEN
        if (messageBox && !nodes.any { isSearchBox(it) }) {
            // Inside some chat (title may be a group/number variant).
            return WhatsAppScreen.CHAT_OPEN
        }
        val popup = contactVisible &&
            (hasLargePhotoCard(nodes, screenWidth) ||
                popupMessageAction(nodes, screenWidth) != null ||
                hasPopupInfoAction(nodes, screenWidth))
        if (popup) return WhatsAppScreen.PROFILE_POPUP
        if (nodes.any { isSearchBox(it) }) return WhatsAppScreen.SEARCH_RESULTS
        if (contactVisible) return WhatsAppScreen.CHAT_LIST
        // Chat-list home (contact row may be off-screen): bottom tabs
        // or the search entry mean "open search and type", never Back
        // (Back here would exit WhatsApp).
        val homeMarkers = setOf(
            "chats", "updates", "communities", "calls",
            "search", "ask meta ai or search", "new chat"
        )
        if (nodes.any { !it.editable &&
                (it.normLabel in homeMarkers || it.normDesc in homeMarkers)
            }
        ) return WhatsAppScreen.CHAT_LIST
        return WhatsAppScreen.UNKNOWN
    }

    // ------------------------------------------------------------ decide

    /**
     * Next recovery step. Bounded: after [MAX_CHAT_ATTEMPTS] tries the
     * answer is GIVE_UP, so the agent reports instead of looping or
     * sitting stuck on a popup.
     */
    fun decideWhatsApp(
        state: WhatsAppScreen,
        attempt: Int,
        hasPopupMessage: Boolean
    ): NextAction = when (state) {
        WhatsAppScreen.CHAT_OPEN -> NextAction.DONE
        WhatsAppScreen.PROFILE_POPUP -> when {
            // First choice: the popup's own message icon opens the chat.
            hasPopupMessage && attempt == 0 -> NextAction.TAP_POPUP_MESSAGE
            attempt < MAX_CHAT_ATTEMPTS -> NextAction.BACK_AND_RETRY
            else -> NextAction.GIVE_UP
        }
        WhatsAppScreen.SEARCH_RESULTS, WhatsAppScreen.CHAT_LIST ->
            if (attempt < MAX_CHAT_ATTEMPTS) NextAction.RETRY_TEXT_TAP
            else NextAction.GIVE_UP
        WhatsAppScreen.UNKNOWN ->
            // Dialog / wrong screen: Back once or twice, then report.
            if (attempt < MAX_CHAT_ATTEMPTS - 1) NextAction.BACK_AND_RETRY
            else NextAction.GIVE_UP
    }

    /**
     * Generic exact-tap ranking (YouTube channel row, buttons, tabs):
     * exact label/description, avatars excluded, wide clickable first,
     * then text, then clickable, then largest. Prevents the same
     * avatar-tap bug on every exact tap, not only WhatsApp.
     */
    fun rankExactCandidates(
        nodes: List<ScreenNode>,
        query: String,
        screenWidth: Int
    ): List<ScreenNode> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        val exact = nodes.filter { node ->
            !node.editable && node.width > 0 && node.height > 0 &&
                (node.normLabel == q || node.normDesc == q)
        }
        val safe = exact.filter { !isAvatarLike(it, screenWidth) }
        // Only fall back to avatar-like nodes if nothing else exists
        // (e.g. the user really is looking at a lone profile picture).
        val pool = safe.ifEmpty { exact }
        return pool.sortedWith(
            compareByDescending<ScreenNode> {
                it.clickable && screenWidth > 0 && it.width >= screenWidth * 0.6
            }.thenByDescending {
                it.normLabel == q && !it.className.contains("Image")
            }.thenByDescending { it.clickable }
                .thenByDescending { it.area }
        )
    }

    // ----------------------------------------------------------- YouTube
    // Screenshot bug: search results showed the channel card and a
    // "Latest from <channel>" video, but nothing was tapped and the
    // flow stopped there. The channel-row tap / Videos-tab path is
    // fragile; the Latest video is already on screen, so tap it
    // directly first, verify playback, and only then fall back to
    // channel -> Videos -> first video, with Back-and-retry between
    // strategies. Bounded attempts — never stuck on results.

    enum class YouTubeScreen { PLAYING, SEARCH_RESULTS, CHANNEL_PAGE, UNKNOWN }

    enum class YouTubeAction {
        DONE, TAP_LATEST_VIDEO, TAP_CHANNEL_THEN_VIDEOS,
        TAP_VIEW_CHANNEL_THEN_VIDEOS, TAP_FIRST_VIDEO,
        BACK_AND_RETRY, GIVE_UP
    }

    const val MAX_YOUTUBE_ATTEMPTS = 4

    private val YT_EXCLUDED = setOf(
        "home", "shorts", "subscriptions", "library", "you", "videos",
        "playlists", "community", "about", "search", "subscribe",
        "subscribed", "join", "more", "share", "download", "save",
        "notifications", "create", "history", "watch later", "trending",
        "all", "filters", "view channel", "latest", "popular", "oldest"
    )

    /** Y of the "Latest from …" / "Latest" section header, or null. */
    fun latestSectionY(nodes: List<ScreenNode>): Int? =
        nodes.filter { node ->
            !node.editable && node.width > 0 &&
                (node.normLabel.startsWith("latest from") ||
                    node.normDesc.startsWith("latest from") ||
                    node.normLabel == "latest videos" ||
                    node.normLabel.startsWith("latest videos from"))
        }.minByOrNull { it.top }?.bottom

    fun hasViewChannel(nodes: List<ScreenNode>): Boolean = nodes.any {
        !it.editable && (it.normLabel == "view channel" || it.normDesc == "view channel")
    }

    fun classifyYouTube(nodes: List<ScreenNode>, query: String): YouTubeScreen {
        val labels = nodes.filter { !it.editable }
            .flatMap { listOf(it.normLabel, it.normDesc) }.toSet()
        val ids = nodes.map { it.normId }
        val playerControls = labels.any {
            it == "pause" || it == "play" || it.startsWith("pause ") ||
                it.contains("seek") || it == "full screen" ||
                it == "enter full screen" || it == "exit full screen"
        } || ids.any {
            it.contains("player") || it.contains("seekbar") ||
                it.contains("watch_") || it.contains("controls")
        }
        val watchActions = listOf("like", "share").all { action ->
            labels.any { it == action || it.startsWith("$action ") }
        }
        val searchBox = nodes.any { isSearchBox(it) }
        if ((playerControls || watchActions) && !searchBox) {
            return YouTubeScreen.PLAYING
        }
        val tabs = listOf("videos", "playlists", "community")
            .count { it in labels } >= 2
        val subscribe = "subscribe" in labels || "subscribed" in labels
        if (tabs && subscribe && !searchBox) return YouTubeScreen.CHANNEL_PAGE
        val q = normalize(query)
        val resultsChips = "filters" in labels || "all" in labels
        val queryVisible = q.isNotEmpty() && nodes.any {
            !it.editable && (it.normLabel == q || it.normDesc == q)
        }
        if (searchBox || resultsChips || queryVisible ||
            latestSectionY(nodes) != null
        ) return YouTubeScreen.SEARCH_RESULTS
        return YouTubeScreen.UNKNOWN
    }

    /**
     * Video title text nodes worth tapping: long, wide text below
     * [belowY] (the Latest header) that is not the channel name, a
     * views/age line, a tab or a button. Tapping the text area of a
     * title lands on its video card — same lesson as the chat row.
     */
    fun rankVideoTitleCandidates(
        nodes: List<ScreenNode>,
        query: String,
        screenWidth: Int,
        belowY: Int = 0
    ): List<ScreenNode> {
        val q = normalize(query)
        return nodes.filter { node ->
            !node.editable && node.width > 0 && node.height > 0 &&
                node.top >= belowY &&
                (screenWidth <= 0 || node.width >= screenWidth * 0.35) &&
                node.label.trim().length >= 12 &&
                node.normLabel != q &&
                node.normLabel !in YT_EXCLUDED &&
                !node.normLabel.startsWith("latest from") &&
                !isViewsAgeLine(node.normLabel) &&
                !isAvatarLike(node, screenWidth)
        }.sortedWith(
            compareBy<ScreenNode> { it.top }
                .thenByDescending { it.width }
        )
    }

    private fun isViewsAgeLine(norm: String): Boolean =
        (norm.contains("views") || norm.contains("ago") ||
            norm.contains("watching")) &&
            norm.split(' ').size <= 8

    /**
     * Wide clickable video cards below [belowY], for when titles are
     * not separate text nodes. Channel card excluded by exact query
     * label and by containing a Subscribe/View-channel action.
     */
    fun rankVideoCardCandidates(
        nodes: List<ScreenNode>,
        query: String,
        screenWidth: Int,
        screenHeight: Int,
        belowY: Int = 0
    ): List<ScreenNode> {
        val q = normalize(query)
        return nodes.filter { node ->
            node.clickable && !node.editable &&
                node.top >= belowY &&
                (screenWidth <= 0 || node.width >= screenWidth * 0.55) &&
                (screenHeight <= 0 || node.height >= screenHeight * 0.07) &&
                node.normLabel != q && node.normDesc != q &&
                node.normLabel !in YT_EXCLUDED &&
                !node.normLabel.startsWith("latest from") &&
                !isAvatarLike(node, screenWidth) &&
                // A card wrapping Subscribe is the channel card.
                nodes.none { inner ->
                    inner !== node && !inner.editable &&
                        (inner.normLabel == "subscribe" ||
                            inner.normLabel == "view channel") &&
                        inner.centerX in node.left..node.right &&
                        inner.centerY in node.top..node.bottom
                }
        }.sortedWith(
            compareByDescending<ScreenNode> {
                it.normLabel.contains("views") || it.normDesc.contains("views") ||
                    it.normLabel.contains("ago") || it.normDesc.contains("ago")
            }.thenBy { it.top }
                .thenByDescending { it.area }
        )
    }

    /** Tap point on a video title/card: middle band, title height. */
    fun videoTapPoint(candidate: ScreenNode, screenWidth: Int): Pair<Float, Float> {
        val width = if (screenWidth > 0) screenWidth else max(candidate.right, 1)
        val x = (width * 0.45f).coerceIn(width * 0.30f, width * 0.78f)
        return x to candidate.centerY.toFloat()
    }

    /**
     * Strategy order per attempt. Attempt 0 prefers the Latest video
     * already on screen; later attempts try channel page, View
     * channel, then any first video. Wrong screen -> Back and retry.
     * Bounded by [MAX_YOUTUBE_ATTEMPTS].
     */
    fun decideYouTube(
        state: YouTubeScreen,
        attempt: Int,
        hasLatest: Boolean,
        hasViewChannel: Boolean,
        channelRequest: Boolean
    ): YouTubeAction {
        if (state == YouTubeScreen.PLAYING) return YouTubeAction.DONE
        if (attempt >= MAX_YOUTUBE_ATTEMPTS) return YouTubeAction.GIVE_UP
        if (state == YouTubeScreen.UNKNOWN) return YouTubeAction.BACK_AND_RETRY
        if (!channelRequest) return YouTubeAction.TAP_FIRST_VIDEO
        return when (attempt) {
            0 -> if (hasLatest) YouTubeAction.TAP_LATEST_VIDEO
                 else YouTubeAction.TAP_CHANNEL_THEN_VIDEOS
            1 -> if (state == YouTubeScreen.CHANNEL_PAGE) {
                     YouTubeAction.TAP_FIRST_VIDEO
                 } else if (hasViewChannel) {
                     YouTubeAction.TAP_VIEW_CHANNEL_THEN_VIDEOS
                 } else YouTubeAction.TAP_CHANNEL_THEN_VIDEOS
            2 -> if (hasLatest) YouTubeAction.TAP_LATEST_VIDEO
                 else YouTubeAction.TAP_FIRST_VIDEO
            else -> YouTubeAction.TAP_FIRST_VIDEO
        }
    }

    /** Clamp helper kept pure for tests. */
    fun tapXInSafeBand(x: Float, screenWidth: Int): Boolean =
        screenWidth > 0 && x >= screenWidth * 0.30f && x <= screenWidth * 0.78f &&
            min(x, screenWidth.toFloat()) == x
}
