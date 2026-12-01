package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ffi.FfiPageTemplate
import cc.hafa.rmapikt.ffi.FfiPaper
import cc.hafa.rmapikt.ffi.ViewBuffer
import cc.hafa.rmapikt.ffi.builtInPageName
import cc.hafa.rmapikt.ffi.pageTemplate

private const val KIND_TEMPLATE = 5
private const val HEADER = 32
private const val MARK = 32
private const val SHAPE = 1
private const val TEXT = 2
private const val STROKED = 1
private const val FILLED = 2
private const val BOLD = 1
private const val FLOAT_BYTES = 4

/**
 * One of the tablet's papers, which rmapi has its own version of and [Template.builtIn] gives.
 *
 * The `Landscape` ones, named `LS ` then the paper, are the tablet's papers for a landscape notebook's pages.
 */
public enum class Paper(internal val ffi: FfiPaper) {
    /** Nothing drawn. */
    Blank(FfiPaper.BLANK),

    /** An isometric grid: lines at 30 degrees each way, and upright through their crossings. */
    Isometric(FfiPaper.ISOMETRIC),

    /** Music staves of five lines, 107 pixels high. */
    Notes(FfiPaper.NOTES),

    /** Two-point perspective: lines from a vanishing point at each side, over level rules. */
    Perspective1(FfiPaper.PERSPECTIVE1),

    /** One-point perspective: rectangles nested toward the middle, and lines out from it. */
    Perspective2(FfiPaper.PERSPECTIVE2),

    /** Eight framed bass tab staves of four lines. */
    BassTab(FfiPaper.BASS_TAB),

    /** Calligraphy guides: bands of rules 48 pixels apart, all but one dashed, crossed by slanted lines. */
    CalligraphyLarge(FfiPaper.CALLIGRAPHY_LARGE),

    /** Calligraphy guides: bands of rules 40.2 pixels apart, all but one dashed, crossed by slanted lines. */
    CalligraphyMedium(FfiPaper.CALLIGRAPHY_MEDIUM),

    /** A box at the start of each rule, under a heading marked Deadline. */
    Checklist(FfiPaper.CHECKLIST),

    /** Cornell notes: rules 76.4 pixels apart beside a cue column, over a space for a summary. */
    Cornell(FfiPaper.CORNELL),

    /** A day planner: a Day heading, a date, and rules 116.5 pixels apart beside a time column. */
    Day(FfiPaper.DAY),

    /** Small square dots 78 pixels apart. */
    DotsLarge(FfiPaper.DOTS_LARGE),

    /** Small square dots 42.5 pixels apart. */
    DotsSmall(FfiPaper.DOTS_SMALL),

    /** Small square dots 42.5 pixels apart on the lower half of the page. */
    DotsSmallBottom(FfiPaper.DOTS_SMALL_BOTTOM),

    /** Small square dots 42.5 pixels apart on the upper half of the page. */
    DotsSmallTop(FfiPaper.DOTS_SMALL_TOP),

    /** Storyboard frames two across, each over five rules. */
    FourStoryboards(FfiPaper.FOUR_STORYBOARDS),

    /** Squares of 78.3 pixels on the lower half of the page. */
    GridBottom(FfiPaper.GRID_BOTTOM),

    /** Squares of 104 pixels. */
    GridLarge(FfiPaper.GRID_LARGE),

    /** Squares of 104 pixels, right of a blank margin. */
    GridMarginLarge(FfiPaper.GRID_MARGIN_LARGE),

    /** Squares of 78.3 pixels, right of a blank margin. */
    GridMarginMedium(FfiPaper.GRID_MARGIN_MEDIUM),

    /** Squares of 78.3 pixels. */
    GridMedium(FfiPaper.GRID_MEDIUM),

    /** Squares of 52 pixels. */
    GridSmall(FfiPaper.GRID_SMALL),

    /** Squares of 78.3 pixels on the upper half of the page. */
    GridTop(FfiPaper.GRID_TOP),

    /** Guitar chord boxes, four across. */
    GuitarChords(FfiPaper.GUITAR_CHORDS),

    /** Six framed guitar tab staves of six lines. */
    GuitarTab(FfiPaper.GUITAR_TAB),

