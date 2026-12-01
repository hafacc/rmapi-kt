package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiFileName
import cc.hafa.rmapikt.ffi.FfiPutPageException
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.PageHighlights
import cc.hafa.rmapikt.files.PageLayer
import cc.hafa.rmapikt.files.PageMetadata
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClientFileTest {
    private val cloud = FakeCloud()
    private val client = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private suspend fun ref(id: ItemId): ItemRef<Kind> = client.listRefs().single { it.id == id }

    private suspend fun document(id: ItemId): DocumentRef = client.checkDocument(ref(id))

    @Test
    fun intoInnerLetsTheFileGoFromItsClient(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        val content = client.content(read)
        content.addTag("work")
        val (item, file) = content.intoInner()
        assertEquals(read, item)
        assertEquals(listOf("work"), file.tags?.map { it.name })
        assertTrue(file.hasEdits)

        val letGo = assertFailsWith<IllegalStateException> { content.push() }
        assertEquals("the file was closed or let go of with intoInner", letGo.message)
        assertFailsWith<IllegalStateException> { content.item }
        assertFailsWith<IllegalStateException> { content.intoInner() }
        assertFailsWith<IllegalStateException> { client.batch().add(content) }
        // the object let go of no longer reads or edits the file it handed out
        assertFailsWith<IllegalStateException> { content.tags }
        assertFailsWith<IllegalStateException> { content.addTag("home") }
        assertEquals(listOf("work"), file.tags?.map { it.name })
        assertEquals("ClientDocumentContent(not held)", content.toString())
        // closing the object let go of leaves the file it handed out
        content.close()
        assertEquals(listOf("work"), file.tags?.map { it.name })
        val written = client.putContent(read, file)
        assertEquals(listOf("work"), client.content(written).tags?.map { it.name })
    }

    @Test
    fun aSidecarLetGoOfNoLongerEditsTheFileItHandedOut(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val held = client.pageMetadata(document(id), pages.single())
        val (_, page, file) = held.intoInner()
        assertFailsWith<IllegalStateException> { held.setLayer(0, PageLayer("Ink")) }
        assertFailsWith<IllegalStateException> { held.layers }
        assertEquals(emptyList(), file.layers)
        assertEquals("ClientPageMetadata(not held $page)", held.toString())

        val metadata = client.metadata(document(id))
        metadata.intoInner()
        assertFailsWith<IllegalStateException> { metadata.name }
        assertFailsWith<IllegalStateException> { metadata.setName("x") }
        assertEquals("ClientMetadata(not held)", metadata.toString())
    }

    @Test
    fun aPutOfOneFileUnderTwoPagesNamesThem(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0), ByteArray(0))) }
        val (first, second) = pages
        val read = document(id)
        val layers = PageMetadata(listOf(PageLayer("Ink")))
        val twice = assertFailsWith<PutPageException.FileTwice> {
            client.putManyPageMetadata(read, mapOf(first to layers, second to layers))
        }
        assertEquals("one file object is under pages $first and $second of document $id", twice.message)
        assertEquals(id, twice.id)
        assertEquals(FileName.PageMetadata(second), twice.file)
        val highlights = PageHighlights()
        val again = assertFailsWith<PutPageException.FileTwice> {
            client.putManyHighlights(read, mapOf(first to highlights, second to highlights))
        }
        assertEquals(FileName.Highlights(second), again.file)
    }

    @Test
    fun theCoresRefusalOfAPageListedTwiceIsAFileTwice() {
        val id = ItemId.parse("aaaaaaaa-bbbb-4ccc-8ddd-000000000001")
        val page = PageId.parse("aaaaaaaa-bbbb-4ccc-8ddd-000000000002")
        val core = FfiPutPageException.FileTwice(id, FfiFileName.Highlights(page), "listed twice")
        val twice = assertIs<PutPageException.FileTwice>(core.public())
        assertEquals(id, twice.id)
        assertEquals(FileName.Highlights(page), twice.file)
        assertEquals("listed twice", twice.message)
    }
}
