package chat.haydn.ui.model

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/**
 * A crisp, deterministic QR-style code for design renders.
 *
 * It has the real structure of a version-2 (25×25) QR symbol: three 7×7 finder patterns with
 * separators, the 5×5 alignment pattern, both timing bars, the dark module and real format
 * information (error correction M, mask 0). The data area is filled from a seed derived from
 * [data], so the same input always draws the same code. It is a stand-in for the core's real
 * encoder and does not scan to [data].
 *
 * Modules are snapped to whole pixels and drawn as merged horizontal runs, so edges stay sharp
 * at any density.
 *
 * @param quietZoneModules light margin around the symbol, in modules (the QR standard asks for 4).
 */
@Composable
fun DeterministicQrCode(
    data: String,
    foreground: Color,
    background: Color,
    modifier: Modifier = Modifier,
    quietZoneModules: Int = 4,
    contentDescription: String? = null,
) {
    val matrix = remember(data) { QrMatrix.build(data) }
    val quietZone = quietZoneModules.coerceAtLeast(0)
    val description = contentDescription
    val semanticsModifier =
        if (description != null) Modifier.semantics { this.contentDescription = description } else Modifier

    Canvas(modifier.then(semanticsModifier)) {
        drawRect(background)

        val modules = QrMatrix.SIZE + quietZone * 2
        val exact = size.minDimension / modules
        if (exact <= 0f) return@Canvas
        // Whole-pixel modules keep every edge crisp; fall back to fractional on tiny canvases.
        val cell = if (exact >= 1f) floor(exact) else exact
        val extent = cell * modules
        val originX = floor((size.width - extent) / 2f) + quietZone * cell
        val originY = floor((size.height - extent) / 2f) + quietZone * cell

        for (row in 0 until QrMatrix.SIZE) {
            var col = 0
            while (col < QrMatrix.SIZE) {
                if (!matrix[row * QrMatrix.SIZE + col]) {
                    col++
                    continue
                }
                val start = col
                while (col < QrMatrix.SIZE && matrix[row * QrMatrix.SIZE + col]) col++
                drawRect(
                    color = foreground,
                    topLeft = Offset(originX + start * cell, originY + row * cell),
                    size = Size((col - start) * cell, cell),
                )
            }
        }
    }
}

/** Builds the 25×25 module matrix (row-major, `true` = dark). */
internal object QrMatrix {
    const val SIZE = 25

    /** 15-bit format information for error correction level M with mask 0 (ISO/IEC 18004). */
    private const val FORMAT_BITS = 0x5412

    private const val ALIGNMENT_CENTER = 18

    fun build(data: String): BooleanArray {
        val dark = BooleanArray(SIZE * SIZE)
        val reserved = BooleanArray(SIZE * SIZE)

        fun set(row: Int, col: Int, isDark: Boolean) {
            val index = row * SIZE + col
            dark[index] = isDark
            reserved[index] = true
        }

        // Finder patterns with their one-module light separators.
        for ((top, left) in listOf(0 to 0, 0 to SIZE - 7, SIZE - 7 to 0)) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val row = top + dy
                    val col = left + dx
                    if (row !in 0 until SIZE || col !in 0 until SIZE) continue
                    val inside = dy in 0..6 && dx in 0..6
                    // Ring 3 = outer dark border, ring 2 = light ring, rings 0–1 = 3×3 dark core.
                    val ring = max(abs(dy - 3), abs(dx - 3))
                    set(row, col, inside && ring != 2)
                }
            }
        }

        // Timing bars between the finders.
        for (i in 8..SIZE - 9) {
            set(6, i, i % 2 == 0)
            set(i, 6, i % 2 == 0)
        }

        // Alignment pattern (version 2 has one, centred at 18,18).
        for (dy in -2..2) {
            for (dx in -2..2) {
                set(ALIGNMENT_CENTER + dy, ALIGNMENT_CENTER + dx, max(abs(dy), abs(dx)) != 1)
            }
        }

        // Format information, both copies, then the dark module.
        fun bit(i: Int) = (FORMAT_BITS ushr i) and 1 != 0
        for (i in 0..5) set(i, 8, bit(i))
        set(7, 8, bit(6))
        set(8, 8, bit(7))
        set(8, 7, bit(8))
        for (i in 9..14) set(8, 14 - i, bit(i))
        for (i in 0..7) set(8, SIZE - 1 - i, bit(i))
        for (i in 8..14) set(SIZE - 15 + i, 8, bit(i))
        set(SIZE - 8, 8, true)

        // Data area: deterministic pseudo-random modules seeded from the input.
        val random = SplitMix64(fnv1a64(data))
        for (index in dark.indices) {
            if (!reserved[index]) dark[index] = random.nextLong() < 0L
        }
        return dark
    }

    private val FNV_OFFSET = 0xcbf29ce484222325uL.toLong()
    private const val FNV_PRIME = 0x100000001b3L

    private fun fnv1a64(text: String): Long {
        var hash = FNV_OFFSET
        for (ch in text) {
            hash = (hash xor ch.code.toLong()) * FNV_PRIME
        }
        return hash
    }

    private class SplitMix64(private var state: Long) {
        fun nextLong(): Long {
            state += GOLDEN_GAMMA
            var z = state
            z = (z xor (z ushr 30)) * MIX_1
            z = (z xor (z ushr 27)) * MIX_2
            return z xor (z ushr 31)
        }

        private companion object {
            val GOLDEN_GAMMA = 0x9E3779B97F4A7C15uL.toLong()
            val MIX_1 = 0xBF58476D1CE4E5B9uL.toLong()
            val MIX_2 = 0x94D049BB133111EBuL.toLong()
        }
    }
}
