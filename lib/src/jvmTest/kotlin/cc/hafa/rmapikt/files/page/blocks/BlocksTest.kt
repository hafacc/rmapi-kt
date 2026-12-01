package cc.hafa.rmapikt.files.page.blocks

import cc.hafa.rmapikt.ffi.FfiAuthorId
import cc.hafa.rmapikt.ffi.FfiBlock
import cc.hafa.rmapikt.ffi.FfiBlockBody
import cc.hafa.rmapikt.ffi.FfiBlocksPage
import cc.hafa.rmapikt.ffi.blocksHeader
import cc.hafa.rmapikt.ffi.blocksResolve
import cc.hafa.rmapikt.ffi.blocksSequence
import cc.hafa.rmapikt.ffi.blocksWrite
import cc.hafa.rmapikt.ffi.pageLimits
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.CrdtId
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.EditException
import cc.hafa.rmapikt.files.page.InstallId
import cc.hafa.rmapikt.files.page.ItemSequence
import cc.hafa.rmapikt.files.page.LayerException
import cc.hafa.rmapikt.files.page.LegacyLayer
import cc.hafa.rmapikt.files.page.LegacyPage
import cc.hafa.rmapikt.files.page.LegacyStroke
import cc.hafa.rmapikt.files.page.LegacyVersion
import cc.hafa.rmapikt.files.page.MAX_BLOCKS
import cc.hafa.rmapikt.files.page.MAX_NESTING
import cc.hafa.rmapikt.files.page.MAX_TEXT_CHARS
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.ParagraphStyle
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.files.page.ReadException
import cc.hafa.rmapikt.files.page.ResolveException
import cc.hafa.rmapikt.files.page.PaperSize
import cc.hafa.rmapikt.files.page.TextException
import cc.hafa.rmapikt.rust
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The low-level page: blocks written back byte for byte, what they resolve to, version 3 and 5 pages, and damage. */
class BlocksTest {
    private val rm = File(checkNotNull(System.getProperty("rmapi.testdata.rm")))

    private val version6 = rm.listFiles { file -> file.name.endsWith(".rm") && !file.name.startsWith("version-") }
        .orEmpty()
        .sortedBy { it.name }

    private fun fixture(name: String): ByteArray = rm.resolve(name).readBytes()

    private val install = InstallId.parse("495ba59f-c943-4b61-a1b6-f2c49a4dbe0f")

    @Test
    fun `every committed page reads as blocks and writes back as it was`() {
        assertTrue(version6.size > 20)
        for (file in version6) {
            val bytes = file.readBytes()
            val page = BlocksPage.read(bytes)
            assertEquals(HEADER_LENGTH, page.header.size)
            assertContentEquals(bytes, page.toBytes(), file.name)
            assertContentEquals(bytes, Page.read(bytes).toBlocks().toBytes(), file.name)
            val copied = BlocksPage(page.blocks.toList()).toBytes()
            assertContentEquals(
                bytes.copyOfRange(HEADER_LENGTH, bytes.size - page.trailing.size),
                copied.copyOfRange(HEADER_LENGTH, copied.size),
                file.name,
            )
            assertEquals(page.blocks, BlocksPage.read(page.toBytes()).blocks, file.name)
        }
    }

    @Test
    fun `a scene shows the strokes the page shows`() {
        val bytes = fixture("crdt-example.rm")
        val page = Page.read(bytes)
        val blocks = BlocksPage.read(bytes)
        val scene = blocks.resolve()
        assertEquals(page.layers().map { it.name }, scene.layers().map { it.label })
        assertEquals(page.layers().sumOf { it.strokes.size }, scene.strokes().size)
        assertTrue(blocks.sequence(ROOT).size >= scene.layers().size)
    }

    @Test
    fun `a stroke changed through its blocks is written as changed`() {
        val page = BlocksPage.read(fixture("crdt-example.rm"))
        val index = page.blocks.indexOfFirst { (it.body as? BlockBody.Stroke)?.item?.item?.value != null }
        val block = page.blocks[index]
        val body = block.body as BlockBody.Stroke
        val stroke = checkNotNull(body.item.item.value)
        val moved = stroke.copy(pen = if (stroke.pen == Pen.SHADER) Pen.BALLPOINT else Pen.SHADER)
        val changedBody = BlockBody.Stroke(body.item.copy(item = body.item.item.copy(value = moved)))
        val changed = page.withBlocks(page.blocks.toMutableList().also { it[index] = block.copy(body = changedBody) })
        assertNotEquals(page, changed)
        assertEquals(page, BlocksPage.read(page.toBytes()))
        val read = BlocksPage.read(Page.fromBlocks(changed).toBytes())
        assertEquals(moved, (read.blocks[index].body as BlockBody.Stroke).item.item.value)
    }

