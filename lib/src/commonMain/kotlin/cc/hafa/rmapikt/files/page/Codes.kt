package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.FfiDeviceModel
import cc.hafa.rmapikt.ffi.colorDisplayRgb
import cc.hafa.rmapikt.ffi.deviceScreen

/** A tool a stroke is drawn with, whichever of its [Pen] codes names it. */
public enum class Tool {
    /** A paintbrush. */
    BRUSH,

    /** A pencil. */
    PENCIL,

    /** A ballpoint pen. */
    BALLPOINT,

    /** A marker. */
    MARKER,

    /** A fineliner. */
    FINELINER,

    /** A highlighter. */
    HIGHLIGHTER,

    /** The eraser. */
    ERASER,

    /** A mechanical pencil. */
    MECHANICAL_PENCIL,

    /** The area eraser. */
    ERASE_AREA,

    /** A calligraphy pen. */
    CALLIGRAPHY,

    /** A shader. */
    SHADER,
    ;

    /** Whether it is one of the erasers, whose strokes are not drawn. */
    public val isEraser: Boolean get() = this == ERASER || this == ERASE_AREA

    /** Whether it is the highlighter, drawn see-through under the ink. */
    public val isHighlighter: Boolean get() = this == HIGHLIGHTER
}

/** The pen code a stroke was drawn with, as the page stores it; any code reads, known or not. */
@JvmInline
public value class Pen(public val code: Int) {
    /** The tool the code names, or null for a code not known. */
    public val tool: Tool?
        get() = when (this) {
            BRUSH, BRUSH_2 -> Tool.BRUSH
            PENCIL, PENCIL_2 -> Tool.PENCIL
            BALLPOINT, BALLPOINT_2 -> Tool.BALLPOINT
            MARKER, MARKER_2 -> Tool.MARKER
            FINELINER, FINELINER_2 -> Tool.FINELINER
            HIGHLIGHTER, HIGHLIGHTER_2 -> Tool.HIGHLIGHTER
            ERASER -> Tool.ERASER
            MECHANICAL_PENCIL, MECHANICAL_PENCIL_2 -> Tool.MECHANICAL_PENCIL
            ERASE_AREA -> Tool.ERASE_AREA
            CALLIGRAPHY -> Tool.CALLIGRAPHY
            SHADER -> Tool.SHADER
            else -> null
        }

    /** The known pen codes, where one ending in `_2` is a later code for the same tool. */
    public companion object {
        /** A paintbrush. */
        public val BRUSH: Pen = Pen(0)

        /** A pencil. */
        public val PENCIL: Pen = Pen(1)

        /** A ballpoint pen. */
        public val BALLPOINT: Pen = Pen(2)

        /** A marker. */
        public val MARKER: Pen = Pen(3)

        /** A fineliner. */
        public val FINELINER: Pen = Pen(4)

        /** A highlighter. */
        public val HIGHLIGHTER: Pen = Pen(5)

        /** The eraser. */
        public val ERASER: Pen = Pen(6)

        /** A mechanical pencil. */
        public val MECHANICAL_PENCIL: Pen = Pen(7)

        /** The area eraser. */
        public val ERASE_AREA: Pen = Pen(8)

        /** A paintbrush, later code. */
        public val BRUSH_2: Pen = Pen(12)

        /** A mechanical pencil, later code. */
        public val MECHANICAL_PENCIL_2: Pen = Pen(13)

        /** A pencil, later code. */
        public val PENCIL_2: Pen = Pen(14)

        /** A ballpoint pen, later code. */
        public val BALLPOINT_2: Pen = Pen(15)

        /** A marker, later code. */
        public val MARKER_2: Pen = Pen(16)

        /** A fineliner, later code. */
        public val FINELINER_2: Pen = Pen(17)

        /** A highlighter, later code. */
        public val HIGHLIGHTER_2: Pen = Pen(18)

        /** A calligraphy pen. */
        public val CALLIGRAPHY: Pen = Pen(21)

        /** A shader. */
        public val SHADER: Pen = Pen(23)
    }
}

/** The color code a stroke or highlight was drawn in, as the page stores it; any code reads. */
@JvmInline
public value class Color(public val code: Int) {
    /** The color to draw it in on a white page, as `0xRRGGBB`, black for an unknown code. */
    public val displayRgb: Int get() = if (code < 0) 0 else colorDisplayRgb(code.toUInt()).toInt()

    /** The known color codes. */
    public companion object {
        /** Black. */
        public val BLACK: Color = Color(0)

        /** Gray. */
        public val GRAY: Color = Color(1)

        /** White. */
        public val WHITE: Color = Color(2)

        /** Yellow. */
        public val YELLOW: Color = Color(3)

        /** Green. */
        public val GREEN: Color = Color(4)

        /** Pink. */
        public val PINK: Color = Color(5)

        /** Blue. */
        public val BLUE: Color = Color(6)

        /** Red. */
        public val RED: Color = Color(7)

        /** Gray where strokes overlap. */
        public val GRAY_OVERLAP: Color = Color(8)

        /** The item's own `0xAARRGGBB` color. */
        public val HIGHLIGHT: Color = Color(9)

        /** Green, later code. */
        public val GREEN_2: Color = Color(10)

        /** Cyan. */
        public val CYAN: Color = Color(11)

        /** Magenta. */
        public val MAGENTA: Color = Color(12)

        /** Yellow, later code. */
        public val YELLOW_2: Color = Color(13)
    }
}

