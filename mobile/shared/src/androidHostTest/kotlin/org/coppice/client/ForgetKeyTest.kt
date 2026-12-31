package org.coppice.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** What the lock of the phone does to the opened key. In this package, because the class is internal to the SDK. */
class ForgetKeyTest {
    private class Memory : SealedKeyStore.Backend {
        var wrapped: ByteArray? = null
        val values = HashMap<String, ByteArray>()
        var isLocked = false
        /** The array that the store keeps. */
        val opened = mutableListOf<ByteArray>()
        override fun <T> locked(block: () -> T): T = synchronized(this) { block() }
        override fun deviceLocked() = isLocked
        override fun readWrapped() = wrapped?.copyOf()
        override fun writeWrapped(bytes: ByteArray) { wrapped = bytes.copyOf() }
        override fun wrap(plain: ByteArray, create: Boolean) = ByteArray(plain.size) { (plain[it].toInt() xor 0x55).toByte() }
        override fun unwrap(sealed: ByteArray) = wrap(sealed, false).also { opened += it }
        override fun hasMasterKey() = wrapped != null
        override fun readValue(slot: String) = values[slot]?.copyOf()
        override fun writeValue(slot: String, bytes: ByteArray) { values[slot] = bytes.copyOf() }
        override fun deleteValue(slot: String) { values.remove(slot) }
        override fun hasValues() = values.isNotEmpty()
        override fun random(size: Int) = ByteArray(size).also { java.security.SecureRandom().nextBytes(it) }
    }

    private fun SealedKeyStore.text(name: String) = read(name)!!.let { it.copyOfRange(32, it.size).decodeToString() }

    @Test
    fun the_key_is_wiped_and_opened_again_after_the_next_unlock() {
        val memory = Memory()
        SealedKeyStore(memory).compareExchange("a", null, "one".encodeToByteArray())
        val store = SealedKeyStore(memory)
        assertEquals("one", store.text("a"))
        assertEquals("one", store.text("a"))
        val before = memory.opened.size
        assertTrue(memory.opened.last().any { it != 0.toByte() })
        memory.isLocked = true
        store.forgetKey()
        assertTrue(memory.opened.last().all { it == 0.toByte() }, "nothing of it is left in memory")
        assertFails { store.read("a") }
        assertEquals(before, memory.opened.size)
        memory.isLocked = false
        assertEquals("one", store.text("a"))
        assertEquals(before + 1, memory.opened.size)
    }

    @Test
    fun forgetting_twice_or_before_the_first_use_changes_nothing() {
        val store = SealedKeyStore(Memory())
        store.forgetKey()
        store.compareExchange("a", null, "one".encodeToByteArray())
        store.forgetKey()
        store.forgetKey()
        assertEquals("one", store.text("a"))
    }
}
