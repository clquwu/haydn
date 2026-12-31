package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupBoxFormatTest {
    private val group = "ab".repeat(32)
    private val alice = "01".repeat(32)
    private val bob = "02".repeat(32)
    private val carol = "03".repeat(32)
    private val key = ByteArray(32) { 7 }
    private val mine = PlatformCrypto.newSigningKey()
    private val boxes = listOf(GroupBox("https://relay.example", "11".repeat(32), "22".repeat(32)))

    private fun sealed(letter: GroupLetter, key: ByteArray = this.key, number: Long = 1, group: String = this.group, sender: String = alice) =
        GroupBoxFormat.seal(group, key, number, sender, mine.privateKey, letter)

    @Test
    fun a_message_arrives_with_who_wrote_it() {
        val intro = GroupIntro("""{"revision":1}""", """{"device":"d"}""", "Alice")
        val bytes = GroupBoxFormat.seal(group, key, 3, alice, mine.privateKey, GroupLetter.Event("hello".encodeToByteArray()), mine.publicKey, intro)
        val opened = assertNotNull(GroupBoxFormat.open(group, key, 3, bytes))
        assertEquals(alice, opened.sender)
        assertEquals(intro, opened.intro)
        assertContentEquals(mine.publicKey, opened.publicKey)
        assertEquals("hello", assertIs<GroupLetter.Event>(opened.letter).bytes.decodeToString())
        assertTrue(opened.isSignedWith(mine.publicKey))
        assertFalse(opened.isSignedWith(PlatformCrypto.newSigningKey().publicKey))
        assertFalse(opened.isSignedWith(ByteArray(65) { 4 }))
        assertEquals(GroupLetter.Leave, GroupBoxFormat.open(group, key, 1, sealed(GroupLetter.Leave))?.letter)
    }

    @Test
    fun nothing_opens_with_another_key_group_or_number() {
        val bytes = sealed(GroupLetter.Leave)
        assertNull(GroupBoxFormat.open(group, ByteArray(32), 1, bytes))
        assertNull(GroupBoxFormat.open("cd".repeat(32), key, 1, bytes))
        assertNull(GroupBoxFormat.open(group, key, 2, bytes))
        for (at in listOf(0, 1, 9, 21, bytes.size - 1)) assertNull(GroupBoxFormat.open(group, key, 1, bytes.copyOf().also { it[at] = (it[at] + 1).toByte() }), "byte $at")
        for (size in listOf(0, 1, 9, 37, bytes.size - 1)) assertNull(GroupBoxFormat.open(group, key, 1, bytes.copyOf(size)), "cut to $size")
    }

    @Test
    fun a_member_cannot_pass_on_a_signature_as_something_else() {
        // The same content, signed for this group's first key.
        val opened = assertNotNull(GroupBoxFormat.open(group, key, 1, sealed(GroupLetter.Leave)))
        assertTrue(opened.isSignedWith(mine.publicKey))
        val other = PlatformCrypto.newSigningKey()
        val forged = GroupBoxFormat.seal(group, key, 1, alice, other.privateKey, GroupLetter.Leave)
        assertFalse(assertNotNull(GroupBoxFormat.open(group, key, 1, forged)).isSignedWith(mine.publicKey))
    }

    @Test
    fun a_new_key_reaches_everybody_but_the_one_who_was_removed() {
        val slots = listOf(alice, bob, carol).associateWith { PlatformCrypto.randomBytes(32) }
        val next = PlatformCrypto.randomBytes(32)
        val letter = GroupBoxFormat.newKey(group, 2, next, slots - carol, boxes)
        val arrived = assertIs<GroupLetter.NewKey>(assertNotNull(GroupBoxFormat.open(group, key, 1, sealed(letter))).letter)
        assertEquals(2, arrived.number)
        for (member in listOf(alice, bob)) {
            val opened = assertNotNull(GroupBoxFormat.openNewKey(group, arrived, slots.getValue(member)))
            assertContentEquals(next, opened.key)
            assertEquals(boxes, opened.boxes)
        }
        assertNull(GroupBoxFormat.openNewKey(group, arrived, slots.getValue(carol)))
        assertNull(GroupBoxFormat.openNewKey("cd".repeat(32), arrived, slots.getValue(bob)))
    }

    @Test
    fun only_one_member_can_read_what_is_for_them() {
        val (his, hers) = PlatformCrypto.newSigningKey() to PlatformCrypto.newSigningKey()
        val letter = GroupBoxFormat.sealFor(group, key, 1, alice, mine.privateKey, bob, his.publicKey, "address".encodeToByteArray())
        val arrived = assertIs<GroupLetter.Private>(assertNotNull(GroupBoxFormat.open(group, key, 1, sealed(letter))).letter)
        assertEquals("address", GroupBoxFormat.openFrom(group, key, 1, alice, mine.publicKey, bob, his.privateKey, arrived)?.decodeToString())
        assertNull(GroupBoxFormat.openFrom(group, key, 1, alice, mine.publicKey, carol, hers.privateKey, arrived))
        assertNull(GroupBoxFormat.openFrom(group, key, 1, alice, mine.publicKey, bob, hers.privateKey, arrived))
        assertNull(GroupBoxFormat.openFrom(group, ByteArray(32), 1, alice, mine.publicKey, bob, his.privateKey, arrived), "also needs the group's key")
        assertFailsWith<Exception> { PlatformCrypto.agree(mine.privateKey, ByteArray(65).also { it[0] = 4 }) }
    }

    @Test
    fun a_large_group_fits_into_one_message() {
        val members = (0 until GroupBoxFormat.MAX_MEMBERS).map { GroupRoster.Member(it.toString(16).padStart(64, '0'), "Somebody with a rather long name, number $it") }
        val roster = GroupRoster("Everybody", members)
        val list = sealed(GroupLetter.Roster(roster))
        assertEquals(roster, assertIs<GroupLetter.Roster>(assertNotNull(GroupBoxFormat.open(group, key, 1, list)).letter).roster)
        val slots = members.associate { it.account to PlatformCrypto.randomBytes(32) }
        val change = sealed(GroupBoxFormat.newKey(group, 2, key, slots, boxes))
        println("250 members: list ${list.size} B, new key ${change.size} B, a short message ${sealed(GroupLetter.Event(ByteArray(1024))).size} B")
        assertTrue(list.size < 40_000 && change.size < 24_000)
        // One more or less doesn't show.
        assertEquals(change.size, sealed(GroupBoxFormat.newKey(group, 2, key, slots.entries.drop(1).associate { it.key to it.value }, boxes)).size)
    }

    @Test
    fun a_list_with_nonsense_is_refused() {
        val one = GroupRoster.Member(alice, "Alice")
        assertTrue(GroupBoxFormat.isValid(GroupRoster("Trip", listOf(one))))
        assertFalse(GroupBoxFormat.isValid(GroupRoster("Trip", emptyList())))
        assertFalse(GroupBoxFormat.isValid(GroupRoster("Trip", listOf(one, one))))
        assertFalse(GroupBoxFormat.isValid(GroupRoster("", listOf(one))))
        assertFalse(GroupBoxFormat.isValid(GroupRoster("Trip", listOf(one.copy(account = "x")))))
        assertNull(GroupBoxFormat.open(group, key, 1, sealed(GroupLetter.Roster(GroupRoster("", listOf(one))))))
    }

    @Test
    fun an_answer_of_a_box_is_read_in_order() {
        fun long(value: Long) = ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }
        fun message(number: Long, text: String) = long(number) + long(1_000) + byteArrayOf(0, 0, 0, text.length.toByte()) + text.encodeToByteArray()
        val page = GroupBoxFormat.page(byteArrayOf(1, 1) + long(4) + message(5, "one") + message(7, "two"))
        assertEquals(listOf(5L to "one", 7L to "two"), page.messages.map { it.number to it.message.decodeToString() })
        assertTrue(page.more && page.lost == 4L)
        assertTrue(GroupBoxFormat.page(byteArrayOf(1, 0) + long(0)).messages.isEmpty())
        for (bad in listOf(byteArrayOf(), byteArrayOf(2, 0) + long(0), byteArrayOf(1, 0) + long(0) + message(7, "a") + message(7, "b"), byteArrayOf(1, 0) + long(0) + message(7, "abc").dropLast(1)))
            assertFailsWith<Exception> { GroupBoxFormat.page(bad) }
    }

    @Test
    fun a_new_key_has_room_for_two_secrets_of_each_of_250_members() {
        val slots = (1..500).associate { it.toString() to PlatformCrypto.randomBytes(32) }
        val key = PlatformCrypto.randomBytes(32)
        val group = "ab".repeat(32)
        val letter = GroupBoxFormat.newKey(group, 2, key, slots, listOf(GroupBox("https://relay.example", "1".repeat(64), "2".repeat(64))))
        val signing = PlatformCrypto.newSigningKey()
        val message = GroupBoxFormat.seal(group, key, 1, "01".repeat(32), signing.privateKey, letter)
        val opened = GroupBoxFormat.open(group, key, 1, message)?.letter as GroupLetter.NewKey
        assertTrue(slots.values.all { GroupBoxFormat.openNewKey(group, opened, it)?.key.contentEquals(key) })
    }

    @Test
    fun a_group_key_can_bring_older_ones() {
        val hex = "a".repeat(64)
        fun keys(older: List<EventKind.GroupKeys.Older>?) = HaydnEvent(
            eventIdHex = "1".repeat(32), createdAtMs = 1, kind = EventKind.GroupKeys(hex, "Trip", 5, hex, hex, "key", 3, listOf(EventKind.GroupKeys.Box("https://relay.example", hex, hex)), older = older),
        )
        val older = (4L downTo 1).map { EventKind.GroupKeys.Older(it, hex) }
        assertEquals(older, (HaydnEvent.decode(keys(older).encode()).kind as EventKind.GroupKeys).older)
        assertFails { keys(listOf(EventKind.GroupKeys.Older(5, hex))).encode() }
    }
}