    /** Hexagons with sides of 64.8 pixels. */
    HexagonLarge(FfiPaper.HEXAGON_LARGE),

    /** Hexagons with sides of 50.6 pixels. */
    HexagonMedium(FfiPaper.HEXAGON_MEDIUM),

    /** Hexagons with sides of 25.3 pixels. */
    HexagonSmall(FfiPaper.HEXAGON_SMALL),

    /** Rules 78.7 pixels apart on the lower half of the page. */
    LinedBottom(FfiPaper.LINED_BOTTOM),

    /** A rule for a heading, then rules 78.7 pixels apart. */
    LinedHeading(FfiPaper.LINED_HEADING),

    /** Rules 78.7 pixels apart on the upper half of the page. */
    LinedTop(FfiPaper.LINED_TOP),

    /** Rules 97 pixels apart, with a space above. */
    LinesLarge(FfiPaper.LINES_LARGE),

    /** Rules 78.7 pixels apart, with a space above. */
    LinesMedium(FfiPaper.LINES_MEDIUM),

    /** Rules 52 pixels apart. */
    LinesSmall(FfiPaper.LINES_SMALL),

    /** Rules 97 pixels apart, with a margin line. */
    MarginLarge(FfiPaper.MARGIN_LARGE),

    /** Rules 78.7 pixels apart, with a margin line. */
    MarginMedium(FfiPaper.MARGIN_MEDIUM),

    /** Rules 52 pixels apart, with a margin line. */
    MarginSmall(FfiPaper.MARGIN_SMALL),

    /** Large storyboard frames one across, each over six rules. */
    OneStoryboard(FfiPaper.ONE_STORYBOARD),

    /** Four piano grand staves, two staves of five lines joined by a brace. */
    PianoSheetLarge(FfiPaper.PIANO_SHEET_LARGE),

    /** Five piano grand staves, two staves of five lines joined by a brace. */
    PianoSheetMedium(FfiPaper.PIANO_SHEET_MEDIUM),

    /** Six piano grand staves, two staves of five lines joined by a brace. */
    PianoSheetSmall(FfiPaper.PIANO_SHEET_SMALL),

    /** Storyboard frames one across, each over five rules. */
    TwoStoryboards(FfiPaper.TWO_STORYBOARDS),

    /** US college ruled: rules 62 pixels apart, with a double margin line. */
    UsCollege(FfiPaper.US_COLLEGE),

    /** US legal ruled: rules 56.5 pixels apart, with a double margin line. */
    UsLegal(FfiPaper.US_LEGAL),

    /** A week planner: a column for each day, Monday to Sunday, under a Week heading. */
    Week(FfiPaper.WEEK),

    /** A week planner: a box per day, Monday to Thursday two to a row, then Friday to Sunday. */
    Week2(FfiPaper.WEEK2),

    /** A week planner: a column for each day, Sunday to Saturday, under a Week heading. */
    WeekUs(FfiPaper.WEEK_US),

    /** Calligraphy guides: bands of rules 48 pixels apart, all but one dashed, crossed by slanted lines. */
    LandscapeCalligraphyLarge(FfiPaper.LANDSCAPE_CALLIGRAPHY_LARGE),

    /** Calligraphy guides: bands of rules 40.6 pixels apart, all but one dashed, crossed by slanted lines. */
    LandscapeCalligraphyMedium(FfiPaper.LANDSCAPE_CALLIGRAPHY_MEDIUM),

    /** A box at the start of each rule, under a heading marked Deadline. */
    LandscapeChecklist(FfiPaper.LANDSCAPE_CHECKLIST),

    /** A box at the start of each rule, in two columns, under a heading marked Deadline. */
    LandscapeChecklistDouble(FfiPaper.LANDSCAPE_CHECKLIST_DOUBLE),

    /** A day planner: a Day heading, a date, and rules 116.5 pixels apart beside a time column. */
    LandscapeDayPlanner(FfiPaper.LANDSCAPE_DAY_PLANNER),

    /** Small square dots 42.5 pixels apart on the lower half of the page. */
    LandscapeDotsBottom(FfiPaper.LANDSCAPE_DOTS_BOTTOM),

