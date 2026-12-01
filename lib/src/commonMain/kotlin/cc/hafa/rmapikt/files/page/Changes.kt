package cc.hafa.rmapikt.files.page

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val KIND_PAGE = 1
private const val FORMAT_VERSION = 3
private const val PREAMBLE = 8
private const val ABSENT = -1

private const val HEADER = 40
private const val STEP = 96
private const val STROKE = 96
private const val HIGHLIGHT = 80
private const val ITEM = 16
private const val FORMAT = 8
private const val RECTANGLE = 32
private const val RAW_ID = 25

private const val STROKE_HAS_RGBA = 1
private const val STROKE_HAS_BOUNDS = 2
private const val STROKE_ERASED = 4

private const val HIGHLIGHT_HAS_RGBA = 1
private const val HIGHLIGHT_HAS_START = 2
private const val HIGHLIGHT_HAS_LENGTH = 4
private const val HIGHLIGHT_ERASED = 8

private const val TWO_BITS = 3
private const val NO_BOOL = 2

/**
 * A buffer of kind 1 the core handed a page's changes over in, read by offset. The layout is
 * documented in `rmapi::views` of the Rust core; offsets and counts are `u32`s that a buffer
 * never comes near filling, so they are read as [Int].
 */
internal class ViewReader(val bytes: ByteArray) {
    val buffer: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    init {
        check(
            bytes.size >= PREAMBLE && bytes[0] == 'R'.code.toByte() && bytes[1] == 'M'.code.toByte() &&
                bytes[2].toInt() == KIND_PAGE,
        ) { "the core answered with another kind of buffer" }
        check(bytes[3].toInt() == FORMAT_VERSION) { "the core answered in format version ${bytes[3]}" }
    }

    fun u8(at: Int): Int = bytes[at].toInt() and 0xff

    fun u32(at: Int): Int = buffer.getInt(at)

    fun unsigned(at: Int): Long = u32(at).toUInt().toLong()

    fun u64(at: Int): Long = buffer.getLong(at)

    fun f32(at: Int): Float = buffer.getFloat(at)

    fun f64(at: Int): Double = buffer.getDouble(at)

    /** the text whose offset and length are at [at] */
    fun text(at: Int): String? {
        val offset = u32(at)
        return if (offset == ABSENT) null else String(bytes, offset, u32(at + 4), Charsets.UTF_8)
    }

    /** the offsets of the entries of the list whose offset is at [at], each [size] bytes */
    fun list(at: Int, size: Int): List<Int> {
        val offset = u32(at)
        return if (offset == ABSENT) emptyList() else List(u32(offset)) { offset + 4 + it * size }
    }

    /** the twenty-five bytes of the id at [at], or null for no id */
    fun id(at: Int): ByteArray? = if (u8(at + RAW_ID) == 0) null else bytes.copyOfRange(at, at + RAW_ID)

    fun layer(at: Int): LayerId = LayerId(checkNotNull(id(at)) { "a step names no layer" })
}

/** an optional bool from two bits: 0, 1, or 2 for none */
private fun optionalBool(bits: Int): Boolean? = if (bits == NO_BOOL) null else bits == 1

/** a list of views over a buffer, each made when it is asked for */
internal class ViewList<T>(override val size: Int, private val make: (Int) -> T) : AbstractList<T>(), RandomAccess {
    override fun get(index: Int): T {
        if (index !in 0 until size) throw IndexOutOfBoundsException("index $index of $size")
        return make(index)
    }
}

/** An inline format code of typed text at an [offset] counted in UTF-16 code units, as a [String]'s indices are. */
public data class FormatMark(
    /** The offset. */
    val offset: Int,
    /** The format. */
    val format: InlineFormat,
)

/** A page's typed text as a change shows it, all of it at once. */
public data class TextSnapshot(
    /** The characters, paragraphs separated by newlines. */
    val text: String,
    /** The inline formats, in order. */
    val formats: List<FormatMark>,
    /** Each paragraph's style, null where none is set. */
    val styles: List<ParagraphStyle?>,
    /** The text box's left edge. */
    val x: Double,
    /** The text box's top edge. */
    val y: Double,
    /** The text box's width. */
    val width: Float,
)

/** One thing a layer shows, in order. */
public sealed interface Shown {
    /** A layer or group nested in it. */
    public data class Node(val layer: LayerId) : Shown

    /** A stroke, null when a later step of the same changes erased it. */
    public data class Stroke(val slot: Long, val stroke: cc.hafa.rmapikt.files.page.Stroke?) : Shown

    /** A highlight, null when a later step of the same changes erased it. */
    public data class Highlight(val slot: Long, val highlight: DrawnHighlight?) : Shown

    /** A text item, whose value is not decoded. */
    public data class Text(val slot: Long) : Shown
}

/**
 * A change to what a page shows, the core's `PageChange`: a step to apply in order.
 *
 * An `index` counts the items its layer shows as they stand when the step is applied, and a
 * text offset counts UTF-16 code units, as a [String]'s indices do. A layer not seen before
 * starts with no items and no name.
 */
