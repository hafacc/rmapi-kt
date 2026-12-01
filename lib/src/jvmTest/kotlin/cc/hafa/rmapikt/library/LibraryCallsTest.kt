package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.PageSize
import cc.hafa.rmapikt.files.PageTemplate
import cc.hafa.rmapikt.files.Template as Definition
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.platform.StateStore
import cc.hafa.rmapikt.platform.StoreException
import cc.hafa.rmapikt.testing.FakeCloud
import cc.hafa.rmapikt.testing.SEEDED_AT
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Library calls that read through folders, store, archive, draw templates, erase and start fresh. */
class LibraryCallsTest {
    private val cloud = FakeCloud()

    private inner class Host {
        val state = MemoryStateStore()
        val blobs = MemoryBlobStore()

        fun client(): Client =
            Client.fromSession(cloud.newSession(), cloud.platform(blobs, state), cloud.options(ClientOptions()))

        suspend fun load(options: LibraryOptions = LibraryOptions()): Library = Library.load(client(), options)
    }

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private fun seedNotebook() {
        cloud.seed { notebook("notes", listOf(Page.blank(DeviceModel.RM110).toBytes())) }
    }

    private fun seedTemplate(name: String): ItemId = cloud.seed {
        val id = newItemId()
        val metadata = """{"createdTime":"$SEEDED_AT","lastModified":"$SEEDED_AT","parent":"",""" +
            """"pinned":false,"type":"TemplateType","visibleName":"$name"}"""
        item(
            id,
            mapOf(
                "$id.metadata" to metadata.toByteArray(),
                "$id.content" to "null".toByteArray(),
                "$id.template" to Definition.create(name).toBytes(),
            ),
        )
    }