    /** Small square dots 42.5 pixels apart on the upper half of the page. */
    LandscapeDotsTop(FfiPaper.LANDSCAPE_DOTS_TOP),

    /** Storyboard frames two across, each over three rules. */
    LandscapeFourStoryboards(FfiPaper.LANDSCAPE_FOUR_STORYBOARDS),

    /** Squares of 78.3 pixels on the lower half of the page. */
    LandscapeGridBottom(FfiPaper.LANDSCAPE_GRID_BOTTOM),

    /** Squares of 104 pixels, right of a blank margin. */
    LandscapeGridMarginLarge(FfiPaper.LANDSCAPE_GRID_MARGIN_LARGE),

    /** Squares of 78.3 pixels, right of a blank margin. */
    LandscapeGridMarginMedium(FfiPaper.LANDSCAPE_GRID_MARGIN_MEDIUM),

    /** Squares of 78.3 pixels on the upper half of the page. */
    LandscapeGridTop(FfiPaper.LANDSCAPE_GRID_TOP),

    /** Rules 78.7 pixels apart on the lower half of the page. */
    LandscapeLinesBottom(FfiPaper.LANDSCAPE_LINES_BOTTOM),

    /** Rules 78.7 pixels apart, with a space above. */
    LandscapeLinesMedium(FfiPaper.LANDSCAPE_LINES_MEDIUM),

    /** Rules 52 pixels apart. */
    LandscapeLinesSmall(FfiPaper.LANDSCAPE_LINES_SMALL),

    /** Rules 78.7 pixels apart on the upper half of the page. */
    LandscapeLinesTop(FfiPaper.LANDSCAPE_LINES_TOP),

    /** Rules 78.7 pixels apart, with a margin line. */
    LandscapeMarginMedium(FfiPaper.LANDSCAPE_MARGIN_MEDIUM),

    /** Rules 52 pixels apart, with a margin line. */
    LandscapeMarginSmall(FfiPaper.LANDSCAPE_MARGIN_SMALL),

    /** A wide storyboard frame over rules. */
    LandscapeOneStoryboard(FfiPaper.LANDSCAPE_ONE_STORYBOARD),

    /** A tall storyboard frame beside rules. */
    LandscapeOneStoryboard2(FfiPaper.LANDSCAPE_ONE_STORYBOARD2),

    /** Three piano grand staves, two staves of five lines 27 pixels apart joined by a brace. */
    LandscapePianoSheetLarge(FfiPaper.LANDSCAPE_PIANO_SHEET_LARGE),

    /** Three piano grand staves, two staves of five lines 22 pixels apart joined by a brace. */
    LandscapePianoSheetMedium(FfiPaper.LANDSCAPE_PIANO_SHEET_MEDIUM),

    /** Four piano grand staves, two staves of five lines 18 pixels apart joined by a brace. */
    LandscapePianoSheetSmall(FfiPaper.LANDSCAPE_PIANO_SHEET_SMALL),

    /** Storyboard frames two across, each over eight rules. */
    LandscapeTwoStoryboards(FfiPaper.LANDSCAPE_TWO_STORYBOARDS),

    /** A week planner: a column for each day, Monday to Sunday, under a Week heading. */
    LandscapeWeek(FfiPaper.LANDSCAPE_WEEK),

    /** A week planner: a column for each day, Sunday to Saturday, under a Week heading. */
    LandscapeWeekUs(FfiPaper.LANDSCAPE_WEEK_US),
    ;

    /** The name a page gives this paper by, as the tablet writes it. */
    public fun pageName(): String = builtInPageName(ffi)

    internal companion object {
        fun of(paper: FfiPaper): Paper = entries.first { it.ffi == paper }
    }
}

/** The template a page names in its `.content`. */
public sealed class PageTemplate {
    /** One of the tablet's own papers, which [Template.builtIn] gives rmapi's version of. */
    public data class BuiltIn(val paper: Paper) : PageTemplate() {
        /** The name a page gives it by, [Paper.pageName]. */
        override fun toString(): String = paper.pageName()
    }

