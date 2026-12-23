package chat.haydn.shared

/**
 * Pure Kotlin Multiplatform RFC 7693 BLAKE2b and RFC 9106 Argon2id (v1.3) key derivation.
 *
 * Verified against the official RFC 9106 Section 5.3 Argon2id test vector, and against OpenSSL with longer segments.
 * Zeroes all intermediate working memory blocks in `finally` before returning.
 */
object Argon2id {
    const val TYPE_ARGON2ID: Int = 2
    const val VERSION_13: Int = 0x13

    /** Recommended mobile parameters: 32 MiB RAM, 3 iterations, 1 lane. */
    const val DEFAULT_MEMORY_KIB: Int = 32_768
    const val DEFAULT_ITERATIONS: Int = 3
    const val DEFAULT_PARALLELISM: Int = 1

    /** Strict DoS bounds enforced when importing untrusted `.haydn-backup` files. */
    const val MIN_IMPORT_MEMORY_KIB: Int = 4_096
    const val MAX_IMPORT_MEMORY_KIB: Int = 131_072 // 128 MiB cap
    const val MIN_IMPORT_ITERATIONS: Int = 1
    const val MAX_IMPORT_ITERATIONS: Int = 10
    const val MIN_IMPORT_PARALLELISM: Int = 1
    const val MAX_IMPORT_PARALLELISM: Int = 4

