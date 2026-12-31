package chat.haydn.ui.haydn

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import chat.haydn.ui.haydn.spaces.Mentions

internal enum class Mark { Bold, Italic, Strike, Code, Link, Mention }

internal data class MarkedPart(val mark: Mark, val start: Int, val end: Int, val address: String? = null)

/** The [text] without its marks, and what they said about its [parts]. */
internal data class MarkedText(val text: String, val parts: List<MarkedPart>) {
    val links get() = parts.filter { it.mark == Mark.Link }
}

// Somebody else wrote the text, so every search has an end. Hidden characters could make an address look like another one.
private const val ADDRESS = "(?:https?://|www\\.|haydn://(?:invite|space)/)[^\\s<>\"`\\p{Cc}\\p{Cf}]{1,2000}"
private val marks = Regex(
    "```\\n?([\\s\\S]{1,4000}?)```" +
        "|`([^`\\n]{1,1000})`" +
        "|(?<![\\w@.])($ADDRESS)" +
        "|\\*\\*(?=\\S)(.{1,500}?)(?<=\\S)\\*\\*" +
        "|~~(?=\\S)(.{1,500}?)(?<=\\S)~~" +
        "|(?<![\\w*])\\*(?=[^\\s*])([^*\\n]{1,500}?)(?<=\\S)\\*(?![\\w*])" +
        "|(?<![\\w\\\\])_(?=\\S)([^_\\n]{1,500}?)(?<=\\S)_(?!\\w)",
    RegexOption.IGNORE_CASE,
)
private val kinds = listOf(Mark.Code, Mark.Code, Mark.Link, Mark.Bold, Mark.Strike, Mark.Italic, Mark.Italic)

/** Dots and brackets after an address usually belong to the sentence. */
private fun String.withoutSentenceEnd(): String {
    var end = length
    while (end > 0) {
        val last = this[end - 1]
        val opening = when (last) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
        val belongs = if (opening != null) take(end).let { part -> part.count { it == opening } >= part.count { it == last } }
        else last !in ".,;:!?'*_~"
        if (belongs) break
        end--
    }
    return take(end)
}

internal fun readMarks(raw: String): MarkedText {
    if (raw.none { it in "*_~`:" } && !raw.contains("www.", ignoreCase = true)) return MarkedText(raw, emptyList())
    val out = StringBuilder()
    val parts = mutableListOf<MarkedPart>()
    fun read(text: String, depth: Int) {
        var from = 0
        while (true) {
            val found = marks.find(text, from) ?: break
            val group = (1..kinds.size).first { found.groups[it] != null }
            val mark = kinds[group - 1]
            var inner = found.groupValues[group]
            var next = found.range.last + 1
            if (mark == Mark.Link) {
                inner = inner.withoutSentenceEnd()
                next = found.range.first + inner.length
            }
            out.append(text, from, found.range.first)
            val start = out.length
            if (mark == Mark.Link) {
                out.append(inner)
                // "https://" alone leads nowhere.
                val address = if (inner.startsWith("www.", ignoreCase = true)) "https://$inner" else inner
                if (address.substringAfter("://", "").any { it.isLetterOrDigit() }) parts += MarkedPart(mark, start, out.length, address)
            } else {
                if (mark == Mark.Code || depth == 3) out.append(inner.removeSuffix("\n")) else read(inner, depth + 1)
                parts += MarkedPart(mark, start, out.length)
            }
            from = maxOf(next, found.range.first + 1)
            if (next < from) out.append(text, found.range.first, from)
        }
        out.append(text, from, text.length)
    }
    read(raw, 0)
    return MarkedText(out.toString(), parts)
}

/** Somebody's name after an @ stands out, but not in code. */
internal fun MarkedText.withMentions(names: List<String>): MarkedText {
    val found = Mentions.find(text, names).filter { (range, _) -> parts.none { it.mark == Mark.Code && it.start <= range.first && range.last < it.end } }
    return if (found.isEmpty()) this else copy(parts = parts + found.map { (range, _) -> MarkedPart(Mark.Mention, range.first, range.last + 1) })
}

private fun MarkedText.styled(codeBackground: Color, mention: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    parts.forEach { part ->
        addStyle(
            when (part.mark) {
                Mark.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
                Mark.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
                Mark.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                Mark.Code -> SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)
                Mark.Link -> SpanStyle(textDecoration = TextDecoration.Underline)
                Mark.Mention -> SpanStyle(fontWeight = FontWeight.Medium, color = mention)
            },
            part.start, part.end,
        )
    }
}

/** Text somebody wrote, with its marks and links. Holding a link still opens the bar of the message around it. */
@Composable
internal fun MessageText(
    text: String, modifier: Modifier = Modifier, style: TextStyle, onTextLayout: (TextLayoutResult) -> Unit = {},
    /** The names of those the text mentions. */
    mentions: List<String> = emptyList(),
) {
    val marked = remember(text, mentions) { readMarks(text).withMentions(mentions) }
    val code = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val mention = MaterialTheme.colorScheme.primary
    val shown = remember(marked, code, mention) { marked.styled(code, mention) }
    if (marked.links.isEmpty()) {
        Text(shown, modifier, style = style, onTextLayout = onTextLayout)
        return
    }
    val open = rememberLinkOpener()
    val layout = remember { arrayOfNulls<TextLayoutResult>(1) }
    Text(
        shown,
        modifier.pointerInput(marked) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val link = layout[0]?.linkAt(down.position, marked) ?: return@awaitEachGesture
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    val moved = (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    if (change.id != down.id || change.isConsumed || moved) break
                    if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                    if (!change.pressed) {
                        change.consume()
                        open(link)
                        break
                    }
                }
            }
        },
        style = style,
        onTextLayout = { layout[0] = it; onTextLayout(it) },
    )
}

private fun TextLayoutResult.linkAt(at: Offset, marked: MarkedText): String? {
    val line = getLineForVerticalPosition(at.y)
    // Next to a short line is not on it.
    if (at.y > size.height || at.x !in getLineLeft(line)..getLineRight(line)) return null
    val offset = getOffsetForPosition(at)
    return marked.links.firstOrNull { link ->
        offset in link.start..link.end && getBoundingBoxesOf(link).any { it.contains(at) }
    }?.address
}

private fun TextLayoutResult.getBoundingBoxesOf(link: MarkedPart) =
    (link.start until link.end).asSequence().map { getBoundingBox(it) }

@Composable
private fun rememberLinkOpener(): (String) -> Unit {
    val browser = LocalUriHandler.current
    val context = LocalContext.current
    return remember(browser, context) {
        { address ->
            val opened = runCatching {
                // Another app could claim these too, and would get the invite.
                if (address.startsWith("haydn://", ignoreCase = true)) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).setPackage(context.packageName))
                } else browser.openUri(address)
            }
            if (opened.isFailure) {
                Toast.makeText(context, "No app on this phone can open this link.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** A screen reader reads the whole message at once, so it offers the links as actions of the message. */
@Composable
internal fun linkActions(text: String?): List<CustomAccessibilityAction> {
    val links = remember(text) { text?.let(::readMarks)?.links.orEmpty().map { checkNotNull(it.address) }.distinct().take(5) }
    if (links.isEmpty()) return emptyList()
    val open = rememberLinkOpener()
    return links.map { address -> CustomAccessibilityAction("Open $address") { open(address); true } }
}
