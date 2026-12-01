package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.FfiLegacyLayer
import cc.hafa.rmapikt.ffi.FfiLegacyPage
import cc.hafa.rmapikt.ffi.FfiLegacyStroke
import cc.hafa.rmapikt.ffi.FfiLegacyVersion
import cc.hafa.rmapikt.ffi.legacyHeader
import cc.hafa.rmapikt.ffi.legacyWrite
import cc.hafa.rmapikt.files.page.blocks.FloatPoint
import cc.hafa.rmapikt.files.page.blocks.HEADER_LENGTH
import cc.hafa.rmapikt.files.page.blocks.ffi
import cc.hafa.rmapikt.files.page.blocks.public
import cc.hafa.rmapikt.rust
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** The format of a version 3 or 5 page. */
public enum class LegacyVersion(
    /** The version's number, as the header spells it. */
    public val number: Int,
    internal val ffi: FfiLegacyVersion,
) {
    /** Version 3. */
    V3(3, FfiLegacyVersion.V3),

    /** Version 5. */
    V5(5, FfiLegacyVersion.V5),
}

/**
 * A stroke of a version 3 or 5 page; an `IllegalArgumentException` for a [reserved] or
 * [reservedV5] outside 0 to 4294967295.
 */
public data class LegacyStroke(
    /** The tool. */
    val pen: Pen,
    /** The color. */
    val color: Color,
    /** The base width. */
    val width: Float,
    /** The points, from the page's top left, in the units of [FloatPoint]. */
    val points: List<FloatPoint>,
    /** An unexplained word, normally zero. */
    val reserved: Long = 0,
    /** The unexplained word version 5 added. */
    val reservedV5: Long = 0,
) {
    init {
        requireU32(reserved, "the reserved word")
        requireU32(reservedV5, "the reserved word of version 5")
    }
}

/** A layer of a version 3 or 5 page. */
public data class LegacyLayer(
    /** The strokes, in drawing order. */
    val strokes: List<LegacyStroke>,
)

/** A version 3 or 5 page, a list of layers of strokes, which [PageView.legacy] reads. */
public data class LegacyPage(
    /** The header as read. */
    val header: ByteString,
    /** The format. */
    val version: LegacyVersion,
    /** The layers, back to front. */
    val layers: List<LegacyLayer>,
    /** Bytes after the last layer. */
    val trailing: ByteString = ByteString.EMPTY,
) {
    init {
        require(header.size == HEADER_LENGTH) { "a header is $HEADER_LENGTH bytes" }
    }

    /** A page of [version] with [layers], its header as the tablet writes it and nothing after. */
    public constructor(version: LegacyVersion, layers: List<LegacyLayer>) :
        this(legacyHeader(version.ffi).toByteString(), version, layers)

    /** The page as bytes. */
    public fun toBytes(): ByteArray = rust {
        legacyWrite(
            FfiLegacyPage(
                header.toByteArray(),
                version.ffi,
                layers.map { layer ->
                    FfiLegacyLayer(
                        layer.strokes.map {
                            FfiLegacyStroke(
                                it.pen.code.toUInt(),
                                it.color.code.toUInt(),
                                it.reserved.toUInt(),
                                it.width,
                                it.reservedV5.toUInt(),
                                it.points.map(FloatPoint::ffi),
                            )
                        },
                    )
                },
                trailing.toByteArray(),
            ),
        )
    }
}

internal fun FfiLegacyPage.public(): LegacyPage = LegacyPage(
    header.toByteString(),
    LegacyVersion.entries.first { it.ffi == version },
    layers.map { layer ->
        LegacyLayer(
            layer.strokes.map {
                LegacyStroke(
                    Pen(it.pen.toInt()),
                    Color(it.color.toInt()),
                    it.width,
                    it.points.map { point -> point.public() },
                    it.reserved.toLong(),
                    it.reservedV5.toLong(),
                )
            },
        )
    },
    trailing.toByteString(),
)

/** The deepest a node may be nested under the root, where a layer is 1 deep. */
public const val MAX_NESTING: Int = 64

/** The most blocks a page may hold. */
public const val MAX_BLOCKS: Int = 1 shl 18

/** The most characters a page's typed text may show. */
public const val MAX_TEXT_CHARS: Int = 1 shl 18