    /** Template item [id] of the account, named with `:l` when [landscape] and `:p` when not. */
    public data class Account(val id: ItemId, val landscape: Boolean) : PageTemplate() {
        /** The name a page gives it by, `<id>:l` or `<id>:p`. */
        override fun toString(): String = "$id:${if (landscape) 'l' else 'p'}"
    }

    /**
     * A template the tablet holds that rmapi has no version of, such as a paper of other firmware
     * or one put on the tablet by hand, by the [name] the page gives it; it draws nothing here.
     * [parse] gives one for any name it reads no other way; an [IllegalArgumentException] for a
     * name it reads as another template, or for one with spaces around it.
     */
    public data class OnTablet(val name: String) : PageTemplate() {
        init {
            val read = pageTemplate(name)
            require(read is FfiPageTemplate.OnTablet && read.name == name) {
                "not a template only the tablet has: $name"
            }
        }

        /** The name a page gives it by, [name]. */
        override fun toString(): String = name
    }

    internal fun ffi(): FfiPageTemplate = when (this) {
        is BuiltIn -> FfiPageTemplate.BuiltIn(paper.ffi)
        is Account -> FfiPageTemplate.Account(id, landscape)
        is OnTablet -> FfiPageTemplate.OnTablet(name)
    }

    /** Reading the name a page gives its template by. */
    public companion object {
        /**
         * The template a page's `template` names, or null for an empty name or a `:p` or `:l` name
         * whose id does not read.
         *
         * `<id>:p` and `<id>:l` name a template item of the account. One of the tablet's papers is
         * named as [Paper.pageName] gives it, such as `P Lines small`, `P Dots S`, `Isometric` or
         * `LS Week`; case and spacing are forgiven. Any other name is an [OnTablet].
         */
        public fun parse(name: String): PageTemplate? = pageTemplate(name)?.public()
    }
}

internal fun FfiPageTemplate.public(): PageTemplate = when (this) {
    is FfiPageTemplate.BuiltIn -> PageTemplate.BuiltIn(Paper.of(paper))
    is FfiPageTemplate.Account -> PageTemplate.Account(id, landscape)
    is FfiPageTemplate.OnTablet -> PageTemplate.OnTablet(name)
}

/** A step of a shape's path, in the drawing's pixels. */
public sealed class PathStep {
    /** Move to [x], [y]. */
    public data class MoveTo(val x: Float, val y: Float) : PathStep()

    /** A line to [x], [y]. */
    public data class LineTo(val x: Float, val y: Float) : PathStep()

    /** A cubic curve to [x], [y], pulled toward [x1], [y1] and then [x2], [y2]. */
    public data class CubicTo(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val x: Float,
        val y: Float,
    ) : PathStep()

    /** A line back to where the path last moved to. */
    public data object Close : PathStep()
}

/** A mark a template draws. Colors are `0xAARRGGBB`, as Android's are. */
public sealed class TemplateMark {
    /**
     * A path, stroked [strokeWidth] wide in [stroke] and filled with [fill], each null for none.
     *
     * The tablet strokes it with square (projecting) caps and bevel joins, and a [strokeWidth] of 0
     * is the thinnest line the screen can draw.
     *
     * [dash] holds the lengths of the stroke's dashes and of the gaps between them, in turn, from
     * the start of each piece, repeated along it, and is empty for a solid stroke. A list of odd
     * length repeats with dashes and gaps swapped, as in a PDF or SVG; on Android, a
     * `DashPathEffect` wants it doubled to an even length first. When not empty, its lengths add
     * up to at least half a pixel.
     */
    public data class Shape(
        val steps: List<PathStep>,
        val dash: List<Float>,
        val strokeWidth: Float,
        val stroke: Int?,
        val fill: Int?,
    ) : TemplateMark()

    /**
     * [text] set at [fontSize] pixels to the em in [color], its baseline starting at [x], [y].
     *
     * The tablet sets it in reMarkable Sans; draw it in IBM Plex Sans, which is near it, bold
     * where [bold] is set.
     */
    public data class Text(
        val text: String,
        val x: Float,
        val y: Float,
        val fontSize: Float,
        val bold: Boolean,
        val color: Int,
    ) : TemplateMark()
}

