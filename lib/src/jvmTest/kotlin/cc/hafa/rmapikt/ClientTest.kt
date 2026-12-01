package cc.hafa.rmapikt

import cc.hafa.rmapikt.files.DocumentContent
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.HighlightFragment
import cc.hafa.rmapikt.files.HighlightRect
import cc.hafa.rmapikt.files.Metadata
import cc.hafa.rmapikt.files.PageData
import cc.hafa.rmapikt.files.PageHighlights
import cc.hafa.rmapikt.files.PageLayer
import cc.hafa.rmapikt.files.PageMetadata
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.NewStroke
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.files.Template
import cc.hafa.rmapikt.kind.Document
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.HandoffBlobStore
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import okio.Buffer
import java.nio.file.Files
import kotlin.test.AfterTest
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

class ClientTest {
    private val cloud = FakeCloud()
    private val client = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private suspend fun ref(id: ItemId): ItemRef<Kind> = client.listRefs().single { it.id == id }

    private suspend fun document(id: ItemId): DocumentRef = client.checkDocument(ref(id))

    private suspend fun folder(id: ItemId): FolderRef = client.checkFolder(ref(id))

    @Test
    fun listsEveryItemWithItsKindMetadataAndContent(): Unit = runBlocking {
        val folder = cloud.seed { folder("papers") }
        val pdf = cloud.seed { pdf("a paper", "%PDF-1.4".toByteArray(), Parent.Folder(folder)) }

        assertEquals(setOf(folder, pdf), client.listRefs().map { it.id }.toSet())

        val listing = client.listItemsWithContent()
        assertTrue(listing.unreadable.isEmpty())
        val kinds = listing.items.associate { it.item.id to it.item.kind }
        assertEquals(mapOf(folder to ItemKind.FOLDER, pdf to ItemKind.DOCUMENT), kinds)
        val paper = listing.items.single { it.item.id == pdf }
        assertEquals("a paper", paper.metadata.name)
        assertEquals(Parent.Folder(folder), paper.metadata.parent)
        assertIs<DocumentContent>(paper.content)
        assertNull(client.listItems().items.first().content)
    }

    @Test
    fun readsAListedItemsMetadataAsTheFileHasIt(): Unit = runBlocking {
        val folder = cloud.seed { folder("papers") }
        val written = cloud.seed {
            val id = newItemId()
            val metadata = """{"visibleName":"every field","type":"DocumentType","parent":"${folder.value}",
                |"lastModified":"1700000000000","createdTime":"1600000000000","lastOpened":"1650000000000",
                |"lastOpenedPage":3,"pinned":true,"deleted":false,"metadatamodified":true,"modified":false,
                |"synced":true,"new":false,"source":"com.example","version":7,"unknownKey":[1,2]}
            """.trimMargin()
            val files = mapOf(
                "${id.value}.metadata" to metadata.toByteArray(),
                "${id.value}.content" to "{}".toByteArray(),
            )
            item(id, files)
        }
        val listed = client.listItems().items.associateBy { it.item.id }
        listOf(folder, written).forEach { id ->
            val metadata = listed.getValue(id).metadata
            val read = client.metadata(listed.getValue(id).item)
            val fields = { copy: Metadata ->
                listOf(
                    copy.name, copy.parent, copy.starred, copy.kind, copy.lastModified, copy.createdTime,
                    copy.lastOpened, copy.lastOpenedPage, copy.deleted, copy.metadataModified, copy.modified,
                    copy.synced, copy.isNew, copy.source, copy.version, copy.extra, copy.hasEdits,
                )
            }
            assertEquals(fields(read), fields(metadata))
        }

        val edited = listed.getValue(written).metadata.setName("renamed")
        assertEquals("renamed" to true, edited.name to edited.hasEdits)
        assertEquals(Parent.Folder(folder), edited.parent)
    }

    @Test
    fun checksAReferenceMadeFromAnIdAndAHash(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val untyped = ItemRef.of(pdf, cloud.item(pdf)!!.hash)
        assertEquals(null, untyped.kind)
        assertEquals(ItemKind.DOCUMENT, client.checkDocument(untyped).kind)
        val wrong = assertFailsWith<KindException.WrongKind> { client.checkFolder(untyped) }
        assertEquals(ItemKind.FOLDER to ItemKind.DOCUMENT, wrong.expected to wrong.actual)
    }

