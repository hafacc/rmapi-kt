package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.AccountException
import cc.hafa.rmapikt.AccountId
import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.DeviceId
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.DocumentOptions
import cc.hafa.rmapikt.DownloadProgress
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.OnConflict
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.files.ContentField
import cc.hafa.rmapikt.files.DocumentKind
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.Template as Definition
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.NewStroke
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.platform.Blob
import cc.hafa.rmapikt.passMillisecond
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.Downloaded
import cc.hafa.rmapikt.platform.FileBlobStore
import cc.hafa.rmapikt.platform.FileStateStore
import cc.hafa.rmapikt.platform.HandoffBlobStore
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.Request
import cc.hafa.rmapikt.testing.FakeCloud
import cc.hafa.rmapikt.testing.SEEDED_AT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Throttler
import okio.buffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The offline library against a [FakeCloud]: edits made offline, saved, reloaded, synced and seen elsewhere. */
class LibraryTest {
    private val cloud = FakeCloud()

    /** what an app keeps between runs: its saved state and its blobs */
    private inner class Host(val name: String = "host", val device: DeviceId = cloud.deviceId) {
        val state = MemoryStateStore()
        val blobs = MemoryBlobStore()

        fun client(): Client = Client.fromSession(
            cloud.newSession(device),
            cloud.platform(blobs, state),
            // libraries of one device each name their client, so their page edits stay apart
            cloud.options(ClientOptions(name = name)),
        )

        suspend fun load(options: LibraryOptions = LibraryOptions()): Library = Library.load(client(), options)
    }

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private fun seedNotebook(): Pair<ItemId, PageId> {
        val (id, pages) = cloud.seed { notebook("notes", listOf(Page.blank(DeviceModel.RM110).toBytes())) }
        return id to pages.single()
    }

    private fun line(x: Float): NewStroke = NewStroke(Pen.BALLPOINT_2, Color.BLACK, floatArrayOf(x, 0f, 1f, 2f, 3f, 4f))

    private fun Page.strokeCount(): Int = changesSince().strokes.count { it != null }

    @Test
    fun `a library refuses a store that keeps no body`(): Unit = runBlocking {
        val client = Client.fromSession(cloud.newSession(), cloud.platform(HandoffBlobStore()), cloud.options())
        val refused = assertFailsWith<IllegalArgumentException> { Library.load(client) }
        assertTrue("FileBlobStore" in refused.message.orEmpty())
        assertEquals(emptyList(), client.listRefs())
    }

    @Test
    fun `offline edits are saved, reloaded, synced and seen by a second library`(): Unit = runBlocking {
        val (notebook, page) = seedNotebook()
        val host = Host()
        val first = Library.load(host.client())
        first.sync()
        val document = assertNotNull(first.document(notebook))
        assertEquals("notes", document.name)
        assertSame(Top.ROOT, document.top)

        val renamed = document.rename("renamed").star(true).addTag("kept")
        val folder = first.root().createFolder("made offline")
        val moved = renamed.moveTo(folder)
        assertEquals(folder.id, assertIs<Folder>(moved.parent).id)
        assertEquals(listOf("kept"), moved.tags)
        assertEquals(emptyList(), moved.accountContent()?.tags.orEmpty().map { it.name })
        assertTrue(moved.starred)
        assertTrue(first.unsent > 0)
        first.save()

        val reloaded = host.load()
        assertEquals(first.unsent, reloaded.unsent)
        assertEquals("renamed", assertNotNull(reloaded.document(notebook)).name)
        val outcome = assertIs<SyncOutcome.Synced>(reloaded.sync())
        assertTrue(outcome.sent > 0)
        assertEquals(0, reloaded.unsent)
        val held = assertNotNull(cloud.item(notebook))
        assertEquals("renamed", held.name)
        assertEquals(listOf("kept"), assertNotNull(reloaded.document(notebook)).tags)
        assertEquals(Parent.Folder(folder.id), held.parent)

        val other = Host().load()
        other.sync()
        val seen = assertNotNull(other.document(notebook))
        assertEquals("renamed", seen.name)
        assertEquals(folder.id, assertIs<Folder>(seen.parent).id)
        assertEquals(listOf(seen.id), assertNotNull(other.folder(folder.id)).children().map { it.id })
        assertEquals(listOf(page), seen.pages().map { it.id })
    }

