package chat.haydn.ui.model

/**
 * The shared fixture from ui-proposals.md §2. "Today" is Wednesday 25 November.
 *
 * Recovery words are illustrative only. Never ship a fixed phrase.
 */
object FixtureState {

    fun sample(privacyClaims: Boolean = true): HaydnFixture {
        val heldExplanation = if (privacyClaims) {
            "Lucía's phone hasn't been online for 8 days. Your message is stored encrypted on the " +
                "network and will arrive when it is."
        } else {
            "Lucía's phone hasn't been online for 8 days. Your message is stored on the network " +
                "and will arrive when it is."
        }

        return HaydnFixture(
            meName = "Maya Okafor",
            meHandle = "@maya_o",
            meInitials = "MO",
            syncStatus = "Up to date · checked 09:41",
            contactRequestsCount = 2,
            wordsSaved = true,
            conversations = conversations(heldExplanation),
            activeConversationTitle = "Jonas Weber",
            activeConversationTrust = TrustState.Verified(dateLabel = "12 Nov"),
            activeConversationDevicesLabel = "2 devices",
            threadMessages = jonasThread(),
            parkedNote = heldExplanation,
            recoveryWords = RECOVERY_WORDS,
            devices = devices(),
            privacyClaims = privacyClaims,
        )
    }

    /** The file states every variant's file card must cover (§2): direct, relay, Sia and expired. */
    val fileStates: List<FileAttachment> = listOf(
        FileAttachment("table-confirmation.pdf", "182 KB", FileTransport.Direct),
        FileAttachment("chapter-4-notes.pdf", "2.1 MB", FileTransport.Relay),
        FileAttachment(
            name = "lyon-weekend.zip",
            sizeLabel = "48.2 MB",
            transport = FileTransport.Sia(
                expiryLabel = "2 Dec",
                downloadingProgress = 30f / 48.2f,
                progressLabel = "30 of 48.2 MB",
            ),
        ),
        FileAttachment("rehearsal-notes.pdf", "640 KB", FileTransport.Expired),
    )

    private val RECOVERY_WORDS = listOf(
        "orbit", "velvet", "meadow", "cousin", "timber", "almost",
        "spirit", "glance", "rescue", "ladder", "humble", "canyon",
        "oyster", "window", "brave", "kitchen", "echo", "tunnel",
        "credit", "sunset", "island", "pepper", "frozen", "garden",
    )

    private fun conversations(heldExplanation: String): List<ConversationItem> = listOf(
        // Rows 1–8: exactly as §2.
        person(
            id = "jonas", title = "Jonas Weber", initials = "JW",
            trust = TrustState.Verified("12 Nov"),
            preview = "Landed. The train to Lyon leaves at 14:10. Still on for dinner?",
            time = "09:41", unread = 2,
        ),
        group(
            id = "book-club", title = "Book club", members = 14, initials = "BC",
            sender = "Inès", preview = "I'll bring the second volume, we can split chapters 4–6",
            time = "09:12", unread = 5,
        ),
        person(
            id = "amara", title = "Amara Diallo", initials = "AD",
            trust = TrustState.KeyChanged("Amara’s device changed. Sending is paused until you start a new chat."),
            sender = "You", preview = "Sent you the lease, take your time",
            time = "08:30", keyChanged = true,
        ),
        group(
            id = "flat-3b", title = "Flat 3B", members = 4, initials = "F3",
            sender = "Theo", preview = "Boiler repair Thursday between 8 and 10",
            time = "Yesterday",
        ),
        person(
            id = "kenji", title = "Kenji Mori", initials = "KM",
            trust = TrustState.Unverified,
            sender = "You", preview = "See you at the station",
            time = "Mon", tail = DeliveryState.Failed,
        ),
        group(
            id = "choir-tenors", title = "Choir (tenors)", members = 23, initials = "CT",
            preview = "Rehearsal moved to 19:30, same room", time = "Sun",
        ),
        person(
            id = "dad", title = "Dad", initials = "D",
            trust = TrustState.Verified(""),
            preview = "Call me when you can, nothing urgent", time = "Sat",
        ),
        person(
            id = "lucia", title = "Lucía Fernández", initials = "LF",
            trust = TrustState.Verified(""),
            sender = "You", preview = "Photos from Sunday", time = "18 Nov",
            tail = DeliveryState.Held(recipientFirstName = "Lucía", explanation = heldExplanation),
        ),
        // Rows 9–15: below the fold, older than 18 Nov. §2 gives only titles and sizes;
        // the preview lines and dates here are filler so the rows render fully.
        person(
            id = "priya", title = "Priya Raman", initials = "PR", trust = TrustState.Unverified,
            preview = "Thanks for the recipe, it worked first time", time = "16 Nov",
        ),
        group(
            id = "running-club", title = "Running club", members = 31, initials = "RC",
            sender = "Marta", preview = "Sunday long run starts at 8 from the bridge", time = "15 Nov",
        ),
        person(
            id = "tomas", title = "Tomás Silva", initials = "TS", trust = TrustState.Unverified,
            sender = "You", preview = "Sounds good, talk next week", time = "12 Nov",
        ),
        person(
            id = "grandma", title = "Grandma", initials = "G", trust = TrustState.Unverified,
            preview = "Lovely to hear your voice yesterday", time = "10 Nov",
        ),
        group(
            id = "studio-team", title = "Studio team", members = 9, initials = "ST",
            sender = "Kofi", preview = "Final files are in the shared folder", time = "7 Nov",
        ),
        person(
            id = "ana", title = "Ana Lima", initials = "AL", trust = TrustState.Unverified,
            preview = "See you Friday!", time = "3 Nov",
        ),
        group(
            id = "neighbours", title = "Neighbours", members = 47, initials = "NB",
            sender = "Leo", preview = "Street party moved to next Saturday", time = "29 Oct",
        ),
    )