    fun deriveKey(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int = DEFAULT_MEMORY_KIB,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM,
        outputLength: Int = 32,
        secret: ByteArray = ByteArray(0),
        associatedData: ByteArray = ByteArray(0),
        /** As in backup files from before December 2026: the first segment took its addresses two places too early. */
        addressesOfOldFiles: Boolean = false,
    ): ByteArray {
        require(parallelism in 1..255) { "Invalid Argon2id parallelism: $parallelism" }
        require(iterations >= 1) { "Invalid Argon2id iterations: $iterations" }
        require(memoryKiB >= 8 * parallelism) { "Invalid Argon2id memoryKiB: $memoryKiB" }
        require(salt.size >= 8) { "Argon2id salt must be at least 8 bytes" }
        require(outputLength in 4..1024) { "Invalid Argon2id outputLength: $outputLength" }

        val laneCount = parallelism
        val syncPoints = 4
        val memoryBlocks = ((memoryKiB / (syncPoints * laneCount)) * syncPoints * laneCount)
            .coerceAtLeast(2 * syncPoints * laneCount)
        val laneLength = memoryBlocks / laneCount
        val segmentLength = laneLength / syncPoints

        // H0 = BLAKE2b-512(p || T || m || t || v || y || len(P) || P || len(S) || S || len(K) || K || len(X) || X)
        val h0Input = ByteArray(
            4 * 6 +
                4 + password.size +
                4 + salt.size +
                4 + secret.size +
                4 + associatedData.size,
        )
        val h0: ByteArray
        try {
            var pos = 0
            pos = writeLe32(h0Input, pos, laneCount)
            pos = writeLe32(h0Input, pos, outputLength)
            pos = writeLe32(h0Input, pos, memoryKiB)
            pos = writeLe32(h0Input, pos, iterations)
            pos = writeLe32(h0Input, pos, VERSION_13)
            pos = writeLe32(h0Input, pos, TYPE_ARGON2ID)
            pos = writeLe32(h0Input, pos, password.size)
            password.copyInto(h0Input, pos); pos += password.size
            pos = writeLe32(h0Input, pos, salt.size)
            salt.copyInto(h0Input, pos); pos += salt.size
            pos = writeLe32(h0Input, pos, secret.size)
            secret.copyInto(h0Input, pos); pos += secret.size
            pos = writeLe32(h0Input, pos, associatedData.size)
            associatedData.copyInto(h0Input, pos)
            h0 = blake2b(h0Input, 64)
        } finally {
            h0Input.fill(0)
        }

        // Flat array: memoryBlocks * 128 Longs (each block = 1024 bytes = 128 x 64-bit LE words)
        val memory = LongArray(memoryBlocks * 128)
        val tmpR = LongArray(128)
        val tmpZ = LongArray(128)
        val addrInput = LongArray(128)
        val addrBlock = LongArray(128)
        val zeroBlock = LongArray(128)
        val finalBlockBytes = ByteArray(1024)
        val seedBuf = ByteArray(72)
        try {
            h0.copyInto(seedBuf, 0)
            for (lane in 0 until laneCount) {
                writeLe32(seedBuf, 64, 0)
                writeLe32(seedBuf, 68, lane)
                val b0 = blake2bLong(seedBuf, 1024)
                bytesToBlock(b0, memory, (lane * laneLength) * 128)
                b0.fill(0)

                writeLe32(seedBuf, 64, 1)
                writeLe32(seedBuf, 68, lane)
                val b1 = blake2bLong(seedBuf, 1024)
                bytesToBlock(b1, memory, (lane * laneLength + 1) * 128)
                b1.fill(0)
            }

            for (pass in 0 until iterations) {
                for (slice in 0 until syncPoints) {
                    val dataIndependent = (pass == 0 && slice < 2)
                    for (lane in 0 until laneCount) {
                        var addrCounter = 0L
                        if (dataIndependent) {
                            addrInput.fill(0L)
                            addrInput[0] = pass.toLong()
                            addrInput[1] = lane.toLong()
                            addrInput[2] = slice.toLong()
                            addrInput[3] = memoryBlocks.toLong()
                            addrInput[4] = iterations.toLong()
                            addrInput[5] = TYPE_ARGON2ID.toLong()
                        }

                        val startIndex = if (pass == 0 && slice == 0) 2 else 0
                        for (index in startIndex until segmentLength) {
                            val currOffset = slice * segmentLength + index
                            val prevOffset = if (currOffset == 0) laneLength - 1 else currOffset - 1
                            val currBlockPos = (lane * laneLength + currOffset) * 128
                            val prevBlockPos = (lane * laneLength + prevOffset) * 128

                            val pseudoRand: Long = if (dataIndependent) {
                                val place = if (addressesOfOldFiles) index - startIndex else index
                                if (addrCounter == 0L || place % 128 == 0) {
                                    addrCounter++
                                    addrInput[6] = addrCounter
                                    compress(zeroBlock, 0, addrInput, 0, addrBlock, 0, tmpR, tmpZ, xorDst = false)
                                    compress(zeroBlock, 0, addrBlock, 0, addrBlock, 0, tmpR, tmpZ, xorDst = false)
                                }
                                addrBlock[place % 128]
                            } else {
                                memory[prevBlockPos]
                            }

                            val j1 = pseudoRand and 0xFFFF_FFFFL
                            val j2 = (pseudoRand ushr 32) and 0xFFFF_FFFFL
                            val refLane = if (pass == 0 && slice == 0) lane else (j2 % laneCount.toLong()).toInt()
                            val refAreaSize = referenceAreaSize(
                                pass = pass,
                                slice = slice,
                                index = index,
                                segmentLength = segmentLength,
                                laneLength = laneLength,
                                sameLane = (refLane == lane),
                            )
                            val relPos = mapReferenceIndex(j1, refAreaSize)
                            val startPos = if (pass != 0 && slice != syncPoints - 1) {
                                (slice + 1) * segmentLength
                            } else {
                                0
                            }
                            val absPos = ((startPos.toLong() + relPos) % laneLength.toLong()).toInt()
                            val refBlockPos = (refLane * laneLength + absPos) * 128

                            compress(
                                memory, prevBlockPos,
                                memory, refBlockPos,
                                memory, currBlockPos,
                                tmpR, tmpZ,
                                xorDst = (pass != 0),
                            )
                        }
                    }
                }
            }

            // Final block C = XOR of last block of each lane
            val finalWords = LongArray(128)
            try {
                for (lane in 0 until laneCount) {
                    val lastPos = (lane * laneLength + laneLength - 1) * 128
                    for (i in 0 until 128) {
                        finalWords[i] = finalWords[i] xor memory[lastPos + i]
                    }
                }
                blockToBytes(finalWords, finalBlockBytes)
                return blake2bLong(finalBlockBytes, outputLength)
            } finally {
                finalWords.fill(0L)
            }
        } finally {
            h0.fill(0)
            seedBuf.fill(0)
            memory.fill(0L)
            tmpR.fill(0L)
            tmpZ.fill(0L)
            addrInput.fill(0L)
            addrBlock.fill(0L)
            finalBlockBytes.fill(0)
        }
    }

    private fun referenceAreaSize(
        pass: Int,
        slice: Int,
        index: Int,
        segmentLength: Int,
        laneLength: Int,
        sameLane: Boolean,
    ): Long = if (pass == 0) {
        if (slice == 0) {
            (index - 1).toLong()
        } else if (sameLane) {
            (slice * segmentLength + index - 1).toLong()
        } else {
            (slice * segmentLength - if (index == 0) 1 else 0).toLong()
        }
    } else {
        if (sameLane) {
            (laneLength - segmentLength + index - 1).toLong()
        } else {
            (laneLength - segmentLength - if (index == 0) 1 else 0).toLong()
        }
    }

