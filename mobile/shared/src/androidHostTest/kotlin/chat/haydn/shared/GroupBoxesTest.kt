package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What happens to the saved state in groups. */
class GroupBoxesTest {
    private val group = "ab".repeat(32)
    private val me = "01".repeat(32)
    private val bob = "02".repeat(32)
    private val carol = "03".repeat(32)
    private val now = 1_000_000L

    private fun box(n: Int) = GroupBox("https://relay$n.example", n.toString().repeat(64), "f".repeat(64))
    private fun intro(public: ByteArray) = GroupIntro("statement", public.toHexLower())
    private var rosters = 10L
    private fun roster(title: String, vararg people: Pair<String, String>) = GroupRoster(title, people.map { GroupRoster.Member(it.first, it.second) }, number = ++rosters)

    private fun bundle(secrets: GroupSecrets, owner: String = me, vararg messages: BetaMessage) = PersistedBetaBundle(
        smallGroups = mapOf(group to SmallGroupMeta(group, "Trip", owner, listOf(me, bob, carol), mapOf(me to "Me", bob to "Bob", carol to "Carol"), shared = secrets)),
        appState = HaydnAppState(
            isOnboarded = true, meAccountIdHex = me, meName = "Me",
            conversations = listOf(
                BetaConversation(group, group, "Trip", "", isGroup = true, memberNames = listOf("Me", "Bob", "Carol"), messages = messages.toList()),
                BetaConversation("chat", "chat", "Bobby", bob),
            ),
        ),
    )
    private fun started() = GroupSecrets.new(now).changed(group, me, roster("Trip", me to "Me", bob to "Bob", carol to "Carol"), listOf(box(1), box(2)), now, ::intro)
    private fun mine(id: String, delivery: BetaDeliveryStatus = BetaDeliveryStatus.QUEUED_OFFLINE) =
        BetaMessage(id, fromMe = true, senderName = null, text = "Hi", createdAtMs = now, timeLabel = "", delivery = delivery)
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun GroupSecrets.key() = kotlin.io.encoding.Base64.decode(publicKey)
    private fun PersistedBetaBundle.chat() = appState.conversations.first { it.id == group }
    private fun PersistedBetaBundle.meta() = smallGroups.getValue(group)
    private fun PersistedBetaBundle.notices() = chat().messages.filter { it.isNotice }.map { it.text }
    private fun PersistedBetaBundle.posted(boxes: Int = 2): PersistedBetaBundle {
        var next = this
        for (n in 1..boxes) while (true) {
            val post = next.meta().shared.nextFor(box(n).id) ?: break
            next = next.withPosted(group, box(n).id, post, number = 1)
        }
        return next
    }