    private fun jonasThread(): List<ChatMessage> = listOf(
        ChatMessage(
            id = "m1", senderName = "Jonas", fromMe = false,
            text = "Landed. Bags took forever.", file = null,
            timeLabel = "09:38", delivery = null, isFirstInRun = true, isLastInRun = false,
        ),
        ChatMessage(
            id = "m2", senderName = "Jonas", fromMe = false,
            text = "The train to Lyon leaves at 14:10. Still on for dinner?", file = null,
            timeLabel = "09:41", delivery = null, isFirstInRun = false, isLastInRun = true,
        ),
        ChatMessage(
            id = "m3", senderName = null, fromMe = true,
            text = "Yes! Booked the place by the river, 20:00.", file = null,
            timeLabel = "09:43", delivery = DeliveryState.Delivered,
            isFirstInRun = true, isLastInRun = false,
        ),
        ChatMessage(
            id = "m4", senderName = null, fromMe = true, text = null,
            file = FileAttachment("table-confirmation.pdf", "182 KB", FileTransport.Direct),
            timeLabel = "09:43", delivery = DeliveryState.Delivered,
            isFirstInRun = false, isLastInRun = true,
        ),
        ChatMessage(
            id = "m5", senderName = "Jonas", fromMe = false, text = null,
            file = FileAttachment(
                name = "lyon-weekend.zip",
                sizeLabel = "48.2 MB",
                transport = FileTransport.Sia(
                    expiryLabel = "2 Dec",
                    downloadingProgress = 30f / 48.2f,
                    progressLabel = "30 of 48.2 MB",
                ),
            ),
            timeLabel = "09:46", delivery = null, isFirstInRun = true, isLastInRun = true,
        ),
        ChatMessage(
            id = "m6", senderName = null, fromMe = true,
            text = "Perfect. See you tonight.", file = null,
            timeLabel = "09:47", delivery = DeliveryState.Delivered,
            isFirstInRun = true, isLastInRun = true,
        ),
    )

    private fun devices(): List<LinkedDevice> = listOf(
        LinkedDevice(
            id = "pixel-8", name = "Pixel 8", subtitle = "Since 2 Nov",
            isCurrent = true, isRemoved = false,
            readyCount = null, totalCount = null, waiting = emptyList(),
        ),
        LinkedDevice(
            id = "firefox-windows", name = "Firefox on Windows", subtitle = "Linked today",
            isCurrent = false, isRemoved = false,
            readyCount = 12, totalCount = 15,
            waiting = listOf(
                WaitingConversation("Book club", "Opens here when Inès is online"),
                WaitingConversation("Choir (tenors)", "Opens here when Marek is online"),
                WaitingConversation("Flat 3B", "Opens here when Theo is online"),
            ),
        ),
        LinkedDevice(
            id = "pixel-6", name = "Pixel 6", subtitle = "3 Oct",
            isCurrent = false, isRemoved = true,
            readyCount = null, totalCount = null, waiting = emptyList(),
        ),
    )

    private fun person(
        id: String,
        title: String,
        initials: String,
        trust: TrustState,
        preview: String,
        time: String,
        sender: String? = null,
        unread: Int = 0,
        tail: DeliveryState? = null,
        keyChanged: Boolean = false,
    ) = ConversationItem(
        id = id, title = title, isGroup = false, memberCount = null, initials = initials,
        trust = trust, previewText = preview, previewSender = sender, timeLabel = time,
        unreadCount = unread, tailState = tail, hasKeyChangeWarning = keyChanged,
    )

    private fun group(
        id: String,
        title: String,
        members: Int,
        initials: String,
        preview: String,
        time: String,
        sender: String? = null,
        unread: Int = 0,
    ) = ConversationItem(
        id = id, title = title, isGroup = true, memberCount = members, initials = initials,
        trust = TrustState.Unverified, previewText = preview, previewSender = sender,
        timeLabel = time, unreadCount = unread, tailState = null, hasKeyChangeWarning = false,
    )
}