public sealed interface PageChange {
    /** Layer [node] is shown at [index] of [parent]. */
    public data class NodeAdd(val parent: LayerId, val index: Int, val node: LayerId) : PageChange

    /** A layer's name and whether it is shown, each null where it was not set. */
    public data class NodeSet(val node: LayerId, val label: String?, val visible: Boolean?) : PageChange

    /** A stroke is shown at [index] of [node]; [stroke] is null when a later step erased it. */
    public data class StrokeAdd(val node: LayerId, val index: Int, val slot: Long, val stroke: Stroke?) : PageChange

    /** A highlight is shown at [index] of [node]; [highlight] is null when a later step erased it. */
    public data class HighlightAdd(
        val node: LayerId,
        val index: Int,
        val slot: Long,
        val highlight: DrawnHighlight?,
    ) : PageChange

    /** A text item is shown at [index] of [node]. */
    public data class TextItemAdd(val node: LayerId, val index: Int, val slot: Long) : PageChange

    /** The item at [index] of [node] is no longer shown. */
    public data class ItemRemove(val node: LayerId, val index: Int) : PageChange

    /** Everything [node] shows, in order. */
    public data class NodeReset(val node: LayerId, val items: List<Shown>) : PageChange

    /**
     * [removed] code units of typed text from [start] are replaced by [inserted], with
     * [formats] at offsets into the text after.
     */
    public data class TextSplice(
        val start: Int,
        val removed: Int,
        val inserted: String,
        val formats: List<FormatMark>,
    ) : PageChange

    /** The typed text, all of it, or null when the page has none. */
    public data class TextReset(val text: TextSnapshot?) : PageChange

    /** The style of [paragraph], counted from 0, or null for none. */
    public data class ParagraphStyle(
        val paragraph: Int,
        val style: cc.hafa.rmapikt.files.page.ParagraphStyle?,
    ) : PageChange

    /** The page's own settings, each null where the page does not say. */
    public data class SceneInfo(
        /** The selected layer. */
        val currentLayer: LayerId?,
        /** Whether the template is shown. */
        val backgroundVisible: Boolean?,
        /** Whether the underlying document is shown. */
        val rootDocumentVisible: Boolean?,
        /** The page size in device pixels. */
        val paperSize: PaperSize?,
    ) : PageChange
}

/**
 * What a page shows differently since a version, as steps to apply in order; made by
 * [PageView.changesSince].
 *
 * It holds everything in one buffer, copied out of the core once, and each step, stroke and
 * point is read from it only when asked for.
 */
@Suppress("TooManyFunctions")
public class PageChanges internal constructor(bytes: ByteArray) {
    private val reader = ViewReader(bytes)
    private val stepCount = reader.u32(24)

    /** The page version these bring a reader to, to pass to the next [PageView.changesSince]. */
    public val version: PageVersion = PageVersion(reader.u32(16), reader.u64(8))

    /** Whether to forget everything shown before applying them: they then show the whole page from nothing. */
    public val isReset: Boolean = reader.u8(20) == 1

    /** Every stroke the steps show, in the order first shown, null where a later step erased it. */
    public val strokes: List<Stroke?>

    /** Every highlight the steps show, in the order first shown, null where a later step erased it. */
    public val highlights: List<DrawnHighlight?>

    private val strokeSlots: (Int) -> Long
    private val highlightSlots: (Int) -> Long

    init {
        val strokesAt = HEADER + stepCount * STEP
        val strokeCount = reader.u32(28)
        strokeSlots = { reader.u64(strokesAt + it * STROKE) }
        strokes = ViewList(strokeCount) { stroke(strokesAt + it * STROKE) }
        val highlightsAt = strokesAt + strokeCount * STROKE
        highlightSlots = { reader.u64(highlightsAt + it * HIGHLIGHT) }
        highlights = ViewList(reader.u32(32)) { highlight(highlightsAt + it * HIGHLIGHT) }
    }

    /** The steps, in the order to apply them, leaving out any this version of the format cannot say. */
    public val steps: List<PageChange> by lazy {
        (0 until stepCount).mapNotNull { step(HEADER + it * STEP) }
    }

    /** Whether there is nothing to apply. */
    public val isEmpty: Boolean get() = stepCount == 0 && !isReset

    /** the slot of stroke [index], erased or not */
    internal fun strokeSlot(index: Int): Long = strokeSlots(index)

    /** the slot of highlight [index], erased or not */
    internal fun highlightSlot(index: Int): Long = highlightSlots(index)

    /** the strokes shown with their slots, the erased left out */
    internal fun strokesBySlot(): Map<Long, Stroke> =
        (0 until strokes.size).mapNotNull { index -> strokes[index] }.associateBy(Stroke::slot)

    /** the highlights shown with their slots, the erased left out */
    internal fun highlightsBySlot(): Map<Long, DrawnHighlight> =
        (0 until highlights.size).mapNotNull { index -> highlights[index] }.associateBy(DrawnHighlight::slot)