    @Test
    fun editsAnItemAndRefusesAStaleReference(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        val renamed = client.rename(read, "renamed")
        assertEquals("renamed", cloud.item(pdf)!!.name)
        assertNotEquals(read.hash, renamed.hash)

        val stale = assertFailsWith<ItemException.HashChanged> { client.star(read, true) }
        assertEquals(renamed, stale.current)
        assertEquals(ItemKind.DOCUMENT, stale.current.kind)
        val current: DocumentRef = stale.currentOf(read)

        val starred = client.star(current, true)
        assertTrue(client.metadata(starred).starred)
    }

    @Test
    fun editsAnItemWrittenSinceTheClientReadTheRoot(): Unit = runBlocking {
        client.listRefs()
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        client.rename(ItemRef.of(pdf, cloud.item(pdf)!!.hash), "renamed")
        assertEquals("renamed", cloud.item(pdf)!!.name)
    }

    @Test
    fun movesTrashesAndRestores(): Unit = runBlocking {
        val (folder, pdf) = cloud.seed { folder("papers") to pdf("a paper", "%PDF".toByteArray()) }
        val moved = client.moveTo(document(pdf), Destination.Folder(folder(folder)))
        assertEquals(Parent.Folder(folder), client.metadata(moved).parent)

        val trashed = client.trash(moved)
        assertEquals(Parent.Trash, client.metadata(trashed).parent)
        val restored = client.restore(trashed)
        assertEquals(Parent.Root, client.metadata(restored).parent)

        val again = client.trash(restored)
        val home = cloud.seed { folder("home") }
        val into = client.restoreInto(again, folder(home))
        assertEquals(Parent.Folder(home), client.metadata(into).parent)

        assertFailsWith<RestoreException.NotInTrash> { client.restore(into) }
        assertFailsWith<MoveException.ParentInsideItem> {
            client.moveTo(folder(home), Destination.Folder(folder(home)))
        }
    }

    @Test
    fun editsManyItemsInOneRootWrite(): Unit = runBlocking {
        val ids = cloud.seed { List(3) { pdf("paper $it", "%PDF $it".toByteArray()) } }
        val refs = ids.map { document(it) }
        cloud.resetTraffic()

        val trashed = client.trashMany(refs)
        // the edit starts from the root the listing read
        assertEquals(0, cloud.traffic().rootReads)
        assertEquals(1, cloud.traffic().rootWrites)
        assertEquals(3, trashed.done.size)
        assertTrue(trashed.done.all { it.kind == ItemKind.DOCUMENT })
        assertTrue(trashed.changed.isEmpty() && trashed.notFound.isEmpty())

        val stale = client.moveMany(refs, Destination.Root)
        assertEquals(refs.map { it.id }.toSet(), stale.changed.map { it.id }.toSet())

        val purged = client.purgeTrash()
        assertEquals(ids.toSet(), purged.toSet())
        assertTrue(cloud.items().isEmpty())
    }

