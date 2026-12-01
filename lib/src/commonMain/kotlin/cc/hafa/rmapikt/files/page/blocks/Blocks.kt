@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.files.page.blocks

import cc.hafa.rmapikt.ffi.blocksHeader
import cc.hafa.rmapikt.ffi.blocksRead
import cc.hafa.rmapikt.ffi.blocksResolve
import cc.hafa.rmapikt.ffi.blocksSequence
import cc.hafa.rmapikt.ffi.blocksWrite
import cc.hafa.rmapikt.ffi.authorIdInstall
import cc.hafa.rmapikt.ffi.authorIdOf
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.CrdtId
import cc.hafa.rmapikt.files.page.InstallId
import cc.hafa.rmapikt.files.page.PaperSize
import cc.hafa.rmapikt.files.page.ParagraphStyle
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.files.page.Rectangle
import cc.hafa.rmapikt.files.page.public
import cc.hafa.rmapikt.files.page.requireByte
import cc.hafa.rmapikt.files.page.requireShort
import cc.hafa.rmapikt.files.page.requireU32
import cc.hafa.rmapikt.rust
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** The bytes in a `.rm` header. */
public const val HEADER_LENGTH: Int = 43

/** The id before the first item and after the last of a sequence. */
public val END: CrdtId = CrdtId(0, 0u)

/** The scene tree's root node, whose items are the page's layers. */
public val ROOT: CrdtId = CrdtId(0, 1u)

/**
 * A version 6 page as the blocks it was read from, in file order, the core's `BlocksPage`.
 *
 * [read] keeps every block of a file in order, [resolve] gives the [Scene] they show, and
 * [toBytes] writes them back as they were read. A page is a value: [withBlocks] gives one of
 * other blocks, and two pages are equal when their bytes would be. To edit a page, use a
 * [Page][cc.hafa.rmapikt.files.page.Page], which `Page.fromBlocks` makes of blocks.
 *
 * ```kotlin
 * val page = BlocksPage.read(Page.blank(DeviceModel.RM110).toBytes())
 * val scene = page.resolve()
 * println(scene.layers().size)
 * ```
 */
public class BlocksPage private constructor(
    /** The header as read. */
    public val header: ByteString,
    /** Every block, in file order. */
    public val blocks: List<Block>,
    /** The bytes after the last block. */
    public val trailing: ByteString,
) {
    /** A version 6 page of [blocks]. */
    public constructor(blocks: List<Block>) : this(blocksHeader().toByteString(), blocks.toList(), ByteString.EMPTY)

    /** This page with [blocks] in place of its own, keeping its header and trailing bytes. */
    public fun withBlocks(blocks: List<Block>): BlocksPage = BlocksPage(header, blocks.toList(), trailing)

    /** The page as bytes. */
    public fun toBytes(): ByteArray = rust { blocksWrite(ffi()) }

    /** The layers, items and typed text the page shows; a `ResolveException` if the items give no one order. */
    public fun resolve(): Scene = rust { blocksResolve(blocks.map(Block::ffi)) }.public()

    /**
     * The ids in [node]'s sequence in order, erased items included, or none for an unknown node; a
     * `ResolveException` if the items give no one order.
     */
    public fun sequence(node: CrdtId): List<CrdtId> =
        rust { blocksSequence(blocks.map(Block::ffi), node.ffi()) }.map { it.public() }

    internal fun ffi(): cc.hafa.rmapikt.ffi.FfiBlocksPage =
        cc.hafa.rmapikt.ffi.FfiBlocksPage(header.toByteArray(), blocks.map(Block::ffi), trailing.toByteArray())

    override fun equals(other: Any?): Boolean = other is BlocksPage &&
        other.blocks == blocks &&
        other.header == header &&
        other.trailing == trailing

    override fun hashCode(): Int = 31 * (31 * header.hashCode() + blocks.hashCode()) + trailing.hashCode()

    override fun toString(): String = "BlocksPage(${blocks.size} blocks)"

    /** Reads pages. */
    public companion object {
        /** Reads a version 6 page; a `ReadException` if the bytes are not one. */
        public fun read(bytes: ByteArray): BlocksPage = of(rust { blocksRead(bytes) })

        internal fun of(page: cc.hafa.rmapikt.ffi.FfiBlocksPage): BlocksPage =
            BlocksPage(page.header.toByteString(), page.blocks.map { it.public() }, page.trailing.toByteString())
    }
}

/** A value with the id of the write that set it, the latest of which wins. */
public data class LwwValue<T>(
    /** The id of the write. */
    val timestamp: CrdtId,
    /** The value. */
    val value: T,
)

/** A string as the file stores it. */
public data class WireString(
    /** The text. */
    val text: String,
    /** The byte the file stores beside it, normally 1. */
    val isAscii: Int = 1,
) {
    init {
        requireByte(isAscii, "a string's flag")
    }
}

