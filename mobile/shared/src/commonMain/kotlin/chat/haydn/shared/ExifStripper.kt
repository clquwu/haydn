package chat.haydn.shared

/**
 * Pure KMP client-side image metadata stripper (Audits M-06, R2-L01, R3-M06, L-03, Neon M-07, Codex M-13):
 * - Uses primitive `ByteArray` output buffer (zero boxed `ArrayList<Byte>` memory amplification).
 * - **JPEG:** parses ALL segments and entropy-coded scans cleanly through EOI (`0xFF 0xD9`),
 *   **allowlisting ONLY** clean 14-byte `JFIF\0` (`xThumb == 0 && yThumb == 0`) inside `APP0`,
 *   stripping all other `APP0` (`JFXX`, `AVI1`, thumbnails), `APP1..APP15`, and `COM`, while
 *   failing closed on malformed markers. Of the EXIF data only the rotation stays, written anew. What
 *   follows EOI (the video of a motion photo, the second picture of an Ultra HDR photo) is left out.
 * - **PNG:** **allowlists ONLY** safe standard rendering chunks (`IHDR`, `PLTE`, `IDAT`, `IEND`,
 *   `tRNS`, `gAMA`, `cHRM`, `sRGB`, `sBIT`, `bKGD`, `pHYs`, `acTL`, `fcTL`, `fdAT`), stripping
 *   `eXIf` (but for the rotation, written anew), `tEXt`, `zTXt`, `iTXt`, `tIME`, `iCCP`, and all private ancillary chunks.
 * - **WebP (RIFF):** **allowlists ONLY** rendering chunks (`VP8 `, `VP8L`, `VP8X`, `ALPH`, `ANIM`, `ANMF`),
 *   keeps only the rotation of the EXIF data, written anew, clears the `EXIF` (`0x08`, without a rotation), `XMP` (`0x04`), and `ICCP` (`0x20`) feature bits in `VP8X` payload byte 0,
 *   and updates the RIFF container length header cleanly.
 * - **GIF (`GIF87a` / `GIF89a`):** preserves header, logical screen descriptor, global/local color tables,
 *   image blocks (`0x2C`), graphic control extensions (`0xF9`), and looping extensions (`NETSCAPE2.0` /
 *   `ANIMEXTS1.0`), while stripping comments (`0xFE`), plain text (`0x01`), and XMP/EXIF/unknown app
 *   extensions, failing closed on truncated blocks or trailing bytes after trailer `0x3B`.
 * - **TIFF / Android RAW DNG & ISO BMFF HEIC/HEIF/AVIF:** fails closed (inspecting BOTH major brand
 *   AND all compatible brands inside `ftyp` boxes) so unstripped camera metadata can never silently leak.
 */
object ExifStripper {
    private val SAFE_PNG_CHUNKS = setOf(
        "IHDR", "PLTE", "IDAT", "IEND",
        "tRNS", "gAMA", "cHRM", "sRGB", "sBIT", "bKGD", "pHYs",
        "acTL", "fcTL", "fdAT",
    )

    private val SAFE_WEBP_CHUNKS = setOf(
        "VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF",
    )

    private val SAFE_WEBP_ANMF_SUBCHUNKS = setOf(
        "VP8 ", "VP8L", "ALPH",
    )

