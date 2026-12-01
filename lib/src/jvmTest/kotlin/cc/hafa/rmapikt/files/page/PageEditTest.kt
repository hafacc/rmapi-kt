package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.files.HighlightRect
import cc.hafa.rmapikt.files.Orientation
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A page edited as an install: every edit read back from the page and from its bytes, and
 * refused whole where it cannot be made.
 */
class PageEditTest {
    private val curve = NewStroke(
        pen = Pen.FINELINER_2,
        color = Color.BLACK,
        points = floatArrayOf(10f, 20f, 30f, 40f, 50f, 60f, 11.5f, 21.25f, 31f, 41f, 51f, 61f),
        thicknessScale = 2.0,
    )

    private fun line(x: Float): NewStroke = NewStroke(Pen.BALLPOINT_2, Color.BLACK, floatArrayOf(x, 0f, 1f, 2f, 3f, 4f))

    @Test
    fun `a blank page has the model's paper and its first layer`() {
        val page = Page.blank(DeviceModel.RM110)
        assertEquals(PaperSize(1404, 1872), page.paperSize)
        assertFalse(page.isReadOnly)
        assertNull(page.damage)
        assertNull(page.legacyVersion)
        val layer = page.layers().single()
        assertEquals(FIRST_LAYER_NAME, layer.name)
        val shown = page.changesSince().steps
        assertTrue(PageChange.NodeReset(LayerId.ROOT, listOf(Shown.Node(layer.id))) in shown)
        assertEquals(LayerId.ROOT, LayerId.fromBytes(LayerId.ROOT.toBytes()))
        assertEquals(layer.id, page.editAs(AUTHOR).drawingLayer().id)
        assertEquals(DeviceModel.RM110, DeviceModel.fromModelNumber("RM110"))
        assertEquals(1404, DeviceModel.RM110.screen.width)
    }

    @Test
    fun `a page gives its version, screen and size, and frames its points as it is shown`() {
        val page = Page.blank(DeviceModel.RM110)
        assertEquals(6, page.formatVersion)
        assertEquals(PaperSize(1404, 1872), page.screen)
        val size = page.size(Orientation.Portrait)
        assertEquals(listOf(1404f, 1872f, 1872f), listOf(size.width, size.height, size.pageHeight))
        assertNotNull(page.frame(Orientation.Portrait, Over.Notebook)).use { frame ->
            assertEquals(702f to 100f, frame.point(0f, 100f))
            assertEquals(2f, frame.width(2f))
            assertEquals(Bounds(702f, 0f, 712f, 20f), frame.rectangle(Rectangle(0.0, 0.0, 10.0, 20.0)))
        }
        assertNull(page.frame(Orientation.Portrait, Over.PdfPage(0f, 792f)))
        assertNotNull(page.frame(Orientation.Portrait, Over.PdfPage(612f, 792f))).use { frame ->
            val highlight = HighlightRect(0.0, 0.0, 1404.0, 0.0).toRectangle()
            assertEquals(612f, frame.highlightRect(highlight).maxX, 0.001f)
        }
        PageGeometry.blank(DeviceModel.RM110).use { blank ->
            assertEquals(6, blank.formatVersion)
            assertEquals(page.screen, blank.screen)
            assertEquals(1872f, blank.size(Orientation.Portrait).pageHeight)
            assertNotNull(blank.frame(Orientation.Portrait, Over.Notebook)).use { frame ->
                assertEquals(702f to 100f, frame.point(0f, 100f))
            }
            page.geometry().use { assertEquals(blank.screen, it.screen) }
        }
    }

    @Test
    fun `colors give a display color and tools say whether they erase or highlight`() {
        assertEquals(0x000000, Color.BLACK.displayRgb)
        assertEquals(0, Color(-1).displayRgb)
        assertTrue(Tool.ERASER.isEraser && Tool.ERASE_AREA.isEraser && !Tool.FINELINER.isEraser)
        assertTrue(Tool.HIGHLIGHTER.isHighlighter && !Tool.SHADER.isHighlighter)
    }

