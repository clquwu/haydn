package chat.haydn.shared

import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        val text = """{"version":2,"made_at_ms":1,"servers":[{"address":"https://fi.example","operator":"Haydn","identity":"${"0a".repeat(32)}"}]}"""
        fun file(vararg signatures: String) = """{"list":"${text.toByteArray().base64()}","signatures":[${signatures.joinToString { "\"$it\"" }}]}"""
        assertEquals(2, assertNotNull(verifiedServerList(file(a.sign("list", text), c.sign("list", text)), keys)).version)
        assertNull(verifiedServerList(file(a.sign("list", text)), keys), "only one")
        assertNull(verifiedServerList(file(a.sign("list", text), a.sign("list", text)), keys), "the same one twice")
        assertNull(verifiedServerList(file(a.sign("list", text), signer().sign("list", text)), keys), "a stranger")
        assertNull(verifiedServerList(file(a.sign("list", text), b.sign("app", text)), keys), "signed for something else")
        assertNull(verifiedServerList(file(a.sign("list", text)), emptyList()), "nobody may sign")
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

            files.forEach { it.writeBytes(it.readBytes().apply { this[20] = (this[20] + 1).toByte() }) }
            assertNull(cache.get("p6"), "damaged")
            cache.put("p6", picture)
            assertContentEquals(picture, cache.get("p6"))
            cache.put("large", ByteArray(3_000))
            assertNull(cache.get("large"), "one file never takes a large part")
            cache.clear()
            key = ByteArray(32) { 6 }
            assertNull(cache.get("p6"))
            assertTrue(!File(folder, "media").exists())
        } finally {
            folder.deleteRecursively()
        }
    }
}
