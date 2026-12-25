package chat.haydn.app

import chat.haydn.shared.HttpRelayClient
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Java 21 gave the collections new functions, such as `SortedMap.lastEntry()`. The build knows them, but phones before
 * Android 15 don't, and there the app fails only when it gets to that line.
 */
class OlderAndroidTest {
    private val newNames = setOf("getFirst", "getLast", "removeFirst", "removeLast", "addFirst", "addLast", "reversed", "firstEntry", "lastEntry",
        "pollFirstEntry", "pollLastEntry", "putFirst", "putLast", "sequencedKeySet", "sequencedValues", "sequencedEntrySet")
    // These always had them, all but `reversed`.
    private val old = setOf("java/util/Deque", "java/util/ArrayDeque", "java/util/LinkedList", "java/util/NavigableMap", "java/util/TreeMap",
        "java/util/concurrent/ConcurrentSkipListMap", "java/util/concurrent/ConcurrentNavigableMap",
        "java/util/concurrent/BlockingDeque", "java/util/concurrent/LinkedBlockingDeque", "java/util/concurrent/ConcurrentLinkedDeque")

    private fun isTooNew(owner: String, name: String) = owner.startsWith("java/util/") && name in newNames && (owner !in old || name == "reversed")

    @Test
    fun `no collection function that phones before Android 15 lack`() {
        assertTrue(isTooNew("java/util/SortedMap", "lastEntry") && isTooNew("java/util/List", "removeFirst"))
        var classes = 0
        val found = listOf(MainActivity::class.java, HttpRelayClient::class.java).map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
            .flatMap { place ->
                val calls = mutableListOf<String>()
                fun look(name: String, bytes: InputStream) {
                    classes++
                    called(bytes).filter { (owner, function) -> isTooNew(owner, function) }.forEach { (owner, function) -> calls += "$name: $owner.$function" }
                }
                if (place.isDirectory) place.walk().filter { it.extension == "class" }.forEach { file -> file.inputStream().use { look(file.name, it) } }
                else ZipFile(place).use { zip -> zip.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { look(it.name, zip.getInputStream(it)) } }
                calls
            }
        assertTrue("Only $classes classes were found", classes > 1_000)
        assertEquals(emptyList<String>(), found)
    }

    /** What a class file calls: the owner and the name of each function. */
    private fun called(file: InputStream): List<Pair<String, String>> {
        val data = DataInputStream(file.buffered())
        data.readInt(); data.readInt()
        val size = data.readUnsignedShort()
        val texts = HashMap<Int, String>()
        val links = HashMap<Int, Pair<Int, Int>>()
        val calls = mutableListOf<Int>()
        var i = 1
        while (i < size) {
            when (val tag = data.readUnsignedByte()) {
                1 -> texts[i] = data.readUTF()
                3, 4 -> data.readInt()
                5, 6 -> { data.readLong(); i++ }
                7, 8, 16, 19, 20 -> links[i] = data.readUnsignedShort() to 0
                9, 10, 11, 12, 17, 18 -> { links[i] = data.readUnsignedShort() to data.readUnsignedShort(); if (tag == 10 || tag == 11) calls += i }
                15 -> { data.readUnsignedByte(); data.readUnsignedShort() }
                else -> error("Not a class file")
            }
            i++
        }
        return calls.map { call ->
            val (owner, name) = links.getValue(call)
            texts.getValue(links.getValue(owner).first) to texts.getValue(links.getValue(name).first)
        }
    }
}
