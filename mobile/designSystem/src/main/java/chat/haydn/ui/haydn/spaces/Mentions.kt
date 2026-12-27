package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Somebody who can be mentioned. */
data class Mentionable(val id: String, val name: String)

object Mentions {
    /** What a hub takes. */
    const val MOST = 20
    private const val LONGEST_TYPED = 32

    private fun Char.isPartOfName() = isLetterOrDigit() || this == '_'

    /**
     * Where `@name` of one of [names] stands in [text]. The longest name counts, so "@Bob Builder" isn't Bob. Somebody can
     * have any name, so each place is only looked at once.
     */
    fun find(text: String, names: Collection<String>): List<Pair<IntRange, String>> {
        if ('@' !in text) return emptyList()
        val longestFirst = names.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        if (longestFirst.isEmpty()) return emptyList()
        val found = mutableListOf<Pair<IntRange, String>>()
        var from = 0
        while (true) {
            val at = text.indexOf('@', from)
            if (at < 0) return found
            from = at + 1
            // An email address.
            if (at > 0 && text[at - 1].isPartOfName()) continue
            val name = longestFirst.firstOrNull { name ->
                val end = at + 1 + name.length
                text.startsWith(name, at + 1, ignoreCase = true) && (end >= text.length || !text[end].isPartOfName() || !name.last().isPartOfName())
            } ?: continue
            found += at..at + name.length to name
            from = at + 1 + name.length
        }
    }

    /**
     * Who [text] is for: those the user [picked] from the list, and those whose name was typed by hand, unless several
     * [people] have it.
     */
    fun of(text: String, picked: List<Mentionable>, people: List<Mentionable>): List<Mentionable> {
        // Of two with the same name, the one that was picked last.
        val mine = picked.asReversed().distinctBy { it.name.lowercase() }
        val typed = people.filter { person -> mine.none { it.name.equals(person.name, ignoreCase = true) } }
            .distinctBy { it.id }.groupBy { it.name.lowercase() }.values.mapNotNull { it.singleOrNull() }
        val known = mine + typed
        return find(text, known.map { it.name }).map { (_, name) -> known.first { it.name == name } }.distinctBy { it.id }.take(MOST)
    }

    /** What somebody is typing after an @ right before the cursor, or null. A name can have a space. */
    fun typing(beforeCursor: String): String? {
        val at = beforeCursor.lastIndexOf('@')
        if (at < 0 || at > 0 && beforeCursor[at - 1].isPartOfName()) return null
        return beforeCursor.substring(at + 1)
            .takeIf { typed -> typed.length <= LONGEST_TYPED && '\n' !in typed && typed.count { it == ' ' } <= 1 && !typed.startsWith(' ') }
    }

    /** The same rule as the hub's: [typed] starts the name, or a word of it. */
    fun fits(name: String, typed: String): Boolean {
        val start = typed.trim().lowercase()
        val full = name.lowercase()
        return full.startsWith(start) || full.split(' ', '\t').any { it.startsWith(start) }
    }
}

/** For the channel on the screen. */
class MentionActions(
    /** Who fits what is being typed, the likeliest first. */
    val people: List<Mentionable>,
    /** Looks for people with a name that starts like this. Null once nobody types a name. */
    val look: (String?) -> Unit,
    val pick: (Mentionable) -> Unit,
)

/** The people to choose from while somebody types an @ in [draft]. */
@Composable
internal fun MentionList(draft: TextFieldState, actions: MentionActions) {
    val typed by remember(draft) {
        derivedStateOf { draft.selection.takeIf { it.collapsed }?.let { Mentions.typing(draft.text.substring(0, it.start)) } }
    }
    val look by rememberUpdatedState(actions.look)
    LaunchedEffect(typed) { look(typed) }
    if (typed == null || actions.people.isEmpty()) return
    val c = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(20.dp), color = c.surfaceContainerHigh,
    ) {
        LazyColumn(Modifier.heightIn(max = 208.dp).semantics { contentDescription = "People to mention" }) {
            items(actions.people, key = { it.id }) { person ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClickLabel = "Mention") {
                        actions.pick(person)
                        draft.edit {
                            val end = selection.start
                            val at = toString().lastIndexOf('@', (end - 1).coerceAtLeast(0))
                            if (at >= 0) {
                                replace(at, end, "@${person.name} ")
                                selection = TextRange(at + person.name.length + 2)
                            }
                        }
                    }.padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MemberAvatar(person.name, small = true)
                    Text(person.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
