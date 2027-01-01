package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/*
 * How one page of the contact list is written, before it is encrypted: the number of the format, the head as JSON, the
 * addresses of Spaces and chats, the Spaces and the chats. Numbers and secrets are written as bytes, because in JSON each one takes
 * more than twice the room, and the list has a fixed size. Each entry begins with its length, so an app that doesn't know
 * the end of it can go on with the next one.
 */

private const val FORMAT = 1

/** Texts are mostly numbers in hex or secrets in base64. This says which, and [ByteReader.text] gives back exactly the same. */
private const val PLAIN = 0
private const val HEX = 1
private const val BASE64 = 2
private const val SPACE_ID = 3
private const val SPACE = "sp-"

private const val ARCHIVED = 1
private const val GROUP = 2
private const val PEER = 4
private const val MAKER = 8
private const val TITLE = 16
private const val LETTERBOX = 32
private const val MEMBERS = 64
private const val GOES_ON = 128

private const val LEFT = 1
private const val QUIET = 2

internal class ByteWriter {
    private var bytes = ByteArray(256)
    var size = 0
        private set

    fun raw(new: ByteArray) {
        if (size + new.size > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + new.size))
        new.copyInto(bytes, size)
        size += new.size
    }

    fun byte(value: Int) = raw(byteArrayOf(value.toByte()))

    fun number(value: Int) {
        var left = value
        while (left >= 0x80) {
            byte(left and 0x7F or 0x80)
            left = left ushr 7
        }
        byte(left)
    }

    fun blob(new: ByteArray) {
        number(new.size)
        raw(new)
    }

    fun text(text: String) {
        val (kind, packed) = pack(text)
        number(packed.size shl 2 or kind)
        raw(packed)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun pack(text: String): Pair<Int, ByteArray> {
        if (text.isHexBytes()) return HEX to text.hexToBytes()
        if (text.startsWith(SPACE) && text.drop(SPACE.length).isHexBytes()) return SPACE_ID to text.drop(SPACE.length).hexToBytes()
        if (text.length >= 40 && text.length % 4 == 0) {
            val bytes = runCatching { Base64.decode(text) }.getOrNull()
            if (bytes != null && Base64.encode(bytes) == text) return BASE64 to bytes
        }
        return PLAIN to text.encodeToByteArray()
    }

    private fun String.isHexBytes() = isNotEmpty() && length % 2 == 0 && all { it in '0'..'9' || it in 'a'..'f' }

    fun done(): ByteArray = bytes.copyOf(size).also { bytes.fill(0) }
}

/** Fails when there is less than it says. */
internal class ByteReader(private val bytes: ByteArray, private var at: Int = 0, private val end: Int = bytes.size) {
    fun isAtEnd(): Boolean = at == end
    private fun next(count: Int): Int {
        require(count >= 0 && count <= end - at) { "The page ends too early" }
        return at.also { at += count }
    }

    fun byte(): Int = bytes[next(1)].toInt() and 0xFF

    fun number(): Int {
        var value = 0
        for (shift in 0..21 step 7) {
            val part = byte()
            value = value or (part and 0x7F shl shift)
            if (part < 0x80) return value
        }
        throw IllegalArgumentException("Too large a number")
    }

    /** How many entries follow. Each takes at least a byte, so a made-up number can't ask for more memory than the page has. */
    fun count(): Int = number().also { require(it <= end - at) { "More entries than the page has room for" } }

    /** What comes next, on its own. Whatever is left of it doesn't matter. */
    fun blob(): ByteReader = number().let { size -> next(size).let { ByteReader(bytes, it, it + size) } }

    fun rest(): ByteArray = bytes.copyOfRange(at, end)

    fun hex(size: Int): String = next(size).let { bytes.copyOfRange(it, it + size) }.toHexLower()

    @OptIn(ExperimentalEncodingApi::class)
    fun text(): String {
        val head = number()
        val size = head ushr 2
        val from = next(size)
        val packed = bytes.copyOfRange(from, from + size)
        return when (head and 3) {
            HEX -> packed.toHexLower()
            SPACE_ID -> SPACE + packed.toHexLower()
            BASE64 -> Base64.encode(packed)
            else -> packed.decodeToString()
        }
    }
}

private inline fun bytes(write: ByteWriter.() -> Unit): ByteArray = ByteWriter().apply(write).done()