    /** Strict positive allowlist of JPEG markers safe for image decoding (Audit R5-M12). */
    private val SAFE_JPEG_SEGMENT_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3, // SOF0..SOF3
        0xC4, // DHT
        0xC5, 0xC6, 0xC7, // SOF5..SOF7
        0xC9, 0xCA, 0xCB, // SOF9..SOF11
        0xCD, 0xCE, 0xCF, // SOF13..SOF15
        0xDB, // DQT
        0xDD, // DRI
    )

    private val UNSAFE_BMFF_BRANDS = setOf(
        "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs",
        "mif1", "msf1", "avif", "avis", "crx ",
    )

    private val IMAGE_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "tif", "tiff", "dng",
        "gif", "bmp", "svg", "jxl", "ico", "cr2", "cr3", "crw", "nef", "arw", "orf", "rw2", "raf", "x3f",
    )

    /** Whether this is a picture, by its first bytes, its type or its name. [start] should have 4 KB if the file has that much. */
    fun isImage(start: ByteArray, mimeType: String?, name: String?): Boolean =
        isJpeg(start) || isPng(start) || isWebP(start) || isGif(start) || isTiff(start) || hasHeifBrand(start) || isNamedImage(mimeType, name)

    private fun isJpeg(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        (bytes[0].toInt() and 0xff) == 0xFF &&
        (bytes[1].toInt() and 0xff) == 0xD8

    private fun isPng(bytes: ByteArray): Boolean = bytes.size >= 8 &&
        (bytes[0].toInt() and 0xff) == 0x89 &&
        bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'N'.code.toByte() &&
        bytes[3] == 'G'.code.toByte() &&
        (bytes[4].toInt() and 0xff) == 0x0D &&
        (bytes[5].toInt() and 0xff) == 0x0A &&
        (bytes[6].toInt() and 0xff) == 0x1A &&
        (bytes[7].toInt() and 0xff) == 0x0A

    private fun isWebP(bytes: ByteArray): Boolean = bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()

    private fun isGif(bytes: ByteArray): Boolean = bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()

    private fun isTiff(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xff
        val b1 = bytes[1].toInt() and 0xff
        val b2 = bytes[2].toInt() and 0xff
        val b3 = bytes[3].toInt() and 0xff
        val isLittleTiff = b0 == 0x49 && b1 == 0x49 && (b2 == 0x2A || b2 == 0x2B) && b3 == 0x00
        val isBigTiff = b0 == 0x4D && b1 == 0x4D && b2 == 0x00 && (b3 == 0x2A || b3 == 0x2B)
        return isLittleTiff || isBigTiff
    }

    private fun hasHeifBrand(bytes: ByteArray): Boolean {
        if (bytes.size < 12 ||
            bytes[4] != 'f'.code.toByte() ||
            bytes[5] != 't'.code.toByte() ||
            bytes[6] != 'y'.code.toByte() ||
            bytes[7] != 'p'.code.toByte()
        ) return false
        val boxSize = ((bytes[0].toInt() and 0xff) shl 24) or
            ((bytes[1].toInt() and 0xff) shl 16) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            (bytes[3].toInt() and 0xff)
        val scanLimit = if (boxSize in 12..bytes.size) boxSize else minOf(bytes.size, 64)
        val majorBrand = bytes.copyOfRange(8, 12).decodeToString()
        if (majorBrand in UNSAFE_BMFF_BRANDS) return true
        var off = 16
        while (off + 4 <= scanLimit) {
            val compatBrand = bytes.copyOfRange(off, off + 4).decodeToString()
            if (compatBrand in UNSAFE_BMFF_BRANDS) return true
            off += 4
        }
        return false
    }

    private fun isNamedImage(mimeType: String?, name: String?): Boolean {
        val lowerMime = mimeType?.trim()?.lowercase().orEmpty()
        val lowerExt = name?.trim()?.lowercase()?.substringAfterLast('.', "").orEmpty()
        return lowerMime.startsWith("image/") || lowerExt in IMAGE_EXTS
    }

    /**
     * Whether the photo says where it was taken. Android itself empties that in photos from its photo picker. Looks everywhere
     * in the file: a wrong yes only shows a notice.
     */
    fun hasPlace(bytes: ByteArray): Boolean {
        fun has(text: String, at: Int) = at + text.length <= bytes.size && text.indices.all { bytes[at + it].toInt() == text[it].code }
        for (at in bytes.indices) when (bytes[at].toInt().toChar()) {
            'G' -> if (has("GPSLatitude", at)) return true
            'I' -> if (has("II*\u0000", at) && hasPlaceInExif(bytes, at)) return true
            'M' -> if (has("MM\u0000*", at) && hasPlaceInExif(bytes, at)) return true
        }
        return false
    }

    private fun hasPlaceInExif(bytes: ByteArray, start: Int): Boolean {
        val little = bytes[start].toInt() == 'I'.code
        fun number(at: Long, length: Int): Long {
            if (at < 0 || at + length > bytes.size - start) return -1
            var value = 0L
            for (i in 0 until length) value = (value shl 8) or (bytes[start + at.toInt() + if (little) length - 1 - i else i].toLong() and 0xFF)
            return value
        }
        /** Where the entry with this [tag] is in the directory at [directory], or null. */
        fun entry(directory: Long, tag: Long): Long? {
            val count = number(directory, 2)
            return (0 until count.coerceIn(0, 512)).map { directory + 2 + it * 12 }.firstOrNull { number(it, 2) == tag }
        }
        val places = entry(number(4, 4), 0x8825) ?: return false
        // Three fractions. All zero is what is left when somebody took the place out.
        return listOf(2L, 4L).any { tag ->
            val value = entry(number(places + 8, 4), tag)?.let { number(it + 8, 4) } ?: return@any false
            (0 until 3).any { number(value + it * 8, 4) > 0 }
        }
    }

    fun stripImageMetadata(
        bytes: ByteArray,
        declaredMimeType: String? = null,
        declaredFileName: String? = null,
    ): ByteArray {
        if (isJpeg(bytes)) return stripJpeg(bytes)
        if (isPng(bytes)) return stripPng(bytes)
        if (isWebP(bytes)) return stripWebP(bytes)
        if (isGif(bytes)) return stripGif(bytes)
        // Audit Neon M-07 / Codex M-13: fail closed on TIFF & Android RAW DNG (classic & BigTIFF)!
        if (isTiff(bytes)) {
            throw IllegalArgumentException(
                "TIFF/DNG raw image metadata cannot be safely stripped directly. Convert to JPEG or PNG first.",
            )
        }
        // Audit Neon M-07 / Codex M-13: reject raw HEIC/HEIF/AVIF checking BOTH major brand AND compatible brands!
        if (hasHeifBrand(bytes)) {
            throw IllegalArgumentException(
                "HEIC/HEIF/AVIF image metadata cannot be safely stripped directly. Convert to JPEG or PNG first.",
            )
        }
        // Audit R5-M12: if caller declared an image MIME type or image filename extension and magic bytes
        // did not match our allowlisted JPEG/PNG/WebP containers, fail closed rather than forwarding unstripped metadata!
        val lowerMime = declaredMimeType?.trim()?.lowercase().orEmpty()
        val lowerExt = declaredFileName?.trim()?.lowercase()?.substringAfterLast('.', "").orEmpty()
        if (isNamedImage(lowerMime, declaredFileName)) {
            throw IllegalArgumentException(
                "Unsupported image format for metadata stripping. Convert to JPEG, PNG, or WebP first.",
            )
        }
        if (VideoCleaner.isVideo(bytes, lowerMime, lowerExt)) return VideoCleaner.clean(bytes)
        return bytes
    }

    private fun stripJpeg(bytes: ByteArray): ByteArray {
        // Room for the rotation, which can be a little longer than what it replaces.
        val out = ByteArray(bytes.size + ROTATION_SEGMENT.size)
        var outLen = 0
        out[outLen++] = 0xFF.toByte()
        out[outLen++] = 0xD8.toByte()
        var rotationDone = false

        var i = 2
        while (i < bytes.size) {
            if ((bytes[i].toInt() and 0xff) != 0xFF) {
                throw IllegalArgumentException("Malformed JPEG marker framing. Refusing unstripped image.")
            }
            while (i < bytes.size && (bytes[i].toInt() and 0xff) == 0xFF) i++
            if (i >= bytes.size) {
                throw IllegalArgumentException("Truncated JPEG marker. Refusing unstripped image.")
            }
            val marker = bytes[i].toInt() and 0xff
            i++

            // The picture ends here. Nothing after it is copied.
            if (marker == 0xD9) {
                out[outLen++] = 0xFF.toByte()
                out[outLen++] = 0xD9.toByte()
                return out.copyOf(outLen)
            }

            if (marker in 0xD0..0xD7 || marker == 0x01) {
                out[outLen++] = 0xFF.toByte()
                out[outLen++] = marker.toByte()
                continue
            }

            if (i + 1 >= bytes.size) {
                throw IllegalArgumentException("Truncated JPEG segment header. Refusing unstripped image.")
            }
            val segLen = ((bytes[i].toInt() and 0xff) shl 8) or (bytes[i + 1].toInt() and 0xff)
            if (segLen < 2 || i + segLen > bytes.size) {
                throw IllegalArgumentException("Corrupted JPEG segment length. Refusing unstripped image.")
            }

            if (marker == 0xDA) {
                out[outLen++] = 0xFF.toByte()
                out[outLen++] = 0xDA.toByte()
                bytes.copyInto(out, outLen, i, i + segLen)
                outLen += segLen
                i += segLen
                while (i < bytes.size) {
                    val b = bytes[i].toInt() and 0xff
                    if (b == 0xFF) {
                        if (i + 1 >= bytes.size) {
                            throw IllegalArgumentException("Truncated JPEG scan stream. Refusing unstripped image.")
                        }
                        val next = bytes[i + 1].toInt() and 0xff
                        if (next == 0x00 || next in 0xD0..0xD7) {
                            out[outLen++] = 0xFF.toByte()
                            out[outLen++] = next.toByte()
                            i += 2
                        } else if (next == 0xFF) {
                            i++
                        } else {
                            break
                        }
                    } else {
                        out[outLen++] = bytes[i]
                        i++
                    }
                }
                continue
            }

            // Audit Neon M-07 / Codex R5-M12: POSITIVE ALLOWLIST ONLY for JPEG segments!
            // Keep ONLY standard decoding markers (SOF*, DHT, DQT, DRI) and clean 14-byte JFIF\0 (0x0 thumb) APP0;
            // strip ALL other markers (APP0 non-JFIF/thumb, APP1..APP15, COM, DHP, EXP, JPGn, DAC, unknown)!
            val isCleanJfifApp0 = if (marker == 0xE0) {
                val payloadStart = i + 2
                val payloadLen = segLen - 2
                payloadLen == 14 &&
                    bytes[payloadStart] == 'J'.code.toByte() &&
                    bytes[payloadStart + 1] == 'F'.code.toByte() &&
                    bytes[payloadStart + 2] == 'I'.code.toByte() &&
                    bytes[payloadStart + 3] == 'F'.code.toByte() &&
                    bytes[payloadStart + 4].toInt() == 0 &&
                    (bytes[payloadStart + 12].toInt() and 0xff) == 0 &&
                    (bytes[payloadStart + 13].toInt() and 0xff) == 0
            } else {
                false
            }
            val keepSegment = isCleanJfifApp0 || (marker in SAFE_JPEG_SEGMENT_MARKERS)
            if (keepSegment) {
                out[outLen++] = 0xFF.toByte()
                out[outLen++] = marker.toByte()
                bytes.copyInto(out, outLen, i, i + segLen)
                outLen += segLen
            } else if (marker == 0xE1 && !rotationDone) {
                val rotation = exifRotation(bytes, i + 2, i + segLen)
                if (rotation in 2..8) {
                    ROTATION_SEGMENT.copyInto(out, outLen)
                    out[outLen + ROTATION_AT] = rotation.toByte()
                    outLen += ROTATION_SEGMENT.size
                    rotationDone = true
                }
            }
            i += segLen
        }
        throw IllegalArgumentException("JPEG missing EOI marker. Refusing unstripped image.")
    }

    /** EXIF with a single entry, the rotation (0x0112). Cameras save photos as the sensor saw them, and this says how to turn them. */
    private val ROTATION_SEGMENT = intArrayOf(
        0xFF, 0xE1, 0x00, 0x22, 'E'.code, 'x'.code, 'i'.code, 'f'.code, 0, 0,
        'M'.code, 'M'.code, 0, 0x2A, 0, 0, 0, 8,
        0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 0, 0, 0,
        0, 0, 0, 0,
    ).map { it.toByte() }.toByteArray()
    private const val ROTATION_AT = 29

    /** The same for PNG and WebP, which have it without the first ten bytes. Null if [rotation] turns nothing. */
    private fun rotationOnly(rotation: Int): ByteArray? =
        if (rotation !in 2..8) null else ROTATION_SEGMENT.copyOfRange(10, ROTATION_SEGMENT.size).also { it[ROTATION_AT - 10] = rotation.toByte() }

    private fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xff)
            repeat(8) { crc = (crc ushr 1) xor (if (crc and 1 == 1) 0xEDB88320.toInt() else 0) }
        }
        return crc.inv()
    }

    private fun bigEndian(number: Int) = ByteArray(4) { (number ushr (24 - 8 * it)).toByte() }

    /** How a JPEG is to be turned, 1 to 8, or 0 if it doesn't say. The start of the file is enough. */
    fun jpegRotation(bytes: ByteArray): Int {
        var i = 2
        while (i + 4 <= bytes.size && bytes[i] == 0xFF.toByte()) {
            val marker = bytes[i + 1].toInt() and 0xff
            if (marker == 0xDA) return 0
            val length = ((bytes[i + 2].toInt() and 0xff) shl 8) or (bytes[i + 3].toInt() and 0xff)
            if (length < 2) return 0
            val end = i + 2 + length
            if (marker == 0xE1 && end <= bytes.size) exifRotation(bytes, i + 4, end).let { if (it != 0) return it }
            i = end
        }
        return 0
    }

    /** 1 to 8, or 0 if [bytes] from [start] to [end] is no EXIF with a rotation. JPEG always has a word before it, others sometimes. */
    private fun exifRotation(bytes: ByteArray, start: Int, end: Int, word: Boolean = true): Int {
        val hasWord = end - start >= 6 && bytes.copyOfRange(start, start + 6).decodeToString() == "Exif\u0000\u0000"
        val tiff = if (hasWord) start + 6 else start
        if (word && !hasWord || end - tiff < 8) return 0
        val big = when (bytes[tiff].toInt() to bytes[tiff + 1].toInt()) {
            'M'.code to 'M'.code -> true
            'I'.code to 'I'.code -> false
            else -> return 0
        }
        fun number(at: Int, length: Int): Long {
            if (at < tiff || at + length > end) return -1
            var value = 0L
            for (n in 0 until length) value = (value shl 8) or (bytes[if (big) at + n else at + length - 1 - n].toLong() and 0xff)
            return value
        }
        val first = number(tiff + 4, 4)
        if (first !in 8..(end - tiff).toLong()) return 0
        val table = tiff + first.toInt()
        for (n in 0 until number(table, 2).coerceIn(0, 200).toInt()) {
            val entry = table + 2 + n * 12
            if (number(entry, 2) == 0x0112L) return number(entry + 8, 2).takeIf { number(entry + 2, 2) == 3L && it in 1..8 }?.toInt() ?: 0
        }
        return 0
    }

    private fun stripPng(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size + ROTATION_SEGMENT.size)
        bytes.copyInto(out, 0, 0, 8)
        var outLen = 8
        var rotationDone = false
        var i = 8
        var chunkIndex = 0
        var sawIend = false
        while (i < bytes.size) {
            if (i + 12 > bytes.size) {
                throw IllegalArgumentException("Truncated PNG chunk. Refusing unstripped image.")
            }
            val len = ((bytes[i].toInt() and 0xff) shl 24) or
                ((bytes[i + 1].toInt() and 0xff) shl 16) or
                ((bytes[i + 2].toInt() and 0xff) shl 8) or
                (bytes[i + 3].toInt() and 0xff)
            if (len < 0 || i + 12L + len.toLong() > bytes.size.toLong()) {
                throw IllegalArgumentException("Corrupted PNG chunk length. Refusing unstripped image.")
            }
            val type = bytes.copyOfRange(i + 4, i + 8).decodeToString()
            // Audit R7-L03: enforce PNG structural ordering (IHDR first with 13B) & exact fixed ancillary sizes!
            if (chunkIndex == 0 && (type != "IHDR" || len != 13)) {
                throw IllegalArgumentException("Malformed PNG header (IHDR must be first chunk with 13 bytes).")
            }
            if (chunkIndex > 0 && type == "IHDR") {
                throw IllegalArgumentException("Duplicate PNG IHDR chunk. Refusing malformed image.")
            }
            val fixedExpectedLen = when (type) {
                "gAMA" -> 4
                "sRGB" -> 1
                "cHRM" -> 32
                "pHYs" -> 9
                "acTL" -> 8
                "fcTL" -> 26
                "IEND" -> 0
                else -> null
            }
            if (fixedExpectedLen != null && len != fixedExpectedLen) {
                throw IllegalArgumentException("Malformed PNG $type chunk length ($len != $fixedExpectedLen).")
            }
            val totalChunk = 12 + len
            // Audit Neon M-07 / Codex M-13: strict chunk allowlist (strips eXIf, tEXt, zTXt, iTXt, tIME, iCCP, private chunks!)
            if (type in SAFE_PNG_CHUNKS) {
                bytes.copyInto(out, outLen, i, i + totalChunk)
                outLen += totalChunk
            } else if (type == "eXIf" && !rotationDone) {
                rotationOnly(exifRotation(bytes, i + 8, i + 8 + len, word = false))?.let { rotation ->
                    val named = "eXIf".encodeToByteArray() + rotation
                    val chunk = bigEndian(rotation.size) + named + bigEndian(crc32(named))
                    chunk.copyInto(out, outLen)
                    outLen += chunk.size
                    rotationDone = true
                }
            }
            i += totalChunk
            chunkIndex++
            if (type == "IEND") {
                // The picture ends here. Nothing after it is copied.
                sawIend = true
                break
            }
        }
        if (!sawIend) {
            throw IllegalArgumentException("PNG missing IEND chunk. Refusing unstripped image.")
        }
        return out.copyOf(outLen)
    }

    private fun stripWebP(bytes: ByteArray): ByteArray {
        val declaredRiffSize = (bytes[4].toInt() and 0xff) or
            ((bytes[5].toInt() and 0xff) shl 8) or
            ((bytes[6].toInt() and 0xff) shl 16) or
            ((bytes[7].toInt() and 0xff) shl 24)
        // Audit R7-L03: reject truncated or trailing bytes outside declared RIFF container length!
        if (declaredRiffSize < 4 || declaredRiffSize.toLong() + 8L != bytes.size.toLong()) {
            throw IllegalArgumentException("Malformed WebP RIFF container length. Refusing unstripped image.")
        }
        val out = ByteArray(bytes.size + ROTATION_SEGMENT.size)
        bytes.copyInto(out, 0, 0, 12)
        var outLen = 12
        // Where VP8X says what is in the file. Without it there is no EXIF.
        var features = -1
        var i = 12
        while (i < bytes.size) {
            if (i + 8 > bytes.size) {
                throw IllegalArgumentException("Truncated WebP RIFF chunk. Refusing unstripped image.")
            }
            val fourCc = bytes.copyOfRange(i, i + 4).decodeToString()
            val len = (bytes[i + 4].toInt() and 0xff) or
                ((bytes[i + 5].toInt() and 0xff) shl 8) or
                ((bytes[i + 6].toInt() and 0xff) shl 16) or
                ((bytes[i + 7].toInt() and 0xff) shl 24)
            val paddedLen = len.toLong() + (len and 1).toLong()
            if (len < 0 || i + 8L + paddedLen > bytes.size.toLong()) {
                throw IllegalArgumentException("Corrupted WebP RIFF chunk length. Refusing unstripped image.")
            }
            val totalChunk = 8 + paddedLen.toInt()
            // Audit Neon M-07 / Codex R5-M12: allowlist rendering chunks, clear VP8X EXIF/XMP/ICCP flags,
            // AND recursively validate nested sub-chunks inside ANMF animation frames!
            if (fourCc in SAFE_WEBP_CHUNKS) {
                if (fourCc == "ANMF") {
                    if (len < 16) {
                        throw IllegalArgumentException("Malformed WebP ANMF frame. Refusing unstripped image.")
                    }
                    // Validate & filter nested sub-chunks after the 16-byte ANMF frame header
                    val anmfPayloadStart = i + 8
                    val anmfPayloadEnd = anmfPayloadStart + len
                    val subOut = ByteArray(len)
                    bytes.copyInto(subOut, 0, anmfPayloadStart, anmfPayloadStart + 16)
                    var subLen = 16
                    var subOff = anmfPayloadStart + 16
                    while (subOff < anmfPayloadEnd) {
                        if (subOff + 8 > anmfPayloadEnd) {
                            throw IllegalArgumentException("Truncated WebP ANMF sub-chunk. Refusing unstripped image.")
                        }
                        val subCc = bytes.copyOfRange(subOff, subOff + 4).decodeToString()
                        val sLen = (bytes[subOff + 4].toInt() and 0xff) or
                            ((bytes[subOff + 5].toInt() and 0xff) shl 8) or
                            ((bytes[subOff + 6].toInt() and 0xff) shl 16) or
                            ((bytes[subOff + 7].toInt() and 0xff) shl 24)
                        val sPadded = sLen.toLong() + (sLen and 1).toLong()
                        if (sLen < 0 || subOff + 8L + sPadded > anmfPayloadEnd.toLong()) {
                            throw IllegalArgumentException("Corrupted WebP ANMF sub-chunk length. Refusing unstripped image.")
                        }
                        val sTotal = 8 + sPadded.toInt()
                        if (subCc in SAFE_WEBP_ANMF_SUBCHUNKS) {
                            bytes.copyInto(subOut, subLen, subOff, subOff + sTotal)
                            subLen += sTotal
                        }
                        subOff += sTotal
                    }
                    "ANMF".encodeToByteArray().copyInto(out, outLen)
                    out[outLen + 4] = (subLen and 0xff).toByte()
                    out[outLen + 5] = ((subLen ushr 8) and 0xff).toByte()
                    out[outLen + 6] = ((subLen ushr 16) and 0xff).toByte()
                    out[outLen + 7] = ((subLen ushr 24) and 0xff).toByte()
                    subOut.copyInto(out, outLen + 8, 0, subLen)
                    outLen += 8 + subLen
                    if ((subLen and 1) == 1) {
                        out[outLen++] = 0
                    }
                } else {
                    val chunkStart = outLen
                    bytes.copyInto(out, outLen, i, i + totalChunk)
                    if (fourCc == "VP8X") {
                        if (len != 10) {
                            throw IllegalArgumentException("Malformed WebP VP8X chunk. Refusing unstripped image.")
                        }
                        // Clear ICCP (bit 5 = 0x20), EXIF (bit 3 = 0x08), XMP (bit 2 = 0x04)
                        out[chunkStart + 8] = (out[chunkStart + 8].toInt() and 0x2C.inv()).toByte()
                        features = chunkStart + 8
                    } else if (fourCc == "ANIM" && len != 6) {
                        throw IllegalArgumentException("Malformed WebP ANIM chunk. Refusing unstripped image.")
                    }
                    outLen += totalChunk
                }
            } else if (fourCc == "EXIF" && features > 0 && out[features].toInt() and 0x08 == 0) {
                rotationOnly(exifRotation(bytes, i + 8, i + 8 + len, word = false))?.let { rotation ->
                    out[features] = (out[features].toInt() or 0x08).toByte()
                    val chunk = "EXIF".encodeToByteArray() + bigEndian(rotation.size).reversedArray() + rotation
                    chunk.copyInto(out, outLen)
                    outLen += chunk.size
                }
            }
            i += totalChunk
        }
        val riffSize = outLen - 8
        out[4] = (riffSize and 0xff).toByte()
        out[5] = ((riffSize ushr 8) and 0xff).toByte()
        out[6] = ((riffSize ushr 16) and 0xff).toByte()
        out[7] = ((riffSize ushr 24) and 0xff).toByte()
        return out.copyOf(outLen)
    }

    private fun stripGif(bytes: ByteArray): ByteArray {
        if (bytes.size < 14) {
            throw IllegalArgumentException("Truncated GIF header. Refusing unstripped image.")
        }
        val out = ByteArray(bytes.size)
        var outLen = 0
        var i = 0

        // Header (6 bytes) + Logical Screen Descriptor (7 bytes)
        bytes.copyInto(out, outLen, 0, 13)
        val lsdPacked = bytes[10].toInt() and 0xFF
        outLen += 13
        i = 13

        // Optional Global Color Table
        if ((lsdPacked and 0x80) != 0) {
            val gctBytes = 3 * (1 shl ((lsdPacked and 0x07) + 1))
            if (i + gctBytes > bytes.size) {
                throw IllegalArgumentException("Truncated GIF global color table. Refusing unstripped image.")
            }
            bytes.copyInto(out, outLen, i, i + gctBytes)
            outLen += gctBytes
            i += gctBytes
        }

        fun copySubBlocks(startIdx: Int, copy: Boolean): Int {
            var pos = startIdx
            while (true) {
                if (pos >= bytes.size) {
                    throw IllegalArgumentException("Truncated GIF data sub-block. Refusing unstripped image.")
                }
                val blockSize = bytes[pos].toInt() and 0xFF
                if (pos + 1 + blockSize > bytes.size) {
                    throw IllegalArgumentException("Corrupted GIF sub-block length. Refusing unstripped image.")
                }
                if (copy) {
                    bytes.copyInto(out, outLen, pos, pos + 1 + blockSize)
                    outLen += 1 + blockSize
                }
                pos += 1 + blockSize
                if (blockSize == 0) {
                    return pos
                }
            }
        }

        var sawImage = false
        while (i < bytes.size) {
            when (bytes[i].toInt() and 0xFF) {
                0x3B -> {
                    // Older GIF encoders occasionally append harmless zero-byte padding after the trailer.
                    for (trail in (i + 1) until bytes.size) {
                        if (bytes[trail].toInt() != 0) {
                            throw IllegalArgumentException("Trailing bytes after GIF trailer. Refusing unstripped metadata.")
                        }
                    }
                    if (!sawImage) {
                        throw IllegalArgumentException("GIF contains no image frames. Refusing invalid image.")
                    }
                    out[outLen++] = 0x3B.toByte()
                    return out.copyOf(outLen)
                }
                0x2C -> {
                    if (i + 10 > bytes.size) {
                        throw IllegalArgumentException("Truncated GIF image descriptor. Refusing unstripped image.")
                    }
                    sawImage = true
                    val imgPacked = bytes[i + 9].toInt() and 0xFF
                    bytes.copyInto(out, outLen, i, i + 10)
                    outLen += 10
                    i += 10
                    if ((imgPacked and 0x80) != 0) {
                        val lctBytes = 3 * (1 shl ((imgPacked and 0x07) + 1))
                        if (i + lctBytes > bytes.size) {
                            throw IllegalArgumentException("Truncated GIF local color table. Refusing unstripped image.")
                        }
                        bytes.copyInto(out, outLen, i, i + lctBytes)
                        outLen += lctBytes
                        i += lctBytes
                    }
                    if (i >= bytes.size) {
                        throw IllegalArgumentException("Truncated GIF LZW code size. Refusing unstripped image.")
                    }
                    out[outLen++] = bytes[i++]
                    i = copySubBlocks(i, copy = true)
                }
                0x21 -> {
                    if (i + 2 > bytes.size) {
                        throw IllegalArgumentException("Truncated GIF extension block. Refusing unstripped image.")
                    }
                    val label = bytes[i + 1].toInt() and 0xFF
                    when (label) {
                        0xF9 -> {
                            // Graphic Control Extension: fixed 4-byte block + 0x00 terminator
                            if (i + 8 > bytes.size ||
                                (bytes[i + 2].toInt() and 0xFF) != 4 ||
                                (bytes[i + 7].toInt() and 0xFF) != 0
                            ) {
                                throw IllegalArgumentException("Malformed GIF graphic control extension. Refusing unstripped image.")
                            }
                            bytes.copyInto(out, outLen, i, i + 8)
                            outLen += 8
                            i += 8
                        }
                        0xFF -> {
                            // Application Extension: allowlist ONLY looping extensions (NETSCAPE2.0 / ANIMEXTS1.0)
                            if (i + 3 > bytes.size) {
                                throw IllegalArgumentException("Truncated GIF application extension. Refusing unstripped image.")
                            }
                            val headerLen = bytes[i + 2].toInt() and 0xFF
                            val idStart = i + 3
                            if (idStart + headerLen > bytes.size) {
                                throw IllegalArgumentException("Corrupted GIF application extension header. Refusing unstripped image.")
                            }
                            val appId = if (headerLen == 11) {
                                bytes.copyOfRange(idStart, idStart + 11).decodeToString()
                            } else {
                                ""
                            }
                            val keepApp = appId == "NETSCAPE2.0" || appId == "ANIMEXTS1.0"
                            val start = idStart + headerLen
                            val end = copySubBlocks(start, copy = false)
                            // Only how often it plays. Anything can stand in further blocks.
                            if (keepApp && bytes[start].toInt() == 3 && bytes[start + 1].toInt() == 1) {
                                bytes.copyInto(out, outLen, i, start + 4)
                                outLen += start + 4 - i
                                out[outLen++] = 0
                            }
                            i = end
                        }
                        else -> {
                            // Strip Comment (0xFE), Plain Text (0x01), and all other unknown extensions
                            i = copySubBlocks(i + 2, copy = false)
                        }
                    }
                }
                else -> {
                    throw IllegalArgumentException("Malformed GIF block framing. Refusing unstripped image.")
                }
            }
        }
        throw IllegalArgumentException("GIF missing trailer byte. Refusing unstripped image.")
    }
}
