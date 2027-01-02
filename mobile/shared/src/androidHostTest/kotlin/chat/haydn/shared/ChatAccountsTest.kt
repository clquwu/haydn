package chat.haydn.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ChatAccountsTest {
    private fun id(n: Int) = "%064x".format(n)
    private fun account(n: Int, atMs: Long = 0, on: List<String> = emptyList()) = ChatAccount(id(n), id(n + 1000), "{}", "haydn.chat.account.$n", atMs, on)
    private fun chatOf(group: String, isOwner: Boolean = true, me: ChatAccount = testMe, peerAccountIdHex: String = "", peerSideIdHex: String = "", originOperatorUrl: String = "") =
        ConversationCryptoMeta(group, isOwner, "", "", peerAccountIdHex, me = me, peerSide = peerSideIdHex, originOperatorUrl = originOperatorUrl, peerDeviceIdHex = "phone")
    private val real = id(1)
    private val contact = id(2)
    private val group = id(3)
    private val request = id(4)
    private val key = id(5)
    /** As large as what the SDK makes: 3,391 bytes and 1,812 for each device. */
    private fun record(devices: Int) = buildJsonObject {
        put("devices", JsonArray(List(devices) { JsonObject(mapOf("public_key" to JsonPrimitive("k".repeat(1_795)))) }))
        put("signature", JsonPrimitive("s".repeat(3_360)))
    }
    private val who = WhoIAm(contact, chat = id(6), replyKey = key, proof = buildJsonObject { put("device", JsonPrimitive(id(7))) }, record = record(1))
    /** The largest that a phone sends: as many devices as an account can have, and a proof with its signature. */
    private val largest = who.copy(record = record(DevicePairingCrypto.MAX_DEVICES), proof = buildJsonObject { put("signature", JsonPrimitive("a".repeat(2_800))); put("nonce", JsonPrimitive(id(7))); put("device", JsonPrimitive(id(8))) })

    @Test fun whoAnsweredIsReadAsItWasWritten() {
        assertEquals(largest, ChatIdentity.read(ChatIdentity.write(largest)))
        // The signature is over the text, so not one character may change.
        assertEquals(largest.record.toString(), ChatIdentity.read(ChatIdentity.write(largest))!!.record.toString())
        assertNull(ChatIdentity.read(ChatIdentity.write(who.copy(account = "somebody"))))
        assertNull(ChatIdentity.read(""))
        assertNull(ChatIdentity.read("""{"account":"$contact","proof":{}}"""), "without the record a server would have to be asked")
    }

    @Test fun aDamagedOrHugeRecordIsRefusedWithoutACrash() {
        for (devices in 1..DevicePairingCrypto.MAX_DEVICES) assertTrue(ChatIdentity.fits(record(devices).toString()))
        assertTrue(!ChatIdentity.fits(record(DevicePairingCrypto.MAX_DEVICES + 1).toString()))
        val deep = "[".repeat(7_000) + "]".repeat(7_000)
        for (bad in listOf(deep, """{"devices":$deep}""")) {
            assertNull(ChatIdentity.read("""{"account":"$contact","proof":{},"record":$bad}"""))
            assertNull(ChatIdentity.read("""{"account":"$contact","proof":$bad,"record":{}}"""))
            assertNull(SealedIntroCrypto.openInviteIntro("""{"v":3,"name":"Eve","text":"Hi","who":{"account":"$contact","proof":{},"record":$bad}}"""))
        }
        for (bad in listOf("{", "null", "\u0000", """{"account":1}""", """{"account":"$contact","proof":{},"record":{"devices":[}}""")) assertNull(ChatIdentity.read(bad), bad)
    }

    @Test fun theNewerRecordOfSomebodyCounts() {
        assertEquals(listOf(HowNew.OLDER, HowNew.SAME, HowNew.NEXT, HowNew.LATER, HowNew.LATER), listOf(1L, 2L, 3L, 4L, 90L).map { HowNew.of(it, known = 2L) })
    }

    @Test fun aServerCanOnlyTellThatAnAnswerIsTheSame() {
        val first = ChatIdentity.hide("""{"group":"$group"}""", key, request, group)
        val again = ChatIdentity.hide("""{"group":"$group","renewed":true}""", key, request, group)
        fun mark(answer: String) = Json.decodeFromString<HiddenAnswer>(answer).mark
        assertEquals(mark(first), mark(again))
        assertNotEquals(mark(first), mark(ChatIdentity.hide("{}", key, request, id(9))))
        assertTrue(group !in first && request !in first && Regex("[0-9a-f]{64}").matches(mark(first)))
        assertEquals("""{"group":"$group"}""", ChatIdentity.reveal(first, key, request))
        assertNull(ChatIdentity.reveal(first, key, id(9)))
        assertNull(ChatIdentity.reveal(first, id(9), request))
        // Nobody can answer openly in place of the one who was asked.
        assertNull(ChatIdentity.reveal("""{"group":"$group"}""", key, request))
    }

    @Test fun itsLengthTellsNothing() {
        fun length(text: String) = Json.decodeFromString<HiddenAnswer>(ChatIdentity.hide(text, key, request, group)).sealed.length
        assertEquals(length("a"), length("a".repeat(35_000)))
        // Longer than any phone makes: everything about the chat takes about 15 KB, and the rest is who answered.
        assertTrue(15_500 + ChatIdentity.write(largest).length < 35_000)
        assertTrue(length("a") < 48 * 1024 - 100, "a server takes no more")
        assertFails { length("a".repeat(36_000)) }
    }

    @Test fun aRequestByUsernameSaysWhoAsksOnlyInside() {
        val private = X25519.generatePrivateKey()
        val public = X25519.publicFromPrivate(private).toHexLower()
        val asks = largest
        fun seal(hello: String, who: WhoIAm) = SealedIntroCrypto.sealUsernameRequest(public, "about", "Alice", hello, who, SetupOffer(id(10), id(11)))
        val sealed = seal("Hi!".repeat(HaydnConstants.MAX_INTRO_TEXT_BYTES / 3), asks)
        assertTrue(sealed.length <= 24 * 1024, "A server takes no more: ${sealed.length}")
        assertEquals(sealed.length, seal("Hi", who).length, "it would tell how many devices somebody has")
        // Even a hello that takes the most room as text.
        assertEquals(sealed.length, seal("\"".repeat(HaydnConstants.MAX_INTRO_TEXT_BYTES), asks).length)
        assertTrue(contact !in sealed)
        val opened = SealedIntroCrypto.openUsernameRequest(private.toHexLower(), public, "about", sealed)
        assertEquals(asks, opened.who)
        assertEquals("Alice", opened.displayName)
        assertFails { SealedIntroCrypto.openUsernameRequest(private.toHexLower(), public, "something else", sealed) }
        // Only this one form is opened, whatever a server makes of it.
        for (number in listOf(0, 1, 2, 4)) {
            assertFails { SealedIntroCrypto.openUsernameRequest(private.toHexLower(), public, "about", sealed.replace("\"v\":3", "\"v\":$number")) }
        }
    }

    @Test fun aHelloSaysWhoAsks() {
        val hello = SealedIntroCrypto.encodeInviteIntro("Alice", "Hi", who = who)
        assertEquals(SealedInviteIntro(name = "Alice", text = "Hi", who = who), SealedIntroCrypto.openInviteIntro(hello))
        for (other in listOf(SealedIntroCrypto.encodeInviteIntro("Ä", "\"\n".repeat(256), largest, SetupOffer(id(10), id(11))), hello)) {
            // The SDK writes it as hex, and adds about 1.5 KB.
            assertTrue(2 * other.length + 3_000 < 40 * 1024, "a server takes no more")
            assertTrue(SealedIntroCrypto.openInviteIntro(other)?.let { it.who != largest || it.setup != null } == true, "the chat can begin on nodes")
            assertEquals(SealedIntroCrypto.BUCKET_BYTES, other.encodeToByteArray().size, "it would tell how many devices somebody has")
        }
        assertNull(SealedIntroCrypto.openInviteIntro(SealedIntroCrypto.encodeInviteIntro("Alice", "Hi", who = who.copy(account = "somebody"))))
    }

    @Test fun aGroupHasAccountsOfItsOwn() {
        val now = 100L * 24 * 3_600_000
        fun account(n: Int, daysOld: Int = 1) = this.account(n).copy(createdAtMs = now - daysOld * 24L * 3_600_000)
        val empty = SmallGroupMeta(group, "Group", contact, listOf(contact, real), shared = testSecrets)
        val chat = chatOf(id(40), isOwner = true, me = account(41), peerAccountIdHex = contact, peerSideIdHex = id(42))
        fun bundle(meta: SmallGroupMeta, isOver: Boolean = false) = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = real, conversations = listOf(BetaConversation(id = group, coppiceGroupIdHex = group, title = "Group", peerAccountIdHex = "", isGroup = true, isReadOnlyArchive = isOver))),
            conversationMeta = mapOf(id(40) to chat), smallGroups = mapOf(group to meta), spareAccounts = listOf(account(43), account(44)),
        )
        // Not that of the chat with its maker, and not the one for the boxes, which is the maker's.
        for (use in AccountUse.entries) assertNull(bundle(empty.copy(me = account(45))).accountFor(use, group, now))
        val both = bundle(empty).withAccountFor(AccountUse.FILES, group, account(43)).withAccountFor(AccountUse.CALLS, group, account(44))
        val meta = both.smallGroups.getValue(group)
        assertEquals(id(43) to id(44), both.accountFor(AccountUse.FILES, group, now)?.accountIdHex to both.accountFor(AccountUse.CALLS, group, now)?.accountIdHex)
        assertEquals(chat, both.conversationMeta[id(40)])
        assertEquals(emptyList(), both.spareAccounts, "nothing else may get the same one")
        assertEquals(setOf(id(41), id(43), id(44)), both.chatAccounts().mapTo(HashSet()) { it.accountIdHex }, "or their keys would be erased")
        // The server forgets it after 30 days, and its files are there for 7.
        assertNull(bundle(empty.copy(sendsAs = account(43, daysOld = 21))).accountFor(AccountUse.FILES, group, now))
        assertEquals(both, both.withoutAccountsOfClosedChats())
        val left = bundle(meta.copy(me = account(45)), isOver = true).withoutAccountsOfClosedChats().smallGroups.getValue(group)
        assertEquals(listOf(id(45), null, null), listOf(left.me, left.sendsAs, left.callsAs).map { it?.accountIdHex })
    }

    @Test fun aPrivateChatCallsWithAnAccountOfItsOwn() {
        val now = 100L * 24 * 3_600_000
        fun account(n: Int, daysOld: Int = 1) = this.account(n).copy(createdAtMs = now - daysOld * 24L * 3_600_000)
        val before = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = real, conversations = listOf(BetaConversation(id = group, coppiceGroupIdHex = group, title = "Bob", peerAccountIdHex = contact))),
            conversationMeta = mapOf(group to chatOf(group, me = account(41, daysOld = 90), peerAccountIdHex = contact)), spareAccounts = listOf(account(43), account(44)),
        )
        // Never that of the chat, however old or new it is.
        assertNull(before.accountFor(AccountUse.CALLS, group, now))
        assertEquals(id(41), before.accountFor(AccountUse.FILES, group, now)?.accountIdHex)
        val after = before.withAccountFor(AccountUse.CALLS, group, account(43))
        assertEquals(id(43) to id(41), after.accountFor(AccountUse.CALLS, group, now)?.accountIdHex to after.accountFor(AccountUse.FILES, group, now)?.accountIdHex)
        assertEquals(id(41), after.conversationMeta.getValue(group).me.accountIdHex, "the chat keeps its own")
        assertEquals(setOf(id(41), id(43), id(44)), after.chatAccounts().mapTo(HashSet()) { it.accountIdHex }, "or its keys would be erased")
        assertEquals(listOf(id(44)), after.spareAccounts.map { it.accountIdHex }, "no other chat gets the same one")
        assertNull(before.withAccountFor(AccountUse.CALLS, group, account(43, daysOld = 21)).accountFor(AccountUse.CALLS, group, now), "the server forgets it")
        assertEquals(after, after.withoutAccountsOfClosedChats())
        val archived = after.copy(appState = after.appState.copy(conversations = after.appState.conversations.map { it.copy(isReadOnlyArchive = true) })).withoutAccountsOfClosedChats()
        assertEquals(id(41) to null, archived.conversationMeta.getValue(group).let { it.me.accountIdHex to it.callsAs })
    }

    /** It sees the IP address. */
    @Test fun noServerThatOnlyPassesOnLearnsOfTheAccountOfAChat() {
        fun listed(name: String, operator: String) = ListedServer("https://$name.example", operator, "", "0".repeat(64), known = operator == "Haydn")
        val list = ServerList(1, 1, listOf(listed("a", "Haydn"), listed("b", "Haydn"), listed("ny", "Club")))
        val choice = ServerChoice(list)
        val ny = "https://ny.example"
        val chat = chatOf(group, me = account(41), originOperatorUrl = "https://a.example").copy(callsAs = account(42), secondOperatorUrl = "https://b.example")
        val other = id(50)
        val bundle = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = real, relayUrls = listOf("https://a.example", "https://b.example")), conversationMeta = mapOf(group to chat),
            spaceAccounts = mapOf("sp-1" to SpaceAccount("", keys = account(46), callsAs = account(47))),
            smallGroups = mapOf(other to SmallGroupMeta(other, "Group", contact, listOf(contact, real), shared = testSecrets, sendsAs = account(43), callsAs = account(44))), spareAccounts = listOf(account(45)),
        )
        val all = bundle.chatAccounts()
        assertEquals(6, all.size)
        assertEquals(setOf(id(42), id(44), id(45), id(47)), all.filter { bundle.mayLearnOf(it, "$ny/", choice) }.mapTo(HashSet()) { it.accountIdHex }, "only those for calls, and one without any use yet")
        assertTrue(!bundle.mayLearnOf(account(46), ny, choice), "the one that a Space knows")
        for (keeper in listOf("https://a.example", "https://b.example", "https://mine.example")) assertTrue(all.all { bundle.mayLearnOf(it, keeper, choice) })
        // Somebody entered it, or their contact did.
        assertTrue(all.all { bundle.copy(appState = bundle.appState.copy(relayUrls = listOf(ny))).mayLearnOf(it, ny, choice) })
        val there = bundle.copy(conversationMeta = mapOf(group to chat.copy(secondOperatorUrl = ny)))
        assertTrue(there.mayLearnOf(account(41), ny, choice) && !there.mayLearnOf(account(43), ny, choice))
    }

    /** For all the code: signing one of these with the real account throws, see `signHttpRequestProofJson`. */
    @Test fun theRealAccountAsksForNothingThatIsAboutAChatOrASpace() {
        val server = "/origin/server.example"
        for (path in listOf("/v1/blobs/$group", "/v1/delivery/groups/$group/close", "/v1/invites", "/v1/invites/$request/decision", "/v1/boxes", "/v1/boxes/$group/close", "/v1/mailbox/caps", "/v1/owner/$group/session",
            "/v1/session", "/v1/spaces", "/v1/spaces/$group/join", "/v1/spaces/$group/hubs", "/v1/news/name", "/v1/turn/credentials")) {
            assertTrue(isOnlyForChatAccounts(server + path), path)
        }
        for (path in listOf("/v1/handles/inbox/$real", "/v1/handles/requests/1/decision", "/v1/backup/slots/$group", "/v1/vouchers", "/v1/changes/name")) {
            assertTrue(!isOnlyForChatAccounts(server + path), path)
        }
    }

    /** What a server would like to get. */
    @Test fun aRequestThatTheServerCouldReadIsNotLookedAt() {
        val json = Json { ignoreUnknownKeys = true }
        fun from(server: String) = json.decodeFromString<PendingHandleRequest>(server)
        val fields = """"id":1,"handle":"bob","sender_account":"$contact","created_at_ms":1"""
        val sealed = from("""{$fields,"sealed_request_json":"{}","intro_proof_json":"{}","client_request_id":"$request"}""")
        assertTrue(sealed.isSealed)
        assertTrue(!from("""{$fields,"sender_display_name":"Eve","intro_text":"Hi","intro_proof_json":"{}","client_request_id":"$request"}""").isSealed)
        assertTrue(!sealed.copy(introProofJson = "").isSealed && !sealed.copy(clientRequestId = "").isSealed)
        val named = from("""{$fields,"sender_display_name":"Eve","intro_text":"Hi"}""")
        assertEquals("" to "", named.senderDisplayName to named.introText, "names only come from what was sealed")
    }

    @Test fun whatNamesAChatIsSignedWithItsAccount() {
        val invite = "ab".repeat(16)
        val bundle = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = real),
            conversationMeta = mapOf(
                group to chatOf(group, isOwner = true, me = account(20), peerAccountIdHex = contact, peerSideIdHex = id(21)),
            ),
            pendingOutgoingInvites = mapOf(invite to PendingOutgoingInvite(invite, id(22), "", "", "", expiresAtMs = 1L, me = account(23), sealedIntroJson = "{}", creatorReal = "real", replyKeyHex = "")),
        )
        assertEquals(id(20), bundle.accountNamedIn("/v1/delivery/groups/$group/mirror")?.accountIdHex)
        assertEquals(id(20), bundle.accountNamedIn("/v1/mailbox/enroll-$group-to-owner?after=3")?.accountIdHex)
        assertEquals(id(23), bundle.accountNamedIn("/v1/invites/$invite/decision")?.accountIdHex)
        assertNull(bundle.accountNamedIn("/v1/delivery/groups/${id(30)}/close"))
        assertNull(bundle.accountNamedIn("/v1/handles/inbox/$real"))
        // Longer than an ID, so it isn't one.
        assertNull(bundle.accountNamedIn("/v1/blobs/$group$group"))
        val chat = bundle.conversationMeta.getValue(group)
        assertEquals(id(20) to id(21), bundle.mySide(chat) to chat.peerSide)
        // The names of alerts are of the side that the other phone knows.
        assertEquals(wakeChannel(group, id(20)), bundle.ownWakeChannel(group))
    }

    @Test fun findsEveryAccountInUse() {
        val bundle = PersistedBetaBundle(
            spareAccounts = listOf(account(50)),
            conversationMeta = mapOf(group to chatOf(group, isOwner = true, me = account(51))),
            pendingOutgoingHandles = mapOf("bob" to PendingOutgoingHandleRequest(handle = "bob", targetAccount = contact, targetDisplayName = "@bob", askedBy = account(52), me = account(53), requestId = "ab".repeat(32), createdAtMs = 0, replyKeyHex = "")),
        )
        assertEquals(setOf(50, 51, 52, 53).map(::id).toSet(), bundle.chatAccounts().map { it.accountIdHex }.toSet())
        assertEquals(emptyList(), bundle.withoutSpare(account(50)).spareAccounts)
        assertEquals(listOf(id(50)), bundle.goodSpares(SPARE_LIFE_MS - 1).map { it.accountIdHex })
        assertEquals(emptyList(), bundle.goodSpares(SPARE_LIFE_MS))
    }

    @Test fun asksForEachAccountThatWaits() {
        val bundle = PersistedBetaBundle(
            pendingOutgoingHandles = mapOf(
                "bob" to PendingOutgoingHandleRequest(handle = "bob", targetAccount = contact, targetDisplayName = "@bob", originOperatorUrl = "https://a.example/", askedBy = account(60), me = account(61), requestId = "ab".repeat(32), createdAtMs = 0, replyKeyHex = ""),
                "eve" to PendingOutgoingHandleRequest(handle = "eve", targetAccount = id(9), targetDisplayName = "@eve", originOperatorUrl = "https://b.example", askedBy = account(62), me = account(63), requestId = "ab".repeat(32), createdAtMs = 0, replyKeyHex = ""),
            ),
        )
        // The one for the chat isn't named together with the request.
        assertEquals(listOf(id(60)), bundle.accountsThatWait("https://a.example").map { it.accountIdHex })
    }

    @Test fun remembersItsNamesUntilTheyAreErased() {
        val file = File.createTempFile("names", "").apply { delete() }
        try {
            ChatAccountNames(file).run { add("a"); add("b"); remove("a") }
            assertEquals(setOf("b"), ChatAccountNames(file).all().keys)
        } finally {
            file.delete()
        }
    }

    @Test fun replaysEarlierStatementRevisionsOn409WhenMovingToANewServer() = kotlinx.coroutines.runBlocking {
        val acct = id(42)
        val rev1 = """{"revision":1,"sig":"one"}"""
        val rev2 = """{"revision":2,"sig":"two"}"""
        val posts = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, String?>>()
        val knownRev = java.util.concurrent.atomic.AtomicLong(0L)
        localServer().onRequest { socket, head, body ->
            val (method, path) = head.split(" ")
            val proofHeader = head.lineSequence().firstOrNull { it.startsWith("x-haydn-proof:", ignoreCase = true) }?.substringAfter(':')?.trim()
            when {
                method == "GET" && path.endsWith("/statements/latest") ->
                    if (knownRev.get() == 0L) socket.reply("404 Not Found")
                    else socket.reply("200 OK", """{"revision":${knownRev.get()}}""".toByteArray())
                method == "POST" && "/statements" in path -> {
                    posts += Triple(path, body, proofHeader)
                    val rev = Json.parseToJsonElement(body).jsonObject["revision"]!!.jsonPrimitive.content.toLong()
                    if (rev != knownRev.get() + 1L) socket.reply("409 Conflict")
                    else {
                        knownRev.set(rev)
                        socket.reply("200 OK", """{"ok":true}""".toByteArray())
                    }
                }
                else -> socket.reply("404 Not Found")
            }
        }.use { server ->
            val relay = HttpRelayClient(
                operatorUrls = listOf(server.url),
                autoTwoHopOhttp = false,
            )
            val restored = ChatAccount(acct, id(43), rev2, "haydn.chat.account.42", 0L, earlierStatements = listOf(rev1))
            relay.publishAccountStatement(
                restored.accountIdHex,
                restored.statementJson,
                requireAllOperators = true,
                allowOutage = false,
                forChat = true,
                earlierStatements = restored.earlierStatements,
                proofForOp = { body ->
                    val text = body.decodeToString()
                    if (text != rev2) throw IllegalArgumentException("Must only sign current statementJson, got $text")
                    val signer: OperatorProofSigner = { origin -> "proof:$origin:$text" }
                    signer
                },
            )
            assertEquals(2L, knownRev.get())
            assertEquals(3, posts.size)
            assertTrue("chat=1" in posts[0].first && "\"revision\":2" in posts[0].second && posts[0].third?.endsWith(":$rev2") == true)
            assertTrue("chat=1" in posts[1].first && "\"revision\":1" in posts[1].second && posts[1].third == null)
            assertTrue("chat=1" !in posts[2].first && "\"revision\":2" in posts[2].second && posts[2].third == null)
        }
    }
}