    @Test
    fun `a closed page refuses every call and closes again`() {
        val page = Page.blank(DeviceModel.RM110)
        val editor = page.editAs(AUTHOR)
        page.use { assertEquals(1, it.layers().size) }
        assertFailsWith<IllegalStateException> { page.layers() }
        assertFailsWith<IllegalStateException> { editor.drawingLayer() }
        page.close()
    }

    @Test
    fun `content bounds hold every stroke grown by half its widest point`() {
        val page = Page.blank(DeviceModel.RM110)
        assertNull(page.contentBounds)
        val points = floatArrayOf(0f, 3000f, 0f, 40f, 0f, 0f, 40f, 100f, 0f, 40f, 0f, 0f)
        page.editAs(AUTHOR).addLayer("ink").addStrokes(listOf(NewStroke(Pen.FINELINER_2, Color.BLACK, points)))
        assertEquals(Bounds(-5f, 95f, 45f, 3005f), page.contentBounds)
    }

    @Test
    fun `strokes are drawn in one call and read back with every number they were drawn with`() {
        val page = Page.blank(DeviceModel.RM110)
        val editor = page.editAs(AUTHOR)
        val layer = editor.addLayer("Layer 2")
        val before = page.version
        val floats = NewStroke(
            pen = Pen.BALLPOINT_2,
            color = Color.BLUE,
            points = floatArrayOf(1.5f, 2.5f, 3.5f, 4.5f, 5.5f, 6.5f),
            startingLength = 3.5f,
            encoding = PointEncoding.FLOAT,
            colorRgba = 0xff123456.toInt(),
        )
        val slots = layer.addStrokes(listOf(curve, floats, curve))
        assertEquals(3, slots.toSet().size)
        val drawn = page.changesSince(before)
        assertFalse(drawn.isReset)
        assertEquals(listOf(0, 1, 2), drawn.steps.map { assertIs<PageChange.StrokeAdd>(it).index })
        assertContentEquals(slots, drawn.strokes.map { assertNotNull(it).slot }.toLongArray())

        val (first, second) = assertNotNull(Page.read(page.toBytes()).layer(layer.id)).strokes
        assertEquals(Bounds(10f, 20f, 11.5f, 21.25f), first.bounds)
        assertEquals(Tool.FINELINER, first.pen.tool)
        assertEquals(2.0, first.thicknessScale)
        assertContentEquals(curve.points, first.storedPoints())
        assertEquals(listOf(Pen.BALLPOINT_2, Color.BLUE), listOf(second.pen, second.color))
        assertEquals(PointEncoding.FLOAT, second.encoding)
        assertEquals(3.5f to 0xff123456.toInt(), second.startingLength to second.colorRgba)
        assertContentEquals(floats.points, second.storedPoints())
        assertEquals(
            listOf(3.5f, 4.5f, 5.5f, 6.5f),
            second.run { listOf(speed(0), width(0), direction(0), pressure(0)) },
        )
        assertFailsWith<IndexOutOfBoundsException> { second.x(1) }
        assertEquals(PointEncoding.FLOAT.pointSize, second.pointBytes().size)

        // a packed point holds integers within its type's range
        val outOfRange = floatArrayOf(1f, 2f, 70000f, -5f, 300.9f, 12.7f)
        val packed = layer.addStroke(NewStroke(Pen.FINELINER_2, Color.BLACK, outOfRange), At.Start)
        assertContentEquals(
            floatArrayOf(1f, 2f, 65535f, 0f, 255f, 12f),
            assertNotNull(page.stroke(packed)).storedPoints(),
        )
        val decoded = assertNotNull(page.stroke(packed)).points().single()
        assertEquals(listOf(1f, 2f, 65535f / 4, 0f), listOf(decoded.x, decoded.y, decoded.speed, decoded.width))
        assertEquals((2 * Math.PI).toFloat(), decoded.direction, 1e-5f)
        assertEquals(12f / 255, decoded.pressure, 1e-6f)
        assertEquals(StrokePoint(second.x(0), second.y(0), 3.5f, 5.5f, 4.5f, 6.5f), second.points().single())
        val between = layer.addStroke(curve, At.After(slots[0]))
        assertEquals(
            listOf(packed, slots[0], between, slots[1], slots[2]),
            assertNotNull(page.layer(layer.id)).strokes.map { it.slot },
        )
    }

