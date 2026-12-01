package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.strokePoints
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** How many numbers a point is: x, y, speed, width, direction, pressure. */
public const val POINT_FIELDS: Int = 6

/** The name the tablet gives a page's first layer. */
public const val FIRST_LAYER_NAME: String = "Layer 1"

private const val SHORT_MASK = 0xffff
private const val BYTE_MASK = 0xff

/** The smallest rectangle holding a stroke's points. */
public data class Bounds(
    /** The least x. */
    val minX: Float,
    /** The least y. */
    val minY: Float,
    /** The greatest x. */
    val maxX: Float,
    /** The greatest y. */
    val maxY: Float,
)

/**
 * A rectangle a highlight covers, placed like a version 6
 * [FloatPoint][cc.hafa.rmapikt.files.page.blocks.FloatPoint]: x from the page's center line, y from its top.
 */
public data class Rectangle(
    /** The left edge. */
    val x: Double,
    /** The top edge. */
    val y: Double,
    /** The width. */
    val width: Double,
    /** The height. */
    val height: Double,
)

/** A page's size in device pixels; an `IllegalArgumentException` for a side outside 0 to 4294967295. */
public data class PaperSize(
    /** The width. */
    val width: Long,
    /** The height. */
    val height: Long,
) {
    init {
        requireU32(width, "a page's width")
        requireU32(height, "a page's height")
    }
}

/**
 * A highlight of underlying text, as read and as added; an `IllegalArgumentException` for a
 * [start] or [length] outside 0 to 4294967295.
 */
public data class Highlight(
    /** The color. */
    val color: Color,
    /** The highlighted text. */
    val text: String,
    /** Where it is drawn. */
    val rectangles: List<Rectangle>,
    /** The offset into the underlying text, if known. */
    val start: Long? = null,
    /** The length of the range, if known. */
    val length: Long? = null,
    /** The color as `0xAARRGGBB`. */
    val colorRgba: Int? = null,
) {
    init {
        requireU32(start, "a highlight's start")
        requireU32(length, "a highlight's length")
    }
}

/** A highlight of a page: what names it there, and the highlight. */
public data class DrawnHighlight(
    /** What names it for as long as the page is held. */
    val slot: Long,
    /** What names it in every copy of the page. */
    val id: DrawnId,
    /** The highlight. */
    val highlight: Highlight,
)

/**
 * A stroke of a page, its points as the page stores them, read when asked for.
 *
 * In the [PointEncoding.PACKED] encoding speed and width are whole numbers up to 65535, and
 * direction and pressure up to 255.
 */
@Suppress("LongParameterList", "TooManyFunctions")
public class Stroke internal constructor(
    /** What names it for as long as the page is held, to erase it or place an item after it. */
    public val slot: Long,
    /** What names it in every copy of the page. */
    public val id: DrawnId,
    /** The pen. */
    public val pen: Pen,
    /** The color. */
    public val color: Color,
    /** The color as `0xAARRGGBB`, for a highlighter. */
    public val colorRgba: Int?,
    /** The pen size it was drawn at, which scales its width. */
    public val thicknessScale: Double,
    /** How far along the stroke its first point lies. */
    public val startingLength: Float,
    /** How its points are stored. */
    public val encoding: PointEncoding,
    /** The smallest rectangle holding its points, if the page records one. */
    public val bounds: Bounds?,
    private val points: ByteBuffer,
    private val pointsAt: Int,
    /** How many points it has. */
    public val pointCount: Int,
) {
    private val packed = encoding == PointEncoding.PACKED

    private fun point(index: Int): Int {
        if (index !in 0 until pointCount) throw IndexOutOfBoundsException("point $index of $pointCount")
        return pointsAt + index * encoding.pointSize
    }

    /**
     * The horizontal position of point [index], from the page's center line, in the units of
     * [FloatPoint][cc.hafa.rmapikt.files.page.blocks.FloatPoint].
     */
    public fun x(index: Int): Float = points.getFloat(point(index))

    /**
     * The vertical position of point [index], from the page's top, in the units of
     * [FloatPoint][cc.hafa.rmapikt.files.page.blocks.FloatPoint].
     */
    public fun y(index: Int): Float = points.getFloat(point(index) + 4)

    /** The pen speed at point [index]. */
    public fun speed(index: Int): Float {
        val from = point(index)
        return if (packed) (points.getShort(from + 8).toInt() and SHORT_MASK).toFloat() else points.getFloat(from + 8)
    }

    /** The stroke width at point [index]. */
    public fun width(index: Int): Float {
        val from = point(index)
        return if (packed) (points.getShort(from + 10).toInt() and SHORT_MASK).toFloat() else points.getFloat(from + 16)
    }

    /** The pen direction at point [index]. */
    public fun direction(index: Int): Float {
        val from = point(index)
        return if (packed) (points.get(from + 12).toInt() and BYTE_MASK).toFloat() else points.getFloat(from + 12)
    }

    /** The pen pressure at point [index]. */
    public fun pressure(index: Int): Float {
        val from = point(index)
        return if (packed) (points.get(from + 13).toInt() and BYTE_MASK).toFloat() else points.getFloat(from + 20)
    }

    /**
     * Every point in order, decoded to the same units whichever the encoding or the page's
     * version; a new list each call.
     */
    public fun points(): List<StrokePoint> {
        val decoded = checkNotNull(strokePoints(pointBytes(), encoding == PointEncoding.FLOAT)) {
            "a stroke's points are a whole number of points"
        }
        return List(decoded.size / POINT_FIELDS) { index ->
            val from = index * POINT_FIELDS
            StrokePoint(
                decoded[from],
                decoded[from + 1],
                decoded[from + 2],
                decoded[from + 3],
                decoded[from + 4],
                decoded[from + 5],
            )
        }
    }

    /**
     * Every point in order as the page stores it, [POINT_FIELDS] numbers each: x, y, speed,
     * width, direction, pressure, as a [NewStroke] takes them; a new array each call.
     */
    public fun storedPoints(): FloatArray {
        val all = FloatArray(pointCount * POINT_FIELDS)
        for (index in 0 until pointCount) {
            val to = index * POINT_FIELDS
            all[to] = x(index)
            all[to + 1] = y(index)
            all[to + 2] = speed(index)
            all[to + 3] = width(index)
            all[to + 4] = direction(index)
            all[to + 5] = pressure(index)
        }
        return all
    }

    /** The points' bytes as the page stores them, in [encoding]; a new array each call. */
    public fun pointBytes(): ByteArray {
        val bytes = ByteArray(pointCount * encoding.pointSize)
        // Android's Buffer.position returns Buffer, which has no get.
        val view = points.duplicate()
        view.position(pointsAt)
        view.get(bytes)
        return bytes
    }

    override fun toString(): String = "Stroke($id, $pointCount points)"

    internal companion object {
        fun of(stroke: cc.hafa.rmapikt.ffi.FfiStroke): Stroke = Stroke(
            slot = stroke.slot.toLong(),
            id = stroke.id,
            pen = Pen(stroke.pen.toInt()),
            color = Color(stroke.color.toInt()),
            colorRgba = stroke.colorRgba?.toInt(),
            thicknessScale = stroke.thicknessScale,
            startingLength = stroke.startingLength,
            encoding = if (stroke.encoding.toInt() == 1) PointEncoding.FLOAT else PointEncoding.PACKED,
            bounds = stroke.bounds?.let { Bounds(it.minX, it.minY, it.maxX, it.maxY) },
            points = ByteBuffer.wrap(stroke.points).order(ByteOrder.LITTLE_ENDIAN),
            pointsAt = 0,
            pointCount = stroke.points.size / if (stroke.encoding.toInt() == 1) {
                PointEncoding.FLOAT.pointSize
            } else {
                PointEncoding.PACKED.pointSize
            },
        )
    }
}

