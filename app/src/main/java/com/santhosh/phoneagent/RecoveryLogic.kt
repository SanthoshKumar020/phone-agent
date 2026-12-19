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

    /** Chat title sits in the toolbar; exact name below this is a bubble. */
    const val TITLE_BAND_MAX_TOP = 360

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
     * How many distinct row bands [candidates] (from
     * [rankChatRowCandidates]) span. A row and its title share a band;
     * two exact-name rows (two people called Arun, or a duplicated
     * section) form two bands. >1 means the exact name is ambiguous
     * on screen: the caller must ask / fail safe, never tap the
     * first and hope — that is how a message reaches the wrong Arun.
     */
    fun distinctExactRowBands(candidates: List<ScreenNode>): Int {
        if (candidates.isEmpty()) return 0
        val sorted = candidates.sortedBy { it.centerY }
        var bands = 1
        var bandCenter = sorted.first().centerY
        for (node in sorted.drop(1)) {
            val tolerance = max(90, min(node.height, 160))
            if (node.centerY - bandCenter > tolerance) {
                bands++
                bandCenter = node.centerY
            }
        }
        return bands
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
    /**
     * Header title match: exact name, or name + a known header
     * suffix ("SanRemes, tap here for contact info", verified badge
     * merged into the label, presence line merged into desc).
     * Never a mere contains: a bubble mentioning the name in the
     * header band of someone else's chat must not count.
     */
    fun isHeaderTitle(node: ScreenNode, contact: String): Boolean {
        val q = normalize(contact)
        if (q.isEmpty() || node.editable) return false
        val suffixes = listOf(
            "verified", "online", "tap here for contact info",
            "tap for contact info", "contact info", "business account",
            "last seen", "typing", "recording audio"
        )
        return listOf(node.normLabel, node.normDesc).any { text ->
            text == q || suffixes.any { suffix ->
                text == "$q $suffix" || text.startsWith("$q $suffix ")
            }
        }
    }

    fun classifyWhatsApp(
        nodes: List<ScreenNode>,
        contact: String,
        screenWidth: Int,
        screenHeight: Int = 0
    ): WhatsAppScreen {
        val q = normalize(contact)
        val contactVisible = q.isNotEmpty() && nodes.any {
            !it.editable && (it.normLabel == q || it.normDesc == q)
        }
        // CHAT_OPEN requires the contact's name in the header band
        // plus the Message box. A message box alone only proves SOME
        // chat is open: WhatsApp left open in Priya's chat must never
        // classify as Arun's chat, or the draft is typed (and, after
        // a confirmation naming Arun, sent) to the wrong person. An
        // exact name lower down is just a message bubble.
        // Band is RELATIVE: on the K13 (2400px tall, screenshot
        // 19 Dec 10:10) the SanRemes title sits at ~430px under a
        // large header avatar, below the old fixed 360px band, so a
        // verifiably open chat classified UNKNOWN and looped. 22% of
        // height covers the header, still far above bubbles.
        val titleBand = max(
            TITLE_BAND_MAX_TOP,
            if (screenHeight > 0) (screenHeight * 0.22).toInt() else 0
        )
        val titleVisible = nodes.any {
            it.top in 0..titleBand && isHeaderTitle(it, contact)
        }
        // Message box: hinted editable, preferring the bottom-of-
        // screen composer when height is known (a search field at
        // the top mentioning "message" is not the composer).
        val messageBox = nodes.any { node ->
            isMessageBox(node) &&
                (screenHeight <= 0 || node.top > screenHeight * 0.45)
        }
        if (messageBox && titleVisible) return WhatsAppScreen.CHAT_OPEN
        if (messageBox && !nodes.any { isSearchBox(it) }) {
            return WhatsAppScreen.UNKNOWN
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
        SCROLL_TO_LATEST, BACK_AND_RETRY, GIVE_UP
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

    /**
     * Channel @handle visible on results ("@VjSiddhuVlog"), for a
     * deep link straight to youtube.com/@handle/videos — bypasses
     * the sponsored card + clipped Latest shelf entirely. Only a
     * standalone handle token counts, never an email-like string.
     */
    fun youtubeHandle(nodes: List<ScreenNode>): String? {
        val handle = Regex("@[A-Za-z0-9][A-Za-z0-9._-]{2,}")
        return nodes.asSequence()
            .filter { !it.editable }
            .flatMap { sequenceOf(it.label.trim(), it.desc.trim()) }
            .firstNotNullOfOrNull { text ->
                handle.find(text)?.value?.takeIf {
                    text == it || text.startsWith("$it ") ||
                        text.startsWith("$it\n") || text.startsWith("$it •")
                }
            }
    }

    // Sponsored ad on results (screenshot 19 Dec): ad card at top
    // with "Sponsored" + Watch/Sign up CTA, channel card, then
    // "Latest from …" only partially visible at the bottom. Rules:
    // never tap anything in the ad band (Watch/Sign up/Visit are
    // advertiser CTAs), and scroll until the Latest video is fully
    // on screen before tapping its thumbnail/title.
    private val AD_CTA = setOf(
        "watch", "sign up", "signup", "visit advertiser", "visit site",
        "learn more", "install", "download app", "get offer",
        "shop now", "book now", "apply now", "sponsored", "ad"
    )

    fun isAdMarker(node: ScreenNode): Boolean =
        !node.editable && (node.normLabel in AD_CTA ||
            node.normDesc in AD_CTA ||
            node.normLabel.startsWith("sponsored") ||
            node.normDesc.startsWith("sponsored"))

    /**
     * Vertical band occupied by the sponsored card, or null. Markers
     * (Sponsored label + CTA buttons) bracket the card; expand a
     * little above the label for the thumbnail. A band covering most
     * of the screen is not trusted (markers may be unrelated).
     */
    fun adBand(nodes: List<ScreenNode>, screenHeight: Int): IntRange? {
        val markers = nodes.filter { isAdMarker(it) && it.height > 0 }
        if (markers.isEmpty()) return null
        val top = (markers.minOf { it.top } - 500).coerceAtLeast(0)
        val bottom = markers.maxOf { it.bottom } + 80
        if (screenHeight > 0 && bottom - top > screenHeight * 0.75) {
            // Fall back to just the marker span.
            return markers.minOf { it.top }..markers.maxOf { it.bottom }
        }
        return top..bottom
    }

    /** True if [node] is an ad CTA or sits inside the sponsored band. */
    fun isInAdBand(
        node: ScreenNode,
        nodes: List<ScreenNode>,
        screenHeight: Int
    ): Boolean {
        if (isAdMarker(node)) return true
        if (node.normLabel.contains("sponsored") ||
            node.normDesc.contains("sponsored")
        ) return true
        val band = adBand(nodes, screenHeight) ?: return false
        // Candidate centre inside the ad band = part of the ad card.
        return node.centerY in band
    }

    /** Fully tappable on screen (not clipped by the bottom edge). */
    fun isFullyVisible(node: ScreenNode, screenHeight: Int): Boolean {
        if (screenHeight <= 0) return true
        return node.top >= 0 && node.bottom <= screenHeight * 0.96 &&
            node.centerY <= screenHeight * 0.92
    }

    /**
     * Latest shelf exists but its first video is not yet fully
     * tappable (header low on screen / title clipped at bottom /
     * only the ad + channel card are visible): scroll first.
     */
    fun latestNeedsScroll(
        nodes: List<ScreenNode>,
        query: String,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val y = latestSectionY(nodes) ?: return false
        if (screenHeight > 0 && y > screenHeight * 0.50) return true
        val titles = rankVideoTitleCandidates(
            nodes, query, screenWidth, y, screenHeight
        )
        if (titles.isNotEmpty()) return false
        val cards = rankVideoCardCandidates(
            nodes, query, screenWidth, screenHeight, y
        )
        return cards.isEmpty()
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
        belowY: Int = 0,
        screenHeight: Int = 0
    ): List<ScreenNode> {
        val q = normalize(query)
        return nodes.filter { node ->
            !node.editable && node.width > 0 && node.height > 0 &&
                node.top >= belowY &&
                (screenWidth <= 0 || node.width >= screenWidth * 0.35) &&
                node.label.trim().length >= 12 &&
                node.normLabel != q &&
                node.normLabel !in YT_EXCLUDED &&
                node.normLabel !in AD_CTA &&
                !node.normLabel.startsWith("latest from") &&
                !isViewsAgeLine(node.normLabel) &&
                !isAvatarLike(node, screenWidth) &&
                !isInAdBand(node, nodes, screenHeight) &&
                isFullyVisible(node, screenHeight)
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
                node.normLabel !in AD_CTA && node.normDesc !in AD_CTA &&
                !node.normLabel.startsWith("latest from") &&
                !isAvatarLike(node, screenWidth) &&
                !isInAdBand(node, nodes, screenHeight) &&
                // Thumbnail/title area must be on screen, not
                // clipped at the bottom edge (scroll first instead).
                (screenHeight <= 0 ||
                    (node.top < screenHeight * 0.78 &&
                        node.centerY <= screenHeight * 0.92)) &&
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
        channelRequest: Boolean,
        latestNeedsScroll: Boolean = false,
        scrollsDone: Int = 0
    ): YouTubeAction {
        if (state == YouTubeScreen.PLAYING) return YouTubeAction.DONE
        if (attempt >= MAX_YOUTUBE_ATTEMPTS) return YouTubeAction.GIVE_UP
        if (state == YouTubeScreen.UNKNOWN) return YouTubeAction.BACK_AND_RETRY
        if (!channelRequest) return YouTubeAction.TAP_FIRST_VIDEO
        // Latest shelf clipped at the bottom (ad + channel card fill
        // the screen): scroll it into view before any tap, bounded.
        if (hasLatest && latestNeedsScroll && scrollsDone < 5 &&
            state == YouTubeScreen.SEARCH_RESULTS
        ) return YouTubeAction.SCROLL_TO_LATEST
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

    // ------------------------------------------------------ Instagram
    // Bug: search typed on Explore grid, never submitted, no
    // Accounts tab tap, stuck. Flow: type -> search/enter submit ->
    // Accounts tab -> exact/verified row -> profile -> Follow ->
    // verify Following. Recovery at each step, bounded.
    enum class InstagramScreen {
        EXPLORE_GRID, SEARCH_RESULTS, ACCOUNTS, PROFILE, UNKNOWN
    }

    enum class InstagramAction {
        SUBMIT_SEARCH, TAP_ACCOUNTS, TAP_ROW, TAP_FOLLOW,
        DONE, BACK_AND_RETRY, GIVE_UP
    }

    const val MAX_INSTAGRAM_ATTEMPTS = 4

    fun classifyInstagram(
        nodes: List<ScreenNode>,
        entity: String
    ): InstagramScreen {
        val labels = nodes.filter { !it.editable }
            .flatMap { listOf(it.normLabel, it.normDesc) }.toSet()
        val profileMarkers = listOf("posts", "followers", "following")
            .count { it in labels }
        if (profileMarkers >= 2 &&
            ("follow" in labels || "following" in labels ||
                "message" in labels)
        ) return InstagramScreen.PROFILE
        if ("accounts" in labels) return InstagramScreen.ACCOUNTS
        val searchBox = nodes.any { isSearchBox(it) }
        val q = normalize(entity)
        val entityVisible = q.isNotEmpty() && nodes.any {
            !it.editable && normalize(it.label).contains(q)
        }
        if (searchBox && entityVisible) return InstagramScreen.SEARCH_RESULTS
        if (searchBox || "explore" in labels ||
            labels.any { it.contains("search and explore") }
        ) return InstagramScreen.EXPLORE_GRID
        return InstagramScreen.UNKNOWN
    }

    /**
     * Account rows for [entity], best first: exact name, verified
     * row (name + verified), username form (viratkohli / virat.kohli),
     * then all-token matches. Avatars, tabs and buttons excluded.
     */
    fun rankInstagramRows(
        nodes: List<ScreenNode>,
        entity: String,
        screenWidth: Int
    ): List<ScreenNode> {
        val q = normalize(entity)
        if (q.isEmpty()) return emptyList()
        val tokens = q.split(' ').filter { it.length > 1 }
        val usernameForms = setOf(
            q.replace(" ", ""), q.replace(" ", "."), q.replace(" ", "_")
        )
        fun score(node: ScreenNode): Int {
            val n = node.normLabel
            val raw = node.label.lowercase().trim()
            return when {
                n.contains(q) && n.contains("verified") -> 100
                raw == entity.lowercase().trim() -> 98
                raw in usernameForms -> 90
                n == q -> 85
                n.contains(q) -> 80
                tokens.isNotEmpty() && tokens.all { n.contains(it) } -> 60
                else -> 0
            }
        }
        return nodes.filter { node ->
            !node.editable && node.width > 0 && node.height > 0 &&
                node.normLabel !in setOf(
                    "accounts", "tags", "places", "audio", "top",
                    "follow", "following", "search", "explore"
                ) && !isAvatarLike(node, screenWidth) && score(node) > 0
        }.sortedWith(
            compareByDescending<ScreenNode> { score(it) }
                .thenBy { it.top }
        )
    }

    fun decideInstagram(
        state: InstagramScreen,
        attempt: Int,
        submitted: Boolean,
        accountsTapped: Boolean,
        alreadyFollowing: Boolean
    ): InstagramAction {
        if (alreadyFollowing) return InstagramAction.DONE
        if (attempt >= MAX_INSTAGRAM_ATTEMPTS) return InstagramAction.GIVE_UP
        return when (state) {
            InstagramScreen.PROFILE -> InstagramAction.TAP_FOLLOW
            InstagramScreen.ACCOUNTS -> InstagramAction.TAP_ROW
            InstagramScreen.SEARCH_RESULTS ->
                if (!accountsTapped) InstagramAction.TAP_ACCOUNTS
                else InstagramAction.TAP_ROW
            InstagramScreen.EXPLORE_GRID ->
                if (!submitted) InstagramAction.SUBMIT_SEARCH
                else if (!accountsTapped) InstagramAction.TAP_ACCOUNTS
                else InstagramAction.TAP_ROW
            InstagramScreen.UNKNOWN -> InstagramAction.BACK_AND_RETRY
        }
    }

    // ------------------------------------------- confirmation resume
    // Bug (19 Dec 03:21): WhatsApp draft typed, user switched to the
    // MACHI app to accept the confirmation, then the flow searched
    // for the Send button on the MACHI screen and said "Send button
    // theriyala, neeye press pannu". Rule: a confirmation is answered
    // wherever the user is; on "yes" MACHI itself returns to the app
    // the task was in and finishes the job. Never tell the user to
    // do the step MACHI was asked to do.

    enum class ResumeAction { STAY, RELAUNCH_TARGET }

    /**
     * After a yes/choice, must we relaunch the task's app?
     * [capturedPkg] = foreground package when the question was asked,
     * [currentPkg] = foreground now, [ownPkg] = MACHI itself.
     * Relaunch only when the task was in a real other app and the
     * screen has since changed (user switched to MACHI / elsewhere).
     */
    fun decideConfirmResume(
        capturedPkg: String,
        currentPkg: String,
        ownPkg: String
    ): ResumeAction {
        val captured = capturedPkg.trim()
        val current = currentPkg.trim()
        if (captured.isEmpty() || captured == ownPkg) return ResumeAction.STAY
        // System surfaces (permission dialog, recents, launcher)
        // report their own packages; still return to the task app.
        return if (current == captured) ResumeAction.STAY
        else ResumeAction.RELAUNCH_TARGET
    }

    enum class SendAction {
        TAP_SEND, RETYPE_DRAFT, REOPEN_CHAT, RELAUNCH_APP,
        BACK_AND_RETRY, GIVE_UP
    }

    const val MAX_SEND_ATTEMPTS = 4

    /**
     * Next step to actually send a confirmed WhatsApp message.
     * [foreground] = WhatsApp is the current package,
     * [draftPresent] = message box still holds the confirmed text,
     * [sendVisible] = exact Send button on screen.
     */
    fun decideWhatsAppSend(
        state: WhatsAppScreen,
        attempt: Int,
        foreground: Boolean,
        draftPresent: Boolean,
        sendVisible: Boolean
    ): SendAction {
        if (attempt >= MAX_SEND_ATTEMPTS) return SendAction.GIVE_UP
        if (!foreground) return SendAction.RELAUNCH_APP
        return when (state) {
            WhatsAppScreen.CHAT_OPEN -> when {
                draftPresent && sendVisible -> SendAction.TAP_SEND
                // Draft lost (app restarted / chat reopened empty):
                // type the confirmed text again, then send.
                !draftPresent -> SendAction.RETYPE_DRAFT
                // Draft there but Send not visible yet (keyboard /
                // layout settling): brief wait via retry, then tap.
                else -> SendAction.TAP_SEND
            }
            WhatsAppScreen.PROFILE_POPUP -> SendAction.BACK_AND_RETRY
            WhatsAppScreen.SEARCH_RESULTS,
            WhatsAppScreen.CHAT_LIST -> SendAction.REOPEN_CHAT
            WhatsAppScreen.UNKNOWN -> SendAction.BACK_AND_RETRY
        }
    }

    /** Clamp helper kept pure for tests. */
    fun tapXInSafeBand(x: Float, screenWidth: Int): Boolean =
        screenWidth > 0 && x >= screenWidth * 0.30f && x <= screenWidth * 0.78f &&
            min(x, screenWidth.toFloat()) == x
}

/**
 * Measured-latency recorder (round 3). Skydive parity claims need
 * numbers measured on the device, not estimates: callers wrap the
 * work they already do with System.nanoTime() (monotonic, immune to
 * wall-clock changes) and hand the duration here. This object only
 * aggregates — it never reads a clock itself, so every number it
 * prints traces back to a real measured interval, and the maths is
 * JVM-testable (tests/Round3LatencyTest.kt).
 *
 * Overhead contract (hot path = [record]):
 *  - two nanoTime calls at the call site, then one uncontended
 *    monitor entry and a few primitive-array writes here;
 *  - no allocation in [record] (preallocated rings, enum ordinal
 *    indexing), no string formatting until [summaryLine], which the
 *    engine calls once per command after execution finishes;
 *  - no extra accessibility-tree traversals: timestamps wrap
 *    existing parse/resolve/act/rebuild/lookup calls only.
 *
 * Stage semantics:
 *  - PARSE / PARSE_LLM / RESOLVE / ACT / TOTAL are per-command:
 *    [beginCommand] clears their slots so a command that never
 *    resolves a contact cannot inherit the previous command's
 *    resolve number. ACT/TOTAL include settle waits and user
 *    confirmation time — the summary says so.
 *  - TREE_REBUILD / LOOKUP are background costs (event-driven
 *    rebuilds, predicate-wait lookups) shown as cumulative
 *    avg/p95/n. A LOOKUP that finds the tree dirty pays a
 *    synchronous rebuild, so LOOKUP and TREE_REBUILD overlap by
 *    design; stages are not claimed to sum to TOTAL.
 * Percentiles use the last [RING] samples per stage (nearest-rank);
 * count/avg/min/max are cumulative since process start (or [reset]).
 */
object Latency {

    enum class Stage(val label: String, val perCommand: Boolean) {
        PARSE("parse", true),
        PARSE_LLM("llm", true),
        RESOLVE("resolve", true),
        ACT("act", true),
        TOTAL("total", true),
        TREE_REBUILD("tree_rebuild", false),
        LOOKUP("lookup", false)
    }

    data class Stats(
        val count: Long,
        val avgNs: Long,
        val minNs: Long,
        val maxNs: Long,
        val p50Ns: Long,
        val p95Ns: Long
    )

    private const val RING = 64
    private val stageCount = Stage.entries.size
    private val counts = LongArray(stageCount)
    private val sums = LongArray(stageCount)
    private val mins = LongArray(stageCount) { Long.MAX_VALUE }
    private val maxs = LongArray(stageCount)
    private val rings = Array(stageCount) { LongArray(RING) }
    private val ringPos = IntArray(stageCount)
    private val ringFilled = IntArray(stageCount)
    /** Per-command slot per stage; -1 = not recorded this command. */
    private val slots = LongArray(stageCount) { -1L }

    /** Start a command: clear per-command slots, keep aggregates. */
    @Synchronized
    fun beginCommand() {
        slots.fill(-1L)
    }

    /**
     * Record one measured duration. Negative values (clock anomaly)
     * are ignored entirely; zero is a real sample.
     */
    @Synchronized
    fun record(stage: Stage, durationNs: Long) {
        if (durationNs < 0) return
        val i = stage.ordinal
        counts[i]++
        sums[i] += durationNs
        if (durationNs < mins[i]) mins[i] = durationNs
        if (durationNs > maxs[i]) maxs[i] = durationNs
        rings[i][ringPos[i]] = durationNs
        ringPos[i] = (ringPos[i] + 1) % RING
        if (ringFilled[i] < RING) ringFilled[i]++
        if (stage.perCommand) slots[i] = durationNs
    }

    @Synchronized
    fun stats(stage: Stage): Stats? {
        val i = stage.ordinal
        if (counts[i] == 0L) return null
        val sorted = rings[i].copyOf(ringFilled[i]).also { it.sort() }
        return Stats(
            count = counts[i],
            avgNs = sums[i] / counts[i],
            minNs = mins[i],
            maxNs = maxs[i],
            p50Ns = percentile(sorted, 50),
            p95Ns = percentile(sorted, 95)
        )
    }

    /** Nearest-rank percentile over an ascending-sorted sample. */
    private fun percentile(sorted: LongArray, p: Int): Long {
        if (sorted.isEmpty()) return 0L
        val rank = (p * sorted.size + 99) / 100 // ceil(p/100 * n)
        return sorted[rank.coerceIn(1, sorted.size) - 1]
    }

    /**
     * One log line for the command that just ran, or null if nothing
     * was ever recorded. The "measured" wording is deliberate: these
     * are device-clock durations, never estimates.
     */
    @Synchronized
    fun summaryLine(): String? {
        val commandParts = Stage.entries
            .filter { it.perCommand && slots[it.ordinal] >= 0 }
            .map { "${it.label}=${formatDuration(slots[it.ordinal])}" }
        val aggregateParts = Stage.entries
            .filter { !it.perCommand }
            .mapNotNull { stage ->
                stats(stage)?.let { s ->
                    "${stage.label} avg=${formatDuration(s.avgNs)} " +
                        "p95=${formatDuration(s.p95Ns)} n=${s.count}"
                }
            }
        if (commandParts.isEmpty() && aggregateParts.isEmpty()) return null
        val sb = StringBuilder("Latency measured: ")
        if (commandParts.isNotEmpty()) {
            sb.append(commandParts.joinToString(" "))
            val actOrTotal = slots[Stage.ACT.ordinal] >= 0 ||
                slots[Stage.TOTAL.ordinal] >= 0
            if (actOrTotal) sb.append(" (act/total incl. waits+confirm)")
        }
        if (aggregateParts.isNotEmpty()) {
            if (commandParts.isNotEmpty()) sb.append(" | ")
            sb.append(aggregateParts.joinToString(" | "))
        }
        return sb.toString()
    }

    /** Test hook / fresh start: drop slots and aggregates. */
    @Synchronized
    fun reset() {
        counts.fill(0L)
        sums.fill(0L)
        mins.fill(Long.MAX_VALUE)
        maxs.fill(0L)
        ringPos.fill(0)
        ringFilled.fill(0)
        slots.fill(-1L)
    }

    /** 45us / 12.3ms / 2.1s — one decimal, ASCII only, locale-free. */
    fun formatDuration(ns: Long): String {
        val v = max(0L, ns)
        return when {
            v < 1_000_000L -> "${v / 1_000}us"
            v < 1_000_000_000L -> {
                val tenths = (v + 50_000L) / 100_000L
                "${tenths / 10}.${tenths % 10}ms"
            }
            else -> {
                val tenths = (v + 50_000_000L) / 100_000_000L
                "${tenths / 10}.${tenths % 10}s"
            }
        }
    }
}

/**
 * Single-answer gate for confirmation / voice-choice waits: the
 * first answer (overlay tap or spoken yes/no) wins, everything
 * after [close] (timeout, stop, already answered) is rejected, so
 * a late callback can never resurrect a finished confirmation.
 * Pure logic, JVM-tested in tests/Round3LatencyTest.kt; the engine
 * owns the actual waiting and listening around it.
 */
class SingleAnswerGate<T> {
    @Volatile
    private var value: T? = null

    @Volatile
    var closed: Boolean = false
        private set

    /** True if this answer was accepted (first, before close). */
    @Synchronized
    fun tryAnswer(answer: T): Boolean {
        if (closed || value != null) return false
        value = answer
        return true
    }

    /** Idempotent. After close, [tryAnswer] always rejects. */
    @Synchronized
    fun close() {
        closed = true
    }

    fun answer(): T? = value
}
