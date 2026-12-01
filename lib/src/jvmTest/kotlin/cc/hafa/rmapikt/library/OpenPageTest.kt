package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.NewStroke
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pages open for writing in a library: kept apart while open, merged after, kept as conflicts when they cannot be. */
class OpenPageTest {
    private val cloud = FakeCloud()

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private suspend fun library(name: String): Library = Library.load(
        Client.fromSession(
            cloud.newSession(),
            cloud.platform(MemoryBlobStore(), MemoryStateStore()),
            cloud.options(ClientOptions(name = name)),
        ),
    ).also { it.sync() }

    private fun seedNotebook(): Pair<ItemId, PageId> {
        val (id, pages) = cloud.seed { notebook("notes", listOf(Page.blank(DeviceModel.RM110).toBytes())) }
        return id to pages.single()
    }

    private fun line(color: Color): NewStroke = NewStroke(Pen.BALLPOINT_2, color, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))

    private suspend fun Library.page(document: ItemId, page: PageId): DocumentPage =
        assertNotNull(assertNotNull(document(document)).page(page))

    private fun Page.colors(): List<Color> =
        changesSince().strokes.filterNotNull().map { it.color }.sortedBy { it.code }

    @Test
    fun `edits stay the page's own until its block ends, which merges them into the library`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val library = library("writer")
        val page = library.page(notebook, pageId)
        val before = library.version
        page.open(DeviceModel.RM110) { open ->
            val layer = open.edit().addLayer("Layer 2")
            layer.addStrokes(listOf(line(Color.BLACK), line(Color.BLACK), line(Color.BLACK)))
            layer.rename("more")
            assertEquals(before, library.version)
            assertNull(page.read()?.changesSince()?.strokes?.firstOrNull())
        }
        assertTrue(library.version != before)
        assertEquals(listOf(notebook), assertNotNull(library.changesSince(before)).changed.map { it.id })
        val merged = assertNotNull(page.read())
        assertEquals("more", merged.layers().last().name)
        assertEquals(3, merged.changesSince().strokes.size)
    }

    @Test
    fun `a page open through a sync is left alone and merges with another device's edits once its block ends`(): Unit =
        runBlocking {
            val (notebook, pageId) = seedNotebook()
            val library = library("tablet")
            val phone = library("phone")
            val page = library.page(notebook, pageId)
            page.open(DeviceModel.RM110) { open ->
                val layer = open.edit().drawingLayer()
                layer.addStroke(line(Color.BLACK))
                phone.page(notebook, pageId).open(DeviceModel.RM110) { phonePage ->
                    phonePage.edit().drawingLayer().addStroke(line(Color.BLUE))
                }
                phone.sync()
                val drawn = open.version
                assertEquals(emptyList(), library.sync().report.merged)
                assertTrue(open.changesSince(drawn).strokes.isEmpty())
                layer.addStroke(line(Color.GRAY))
            }
            assertEquals(listOf(DocumentFile(notebook, EditableFile.Page(pageId))), library.sync().report.merged)
            phone.sync()
            val colors = listOf(Color.BLACK, Color.GRAY, Color.BLUE).sortedBy { it.code }
            assertEquals(colors, assertNotNull(page.read()).colors())
            assertEquals(colors, assertNotNull(phone.page(notebook, pageId).read()).colors())
            assertContentEquals(
                assertNotNull(page.read()).toBytes(),
                assertNotNull(phone.page(notebook, pageId).read()).toBytes(),
            )
        }

    @Test
    fun `a page deleted elsewhere while open is kept as a conflict, and a purged document is put back`(): Unit =
        runBlocking {
            val (notebook, pageId) = seedNotebook()
            val library = library("tablet")
            val phone = library("phone")
            val page = library.page(notebook, pageId)
            page.open(DeviceModel.RM110) { open ->
                open.edit().drawingLayer().addStroke(line(Color.BLACK))
                val phoneDocument = assertNotNull(phone.document(notebook))
                phoneDocument.addPage(PagePosition.END)
                assertNotNull(phoneDocument.page(pageId)).delete()
                phone.sync()
                library.sync()
            }
            val conflict = library.conflicts().single()
            assertEquals(notebook, conflict.file.id)
            assertEquals(EditableFile.Page(pageId), conflict.file.file)
            assertEquals(1, Page.read(conflict.bytes()).changesSince().strokes.size)
            assertEquals(ConflictReason.PageDeleted, library.sync().report.conflicts.single().reason)
            assertTrue(conflict.discard())
            assertEquals(emptyList(), library.conflicts())

            val other = assertNotNull(library.document(notebook)).pages().single()
            other.open(DeviceModel.RM110) { open ->
                open.edit().drawingLayer().addStroke(line(Color.BLACK))
                assertNotNull(phone.document(notebook)).trash().purge()
                phone.sync()
                assertEquals(listOf(notebook), library.sync().report.recovered)
            }
            val restored = library.sync().report
            assertEquals(emptyList(), restored.conflicts)
            assertEquals(listOf(DocumentFile(notebook, EditableFile.Page(assertNotNull(other.id)))), restored.merged)
            phone.sync()
            assertIs<Document>(phone.document(notebook))
        }
}