/** A layer of a page, as it stood when it was read. */
public data class Layer(
    /** What names it in every copy of the page. */
    val id: LayerId,
    /** Its name. */
    val name: String,
    /** Whether it is shown. */
    val isVisible: Boolean,
    /** Whether it is the page's selected layer. */
    val isCurrent: Boolean,
    /** Its strokes, in drawing order. */
    val strokes: List<Stroke>,
    /** Its highlights, in order. */
    val highlights: List<DrawnHighlight>,
)

/** A paragraph of typed text: where it starts, in UTF-16 code units, and its style, if set. */
public data class Paragraph(
    /** Its start. */
    val start: Int,
    /** Its style. */
    val style: ParagraphStyle?,
)

/** A page's typed text, as it stood when it was read; offsets count UTF-16 code units, as a [String]'s indices do. */
public data class Text(
    /** The characters, paragraphs separated by newlines. */
    val text: String,
    /** The text box's left edge. */
    val x: Double,
    /** The text box's top edge. */
    val y: Double,
    /** The text box's width. */
    val width: Float,
    /** The width setting, if the page records one. */
    val widthSetting: TextWidth?,
    /** The inline formats, in order. */
    val formats: List<FormatMark>,
    /** The paragraphs, in order. */
    val paragraphs: List<Paragraph>,
)

/**
 * A stroke to draw, as the tablet would write it.
 *
 * [points] holds [POINT_FIELDS] numbers a point: x, y, speed, width, direction, pressure, in
 * the units [encoding] stores. [PointEncoding.PACKED], the tablet's own, keeps speed and
 * width as 16-bit integers and direction and pressure as bytes, each rounded toward zero and
 * held within its range.
 */
@Suppress("LongParameterList")
public class NewStroke(
    /** The pen. */
    public val pen: Pen,
    /** The color. */
    public val color: Color,
    /** The points. */
    public val points: FloatArray,
    /** The pen size it is drawn at. */
    public val thicknessScale: Double = 1.0,
    /** How far along the stroke its first point lies. */
    public val startingLength: Float = 0f,
    /** How to store the points. */
    public val encoding: PointEncoding = PointEncoding.PACKED,
    /** The color as `0xAARRGGBB`, which the tablet writes for highlighters. */
    public val colorRgba: Int? = null,
) {
    init {
        require(points.size % POINT_FIELDS == 0) {
            "${points.size} numbers are not a whole number of points of $POINT_FIELDS"
        }
    }
}

/** Where a new item goes in a layer. */
public sealed interface At {
    /** Before every item. */
    public data object Start : At

    /** After every item. */
    public data object End : At

    /** After the item [slot] names, erased or not. */
    public data class After(val slot: Long) : At
}