    private fun stroke(at: Int): Stroke? {
        val flags = reader.u8(at + 32)
        return if (flags and STROKE_ERASED != 0) {
            null
        } else {
            Stroke(
                slot = reader.u64(at),
                id = DrawnId(checkNotNull(reader.id(at + 64)) { "a stroke has no id" }),
                pen = Pen(reader.u32(at + 8)),
                color = Color(reader.u32(at + 12)),
                colorRgba = if (flags and STROKE_HAS_RGBA != 0) reader.u32(at + 16) else null,
                thicknessScale = reader.f64(at + 24),
                startingLength = reader.f32(at + 20),
                encoding = if (reader.u8(at + 33) == 1) PointEncoding.FLOAT else PointEncoding.PACKED,
                bounds = if (flags and STROKE_HAS_BOUNDS != 0) {
                    Bounds(reader.f32(at + 44), reader.f32(at + 48), reader.f32(at + 52), reader.f32(at + 56))
                } else {
                    null
                },
                points = reader.buffer,
                pointsAt = reader.u32(at + 40),
                pointCount = reader.u32(at + 36),
            )
        }
    }

    private fun highlight(at: Int): DrawnHighlight? {
        val flags = reader.u8(at + 24)
        return if (flags and HIGHLIGHT_ERASED != 0) {
            null
        } else {
            val rectanglesAt = reader.u32(at + 40)
            val rectangles = List(reader.u32(at + 28)) { index ->
                val from = rectanglesAt + index * RECTANGLE
                Rectangle(reader.f64(from), reader.f64(from + 8), reader.f64(from + 16), reader.f64(from + 24))
            }
            DrawnHighlight(
                slot = reader.u64(at),
                id = DrawnId(checkNotNull(reader.id(at + 48)) { "a highlight has no id" }),
                highlight = Highlight(
                    color = Color(reader.u32(at + 8)),
                    text = reader.text(at + 32).orEmpty(),
                    rectangles = rectangles,
                    start = if (flags and HIGHLIGHT_HAS_START != 0) reader.unsigned(at + 16) else null,
                    length = if (flags and HIGHLIGHT_HAS_LENGTH != 0) reader.unsigned(at + 20) else null,
                    colorRgba = if (flags and HIGHLIGHT_HAS_RGBA != 0) reader.u32(at + 12) else null,
                ),
            )
        }
    }

    private fun formats(at: Int): List<FormatMark> =
        reader.list(at, FORMAT).map { FormatMark(reader.u32(it), InlineFormat(reader.u32(it + 4))) }

    private fun style(at: Int): cc.hafa.rmapikt.files.page.ParagraphStyle? {
        val code = reader.u32(at)
        return if (code == ABSENT) null else ParagraphStyle(code)
    }

    private fun textSnapshot(at: Int): TextSnapshot = TextSnapshot(
        text = reader.text(at + 24).orEmpty(),
        formats = formats(at + 20),
        styles = reader.list(at + 32, 4).map(::style),
        x = reader.f64(at),
        y = reader.f64(at + 8),
        width = reader.f32(at + 16),
    )

    private fun item(at: Int): Shown {
        val value = reader.u32(at + 4)
        return when (reader.u8(at)) {
            1 -> Shown.Node(reader.layer(value))
            2 -> Shown.Stroke(strokeSlots(value), strokes[value])
            3 -> Shown.Highlight(highlightSlots(value), highlights[value])
            else -> Shown.Text(reader.u64(at + 8))
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun step(at: Int): PageChange? {
        val flags = reader.u8(at + 1)
        val index = reader.u32(at + 4)
        val first = reader.u32(at + 80)
        return when (reader.u8(at)) {
            1 -> PageChange.NodeAdd(reader.layer(at + 8), index, reader.layer(at + 40))
            2 -> PageChange.NodeSet(reader.layer(at + 8), reader.text(at + 80), optionalBool(flags and TWO_BITS))
            3 -> PageChange.StrokeAdd(reader.layer(at + 8), index, strokeSlots(first), strokes[first])
            4 -> PageChange.HighlightAdd(reader.layer(at + 8), index, highlightSlots(first), highlights[first])
            5 -> PageChange.TextItemAdd(reader.layer(at + 8), index, reader.u64(at + 72))
            6 -> PageChange.ItemRemove(reader.layer(at + 8), index)
            7 -> PageChange.NodeReset(reader.layer(at + 8), reader.list(at + 80, ITEM).map(::item))
            8 -> PageChange.TextSplice(index, first, reader.text(at + 84).orEmpty(), formats(at + 92))
            9 -> PageChange.TextReset(if (flags == 1) textSnapshot(first) else null)
            10 -> PageChange.ParagraphStyle(index, style(at + 80))
            11 -> PageChange.SceneInfo(
                currentLayer = reader.id(at + 40)?.let(::LayerId),
                backgroundVisible = optionalBool(flags and TWO_BITS),
                rootDocumentVisible = optionalBool((flags shr 2) and TWO_BITS),
                paperSize = if (reader.u32(at + 88) == 1) {
                    PaperSize(reader.unsigned(at + 80), reader.unsigned(at + 84))
                } else {
                    null
                },
            )
            else -> null
        }
    }
}