    @Test
    fun `items are erased, text is highlighted, and layers are set`() {
        val page = Page.blank(DeviceModel.RM110)
        val editor = page.editAs(AUTHOR)
        val layer = editor.drawingLayer()
        val (kept, erased) = layer.addStrokes(listOf(curve, curve)).toList()
        val since = page.version
        layer.erase(longArrayOf(erased))
        assertEquals(listOf(PageChange.ItemRemove(layer.id, 1)), page.changesSince(since).steps)
        assertTrue(page.layerContains(layer.id, erased))
        assertNull(page.stroke(erased))
        assertNotNull(page.stroke(kept))

        val rectangles = listOf(Rectangle(1.0, 2.0, 3.0, 4.0))
        val marked = Highlight(Color.YELLOW, "marked", rectangles, start = 6, length = 6)
        val highlight = layer.addHighlight(marked)
        val found = assertNotNull(page.highlight(highlight))
        assertEquals(DrawnHighlight(highlight, found.id, marked), found)

        layer.rename("sketch")
        layer.setVisible(false)
        val above = editor.addLayer("above")
        above.makeCurrent()
        assertEquals(above.id, editor.drawingLayer().id)
        val (shown, top) = Page.read(page.toBytes()).layers()
        assertEquals(listOf("sketch", "above"), listOf(shown.name, top.name))
        assertEquals(listOf(false, true), listOf(shown.isVisible, top.isVisible))
        assertTrue(top.isCurrent)
        // a slot names an item only on the page that handed it out; its id names it on every copy
        assertEquals(listOf(assertNotNull(page.stroke(kept)).id), shown.strokes.map { it.id })
        assertEquals("marked", shown.highlights.single().highlight.text)
        assertEquals(listOf(AUTHOR), page.authors)
        assertEquals(AUTHOR, shown.strokes.single().id.install)
    }

    @Test
    fun `text is typed, erased and formatted`() {
        val page = Page.blank(DeviceModel.RM02A)
        val editor = page.editAs(AUTHOR)
        assertNull(editor.text())
        val text = editor.textOrCreate(DeviceModel.RM02A)
        assertEquals(
            Text("", -576.0, 234.0, 1152f, TextWidth.WIDE, emptyList(), listOf(Paragraph(0, null))),
            page.text(),
        )
        text.setWidth(TextWidth.NARROW)
        assertEquals(TextWidth.NARROW, assertNotNull(page.text()).widthSetting)
        text.setWidth(TextWidth(9))
        assertEquals(TextWidth(9), assertNotNull(Page.read(page.toBytes()).text()).widthSetting)
        text.setWidth(TextWidth.NARROW)
        assertFailsWith<IllegalArgumentException> { text.setWidth(TextWidth(256)) }
        assertFailsWith<IllegalArgumentException> { text.setWidth(TextWidth(-1)) }
        assertEquals(TextWidth.NARROW, assertNotNull(page.text()).widthSetting)

        val since = page.version
        text.insert(0, "hello world")
        assertEquals(listOf(PageChange.TextSplice(0, 0, "hello world", emptyList())), page.changesSince(since).steps)
        text.replace(6, 11, "there")
        text.erase(0, 1)
        text.insert(0, "J")
        text.insertFormat(4, InlineFormat.BOLD_ON)
        text.insertFormatted(11, " bold", TextFormat.BOLD)
        text.setParagraphStyle(0, ParagraphStyle.HEADING)
        assertFailsWith<IllegalArgumentException> { text.setParagraphStyle(0, ParagraphStyle(256)) }
        val typed = assertNotNull(Page.read(page.toBytes()).text())
        assertEquals("Jello there bold", typed.text)
        assertEquals(InlineFormat.BOLD_ON, typed.formats.first().format)
        assertEquals(listOf(Paragraph(0, ParagraphStyle.HEADING)), typed.paragraphs)

        // UTF-16 offsets: an emoji is two
        text.insert(0, "😀")
        text.insert(2, "!")
        assertEquals("😀!Jello", assertNotNull(page.text()).text.take(8))
        assertFailsWith<TextException.NotOnCharBoundary> { text.insert(1, "x") }
        assertFailsWith<TextException.BadTextRange> { text.erase(5, 2) }
        assertFailsWith<IllegalArgumentException> { text.insert(-1, "x") }
    }

