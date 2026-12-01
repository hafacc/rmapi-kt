package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.AlreadyOpenException
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientPage
import cc.hafa.rmapikt.DocumentRef
import cc.hafa.rmapikt.OnConflict
import cc.hafa.rmapikt.OpenPageException
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.PushException
import cc.hafa.rmapikt.PutPageException
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pages a client holds, against the fake account: read, edited as the client, pushed or put
 * back, merged with the account's copy, and handed out one copy at a time.
 */
class ClientPageTest {
    private val cloud = FakeCloud()

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private val line = NewStroke(Pen.FINELINER_2, Color.BLACK, floatArrayOf(10f, 20f, 1f, 2f, 3f, 4f))

    private fun connect(): Client = Client(cloud.deviceToken, cloud.platform(), cloud.options())

    /** a notebook of [pages], its reference as [client] reads it, and its pages' ids */
    private suspend fun notebook(client: Client, pages: List<ByteArray>): Pair<DocumentRef, List<PageId>> {
        val (id, pageIds) = cloud.seed { notebook("notes", pages) }
        val ref = client.listRefs().single { it.id == id }
        return client.checkDocument(ref) to pageIds
    }

    private fun strokesOf(page: PageView): Int = page.layers().sumOf { it.strokes.size }

    @Test
    fun `a page is read, edited as the client, and put back`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val written = client.page(document, pages.single()).let { found ->
            val page = assertNotNull(found)
            page.use {
                assertEquals(document.id to pages.single(), page.document to page.id)
                page.edit().drawingLayer().addStroke(line)
                client.putPage(document, page.id, page)
            }
        }
        assertEquals(document.id, written.id)
        val read = assertNotNull(client.accountPage(written, pages.single()))
        assertEquals(1, strokesOf(read))
        assertContentEquals(read.toBytes(), cloud.file(document.id, "${document.id}/${pages.single()}.rm"))
    }

    @Test
    fun `a failed push leaves the page as it was, and a merging push takes both sides`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val page = assertNotNull(client.page(document, pages.single()))
        page.edit().drawingLayer().addStroke(line)

        // another install draws on the account's copy meanwhile
        val theirs = assertNotNull(client.accountPage(document, pages.single()))
        theirs.editAs(OTHER).drawingLayer().addStroke(line)
        val written = client.putPage(document, pages.single(), theirs)

        val changed = assertFailsWith<PushException.HashChanged> { page.push() }
        assertEquals(written, changed.currentOf(document))
        assertEquals(document, page.item)
        assertEquals(1, strokesOf(page))

        val pushed = page.push(OnConflict.MERGE)
        assertEquals(pushed, page.item)
        assertEquals(2, strokesOf(page))
        assertEquals(2, strokesOf(assertNotNull(client.accountPage(pushed, pages.single()))))
        page.close()
        assertFailsWith<IllegalStateException> { page.push() }
    }

    @Test
    fun `a pull merges the account's copy into the held page without a write`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        client.page(document, pages.single())!!.use { page ->
            page.edit().drawingLayer().addStroke(line)
            val theirs = assertNotNull(client.accountPage(document, pages.single()))
            theirs.editAs(OTHER).drawingLayer().addStroke(line)
            val written = client.putPage(document, pages.single(), theirs)

            cloud.resetTraffic()
            page.pull()
            assertEquals(0, cloud.traffic().rootWrites)
            assertEquals(written, page.item)
            assertEquals(2, strokesOf(page))
            assertTrue(OTHER in page.authors)
            page.push()
        }
    }

    @Test
    fun `a blank page of a page never drawn on is pushed as the account's first copy`() = runBlocking<Unit> {
        val client = connect()
        val (id, pages) = cloud.seed { notebook("notes", listOf(Page.blank(DeviceModel.RM110).toBytes())) }
        val undrawn = pages.single()
        cloud.removeFile(id, "$id/$undrawn.rm")
        val document = client.checkDocument(client.listRefs().single { it.id == id })
        val pushed = client.blankPage(document, undrawn, DeviceModel.RM110).use { page ->
            page.edit().drawingLayer().addStroke(line)
            page.push()
        }
        assertEquals(1, strokesOf(assertNotNull(client.accountPage(pushed, undrawn))))
    }

    @Test
    fun `the client hands out one copy of a page until it is closed`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val page = assertNotNull(client.page(document, pages.single()))
        val open = assertIs<OpenPageException.AlreadyOpen>(
            assertFailsWith<OpenPageException> { client.page(document, pages.single()) },
        )
        assertEquals(document.id to pages.single(), open.id to open.page)
        assertFailsWith<AlreadyOpenException> { client.blankPage(document, pages.single(), DeviceModel.RM110) }
        assertFailsWith<AlreadyOpenException> { client.adopt(document, pages.single(), Page.blank(DeviceModel.RM110)) }
        // a reader of the account's copy is not a holder
        assertNotNull(client.accountPage(document, pages.single()))
        page.close()
        page.close()
        assertFailsWith<IllegalStateException> { page.layers() }
        assertFailsWith<IllegalStateException> { page.edit().drawingLayer() }
        client.page(document, pages.single())?.close()
    }

    @Test
    fun `every drawn page is held at once, and written in one put`() = runBlocking<Unit> {
        val client = connect()
        val blank = Page.blank(DeviceModel.RM110).toBytes()
        val (document, pages) = notebook(client, listOf(blank, blank))
        val held = client.allPages(document)
        assertEquals(pages.toSet(), held.map { it.id }.toSet())
        assertFailsWith<OpenPageException.AlreadyOpen> { client.page(document, pages.first()) }
        for (page in held) page.edit().drawingLayer().addStroke(line)
        val written = client.putManyPages(document, held.associate { it.id to it })
        held.forEach(ClientPage::close)
        for (id in pages) assertEquals(1, strokesOf(assertNotNull(client.accountPage(written, id))))
        // the reference written over is out of date now
        assertFailsWith<PutPageException.HashChanged> { client.putPage(document, pages.first(), Page.read(blank)) }
    }

    @Test
    fun `a page made or read elsewhere is held as the client's own`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val made = Page.blank(DeviceModel.RM110)
        made.editAs(OTHER).drawingLayer().addStroke(line)
        client.adopt(document, pages.single(), made).use { adopted ->
            // adopt holds a copy: an edit of either leaves the other as it was
            adopted.edit().drawingLayer().addStroke(line)
            assertEquals(1, strokesOf(made))
            assertEquals(2, strokesOf(adopted))
        }
        val fresh = PageId.parse("cccccccc-dddd-4eee-8fff-0000000000ff")
        val blank = client.blankPage(document, fresh, DeviceModel.RM02A)
        assertEquals(DeviceModel.RM02A.screen.width.toLong(), assertNotNull(blank.paperSize).width)
        val (item, id, detached) = blank.intoInner()
        assertEquals(document to fresh, item to id)
        assertFailsWith<IllegalStateException> { blank.layers() }
        // a page let go of is a page of its own, and the client hands the id out again
        detached.editAs(OTHER).drawingLayer().addStroke(line)
        client.blankPage(document, fresh, DeviceModel.RM110).close()
    }

    @Test
    fun `a push or pull of a closed page says it is closed`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val page = assertNotNull(client.page(document, pages.single()))
        page.close()
        val closed = "the file is closed or no longer held with its client"
        assertEquals(closed, assertFailsWith<IllegalStateException> { page.push() }.message)
        assertEquals(closed, assertFailsWith<IllegalStateException> { page.pull() }.message)
        assertEquals(closed, assertFailsWith<IllegalStateException> { page.intoInner() }.message)
        val content = client.content(document)
        val many = assertFailsWith<IllegalStateException> { client.pushAll(listOf(content, page)) }
        assertEquals(closed, many.message)

        val again = assertNotNull(client.page(document, pages.single()))
        val batch = client.batch().add(again)
        again.close()
        val one = assertFailsWith<IllegalStateException> { batch.push() }
        assertEquals("one of the files is closed or no longer held with its client", one.message)
    }

    @Test
    fun `the account's copy merges into the held one`() = runBlocking<Unit> {
        val client = connect()
        val (document, pages) = notebook(client, listOf(Page.blank(DeviceModel.RM110).toBytes()))
        val page = assertNotNull(client.page(document, pages.single()))
        page.edit().drawingLayer().addStroke(line)

        // another install draws on the account's copy meanwhile
        val theirs = assertNotNull(client.accountPage(document, pages.single()))
        theirs.editAs(OTHER).drawingLayer().addStroke(line)
        val written = client.putPage(document, pages.single(), theirs)

        page.merge(assertNotNull(client.accountPage(written, pages.single())))
        assertEquals(2, strokesOf(page))
        assertTrue(OTHER in page.authors)
        client.putPage(written, page.id, page)
        page.close()
    }

    @Test
    fun `a page never drawn on is none, and one the document lacks is refused`() = runBlocking<Unit> {
        val client = connect()
        val (id, pages) = cloud.seed { notebook("notes", listOf(Page.blank(DeviceModel.RM110).toBytes())) }
        val undrawn = pages.single()
        cloud.removeFile(id, "$id/$undrawn.rm")
        val document = client.checkDocument(client.listRefs().single { it.id == id })
        assertNull(client.page(document, undrawn))
        assertNull(client.accountPage(document, undrawn))
        assertTrue(client.allPages(document).isEmpty())
        val missing = PageId.parse("cccccccc-dddd-4eee-8fff-0000000000fe")
        assertEquals(missing, assertFailsWith<OpenPageException.PageNotFound> { client.page(document, missing) }.page)
    }

    private companion object {
        val OTHER: InstallId = InstallId.parse("7d1f2e3a-4b5c-4d6e-8f90-a1b2c3d4e5f6")
    }
}