    @Test
    fun `a document's files are stored for offline reading and it is archived`(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("paper", "a pdf body".toByteArray()) }
        val library = Host().load(LibraryOptions(fetchPages = false))
        library.sync()
        val document = assertNotNull(library.document(pdf))
        val body = assertNotNull(document.file(FileName.Role(FileRole.Body(BodyKind.PDF))))
        assertEquals(BodyKind.PDF, body.bodyKind)
        assertNull(assertNotNull(document.file(FileName.Role(FileRole.Content))).bodyKind)
        body.store()
        assertTrue(body.isStored())
        document.storeFiles()
        assertTrue(document.files.all { it.isStored() })
        assertEquals(emptyList(), document.tags)
        assertEquals(emptyList(), document.accountTags())
        assertEquals(1, document.pageCount)
        val archive = document.archive()
        assertContentEquals("PK".toByteArray(), archive.copyOf(2))
        val streamed = ByteArrayOutputStream().also { document.archive(it) }.toByteArray()
        assertContentEquals(archive, streamed)
        assertEquals(listOf(BodyKind.PDF), document.bodies)
    }

    @Test
    fun `descendants and the whole trash list everything inside, through folders`(): Unit = runBlocking {
        val library = Host().load()
        val outer = library.root().createFolder("outer")
        val inner = outer.createFolder("inner")
        val innermost = inner.createFolder("innermost")
        assertEquals(setOf(inner.id, innermost.id), outer.descendants().map { it.id }.toSet())
        assertEquals(emptyList(), innermost.descendants())
        outer.trash()
        assertEquals(listOf(outer.id), library.trash().children().map { it.id })
        assertEquals(setOf(outer.id, inner.id, innermost.id), library.trash().all().map { it.id }.toSet())

        val kept = library.root().createFolder("kept")
        val notInTrash = assertFailsWith<PurgeException.NotInTrash> { library.trash().purgeItems(listOf(kept.id)) }
        assertEquals(kept.id, notInTrash.id)
        val missing = ItemId.parse("00000000-0000-4000-8000-0000000000ff")
        assertFailsWith<PurgeException.NotHeld> { library.trash().purgeItems(listOf(inner.id, missing)) }
        assertNotNull(library.folder(inner.id))
        library.trash().purgeItems(listOf(inner.id))
        assertNull(library.folder(inner.id))
        assertEquals(listOf(outer.id), library.trash().children().map { it.id })
    }

    @Test
    fun `a failure of the platform's state store comes back as what the store threw`(): Unit = runBlocking {
        val failure = StoreException("the disk is full")
        val state = object : StateStore by MemoryStateStore() {
            override suspend fun append(records: List<ByteArray>): Unit = throw failure

            override suspend fun replace(snapshot: ByteArray): Unit = throw failure
        }
        val client = Client.fromSession(cloud.newSession(), cloud.platform(MemoryBlobStore(), state), cloud.options())
        val library = Library.load(client)
        library.root().createFolder("unsaved")
        val refused = assertFailsWith<PlatformException> { library.save() }
        assertSame(failure, refused.cause)
        assertSame(failure, refused.storeError())
        assertTrue("the disk is full" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a template item draws as its definition, and one it does not hold or only the tablet has does not`(): Unit =
        runBlocking {
            val id = seedTemplate("ruled")
            val library = Host().load()
            library.sync()
            assertEquals(emptyList(), assertNotNull(library.template(id)).tags)
            val screen = PageSize(1404f, 1872f)
            val drawing = library.templateDrawing(PageTemplate.Account(id, false), screen)
            assertEquals(1404f to 1872f, drawing.width to drawing.height)
            val missing = PageTemplate.Account(ItemId.parse("00000000-0000-4000-8000-0000000000ff"), false)
            val notHeld = assertFailsWith<DrawingException.NotHeld> { library.templateDrawing(missing, screen) }
            assertEquals(missing.id, notHeld.id)
            val onTablet = PageTemplate.OnTablet("P Grid")
            assertFailsWith<DrawingException.OnTablet> { library.templateDrawing(onTablet, screen) }
        }

    @Test
    fun `erasing a platform empties its store and state, and the library loads empty`(): Unit = runBlocking {
        seedNotebook()
        val host = Host()
        val saved = host.load()
        saved.sync()
        saved.save()
        assertTrue(host.blobs.size > 0)
        Library.erase(cloud.platform(host.blobs, host.state))
        assertEquals(0, host.blobs.size)
        assertNull(host.state.load().snapshot)
        val fresh = host.load()
        assertEquals(0, fresh.entries().size)
        fresh.sync()
        assertEquals(1, fresh.entries().size)
    }

    @Test
    fun `a load of state that does not read starts fresh once, in place`(): Unit = runBlocking {
        seedNotebook()
        val host = Host()
        host.state.replace("not a snapshot".toByteArray())
        val client = host.client()
        val failed = assertFailsWith<LoadException.Malformed> { Library.load(client) }
        assertTrue(client.deviceId.value.isNotEmpty(), "the client works on its own")
        val fresh = failed.startFresh()
        assertSame(fresh, Library.load(client))
        assertNull(host.state.load().snapshot)
        assertEquals(0, fresh.entries().size)
        fresh.sync()
        assertEquals(1, fresh.entries().size)
        assertFailsWith<IllegalStateException> { failed.startFresh() }
    }

    @Test
    fun `a failed load closed or of a client in use does not start fresh`(): Unit = runBlocking {
        val host = Host()
        host.state.replace("not a snapshot".toByteArray())
        val client = host.client()
        assertFailsWith<LoadException.Malformed> { Library.load(client) }.close()
        val again = assertFailsWith<LoadException.Malformed> { Library.load(client) }
        again.close()
        assertFailsWith<IllegalStateException> { again.startFresh() }
        val third = assertFailsWith<LoadException.Malformed> { Library.load(client) }
        host.state.clear()
        Library.load(client)
        assertIs<LoadException.InUse>(assertFailsWith<LoadException> { third.startFresh() })
    }
}
