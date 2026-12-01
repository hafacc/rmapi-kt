package cc.hafa.rmapikt.files

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** the JSON the core writes and reads */
internal val wireJson: Json = Json { ignoreUnknownKeys = true }

internal const val PUT_RUNNING = "a push, pull or put of this file is running; edit it once that returns"

/** fail an edit the core refused because a put holds the file */
internal fun edited(done: Boolean) {
    check(done) { PUT_RUNNING }
}

/** the result of an edit, failing one the core refused because a put holds the file */
internal fun <T : Any> edited(result: T?): T = checkNotNull(result) { PUT_RUNNING }

internal fun objectOf(text: String): JsonObject = wireJson.parseToJsonElement(text).jsonObject

internal fun arrayOf(text: String): JsonArray = wireJson.parseToJsonElement(text).jsonArray

internal fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

/** the number at [key], as written */
internal fun JsonObject.number(key: String): JsonNumber? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it.content != "null" }?.let { JsonNumber(it.content) }

/** this object without [keys], which a type reads into fields of its own */
internal fun JsonObject.without(vararg keys: String): JsonObject = JsonObject(filterKeys { it !in keys })

/** [extra] with [fields] over it, leaving out a field that is null */
internal fun objectOf(extra: JsonObject, vararg fields: Pair<String, JsonElement?>): JsonObject =
    JsonObject(extra + fields.mapNotNull { (key, value) -> value?.let { key to it } })

/**
 * A number as a file writes it: `1` and `1.0` stay apart, so a file read and written again
 * keeps its bytes.
 */
@JvmInline
public value class JsonNumber internal constructor(
    /** The number's text, as the file writes it. */
    public val text: String,
) {
    /** The number as a double. */
    public fun toDouble(): Double = text.toDouble()

    /** The number as a long, or null if it has a fraction or does not fit. */
    public fun toLongOrNull(): Long? = text.toLongOrNull()

    @OptIn(ExperimentalSerializationApi::class)
    internal fun json(): JsonPrimitive = JsonUnquotedLiteral(text)

    override fun toString(): String = text

    /** Making a number. */
    public companion object {
        /** The whole number [value], written without a fraction. */
        public fun of(value: Long): JsonNumber = JsonNumber(value.toString())

        /** The number [value], written with a fraction, throwing [IllegalArgumentException] if not finite. */
        public fun of(value: Double): JsonNumber {
            require(value.isFinite()) { "a file holds only finite numbers, not $value" }
            return JsonNumber(value.toString())
        }
    }
}

/** A document's or template's orientation, as the tablet writes it. */
public sealed interface Orientation {
    /** The text the tablet writes. */
    public val wire: String

    /** Upright. */
    public data object Portrait : Orientation {
        override val wire: String get() = "portrait"
    }

    /** On its side. */
    public data object Landscape : Orientation {
        override val wire: String get() = "landscape"
    }

    /** A value this version does not know. */
    public data class Other(override val wire: String) : Orientation

    /** Reading an orientation. */
    public companion object {
        /** The orientation the tablet writes as [wire]. */
        public fun of(wire: String): Orientation =
            listOf(Portrait, Landscape).firstOrNull { it.wire == wire } ?: Other(wire)
    }
}

/** How a document's text is aligned, as the tablet writes it. */
public sealed interface TextAlignment {
    /** The text the tablet writes. */
    public val wire: String

    /** None given. */
    public data object Unspecified : TextAlignment {
        override val wire: String get() = ""
    }

    /** To both edges. */
    public data object Justify : TextAlignment {
        override val wire: String get() = "justify"
    }

    /** To the left edge. */
    public data object Left : TextAlignment {
        override val wire: String get() = "left"
    }

    /** A value this version does not know. */
    public data class Other(override val wire: String) : TextAlignment

    /** Reading an alignment. */
    public companion object {
        /** The alignment the tablet writes as [wire]. */
        public fun of(wire: String): TextAlignment =
            listOf(Unspecified, Justify, Left).firstOrNull { it.wire == wire } ?: Other(wire)
    }
}

/** The filter over a document's background, as the tablet writes it. */
public sealed interface BackgroundFilter {
    /** The text the tablet writes. */
    public val wire: String

    /** No filter. */
    public data object Off : BackgroundFilter {
        override val wire: String get() = "off"
    }

    /** Over the whole page. */
    public data object FullPage : BackgroundFilter {
        override val wire: String get() = "fullpage"
    }

    /** A value this version does not know. */
    public data class Other(override val wire: String) : BackgroundFilter

    /** Reading a filter. */
    public companion object {
        /** The filter the tablet writes as [wire]. */
        public fun of(wire: String): BackgroundFilter =
            listOf(Off, FullPage).firstOrNull { it.wire == wire } ?: Other(wire)
    }
}

/** A device screen a template is made for, as the file names it. */
public sealed interface SupportedScreen {
    /** The text the file writes. */
    public val wire: String

    /** The reMarkable 2. */
    public data object Rm2 : SupportedScreen {
        override val wire: String get() = "rm2"
    }

    /** The reMarkable Paper Pro. */
    public data object RmPaperPro : SupportedScreen {
        override val wire: String get() = "rmPP"
    }

    /** A value this version does not know. */
    public data class Other(override val wire: String) : SupportedScreen

    /** Reading a screen. */
    public companion object {
        /** The screen the file writes as [wire]. */
        public fun of(wire: String): SupportedScreen =
            listOf(Rm2, RmPaperPro).firstOrNull { it.wire == wire } ?: Other(wire)
    }
}

