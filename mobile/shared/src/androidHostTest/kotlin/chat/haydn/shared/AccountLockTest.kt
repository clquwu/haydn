package chat.haydn.shared

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class AccountLockTest {
    private val account = "ab".repeat(32)
    private val group = "cd".repeat(32)
    private val place = AccountLock.chat(group)
    private val secret = ByteArray(64) { (255 - it).toByte() }
    private val words = AccountLock.privateHalf(ByteArray(64) { it.toByte() })
    private val public = AccountLock.publicHalf(words)

    private fun tied(at: String = place, who: String = account, what: ByteArray = secret) = AccountLock.tie(public, at, who, AccountLock.lock(public, who, what))
    private fun me(what: ByteArray = secret, who: String = account) = testMe.copy(accountIdHex = who, locked = AccountLock.lock(public, who, what))
    private fun chat(id: String, me: ChatAccount) = ConversationCryptoMeta(id, true, "", "", "bb", me = me, peerSide = "side", peerDeviceIdHex = "phone")

    /** Calculated with another implementation. If this changes, no phone can open what is in the backups. */
    @Test fun aKnownExample() {
        assertEquals("5bb62d8a3362ffeb6098125ef24a824db33ee03ee305c704a7beac9eecaa496d", words.toHexLower())
        assertEquals("1568217ee2eddd2e0c2be05ddefb039ae8d30c847a56a6fd5104d0a72ae23456", public)
        val known = "AlfbSzWfI65eFG5OJRIFZwRyJQY0jBUMFHU9DJM9BNQhAgICAgICAgICAgICDvrsg8ggFfzNXLKjHm52qj67A5urfu8sECxXkgXCc7yyvuiNVcgLbEM11UISBPkgF2Y6YS7+EE50sSG3w+DdJYLdwhxSIRMQJH6l6+g/+uKGB5NgEqt5a+8jbUGPRMMvNw30FZkLf6rSQUFHP0BT+lpm8UOXw+DKn4bwYxVk15NOgHk8Y1dkJ4A2VXYn"
        assertContentEquals(secret, AccountLock.open(words, place, account, known))
        fun seal(kind: Int, at: String, what: ByteArray, once: Int, nonce: Int) = AccountLock.seal(public, kind, at, account, what, ByteArray(32) { once.toByte() }) { key, plain, about ->
            val iv = ByteArray(12) { nonce.toByte() }
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD(about)
                iv + doFinal(plain)
            }
        }
        assertEquals(known, Base64.encode(seal(2, place, seal(1, "", secret, 7, 1), 9, 2)))
    }

    @Test fun onlyTheRightWordsOpenItAndOnlyInItsPlace() {
        val locked = tied()
        assertContentEquals(secret, AccountLock.open(words, place, account, locked))
        assertTrue(locked != tied(), "never the same twice")
        assertFails("other words") { AccountLock.open(AccountLock.privateHalf(ByteArray(64) { 1 }), place, account, locked) }
        assertFails("another chat") { AccountLock.open(words, AccountLock.chat("ce".repeat(32)), account, locked) }
        assertFails("a Space with the same number") { AccountLock.open(words, AccountLock.space(group), account, locked) }
        assertFails("another account") { AccountLock.open(words, place, "ac".repeat(32), locked) }
        assertFails("not tied yet") { AccountLock.open(words, place, account, AccountLock.lock(public, account, secret)) }
        assertFails("one that was tied is taken for one that wasn't") { AccountLock.open(words, AccountLock.space("s"), account, AccountLock.tie(public, AccountLock.space("s"), account, locked)) }
        val bytes = Base64.decode(locked)
        for (size in listOf(0, 1, 32, 33, 60, 61, 62, bytes.size - 1)) assertFails("cut to $size") { AccountLock.open(words, place, account, Base64.encode(bytes.copyOf(size))) }
        assertFails("too long") { AccountLock.open(words, place, account, Base64.encode(bytes + 0)) }
        for (i in bytes.indices) assertFails("byte $i") { AccountLock.open(words, place, account, Base64.encode(bytes.copyOf().also { it[i] = (it[i] + 1).toByte() })) }
        // A public half that makes a key everybody knows.
        assertFails { AccountLock.lock("00".repeat(32), account, secret) }
    }

    @Test fun whatIsLockedForARequestByUsernameNeverOpensHereOrTheOtherWayRound() {
        val request = SealedIntroCrypto.sealUsernameRequest(public, "", "Ada", "Hi", WhoIAm(account, proof = JsonObject(emptyMap()), record = JsonObject(emptyMap())))
        val parts = Json.decodeFromString<Map<String, JsonElement>>(request)
        fun text(name: String) = (parts.getValue(name) as JsonPrimitive).content
        val asSecret = byteArrayOf(1) + text("epk").hexToBytes() + Base64.decode(text("ct"))
        assertFails { AccountLock.open(words, place, account, AccountLock.tie(public, place, account, Base64.encode(asSecret))) }
        val locked = Base64.decode(AccountLock.lock(public, account, ByteArray(SealedIntroCrypto.BUCKET_BYTES)))
        val asRequest = """{"v":3,"epk":"${locked.copyOfRange(1, 33).toHexLower()}","ct":"${Base64.encode(locked.copyOfRange(33, locked.size))}"}"""
        assertFails { SealedIntroCrypto.openUsernameRequest(words.toHexLower(), public, "haydn.account_secret.v1|1|$account|", asRequest) }
    }

    /** A search of everything that the phone saves. */
    @Test fun noOpenSecretIsOnThePhoneOrInTheContactListAfterAChatWasMade() {
        val space = SpaceAccount(me().locked, listOf("https://hub.example"), keys = testMe, accountIdHex = account)
        val before = PersistedBetaBundle(
            accountLockHex = public, conversationMeta = mapOf(group to chat(group, me())), spareAccounts = listOf(me()), spaceAccounts = mapOf("sp-1" to space),
            appState = HaydnAppState(conversations = listOf(BetaConversation(group, "Ada", group, "bb", messages = emptyList()))),
        )
        val phone = before.tyingAccounts()
        assertEquals(phone, phone.tyingAccounts(), "once is enough")
        val saved = Json.encodeToString(phone)
        val list = phone.directorySnapshot().first
        for (text in listOf(saved, Json.encodeToString(list))) for (form in listOf(secret.toHexLower(), Base64.encode(secret), Base64.UrlSafe.encode(secret).trimEnd('='), Base64.encode(secret).take(40))) {
            assertTrue(form !in text)
        }
        assertTrue(words.toHexLower() !in saved && Base64.encode(words) !in saved)
        assertTrue(before.conversationMeta.getValue(group).me.locked !in saved, "nothing that could be tied to another chat")
        assertContentEquals(secret, AccountLock.open(words, place, account, phone.conversationMeta.getValue(group).me.locked))
        assertContentEquals(secret, AccountLock.open(words, AccountLock.space("sp-1"), account, list.spaces.single().locked))
    }

    @Test fun aRestoreOpensThemUntilThereAreKeys() {
        val list = PersistedBetaBundle(accountLockHex = public, spaceAccounts = mapOf("a" to SpaceAccount(me().locked, listOf("https://hub.example"), testMe, accountIdHex = account), "b" to SpaceAccount(me().locked, listOf("https://hub.example"), testMe, accountIdHex = account)))
            .tyingAccounts().directorySnapshot().first
        val swapped = list.copy(spaces = list.spaces.map { it.copy(locked = list.spaces.first { other -> other != it }.locked) })
        fun restored(from: RecoveryDirectoryPayload, key: ByteArray = words) = PersistedBetaBundle().withDirectory(from, late = false, nowMs = 1).openingAccounts(key)
        assertEquals(setOf(Base64.encode(secret)), restored(list).spaceAccounts.values.mapTo(HashSet()) { it.opened })
        assertEquals(setOf(""), restored(swapped).spaceAccounts.values.mapTo(HashSet()) { it.opened })
        assertEquals(setOf(""), restored(list, AccountLock.privateHalf(ByteArray(64))).spaceAccounts.values.mapTo(HashSet()) { it.opened })
        val phone = restored(list)
        assertTrue(phone.openWithoutUse().containsAll(listOf("a", "b")), "nobody opens a Space that the user left, but its secret must not stay open")
        assertEquals(setOf(newKeys("a"), newKeys("b")), phone.spaceTurns().keys)
        val done = phone.copy(spaceAccounts = phone.spaceAccounts.mapValues { it.value.copy(keys = testMe, opened = "") })
        assertEquals(emptySet(), done.spaceTurns().keys)
        assertEquals(done, done.openingAccounts(words), "one that has keys stays locked")
    }

    @Test fun aPublicHalfThatWasExchangedIsNoticedAndRepaired() {
        val thief = AccountLock.publicHalf(AccountLock.privateHalf(ByteArray(64) { 9 }))
        val good = PersistedBetaBundle(accountLockHex = public, conversationMeta = mapOf(group to chat(group, me()))).tyingAccounts()
        assertNull(good.withAccountLock(words))
        val stolen = testMe.copy(accountIdHex = account, locked = AccountLock.lock(thief, account, secret))
        val changed = good.copy(accountLockHex = thief, conversationMeta = good.conversationMeta + ("ef" to chat("ef", stolen)), spareAccounts = listOf(stolen)).tyingAccounts()
        val repaired = changed.withAccountLock(words)!!
        assertEquals(public, repaired.accountLockHex)
        assertEquals(good.conversationMeta.getValue(group), repaired.conversationMeta.getValue(group))
        assertEquals("", repaired.conversationMeta.getValue("ef").me.locked, "nobody could open it any more")
        assertEquals(emptyList(), repaired.spareAccounts)
        assertNull(repaired.withAccountLock(words))
        // It can't stop the phone from saving either.
        assertEquals(changed.copy(accountLockHex = "nonsense"), changed.copy(accountLockHex = "nonsense").tyingAccounts())
    }

    @Test fun theKeyForLateListsGoes() = runTest {
        val key = KeyForLateLists(backgroundScope)
        assertNull(key.get(1))
        key.keep(words, nowMs = 10)
        assertContentEquals(words, key.get(11))
        assertNull(key.get(10 + 3_600_001))
        assertNull(key.get(11))
        key.keep(words, nowMs = 10)
        advanceTimeBy(KeyForLateLists.KEPT_MS + 1)
        assertNull(key.get(11), "gone after an hour even without asking")
        key.keep(words, nowMs = 10)
        key.forget()
        assertNull(key.get(11))
    }

    @Test fun restoredChatsWithoutKeySaySoAndGetSpreadTurnsWhenOpened() {
        val ids = listOf("1".repeat(64), "2".repeat(64), "3".repeat(64))
        val entries = ids.map { id ->
            RecoveryContactEntry(
                id, "bb".repeat(32), "Bob",
                goesOn = GoesOn(account, tied(at = AccountLock.chat(id)), listOf("https://a.example"), "a1".repeat(32)),
            )
        }
        val payload = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 5, contacts = entries, writer = "")
        val before = PersistedBetaBundle(accountLockHex = public, appState = HaydnAppState(isOnboarded = true, meAccountIdHex = account))
            .withDirectory(payload, late = false, nowMs = 100L)
        assertEquals(ids.toSet(), before.chatsNeedingWords())

        var step = 0L
        val opened = before.openingAccounts(words).withOpenedChatTurns(before, nowMs = 5_000L) { ++step * 1_000L }
        assertEquals(emptySet(), opened.chatsNeedingWords())
        assertTrue(ids.all { opened.restoredChats.getValue(it).sinceMs == 5_000L })
        val turns = ids.map { opened.spaceTurns().getValue(goOn(it)) }
        assertEquals(3, turns.toSet().size)
    }
}
