package chat.haydn.shared

import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SignedFilesTest {
    private fun signer(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun ByteArray.base64() = Base64.getEncoder().encodeToString(this)
    private val KeyPair.shown get() = public.encoded.base64()
    private fun KeyPair.sign(kind: String, text: String) = Signature.getInstance("SHA256withECDSA").run {
        initSign(private)
        update("haydn-$kind-release-v1\n$text".toByteArray())
        sign().base64()
    }

    @Test
    fun onlyOurReleaseCounts() {
        val (ours, other) = signer() to signer()
        val text = """{"version_code":7,"version":"0.3.0","made_at_ms":1,"file":"haydn-7.apk","size":9,"sha256":"${"ab".repeat(32)}"}"""
        fun file(content: String, signature: String) = """{"release":"${content.toByteArray().base64()}","signature":"$signature"}"""
        assertEquals(7, assertNotNull(verifiedRelease(file(text, ours.sign("app", text)), ours.shown)).versionCode)
        assertNull(verifiedRelease(file(text, other.sign("app", text)), ours.shown), "somebody else's")
        assertNull(verifiedRelease(file(text.replace("7", "8"), ours.sign("app", text)), ours.shown), "changed")
        assertNull(verifiedRelease(file(text, ours.sign("server", text)), ours.shown), "a release of the servers")
        assertNull(verifiedRelease(file(text, "AAAA"), ours.shown), "no signature")
    }

    @Test
    fun theServerListNeedsMostOfItsSigners() {
        val (a, b, c) = listOf(signer(), signer(), signer())
        val keys = listOf(a, b, c).map { it.shown }
        val text = """{"version":2,"made_at_ms":1,"servers":[{"address":"https://fi.example","operator":"Haydn","identity":"${"0a".repeat(32)}","known":true}]}"""
        fun file(vararg signatures: String) = """{"list":"${text.toByteArray().base64()}","signatures":[${signatures.joinToString { "\"$it\"" }}]}"""
        assertEquals(2, assertNotNull(verifiedServerList(file(a.sign("list", text), c.sign("list", text)), keys)).version)
        assertNull(verifiedServerList(file(a.sign("list", text)), keys), "only one")
        assertNull(verifiedServerList(file(a.sign("list", text), a.sign("list", text)), keys), "the same one twice")
        assertNull(verifiedServerList(file(a.sign("list", text), signer().sign("list", text)), keys), "a stranger")
        assertNull(verifiedServerList(file(a.sign("list", text), b.sign("app", text)), keys), "signed for something else")
        assertNull(verifiedServerList(file(a.sign("list", text)), emptyList()), "nobody may sign")
    }

    @Test
    fun aListThatPhonesWouldRefuseIsNotAccepted() {
        val a = signer()
        val server = """{"address":"https://fi.example","operator":"Haydn","identity":"${"0a".repeat(32)}","known":true}"""
        fun accepts(vararg servers: String): Boolean {
            val text = """{"version":2,"made_at_ms":1,"servers":[${servers.joinToString()}]}"""
            return verifiedServerList("""{"list":"${text.toByteArray().base64()}","signatures":["${a.sign("list", text)}"]}""", listOf(a.shown)) != null
        }
        assertTrue(accepts(server))
        assertFalse(accepts(server, server), "twice the same")
        assertFalse(accepts(server.replace("fi.example", "fi.example/")), "a slash at the end")
        assertFalse(accepts(server.replace("fi.example", "fi.example:443")), "the usual port")
        assertFalse(accepts(server.replace("Haydn", "H".repeat(61))), "a long name")
    }

    /** release/release.sh runs this with the list that it is about to build in, and reads the file that this writes. */
    @Test
    fun theListForARelease() {
        val list = File(System.getenv("HAYDN_CHECK_LIST") ?: return)
        val verified = verifiedServerList(list.readText(), System.getenv("HAYDN_CHECK_LIST_KEYS").split(','))
        val servers = verified?.servers
        assertTrue(!servers.isNullOrEmpty(), "Phones would refuse this list")
        val file = Json.parseToJsonElement(list.readText()).jsonObject.getValue("list").jsonPrimitive.content
        val signed = Json.parseToJsonElement(Base64.getDecoder().decode(file).decodeToString()).jsonObject.getValue("servers").jsonArray
        assertEquals(signed.size, servers.size, "Phones would leave out a server of this list")
        // Those of somebody else that pass requests on to ours.
        val between = ServerChoice(verified).run { passers.filterNot(::isKnown) }
        File("$list.between").writeText(between.joinToString())
        File("$list.accepted").writeText(servers.joinToString { it.address })
    }

    @Test
    fun serversThatCannotAnswerAreNotAskedEachTimeTheAppOpens() {
        var now = 1_000_000_000L
        val daily = DailyCheck { now }
        val before = now - 25 * 3_600_000L
        assertTrue(daily.isDue(before))
        assertFalse(daily.isDue(now - 3_600_000L), "it worked an hour ago")
        daily.failed()
        now += 2 * 60_000
        assertFalse(daily.isDue(before))
        now += 15 * 60_000
        assertTrue(daily.isDue(before))
        daily.failed()
        now -= 3_600_000
        assertTrue(daily.isDue(before), "the clock was set back")
    }

    @Test
    fun aDamagedStartOfAnUpdateIsFetchedAgain() = runBlocking {
        val folder = kotlin.io.path.createTempDirectory().toFile()
        try {
            val good = ByteArray(10) { it.toByte() }
            val hash = MessageDigest.getInstance("SHA-256").digest(good).toHexLower()
            val release = AppRelease(7, "0.3.0", madeAtMs = 1, file = "haydn-7.apk", size = 10, sha256 = hash)
            val apk = File(folder, "apk")
            var asked = 0
            suspend fun fetch(from: ByteArray) = fetchRelease(release, apk, listOf("https://fi.example")) { _, start ->
                asked++
                from.copyOfRange(start.toInt(), minOf(start.toInt() + 5, 10))
            }
            apk.writeBytes(ByteArray(5) { 9 })
            assertTrue(fetch(good))
            assertContentEquals(good, apk.readBytes())
            assertEquals(3, asked, "the rest, then all of it")

            apk.delete()
            asked = 0
            assertFalse(fetch(ByteArray(10)))
            assertEquals(2, asked, "a server with a wrong file is asked once")

            val stuck = object : File(apk.path) {
                override fun delete(): Boolean = throw AssertionError("a file that can't be deleted would be checked again and again")
            }
            stuck.writeBytes(ByteArray(10) { 9 })
            assertTrue(fetchRelease(release, stuck, listOf("https://fi.example")) { _, start -> good.copyOfRange(start.toInt(), 10) })
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun aDownloadThatEndsAfterTheAccountWasDeletedIsNotKept() {
        val folder = kotlin.io.path.createTempDirectory().toFile()
        try {
            val cache = MediaCache(File(folder, "media")) { ByteArray(32) { 5 } }
            val before = cache.turn
            cache.clear()
            cache.put("a", ByteArray(100), before)
            assertNull(cache.get("a"))
            cache.put("a", ByteArray(100), cache.turn)
            assertNotNull(cache.get("a"))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun picturesAreKeptEncryptedAndTheOldestGoFirst() {
        val folder = kotlin.io.path.createTempDirectory().toFile()
        try {
            var key: ByteArray? = null
            fun cache() = MediaCache(File(folder, "media"), maxBytes = 10_000) { key?.copyOf() }
            cache().put("a", ByteArray(100))
            assertNull(cache().get("a"), "without a key nothing is written")
            key = ByteArray(32) { 5 }

            val picture = "a picture of a cat".repeat(100).toByteArray()
            val cache = cache()
            for (n in 1..5) {
                cache.put("p$n", picture)
                File(folder, "media").listFiles()!!.filter { it.lastModified() > 1_000_000 }.forEach { it.setLastModified(n * 1_000L) }
            }
            assertNotNull(cache.get("p1"), "used again, so it isn't the oldest any more")
            cache.put("p6", picture)
            assertContentEquals(picture, cache().get("p6"), "also after a restart")
            assertContentEquals(picture, cache.get("p1"))
            assertNull(cache.get("p2"), "the oldest")
            val files = File(folder, "media").listFiles()!!.toList()
            assertTrue(files.sumOf { it.length() } <= 10_000)
            assertTrue(files.none { "cat" in it.readText(Charsets.ISO_8859_1) || "p" in it.name })

            // What still has to be sent isn't deleted, even if it is the oldest.
            val sending = MediaCache(File(folder, "sending"), maxBytes = 10_000) { ByteArray(32) { 5 } }
            sending.waiting = { listOf("w1") }
            sending.put("w1", picture)
            for (n in 2..9) sending.put("w$n", picture)
            assertContentEquals(picture, sending.get("w1"))
            assertNull(sending.get("w2"))
            assertNotNull(sending.get("w9"))

            files.forEach { it.writeBytes(it.readBytes().apply { this[20] = (this[20] + 1).toByte() }) }
            assertNull(cache.get("p6"), "damaged")
            cache.put("p6", picture)
            assertContentEquals(picture, cache.get("p6"))
            cache.put("p6", "another".toByteArray())
            assertContentEquals(picture, cache.get("p6"))
            cache.forget("p6")
            cache.put("p6", "another".toByteArray())
            assertContentEquals("another".toByteArray(), cache().get("p6"), "a broken one is replaced for good")
            cache.forget("p6")
            cache.put("p6", picture)
            cache.put("large", ByteArray(3_000))
            assertNull(cache.get("large"), "one file never takes a large part")
            // Android may delete some at any time. Then there is room again, and nothing else has to go.
            val media = File(folder, "media")
            media.listFiles()!!.sortedBy { it.lastModified() }.take(2).forEach { it.delete() }
            val left = media.list()!!.toSet()
            cache.put("p7", picture)
            cache.put("p8", picture)
            assertTrue(media.list()!!.toSet().containsAll(left) && media.list()!!.size == left.size + 2)
            cache.clear()
            key = ByteArray(32) { 6 }
            assertNull(cache.get("p6"))
            assertTrue(!File(folder, "media").exists())
        } finally {
            folder.deleteRecursively()
        }
    }
}
