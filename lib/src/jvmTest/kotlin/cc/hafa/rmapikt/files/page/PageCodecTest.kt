package cc.hafa.rmapikt.files.page

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every committed `.rm` page read, written back and shown: what the Kotlin decoder reads of
 * each version 6 page against what the Rust decoder of the same buffer read, kept under
 * `testdata/views`, and each merge pair under `testdata/rm` merged or refused as its entry in
 * `testdata/README.md` says.
 */
class PageCodecTest {
    private val rm = File(checkNotNull(System.getProperty("rmapi.testdata.rm")))

    private val committed = rm.listFiles { file -> file.name.endsWith(".rm") }.orEmpty().sortedBy { it.name }

    private val views = File(checkNotNull(System.getProperty("rmapi.testdata.views")))

    private val private = File(checkNotNull(System.getProperty("rmapi.testdata.private")))
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(".rm") }
        .sortedBy { it.path }
        .toList()

    private fun fixture(name: String): ByteArray = rm.resolve(name).readBytes()

    private fun check(file: File, golden: File?) {
        val bytes = file.readBytes()
        val page = Page.read(bytes)
        assertContentEquals(bytes, page.toBytes(), "${file.name} writes back to its own bytes")
        val changes = page.changesSince()
        assertTrue(changes.isReset)
        assertEquals(page.version, changes.version)
        assertTrue(page.changesSince(page.version).isEmpty)
        if (golden != null) {
            assertEquals(golden.readText(), shown(changes), "${file.name} reads as the Rust decoder read it")
        }
        val layers = page.layers()
        val drawn = changes.strokes.filterNotNull().map { it.slot }.toSet()
        assertEquals(drawn, layers.flatMap { layer -> layer.strokes.map { it.slot } }.filter { it in drawn }.toSet())
    }

    @TestFactory
    fun `every committed page reads, writes back and shows what the Rust decoder read`(): List<DynamicTest> {
        assertTrue(committed.size > 20, "no committed .rm fixtures")
        val legacy = setOf("version-3", "version-5")
        // the library buffers' fixtures sit beside the pages'; ItemsBufferTest reads those
        val read = views.listFiles().orEmpty().map { it.nameWithoutExtension }
            .filterNot { it.startsWith("library-") }
            .toSet()
        assertEquals(committed.map { it.nameWithoutExtension }.toSet() - legacy, read)
        return committed.map { file ->
            DynamicTest.dynamicTest(file.name) {
                if (file.nameWithoutExtension in legacy) {
                    val page = Page.read(file.readBytes())
                    assertContentEquals(file.readBytes(), page.toBytes())
                    assertTrue(page.isReadOnly)
                    assertEquals(file.nameWithoutExtension.removePrefix("version-").toInt(), page.legacyVersion)
                    assertEquals(1, page.layers().single().strokes.size)
                    assertFailsWith<EditException.ReadOnly> { page.editAs(AUTHOR).drawingLayer() }
                } else {
                    check(file, views.resolve("${file.nameWithoutExtension}.txt"))
                }
            }
        }
    }

    @TestFactory
    fun `every private page reads and writes back`(): List<DynamicTest> {
        assumeTrue(private.isNotEmpty(), "testdata/private/pages is absent")
        return private.map { file ->
            DynamicTest.dynamicTest("${file.parentFile.name}/${file.name}") {
                if (Page.read(file.readBytes()).legacyVersion == null) check(file, null)
            }
        }
    }

    private fun mergePair(case: String): Pair<Page, Page> =
        Page.read(fixture("merge-$case-ours.rm")) to Page.read(fixture("merge-$case-theirs.rm"))

    private fun Page.mergedWith(other: Page): Page = Page.read(toBytes()).also { it.merge(other) }

    @Test
    fun `each pair with no merge rule is refused whichever side comes first`() {
        val refused: Map<String, KClass<out MergeException>> = mapOf(
            "live-values" to MergeException.Values::class,
            "neighbors" to MergeException.Neighbors::class,
            "unknown-block" to MergeException.Differs::class,
            "scene-info-tail" to MergeException.Differs::class,
            "moved-author" to MergeException.Authors::class,
        )
        for ((case, kind) in refused) {
            val (ours, theirs) = mergePair(case)
            val before = ours.toBytes()
            assertEquals(kind, assertFailsWith<MergeException> { ours.merge(theirs) }::class, case)
            assertContentEquals(before, ours.toBytes(), case)
            assertEquals(kind, assertFailsWith<MergeException> { theirs.merge(ours) }::class, case)
        }
    }

    @Test
    fun `each pair with a merge rule merges whichever side comes first`() {
        for (case in listOf("text-box", "tombstone-forms", "compacted-run", "text")) {
            val (ours, theirs) = mergePair(case)
            assertTrue(ours.mergedWith(theirs).damage == null, case)
            assertTrue(theirs.mergedWith(ours).damage == null, case)
        }
        val (compacted, drawn) = mergePair("compacted-run")
        compacted.merge(drawn)
        assertContentEquals(fixture("merge-compacted-run-ours.rm"), compacted.toBytes())
        val (helo, hlo) = mergePair("text")
        assertEquals("halo!", assertNotNull(helo.mergedWith(hlo).text()).text)
        val (left, right) = mergePair("text-box")
        assertEquals(-468.0 to 936f, assertNotNull(left.mergedWith(right).text()).let { it.x to it.width })
        assertEquals(-468.0 to 936f, assertNotNull(right.mergedWith(left).text()).let { it.x to it.width })
    }

    @Test
    fun `bytes that are no page are refused with why`() {
        val notPage = "not a page at all, but long enough to hold a whole header".toByteArray()
        val refused = assertFailsWith<ReadException.NotRm> { Page.read(notPage) }
        assertContentEquals(notPage.copyOf(refused.header.size), refused.header)
        assertFailsWith<ReadException.TooShort> { Page.read(ByteArray(3)) }
        val legacy = Page.read(fixture("version-5.rm"))
        val unreadable = assertFailsWith<MergeException.Unreadable> { Page.blank(DeviceModel.RM110).merge(legacy) }
        assertEquals(MergeSide.THEIRS, unreadable.side)
        assertTrue(unreadable.error is ReadException.NotVersion6)
    }

    private companion object {
        val AUTHOR: InstallId = InstallId.parse("0b5a8c1e-6f7d-4a2b-9c3d-1e2f3a4b5c6d")

        fun hex(text: String): String = "x" + text.toByteArray().joinToString("") { "%02x".format(it) }

        fun bits(value: Float): String = "%08x".format(value.toRawBits())

        fun bits(value: Double): String = "%016x".format(value.toRawBits())

        fun <T> optional(value: T?, show: (T) -> String = { it.toString() }): String = value?.let(show) ?: "-"

        fun place(slot: Long): Long = slot and 0xffffffffL

        fun formats(marks: List<FormatMark>): String =
            marks.joinToString(" ", "[", "]") { "${it.offset}:${it.format.code}" }

        fun style(style: ParagraphStyle?): String = optional(style) { it.code.toString() }

        fun shown(item: Shown): String = when (item) {
            is Shown.Node -> "layer ${item.layer}"
            is Shown.Stroke -> "stroke ${place(item.slot)}"
            is Shown.Highlight -> "highlight ${place(item.slot)}"
            is Shown.Text -> "text ${place(item.slot)}"
        }

        fun step(change: PageChange): String = when (change) {
            is PageChange.NodeAdd -> "layerAdd ${change.parent} ${change.index} ${change.node}"
            is PageChange.NodeSet ->
                "layerSet ${change.node} ${optional(change.label, ::hex)} ${optional(change.visible)}"
            is PageChange.StrokeAdd -> "strokeAdd ${change.node} ${change.index} ${place(change.slot)}"
            is PageChange.HighlightAdd -> "highlightAdd ${change.node} ${change.index} ${place(change.slot)}"
            is PageChange.TextItemAdd -> "textItemAdd ${change.node} ${change.index} ${place(change.slot)}"
            is PageChange.ItemRemove -> "itemRemove ${change.node} ${change.index}"
            is PageChange.NodeReset ->
                "layerReset ${change.node} ${change.items.joinToString(", ", "[", "]", transform = ::shown)}"
            is PageChange.TextSplice ->
                "textSplice ${change.start} ${change.removed} ${hex(change.inserted)} ${formats(change.formats)}"
            is PageChange.TextReset -> when (val text = change.text) {
                null -> "textReset -"
                else -> "textReset ${hex(text.text)} ${formats(text.formats)} " +
                    "${text.styles.joinToString(" ", "[", "]", transform = ::style)} " +
                    "${bits(text.x)} ${bits(text.y)} ${bits(text.width)}"
            }
            is PageChange.ParagraphStyle -> "paragraphStyle ${change.paragraph} ${style(change.style)}"
            is PageChange.SceneInfo -> "scene ${optional(change.currentLayer)} ${optional(change.backgroundVisible)} " +
                "${optional(change.rootDocumentVisible)} ${optional(change.paperSize) { "${it.width}x${it.height}" }}"
        }

        /** [changes] as the Rust decoder's reading of the same buffer spells it in `testdata/views` */
        fun shown(changes: PageChanges): String = buildString {
            appendLine("page ${changes.version.number} ${changes.isReset}")
            for (change in changes.steps) appendLine(step(change))
            for ((index, stroke) in changes.strokes.withIndex()) {
                if (stroke == null) {
                    appendLine("stroke ${place(changes.strokeSlot(index))} erased")
                } else {
                    val bounds = optional(stroke.bounds) { bounds ->
                        listOf(bounds.minX, bounds.minY, bounds.maxX, bounds.maxY).joinToString(",", transform = ::bits)
                    }
                    val encoding = if (stroke.encoding == PointEncoding.FLOAT) 1 else 2
                    appendLine(
                        "stroke ${place(stroke.slot)} ${stroke.id} ${stroke.pen.code} ${stroke.color.code} " +
                            "${optional(stroke.colorRgba) { "%08x".format(it) }} ${bits(stroke.thicknessScale)} " +
                            "${bits(stroke.startingLength)} $encoding $bounds ${stroke.pointCount}",
                    )
                    for (point in stroke.storedPoints().asList().chunked(POINT_FIELDS)) {
                        appendLine(point.joinToString(" ", " ", transform = ::bits))
                    }
                }
            }
            for ((index, drawn) in changes.highlights.withIndex()) {
                if (drawn == null) {
                    appendLine("highlight ${place(changes.highlightSlot(index))} erased")
                } else {
                    val highlight = drawn.highlight
                    val rectangles = highlight.rectangles.joinToString(" ", "[", "]") { rectangle ->
                        listOf(rectangle.x, rectangle.y, rectangle.width, rectangle.height)
                            .joinToString(",", transform = ::bits)
                    }
                    appendLine(
                        "highlight ${place(drawn.slot)} ${drawn.id} ${highlight.color.code} " +
                            "${optional(highlight.colorRgba) { "%08x".format(it) }} ${optional(highlight.start)} " +
                            "${optional(highlight.length)} ${hex(highlight.text)} $rectangles",
                    )
                }
            }
        }
    }
}