    @Test
    fun `an author table row names its install`() {
        val row = AuthorId.of(install, 3)
        assertEquals(3, row.author)
        assertEquals(install, row.install)
    }

    @Test
    fun `a page spells out the core's limits`() {
        val limits = pageLimits()
        assertEquals(limits.maxNesting.toInt(), MAX_NESTING)
        assertEquals(limits.maxBlocks.toInt(), MAX_BLOCKS)
        assertEquals(limits.maxTextChars.toInt(), MAX_TEXT_CHARS)
    }

    @Test
    fun `a stroke placed twice is a page that shows nothing, and says why`() {
        val page = BlocksPage.read(fixture("crdt-example.rm"))
        val index = page.blocks.indexOfFirst { it.body is BlockBody.Stroke }
        val stroke = page.blocks[index].body as BlockBody.Stroke
        val doubled = page.withBlocks(page.blocks.toMutableList().also { it.add(index, it[index]) })

        val resolve = assertFailsWith<ResolveException.DuplicateItem> { doubled.resolve() }
        assertEquals(ItemSequence.Node(stroke.item.parentId), resolve.sequence)
        assertEquals(stroke.item.item.itemId, resolve.item)

        val damaged = Page.fromBlocks(doubled)
        assertTrue(damaged.isReadOnly)
        val damage = assertIs<ResolveException.DuplicateItem>(damaged.damage)
        assertEquals(stroke.item.item.itemId, damage.item)
        assertFailsWith<EditException.ReadOnly> { damaged.editAs(install).drawingLayer() }
    }

    @Test
    fun `an edit names its slot and range`() {
        val editor = Page.blank(DeviceModel.RM110).editAs(install)
        val slot = assertFailsWith<LayerException.SlotNotFound> {
            editor.drawingLayer().erase(longArrayOf(987_654_321L))
        }
        assertEquals(987_654_321L, slot.slot)
        val text = editor.textOrCreate(DeviceModel.RM110)
        text.insert(0, "abc")
        val range = assertFailsWith<TextException.BadTextRange> { text.erase(2, 9) }
        assertEquals(listOf(2, 9, 3), listOf(range.start, range.end, range.endOfText))
    }

    @Test
    fun `a read names what it found`() {
        val header = "reMarkable .lines file, version=9".padEnd(HEADER_LENGTH).toByteArray()
        assertEquals("9", assertFailsWith<ReadException.UnsupportedVersion> { Page.read(header) }.version)
        assertFailsWith<ReadException.NotVersion6> { BlocksPage.read(fixture("version-5.rm")) }
    }

    @Test
    fun `a version 3 or 5 page reads as its layers and writes back as it was`() {
        for ((name, version) in listOf("version-3.rm" to LegacyVersion.V3, "version-5.rm" to LegacyVersion.V5)) {
            val bytes = fixture(name)
            val page = Page.read(bytes)
            val legacy = checkNotNull(page.legacy())
            assertEquals(version, legacy.version)
            assertContentEquals(bytes, legacy.toBytes())
            assertEquals(emptyList(), page.toBlocks().blocks)
        }
        assertNull(Page.blank(DeviceModel.RM110).legacy())
    }

    @Test
    fun `a version 5 page made new reads back with its strokes`() {
        val point = FloatPoint(1f, 2f, 3f, 4f, 5f, 0.5f)
        val made = LegacyPage(
            LegacyVersion.V5,
            listOf(LegacyLayer(listOf(LegacyStroke(Pen.BALLPOINT, Color.BLACK, 2f, listOf(point), reservedV5 = 7)))),
        )
        val read = Page.read(made.toBytes())
        assertEquals(5, read.legacyVersion)
        assertEquals(made, read.legacy())
        assertEquals(1, read.layers().single().strokes.size)
    }

    @Test
    fun `an id prints as author and counter`() {
        assertEquals("0:1", ROOT.toString())
        assertEquals(CrdtId(0, 0u), END)
        assertEquals("0:18446744073709551615", CrdtId(0, ULong.MAX_VALUE).toString())
    }

