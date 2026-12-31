package chat.haydn.shared

/**
 * A JPEG that loads step by step needs memory for the whole picture at once, and work for each step. So a small file could
 * keep a phone busy for minutes, or make Android end the app. The photos that Haydn sends have up to 17 million points and about
 * ten steps. A usual JPEG whose colors come one after the other needs just as much, so it counts as one with steps.
 * The same goes for a PNG that loads step by step, and one with 16 bits for each color takes twice the memory.
 */
internal object PhotoLimits {
    const val MOST_STEPS = 100
    /** Takes up to 400 MB while it is decoded, plus the picture itself. */
    const val MOST_POINTS = 64_000_000L
    /** For a PNG with 16 bits for each color. 64 million points took 717 MB on Android 9. */
    const val MOST_DEEP_POINTS = 24_000_000L
    /** For a photo that is decoded piece by piece. */
    const val MOST_STILL_POINTS = 220_000_000L
    /** Points times steps. */
    const val MOST_WORK = 1_600_000_000L

    /** Other kinds than JPEG and PNG are in memory in full size, however small they are shown. Only the user's own may be larger. */
    fun mostPoints(mimeType: String, isMoving: Boolean, isOwn: Boolean): Long = when {
        isMoving || mimeType == "image/gif" -> MOST_DEEP_POINTS
        isOwn || mimeType == "image/jpeg" || mimeType == "image/png" -> MOST_STILL_POINTS
        else -> MOST_DEEP_POINTS
    }

    private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    /** True for everything else, which has other limits. */
    fun allows(photo: ByteArray, size: Int = photo.size): Boolean {
        fun at(i: Int) = photo[i].toInt() and 0xff
        if (size >= 29 && PNG.indices.all { photo[it] == PNG[it] }) {
            fun number(i: Int) = (at(i).toLong() shl 24) or (at(i + 1).toLong() shl 16) or (at(i + 2).toLong() shl 8) or at(i + 3).toLong()
            val most = if (at(24) == 16) MOST_DEEP_POINTS else if (at(28) != 0) MOST_POINTS else return true
            // Not multiplied, because two numbers of this size may not fit.
            return number(20) == 0L || number(16) <= most / number(20)
        }
        if (size < 4 || at(0) != 0xff || at(1) != 0xd8) return true
        var points = 0L
        var steps = 0
        var colors = 0
        var isStepwise = false
        var i = 2
        while (i + 3 < size) {
            // Between two marks there is the picture itself. There, 0xff has a 0 after it, or the number of a restart.
            if (at(i) != 0xff || at(i + 1).let { it == 0 || it == 0xff || it in 0xd0..0xd7 }) { i++; continue }
            when (at(i + 1)) {
                0xd9 -> return true
                // The kinds of JPEG. 0xc4, 0xc8 and 0xcc are something else.
                in 0xc0..0xcf -> if (points == 0L && at(i + 1) !in setOf(0xc4, 0xc8, 0xcc)) {
                    if (i + 9 >= size) return true
                    points = (at(i + 5) shl 8 or at(i + 6)).toLong() * (at(i + 7) shl 8 or at(i + 8))
                    colors = at(i + 9)
                    isStepwise = at(i + 1) and 3 == 2
                    if (isStepwise && points > MOST_POINTS) return false
                }
                0xda -> if (points > 0) {
                    if (i + 4 >= size) return true
                    if (at(i + 4) < colors) isStepwise = true
                    steps++
                    if (isStepwise && (points > MOST_POINTS || steps > MOST_STEPS || steps * points > MOST_WORK)) return false
                }
            }
            i += 2 + (at(i + 2) shl 8 or at(i + 3))
        }
        return true
    }
}
