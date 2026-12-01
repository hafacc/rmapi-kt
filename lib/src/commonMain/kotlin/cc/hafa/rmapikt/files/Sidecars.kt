package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.Rectangle
import cc.hafa.rmapikt.ffi.FfiPageData
import cc.hafa.rmapikt.ffi.FfiPageHighlights
import cc.hafa.rmapikt.ffi.FfiPageMetadata
import cc.hafa.rmapikt.rust
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** One layer of a page, as its metadata file names it. */
public data class PageLayer(
    /** The layer's name. */
    public val name: String,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/**
 * A page's metadata file: its layers' names.
 *
 * A setter changes this copy, records when, and returns it, so setters chain. [merge] uses
 * those times to keep the newer of two edits of a layer.
 */
public open class PageMetadata internal constructor(internal open val handle: FfiPageMetadata) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The metadata of a page with [layers], set as edits of a page that has none. */
    public constructor(layers: List<PageLayer>) : this(rust { FfiPageMetadata.create(layersJson(layers).toString()) })

    /** The page's layers, bottom first. */
    public val layers: List<PageLayer> get() = arrayOf(handle.layers()).map { layerOf(it.jsonObject) }

    /** Every key this version does not read into a field. */
    public val extra: JsonObject get() = objectOf(handle.extra())

    /** Whether an edit changed the file since it was read. */
    public val hasEdits: Boolean get() = handle.hasEdits()

    /** Sets the layer at [index], counting from zero; an index past the last layer adds it at the end. */
    public fun setLayer(index: Int, layer: PageLayer): PageMetadata = apply {
        require(index >= 0) { "a layer index is not negative: $index" }
        edited(rust { handle.setLayer(index.toUInt(), layerJson(layer).toString()) })
    }

    /** Sets every layer. */
    public fun setLayers(layers: List<PageLayer>): PageMetadata =
        apply { edited(rust { handle.setLayers(layersJson(layers).toString()) }) }

    /** Sets [key] to [value], a key this version does not read. */
    public fun setExtra(key: String, value: JsonElement): PageMetadata =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /** Removes [key]. */
    public fun removeExtra(key: String): PageMetadata = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same file read later, keeping the newer
     * edit of each layer. This file then holds the merge, and the call returns the names of the
     * fields where an edit of its own replaced a value [newer] set.
     */
    public fun merge(newer: PageMetadata): List<String> = edited(handle.merge(newer.handle))

    /** A copy to edit apart from this one. */
    public fun copy(): PageMetadata = PageMetadata(handle.copy())

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray = handle.toBytes()

    override fun toString(): String = "PageMetadata($layers)"

    /** Reading a page's metadata file. */
    public companion object {
        /** Reads a page's metadata file, throwing [IllegalArgumentException] for bytes that are not one. */
        public fun parse(bytes: ByteArray): PageMetadata = PageMetadata(rust { FfiPageMetadata.parse(bytes) })
    }
}

private fun layerJson(layer: PageLayer): JsonObject = objectOf(layer.extra, "name" to JsonPrimitive(layer.name))

private fun layersJson(layers: List<PageLayer>): JsonArray = JsonArray(layers.map(::layerJson))

private fun layerOf(layer: JsonObject): PageLayer = PageLayer(layer.text("name").orEmpty(), layer.without("name"))

/**
 * A rectangle a highlight covers on its page, from the page's top left, in device pixels of the
 * page fitted to the 1404×1872 screen: `min(1404 / width, 1872 / height)` per PDF point.
 */
public data class HighlightRect(
    /** Its left edge. */
    public val x: JsonNumber,
    /** Its top edge. */
    public val y: JsonNumber,
    /** Its width. */
    public val width: JsonNumber,
    /** Its height. */
    public val height: JsonNumber,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
) {
    /** A rectangle at ([x], [y]) of [width] by [height]. */
    public constructor(x: Double, y: Double, width: Double, height: Double) :
        this(JsonNumber.of(x), JsonNumber.of(y), JsonNumber.of(width), JsonNumber.of(height))

    /** The rectangle as [cc.hafa.rmapikt.files.page.Transform.highlightRect] places it. */
    public fun toRectangle(): Rectangle = Rectangle(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble())
}

/** A run of highlighted text in an epub or pdf; an [IllegalArgumentException] for a negative [start] or [length]. */
public data class HighlightFragment(
    /** The text highlighted. */
    public val text: String,
    /** The highlighter's color, by the codes a page's strokes use. */
    public val color: Color,
    /** The character offset of the fragment within the page's text. */
    public val start: Int,
    /** How many characters it is. */
    public val length: Int,
    /** The rectangles it covers, one per line. */
    public val rects: List<HighlightRect>,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
) {
    init {
        require(start >= 0 && length >= 0) { "a fragment's start and length are not negative: $start, $length" }
    }
}

/**
 * A page's highlights file: each highlight, as the fragments it is made of.
 *
 * A setter changes this copy, records when, and returns it, so setters chain. A highlight
 * added or removed is its own edit, which [merge] always keeps, so highlights made on two
 * devices both stay.
 */