    @Test
    fun `a number the file cannot store is refused, not wrapped`() {
        assertFailsWith<IllegalArgumentException> { CrdtId(256, 5u) }
        assertFailsWith<IllegalArgumentException> { CrdtId(-1, 5u) }
        assertFailsWith<IllegalArgumentException> { AuthorId.of(install, 70_000) }
        assertFailsWith<IllegalArgumentException> { AuthorId(ByteArray(16).toByteString(), -1) }
        assertFailsWith<IllegalArgumentException> { PackedPoint(0f, 0f, 65_536, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { PackedPoint(0f, 0f, 0, 0, 0, 256) }
        assertFailsWith<IllegalArgumentException> { Block(0, 1, 300, PageInfo()) }
        assertFailsWith<IllegalArgumentException> { WireString("a", 256) }
        assertFailsWith<IllegalArgumentException> { UnparsedItem(-1, ByteString.EMPTY) }
        assertFailsWith<IllegalArgumentException> { Unparsed(0x20, ByteString.EMPTY, -1) }
        assertFailsWith<IllegalArgumentException> { Unparsed(0x20, ByteString.EMPTY, 1L shl 32) }
        assertFailsWith<IllegalArgumentException> { SequenceItem(END, END, END, -1, null) }
        assertFailsWith<IllegalArgumentException> { PageInfo(loadsCount = -1) }
        assertFailsWith<IllegalArgumentException> { PageInfo(typeFolioUseCount = 1L shl 32) }
        assertFailsWith<IllegalArgumentException> { TextRun(WireString(""), -1) }
        assertFailsWith<IllegalArgumentException> {
            WireHighlight(Color.YELLOW, WireString(""), emptyList(), start = -1)
        }
        assertFailsWith<IllegalArgumentException> { PaperSize(-1, 0) }
        assertFailsWith<IllegalArgumentException> {
            LegacyStroke(Pen.BALLPOINT, Color.BLACK, 2f, emptyList(), reserved = -1)
        }
        assertFailsWith<IllegalArgumentException> { StyleValue(0, ParagraphStyle(256)) }
        val origin = LwwValue(END, 0f)
        assertFailsWith<IllegalArgumentException> { Anchor(LwwValue(END, END), LwwValue(END, 256), origin, origin) }
        assertFailsWith<IllegalArgumentException> {
            SceneInfo(LwwValue(END, ROOT), textWidthSetting = LwwValue(END, -1))
        }

        val unparsed = Unparsed(0x20, byteArrayOf(1).toByteString(), UInt.MAX_VALUE.toLong())
        val bytes = BlocksPage(listOf(Block(0, 1, 1, unparsed))).toBytes()
        assertEquals(UInt.MAX_VALUE.toLong(), (BlocksPage.read(bytes).blocks.single().body as Unparsed).declaredLength)
        val info = PageInfo(UInt.MAX_VALUE.toLong(), typeFolioUseCount = UInt.MAX_VALUE.toLong())
        assertEquals(info, BlocksPage.read(BlocksPage(listOf(Block(0, 1, 1, info))).toBytes()).blocks.single().body)
        val stroke = LegacyStroke(Pen.BALLPOINT, Color.BLACK, 2f, emptyList(), reserved = UInt.MAX_VALUE.toLong())
        val legacy = LegacyPage(LegacyVersion.V5, listOf(LegacyLayer(listOf(stroke))))
        assertEquals(legacy, Page.read(legacy.toBytes()).legacy())
    }

    @Test
    fun `a page's bytes cannot be changed from outside it`() {
        val source = byteArrayOf(1, 2, 3)
        val unparsed = Unparsed(0x20, source.toByteString())
        source[0] = 9
        assertEquals(Unparsed(0x20, byteArrayOf(1, 2, 3).toByteString()), unparsed)
        val bytes = fixture("crdt-example.rm")
        val page = BlocksPage.read(bytes)
        page.header.toByteArray().fill(0)
        assertEquals(BlocksPage.read(bytes), page)
        assertContentEquals(bytes, page.toBytes())
    }

    @Test
    fun `a block the core cannot write is an illegal argument`() {
        val rows = FfiBlockBody.AuthorIds(listOf(FfiAuthorId(ByteArray(3), 1u)))
        val bad = FfiBlock(0u, 1u, 1u, rows, ByteArray(0))
        assertFailsWith<IllegalArgumentException> { rust { blocksResolve(listOf(bad)) } }
        assertFailsWith<IllegalArgumentException> { rust { blocksSequence(listOf(bad), ROOT.ffi()) } }
        assertFailsWith<IllegalArgumentException> {
            rust { blocksWrite(FfiBlocksPage(blocksHeader(), listOf(bad), ByteArray(0))) }
        }
    }
}
