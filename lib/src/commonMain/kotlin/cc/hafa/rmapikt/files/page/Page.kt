package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.FfiAt
import cc.hafa.rmapikt.ffi.FfiHighlight
import cc.hafa.rmapikt.ffi.FfiPage
import cc.hafa.rmapikt.ffi.FfiPageVersion
import cc.hafa.rmapikt.ffi.FfiRectangle
import cc.hafa.rmapikt.ffi.FfiTextFormat
import cc.hafa.rmapikt.files.Orientation
import cc.hafa.rmapikt.files.PageSize
import cc.hafa.rmapikt.files.page.blocks.BlocksPage
import cc.hafa.rmapikt.rust
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val KIND_STROKES: Byte = 2
private const val FORMAT_VERSION: Byte = 3
private const val STROKES_HEADER = 16
private const val STROKE_IN = 32
private const val FLOAT_BYTES = 4
private const val HAS_RGBA: Byte = 1

/** strokes as the buffer of kind 2 the core reads them from */
private fun encodeStrokes(strokes: List<NewStroke>): ByteArray {
    val pointsAt = STROKES_HEADER + strokes.size * STROKE_IN
    val size = pointsAt + strokes.sumOf { it.points.size } * FLOAT_BYTES
    val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put('R'.code.toByte()).put('M'.code.toByte()).put(KIND_STROKES).put(FORMAT_VERSION)
    buffer.putInt(size).putInt(strokes.size).putInt(0)
    for (stroke in strokes) {
        buffer.putInt(stroke.pen.code).putInt(stroke.color.code)
        buffer.putDouble(stroke.thicknessScale).putFloat(stroke.startingLength)
        buffer.putInt(stroke.colorRgba ?: 0)
        buffer.put(if (stroke.colorRgba == null) 0 else HAS_RGBA)
        buffer.put(if (stroke.encoding == PointEncoding.FLOAT) 1 else 2)
        buffer.putShort(0).putInt(stroke.points.size / POINT_FIELDS)
    }
    val floats = buffer.asFloatBuffer()
    for (stroke in strokes) floats.put(stroke.points)
    return buffer.array()
}

private fun At.ffi(): FfiAt = when (this) {
    At.Start -> FfiAt.Start
    At.End -> FfiAt.End
    is At.After -> FfiAt.After(slot.toULong())
}

private fun offset(units: Int): ULong {
    require(units >= 0) { "a text offset is not negative: $units" }
    return units.toULong()
}

/**
 * What every `.rm` page reads: its layers, strokes, highlights and typed text.
 *
 * A [Page] of its own, a [cc.hafa.rmapikt.ClientPage] and a library's open page are each
 * one, so whatever takes any page takes this; each is edited its own way. Reads touch only memory and cross
 * into the core once each. Items are named by their slot, a number that is theirs while this
 * page is held and names nothing on any other page, and layers by their [LayerId].
 */
@Suppress("TooManyFunctions")
public abstract class PageView internal constructor(internal val handle: FfiPage) {
    /** The page's version, which moves with every edit. */
    public val version: PageVersion
        get() = rust { handle.version() }.let { PageVersion(it.stamp.toInt(), it.number.toLong()) }

    /** Whether every edit is refused: a version 3 or 5 page, or one holding what cannot be edited around. */
    public val isReadOnly: Boolean get() = rust { handle.isReadOnly() }

    /**
     * Why the page's items give no order, when they do not; such a page shows nothing. An
     * `IllegalStateException` for a failure this version does not know.
     */
    public val damage: ResolveException?
        get() = rust { handle.damage() }?.let { checkNotNull(it.publicOrNull()) { it.message.orEmpty() } }

    /** 3 or 5 for a page of that version, which can only be read; null for version 6. */
    public val legacyVersion: Int? get() = rust { handle.legacyVersion() }?.toInt()

    /** The version 3 or 5 page as read, or null for a version 6 page. */
    public fun legacy(): LegacyPage? = rust { handle.legacy() }?.public()

    /** The page as blocks, which are none for a version 3 or 5 page. */
    public fun toBlocks(): BlocksPage = BlocksPage.of(rust { handle.toBlocks() })

    /** The page's size in device pixels, if it records one. */
    public val paperSize: PaperSize?
        get() = rust { handle.paperSize() }?.let { PaperSize(it.width.toLong(), it.height.toLong()) }

    /** The `.rm` format version the page is written in: 3, 5 or 6. */
    public val formatVersion: Int get() = rust { handle.formatVersion() }.toInt()