    private fun mapReferenceIndex(j1: Long, refAreaSize: Long): Long {
        var x = (j1 * j1) ushr 32
        x = (refAreaSize * x) ushr 32
        return refAreaSize - 1L - x
    }

    private fun compress(
        xArr: LongArray,
        xOff: Int,
        yArr: LongArray,
        yOff: Int,
        dstArr: LongArray,
        dstOff: Int,
        r: LongArray,
        z: LongArray,
        xorDst: Boolean,
    ) {
        for (i in 0 until 128) {
            val v = xArr[xOff + i] xor yArr[yOff + i]
            r[i] = v
            z[i] = v
        }
        // Apply permutation P row-wise (8 rows of 16 Longs)
        for (row in 0 until 8) {
            val base = row * 16
            blake2bRound(
                z,
                base + 0, base + 1, base + 2, base + 3,
                base + 4, base + 5, base + 6, base + 7,
                base + 8, base + 9, base + 10, base + 11,
                base + 12, base + 13, base + 14, base + 15,
            )
        }
        // Apply permutation P column-wise (8 columns of 2-word pairs)
        for (col in 0 until 8) {
            val c = col * 2
            blake2bRound(
                z,
                c + 0, c + 1, c + 16, c + 17,
                c + 32, c + 33, c + 48, c + 49,
                c + 64, c + 65, c + 80, c + 81,
                c + 96, c + 97, c + 112, c + 113,
            )
        }
        if (xorDst) {
            for (i in 0 until 128) {
                dstArr[dstOff + i] = dstArr[dstOff + i] xor r[i] xor z[i]
            }
        } else {
            for (i in 0 until 128) {
                dstArr[dstOff + i] = r[i] xor z[i]
            }
        }
    }

    private fun blake2bRound(
        v: LongArray,
        v0: Int, v1: Int, v2: Int, v3: Int,
        v4: Int, v5: Int, v6: Int, v7: Int,
        v8: Int, v9: Int, v10: Int, v11: Int,
        v12: Int, v13: Int, v14: Int, v15: Int,
    ) {
        gb(v, v0, v4, v8, v12)
        gb(v, v1, v5, v9, v13)
        gb(v, v2, v6, v10, v14)
        gb(v, v3, v7, v11, v15)
        gb(v, v0, v5, v10, v15)
        gb(v, v1, v6, v11, v12)
        gb(v, v2, v7, v8, v13)
        gb(v, v3, v4, v9, v14)
    }

    private fun gb(v: LongArray, a: Int, b: Int, c: Int, d: Int) {
        var va = v[a]
        var vb = v[b]
        var vc = v[c]
        var vd = v[d]

        va = va + vb + 2L * (va and 0xFFFF_FFFFL) * (vb and 0xFFFF_FFFFL)
        vd = (vd xor va).rotateRight(32)
        vc = vc + vd + 2L * (vc and 0xFFFF_FFFFL) * (vd and 0xFFFF_FFFFL)
        vb = (vb xor vc).rotateRight(24)

        va = va + vb + 2L * (va and 0xFFFF_FFFFL) * (vb and 0xFFFF_FFFFL)
        vd = (vd xor va).rotateRight(16)
        vc = vc + vd + 2L * (vc and 0xFFFF_FFFFL) * (vd and 0xFFFF_FFFFL)
        vb = (vb xor vc).rotateRight(63)

        v[a] = va
        v[b] = vb
        v[c] = vc
        v[d] = vd
    }

    /** Argon2 variable-length hash H'(X, T) per RFC 9106 §3.3. */
    private fun blake2bLong(input: ByteArray, outLen: Int): ByteArray {
        val prefixed = ByteArray(4 + input.size)
        writeLe32(prefixed, 0, outLen)
        input.copyInto(prefixed, 4)
        try {
            if (outLen <= 64) {
                return blake2b(prefixed, outLen)
            }
            val out = ByteArray(outLen)
            var v = blake2b(prefixed, 64)
            v.copyInto(out, 0, 0, 32)
            var pos = 32
            while (outLen - pos > 64) {
                val next = blake2b(v, 64)
                v.fill(0)
                v = next
                v.copyInto(out, pos, 0, 32)
                pos += 32
            }
            val last = blake2b(v, outLen - pos)
            v.fill(0)
            last.copyInto(out, pos)
            last.fill(0)
            return out
        } finally {
            prefixed.fill(0)
        }
    }