/**
 * The size of a page to lay a template out on, in pixels: its screen [width] by [height] as the
 * page stands, and how tall it has grown by being scrolled down, [pageHeight].
 *
 * `PageSize(width, height)` is a page the screen's size, and [scrolled] one grown taller. Both
 * refuse a size no page could have, so [Template.layout] is only ever given a real one.
 *
 * ```kotlin
 * val drawing = Template.builtIn(Paper.LinesSmall).layout(PageSize(1404f, 1872f).scrolled(2400f))
 * ```
 *
 * @throws IllegalArgumentException if [width] or [height] is not a finite number above 0
 */
public class PageSize(public val width: Float, public val height: Float) {
    /** The page's height, the screen's or more once it is scrolled down. */
    public var pageHeight: Float = height
        private set

    init {
        require(width.isFinite() && width > 0f && height.isFinite() && height > 0f) {
            "a page's width and height must be finite numbers above 0, not $width by $height"
        }
    }

    /**
     * This page grown [pageHeight] tall by being scrolled down, its screen the same; throws
     * [IllegalArgumentException] if [pageHeight] is not finite or is less than the screen's
     * [height], since a page is never shorter than its screen.
     */
    public fun scrolled(pageHeight: Float): PageSize {
        require(pageHeight.isFinite() && pageHeight >= height) {
            "a scrolled page must be at least its screen's $height tall, not $pageHeight"
        }
        return PageSize(width, height).also { it.pageHeight = pageHeight }
    }

    override fun equals(other: Any?): Boolean =
        other is PageSize && width == other.width && height == other.height && pageHeight == other.pageHeight

    override fun hashCode(): Int = (width.hashCode() * 31 + height.hashCode()) * 31 + pageHeight.hashCode()

    override fun toString(): String = "PageSize(width=$width, height=$height, pageHeight=$pageHeight)"
}

/**
 * What a template draws on one page, [width] by [height] in the page's pixels as the page stands,
 * its [marks] in the order to draw them.
 */
public data class TemplateDrawing(
    val width: Float,
    val height: Float,
    val marks: List<TemplateMark>,
)

private class DrawingBuffer(bytes: ByteArray) : ViewBuffer(bytes, KIND_TEMPLATE, HEADER) {
    val stepsAt = HEADER + MARK * u32(20)
    val coordinatesAt = u32(28)

    fun mark(at: Int): TemplateMark {
        val flags = u8(at + 1)
        return when (u8(at)) {
            SHAPE -> shape(at, flags)
            TEXT -> TemplateMark.Text(
                text(at + 16).orEmpty(),
                f32(at + 24),
                f32(at + 28),
                f32(at + 12),
                flags and BOLD != 0,
                u32(at + 4),
            )
            else -> error("a mark is of type ${u8(at)}")
        }
    }

    private fun shape(at: Int, flags: Int): TemplateMark.Shape {
        val first = u32(at + 16)
        var coordinate = coordinatesAt + FLOAT_BYTES * u32(at + 24)
        fun next(): Float = f32(coordinate).also { coordinate += FLOAT_BYTES }
        val steps = List(u32(at + 20)) { index ->
            when (val letter = u8(stepsAt + first + index).toChar()) {
                'M' -> PathStep.MoveTo(next(), next())
                'L' -> PathStep.LineTo(next(), next())
                'C' -> PathStep.CubicTo(next(), next(), next(), next(), next(), next())
                'Z' -> PathStep.Close
                else -> error("a step is $letter")
            }
        }
        return TemplateMark.Shape(
            steps,
            List(u32(at + 28)) { next() },
            f32(at + 12),
            if (flags and STROKED != 0) u32(at + 4) else null,
            if (flags and FILLED != 0) u32(at + 8) else null,
        )
    }
}

/** the drawing in a template buffer */
internal fun readDrawing(bytes: ByteArray): TemplateDrawing {
    val buffer = DrawingBuffer(bytes)
    return TemplateDrawing(
        buffer.f32(8),
        buffer.f32(12),
        List(buffer.u32(20)) { buffer.mark(HEADER + MARK * it) },
    )
}