    @Test
    fun purgesExactlyTheTrashedItemsAskedForInOneWrite(): Unit = runBlocking {
        val folder = cloud.seed { folder("papers", Parent.Trash) }
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray(), Parent.Folder(folder)) }
        val kept = cloud.seed { pdf("kept", "%PDF".toByteArray()) }
        val notInTrash = assertFailsWith<PurgeItemsException.NotInTrash> { client.purgeTrashItems(listOf(kept)) }
        assertEquals(kept, notInTrash.id)
        cloud.resetTraffic()
        client.purgeTrashItems(listOf(pdf))
        assertEquals(1, cloud.traffic().rootWrites)
        assertEquals(setOf(folder, kept), cloud.items().map { it.id }.toSet())
    }

    @Test
    fun purgesAFolderWithEverythingInIt(): Unit = runBlocking {
        val folder = cloud.seed { folder("papers") }
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray(), Parent.Folder(folder)) }
        val purged = client.purgeAll(folder(folder))
        assertEquals(setOf(folder, pdf), purged.toSet())
        assertTrue(cloud.items().isEmpty())
    }

    @Test
    fun createsFoldersAndDocumentsAndReadsTheirBodies(): Unit = runBlocking {
        val folder = client.createFolder("papers")
        assertEquals(ItemKind.FOLDER, folder.kind)
        val pdf = "%PDF-1.4 a body".toByteArray()
        val document = client.createDocument(
            "a paper",
            DocumentBody.Given(Body.Bytes(pdf), BodyKind.PDF),
            Destination.Folder(folder),
            DocumentOptions(tags = listOf("read"), starred = true),
        )
        assertEquals("a paper", cloud.item(document.id)!!.name)
        assertEquals(listOf("read"), client.content(document).tags?.map { it.name })
        assertTrue(client.metadata(document).starred)

        val sink = Buffer()
        assertEquals(BodyKind.PDF, client.body(document, sink))
        assertContentEquals(pdf, sink.readByteArray())

        val copy = client.createDocument("a copy", DocumentBody.Stored(client.storeBody(document)))
        assertContentEquals(pdf, cloud.file(copy.id, "${copy.id}.pdf"))

        val file = Files.createTempFile("body", ".epub")
        try {
            Files.write(file, "an epub".toByteArray())
            val epub = client.createDocument("a book", DocumentBody.Given(Body.File(file.toString()), BodyKind.EPUB))
            assertContentEquals("an epub".toByteArray(), cloud.file(epub.id, "${epub.id}.epub"))
            assertFailsWith<BodyException.NoBody> { client.storeBody(epub, BodyKind.PDF) }
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun createsATemplateFromItsDefinition(): Unit = runBlocking {
        val template = client.createTemplate(Template.create("ruled").setAuthor("me"))
        assertEquals(ItemKind.TEMPLATE, template.kind)
        assertEquals("ruled", cloud.item(template.id)!!.name)
        assertEquals(ItemKind.TEMPLATE, cloud.item(template.id)!!.kind)
        assertEquals("me", client.template(template).author)
    }

    @Test
    fun theDefaultStoreKeepsNoBodyOnceRead(): Unit = runBlocking {
        assertIs<HandoffBlobStore>(OkHttpPlatform().store)
        val store = HandoffBlobStore()
        val handing = Client.fromSession(cloud.newSession(), cloud.platform(store), cloud.options())
        val bytes = "%PDF-1.4 a body".toByteArray()
        val seeded = cloud.seed { pdf("a paper", bytes) }
        val document = handing.checkDocument(handing.listRefs().single { it.id == seeded })
        repeat(2) {
            val sink = Buffer()
            assertEquals(BodyKind.PDF, handing.body(document, sink))
            assertContentEquals(bytes, sink.readByteArray())
            assertEquals(0, store.size)
        }
    }

    @Test
    fun pushesEditsAndHoldsTheNewReference(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val content = client.content(document(pdf))
        content.addTag("todo")
        val tagged = content.push()
        assertEquals(tagged, content.item)
        assertFalse(content.hasEdits)
        assertEquals(listOf("todo"), client.content(tagged).tags?.map { it.name })

        val metadata = client.metadata(tagged)
        metadata.setName("retitled").setStarred(true)
        val renamed = metadata.push()
        assertEquals("retitled", cloud.item(pdf)!!.name)
        assertEquals(ItemKind.DOCUMENT, renamed.kind)
        assertEquals(renamed, metadata.push())
    }

    @Test
    fun aRawPutStillWritesTheFile(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val content = client.content(document(pdf))
        val tagged = client.putContent(content.item, content.addTag("todo"))
        assertEquals(listOf("todo"), client.content(tagged).tags?.map { it.name })

        val metadata = client.metadata(tagged)
        client.putMetadata(metadata.item, metadata.setName("retitled"))
        assertEquals("retitled", cloud.item(pdf)!!.name)

        val folder = folder(cloud.seed { folder("papers") })
        val folderContent = client.content(folder).addTag("work")
        val worked = client.putContent(folder, folderContent)
        assertEquals(listOf("work"), client.content(worked).tags?.map { it.name })
    }

    @Test
    fun aFailedPushLeavesTheFileAndItsReference(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        val metadata = client.metadata(read)
        metadata.setStarred(true)
        val renamed = client.rename(read, "renamed")

        val changed = assertFailsWith<PushException.HashChanged> { metadata.push(OnConflict.FAIL) }
        assertEquals(renamed, changed.currentOf(read))
        assertEquals(read, metadata.item)
        assertTrue(metadata.starred && metadata.hasEdits)
        assertEquals("a paper", metadata.name)
        assertFalse(client.metadata(renamed).starred)
    }

    @Test
    fun aMergingPushKeepsTheEditsOfBothSides(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        val mine = client.content(read)
        mine.addTag("mine")
        val theirs = client.content(read)
        theirs.addTag("theirs")
        theirs.push()

        val merged = mine.push(OnConflict.MERGE)
        assertEquals(merged, mine.item)
        assertEquals(setOf("mine", "theirs"), client.content(merged).tags?.map { it.name }?.toSet())

        val metadata = client.metadata(merged)
        metadata.setStarred(true)
        client.rename(merged, "renamed")
        val both = client.metadata(metadata.push(OnConflict.MERGE))
        assertEquals("renamed" to true, both.name to both.starred)
    }

    @Test
    fun anUntypedReadGivesTheContentOfTheItemsKind(): Unit = runBlocking {
        val folder = cloud.seed { folder("papers") }
        val content = assertIs<ClientFolderContent>(client.content(ref(folder)))
        content.addTag("work")
        val pushed = content.push()
        assertEquals(ItemKind.FOLDER, pushed.kind)
        assertEquals(listOf("work"), client.content(folder(folder)).tags?.map { it.name })
    }

    @Test
    fun mergeTakesANewerCopysEditsInAndKeepsWhereTheFileWasRead(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        val mine = client.content(read)
        mine.addTag("mine")
        val theirs = client.content(read)
        theirs.addTag("theirs")
        val written = theirs.push()

        assertEquals(emptyList(), mine.merge(client.content(written)))
        assertEquals(setOf("mine", "theirs"), mine.tags?.map { it.name }?.toSet())
        assertEquals(read, mine.item)
        mine.pull()
        assertEquals(written, mine.item)
        mine.push()
        assertEquals(setOf("mine", "theirs"), client.content(mine.item).tags?.map { it.name }?.toSet())
    }

    @Test
    fun aFailedPushOfManyFilesSendsNothingAndLeavesEveryFile(): Unit = runBlocking {
        val (first, second) = cloud.seed { pdf("first", "%PDF".toByteArray()) to pdf("second", "%PDF".toByteArray()) }
        val firstRead = document(first)
        val secondRead = document(second)
        val metadata = client.metadata(firstRead)
        metadata.setStarred(true)
        val content = client.content(secondRead)
        content.addTag("mine")
        val theirs = client.content(secondRead)
        theirs.addTag("theirs")
        val changed = theirs.push()

        cloud.resetTraffic()
        val failed = assertFailsWith<PushException.HashChanged> { client.pushAll(listOf(metadata, content)) }
        assertEquals(changed, failed.currentOf(secondRead))
        assertEquals(0, cloud.traffic().rootWrites)
        assertEquals(firstRead to secondRead, metadata.item to content.item)
        assertTrue(metadata.starred && metadata.hasEdits)
        assertEquals(listOf("mine"), content.tags?.map { it.name })
        assertFalse(client.metadata(firstRead).starred)

        client.pushAll(listOf(metadata, content), OnConflict.MERGE)
        assertEquals(1, cloud.traffic().rootWrites)
        assertNotEquals(firstRead, metadata.item)
        assertTrue(client.metadata(metadata.item).starred)
        assertEquals(setOf("mine", "theirs"), client.content(content.item).tags?.map { it.name }?.toSet())
    }

    @Test
    fun aNewPageAndTheContentThatAddsItArePushedTogether(): Unit = runBlocking {
        val (id, _) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val notebook = document(id)
        val content = client.content(notebook)
        val added = content.addPage(PagePosition.END)
        val line = NewStroke(Pen.FINELINER_2, Color.BLACK, floatArrayOf(10f, 20f, 1f, 2f, 3f, 4f))
        client.blankPage(notebook, added, DeviceModel.RM110).use { page ->
            page.edit().drawingLayer().addStroke(line)
            cloud.resetTraffic()
            client.pushAll(listOf(content, page))
            assertEquals(1, cloud.traffic().rootWrites)
            assertEquals(content.item, page.item)
        }
        assertEquals(added, client.content(content.item).pageOrder.last())
        val written = assertNotNull(client.accountPage(content.item, added))
        assertEquals(1, written.layers().sumOf { it.strokes.size })
    }

    @Test
    fun pullAllMovesEveryFileOnWithoutAWrite(): Unit = runBlocking {
        val (id, _) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val read = document(id)
        val metadata = client.metadata(read)
        metadata.setStarred(true)
        val data = client.pageData(read)
        val renamed = client.rename(read, "renamed")

        cloud.resetTraffic()
        client.pullAll(listOf(metadata, data))
        assertEquals(0, cloud.traffic().rootWrites)
        assertEquals(renamed to renamed, metadata.item to data.item)
        assertEquals("renamed" to true, metadata.name to metadata.starred)
    }

    @Test
    fun aPushOfOneFileTwiceOrOfAnotherClientsFileIsRefused(): Unit = runBlocking {
        val (id, _) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val read = document(id)
        val metadata = client.metadata(read)
        metadata.setStarred(true)
        val copy = client.metadata(read)

        cloud.resetTraffic()
        val twice = assertFailsWith<AddException.FileTwice> { client.pushAll(listOf(metadata, copy)) }
        assertEquals(id to FileName.Role(FileRole.Metadata), twice.id to twice.file)
        assertEquals(id, assertFailsWith<AddException.FileTwice> { client.pullAll(listOf(metadata, metadata)) }.id)

        val other = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())
        val theirs = other.pageData(read)
        assertFailsWith<AddException.OtherClient> { client.pushAll(listOf(metadata, theirs)) }
        assertEquals(0, cloud.traffic().rootWrites)
        assertEquals(read, metadata.item)
        assertTrue(metadata.starred && metadata.hasEdits)
    }

    @Test
    fun aBatchRefusesAFileAtOnceAndPushesTheRestInOneWrite(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val read = document(id)
        val metadata = client.metadata(read)
        metadata.setStarred(true)
        val layers = client.pageMetadata(read, pages.single())
        layers.setLayer(0, PageLayer("Ink"))
        val copy = client.metadata(read)
        val other = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())
        val theirs = other.metadata(read)

        cloud.resetTraffic()
        val batch = client.batch().add(metadata)
        assertFailsWith<AddException.OtherClient> { batch.add(theirs) }
        val twice = assertFailsWith<AddException.FileTwice> { batch.extend(listOf(layers, copy)) }
        assertEquals(id to FileName.Role(FileRole.Metadata), twice.id to twice.file)
        assertEquals(0, cloud.traffic().requests)

        batch.extend(listOf(layers)).push()
        assertEquals(1, cloud.traffic().rootWrites)
        assertFailsWith<IllegalStateException> { batch.push() }
        assertFailsWith<IllegalStateException> { batch.pull() }
        assertFailsWith<IllegalStateException> { batch.add(metadata) }
        assertEquals(metadata.item, layers.item)
        assertTrue(client.metadata(metadata.item).starred)
        assertEquals(listOf(PageLayer("Ink")), client.pageMetadata(layers.item, pages.single()).layers)

        val renamed = client.rename(metadata.item, "renamed")
        client.batch().add(metadata).add(layers).pull()
        assertEquals(renamed to renamed, metadata.item to layers.item)
    }

    @Test
    fun pullMergesTheAccountsCopyWithoutAWrite(): Unit = runBlocking {
        val template = client.createTemplate(Template.create("ruled"))
        val held = client.template(template)
        held.setAuthor("me")
        val renamed = client.rename(template, "lined")

        cloud.resetTraffic()
        held.pull()
        assertEquals(0, cloud.traffic().rootWrites)
        assertEquals(renamed, held.item)
        assertEquals("lined" to "me", held.name to held.author)
        assertTrue(held.hasEdits)

        held.push()
        assertEquals("me", client.template(held.item).author)
        assertEquals("lined", cloud.item(template.id)!!.name)
    }

    @Test
    fun readsAndWritesAPagesSidecars(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0), ByteArray(0))) }
        val page = pages.first()
        var notebook = document(id)
        assertEquals(emptyList(), client.pageData(notebook).templates)
        assertEquals(emptyList(), client.pageMetadata(notebook, page).layers)
        assertEquals(emptyList(), client.highlights(notebook, page).highlights)

        notebook = client.putPageData(notebook, PageData(listOf("Blank", "Lined")))
        assertEquals(listOf("Blank", "Lined"), client.pageData(notebook).templates)

        val layers = listOf(PageLayer("Layer 1"), PageLayer("Ink"))
        val metadata = PageMetadata(layers)
        notebook = client.putPageMetadata(notebook, page, metadata)
        assertEquals(layers, client.pageMetadata(notebook, page).layers)
        assertEquals(listOf(page to layers), client.allPageMetadata(notebook).map { it.id to it.layers })

        val fragment = HighlightFragment("a line", Color.YELLOW, 10, 6, listOf(HighlightRect(1.5, 2.0, 30.0, 4.0)))
        notebook = client.putManyHighlights(notebook, mapOf(page to PageHighlights().addHighlight(listOf(fragment))))
        assertEquals(listOf(listOf(fragment)), client.highlights(notebook, page).highlights)
        assertEquals(listOf(page), client.allHighlights(notebook).map { it.id })

        val missing = PageId.parse("cccccccc-dddd-4eee-8fff-999999999999")
        assertFailsWith<PutPageException.PagesNotFound> {
            client.putManyPageMetadata(notebook, mapOf(missing to metadata))
        }
    }

    @Test
    fun aFlatPutMovesEachPageFileOnToWhatItWrote(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val page = pages.single()
        val read = document(id)
        val (_, data) = client.pageData(read).intoInner()
        val (_, pageId, metadata) = client.pageMetadata(read, page).intoInner()
        assertEquals(page, pageId)
        data.setTemplates(listOf("Blank"))
        metadata.setLayer(0, PageLayer("Ink"))
        client.putPageData(read, data)
        assertFalse(data.hasEdits)
        // only the file's own hash is checked, so the older reference still puts it
        client.putManyPageMetadata(read, mapOf(page to metadata))
        assertFalse(metadata.hasEdits)

        metadata.setLayer(0, PageLayer("Pen"))
        data.setTemplates(listOf("Lined"))
        client.putPageMetadata(read, page, metadata)
        val last = client.putPageData(read, data)
        assertFalse(metadata.hasEdits || data.hasEdits)
        assertEquals(listOf(PageLayer("Pen")), client.pageMetadata(last, page).layers)
        assertEquals(listOf("Lined"), client.pageData(last).templates)
    }

    @Test
    fun pushesAPagesSidecarsHeldWithTheClient(): Unit = runBlocking {
        val (id, pages) = cloud.seed { notebook("notes", listOf(ByteArray(0), ByteArray(0))) }
        val page = pages.first()
        val data = client.pageData(document(id))
        data.setTemplates(listOf("Blank", "Lined"))
        val written = data.push()
        assertEquals(written, data.item)

        val layers = client.pageMetadata(written, page)
        assertEquals(page, layers.id)
        layers.setLayer(0, PageLayer("Ink"))
        val highlights = client.highlights(layers.push(), page)
        val fragment = HighlightFragment("a line", Color.YELLOW, 10, 6, listOf(HighlightRect(1.5, 2.0, 30.0, 4.0)))
        highlights.addHighlight(listOf(fragment))
        val last = highlights.push()

        assertEquals(listOf("Blank", "Lined"), client.pageData(last).templates)
        assertEquals(listOf("Ink"), client.pageMetadata(last, page).layers.map { it.name })
        assertEquals("a line", client.highlights(last, page).highlights.single().single().text)
        assertFailsWith<IllegalArgumentException> { data.setTemplates(listOf("two\nlines")) }
        assertEquals(listOf("Blank", "Lined"), data.templates)
    }

    @Test
    fun aFailedSidecarPushLeavesItAndAPullMovesItOn(): Unit = runBlocking {
        val (id, _) = cloud.seed { notebook("notes", listOf(ByteArray(0))) }
        val read = document(id)
        val data = client.pageData(read)
        val theirs = client.putPageData(read, client.pageData(read).intoInner().second.setTemplates(listOf("Grid")))
        passMillisecond()
        data.setTemplates(listOf("Lined"))

        val changed = assertFailsWith<PushException.HashChanged> { data.push() }
        assertEquals(theirs, changed.currentOf(read))
        assertEquals(read, data.item)
        assertEquals(listOf("Lined"), data.templates)

        cloud.resetTraffic()
        data.pull()
        assertEquals(0, cloud.traffic().rootWrites)
        assertEquals(theirs, data.item)
        // an edit made after the account's write stays over it
        assertEquals(listOf("Lined"), data.templates)
        data.push()
        assertEquals(listOf("Lined"), client.pageData(data.item).templates)

        val other = client.pageData(data.item)
        assertEquals(emptyList(), other.merge(PageData(listOf("Dots"))))
        assertEquals(listOf("Dots"), other.templates)
        assertEquals(data.item, other.item)
    }

    @Test
    fun exportsAndImportsADocumentArchive(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF archived".toByteArray()) }
        val archive = client.documentArchive(document(pdf))
        client.purge(document(pdf))
        val imported = client.createDocumentFromArchive(archive, ArchiveOptions(name = "restored"))
        assertEquals("restored", cloud.item(imported.id)!!.name)
        assertContentEquals("%PDF archived".toByteArray(), cloud.file(imported.id, "${imported.id}.pdf"))
        assertFailsWith<ImportException.Archive> { client.createDocumentFromArchive("not a zip".toByteArray()) }
    }

    @Test
    fun aPullOfAnItemGoneFromTheAccountIsNotFound(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val metadata = client.metadata(document(pdf))
        metadata.setStarred(true)
        cloud.removeItem(pdf)
        assertEquals(pdf, assertFailsWith<PullException.NotFound> { metadata.pull() }.id)
        assertEquals(pdf, assertFailsWith<PullException.NotFound> { client.pullAll(listOf(metadata)) }.id)
        assertTrue(metadata.starred)
    }

    @Test
    fun failsWithTheFamilyOfTheCall(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read = document(pdf)
        cloud.removeItem(pdf)
        val missing = assertFailsWith<ItemException.NotFound> { client.rename(read, "gone") }
        assertEquals(pdf, missing.id)

        cloud.expireSession(cloud.newSession())
        cloud.revokeDevice()
        val refused = assertFailsWith<RmapiException> { client.listRefs() }
        assertTrue(refused.isUnauthorized)
        assertTrue(!refused.isTransient)
    }

    @Test
    fun keepsItsCacheAcrossClients(): Unit = runBlocking {
        cloud.seed { List(3) { pdf("paper $it", "%PDF $it".toByteArray()) } }
        cloud.resetTraffic()
        client.listItems()
        val cold = cloud.traffic().blobReads
        val dump = client.raw.dumpCache()
        client.pruneCache()

        val other = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())
        assertTrue(other.raw.loadCache(dump))
        cloud.resetTraffic()
        other.listItems()
        assertTrue(cloud.traffic().blobReads < cold)
        other.raw.clearCache()
        assertTrue(!other.raw.loadCache("not a cache"))
    }

    @Test
    fun typedReferencesKeepTheirKindThroughEdits(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF".toByteArray()) }
        val read: ItemRef<Document> = document(pdf)
        val edited: DocumentRef = client.rename(client.star(read, true), "starred")
        assertNotNull(client.content(edited).fileType)
    }

    @Test
    fun setsAnEpubsPageCountAndRefusesAPdfs(): Unit = runBlocking {
        val (epub, pdf) = cloud.seed { epub("a book", "an epub".toByteArray()) to pdf("a paper", "%PDF".toByteArray()) }
        val book = client.content(document(epub))
        val content = book.setPageCount(3)
        val pages = assertNotNull(content.pages)
        assertEquals(3, pages.toSet().size)
        assertEquals(listOf(0, 1, 2), content.redirectionPageMap)
        assertEquals(3L to 3L, content.pageCount to content.originalPageCount)
        book.setPageCount(2)
        assertEquals(pages.take(2), content.pages)
        book.push()
        assertEquals(pages.take(2), client.content(document(epub)).pageOrder)

        val paper = client.content(document(pdf))
        val failed = assertFailsWith<PageCountException.Edit> { paper.setPageCount(2) }
        assertIs<ContentEditException.HasPdf>(failed.error)
        assertNull(paper.pages)
        assertFalse(paper.hasEdits)
        assertFailsWith<IllegalArgumentException> { paper.setPageCount(-1) }
    }
}
