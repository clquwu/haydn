package chat.haydn.shared

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrashReportTest {
    private val secret = "Alice 4f1c2ab39d4c5e6f7a8b9c0d1e2f3a4b https://relay.example 192.168.1.20 abandon ability zebra"

    private fun report(phone: CrashReport.Phone, error: Throwable = IllegalStateException(secret, java.io.IOException(secret))): CrashReport {
        val (what, places) = CrashReport.placesOf(error)
        return CrashReport(
            CrashReport.App("1.0.2", 12, "1.0.1"), phone,
            CrashReport.Crash(499_000, CrashKind.CODE, what, places, "main", CrashReport.duration(400_000), true),
            CrashReport.Before("Call", listOf(CrashStep.FRONT.label), "Wi-Fi"),
        )
    }

    @Test
    fun neverWhatAnErrorSays() {
        val text = report(CrashReport.phone("15", "Google", "Pixel 8", "arm64-v8a", 7_900_000_000, 20_000_000_000)).encoded()
        for (part in secret.split(' ')) assertFalse(part in text, part)
        assertTrue("java.lang.IllegalStateException caused by java.io.IOException" in text)
        assertTrue("chat.haydn.shared.CrashReportTest" in text, text)
        assertTrue(text.length < 16 * 1024)
        assertEquals(text, CrashReport.decode(text)?.encoded())
    }

    @Test
    fun aRareModelIsNotNamed() {
        fun phone(maker: String, model: String) = CrashReport.phone("14", maker, model, "arm64-v8a", 7_900_000_000, 20_000_000_000)
        assertEquals("Pixel 9 Pro XL", phone("Google", "Pixel 9 Pro XL").model)
        assertEquals("SM-S918", phone("samsung", "SM-S918B").model, "not where it was sold")
        for ((maker, model) in listOf("Google" to "Alice's Pixel", "Samsung" to "SM-X910", "Fairphone" to "FP5")) {
            assertEquals(CrashReport.Phone("14", maker), phone(maker, model))
            assertFalse("null" in report(phone(maker, model)).encoded())
        }
        assertEquals("another maker", phone("Tiny Phones Ltd", "One").maker)
    }

    @Test
    fun aFreezeShowsWhatTheMainThreadDid() {
        val trace = """
            DALVIK THREADS (40):
            "Signal Catcher" daemon prio=10 tid=6 Runnable
              at not.this.One.run(One.java:1)

            "main" prio=5 tid=1 Sleeping
              | group="main" sCount=1 ucsCount=0 flags=1 obj=0x721d6ab8 self=0xb40000
              native: #00 pc 000000000004f2dc  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+28)
              native: #01 pc 00000000003c1a10  /apex/com.android.art/lib64/libart.so (art::ConditionVariable::WaitHoldingLocks(art::Thread*)+140)
              at java.lang.Thread.sleep(Native method)
              - sleeping on <0x0b1c> (a java.lang.Object)
              at chat.haydn.app.MainActivity.onCreate(MainActivity.kt:234)

            "other" prio=5 tid=2 Waiting
              at not.this.Other.run(Other.java:1)
        """.trimIndent()
        assertEquals(
            listOf("libc.so syscall", "libart.so art::ConditionVariable::WaitHoldingLocks", "java.lang.Thread.sleep", "chat.haydn.app.MainActivity.onCreate:234"),
            CrashReport.placesInFreeze(trace),
        )
        assertEquals(emptyList(), CrashReport.placesInFreeze("nothing of that"))
    }

    @Test
    fun onlyTheCallsOfACrashInALibraryAreRead() {
        fun field(number: Int, value: Int) = byteArrayOf((number shl 3).toByte()) + if (value < 128) byteArrayOf(value.toByte()) else byteArrayOf((value and 127 or 128).toByte(), (value shr 7).toByte())
        fun part(number: Int, bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            fun number(value: Int) { var left = value; while (left > 127) { out.write(left and 127 or 128); left = left shr 7 }; out.write(left) }
            number(number shl 3 or 2)
            number(bytes.size)
            out.write(bytes)
            return out.toByteArray()
        }
        fun frame(at: Int, name: String, library: String) = part(4, field(1, at) + part(4, name.encodeToByteArray()) + part(6, library.encodeToByteArray()))
        fun thread(id: Int, frames: ByteArray) = part(16, field(1, id) + part(2, field(1, id) + part(2, secret.encodeToByteArray()) + frames))
        val tombstone = field(5, 900) + field(6, 901) + part(9, secret.encodeToByteArray()) + part(10, field(1, 11) + part(2, "SIGSEGV".encodeToByteArray())) +
            part(14, secret.encodeToByteArray()) + thread(900, frame(1, "not_this", "/a/b.so")) +
            thread(901, frame(300, "_ZN7coppice4sendE", "/data/app/chat.haydn.app-xyz/lib/arm64/libcoppice_mobile.so") + frame(16, "", "/apex/libc.so"))
        val found = Tombstone.read(tombstone.inputStream())!!
        assertEquals("SIGSEGV", found.signal)
        assertEquals(listOf("libcoppice_mobile.so+12c _ZN7coppice4sendE", "libc.so+10"), found.places)
        assertNull(Tombstone.read("not a tombstone at all".encodeToByteArray().inputStream())?.places?.firstOrNull())
    }

    @Test
    fun theLastStepsAreThereAfterwards() {
        val file = File.createTempFile("trail", null)
        try {
            assertNull(CrashTrail.start(file, 12, "1.0.2", null, 1_000, 500))
            repeat(30) { CrashTrail.step(CrashStep.TEXT) }
            CrashTrail.step(CrashStep.FRONT)
            CrashTrail.step(CrashStep.SPACES)
            CrashTrail.network("mobile")
            val run = CrashTrail.start(file, 13, "1.0.3", "1.0.2", 2_000, 500)!!
            assertEquals(20, run.steps.size)
            assertEquals(listOf("sent a message", "opened the app", "opened Spaces"), run.steps.takeLast(3))
            assertEquals(listOf<Any?>(1_000L, 500L, 12, "1.0.2", null, true, "Spaces", "mobile"), listOf(run.startedAtMs, run.bootedAtMs, run.build, run.version, run.from, run.inFront, run.screen, run.network))
            assertEquals("1.0.2", CrashTrail.now()!!.from)
            assertEquals(listOf("started the app"), CrashTrail.now()!!.steps)
        } finally {
            file.delete()
        }
    }

    @Test
    fun howOften() {
        assertEquals(listOf("1st time", "2nd time", "3rd time", "4th time", "10th time", "more than 10 times"), listOf(1, 2, 3, 4, 10, 11).map(CrashReport::nth))
    }
}
