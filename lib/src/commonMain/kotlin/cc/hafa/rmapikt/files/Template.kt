package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.ffi.FfiTemplate
import cc.hafa.rmapikt.rust
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * A template's `.template` file: its name, look and the items it draws.
 *
 * A setter changes this copy, records when, and returns it, so setters chain. [merge] uses
 * those times to keep the newer of two edits of a field.
 */
@Suppress("TooManyFunctions")
public open class Template internal constructor(internal open val handle: FfiTemplate) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The name shown on the tablet. */
    public val name: String get() = handle.name()

    /** Who made it. */
    public val author: String get() = handle.author()

    /** Its icon, as the file holds it. */
    public val iconData: String get() = handle.iconData()

    /** The categories it is listed under. */
    public val categories: List<String> get() = handle.categories()

    /** Its labels, if written. */
    public val labels: List<String>? get() = handle.labels()

    /** Its orientation. */
    public val orientation: Orientation get() = Orientation.of(handle.orientation())

    /** Its own version. */
    public val templateVersion: String get() = handle.templateVersion()

    /** The screens it is made for, if written. */
    public val supportedScreens: List<SupportedScreen>? get() = handle.supportedScreens()?.map(SupportedScreen::of)

    /** The items it draws. */
    public val items: List<JsonElement> get() = arrayOf(handle.items())

    /** The constants its items use, if written. */
    public val constants: List<JsonObject>?
        get() = handle.constants()?.let { text -> arrayOf(text).map { it.jsonObject } }

    /** The version of the file's format, if written. */
    public val formatVersion: Long? get() = handle.formatVersion()

    /** Every key this version does not read into a field. */
    public val extra: JsonObject get() = objectOf(handle.extra())

    /** Whether a setter changed this copy since it was read. */
    public val hasEdits: Boolean get() = handle.hasEdits()

    /** Sets the name. */
    public fun setName(name: String): Template = apply { edited(handle.setName(name)) }

    /** Sets who made it. */
    public fun setAuthor(author: String): Template = apply { edited(handle.setAuthor(author)) }

    /** Sets its icon. */
    public fun setIconData(icon: String): Template = apply { edited(handle.setIconData(icon)) }

    /** Sets the categories it is listed under. */
    public fun setCategories(categories: List<String>): Template = apply { edited(handle.setCategories(categories)) }

    /** Sets its labels, or clears them. */
    public fun setLabels(labels: List<String>?): Template = apply { edited(handle.setLabels(labels)) }

    /** Sets its orientation. */
    public fun setOrientation(orientation: Orientation): Template =
        apply { edited(handle.setOrientation(orientation.wire)) }

    /** Sets its own version. */
    public fun setTemplateVersion(version: String): Template = apply { edited(handle.setTemplateVersion(version)) }

    /** Sets the screens it is made for, or clears them. */
    public fun setSupportedScreens(screens: List<SupportedScreen>?): Template =
        apply { edited(handle.setSupportedScreens(screens?.map { it.wire })) }

    /** Sets the items it draws. */
    public fun setItems(items: List<JsonElement>): Template =
        apply { edited(rust { handle.setItems(JsonArray(items).toString()) }) }

    /** Sets the version of the file's format, or clears it. */
    public fun setFormatVersion(formatVersion: Long?): Template =
        apply { edited(handle.setFormatVersion(formatVersion)) }

    /** Sets the constants its items use, or clears them. */
    public fun setConstants(constants: List<JsonObject>?): Template =
        apply { edited(rust { handle.setConstants(constants?.let { JsonArray(it).toString() }) }) }

    /**
     * Sets the key [key] to [value]: a key a field reads sets that field, and any other is kept
     * in [extra].
     *
     * **Warning:** a key a field reads is written as given, past the rules its own setter keeps,
     * so it can leave the file at odds with itself, such as items that name constants it no
     * longer defines. Prefer the field's own setter, such as [setItems].
     *
     * @throws IllegalArgumentException if [value] is not a value of the field [key] names; the
     *   file is left as it was
     */
    public fun setExtra(key: String, value: JsonElement): Template =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /**
     * Removes the key [key]: a key a field reads clears that field.
     *
     * **Warning:** as for [setExtra]; prefer the field's own setter.
     *
     * @throws IllegalArgumentException if [key] names a field the file must have; the file is
     *   left as it was
     */
    public fun removeExtra(key: String): Template = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same template read later, keeping the
     * newer edit of each field. This file then holds the merge, its
     * edits included, and the call returns the names of the fields where an edit of its own
     * replaced a value [newer] set.
     */
    public fun merge(newer: Template): List<String> = edited(handle.merge(newer.handle))

    /** A copy to edit apart from this one. */
    public fun copy(): Template = Template(handle.copy())

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray = handle.toBytes()

    /**
     * What it draws on a page of [size].
     *
     * Its constants, groups, repeats, paths and text are worked out for the page, and the
     * marks come back in the page's pixels in the order to draw them. A page starts the
     * screen's size and grows taller as it is scrolled down, as [PageSize.scrolled] gives it.
     * The template's sizes, `templateWidth`, `templateHeight` and `paperOriginX`, are the
     * screen's, as the tablet works them out, while its repeats fill the whole page. A page
     * records its screen's size, as [cc.hafa.rmapikt.files.page.Page.paperSize], but not how
     * far it has grown.
     *
     * The size's [PageSize.width] by [PageSize.height] is the screen as the page stands: for a
     * page of a landscape notebook, one whose [DocumentContent.orientation] is
     * [Orientation.Landscape], pass
     * [cc.hafa.rmapikt.files.page.Page.paperSize] swapped, its height then its width, since the
     * tablet turns the whole notebook. The tablet lays a template out on the upright screen
     * whichever way the page stands, and whatever orientation the template gives itself:
     * `templateWidth` is the screen's shorter side. On a page wider than that the drawing is
     * moved right to the middle, by half of how much wider it is, and its repeats fill the wider
     * page.
     *
     * rmapi does not draw the marks. To draw them as the tablet does, set text in
     * [IBM Plex Sans](https://github.com/IBM/plex), bold where [TemplateMark.Text.bold] is set:
     * it is free under the Open Font License, and near reMarkable Sans, whose widths place the
     * text. Stroke shapes with square (projecting) caps and bevel joins (`Paint.Cap.SQUARE`,
     * `Paint.Join.BEVEL` on Android), dashed by [TemplateMark.Shape.dash]; a stroke width of 0
     * is the thinnest line the screen can draw, as Android's `Paint` takes it. Hairlines come
     * out 0.5 pixels wide in gray `#c0c0c0`.
     *
     * ```kotlin
     * val drawing = Template.builtIn(Paper.LinesSmall).layout(PageSize(1404f, 1872f))
     * for (mark in drawing.marks) {
     *     if (mark is TemplateMark.Shape) drawPath(mark.steps, mark.strokeWidth, mark.stroke)
     * }
     * ```
     *
     * @throws cc.hafa.rmapikt.LayoutException if the template cannot be worked out
     */
    public fun layout(size: PageSize): TemplateDrawing =
        rust { readDrawing(handle.layout(size.width, size.height, size.pageHeight).bytes) }

    /** Reading and making a template. */
    public companion object {
        /**
         * Reads a `.template` as of [readAt], the item's `.metadata` date in epoch milliseconds,
         * or now; throws [IllegalArgumentException] for bytes that are not one.
         */
        public fun parse(bytes: ByteArray, readAt: Long? = null): Template =
            rust { Template(FfiTemplate.parse(bytes, readAt?.toULong())) }

        /** A template named [name] that draws nothing. */
        public fun create(name: String, orientation: Orientation = Orientation.Portrait): Template =
            Template(FfiTemplate.create(name, orientation.wire))

        /** rmapi's own version of the tablet's [paper]. */
        public fun builtIn(paper: Paper): Template = Template(FfiTemplate.builtIn(paper.ffi))
    }
}
