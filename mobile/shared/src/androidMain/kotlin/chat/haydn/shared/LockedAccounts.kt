package chat.haydn.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The accounts of chats, groups and Spaces outlive this phone: with its secret, a restored phone takes such an account over.
 * So nobody may find these secrets on a phone. They are locked with [AccountLock] as soon as they are made, and only opened
 * while somebody enters the 24 words to restore an account. Then they are open until their servers gave this phone the last
 * signed device list, because the next one has to follow from it.
 */

/** Ties what was made for no chat yet to where it is used now. A key that isn't one ties nothing, which [checkAccountLock] repairs. */
internal fun PersistedBetaBundle.tyingAccounts(): PersistedBetaBundle {
    if (accountLockHex.isEmpty()) return this
    fun tie(locked: String, place: String, account: String) =
        if (locked.isEmpty() || AccountLock.isTied(locked)) locked else runCatching { AccountLock.tie(accountLockHex, place, account, locked) }.getOrDefault(locked)
    fun ChatAccount.at(place: String) = tie(locked, place, accountIdHex).let { if (it == locked) this else copy(locked = it) }
    val chats = conversationMeta.mapNotNull { (id, chat) -> chat.me.at(AccountLock.chat(nameOf(id))).takeIf { it != chat.me }?.let { id to chat.copy(me = it) } }
    val groups = smallGroups.mapNotNull { (id, group) -> group.me?.at(AccountLock.chat(nameOf(id)))?.takeIf { it != group.me }?.let { id to group.copy(me = it) } }
    val spaces = spaceAccounts.mapNotNull { (id, space) -> tie(space.locked, AccountLock.space(id), space.accountIdHex).takeIf { it != space.locked }?.let { id to space.copy(locked = it) } }
    return if (chats.isEmpty() && groups.isEmpty() && spaces.isEmpty()) this
        else copy(conversationMeta = conversationMeta + chats, smallGroups = smallGroups + groups, spaceAccounts = spaceAccounts + spaces)
}

/** The secret in base64, or empty if these words don't open it or if there is none. */
internal fun openedSecret(privateHalf: ByteArray, place: String, account: String, locked: String): String {
    val secret = runCatching { AccountLock.open(privateHalf, place, account, locked) }.getOrNull() ?: return ""
    return try { kotlin.io.encoding.Base64.encode(secret) } finally { secret.fill(0) }
}

/** With the secrets that only the 24 words open, for accounts that this phone has no keys of yet. */
internal fun PersistedBetaBundle.openingAccounts(privateHalf: ByteArray): PersistedBetaBundle = copy(
    spaceAccounts = spaceAccounts.mapValues { (id, space) ->
        if (space.keys != null || space.opened.isNotEmpty()) space else space.copy(opened = openedSecret(privateHalf, AccountLock.space(id), space.accountIdHex, space.locked))
    },
    restoredChats = restoredChats.mapValues { (id, chat) ->
        val on = chat.goesOn
        if (on == null || chat.sinceMs == 0L || on.locked.isEmpty() || chat.keys != null || chat.opened.isNotEmpty()) chat else chat.copy(opened = openedSecret(privateHalf, AccountLock.chat(nameOf(id)), on.account, on.locked))
    },
)

/**
 * With the right public half in place of another one, or null if it was right. Whatever was locked for another one never opens
 * with the 24 words, so it goes.
 */
internal fun PersistedBetaBundle.withAccountLock(privateHalf: ByteArray): PersistedBetaBundle? {
    val right = AccountLock.publicHalf(privateHalf)
    if (accountLockHex == right) return null
    fun kept(place: String, account: String, locked: String) = if (openedSecret(privateHalf, place, account, locked).isEmpty()) "" else locked
    fun ChatAccount.kept(place: String) = copy(locked = kept(place, accountIdHex, locked))
    return copy(
        accountLockHex = right,
        // Nobody uses them yet. New ones are made.
        spareAccounts = emptyList(),
        conversationMeta = conversationMeta.mapValues { (id, chat) -> chat.copy(me = chat.me.kept(AccountLock.chat(nameOf(id)))) },
        restoredChats = restoredChats.mapValues { (id, chat) ->
            chat.copy(goesOn = chat.goesOn?.takeIf { it.locked.isEmpty() || kept(AccountLock.chat(nameOf(id)), it.account, it.locked).isNotEmpty() })
        },
        smallGroups = smallGroups.mapValues { (id, group) -> group.copy(me = group.me?.kept(AccountLock.chat(nameOf(id)))) },
        spaceAccounts = spaceAccounts.mapValues { (id, space) -> space.copy(locked = kept(AccountLock.space(id), space.accountIdHex, space.locked)) },
    )
}

/** Restored chats that nobody can open without the 24 words. */
internal fun PersistedBetaBundle.chatsNeedingWords(): Set<String> = restoredChats.filterValues { chat ->
    val on = chat.goesOn
    chat.sinceMs > 0 && on != null && on.locked.isNotEmpty() && on.side.isNotEmpty() && chat.keys == null && chat.opened.isEmpty()
}.keys

/** Starts the waiting clock and spreads turns for chats that were just opened with the 24 words. */
internal fun PersistedBetaBundle.withOpenedChatTurns(
    before: PersistedBetaBundle, nowMs: Long, laterMs: () -> Long,
): PersistedBetaBundle {
    val opened = before.chatsNeedingWords() - chatsNeedingWords()
    if (opened.isEmpty()) return this
    return copy(
        restoredChats = restoredChats.mapValues { (id, chat) -> if (id in opened) chat.copy(sinceMs = nowMs) else chat },
    ).withTurns(opened.map(::goOn), nowMs, laterMs)
}

/** Whenever somebody enters the 24 words. Also opens what a restore found too late. Says so if something changed the key on this phone. */
internal fun AndroidHaydnBetaController.checkAccountLockLocked(rootSeed64: ByteArray) {
    val key = AccountLock.privateHalf(rootSeed64)
    try {
        val before = bundle
        val repaired = before.withAccountLock(key)
        val next = (repaired ?: before).openingAccounts(key).withOpenedChatTurns(before, System.currentTimeMillis(), ::laterMs)
        if (next != before) commitBundle(next)
        if (repaired != null && before.accountLockHex.isNotEmpty()) throw NotDoneException(HaydnErrorCopy.ACCOUNT_LOCK_CHANGED)
    } finally {
        key.fill(0)
    }
}

internal fun AndroidHaydnBetaController.checkAccountLockLocked(words: List<String>) {
    val seed = Bip39.toSeed64(words)
    try { checkAccountLockLocked(seed) } finally { seed.fill(0) }
}

/**
 * The private half of [AccountLock] while a restore still waits for a server that didn't answer. Only in memory, and for an
 * hour at most: whatever the contact list of that server has can't be opened later without the 24 words.
 */
internal class KeyForLateLists(
    private val scope: CoroutineScope,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private var key: ByteArray? = null
    private var untilMs = 0L
    private var clearJob: Job? = null

    @Synchronized fun keep(privateHalf: ByteArray, nowMs: Long) {
        forget()
        key = privateHalf.copyOf()
        untilMs = nowMs + KEPT_MS
        clearJob = scope.launch {
            wait(KEPT_MS)
            forget()
        }
    }

    /** The caller erases it. */
    @Synchronized fun get(nowMs: Long): ByteArray? {
        if (nowMs > untilMs) forget()
        return key?.copyOf()
    }

    @Synchronized fun forget() {
        clearJob?.cancel()
        clearJob = null
        key?.fill(0)
        key = null
    }

    internal companion object { const val KEPT_MS = 3_600_000L }
}