/** A block of a version 6 page; an `IllegalArgumentException` for a header field outside 0 to 255. */
public data class Block(
    /** The reserved header byte, normally zero. */
    val reserved: Int,
    /** The oldest reader version that understands the block. */
    val minVersion: Int,
    /** The version that wrote it. */
    val currentVersion: Int,
    /** The contents. */
    val body: BlockBody,
    /** Bytes after the last field read. */
    val tail: ByteString = ByteString.EMPTY,
) {
    init {
        requireByte(reserved, "the reserved byte")
        requireByte(minVersion, "the oldest reader version")
        requireByte(currentVersion, "the version")
    }
}

/** The contents of a block, by type. */
public sealed interface BlockBody {
    /** The block's type byte. */
    public val blockType: Int

    /** `0x03`, a highlight of underlying text. */
    public data class Highlight(
        /** The item. */
        val item: SceneItem<WireHighlight>,
    ) : BlockBody {
        override val blockType: Int get() = 0x03
    }

    /** `0x04`, a child node in a node's sequence, whose value is the child. */
    public data class Group(
        /** The item. */
        val item: SceneItem<CrdtId>,
    ) : BlockBody {
        override val blockType: Int get() = 0x04
    }

    /** `0x05`, a stroke. */
    public data class Stroke(
        /** The item. */
        val item: SceneItem<cc.hafa.rmapikt.files.page.blocks.Stroke>,
    ) : BlockBody {
        override val blockType: Int get() = 0x05
    }

    /** `0x06`, a text item with an undecoded value. */
    public data class Text(
        /** The item. */
        val item: SceneItem<UnparsedItem>,
    ) : BlockBody {
        override val blockType: Int get() = 0x06
    }

    /** `0x08`, an erased item. */
    public data class Tombstone(
        /** The item. */
        val item: SceneItem<UnparsedItem>,
    ) : BlockBody {
        override val blockType: Int get() = 0x08
    }

    /** `0x09`, the author table. */
    public data class AuthorIds(
        /** The rows. */
        val rows: List<AuthorId>,
    ) : BlockBody {
        override val blockType: Int get() = 0x09
    }
}

/**
 * A block kept as bytes: one of an unknown type, or one that did not parse; an
 * `IllegalArgumentException` for a [blockType] outside 0 to 255 or a [declaredLength] outside
 * 0 to 4294967295.
 */
public data class Unparsed(
    /** The type byte. */
    override val blockType: Int,
    /** The body. */
    val data: ByteString,
    /** The length the header declared, if it ran past the end of the file. */
    val declaredLength: Long? = null,
) : BlockBody {
    init {
        requireByte(blockType, "the block type")
        require(declaredLength == null || declaredLength in 0..UInt.MAX_VALUE.toLong()) {
            "the declared length is $declaredLength, outside 0 to ${UInt.MAX_VALUE}"
        }
    }
}

/** `0x00`, the page's migration record. */
public data class MigrationInfo(
    /** The migration's id. */
    val migrationId: CrdtId,
    /** Whether the migration ran on the device. */
    val isDevice: Boolean,
    /** A flag whose meaning is unconfirmed against the tablet. */
    val unknownFlag: Boolean? = null,
) : BlockBody {
    override val blockType: Int get() = 0x00
}

/** `0x01`, a node's place in the scene tree. */
public data class SceneTree(
    /** The tree entry's id. */
    val treeId: CrdtId,
    /** The node it describes. */
    val nodeId: CrdtId,
    /** Whether this updates an earlier entry. */
    val isUpdate: Boolean,
    /** The parent node. */
    val parentId: CrdtId,
) : BlockBody {
    override val blockType: Int get() = 0x01
}

/** `0x02`, a node's name and visibility. */
public data class TreeNode(
    /** The node. */
    val nodeId: CrdtId,
    /** The layer name. */
    val label: LwwValue<WireString>,
    /** Whether the layer is shown. */
    val visible: LwwValue<Boolean>,
    /** Where the node is anchored, if anywhere. */
    val anchor: Anchor? = null,
) : BlockBody {
    override val blockType: Int get() = 0x02
}

/** The registers of an anchored node; an `IllegalArgumentException` for a [kind] outside 0 to 255. */
public data class Anchor(
    /** The node anchored to. */
    val id: LwwValue<CrdtId>,
    /** The anchor type. */
    val kind: LwwValue<Int>,
    /** The anchor threshold. */
    val threshold: LwwValue<Float>,
    /** The anchor's horizontal origin. */
    val originX: LwwValue<Float>,
) {
    init {
        requireByte(kind.value, "the anchor type")
    }
}