    @Test
    fun a_message_is_sent_once_one_server_has_it() {
        val waiting = bundle(started().withEvent(group, me, byteArrayOf(1), now, "m", "", ::intro), messages = arrayOf(mine("m")))
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, waiting.withPostsSettled(group).chat().messages.single().delivery)
        val one = waiting.posted(boxes = 1)
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, one.chat().messages.single().delivery)
        assertTrue(one.meta().shared.posts.isNotEmpty(), "the second server still gets it")
        assertTrue(one.posted().meta().shared.posts.isEmpty())
    }

    @Test
    fun a_message_that_nothing_waits_for_any_more_has_failed() {
        val lost = bundle(started(), messages = arrayOf(mine("m")))
        assertEquals(BetaDeliveryStatus.FAILED, lost.withPostsSettled(group).chat().messages.single().delivery)
    }

    @Test
    fun a_deleted_message_that_was_not_sent_never_goes_out() {
        val waiting = bundle(started().withEvent(group, me, byteArrayOf(1), now, "m", "", ::intro), messages = arrayOf(mine("m")))
        val before = waiting.meta().shared.posts.size
        val deleted = waiting.withGroupChange(group, MessageChange("m", mine = true, atMs = now + 1))
        assertTrue(deleted.meta().shared.posts.none { it.eventIdHex == "m" })
        assertEquals(before, deleted.meta().shared.posts.size, "an empty one takes its number, so nobody misses it")
        assertTrue(deleted.chat().messages.single().isDeleted)
        val sent = waiting.posted(boxes = 1).withGroupChange(group, MessageChange("m", mine = true, atMs = now + 1))
        assertTrue(sent.meta().shared.posts.any { it.eventIdHex == "m" }, "whoever reads the other server needs it to know what was deleted")
    }

    @Test
    fun the_owners_list_says_who_came_and_went_and_names_that_the_user_knows_stay() {
        val dave = "04".repeat(32)
        val before = bundle(started().copy(hasRoster = false), owner = bob)
        val old = roster("Trip", bob to "Robert", me to "X", carol to "Carol")
        val first = before.withRoster(group, old, now)
        assertEquals(emptyList(), first.notices(), "nothing changed, this phone just hears of it")
        assertEquals("Bobby", first.meta().memberDisplayNames[bob])
        assertEquals("Me", first.meta().memberDisplayNames[me])
        val changed = first.withRoster(group, roster("Summer", bob to "Robert", me to "X", dave to "Carol"), now)
        assertEquals(listOf("Carol was added.", "Carol is no longer in this group.", "The group is now called “Summer”."), changed.notices())
        assertEquals("Summer", changed.chat().title)
        assertEquals(changed, changed.withRoster(group, old, now), "somebody sent the older one again")
        assertEquals(setOf(bob, me, dave), changed.meta().memberAccountIds.toSet())
        assertEquals(changed, changed.withRoster(group, roster("Other", bob to "Robert"), now), "a list without this account isn't for it")
    }

    @Test
    fun a_new_name_reaches_members_who_do_not_chat_with_that_person() {
        val mine = bundle(started())
        assertTrue(mine.withNameInGroups(carol, "Caroline").meta().shared.plans.roster, "the owner's phone tells the others")
        assertTrue(mine.withNameInGroups(me, "Alicia").meta().shared.plans.roster, "also of the owner's own name")
        assertEquals(mine.meta(), mine.withNameInGroups(carol, "Carol").meta())
        assertFalse(bundle(started(), owner = bob).withNameInGroups(carol, "Caroline").meta().shared.plans.roster)

        val first = bundle(started().copy(hasRoster = false), owner = bob).withRoster(group, roster("Trip", bob to "Robert", me to "X", carol to "Carol"), now)
        val told = first.withRoster(group, roster("Trip", bob to "Rob", me to "Y", carol to "Caroline"), now)
        assertEquals(listOf("Carol is now called Caroline"), told.notices(), "names that the user knows somebody by stay")
        assertEquals("Caroline", told.meta().memberDisplayNames[carol])
    }

    @Test
    fun when_somebody_leaves_the_owner_changes_the_key_and_without_the_owner_it_is_over() {
        val left = bundle(started()).withMemberLeft(group, carol, now)
        assertEquals(listOf("Carol left."), left.notices())
        assertEquals(GroupPlans(roster = true, newKey = true, newBoxes = true), left.meta().shared.plans)
        val other = bundle(started(), owner = bob)
        assertTrue(other.withMemberLeft(group, carol, now).meta().shared.plans.isEmpty, "that is up to the owner")
        val closed = other.withMemberLeft(group, bob, now)
        assertTrue(closed.chat().isReadOnlyArchive)
        assertEquals("Bob closed this group.", closed.chat().archiveDividerNote)
        assertTrue(closed.openGroups().isEmpty())
    }

    @Test
    fun a_replaced_phone_gets_nothing_new_and_the_new_one_gets_a_key_of_its_own() {
        val before = bundle(started().copy(letIn = mapOf(bob to KeyPhone("bobs", 4), carol to KeyPhone("old", 3)))).posted()
            .copy(waitingGroupEvents = mapOf(carol to listOf(WaitingGroupEvent(group, "e", "", GROUP_KEYS))))
        assertEquals(before, before.withoutKeysOfGonePhones(carol, setOf("old", "browser"), 4), "a new browser changes nothing")
        assertEquals(before, before.withoutKeysOfGonePhones(carol, setOf("older"), 2), "a record from before that phone says nothing")
        val lost = before.withoutKeysOfGonePhones(carol, setOf("new"), 4)
        val secrets = lost.meta().shared
        assertFalse(carol in secrets.slots || carol in secrets.letIn || carol in lost.waitingGroupEvents)
        assertEquals(before.meta().memberAccountIds, lost.meta().memberAccountIds, "for the others, she never left")
        assertTrue(lost.notices().single().orEmpty().startsWith("Carol has a new phone and is in again once your chat with them is set up there."))
        assertTrue(secrets.plans.holdsUp)
        assertEquals(lost, lost.withoutKeysOfGonePhones(carol, setOf("new", "browser"), 5), "and that only once")
        val next = secrets.changed(group, me, lost.meta().roster(), listOf(box(3)), now, ::intro)
        assertTrue(carol in next.toInvite, "it goes out through the chat with the new phone")
        assertFalse(next.slots.getValue(carol) == before.meta().shared.slots[carol], "what the old phone has opens nothing new")
        assertEquals(next.key.number, next.since[carol], "and the new one gets nothing from before")
        assertFalse(next.copy(letIn = next.letIn + (carol to KeyPhone("new", 4))).isFromGonePhone(carol, setOf("new"), 5))
        val letter = next.posts.first { it.left == listOf(box(1).id, box(2).id) }
        val old = GroupSecrets.joining(1, before.meta().shared.key.keyHex, before.meta().shared.slots.getValue(carol), listOf(box(1)), emptyMap(), me, secrets.publicKey)
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        val opened = assertNotNull(old.open(group, kotlin.io.encoding.Base64.decode(letter.message))).second.letter as GroupLetter.NewKey
        assertNull(old.withNewKey(group, opened, now))
    }

    @Test
    fun a_server_that_says_it_can_not_hold_groups_gets_nothing_and_the_group_waits() {
        for (status in listOf("404 Not Found", "405 Method Not Allowed", "501 Not Implemented", "200 OK")) {
            val asked = mutableListOf<String>()
            localServer().onRequest { socket, head, body -> asked += head.lineSequence().first() + body; socket.reply(status) }.use { server ->
                val box = GroupBox(server.url, "1".repeat(64), "2".repeat(64))
                val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
                assertFailsWith<IOException>(status) { runBlocking { relay.makeBox(box) { { "" } } } }
                assertFalse(asked.any { "2".repeat(64) in it }, "the secret of the box stays here")
            }
        }
        val waiting = bundle(GroupSecrets.new(now).withEvent(group, me, byteArrayOf(1, 2), now, "m", "", ::intro), messages = arrayOf(mine("m"))).withPostsSettled(group)
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, waiting.chat().messages.single().delivery)
        assertTrue(waiting.waitingGroupEvents.isEmpty(), "nothing goes to the members in their chats instead")
    }

    @Test
    fun a_box_that_is_gone_is_replaced_by_the_owner_only() {
        val post = { b: PersistedBetaBundle -> b.meta().shared.nextFor(box(1).id)!! }
        val owner = bundle(started()).let { it.withPosted(group, box(1).id, post(it), number = null) }
        assertTrue(owner.meta().shared.plans.newBoxes)
        val member = bundle(started(), owner = bob).let { it.withPosted(group, box(1).id, post(it), number = null) }
        assertTrue(member.meta().shared.plans.isEmpty)
        assertEquals(listOf(box(2).id), member.meta().shared.readable.map { it.box.id })
    }

    @Test
    fun keys_that_came_again_keep_what_was_read() {
        val known = started().copy(slot = "aa".repeat(32)).withRead(box(1).id, 7)
        val again = GroupSecrets.joining(1, known.key.keyHex, "bb".repeat(32), listOf(box(1), box(3)), mapOf(box(3).id to 4L), bob, known.publicKey)
        val next = known.withKeysAgain(again, now)
        assertEquals(1, next.keys.count { it.number == 1L })
        assertEquals(mapOf(box(1).id to 7L, box(3).id to 4L), next.current.associate { it.box.id to it.read })
        assertEquals("bb".repeat(32), next.slot)
        assertEquals(known.publicKey, next.publicKey)
        assertTrue(next.boxes.first { it.box.id == box(2).id }.replacedAtMs > 0)
    }

    @Test
    fun the_screen_knows_the_people_and_a_server_that_was_not_agreed_to() {
        val b = bundle(started())
        val shown = b.chat().withGroup(b) { it != "https://relay2.example" }
        assertTrue(shown.ownsGroup)
        assertEquals("https://relay2.example", shown.offeredServer)
        assertEquals(listOf(true, false, false), shown.groupMembers.map { it.isOwner && it.isMe })
        assertEquals("", b.chat().withGroup(b) { true }.offeredServer)
    }

    @Test
    fun a_phone_that_was_away_too_long_says_so_once_and_asks_the_owner() {
        val away = started().withPageRead(box(1).id, isLost = true).withPageRead(box(2).id, isLost = true)
        val noted = bundle(away, owner = bob).withMissedNoted(group, now)
        assertEquals(listOf("Some messages are missing, because this phone was away for too long."), noted.notices())
        assertTrue(noted.meta().shared.isStuck(now))
        assertFalse(noted.meta().shared.copy(askedOwnerAtMs = now).isStuck(now))
        val again = noted.withSecrets(group) { it.withPageRead(box(1).id, isLost = true).withPageRead(box(2).id, isLost = true) }.withMissedNoted(group, now + 1)
        assertEquals(1, again.notices().size)
        assertEquals(now, again.meta().shared.missedAtMs)
        val fine = bundle(started())
        assertEquals(fine, fine.withMissedNoted(group, now))
    }

    @Test
    fun only_what_a_blocked_person_writes_is_hidden() {
        assertTrue(GroupLetter.Event(byteArrayOf(1)).isHiddenIfBlocked())
        assertTrue(GroupLetter.Private(me, byteArrayOf(1)).isHiddenIfBlocked())
        val roster = GroupLetter.Roster(roster("Trip", me to "Me"))
        for (letter in listOf(roster, GroupLetter.Leave, GroupLetter.MyKey, GroupLetter.AskKey(me))) assertFalse(letter.isHiddenIfBlocked())
    }

    @Test
    fun a_member_without_a_chat_right_now_is_invited_later() {
        val group1 = started()
        assertTrue(group1.whoToInvite().isEmpty(), "the list isn't on a server yet")
        val sent = bundle(group1).posted()
        assertEquals(setOf(bob, carol), sent.meta().shared.whoToInvite())
        val invited = sent.withKeysFor(group, listOf(bob, carol)).withSecrets(group) { it.copy(toInvite = emptySet()) }
        val gone = invited.withoutWaitingFor(listOf(bob))
        assertFalse(bob in gone.waitingGroupEvents)
        assertEquals(setOf(bob), gone.meta().shared.whoToInvite())
    }

    @Test
    fun a_vault_stays_the_same_vault_for_whoever_joins_leaves_or_comes_back() {
        val dave = "04".repeat(32)
        val vault = SpaceVaultBindingPolicy.vaultId("space", "channel")
        fun PersistedBetaBundle.changed(secrets: GroupSecrets, vararg members: String) =
            copy(smallGroups = mapOf(group to meta().copy(vault = vault, shared = secrets, memberAccountIds = members.toList(), memberDisplayNames = members.associateWith { "Name" })))
        fun PersistedBetaBundle.next(newBoxes: List<GroupBox>?) = changed(meta().shared.changed(group, me, meta().roster(), newBoxes, now, ::intro), *meta().memberAccountIds.toTypedArray())
        /** The phone of [who] with what the owner sends it. */
        fun EventKind.GroupKeys.phone() = GroupSecrets.joining(number, key, slot, boxes.map { GroupBox(it.server, it.id, it.token) }, boxes.associate { it.id to it.from }, me, ownerKey, now)

        val first = bundle(started()).posted().let { it.changed(it.meta().shared, me, bob, carol) }
        val bobs = assertNotNull(first.meta().keysFor(bob))
        assertEquals(vault, bobs.vault)
        assertEquals(vault, first.meta().roster().vault)

        val joined = first.changed(first.meta().shared, me, bob, carol, dave).next(null).posted()
        val daves = assertNotNull(joined.meta().keysFor(dave))
        assertEquals(vault, daves.vault, "his phone finds the channel by it")
        assertNull(daves.phone().open(group, first.meta().shared.seal(group, me, GroupLetter.Event(byteArrayOf(1)), now, ::intro).first), "nothing from before")

        val removed = joined.changed(joined.meta().shared.withoutSlot(bob), me, carol, dave).next(listOf(box(3), box(4)))
        assertNull(removed.meta().keysFor(bob))
        val later = removed.meta().shared.seal(group, me, GroupLetter.Event(byteArrayOf(2)), now, ::intro).first
        assertNull(bobs.phone().open(group, later))
        assertNotNull(removed.meta().keysFor(carol)!!.phone().open(group, later))
        assertTrue(bobs.boxes.none { old -> removed.meta().shared.current.any { it.box.id == old.id } }, "he doesn't know where the messages are now")

        val back = assertNotNull(removed.changed(removed.meta().shared, me, carol, dave, bob).next(null).meta().keysFor(bob))
        assertEquals(vault, back.vault)
        assertNull(back.phone().open(group, later), "also not once he is back")
    }

    @Test
    fun a_replaced_phone_loses_the_group_although_there_is_a_new_chat_with_the_same_person() {
        val chat = ConversationCryptoMeta("chat", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = bob, enrollmentComplete = true, me = testMe, peerSide = "side", peerDeviceIdHex = "phone")
        val before = bundle(started().copy(letIn = mapOf(bob to KeyPhone("old", 1)))).posted().copy(conversationMeta = mapOf("chat" to chat))
        val after = before.withoutLostPhone(bob).withoutKeysOfGonePhones(bob, setOf("phone"), 2)
        assertFalse(bob in after.meta().shared.slots)
        assertTrue(after.meta().shared.plans.newKey)
    }

    /** Somebody copied the group's secrets from the phone that Bob made it with. He has a new one, and there is a chat with it already. */
    @Test
    fun nothing_from_the_makers_old_phone_counts_and_nothing_opens_the_group_again() {
        val stolen = GroupSecrets.new(now).changed(group, bob, roster("Trip", bob to "Bob", me to "Me", carol to "Carol"), listOf(box(1)), now, ::intro)
        val mine = GroupSecrets.joining(1, stolen.key.keyHex, stolen.slots.getValue(me), listOf(box(1)), emptyMap(), bob, stolen.publicKey, now, KeyPhone("old", 1))
            .withEvent(group, me, byteArrayOf(1), now, "m", "", ::intro)
        val chat = ConversationCryptoMeta("chat", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = bob, enrollmentComplete = true, me = testMe, peerSide = "side", peerDeviceIdHex = "new")
        val before = bundle(mine, owner = bob, messages = arrayOf(mine("m"))).copy(conversationMeta = mapOf("chat" to chat))
        assertEquals(before, before.withoutKeysOfGonePhones(bob, setOf("old", "browser"), 2), "a new browser changes nothing")

        val after = before.withoutKeysOfGonePhones(bob, setOf("new"), 3)
        assertTrue(after.openGroups().isEmpty() && after.chat().isReadOnlyArchive && after.meta().ownerLostReadOnly)
        val forged = stolen.seal(group, bob, GroupLetter.Event(byteArrayOf(6)), now, ::intro).first
        assertTrue(before.meta().shared.open(group, forged)!!.second.isSignedWith(stolen.key()), "it is signed as before")
        assertNull(after.meta().shared.signingKeyOf(bob), "but with nothing that counts")
        assertTrue(after.meta().shared.posts.isEmpty() && after.meta().shared.readable.isEmpty(), "nothing goes out or is read")
        assertEquals(BetaDeliveryStatus.FAILED, after.chat().messages.first { it.eventIdHex == "m" }.delivery)
        assertTrue(after.takesKeysFrom(bob, group, "new", setOf("NEW")), "the phone that took its place goes on with it")
        assertFalse(after.takesKeysFrom(bob, group, "old", setOf("new")) || after.takesKeysFrom(bob, group, "new"), "no other one does")
        assertFalse(after.takesKeysFrom(bob, group, "new", setOf("new", "third")), "with two of them nobody knows which one is his")
        assertFalse(after.takesKeysFrom(carol, group, "new", setOf("new")))
        val left = before.withoutGroup(group, "You left this group.").withoutKeysOfGonePhones(bob, setOf("new"), 3)
        assertFalse(left.takesKeysFrom(bob, group, "new", setOf("new")), "whoever left stays out")
        val vault = after.copy(smallGroups = mapOf(group to after.meta().copy(vault = "v")))
        assertFalse(vault.takesKeysFrom(bob, group, "new", setOf("new")))
        assertEquals(after, after.withoutKeysOfGonePhones(bob, setOf("new"), 4))

        assertTrue(before.takesKeysFrom(bob, group, "OLD"))
        assertFalse(before.takesKeysFrom(carol, group, "old"))
        // Somebody who found Bob's 24 words, while his own phone is still there.
        assertFalse(before.takesKeysFrom(bob, group, "new", setOf("old", "new")), "that phone never made the group")
        assertFalse(before.takesKeysFrom(bob, group, ""))
        for ((phone, counts) in listOf("Old" to true, "new" to false)) assertEquals(counts, mine.mayBeKeyOf(bob, now / 1000 + 9, KeyPhone(phone, 2), isOwner = true), phone)
        assertTrue(mine.mayBeKeyOf(carol, now / 1000 + 9, KeyPhone("new", 2), isOwner = false), "a member can use another phone")
        assertTrue(after.takesKeysFrom(carol, "09".repeat(32), "carols"), "a new group is something else")
        val held = PersistedBetaBundle(heldGroups = listOf(before.meta()))
        assertTrue(held.withoutKeysOfGonePhones(bob, setOf("new"), 3).heldGroups.isEmpty(), "one that waits is never shown")
    }

    @Test
    fun nothing_from_a_members_old_phone_counts_and_the_group_goes_on() {
        val key = PlatformCrypto.newSigningKey().publicKey
        val others = bundle(started().withKeyOf(carol, key, 20, KeyPhone("old", 1)), owner = bob)
        val after = others.withoutKeysOfGonePhones(carol, setOf("new"), 2)
        assertNull(after.meta().shared.signingKeyOf(carol))
        assertEquals(1, after.openGroups().size)
        assertTrue(after.meta().shared.plans.isEmpty, "the new key is up to the owner")

        val own = bundle(started().withKeyOf(carol, key, 20, KeyPhone("old", 1))).posted().withoutKeysOfGonePhones(carol, setOf("new"), 2)
        assertEquals(GroupPlans(roster = true, newKey = true, newBoxes = true), own.meta().shared.plans)
        assertFalse(carol in own.meta().shared.slots)
    }

    /** Bob made the group. This phone was set up again, and has it only to read, from the contact list. */
    @Test
    fun a_restored_group_opens_again_with_a_key_from_its_maker_and_from_nobody_else() {
        val entry = RecoveryContactEntry(group, "", "Trip", isGroup = true, memberNames = listOf("Bob", "Me"), maker = bob, makerPhone = MakerPhone.of("PHONE"))
        val empty = PersistedBetaBundle(appState = HaydnAppState(
            isOnboarded = true, meAccountIdHex = me, meName = "Me",
            conversations = listOf(BetaConversation("chat", "chat", "Bobby", bob), BetaConversation("other", "other", "Carol", carol)),
        ))
        fun restored(entry: RecoveryContactEntry) = empty.withDirectory(RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = listOf(entry), writer = ""), late = false, nowMs = now).let { b ->
            b.copy(appState = b.appState.copy(conversations = b.appState.conversations.map { if (it.id == group) it.copy(messages = listOf(mine("before", BetaDeliveryStatus.SENT_TO_RELAY))) else it }))
        }
        val before = restored(entry)
        assertTrue(before.chat().isReadOnlyArchive)
        assertTrue(before.takesNewGroupFrom(bob, group, "phone"))
        assertFalse(before.takesNewGroupFrom(carol, group, "phone"), "somebody who knows its number can't take it over")
        assertFalse(before.takesNewGroupFrom("09".repeat(32), group, "phone"), "nor somebody without a chat")
        assertFalse(restored(entry.copy(maker = "")).takesNewGroupFrom(bob, group, "phone"), "nobody knows who made it")
        assertFalse(restored(entry.copy(maker = me)).takesNewGroupFrom(me, group, "phone"), "the user's own group stays closed")
        assertEquals(bob, before.directorySnapshot().first.contacts.first { it.conversationId == group }.maker, "a second restore knows it too")

        val secrets = GroupSecrets.joining(7, "a".repeat(64), "b".repeat(64), listOf(box(1)), emptyMap(), bob, "", now, KeyPhone("phone", 1))
        val after = before.withNewGroup(SmallGroupMeta(group, "Trip 2", bob, listOf(bob, me), mapOf(bob to "Bobby", me to "Me"), createdAtMs = now, shared = secrets))
        val chat = after.appState.conversations.single { it.id == group }
        assertTrue(!chat.isReadOnlyArchive && chat.isLocalCoppiceBacked && chat.archiveDividerNote == null)
        assertEquals(listOf("before", null), chat.messages.map { it.eventIdHex.takeUnless { _ -> it.isNotice } }, "what was written before stays, and the chat says that something is missing")
        assertEquals("Trip 2" to 1, chat.title to after.openGroups().size)
        assertFalse(after.mayComeBack(group, bob, "phone") || group in after.restoredChats)
        assertEquals(bob, after.directorySnapshot().first.contacts.first { it.conversationId == group }.maker)
        assertEquals(MakerPhone.of("phone"), after.directorySnapshot().first.contacts.first { it.conversationId == group }.makerPhone)
        assertEquals(after.appState.conversations.size, before.appState.conversations.size)

        // The new phone never made this group. It only counts once it is the only one that Bob has.
        assertFalse(before.takesNewGroupFrom(bob, group, "new", setOf("phone", "new")))
        assertTrue(before.takesNewGroupFrom(bob, group, "new", setOf("new")))
        assertFalse(before.takesNewGroupFrom(carol, group, "new", setOf("new")))
        assertFalse(restored(entry.copy(makerPhone = "")).takesNewGroupFrom(bob, group, ""), "his phone was gone before the restore already")
        val stolen = after.meta().copy(shared = GroupSecrets.joining(8, "c".repeat(64), "b".repeat(64), listOf(box(1)), emptyMap(), bob, "", now, KeyPhone("new", 2)))
        assertEquals(before, before.withNewGroup(stolen))
        assertEquals(before, before.copy(heldGroups = listOf(stolen)).withHeldGroupsThatFit(), "also if the key came before the list was found")
        val same = before.withRestoredGroupsOver(bob, setOf("Phone", "browser"))
        assertEquals(before, same)
        val over = before.withRestoredGroupsOver(bob, setOf("new"))
        assertEquals(HaydnErrorCopy.GROUP_OWNER_LOST to true, over.chat().archiveDividerNote to over.chat().isReadOnlyArchive)
        assertEquals(before, before.withRestoredGroupsOver(carol, setOf("new")))
        assertEquals(32, MakerPhone.of("phone").length)
    }

    /** This phone made the vault. Bob set up a new phone from the words, which has the vault only to read. */
    @Test
    fun a_restored_phone_gets_back_into_a_vault_only_through_the_admin_who_made_it() {
        val vault = SpaceVaultBindingPolicy.vaultId("space", "plans")
        val admin = "0a".repeat(32)
        val space = BetaSpace(SpaceManifestInfo("space", "Team", founderAccountHex = admin,
            channels = listOf("plans", "other").map { SpaceChannelInfo(it, it, privacyTier = SpaceChannelPrivacyTier.PRIVATE_VAULT) }))
        fun PersistedBetaBundle.offers() = SpaceVaultBindingPolicy.withOffers(
            appState.spaces, appState.conversations, smallGroups.mapValues { it.value.vaultAdmin }, smallGroups.mapValues { it.value.vault },
        ).single().offeredVaultByChannel

        val made = bundle(started().copy(letIn = mapOf(bob to KeyPhone("old", 1), carol to KeyPhone("carols", 1)))).posted()
            .let { it.copy(smallGroups = mapOf(group to it.meta().copy(vault = vault, vaultAdmin = admin)), appState = it.appState.copy(spaces = listOf(space))) }
            .withVault("space", "plans", group)
        val out = made.withoutKeysOfGonePhones(bob, setOf("new"), 2)
        assertNull(out.meta().keysFor(bob), "the new phone gets nothing by itself")
        assertNotNull(out.meta().keysFor(carol))
        assertEquals(listOf(vault, admin, group), listOf(out.meta().vault, out.meta().vaultAdmin, out.appState.spaces.single().vaultConversationIdByChannel["plans"]))
        val without = out.meta().shared.changed(group, me, out.meta().roster(), listOf(box(3), box(4)), now, ::intro)
        val meanwhile = without.seal(group, me, GroupLetter.Event(byteArrayOf(1)), now, ::intro).first
        val again = out.copy(smallGroups = mapOf(group to made.meta().copy(shared = without.copy(letIn = without.letIn + (bob to KeyPhone("new", 2))).changed(group, me, made.meta().roster(), null, now, ::intro))))
        val keys = assertNotNull(again.meta().keysFor(bob), "once the chat with the new phone is there")
        assertEquals(vault, keys.vault)

        val his = GroupSecrets.joining(keys.number, keys.key, keys.slot, keys.boxes.map { GroupBox(it.server, it.id, it.token) }, keys.boxes.associate { it.id to it.from }, me, keys.ownerKey, now, KeyPhone("phone", 1))
        assertNull(his.open(group, meanwhile), "nothing from while he was out")
        assertNotNull(his.open(group, again.meta().shared.seal(group, me, GroupLetter.Event(byteArrayOf(2)), now, ::intro).first))

        val restored = PersistedBetaBundle(appState = HaydnAppState(
            isOnboarded = true, meAccountIdHex = bob, meName = "Bob", spaces = listOf(space),
            conversations = listOf(BetaConversation("chat", "chat", "Me", me), BetaConversation("other", "other", "Carol", carol)),
        )).withDirectory(
            RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = listOf(RecoveryContactEntry(group, "", "Team · #plans", isGroup = true, maker = me, makerPhone = MakerPhone.of("phone"))), writer = ""),
            late = false, nowMs = now,
        )
        assertTrue(restored.chat().isReadOnlyArchive && restored.offers().isEmpty(), "an old vault to read isn't used for the channel")
        assertTrue(restored.takesNewGroupFrom(me, group, "phone"))
        assertFalse(restored.takesNewGroupFrom(carol, group, "phone"), "another member can't bring it back")
        fun PersistedBetaBundle.joined(vaultAdmin: String) = withNewGroup(
            SmallGroupMeta(group, keys.title, me, listOf(me, bob), mapOf(me to "Me", bob to "Bob"), createdAtMs = now, vault = keys.vault.orEmpty(), vaultAdmin = vaultAdmin, shared = his),
        )
        val back = restored.joined(admin)
        assertFalse(back.chat().isReadOnlyArchive)
        assertEquals(mapOf("plans" to group), back.offers(), "for its own channel, and the user is asked first")
        assertTrue(back.appState.spaces.single().vaultConversationIdByChannel.isEmpty())
        assertTrue(back.withVault("space", "plans", group).offers().isEmpty())
        for (nobody in listOf("", carol)) assertTrue(restored.joined(nobody).offers().isEmpty(), "without an admin's signature it is only a group")
    }

    @Test
    fun the_owner_gives_each_member_a_new_secret_and_moves_away_from_a_dead_server() {
        val day = 24 * 3_600_000L
        val quiet = bundle(started()).posted().meta().shared.copy(toInvite = emptySet())
        assertTrue(quiet.slotsDueMs.keys == setOf(bob, carol) && quiet.slotsDueMs.values.all { it - now in 5 * day until 9 * day })
        assertEquals(quiet, quiet.tended(isOwner = true, now + 6 * day), "never for everybody at the same time")
        val month = quiet.withFreshSlot(bob, now + 6 * day)
        assertEquals(setOf(bob) to quiet.slots.getValue(carol), month.whoToInvite() to month.slots.getValue(carol))
        assertEquals(mapOf(bob to quiet.slots.getValue(bob)), month.oldSlots)
        assertTrue(month.slots.getValue(bob) != quiet.slots.getValue(bob) && month.slotsDueMs.getValue(bob) - now in 11 * day until 15 * day)
        assertEquals(month.slots, month.withFreshSlot(bob, now + 12 * day).slots, "whoever didn't say that they have it gets it again")
        assertEquals(quiet, quiet.withFreshSlot(me, now))
        val without = quiet.changed(group, me, roster("Trip", me to "Me", bob to "Bob"), null, now + day, ::intro)
        assertEquals(mapOf(bob to quiet.slotsDueMs.getValue(bob)), without.slotsDueMs, "a change puts nothing off")
        assertEquals(listOf(true, null), listOf(bob, carol).map { bundle(month).meta().keysFor(it)?.confirm })
        val there = assertNotNull(month.withSlotThere(bob, GroupBoxFormat.slotName(month.slots.getValue(bob).hexToBytes())))
        assertNull(bundle(there).meta().keysFor(bob)?.confirm, "said once, so the two phones don't go on answering each other")
        fun plans(afterMs: Long, found: BoxServers) = quiet.tended(isOwner = true, now + afterMs) { found }.plans
        assertFalse(plans(day / 2, BoxServers.BETTER_ONES).newBoxes, "at most once a day")
        assertTrue(plans(2 * day, BoxServers.BETTER_ONES).newBoxes)
        assertFalse(plans(day / 48, BoxServers.REPLACE).newBoxes)
        assertTrue(plans(day / 12, BoxServers.REPLACE).newBoxes, "one that is down doesn't wait a day")
        assertTrue(plans(2 * day, BoxServers.FINE).isEmpty)
        val lost = quiet.tended(isOwner = true, now + day / 12) { BoxServers.ALL_GONE }
        assertTrue(lost.plans.newBoxes && lost.slots.none { (account, slot) -> quiet.slots[account] == slot }, "everybody hears it in their own chat")
    }

    @Test
    fun the_box_before_is_told_of_new_messages_on_its_own_servers() {
        val before = bundle(started()).posted().meta().shared
        val next = before.changed(group, me, roster("Trip", me to "Me", bob to "Bob"), listOf(box(3)), now, ::intro)
        assertEquals(mapOf(next.wakeChannel()!! to listOf("https://relay3.example"), before.wakeChannel()!! to listOf("https://relay1.example", "https://relay2.example")), next.channelsToWake(now + 1) { true })
        assertEquals(
            mapOf(next.wakeChannel()!! to listOf("https://relay3.example"), before.wakeChannel()!! to listOf("https://relay1.example")),
            next.channelsToWake(now + 1) { it != "https://relay2.example" },
        )
        assertEquals(
            mapOf(next.wakeChannel()!! to emptyList(), before.wakeChannel()!! to emptyList()),
            next.channelsToWake(now + 1) { false },
        )
    }

    @Test
    fun a_phone_that_was_away_gets_the_keys_that_it_missed() {
        val first = bundle(started()).posted().meta().shared
        val his = GroupSecrets.joining(1, first.key.keyHex, first.slots.getValue(bob), listOf(box(1), box(2)), emptyMap(), me, first.publicKey)
        var owner = first
        repeat(2) { owner = owner.changed(group, me, bundle(first).meta().roster(), null, now, ::intro) }
        val said = owner.copy(keys = owner.keys.drop(1)).seal(group, me, GroupLetter.Event(byteArrayOf(7)), now, ::intro).first
        val waiting = his.withHeld(said, now, now).copy(askedOwnerAtMs = now)
        val keys = assertNotNull(bundle(owner).meta().keysFor(bob))
        assertEquals(listOf(2L, 1L), keys.older?.map { it.number })
        val fresh = GroupSecrets.joining(keys.number, keys.key, keys.slot, listOf(box(1), box(2)), emptyMap(), me, keys.ownerKey, now).withOlderKeys(keys.older.orEmpty(), now)
        val back = waiting.withKeysAgain(fresh, now)
        assertEquals(listOf(3L, 2L, 1L), back.keys.map { it.number })
        assertEquals(listOf(true, false, false), back.keys.map { it.replacedAtMs == 0L })
        assertNotNull(back.open(group, said))
        assertEquals(1, waiting.copy(keys = back.keys.take(1)).withKeysAgain(fresh, now).held.size, "one that opens now isn't dropped")
    }

    @Test
    fun nothing_waits_for_ever_in_a_group_that_is_over() {
        val waiting = bundle(started().withEvent(group, me, byteArrayOf(1), now, "m", "", ::intro), owner = bob, messages = arrayOf(mine("m")))
        assertEquals(BetaDeliveryStatus.FAILED, waiting.withoutGroup(group, "Over.").chat().messages.first().delivery)
    }

    @Test
    fun the_chat_says_why_a_group_is_over() {
        val over = bundle(started(), owner = bob).withoutGroup(group, "You are no longer in this group.")
        assertEquals(listOf("You are no longer in this group."), over.notices())
        assertEquals(listOf("Bob closed this group."), bundle(started(), owner = bob).withMemberLeft(group, bob, now).notices())
    }

    @Test
    fun a_message_that_is_only_in_the_history_is_known() {
        val hers = BetaMessage("m", fromMe = false, senderName = "Carol", text = "Hi", createdAtMs = now, timeLabel = "", senderAccount = carol)
        val pages = mapOf("old" to listOf(hers, hers.copy(eventIdHex = "m:$bob", senderAccount = bob)), "new" to emptyList())
        val b = bundle(started()).copy(localHistory = mapOf(group to LocalHistory(listOf(HistoryPage("old", now), HistoryPage("new", now + 10)))))
        val read = mutableListOf<String>()
        fun isThere(id: String, sender: String, atMs: Long = now) = b.isInHistory(group, id, sender, atMs) { read += it; pages.getValue(it).namesOfOthers() }
        assertTrue(isThere("m", carol))
        assertTrue(isThere("m", bob))
        assertFalse(isThere("other", carol))
        read.clear()
        assertFalse(isThere("m", carol, now + 11))
        assertTrue(read.isEmpty(), "a new message reads no page")
    }

    @Test
    fun whoever_left_gets_no_new_key_even_before_the_change() {
        assertFalse(carol in bundle(started()).withMemberLeft(group, carol, now).meta().shared.slots)
    }

    @Test
    fun a_proof_belongs_to_the_statement_that_comes_with_it() {
        fun statement(revision: Long, vararg devices: String) = VerifiedStatementInfo(revision, "", emptySet(), devices.toSet())
        val given = statement(2, "phone")
        assertTrue(mayProve(2, "phone", given, known = null))
        assertTrue(mayProve(2, "phone", given, statement(3, "phone", "browser")))
        assertFalse(mayProve(1, "phone", given, known = null))
        assertFalse(mayProve(2, "phone", given, statement(3, "other")), "that phone was removed since")
    }

    @Test
    fun an_old_list_only_takes_out_who_is_missing_and_never_adds_anybody() {
        val stranger = "04".repeat(32)
        val restored = bundle(started().copy(again = setOf(bob, carol), savedListNumber = 10L))
        // Same or lower number changes nothing.
        assertEquals(restored, restored.withOldList(group, GroupRoster("Trip", listOf(GroupRoster.Member(me, "Me")), number = 10L), now))
        assertEquals(restored, restored.withOldList(group, GroupRoster("Trip", listOf(GroupRoster.Member(me, "Me")), number = 9L), now))
        // Saved number 0 changes nothing.
        val unknown = bundle(started().copy(again = setOf(bob, carol), savedListNumber = 0L))
        assertEquals(unknown, unknown.withOldList(group, GroupRoster("Trip", listOf(GroupRoster.Member(me, "Me")), number = 20L), now))

        // Higher number removes Carol (missing), keeps Bob, never adds stranger.
        val after = restored.withOldList(
            group,
            GroupRoster("Trip", listOf(GroupRoster.Member(me, "Me"), GroupRoster.Member(bob, "Bob"), GroupRoster.Member(stranger, "Stranger")), number = 15L),
            now,
        )
        assertEquals(listOf(me, bob), after.meta().memberAccountIds)
        assertFalse(stranger in after.meta().memberAccountIds)
        assertEquals(15L, after.meta().shared.savedListNumber)
        assertEquals(GroupPlans(roster = true, newKey = true, newBoxes = true), after.meta().shared.plans)
        assertTrue(after.notices().any { "Carol is no longer in this group." == it })
    }

    @Test
    fun group_left_is_wrapped_for_an_archived_group_and_group_list_round_trips() {
        val left = WaitingGroupEvent(group, "a".repeat(32), payloadHex = "", action = GROUP_LEFT)
        val wrappedLeft = assertNotNull(left.wrapped(null, bob))
        assertEquals(EventKind.GroupAsk(group, left = true), wrappedLeft.kind)

        val old = EventKind.GroupAsk.OldList("msg", "ab".repeat(32), 7L, "ownerKey", "{}", "{}")
        val listEvent = WaitingGroupEvent(
            group,
            "b".repeat(32),
            payloadHex = HaydnEvent.EventJson.encodeToString(EventKind.GroupAsk.OldList.serializer(), old).encodeToByteArray().toHexLower(),
            action = GROUP_LIST,
        )
        val wrappedList = assertNotNull(listEvent.wrapped(null, bob))
        assertEquals(EventKind.GroupAsk(group, list = old), wrappedList.kind)
    }

    @Test
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun old_list_survives_owner_losing_old_phone() {
        val ownerSigning = PlatformCrypto.newSigningKey()
        val ownerKeyB64 = kotlin.io.encoding.Base64.encode(ownerSigning.publicKey)
        val groupKey = ByteArray(32) { 9 }
        val rosterLetter = GroupBoxFormat.seal(
            group, groupKey, 3L, bob, ownerSigning.privateKey,
            GroupLetter.Roster(roster("Trip", bob to "Bob", me to "Me")),
            ownerSigning.publicKey, GroupIntro("stmt", "proof"), count = 1L, isNumbered = true,
        )
        val intro = GroupIntro("stmt", "proof")
        val memberSecrets = GroupSecrets.joining(3L, groupKey.toHexLower(), "aa".repeat(32), listOf(box(1)), emptyMap(), bob, ownerKeyB64, now, KeyPhone("old", 1))
            .copy(
                listLetter = kotlin.io.encoding.Base64.encode(rosterLetter),
                ownerIntro = intro,
                ownerKey = ownerKeyB64,
            )
        val before = bundle(memberSecrets, owner = bob)
        val after = before.withoutKeysOfGonePhones(bob, setOf("new"), 2)
        val meta = after.meta()
        assertTrue(meta.ownerLostReadOnly)
        assertTrue(after.appState.conversations.first { it.id == group }.isReadOnlyArchive)
        assertFalse(group in after.archivedGroups(), "owner-lost group is not a user-archived/left group")
        assertNull(meta.shared.memberKeys[bob])

        val old = assertNotNull(meta.shared.oldList(group, bob))
        assertEquals(ownerKeyB64, old.ownerKey)
        assertEquals(kotlin.io.encoding.Base64.encode(rosterLetter), old.message)
        assertEquals(groupKey.toHexLower(), old.key)
        assertEquals(3L, old.number)
        assertEquals("stmt", old.statement)
        assertEquals("proof", old.proof)
    }

    @Test
    fun aMessageIsOnlyMarkedSeenOnceTakenIn() = runBlocking {
        var marked = false
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            takenIn({ throw kotlinx.coroutines.CancellationException("closed") }) { marked = true }
        }
        assertFalse(marked)
        assertFailsWith<IOException> {
            takenIn({ throw IOException("save failed") }) { marked = true }
        }
        assertFalse(marked)
        assertTrue(takenIn({ true }) { marked = true })
        assertTrue(marked)
    }

    @Test
    fun heldPostsStayWhenStoppedOrHeldAgain() = runBlocking {
        val p1 = HeldPost("m1", 1, 1)
        val p2 = HeldPost("m2", 2, 2)
        val p3 = HeldPost("m3", 3, 3)
        val held = mutableListOf(p1, p2, p3)
        val looking = HashSet<String>()
        assertFailsWith<IOException> {
            handleHeld(
                posts = held.toList(),
                lookingAt = looking,
                handle = { post ->
                    if (post == p2) throw IOException("stopped")
                    true
                },
                remove = { post -> held.removeAll { it.message == post.message } },
            )
        }
        assertEquals(listOf("m2", "m3"), held.map { it.message })
        assertTrue(looking.isEmpty())

        // A post that is held again stays.
        handleHeld(
            posts = held.toList(),
            lookingAt = looking,
            handle = { post -> post != p2 },
            remove = { post -> held.removeAll { it.message == post.message } },
        )
        assertEquals(listOf("m2"), held.map { it.message })
        assertTrue(looking.isEmpty())
    }

    @Test
    fun junkHeldOnOneBoxWaitsUntilSavedAskTimeUnlessConfirmedOrMissing() {
        val base = started()
        val msg = byteArrayOf(1, 2, 3, 4)
        val oneBox = base.withHeld(msg, atMs = now, nowMs = now, boxId = "b1", askAtMs = now + 3 * 3_600_000L)
        assertFalse(oneBox.isStuck(now + 2 * 60_000L))
        assertFalse(oneBox.isStuck(now + 3 * 3_600_000L - 1))
        assertTrue(oneBox.isStuck(now + 3 * 3_600_000L))

        val twoBoxes = oneBox.withHeldSeenOnBox(msg, "b2")
        assertTrue(twoBoxes.held.single().onTwoBoxes)
        assertTrue(twoBoxes.isStuck(now + 2 * 60_000L))

        val sameBox = oneBox.withHeldSeenOnBox(msg, "b1")
        assertFalse(sameBox.held.single().onTwoBoxes)
        assertFalse(sameBox.isStuck(now + 2 * 60_000L))

        val missingBox = oneBox.copy(boxes = oneBox.boxes.mapIndexed { i, b -> if (i == 0) b.copy(gone = true) else b })
        assertTrue(missingBox.isStuck(now + 2 * 60_000L))

        val missingMsg = oneBox.copy(counts = mapOf(bob to MessageCounts(came = 1, missing = listOf(MissingMessage(2, now)))))
        assertTrue(missingMsg.isStuck(now + 2 * 60_000L))
    }

    @Test
    fun freshJunkInHeldDoesNotBlockGivingUpMessagesMissingForThreeDays() {
        val day = 24 * 3_600_000L
        val counts = MessageCounts(came = 1, missing = listOf(MissingMessage(2, sinceMs = now)))
        val withJunk = bundle(started().copy(counts = mapOf(bob to counts)).withHeld(byteArrayOf(9), now + 3 * day, now + 3 * day))
        assertEquals(withJunk, withJunk.withLostInGroup(group, now + 2 * day) { "line" })
        val givenUp = withJunk.withLostInGroup(group, now + 3 * day) { "line" }
        assertTrue(givenUp.meta().shared.counts.getValue(bob).missing.isEmpty())
    }

    @Test
    fun groupReactionTimestampsIgnoreOlderAndReplayedReactions() {
        val first = emptyMap<String, Map<String, Long>>().withNewerReactionTime("m1", bob, 100L)!!
        assertNull(first.withNewerReactionTime("m1", bob, 100L))
        assertNull(first.withNewerReactionTime("m1", bob, 99L))
        val newer = first.withNewerReactionTime("m1", bob, 101L)!!
        assertEquals(101L, newer["m1"]?.get(bob))
        val other = newer.withNewerReactionTime("m1", carol, 50L)!!
        assertEquals(50L, other["m1"]?.get(carol))
    }
}