    @Test
    fun `what a page cannot take is refused and changes nothing`() {
        val page = Page.blank(DeviceModel.RM110)
        val editor = page.editAs(AUTHOR)
        val layer = editor.drawingLayer()
        val before = page.toBytes()
        assertEquals(99L, assertFailsWith<LayerException.SlotNotFound> { layer.erase(longArrayOf(99)) }.slot)
        assertFailsWith<LayerException.SlotNotFound> { layer.addStrokes(listOf(curve, curve), At.After(12345)) }
        assertContentEquals(before, page.toBytes())
        assertFailsWith<IllegalArgumentException> { NewStroke(Pen.BALLPOINT, Color.BLACK, FloatArray(5)) }
        assertNull(editor.layer(LayerId.fromBytes(ByteArray(25))))
        assertFailsWith<IllegalArgumentException> { LayerId.fromBytes(ByteArray(24)) }
        assertFailsWith<IllegalArgumentException> { InstallId.parse("not a uuid") }
    }

    @Test
    fun `a minted install id is new each time and edits a page`() {
        val first = InstallId.mint()
        val second = InstallId.mint()
        assertNotEquals(first, second)
        assertEquals(first, InstallId.parse(first.value))
        val page = Page.blank(DeviceModel.RM110)
        page.editAs(first).addLayer("mine")
        assertTrue(first in page.authors)
    }

    @Test
    fun `two copies edited apart merge into one page with both`() {
        val base = Page.blank(DeviceModel.RM110)
        val layer = base.editAs(AUTHOR).addLayer("Layer 2").id
        val start = base.toBytes()

        val ours = Page.read(start)
        ours.editAs(AUTHOR).layer(layer)!!.addStroke(line(10f))
        val theirs = Page.read(start)
        val theirLayer = assertNotNull(theirs.editAs(OTHER).layer(layer))
        theirLayer.addStroke(line(20f))
        theirLayer.rename("renamed")

        val before = ours.version
        ours.merge(theirs)
        val shown = assertNotNull(ours.layer(layer))
        assertEquals("renamed", shown.name)
        assertEquals(listOf(10f, 20f), shown.strokes.map { it.x(0) }.sorted())
        assertEquals(setOf(AUTHOR, OTHER), ours.authors.toSet())
        assertNotEquals(before, ours.version)
    }

    @Test
    fun `ids and versions compare by value`() {
        val page = Page.blank(DeviceModel.RM110)
        val stroke = page.editAs(AUTHOR).drawingLayer().addStroke(curve)
        val id = assertNotNull(page.stroke(stroke)).id
        assertEquals(id, DrawnId.fromBytes(id.toBytes()))
        assertEquals(id.hashCode(), DrawnId.fromBytes(id.toBytes()).hashCode())
        assertEquals("$AUTHOR:${id.counter}", id.toString())
        assertEquals(page.version, page.version)
    }

    @Test
    fun `a drawn id's counter reads past the signed range`() {
        val bytes = ByteArray(25) { index -> if (index >= 17) -1 else 0 }
        bytes[0] = 1
        assertEquals(ULong.MAX_VALUE, DrawnId.fromBytes(bytes).counter)
    }

    private companion object {
        val AUTHOR: InstallId = InstallId.parse("0b5a8c1e-6f7d-4a2b-9c3d-1e2f3a4b5c6d")
        val OTHER: InstallId = InstallId.parse("7d1f2e3a-4b5c-4d6e-8f90-a1b2c3d4e5f6")
    }
}