/** An item in a node's sequence. */
public data class SceneItem<V>(
    /** The node whose sequence this is in. */
    val parentId: CrdtId,
    /** The item. */
    val item: SequenceItem<V>,
)

/**
 * An element of a sequence, placed between the neighbors it was inserted between; an
 * `IllegalArgumentException` for a [deletedLength] outside 0 to 4294967295.
 */
public data class SequenceItem<V>(
    /** The item's own id. */
    val itemId: CrdtId,
    /** The neighbor to its left at insertion. */
    val leftId: CrdtId,
    /** The neighbor to its right at insertion. */
    val rightId: CrdtId,
    /** How many ids an erased item takes. */
    val deletedLength: Long,
    /** The value, or null for an erased item. */
    val value: V?,
) {
    init {
        requireU32(deletedLength, "an erased item's length")
    }
}

/** An item value kept as bytes; an `IllegalArgumentException` for an [itemType] outside 0 to 255. */
public data class UnparsedItem(
    /** The value's type byte. */
    val itemType: Int,
    /** The value. */
    val data: ByteString,
) {
    init {
        requireByte(itemType, "the item type")
    }
}

/** A stroke as the file stores it. */
public data class Stroke(
    /** The tool. */
    val pen: Pen,
    /** The color. */
    val color: Color,
    /** The sampled points. */
    val points: Points,
    /** The pen size it was drawn at, which scales its width. */
    val thicknessScale: Double = 1.0,
    /** How far along the stroke its first point lies. */
    val startingLength: Float = 0f,
    /** The stroke's timestamp, if any. */
    val timestampId: CrdtId? = null,
    /** The stroke's move id, if any. */
    val moveId: CrdtId? = null,
    /** The color of a highlighter stroke as `0xAARRGGBB`. */
    val colorRgba: Int? = null,
)

/** A stroke's points. */
public sealed interface Points {
    /** The number of points. */
    public val size: Int

    /** Six floats per point, in version 1 blocks. */
    public data class Float(
        /** The points. */
        val points: List<FloatPoint>,
    ) : Points {
        override val size: Int get() = points.size
    }

    /** Packed points, in blocks of version 2 and later. */
    public data class Packed(
        /** The points. */
        val points: List<PackedPoint>,
    ) : Points {
        override val size: Int get() = points.size
    }
}

/**
 * A point of six floats.
 *
 * Over a document page, a version 6 page measures 227/72 units per PDF point whatever the
 * page's size or zoom (unverified on Paper Pro), and a version 3 or 5 page measures device
 * pixels of the page fitted to the 1404×1872 screen, `min(1404 / width, 1872 / height)` per
 * point. A notebook page measures device pixels of the screen.
 */
public data class FloatPoint(
    /**
     * The horizontal position, from the page's center line on a version 6 page and from its left
     * edge on a version 3 or 5 page.
     */
    val x: Float,
    /** The vertical position, from the page's top. */
    val y: Float,
    /** The pen's speed. */
    val speed: Float,
    /** The pen's direction. */
    val direction: Float,
    /** The line's width. */
    val width: Float,
    /** The pen's pressure. */
    val pressure: Float,
)

/** A packed point; an `IllegalArgumentException` for a value outside its range. */
public data class PackedPoint(
    /** The horizontal position from the page's center line, in the units of [FloatPoint]. */
    val x: Float,
    /** The vertical position from the page's top, in the units of [FloatPoint]. */
    val y: Float,
    /** The pen's speed, scaled to 0 to 65535. */
    val speed: Int,
    /** The line's width, scaled to 0 to 65535. */
    val width: Int,
    /** The pen's direction, scaled to 0 to 255. */
    val direction: Int,
    /** The pen's pressure, scaled to 0 to 255. */
    val pressure: Int,
) {
    init {
        requireShort(speed, "the speed")
        requireShort(width, "the width")
        requireByte(direction, "the direction")
        requireByte(pressure, "the pressure")
    }
}

/**
 * A highlight over underlying text, as the file stores it; an `IllegalArgumentException` for a
 * [start] or [length] outside 0 to 4294967295.
 */
public data class WireHighlight(
    /** The color. */
    val color: Color,
    /** The highlighted text. */
    val text: WireString,
    /** The highlight's rectangles. */
    val rectangles: List<Rectangle>,
    /** The offset into the underlying text, if any. */
    val start: Long? = null,
    /** The length, if any. */
    val length: Long? = null,
    /** The color as `0xAARRGGBB`, if any. */
    val colorRgba: Int? = null,
) {
    init {
        requireU32(start, "a highlight's start")
        requireU32(length, "a highlight's length")
    }
}

