package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.ContentEditException
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A library's documents given page ids by list or by count, against a [FakeCloud]. */
class PageIdsTest {
    private val cloud = FakeCloud()

    private suspend fun load(name: String): Library {
        val client = Client.fromSession(
            cloud.newSession(),
            cloud.platform(MemoryBlobStore(), MemoryStateStore()),
            cloud.options(ClientOptions(name = name)),
        )
        return Library.load(client).also { it.sync() }
    }

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    @Test
    fun `a pdf's page ids are set by list and refused by count`(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("paper", "a pdf body".toByteArray()) }
        val library = load("host")
        val paper = assertNotNull(library.document(pdf))
        val ids = listOf("aaaaaaaa-0000-4000-8000-000000000000", "bbbbbbbb-0000-4000-8000-000000000000")
            .map(PageId::parse)
        val set = paper.setPages(ids)
        assertEquals(ids, set.pages().map { it.id })
        val added = set.addPage(PagePosition.END)
        assertEquals(ids + added.id, paper.pages().map { it.id })

        val duplicate = assertFailsWith<ContentException.Edit> { paper.setPages(listOf(ids[0], ids[0])) }
        assertEquals(ids[0], assertIs<ContentEditException.DuplicatePage>(duplicate.error).page)
        val hasPdf = assertFailsWith<ContentException.Edit> { paper.setPageCount(2) }
        assertIs<ContentEditException.HasPdf>(hasPdf.error)

        library.sync()
        val other = load("other")
        assertEquals(ids + added.id, assertNotNull(other.document(pdf)).pages().map { it.id })
    }

    @Test
    fun `an epub's page ids are set by count and reach the account`(): Unit = runBlocking {
        val epub = cloud.seed { epub("book", "an epub".toByteArray()) }
        val library = load("host")
        val book = assertNotNull(library.document(epub))
        assertEquals(3, book.setPageCount(3).pages().size)
        val kept = book.pages().map { it.id }
        assertEquals(kept.take(2), book.setPageCount(2).pages().map { it.id })
        assertFailsWith<IllegalArgumentException> { book.setPageCount(-1) }

        library.sync()
        val other = load("other")
        assertEquals(kept.take(2), assertNotNull(other.document(epub)).pages().map { it.id })
    }

    @Test
    fun `a last opened page past an epub's ids adds ids up to it`(): Unit = runBlocking {
        val epub = cloud.seed { epub("book", "an epub".toByteArray()) }
        val library = load("host")
        val book = assertNotNull(library.document(epub))
        val uploaded = book.setPageCount(1).pages().single().id
        val opened = book.setLastOpenedIndex(2)
        val ids = opened.pages().map { it.id }
        assertEquals(3, ids.size)
        assertEquals(uploaded, ids.first())
        assertEquals(2, opened.lastOpenedIndex)
        assertEquals(ids.last(), opened.lastOpenedPage()?.id)

        library.sync()
        val seen = assertNotNull(load("other").document(epub))
        assertEquals(ids, seen.pages().map { it.id })
        assertEquals(2, seen.lastOpenedIndex)
    }

    @Test
    fun `an epub that lists no page ids has id-less pages until it is given ids`(): Unit = runBlocking {
        val epub = cloud.seed { epub("book", "an epub".toByteArray()) }
        val library = load("host")
        val book = assertNotNull(library.document(epub))
        assertTrue(book.needsPageIds)
        assertEquals(listOf(BodyKind.EPUB), book.bodies)
        book.content().use { content ->
            assertTrue(content.needsPageIds(book.bodies))
            assertFalse(content.needsPageIds(listOf(BodyKind.EPUB, BodyKind.PDF)))
        }
        assertEquals(1, book.pageCount)
        val page = book.pages().single()
        assertEquals(listOf(null, 0, 0), listOf(page.id, page.index, page.sourcePage))
        assertNull(page.inkFile)
        assertNull(page.read())
        assertEquals(emptyList(), page.highlights())
        assertIs<ContentEditException.NoPageList>(assertFailsWith<ContentException.Edit> { page.addTag("x") }.error)
        assertEquals(epub, assertFailsWith<OpenPageException.NoPageIds> { page.open(DeviceModel.RM110) {} }.id)

        val given = book.givePageIds(2)
        assertFalse(given.needsPageIds)
        assertEquals(2, given.pageCount)
        val ids = given.pages().map { assertNotNull(it.id) }
        assertEquals(ids, given.givePageIds(5).pages().map { it.id })
    }
}

