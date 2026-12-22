package chat.haydn.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * High-contrast scannable QR code plate rendered via ZXing pure-Java matrix encoder.
 */
@Composable
fun HaydnQrPlate(
    payload: String,
    size: Dp = 180.dp,
    description: String = "QR code",
) {
    val matrix = remember(payload) {
        if (payload.isBlank()) null
        else runCatching {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
        }.getOrNull()
    }
    Box(
        modifier = Modifier
            .size(size)
            .background(Color.White, RoundedCornerShape(16.dp))
            .padding(10.dp)
            .semantics { contentDescription = description },
    ) {
        if (matrix != null) {
            Canvas(modifier = Modifier.size(size - 20.dp)) {
                val cols = matrix.width
                val rows = matrix.height
                val cellW = this.size.width / cols
                val cellH = this.size.height / rows
                for (y in 0 until rows) {
                    for (x in 0 until cols) {
                        if (matrix.get(x, y)) {
                            drawRect(
                                color = Color.Black,
                                topLeft = Offset(x * cellW, y * cellH),
                                size = Size(cellW + 0.5f, cellH + 0.5f),
                            )
                        }
                    }
                }
            }
        }
    }
}
