package chat.haydn.shared

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What comes from a file, a backup or a server is made by another constructor than the rest, and the compiler writes everything
 * that a class works out by itself into both. Once it got one of them wrong, so a Space forgot its new owner when the app was
 * closed. So this makes an example of every class that is saved or sent, and compares it with a copy from the usual constructor.
 */
@OptIn(ExperimentalSerializationApi::class)
class SavedClassesTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** No two values are the same, and lists have different lengths, so that nothing can be taken for something else. */
    private var next = 0

    private fun example(kind: SerialDescriptor, depth: Int = 0): JsonElement {
        next++
        if (kind.serialName.startsWith("kotlinx.serialization.json.JsonElement")) return JsonPrimitive("json $next")
        if (kind.isInline) return example(kind.getElementDescriptor(0), depth)
        return when (kind.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> JsonPrimitive("text $next")
            PrimitiveKind.BOOLEAN -> JsonPrimitive(next % 2 == 0)
            is PrimitiveKind -> JsonPrimitive(next % 100)
            SerialKind.ENUM -> JsonPrimitive(kind.getElementName(next % kind.elementsCount))
            StructureKind.LIST -> JsonArray(if (depth > DEEPEST) emptyList() else List(1 + next % 3) { example(kind.getElementDescriptor(0), depth + 1) })
            StructureKind.MAP -> JsonObject(if (depth > DEEPEST) emptyMap() else List(1 + next % 3) {
                example(kind.getElementDescriptor(0), depth + 1).let { key -> (key as JsonPrimitive).content } to example(kind.getElementDescriptor(1), depth + 1)
            }.toMap())
            PolymorphicKind.SEALED -> kind.getElementDescriptor(1).let { all ->
                val one = all.getElementDescriptor(next % all.elementsCount)
                val name = kind.annotations.filterIsInstance<JsonClassDiscriminator>().firstOrNull()?.discriminator ?: "type"
                JsonObject((example(one, depth) as JsonObject) + (name to JsonPrimitive(one.serialName)))
            }
            is PolymorphicKind, SerialKind.CONTEXTUAL -> JsonNull
            else -> JsonObject((0 until kind.elementsCount).mapNotNull { at ->
                val part = kind.getElementDescriptor(at)
                if (kind.isElementOptional(at) && depth > DEEPEST) null
                else kind.getElementName(at) to if (part.isNullable && depth > DEEPEST) JsonNull else example(part, depth + 1)
            }.toMap())
        }
    }

    private fun classNames(): List<String> {
        val place = File(PersistedBetaBundle::class.java.protectionDomain.codeSource.location.toURI())
        val files = if (place.isDirectory) place.walk().filter { it.isFile }.map { it.relativeTo(place).path }.toList() else ZipFile(place).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        return files.filter { it.endsWith(SERIALIZER) }.map { it.removeSuffix(".class").replace(File.separatorChar, '.') }.sorted()
    }

    /** Fields too, because most of what is worked out is private. */
    private fun differs(one: Any?, other: Any?, path: String, deep: Int = 0): String? {
        if (one == other || one === other) return null
        if (one == null || other == null || deep > 12) return "$path: $one and $other"
        if (one is Lazy<*> && other is Lazy<*>) return differs(one.value, other.value, path, deep + 1)
        if (one is Pair<*, *> && other is Pair<*, *>) return differs(one.toList(), other.toList(), path, deep + 1)
        if (one is Map<*, *> && other is Map<*, *>) return differs(one.keys.toList(), other.keys.toList(), path, deep + 1) ?: differs(one.values.toList(), other.values.toList(), path, deep + 1)
        if (one is Collection<*> && other is Collection<*>) {
            if (one.size != other.size) return "$path: ${one.size} and ${other.size}"
            return one.zip(other).withIndex().firstNotNullOfOrNull { (at, both) -> differs(both.first, both.second, "$path[$at]", deep + 1) }
        }
        if (one.javaClass != other.javaClass || !one.javaClass.name.startsWith("chat.haydn")) return "$path: $one and $other"
        return fields(one).firstNotNullOfOrNull { differs(it.get(one), it.get(other), "$path.${it.name}", deep + 1) }
    }

    private fun fields(one: Any) = one.javaClass.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }

    private fun worksOut(one: Any) = one.javaClass.methods.filter { it.parameterCount == 0 && it.declaringClass == one.javaClass && !Modifier.isStatic(it.modifiers) && (it.name.startsWith("get") || it.name.startsWith("is")) }

    @Test
    fun whatIsReadFromAFileIsLikeWhatWasSaved() {
        val wrong = mutableListOf<String>()
        val without = mutableListOf<String>()
        var compared = 0
        for (name in classNames()) {
            val serializer = Class.forName(name).getField("INSTANCE").get(null) as KSerializer<*>
            val short = name.removePrefix("chat.haydn.shared.").removeSuffix("$\$serializer")
            val read = (0 until 5).firstNotNullOfOrNull { runCatching { json.decodeFromJsonElement(serializer, example(serializer.descriptor)) }.getOrNull() }
            if (read == null) { without += short; continue }
            val type = read.javaClass
            val copy = type.declaredMethods.filter { it.name.startsWith("copy") && it.name.endsWith("\$default") }.maxByOrNull { it.parameterCount }
            if (copy == null) { if (fields(read).any { Lazy::class.java.isAssignableFrom(it.type) }) without += short; continue }
            copy.isAccessible = true
            val fields = fields(read)
            // copy$default(one, values..., which of them to take from it, nothing)
            val masks = (copy.parameterCount - 2 + 32) / 33
            val values = copy.parameterTypes.drop(1).dropLast(1 + masks).map { type ->
                when (type) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
            val again = copy.invoke(null, read, *values.toTypedArray(), *Array(masks) { -1 }, null)
            compared++
            fields.forEach { field -> differs(field.get(read), field.get(again), "$short.${field.name}")?.let(wrong::add) }
            for (method in worksOut(read)) {
                fun of(one: Any) = try { method.apply { isAccessible = true }.invoke(one) } catch (e: InvocationTargetException) { "fails: ${e.targetException.javaClass}" }
                differs(of(read), of(again), "$short.${method.name}()")?.let(wrong::add)
            }
        }
        assertEquals(emptyList(), wrong.map { it.take(300) })
        assertTrue(compared > 100, "$compared")
        assertEquals(emptyList(), without, "no example of these")
    }

    private companion object {
        const val SERIALIZER = "$\$serializer.class"
        const val DEEPEST = 6
    }
}