    // --- Pure RFC 7693 BLAKE2b (unkeyed, 1..64 byte digest) ---

    private val BLAKE2B_IV = longArrayOf(
        0x6a09e667f3bcc908L, -0x4498517a7b3558c5L, 0x3c6ef372fe94f82bL, -0x5ab00ac5a0e2c90fL,
        0x510e527fade682d1L, -0x64fa9773d4c193e1L, 0x1f83d9abfb41bd6bL, 0x5be0cd19137e2179L,
    )

    private val SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
    )

    internal fun blake2b(data: ByteArray, outLen: Int): ByteArray {
        require(outLen in 1..64)
        val h = BLAKE2B_IV.copyOf()
        h[0] = h[0] xor (0x01010000L or outLen.toLong())
        val m = LongArray(16)
        val v = LongArray(16)
        val block = ByteArray(128)
        var offset = 0
        var t = 0L
        while (data.size - offset > 128) {
            t += 128L
            blake2bCompress(h, data, offset, t, false, m, v)
            offset += 128
        }
        val rem = data.size - offset
        t += rem.toLong()
        block.fill(0)
        if (rem > 0) data.copyInto(block, 0, offset, data.size)
        blake2bCompress(h, block, 0, t, true, m, v)

        val out = ByteArray(outLen)
        for (i in 0 until outLen) {
            out[i] = ((h[i / 8] ushr ((i % 8) * 8)) and 0xFFL).toByte()
        }
        h.fill(0L)
        m.fill(0L)
        v.fill(0L)
        block.fill(0)
        return out
    }

    private fun blake2bCompress(
        h: LongArray,
        buf: ByteArray,
        off: Int,
        t: Long,
        last: Boolean,
        m: LongArray,
        v: LongArray,
    ) {
        for (i in 0 until 16) {
            m[i] = readLe64(buf, off + i * 8)
        }
        for (i in 0 until 8) {
            v[i] = h[i]
            v[i + 8] = BLAKE2B_IV[i]
        }
        v[12] = v[12] xor t
        if (last) v[14] = v[14].inv()
        for (r in 0 until 12) {
            val s = SIGMA[r]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] = v[a] + v[b] + x
        v[d] = (v[d] xor v[a]).rotateRight(32)
        v[c] = v[c] + v[d]
        v[b] = (v[b] xor v[c]).rotateRight(24)
        v[a] = v[a] + v[b] + y
        v[d] = (v[d] xor v[a]).rotateRight(16)
        v[c] = v[c] + v[d]
        v[b] = (v[b] xor v[c]).rotateRight(63)
    }

    private fun writeLe32(dst: ByteArray, off: Int, v: Int): Int {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
        return off + 4
    }

    private fun readLe64(src: ByteArray, off: Int): Long =
        (src[off].toLong() and 0xFFL) or
            ((src[off + 1].toLong() and 0xFFL) shl 8) or
            ((src[off + 2].toLong() and 0xFFL) shl 16) or
            ((src[off + 3].toLong() and 0xFFL) shl 24) or
            ((src[off + 4].toLong() and 0xFFL) shl 32) or
            ((src[off + 5].toLong() and 0xFFL) shl 40) or
            ((src[off + 6].toLong() and 0xFFL) shl 48) or
            ((src[off + 7].toLong() and 0xFFL) shl 56)

    private fun bytesToBlock(src: ByteArray, dst: LongArray, dstOff: Int) {
        for (i in 0 until 128) {
            dst[dstOff + i] = readLe64(src, i * 8)
        }
    }

    private fun blockToBytes(src: LongArray, dst: ByteArray) {
        for (i in 0 until 128) {
            val w = src[i]
            val off = i * 8
            dst[off] = (w and 0xFFL).toByte()
            dst[off + 1] = ((w ushr 8) and 0xFFL).toByte()
            dst[off + 2] = ((w ushr 16) and 0xFFL).toByte()
            dst[off + 3] = ((w ushr 24) and 0xFFL).toByte()
            dst[off + 4] = ((w ushr 32) and 0xFFL).toByte()
            dst[off + 5] = ((w ushr 40) and 0xFFL).toByte()
            dst[off + 6] = ((w ushr 48) and 0xFFL).toByte()
            dst[off + 7] = ((w ushr 56) and 0xFFL).toByte()
        }
    }
}