    /**
     * The screen the page was drawn on, upright, in its pixels: the size it records, or the
     * reMarkable 2's for a page that records none.
     */
    public val screen: PaperSize
        get() = rust { handle.screen() }.let { PaperSize(it.width.toLong(), it.height.toLong()) }

    /**
     * The page's size as a document standing [orientation] shows it, taller than the screen for a
     * version 6 page written further down than one screen, to lay its template out on.
     */
    public fun size(orientation: Orientation): PageSize {
        val size = rust { handle.size(orientation.wire) }
        return PageSize(size.width, size.height).scrolled(size.pageHeight)
    }

    /**
     * How the page's coordinates land on the page shown standing [orientation] over [over], or
     * null over a document page whose size is not a finite number above 0.
     *
     * ```kotlin
     * page.frame(Orientation.Portrait, Over.Notebook)?.use { frame ->
     *     val (x, y) = frame.point(stroke.points().first().x, stroke.points().first().y)
     * }
     * ```
     */
    public fun frame(orientation: Orientation, over: Over): Transform? =
        rust { handle.frame(orientation.wire, over.ffi()) }?.let(::Transform)

    /**
     * What places the page's points on the page as it is shown; [PageGeometry.blank] gives it for a
     * page with no `.rm` file.
     */
    public fun geometry(): PageGeometry = PageGeometry(rust { handle.geometry() })

    /**
     * The smallest rectangle holding everything on the page, in the units of its points, or null
     * for a page with nothing on it.
     *
     * It holds every stroke of every layer but the erasers', hidden ones too, grown by half its greatest width,
     * every highlight's rectangles, and the typed text, leaving out any of them that reaches a
     * coordinate that is not a finite number. Its [Bounds.maxY], when past the screen's height,
     * is the height to give [PageSize.scrolled][cc.hafa.rmapikt.files.PageSize.scrolled] for a
     * page scrolled down. The typed text's height is estimated from its characters, so it may be
     * taller than the tablet draws it; strokes tied to a line of typed text are counted where
     * their points are, without the line's offset.
     */
    public val contentBounds: Bounds?
        get() = rust { handle.contentBounds() }?.let { Bounds(it.minX, it.minY, it.maxX, it.maxY) }

    /** The installs the page's author table lists. */
    public val authors: List<InstallId> get() = rust { handle.authors() }

    /**
     * What a reader shows differently since [since], as steps to apply in order; or the
     * whole page from nothing for null, or a [since] the page cannot answer from.
     */
    public fun changesSince(since: PageVersion? = null): PageChanges = rust {
        val changes = if (since == null) {
            handle.shown()
        } else {
            handle.changesSince(FfiPageVersion(since.stamp.toUInt(), since.number.toULong()))
        }
        PageChanges(changes.bytes)
    }

    /** The page as a `.rm` file, its edits included; a page read and not edited is exactly what was read. */
    public fun toBytes(): ByteArray = rust { handle.toBytes() }

    /** The page's layers, in order, each with what it shows. */
    public fun layers(): List<Layer> = rust {
        val snapshot = handle.snapshot()
        val shown = PageChanges(snapshot.shown.bytes)
        val strokes = shown.strokesBySlot()
        val highlights = shown.highlightsBySlot()
        snapshot.layers.map { layer ->
            Layer(
                id = layer.id,
                name = layer.name,
                isVisible = layer.visible,
                isCurrent = layer.current,
                strokes = layer.strokes.mapNotNull { strokes[it.toLong()] },
                highlights = layer.highlights.mapNotNull { highlights[it.toLong()] },
            )
        }
    }

    /** The layer [id] names, or null if the page has none. */
    public fun layer(id: LayerId): Layer? = layers().firstOrNull { it.id == id }

    /** Whether [slot] names a stroke or highlight of layer [layer], erased or not. */
    public fun layerContains(layer: LayerId, slot: Long): Boolean = rust { handle.layerContains(layer, slot.toULong()) }

    /** The stroke [slot] names, or null if it names none. */
    public fun stroke(slot: Long): Stroke? = rust { handle.stroke(slot.toULong()) }?.let(Stroke::of)

    /** The highlight [slot] names, or null if it names none. */
    public fun highlight(slot: Long): DrawnHighlight? = rust { handle.highlight(slot.toULong()) }?.let { found ->
        DrawnHighlight(found.slot.toLong(), found.id, found.highlight.public())
    }