/** `0x07`, the page's typed text. */
public data class RootText(
    /** The block's id. */
    val blockId: CrdtId,
    /** The text as runs, each a string or a format code. */
    val items: List<SequenceItem<TextRun>>,
    /** Paragraph styles, keyed by the character that starts the paragraph. */
    val styles: List<TextStyle>,
    /** The text box's left edge. */
    val posX: Double,
    /** The text box's top edge. */
    val posY: Double,
    /** The text box's width. */
    val width: Float,
    /** The text box's width with the id of the write that set it, if written. */
    val stampedWidth: LwwValue<Float>? = null,
) : BlockBody {
    override val blockType: Int get() = 0x07
}

/**
 * The value of a text run, whose characters take consecutive ids from the item's id; an
 * `IllegalArgumentException` for a [format] outside 0 to 4294967295.
 */
public data class TextRun(
    /** The text, empty for a format code. */
    val text: WireString,
    /** An inline format code. */
    val format: Long? = null,
) {
    init {
        requireU32(format, "a format code")
    }
}

/** A paragraph style register. */
public data class TextStyle(
    /** The character the paragraph starts after, or [END] for the first. */
    val charId: CrdtId,
    /** The style. */
    val style: LwwValue<StyleValue>,
)

/** A paragraph style as the file stores it; an `IllegalArgumentException` for a byte outside 0 to 255. */
public data class StyleValue(
    /** The byte before the style. */
    val marker: Int,
    /** The style. */
    val style: ParagraphStyle,
) {
    init {
        requireByte(marker, "the style marker")
        requireByte(style.code, "the paragraph style")
    }
}

/** A row of a page's author table; an `IllegalArgumentException` for an [author] outside 0 to 65535. */
public class AuthorId(
    /** The author's uuid as the page stores it, with its first three fields little-endian. */
    public val uuid: ByteString,
    /** The author number. */
    public val author: Int,
) {
    init {
        require(uuid.size == UUID_BYTES) { "an author's uuid is $UUID_BYTES bytes" }
        requireShort(author, "an author number")
    }

    /** The author's install id. */
    public val install: InstallId get() = checkNotNull(authorIdInstall(uuid.toByteArray()))

    override fun equals(other: Any?): Boolean = other is AuthorId && other.author == author && other.uuid == uuid

    override fun hashCode(): Int = 31 * uuid.hashCode() + author

    override fun toString(): String = "AuthorId($install, $author)"

    /** Makes rows. */
    public companion object {
        private const val UUID_BYTES = 16

        /** The row giving [install] the author number [author]; an `IllegalArgumentException` outside 0 to 65535. */
        public fun of(install: InstallId, author: Int): AuthorId {
            requireShort(author, "an author number")
            return authorIdOf(install, author.toUShort()).let { AuthorId(it.uuid.toByteString(), it.author.toInt()) }
        }
    }
}

/** `0x0a`, counts the tablet keeps about the page. */
public data class PageInfo(
    /** How many times the page has been loaded. */
    val loadsCount: Long = 0,
    /** How many times the page has been merged. */
    val mergesCount: Long = 0,
    /** The number of typed characters. */
    val textCharsCount: Long = 0,
    /** The number of typed lines. */
    val textLinesCount: Long = 0,
    /** The type-folio use count, if any. */
    val typeFolioUseCount: Long? = null,
) : BlockBody {
    init {
        requireU32(loadsCount, "the load count")
        requireU32(mergesCount, "the merge count")
        requireU32(textCharsCount, "the typed character count")
        requireU32(textLinesCount, "the typed line count")
        requireU32(typeFolioUseCount, "the type-folio use count")
    }

    override val blockType: Int get() = 0x0a
}

/** A page size in device pixels. */
public data class Size(
    /** The width. */
    val width: Double,
    /** The height. */
    val height: Double,
)

/** `0x0d`, the page's own registers; an `IllegalArgumentException` for a [textWidthSetting] outside 0 to 255. */
public data class SceneInfo(
    /** The selected layer. */
    val currentLayer: LwwValue<CrdtId>,
    /** Whether the template is shown, if set. */
    val backgroundVisible: LwwValue<Boolean>? = null,
    /** Whether the underlying document is shown, if set. */
    val rootDocumentVisible: LwwValue<Boolean>? = null,
    /** The page size in device pixels as whole numbers, if written. */
    val paperSize: PaperSize? = null,
    /** A rectangle, if written, whose meaning is unconfirmed against the tablet. */
    val unidentifiedRectangle: LwwValue<Rectangle>? = null,
    /** The page size in device pixels, if written. */
    val paperSizeF64: Size? = null,
    /** The page size with the id of the write that set it, if written. */
    val stampedPaperSize: LwwValue<Size>? = null,
    /** The byte of the typed text's width setting, if written. */
    val textWidthSetting: LwwValue<Int>? = null,
) : BlockBody {
    init {
        textWidthSetting?.let { requireByte(it.value, "the text width setting") }
    }

    override val blockType: Int get() = 0x0d
}
