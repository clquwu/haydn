package chat.haydn.shared

/**
 * When this phone asks the other one again for the rest of a large file. It only looks when it hears something anyway: after the
 * app starts, after the connection is back, or when something comes from that contact. Nothing wakes a phone for this.
 */
internal object AskAgain {
    /** After each time that brought nothing new, the next pause is longer. So a contact whose app is broken can't keep both phones busy. */
    val PAUSES_MS = listOf(15 * 60_000L, 3_600_000L, 6 * 3_600_000L, 24 * 3_600_000L)
    const val MOST_AT_ONCE = 3

    /** [have]: how many pieces are here. [isFirst]: this file wasn't asked for since the app started. */
    fun isDue(file: LargeFile, have: Int, nowMs: Long, isFirst: Boolean): Boolean {
        if (file.laterAtMs > nowMs) return false
        val pause = when {
            // Also once the servers pass on more of it again.
            have > 0 || file.laterAtMs > file.askedAtMs -> PAUSES_MS[(quiet(file, have) - 1).coerceIn(PAUSES_MS.indices)]
            isFirst && file.wanted -> PAUSES_MS.first()
            // The question waits for the other phone.
            else -> PAUSES_MS.last()
        }
        return nowMs - file.askedAtMs !in 0 until pause
    }

    private fun quiet(file: LargeFile, have: Int) = if (have > file.askedWith) 0 else file.quietAsks

    /** [isRound]: after a pause, and not right after a transfer broke off. */
    fun asked(file: LargeFile, have: Int, nowMs: Long, isRound: Boolean): LargeFile {
        val before = quiet(file, have)
        return file.copy(askedAtMs = nowMs, askedWith = have, quietAsks = if (isRound) before + 1 else maxOf(before, 1))
    }

    /** Which of [files] to ask for now, so that no more than [MOST_AT_ONCE] are under way. Who waited longest comes first. */
    fun next(files: List<LargeFile>, underWay: Int, nowMs: Long, isFirst: (LargeFile) -> Boolean, have: (LargeFile) -> Int): List<LargeFile> =
        files.asSequence()
            // Before that no file is due. Counting pieces means looking at the disk.
            .filter { nowMs - it.askedAtMs !in 0 until PAUSES_MS.first() }
            .sortedBy { it.askedAtMs }
            .filter { isDue(it, have(it), nowMs, isFirst(it)) }
            .take((MOST_AT_ONCE - underWay).coerceAtLeast(0)).toList()
}