    /** The typed text, or null if the page has none. */
    public fun text(): Text? = rust { handle.text() }?.let { text ->
        Text(
            text = text.text,
            x = text.x,
            y = text.y,
            width = text.width,
            widthSetting = text.widthSetting?.toInt()?.let(::TextWidth),
            formats = text.formats.map { FormatMark(it.offset.toInt(), InlineFormat(it.code.toInt())) },
            paragraphs = text.paragraphs.map { Paragraph(it.start.toInt(), it.style?.toInt()?.let(::ParagraphStyle)) },
        )
    }

    override fun toString(): String = "${this::class.simpleName}($version)"
}

/**
 * A `.rm` page of its own, held by nothing.
 *
 * [read] reads a page of version 3, 5 or 6, and [blank] makes one as a tablet would; a page
 * writes version 6 with [toBytes]. Its reads come from [PageView]. [editAs] edits it as an
 * install id the program keeps ([InstallId.mint] makes one); an edit the page refuses throws
 * and changes nothing. [merge] combines two copies of one page. A page held by a client is a
 * [cc.hafa.rmapikt.ClientPage], and one open in a library a [cc.hafa.rmapikt.library.OpenPage].
 *
 * A page holds its strokes in native memory, which the collector frees late since it does not
 * see its size. [close] (or `use`) frees it at once, as a cache should when it drops a page;
 * it is optional. Files, clients and libraries close the same way.
 *
 * ```
 * val page = Page.read(bytes)
 * page.editAs(install).drawingLayer().addStroke(NewStroke(Pen.FINELINER_2, Color.BLACK, points))
 * val merged = page.merge(Page.read(theirs))
 * write(merged.toBytes())
 * ```
 */
public class Page internal constructor(handle: FfiPage) :
    PageView(handle),
    AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /**
     * The calls that edit this page, made as [install], an id the caller keeps so a tablet
     * can tell its edits from others'.
     */
    public fun editAs(install: InstallId): PageEditor = PageEditor(handle, install)

    /**
     * Puts this page's edits on [other], a copy of the same page edited apart, and holds that:
     * the union of both, with the newer write of every value, and [other]'s authors in their
     * places.
     *
     * @throws MergeException when they disagree where no rule decides; the page is left as it
     *   was, so keep both rather than guess
     */
    public fun merge(other: PageView): Unit = rust { handle.merge(other.handle) }

    /** Reading and making a page. */
    public companion object {
        /**
         * Reads a `.rm` file. A version 6 page that is damaged still reads and writes back as
         * read, but shows nothing and refuses every edit; [damage] says why.
         *
         * @throws ReadException if the bytes are not a page the core reads
         */
        public fun read(bytes: ByteArray): Page = Page(rust { FfiPage.parse(bytes) })

        /**
         * An editable copy of a page held as blocks.
         *
         * @throws ReadException if their header is not a version 6 header
         */
        public fun fromBlocks(blocks: BlocksPage): Page = read(blocks.toBytes())

        /** A new page as a tablet of [model] writes it, with its paper size and first layer. */
        public fun blank(model: DeviceModel): Page = Page(FfiPage.blank(model.ffi()))
    }
}

/** The calls that edit a page, each an edit of its own that the page refuses whole or makes whole. */
public class PageEditor internal constructor(internal val handle: FfiPage, private val install: InstallId?) {
    /** The layer to draw on: the selected layer, else the first, else a first layer made here. */
    public fun drawingLayer(): LayerEditor = LayerEditor(handle, install, rust { handle.drawingLayer(install) })

    /** Adds a layer named [name] after the page's last one. */
    public fun addLayer(name: String): LayerEditor =
        LayerEditor(handle, install, rust { handle.addLayer(install, name) })

    /** The layer [id] names, to edit, or null if the page has none. */
    public fun layer(id: LayerId): LayerEditor? =
        if (rust { handle.hasLayer(id) }) LayerEditor(handle, install, id) else null

    /** The typed text, to edit, or null if the page has none. */
    public fun text(): TextEditor? =
        if (rust { handle.textOrCreate(install, null) }) TextEditor(handle, install) else null

    /**
     * The typed text, to edit, made empty first if the page has none, in the box a tablet
     * gives it: as wide as the page's recorded paper size, or the screen of [model] on a page
     * that records none.
     */
    public fun textOrCreate(model: DeviceModel): TextEditor {
        rust { handle.textOrCreate(install, model.ffi()) }
        return TextEditor(handle, install)
    }
}