/** An inline format mark in typed text, which starts or ends bold or italic; any code reads. */
@JvmInline
public value class InlineFormat(public val code: Int) {
    /** The known format codes. */
    public companion object {
        /** Bold starts. */
        public val BOLD_ON: InlineFormat = InlineFormat(1)

        /** Bold ends. */
        public val BOLD_OFF: InlineFormat = InlineFormat(2)

        /** Italic starts. */
        public val ITALIC_ON: InlineFormat = InlineFormat(3)

        /** Italic ends. */
        public val ITALIC_OFF: InlineFormat = InlineFormat(4)
    }
}

/** The style of a paragraph of typed text, as its code; any code reads. */
@JvmInline
public value class ParagraphStyle(public val code: Int) {
    /** The known styles. */
    public companion object {
        /** The default. */
        public val BASIC: ParagraphStyle = ParagraphStyle(0)

        /** Plain text. */
        public val PLAIN: ParagraphStyle = ParagraphStyle(1)

        /** A heading. */
        public val HEADING: ParagraphStyle = ParagraphStyle(2)

        /** Bold. */
        public val BOLD: ParagraphStyle = ParagraphStyle(3)

        /** A bullet point. */
        public val BULLET: ParagraphStyle = ParagraphStyle(4)

        /** A second-level bullet point. */
        public val BULLET_2: ParagraphStyle = ParagraphStyle(5)

        /** An unticked checkbox. */
        public val CHECKBOX: ParagraphStyle = ParagraphStyle(6)

        /** A ticked checkbox. */
        public val CHECKBOX_CHECKED: ParagraphStyle = ParagraphStyle(7)
    }
}

/**
 * The width setting of a page's typed text, as its code; any code reads, and one not listed
 * lays the text out as [WIDE] does.
 */
@JvmInline
public value class TextWidth(public val code: Int) {
    /** The known settings. */
    public companion object {
        /** The narrow column. */
        public val NARROW: TextWidth = TextWidth(0)

        /** The medium column. */
        public val MEDIUM: TextWidth = TextWidth(1)

        /** The widest column. */
        public val WIDE: TextWidth = TextWidth(2)
    }
}

/** A format a run of typed text is in. */
public enum class TextFormat {
    /** Bold. */
    BOLD,

    /** Italic. */
    ITALIC,
}

/** How a stroke's points are stored. */
public enum class PointEncoding(
    /** The bytes one point takes. */
    public val pointSize: Int,
) {
    /** Six 32-bit floats a point: x, y, speed, direction, width, pressure. */
    FLOAT(24),

    /**
     * The tablet's own: x and y as 32-bit floats, speed and width as 16-bit integers, and
     * direction and pressure as bytes.
     */
    PACKED(14),
}

/** A tablet's display. */
public data class DeviceScreen(
    /** The marketing name. */
    val name: String,
    /** The portrait width in pixels. */
    val width: Int,
    /** The portrait height in pixels. */
    val height: Int,
    /** The density in dots per inch. */
    val dpi: Int,
)

/** A tablet model, whose screen a new page is drawn for. */
public enum class DeviceModel {
    /** reMarkable 1, `RM100`. */
    RM100,

    /** reMarkable 2, `RM110`. */
    RM110,

    /** reMarkable Paper Pro, `RM02A`. */
    RM02A,

    /** reMarkable Paper Pro Move, `RM03A`. */
    RM03A,

    /** reMarkable Paper Pure, `RM102`. */
    RM102,
    ;

    /** The model number, such as `RM110`. */
    public val modelNumber: String get() = name

    /** The model's display. */
    public val screen: DeviceScreen
        get() = deviceScreen(ffi()).let { DeviceScreen(it.name, it.width.toInt(), it.height.toInt(), it.dpi.toInt()) }

    /** Finding a model by its number. */
    public companion object {
        /** The model with [number], such as `RM110`, or null for one not known. */
        public fun fromModelNumber(number: String): DeviceModel? = entries.firstOrNull { it.modelNumber == number }
    }
}

internal fun DeviceModel.ffi(): FfiDeviceModel = when (this) {
    DeviceModel.RM100 -> FfiDeviceModel.RM100
    DeviceModel.RM110 -> FfiDeviceModel.RM110
    DeviceModel.RM02A -> FfiDeviceModel.RM02A
    DeviceModel.RM03A -> FfiDeviceModel.RM03A
    DeviceModel.RM102 -> FfiDeviceModel.RM102
}

internal fun FfiDeviceModel.public(): DeviceModel = when (this) {
    FfiDeviceModel.RM100 -> DeviceModel.RM100
    FfiDeviceModel.RM110 -> DeviceModel.RM110
    FfiDeviceModel.RM02A -> DeviceModel.RM02A
    FfiDeviceModel.RM03A -> DeviceModel.RM03A
    FfiDeviceModel.RM102 -> DeviceModel.RM102
}