    @Test
    fun `a page drawn on in the library shows at once, reaches the account and merges elsewhere`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val drawing = Host("drawing").load()
        val reading = Host("reading").load()
        drawing.sync()
        reading.sync()

        val page = assertNotNull(assertNotNull(drawing.document(notebook)).page(pageId))
        val slot = page.open(DeviceModel.RM110) { open ->
            assertFailsWith<OpenPageException.AlreadyOpen> { page.open(DeviceModel.RM110) {} }
            open.edit().drawingLayer().addStroke(line(1f))
        }
        assertEquals(1, assertNotNull(page.read()).strokeCount())
        assertNotNull(page.read()).stroke(slot)
        drawing.sync()
        assertEquals(1, Page.read(assertNotNull(cloud.file(notebook, "$notebook/$pageId.rm"))).strokeCount())

        val readingPage = assertNotNull(assertNotNull(reading.document(notebook)).page(pageId))
        readingPage.open(DeviceModel.RM110) { it.edit().drawingLayer().addStroke(line(2f)) }
        reading.sync()
        assertEquals(2, assertNotNull(readingPage.read()).strokeCount())
        drawing.sync()
        assertEquals(2, assertNotNull(page.read()).strokeCount())
    }

    @Test
    fun `a page's block that throws still merges the page and keeps its failure`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val library = Host().load()
        library.sync()
        val page = assertNotNull(assertNotNull(library.document(notebook)).page(pageId))
        val thrown = assertFailsWith<IllegalStateException> {
            page.open(DeviceModel.RM110) { open ->
                open.edit().drawingLayer().addStroke(line(1f))
                error("the block failed")
            }
        }
        assertEquals("the block failed", thrown.message)
        assertEquals(1, assertNotNull(page.read()).strokeCount())
        page.open(DeviceModel.RM110) {}
    }

    @Test
    fun `page list edits show at once and reach the account`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val library = Host().load()
        library.sync()
        val document = assertNotNull(library.document(notebook))
        val original = assertNotNull(document.page(pageId))

        val added = document.addPage(PagePosition.START)
        assertEquals(listOf(added.id, pageId), document.pages().map { it.id })
        val after = original.addPageAfter()
        assertEquals(listOf(added.id, pageId, after.id), document.pages().map { it.id })
        added.moveAfter(after)
        assertEquals(listOf(pageId, after.id, added.id), document.pages().map { it.id })
        original.setLastOpened()
        assertEquals(original, document.lastOpenedPage())
        assertEquals(0, library.document(notebook)?.lastOpenedIndex)
        val reopened = document.setLastOpenedIndex(2)
        assertEquals(2, reopened.lastOpenedIndex)
        assertEquals(added.id, reopened.lastOpenedPage()?.id)
        original.setLastOpened()
        after.delete()
        after.delete()
        assertFailsWith<ContentException.PageNotFound> { after.addTag("gone") }

        library.sync()
        val other = Host().load()
        other.sync()
        val seen = assertNotNull(other.document(notebook))
        assertEquals(listOf(pageId, added.id), seen.pages().map { it.id })
        assertEquals(pageId, seen.lastOpenedPage()?.id)
    }

    @Test
    fun `a page index is set on a document that lists no pages yet`(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("paper", "a pdf body".toByteArray()) }
        val library = Host().load()
        library.sync()
        val document = assertNotNull(library.document(pdf))
        assertNull(document.pages().single().id)

        val opened = document.setLastOpenedIndex(4)
        assertEquals(4, opened.lastOpenedIndex)
        assertNull(opened.lastOpenedPage())
        assertFailsWith<IllegalArgumentException> { document.setLastOpenedIndex(-1) }

        library.sync()
        val other = Host("other").load()
        other.sync()
        assertEquals(4, other.document(pdf)?.lastOpenedIndex)

        document.trash().purge()
        assertEquals(pdf, assertFailsWith<ContentException.NotHeld> { document.setLastOpenedIndex(0) }.id)
    }

    @Test
    fun `a document keeps its body and lists its files`(): Unit = runBlocking {
        val body = "a pdf body".toByteArray()
        val pdf = cloud.seed { pdf("paper", body) }
        val library = Host().load()
        library.sync()
        val document = assertNotNull(library.document(pdf))
        assertEquals(DocumentKind.PDF, document.kind)

        val read = document.body()
        assertEquals(BodyKind.PDF, read.kind)
        assertContentEquals(body, read.bytes)
        assertEquals(body.size.toLong(), document.localSizeBytes())
        val file = assertNotNull(document.bodyFile())
        assertEquals(FileName.Role(FileRole.Body(BodyKind.PDF)), file.name)
        assertContentEquals(body, file.bytes())
        assertEquals(body.size.toLong(), file.size)
        assertEquals(
            setOf(FileRole.Content, FileRole.Metadata, FileRole.Body(BodyKind.PDF)),
            document.files.map { assertIs<FileName.Role>(it.name).role }.toSet(),
        )
        assertEquals(document.accountSizeBytes, document.files.sumOf { it.size })
        val stored = document.storeBody()
        assertEquals(BodyKind.PDF, stored.kind)
        assertEquals(body.size.toLong(), stored.size)
        assertIs<BodyException.NoBody>(assertFailsWith<BodyException> { document.body(BodyKind.EPUB) })
    }

    @Test
    fun `a body reports its bytes as it arrives, and a cancelled download stops partway`(): Unit = runBlocking {
        val body = ByteArray(64 * 1024) { it.toByte() }
        val size = body.size.toLong()
        val seeded = cloud.seed { pdf("big", body) }
        val stopped = CompletableDeferred<Unit>()
        val slow = AtomicBoolean(false)
        // once slow, the next blob read sends 10 KiB a second
        val throttled = cloud.httpClient.newBuilder().apply {
            interceptors().add(0) { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().method == "GET" && "/sync/v3/files/" in chain.request().url.encodedPath &&
                    slow.getAndSet(false)
                ) {
                    val throttler = Throttler().apply { bytesPerSecond(10 * 1024L, 1024L, 1024L) }
                    val body = throttler.source(response.body.source()).buffer()
                    response.newBuilder().body(body.asResponseBody(null, response.body.contentLength())).build()
                } else {
                    response
                }
            }
        }.build()
        val base = OkHttpPlatform(MemoryBlobStore(), MemoryStateStore(), throttled)
        val watched = object : Platform by base {
            override suspend fun download(request: Request, received: (bytes: Long) -> Unit): Downloaded = try {
                base.download(request, received)
            } catch (cancelled: CancellationException) {
                stopped.complete(Unit)
                throw cancelled
            }
        }
        val library = Library.load(Client.fromSession(cloud.newSession(), watched, cloud.options()))
        library.sync()
        val document = assertNotNull(library.document(seeded))

        slow.set(true)
        val arrived = CompletableDeferred<Unit>()
        val download = async { document.storeBody(onProgress = { if (it.received > 0) arrived.complete(Unit) }) }
        withTimeout(5.seconds) { arrived.await() }
        // the whole body would take over six seconds more
        withTimeout(2.seconds) {
            download.cancelAndJoin()
            stopped.await()
        }
        val file = assertNotNull(document.bodyFile())
        assertFalse(file.isStored(), "nothing of a cancelled download is stored")

        val heard = mutableListOf<DownloadProgress>()
        document.storeBody(onProgress = { heard += it })
        assertEquals(DownloadProgress(size, size), heard.last())
        assertTrue(heard.all { it.size == size })
        heard.clear()
        file.store { heard += it }
        assertEquals(listOf(DownloadProgress(size, size)), heard, "a held body is whole at once")
    }

    @Test
    fun `documents are created offline from given or stored bodies, their fields set, and sent`(): Unit = runBlocking {
        val body = "a pdf body".toByteArray()
        val seeded = cloud.seed { pdf("seeded", body) }
        val library = Host().load()
        library.sync()
        val folder = library.root().createFolder("papers")

        val given = folder.createDocument(
            "given",
            DocumentBody.Given(Body.Bytes("given bytes".toByteArray()), BodyKind.PDF),
            DocumentOptions(starred = true),
        )
        assertEquals(folder.id, assertIs<Folder>(given.parent).id)
        assertTrue(given.starred)
        assertEquals(DocumentKind.PDF, given.kind)
        assertContentEquals("given bytes".toByteArray(), given.body().bytes)

        val stored = assertNotNull(library.document(seeded)).storeBody()
        assertEquals(body.size.toLong(), stored.size)
        val copy = library.root().createDocument("copy", DocumentBody.Stored(stored))
        assertContentEquals(body, copy.body().bytes)

        val scaled = copy.setField(ContentField.TextScale(1.5))
        assertEquals(copy.id, scaled.id)
        assertEquals(1.5, scaled.content().textScale)

        folder.trash().purge()
        assertIs<CreateException.NotHeld>(
            assertFailsWith<CreateException> { folder.createDocument("gone", DocumentBody.Stored(stored)) },
        )

        library.sync()
        assertEquals("given", assertNotNull(cloud.item(given.id)).name)
        val other = Host().load()
        other.sync()
        assertEquals(1.5, assertNotNull(other.document(copy.id)).content().textScale)
        assertContentEquals(body, assertNotNull(other.document(copy.id)).body().bytes)
    }

    @Test
    fun `entries and the changes after a version keep a screen's own copy current`(): Unit = runBlocking {
        val (notebook, _) = seedNotebook()
        val folderId = cloud.seed { folder("a folder") }
        val library = Host().load()
        library.sync()

        val start = library.entries()
        assertEquals(library.version, start.version)
        assertEquals(setOf(notebook, folderId), start.map { it.id }.toSet())
        val held = start.associateTo(mutableMapOf()) { it.id to it.name }
        for (entry in start) {
            assertEquals(assertNotNull(cloud.item(entry.id)).hash, entry.hash)
            assertEquals(SEEDED_AT, entry.modifiedAt)
            assertEquals(false, entry.starred)
            assertSame(Top.ROOT, entry.top)
            assertIs<Root>(entry.parent)
        }
        assertEquals(cloud.fileNames(notebook).size, assertNotNull(library.document(notebook)).files.size)

        assertNotNull(library.document(notebook)).rename("renamed")
        val renamed = assertNotNull(library.changesSince(start.version))
        assertEquals(listOf(notebook), renamed.changed.map { it.id })
        assertEquals("renamed", renamed.changed.single().name)
        assertEquals(emptyList(), renamed.removed)

        val folder = assertNotNull(library.folder(folderId))
        assertNotNull(library.document(notebook)).moveTo(folder)
        folder.trash()
        val made = library.root().createFolder("made here")
        library.root().createFolder("made and purged").trash().purge()
        val delta = assertNotNull(library.changesSince(start.version))
        assertEquals(library.version, delta.version)
        delta.changed.forEach { held[it.id] = it.name }
        delta.removed.forEach(held::remove)
        assertEquals(library.entries().associate { it.id to it.name }, held)
        val trashed = delta.changed.single { it.id == notebook }
        assertSame(Top.TRASH, trashed.top)
        assertEquals(folderId, assertIs<Folder>(trashed.parent).id)
        assertTrue(made.id in held)
        assertEquals(listOf(folderId), library.trash().children().map { it.id })
    }

    @Test
    fun `changes says when the library changes until collection stops`(): Unit = runBlocking {
        val library = Host().load()
        val seen = Channel<LibraryVersion>(Channel.UNLIMITED)
        val started = CompletableDeferred<Unit>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) {
            started.complete(Unit)
            library.changes().collect(seen::send)
        }
        started.await()
        library.root().createFolder("made")
        assertEquals(library.version, withTimeout(10.seconds) { seen.receive() })
        collecting.cancelAndJoin()
        library.signOut()
    }

    @Test
    fun `changes resumes from a version read earlier`(): Unit = runBlocking {
        val library = Host().load()
        val read = library.entries()
        library.root().createFolder("made before collecting")
        val resumed = withTimeout(10.seconds) { library.changes(read.version).first() }
        assertEquals(library.version, resumed)
        library.signOut()
    }

    @Test
    fun `an editable file names its file`() {
        val page = PageId.parse("cccccccc-dddd-4eee-8fff-999999999999")
        assertEquals(FileName.Role(FileRole.Content), EditableFile.Content.fileName)
        assertEquals(FileName.Page(page), EditableFile.Page(page).fileName)
        assertEquals(FileName.Role(FileRole.Template), EditableFile.Template.fileName)
    }

    @Test
    fun `a handle acts by id and fails once the library no longer holds its item`(): Unit = runBlocking {
        val library = Host().load()
        val folder = library.root().createFolder("doomed")
        val stale = folder.rename("renamed")
        assertEquals("doomed", folder.name)
        assertEquals("renamed", stale.name)
        folder.trash().purge()
        assertNull(library.entry(folder.id))
        assertEquals(folder.id, assertFailsWith<NotHeldException> { folder.rename("again") }.id)
        val notHeld = assertFailsWith<MoveException> { folder.moveTo(library.root()) }
        assertEquals(folder.id, assertIs<MoveException.NotHeld>(notHeld).id)
        val again = Library.load(library.client)
        assertSame(library, again)
        val home = again.root().createFolder("home")
        val moved = library.root().createFolder("moved").moveTo(home)
        assertEquals(home.id, assertIs<Folder>(moved.parent).id)
        val other = Host().load()
        val foreign = other.root().createFolder("elsewhere")
        assertIs<MoveException.ParentInOtherLibrary>(
            assertFailsWith<MoveException> { library.root().createFolder("here").moveTo(foreign) },
        )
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
    fun `a template is listed, its definition read offline, edited, put and synced`(): Unit = runBlocking {
        val id = seedTemplate("ruled")
        val first = Host().load()
        first.sync()
        val template = assertNotNull(first.template(id))
        assertNull(first.document(id))
        assertNull(first.folder(id))
        assertEquals(listOf(id), first.root().children().filterIsInstance<LibraryTemplate>().map { it.id })
        assertIs<LibraryTemplate>(first.entries().single { it.id == id })

        val definition = template.definition()
        assertEquals("ruled", definition.name)
        val put = template.putDefinition(definition.setAuthor("me"))
        assertFalse(definition.hasEdits)
        assertEquals("me", put.definition().author)
        assertTrue(first.unsent > 0)
        assertIs<SyncOutcome.Synced>(first.sync())
        assertEquals(0, first.unsent)
        assertEquals("me", Definition.parse(assertNotNull(cloud.file(id, "$id.template"))).author)

        val other = Host().load()
        other.sync()
        assertEquals("me", assertNotNull(other.template(id)).definition().author)
    }

    @Test
    fun `a template's definition is read and edited with the account out of reach`(): Unit = runBlocking {
        val id = seedTemplate("ruled")
        val library = Host().load()
        library.sync()
        cloud.dropRequests(Int.MAX_VALUE)
        val template = assertNotNull(library.template(id))
        val definition = template.definition()
        assertEquals("ruled", definition.name)
        assertEquals("me", template.putDefinition(definition.setAuthor("me")).definition().author)

        cloud.dropRequests(0)
        library.sync()
        assertEquals("me", Definition.parse(assertNotNull(cloud.file(id, "$id.template"))).author)
    }

    @Test
    fun `a template's definition edited on both sides merges, the later edit winning`(): Unit = runBlocking {
        val id = seedTemplate("ruled")
        val library = Host().load()
        library.sync()
        cloud.writeFile(id, "$id.template", Definition.create("ruled").setAuthor("there").toBytes())
        passMillisecond()
        val template = assertNotNull(library.template(id))
        template.putDefinition(template.definition().setLabels(listOf("mine")).setAuthor("here"))

        val outcome = library.sync()
        assertEquals(listOf(OverwrittenFields(id, listOf("author"))), outcome.report.overwritten)
        val merged = assertNotNull(library.template(id)).definition()
        assertEquals("here", merged.author)
        assertEquals(listOf("mine"), merged.labels)
        assertEquals(emptyList(), library.conflicts())
    }

    @Test
    fun `a template's definition edits that cannot be read are kept as a conflict until discarded`(): Unit =
        runBlocking {
            val id = seedTemplate("ruled")
            val original = assertNotNull(cloud.file(id, "$id.template"))
            val host = Host()
            val library = host.load()
            library.sync()
            val template = assertNotNull(library.template(id))
            template.putDefinition(template.definition().setAuthor("me"))
            host.blobs.put(listOf(Blob(FileHash.of(original), "not json".toByteArray())))

            val outcome = library.sync()
            val reported = outcome.report.conflicts.single()
            assertEquals(id, reported.id)
            assertEquals(EditableFile.Template, reported.file)
            val kept = library.conflicts().single()
            assertEquals(kept.file, library.conflicts().single().file)
            assertEquals(EditableFile.Template, kept.file.file)
            assertTrue(kept.discard())
            assertEquals(emptyList(), library.conflicts())
            assertEquals(0, library.unsent)
            assertEquals("", Definition.parse(assertNotNull(cloud.file(id, "$id.template"))).author)
        }

    @Test
    fun `a template is created offline, trashed, restored and purged`(): Unit = runBlocking {
        val library = Host().load()
        val folder = library.root().createFolder("templates")
        val made = folder.createTemplate(Definition.create("dotted").setAuthor("me"))
        assertEquals("dotted", made.name)
        assertEquals(folder.id, assertIs<Folder>(made.parent).id)
        assertEquals("me", made.definition().author)
        assertEquals(listOf(made.id), folder.children().map { it.id })
        library.sync()
        assertEquals(ItemKind.TEMPLATE, assertNotNull(cloud.item(made.id)).kind)
        assertEquals("me", Definition.parse(assertNotNull(cloud.file(made.id, "${made.id}.template"))).author)

        val trashed = made.trash()
        assertSame(Top.TRASH, trashed.top)
        assertIs<Root>(trashed.restore().parent)
        made.trash().purge()
        assertNull(library.template(made.id))
        library.sync()
        assertNull(cloud.item(made.id))
    }

    @Test
    fun `restore puts a trashed item back where it was or into a folder`(): Unit = runBlocking {
        val library = Host().load()
        val folder = library.root().createFolder("home")
        val child = folder.createFolder("child").trash()
        assertSame(Top.TRASH, child.top)
        assertIs<RestoreException.NotInTrash>(assertFailsWith<RestoreException> { folder.restore() })
        assertIs<Root>(child.restore().parent)
        val elsewhere = library.root().createFolder("elsewhere")
        val moved = child.trash().restoreInto(elsewhere)
        assertEquals(elsewhere.id, assertIs<Folder>(moved.parent).id)
        assertSame(Top.ROOT, moved.top)
        assertEquals(emptyList(), library.trash().children())
    }

    @Test
    fun `syncing until sent outlasts a lost race`(): Unit = runBlocking {
        val (notebook, _) = seedNotebook()
        val library = Host().load()
        library.sync()
        assertNotNull(library.document(notebook)).rename("renamed")
        cloud.stealRaces(1)
        val outcome = library.syncUntilSent(30.seconds)
        assertTrue(outcome.retries >= 1)
        assertEquals("renamed", assertNotNull(cloud.item(notebook)).name)
        assertEquals(0, library.unsent)
    }

    @Test
    fun `sync reports its progress and its status`(): Unit = runBlocking {
        seedNotebook()
        val library = Host().load()
        assertNull(library.lastSyncedAt)
        val heard = mutableListOf<SyncProgress>()
        library.sync { heard += it }
        val fetched = heard.filterIsInstance<SyncProgress.Fetching>().last()
        assertTrue(fetched.total > 0)
        assertEquals(fetched.total, fetched.loaded)
        assertNotNull(library.lastSyncedAt)
        assertTrue(!library.status.isRunning)

        heard.clear()
        library.root().createFolder("sent")
        library.sync { heard += it }
        val sending = heard.filterIsInstance<SyncProgress.Sending>()
        assertEquals(sending.last().total, sending.last().sent)
        assertTrue(sending.last().totalBytes > 0)
        assertEquals(sending.last().totalBytes, sending.last().sentBytes)
        library.root().createFolder("tagged").addTag("kept")
        assertEquals(listOf("kept"), library.tags())
    }

    @Test
    fun `an item gives its content as the account listed it`(): Unit = runBlocking {
        val (notebook, _) = seedNotebook()
        val library = Host().load()
        library.sync()
        val document = assertNotNull(library.document(notebook))
        assertNotNull(document.accountContent())
        assertNull(library.root().createFolder("new").accountContent())
    }

    @Test
    fun `a progress listener that throws fails the sync once it ends`(): Unit = runBlocking {
        seedNotebook()
        val library = Host().load()
        library.root().createFolder("sent")
        val thrown = assertFailsWith<IllegalStateException> { library.sync { error("listener failed") } }
        assertEquals("listener failed", thrown.message)
        assertEquals(0, library.unsent)
        library.sync()
    }

    @Test
    fun `a library saved under another device is cleared and starts empty`(): Unit = runBlocking {
        seedNotebook()
        val host = Host()
        val saved = host.load()
        saved.sync()
        saved.root().createFolder("saved")
        saved.save()
        val blobs = host.blobs.size
        assertTrue(blobs > 0)
        val otherDevice = DeviceId("33333333-4444-4555-8666-000000000003")
        val client =
            Client.fromSession(cloud.newSession(otherDevice), cloud.platform(host.blobs, host.state), cloud.options())
        val fresh = Library.load(client)
        assertEquals(0, fresh.entries().size)
        assertNull(host.state.load().snapshot)
        assertEquals(0, host.state.load().records.size)
        assertEquals(blobs, host.blobs.size, "the blobs stay")
        fresh.sync()
        assertEquals(1, fresh.entries().size)
    }

    @Test
    fun `two accounts in one directory see nothing of each other, and signing out leaves nothing`(): Unit =
        runBlocking {
            val home = createTempDirectory("accounts").toFile()
            try {
                FakeCloud(account = AccountId("auth0|another-account")).use { theirCloud ->
                    suspend fun load(account: AccountId, from: FakeCloud): Library {
                        val platform = from.platform(
                            FileBlobStore.forAccount(home, account),
                            FileStateStore.forAccount(home, account),
                        )
                        return Library.load(Client(from.deviceToken, platform, from.options()))
                    }
                    seedNotebook()
                    val mine = cloud.deviceToken.account
                    val theirs = theirCloud.deviceToken.account
                    val library = load(mine, cloud)
                    library.sync()
                    library.save()
                    val other = load(theirs, theirCloud)
                    other.root().createFolder("theirs")
                    other.save()
                    assertEquals(1, other.entries().size)

                    val again = load(mine, cloud)
                    assertEquals(1, again.entries().size)
                    assertTrue(home.resolve(mine.storageName).exists())
                    again.signOut()
                    assertFalse(home.resolve(mine.storageName).exists())
                    assertEquals(1, load(theirs, theirCloud).entries().size)
                }
            } finally {
                home.deleteRecursively()
            }
        }

    @Test
    fun `loading a loaded client gives its library again`(): Unit = runBlocking {
        val client = Host().client()
        val library = Library.load(client)
        library.root().createFolder("made")
        assertEquals(library.version, Library.load(client).version)
    }

    @Test
    fun `a page shows its unsent tags at once`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val library = Host().load()
        library.sync()
        val page = assertNotNull(assertNotNull(library.document(notebook)).page(pageId))
        assertEquals(emptyList(), page.tags())
        assertEquals(listOf("starred"), page.addTag("starred").tags())
    }

    @Test
    fun `signing out waits for open pages and then ends the library and its client`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val host = Host()
        val library = host.load()
        library.sync()
        library.save()
        val page = assertNotNull(assertNotNull(library.document(notebook)).page(pageId))
        page.open(DeviceModel.RM110) {
            assertFailsWith<LibraryInUseException> { library.signOut() }
        }
        val listed = library.client.listItems().items.single { it.item.id == notebook }
        val held = library.client.content(library.client.checkDocument(listed.item))
        held.addTag("kept")
        val unedited = library.client.metadata(library.client.checkDocument(listed.item))
        val raw = library.client.raw
        val sent = cloud.requests().size
        library.signOut()
        assertFailsWith<IllegalStateException> { held.push(OnConflict.MERGE) }
        assertFailsWith<IllegalStateException> { held.pull() }
        assertEquals(unedited.item, unedited.push())
        library.client.pushAll(listOf(unedited))
        library.client.batch().add(unedited).push(OnConflict.MERGE)
        assertFailsWith<IllegalStateException> { library.client.pushAll(listOf(unedited, held)) }
        assertTrue(assertFailsWith<AccountException> { raw.root() }.isUnauthorized)
        assertTrue(held.hasEdits)
        assertEquals(sent, cloud.requests().size)
        assertFailsWith<IllegalStateException> { library.entries() }
        assertFailsWith<IllegalStateException> { library.root().createFolder("after") }
        assertEquals(
            "the client's library signed out",
            assertFailsWith<IllegalStateException> { library.client.deviceId }.message,
        )
        assertFailsWith<IllegalStateException> { Library.load(library.client) }
        assertEquals(0, Library.load(host.client()).entries().size)
    }

    @Test
    fun `a library that does not keep pages fetches one when it is read`(): Unit = runBlocking {
        val (notebook, pageId) = seedNotebook()
        val host = Host()
        val library = host.load(LibraryOptions(fetchPages = false))
        library.sync()
        val document = assertNotNull(library.document(notebook))
        val file = document.files.single { it.name == FileName.Page(pageId) }
        assertNull(host.blobs.read(file.hash))
        assertNotNull(assertNotNull(document.page(pageId)).read())
        assertNotNull(host.blobs.read(file.hash))
    }

    @Test
    fun `canceling a load still hands the client its library`(): Unit = runBlocking {
        val client = Host().client()
        val loading = async(start = CoroutineStart.UNDISPATCHED) { Library.load(client) }
        loading.cancel()
        loading.join()
        val library = Library.load(client)
        library.root().createFolder("made")
        assertEquals(1, library.entries().size)
    }
}