public open class PageHighlights internal constructor(internal open val handle: FfiPageHighlights) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The highlights file of a page with none. */
    public constructor() : this(FfiPageHighlights.create())

    /** The highlights, each a list of fragments. */
    public val highlights: List<List<HighlightFragment>>
        get() = arrayOf(handle.highlights()).map { highlight -> highlight.jsonArray.map { fragmentOf(it.jsonObject) } }

    /** Every key this version does not read into a field. */
    public val extra: JsonObject get() = objectOf(handle.extra())

    /** Whether an edit changed the file since it was read. */
    public val hasEdits: Boolean get() = handle.hasEdits()

    /** Adds [highlight], unless the file has it. */
    public fun addHighlight(highlight: List<HighlightFragment>): PageHighlights =
        apply { edited(rust { handle.addHighlight(highlightJson(highlight).toString()) }) }

    /** Removes [highlight]. */
    public fun removeHighlight(highlight: List<HighlightFragment>): PageHighlights =
        apply { edited(rust { handle.removeHighlight(highlightJson(highlight).toString()) }) }

    /** Sets every highlight. */
    public fun setHighlights(highlights: List<List<HighlightFragment>>): PageHighlights =
        apply { edited(rust { handle.setHighlights(JsonArray(highlights.map(::highlightJson)).toString()) }) }

    /** Sets [key] to [value], a key this version does not read. */
    public fun setExtra(key: String, value: JsonElement): PageHighlights =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /** Removes [key]. */
    public fun removeExtra(key: String): PageHighlights = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same file read later. This file then
     * holds the merge, and the call returns the names of the fields where an edit of its own
     * replaced a value [newer] set.
     */
    public fun merge(newer: PageHighlights): List<String> = edited(handle.merge(newer.handle))

    /** A copy to edit apart from this one. */
    public fun copy(): PageHighlights = PageHighlights(handle.copy())

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray = handle.toBytes()

    override fun toString(): String = "PageHighlights($highlights)"

    /** Reading a page's highlights file. */
    public companion object {
        /** Reads a page's highlights file, throwing [IllegalArgumentException] for bytes that are not one. */
        public fun parse(bytes: ByteArray): PageHighlights = PageHighlights(rust { FfiPageHighlights.parse(bytes) })
    }
}

private fun highlightJson(highlight: List<HighlightFragment>): JsonArray = JsonArray(highlight.map { it.json() })

private val ZERO = JsonNumber.of(0L)

private fun HighlightRect.json(): JsonObject = objectOf(
    extra,
    "x" to x.json(),
    "y" to y.json(),
    "width" to width.json(),
    "height" to height.json(),
)

private fun HighlightFragment.json(): JsonObject = objectOf(
    extra,
    "text" to JsonPrimitive(text),
    "color" to JsonPrimitive(color.code),
    "start" to JsonPrimitive(start),
    "length" to JsonPrimitive(length),
    "rects" to JsonArray(rects.map { it.json() }),
)

private fun fragmentOf(fragment: JsonObject): HighlightFragment = HighlightFragment(
    fragment.text("text").orEmpty(),
    fragment.long("color")?.let { Color(it.toInt()) } ?: Color.YELLOW,
    fragment.long("start")?.toInt() ?: 0,
    fragment.long("length")?.toInt() ?: 0,
    fragment["rects"]?.jsonArray.orEmpty().map { element ->
        val rect = element.jsonObject
        HighlightRect(
            rect.number("x") ?: ZERO,
            rect.number("y") ?: ZERO,
            rect.number("width") ?: ZERO,
            rect.number("height") ?: ZERO,
            rect.without("x", "y", "width", "height"),
        )
    },
    fragment.without("text", "color", "start", "length", "rects"),
)

/**
 * A document's `.pagedata`: the template of each page, in order.
 *
 * A setter changes this copy, records when, and returns it, so setters chain. [merge] uses
 * those times to keep the newer of two edits.
 */
public open class PageData internal constructor(internal open val handle: FfiPageData) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /**
     * The `.pagedata` naming [templates], set as edits of a document that has none.
     *
     * @throws IllegalArgumentException if a name holds a newline
     */
    public constructor(templates: List<String>) : this(rust { FfiPageData.create(templates) })

    /** The template name of each page. */
    public val templates: List<String> get() = handle.templates()

    /** Whether an edit changed the file since it was read. */
    public val hasEdits: Boolean get() = handle.hasEdits()

    /**
     * Sets the template name of the page at [index], where the index one past the last page
     * adds a page.
     *
     * @throws IllegalArgumentException if [name] holds a newline or [index] is negative or more
     *   than one past the last page; the file is left as it was
     */
    public fun setTemplate(index: Int, name: String): PageData = apply {
        require(index >= 0) { "a page index is not negative: $index" }
        edited(rust { handle.setTemplate(index.toUInt(), name) })
    }

    /**
     * Sets the template name of each page.
     *
     * @throws IllegalArgumentException if a name holds a newline; the file is left as it was
     */
    public fun setTemplates(templates: List<String>): PageData =
        apply { edited(rust { handle.setTemplates(templates) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same file read later. This file then
     * holds the merge, and the call returns the names of the fields where an edit of its own
     * replaced a value [newer] set.
     */
    public fun merge(newer: PageData): List<String> = edited(handle.merge(newer.handle))

    /** A copy to edit apart from this one. */
    public fun copy(): PageData = PageData(handle.copy())

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray = handle.toBytes()

    override fun toString(): String = "PageData($templates)"

    /** Reading a `.pagedata`. */
    public companion object {
        /** Reads a `.pagedata`, throwing [IllegalArgumentException] for bytes that are not text. */
        public fun parse(bytes: ByteArray): PageData = PageData(rust { FfiPageData.parse(bytes) })
    }
}