/** The calls that edit one layer of a page. */
public class LayerEditor internal constructor(
    private val handle: FfiPage,
    private val install: InstallId?,
    /** The layer's id. */
    public val id: LayerId,
) {
    /** Draws [stroke] at [at], returning its slot. */
    public fun addStroke(stroke: NewStroke, at: At = At.End): Long = addStrokes(listOf(stroke), at).single()

    /**
     * Draws [strokes] in one call, the first at [at] and each after the one before,
     * returning their slots; if the page refuses one, none is drawn.
     */
    public fun addStrokes(strokes: List<NewStroke>, at: At = At.End): LongArray =
        rust { handle.addStrokes(install, id, at.ffi(), encodeStrokes(strokes)) }.map(ULong::toLong).toLongArray()

    /** Adds [highlight] at [at], returning its slot. */
    public fun addHighlight(highlight: Highlight, at: At = At.End): Long =
        rust { handle.addHighlight(install, id, at.ffi(), highlight.ffi()) }.toLong()

    /** Erases the strokes and highlights [slots] name, all or none. */
    public fun erase(slots: LongArray): Unit = rust { handle.erase(install, id, slots.map(Long::toULong)) }

    /** Renames the layer. */
    public fun rename(name: String): Unit = rust { handle.renameLayer(install, id, name) }

    /** Shows or hides the layer. */
    public fun setVisible(visible: Boolean): Unit = rust { handle.setLayerVisible(install, id, visible) }

    /** Makes the layer the page's selected layer, as a tablet does the one last drawn on. */
    public fun makeCurrent(): Unit = rust { handle.makeLayerCurrent(install, id) }
}

/**
 * The calls that edit a page's typed text. Offsets count UTF-16 code units, as a [String]'s
 * indices do, and a range runs from its start up to, not including, its end.
 */
public class TextEditor internal constructor(private val handle: FfiPage, private val install: InstallId?) {
    /** Inserts [text] at [offset], after an inline format there. */
    public fun insert(offset: Int, text: String): Unit = replace(offset, offset, text)

    /** Erases the characters from [start] to [end]. */
    public fun erase(start: Int, end: Int): Unit = replace(start, end, "")

    /** Replaces the characters from [start] to [end] with [text]. */
    public fun replace(start: Int, end: Int, text: String): Unit =
        rust { handle.replaceText(install, offset(start), offset(end), text) }

    /** Inserts [text] at [offset] in [format], as a tablet writes a word typed in it. */
    public fun insertFormatted(offset: Int, text: String, format: TextFormat): Unit = rust {
        val code = when (format) {
            TextFormat.BOLD -> FfiTextFormat.BOLD
            TextFormat.ITALIC -> FfiTextFormat.ITALIC
        }
        handle.insertFormatted(install, offset(offset), text, code)
    }

    /** Inserts one inline format code at [offset], after any there. */
    public fun insertFormat(offset: Int, format: InlineFormat): Unit =
        rust { handle.insertFormat(install, offset(offset), format.code.toUInt()) }

    /**
     * Sets the width setting, and the box to the width a tablet gives it.
     *
     * @throws IllegalArgumentException if the code is outside 0 to 255, which the file cannot store
     */
    public fun setWidth(width: TextWidth) {
        requireByte(width.code, "a text width code")
        rust { handle.setTextWidth(install, width.code.toUByte()) }
    }

    /**
     * Sets the style of the paragraph holding [offset].
     *
     * @throws IllegalArgumentException if the code is outside 0 to 255, which the file cannot store
     */
    public fun setParagraphStyle(offset: Int, style: ParagraphStyle) {
        requireByte(style.code, "a paragraph style code")
        rust { handle.setParagraphStyle(install, offset(offset), style.code.toUByte()) }
    }
}

internal fun Highlight.ffi(): FfiHighlight = FfiHighlight(
    color.code.toUInt(),
    colorRgba?.toUInt(),
    text,
    start?.toUInt(),
    length?.toUInt(),
    rectangles.map { FfiRectangle(it.x, it.y, it.width, it.height) },
)

internal fun FfiHighlight.public(): Highlight = Highlight(
    color = Color(color.toInt()),
    text = text,
    rectangles = rectangles.map { Rectangle(it.x, it.y, it.width, it.height) },
    start = start?.toLong(),
    length = length?.toLong(),
    colorRgba = colorRgba?.toInt(),
)