/** [RecoveryContactEntry.createdAtMs] isn't in it, because it only decides who comes first. */
private fun RecoveryContactEntry.toBytes(indexOf: (String) -> Int): ByteArray = bytes {
    fun flag(bit: Int, isSet: Boolean) = if (isSet) bit else 0
    byte(
        flag(ARCHIVED, archived) or flag(GROUP, isGroup) or flag(PEER, peerAccountIdHex.isNotEmpty()) or flag(MAKER, maker.isNotEmpty()) or
            flag(TITLE, title.isNotEmpty()) or flag(LETTERBOX, letterbox.isNotEmpty()) or flag(MEMBERS, memberNames.isNotEmpty()) or flag(GOES_ON, goesOn != null),
    )
    text(conversationId)
    if (peerAccountIdHex.isNotEmpty()) text(peerAccountIdHex)
    if (maker.isNotEmpty()) {
        text(maker)
        text(makerPhone)
    }
    if (title.isNotEmpty()) text(title)
    if (letterbox.isNotEmpty()) text(letterbox)
    if (memberNames.isNotEmpty()) {
        number(memberNames.size)
        memberNames.forEach(::text)
    }
    goesOn?.let { on ->
        if (isGroup) {
            number(on.members.size)
            for (member in on.members) raw(member.hexToBytes())
            number(on.rosterNumber.coerceIn(0, (1L shl 28) - 1).toInt())
        } else {
            text(on.account)
            text(on.locked)
            number(on.servers.size)
            for (server in on.servers) number(indexOf(server))
            text(on.side)
        }
    }
}

private fun ByteReader.goesOn(isGroup: Boolean, addresses: List<String>): GoesOn =
    if (isGroup) GoesOn(
        members = List(count()) { hex(GoesOn.MARK_CHARS / 2) },
        rosterNumber = if (isAtEnd()) 0L else number().toLong(),
    )
    else GoesOn(text(), text(), List(count()) { addresses[number()] }, text())

private fun ByteReader.contact(addresses: List<String>): RecoveryContactEntry {
    val flags = byte()
    fun has(bit: Int) = flags and bit != 0
    val id = text()
    val peer = if (has(PEER)) text() else ""
    val maker = if (has(MAKER)) text() else ""
    val makerPhone = if (has(MAKER)) text() else ""
    return RecoveryContactEntry(
        id, peer, title = if (has(TITLE)) text() else "", archived = has(ARCHIVED), isGroup = has(GROUP), maker = maker, makerPhone = makerPhone,
        letterbox = if (has(LETTERBOX)) text() else "", memberNames = if (has(MEMBERS)) List(count()) { text() } else emptyList(),
        goesOn = if (has(GOES_ON)) goesOn(isGroup = has(GROUP), addresses) else null,
    )
}

private fun RecoverySpaceAccount.toBytes(hubs: List<String>): ByteArray = bytes {
    byte((if (left) LEFT else 0) or (if (quiet) QUIET else 0))
    text(spaceId)
    text(account)
    text(locked)
    number(this@toBytes.hubs.size)
    for (hub in this@toBytes.hubs) number(hubs.indexOf(hub))
}

private fun ByteReader.space(hubs: List<String>): RecoverySpaceAccount {
    val flags = byte()
    return RecoverySpaceAccount(text(), text(), text(), List(count()) { hubs[number()] }, left = flags and LEFT != 0, quiet = flags and QUIET != 0)
}

internal object DirectoryPage {
    /** For the number of the format, and for how long the parts are. */
    const val FRAME_BYTES = 16

    fun write(head: ByteArray, spaces: List<RecoverySpaceAccount>, contacts: List<RecoveryContactEntry>): ByteArray = bytes {
        byte(FORMAT)
        blob(head)
        val hubs = (spaces.flatMap { it.hubs } + contacts.flatMap { it.goesOn?.servers.orEmpty() }).distinct()
        number(hubs.size)
        hubs.forEach(::text)
        number(spaces.size)
        for (space in spaces) blob(space.toBytes(hubs))
        number(contacts.size)
        for (contact in contacts) blob(contact.toBytes(hubs::indexOf))
    }

    /** The head, the Spaces and the chats. */
    fun read(page: ByteArray): Triple<ByteArray, List<RecoverySpaceAccount>, List<RecoveryContactEntry>> {
        val from = ByteReader(page)
        require(from.byte() == FORMAT) { "Unknown format of the contact list" }
        val head = from.blob().rest()
        val hubs = List(from.count()) { from.text() }
        val spaces = List(from.count()) { from.blob().space(hubs) }
        return Triple(head, spaces, List(from.count()) { from.blob().contact(hubs) })
    }

    private fun ofBlob(bytes: Int) = bytes + ByteWriter().apply { number(bytes) }.size

    /** At most. The addresses of its servers come on top, see [sizeOfNew]. */
    fun sizeOf(contact: RecoveryContactEntry): Int = ofBlob(contact.toBytes { 128 }.size)

    /** What those of [addresses] take that the page doesn't have yet. */
    fun sizeOfNew(addresses: List<String>, on: Set<String>): Int =
        ByteWriter().apply { addresses.filter { it !in on }.distinct().forEach(::text) }.size

    /** On a page that has the addresses [hubs] already. */
    fun sizeOf(space: RecoverySpaceAccount, hubs: Set<String>): Int {
        val new = space.hubs.filter { it !in hubs }.distinct()
        return ofBlob(space.toBytes((hubs + new).toList()).size) + sizeOfNew(new, hubs)
    }
}
