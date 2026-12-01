package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.FfiOver
import cc.hafa.rmapikt.ffi.FfiPageGeometry
import cc.hafa.rmapikt.ffi.FfiRectangle
import cc.hafa.rmapikt.ffi.FfiTransform
import cc.hafa.rmapikt.files.Orientation
import cc.hafa.rmapikt.files.PageSize

/** What a page's strokes are drawn over, for [PageView.frame]. */
public sealed interface Over {
    /** A notebook page, the tablet's screen. */
    public data object Notebook : Over

    /** A page of a PDF or EPUB document, [width] by [height] PDF points. */
    public data class PdfPage(public val width: Float, public val height: Float) : Over
}

internal fun Over.ffi(): FfiOver = when (this) {
    Over.Notebook -> FfiOver.Notebook
    is Over.PdfPage -> FfiOver.PdfPage(width, height)
}

/**
 * A point of a stroke, in the same units whichever way the file encodes it; its place is in the
 * page's own coordinates, which [PageView.frame] maps onto the page as it is shown.
 */
public data class StrokePoint(
    /** Horizontal position, from the page's center line in version 6 and from its left edge before. */
    val x: Float,
    /** Vertical position, from the page's top. */
    val y: Float,
    /** Pen speed. */
    val speed: Float,
    /** Pen direction, in radians. */
    val direction: Float,
    /** The width the stroke is drawn at here, in the units of [x]. */
    val width: Float,
    /** Pen pressure, from 0 to 1. */
    val pressure: Float,
)

/**
 * A page's coordinates carried onto the page as it is shown, from [PageView.frame]: over a
 * notebook page the screen's pixels as the page stands, and over a document page its PDF points,
 * both from the top left corner.
 */
public class Transform internal constructor(private val handle: FfiTransform) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** A stroke point's or a `.rm` highlight's place, as `(x, y)`. */
    public fun point(x: Float, y: Float): Pair<Float, Float> = handle.point(x, y).let { it.x to it.y }

    /** A stroke's width, or any other length in the page's units. */
    public fun width(width: Float): Float = handle.width(width)

    /** A highlight rectangle of the page's own file. */
    public fun rectangle(rectangle: Rectangle): Bounds =
        handle.rectangle(rectangle.ffi()).let { Bounds(it.minX, it.minY, it.maxX, it.maxY) }

    /**
     * A rectangle of a `.highlights` file, such as a [cc.hafa.rmapikt.library.PageHighlight]'s
     * from one or [cc.hafa.rmapikt.files.HighlightRect.toRectangle], which counts from the left
     * edge of the page fitted to the screen, whatever the page's version.
     */
    public fun highlightRect(rectangle: Rectangle): Bounds =
        handle.highlightRect(rectangle.ffi()).let { Bounds(it.minX, it.minY, it.maxX, it.maxY) }
}

private fun Rectangle.ffi(): FfiRectangle = FfiRectangle(x, y, width, height)

/**
 * What places a page's points on the page as it is shown: its format version, the screen it was
 * drawn on, and how far down it is written.
 *
 * Get it from [PageView.geometry], or from [blank] for a page with no `.rm` file, such as one with
 * only highlights.
 */
public class PageGeometry internal constructor(private val handle: FfiPageGeometry) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The `.rm` format version the page is written in: 3, 5 or 6. */
    public val formatVersion: Int get() = handle.formatVersion().toInt()

    /**
     * The screen the page was drawn on, upright, in its pixels: the size it records, or the
     * reMarkable 2's for a page that records none.
     */
    public val screen: PaperSize get() = handle.screen().let { PaperSize(it.width.toLong(), it.height.toLong()) }

    /**
     * The page's size as a document standing [orientation] shows it, taller than the screen for a
     * version 6 page written further down than one screen, to lay its template out on.
     */
    public fun size(orientation: Orientation): PageSize {
        val size = handle.size(orientation.wire)
        return PageSize(size.width, size.height).scrolled(size.pageHeight)
    }

    /**
     * How the page's coordinates land on the page shown standing [orientation] over [over], as
     * [PageView.frame] says, or null over a document page whose size is not a finite number above 0.
     */
    public fun frame(orientation: Orientation, over: Over): Transform? =
        handle.frame(orientation.wire, over.ffi())?.let(::Transform)

    public companion object {
        /** The geometry of a page with no `.rm` file, as [Page.blank] of [model] has it. */
        public fun blank(model: DeviceModel): PageGeometry = PageGeometry(FfiPageGeometry.blank(model.ffi()))
    }
}
