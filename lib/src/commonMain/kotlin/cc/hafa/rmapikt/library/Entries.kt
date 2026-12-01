package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.DocumentOptions
import cc.hafa.rmapikt.DownloadProgress
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.StoredDocumentBody
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.hearingDownload
import cc.hafa.rmapikt.ffi.FfiPagePosition
import cc.hafa.rmapikt.ffi.FfiPlace
import cc.hafa.rmapikt.files.Content
import cc.hafa.rmapikt.files.ContentField
import cc.hafa.rmapikt.files.DocumentContent
import cc.hafa.rmapikt.files.DocumentKind
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.FolderContent
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.Template as Definition
import cc.hafa.rmapikt.files.edited
import cc.hafa.rmapikt.files.ffi
import cc.hafa.rmapikt.files.public
import cc.hafa.rmapikt.public
import cc.hafa.rmapikt.rust
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where following an item's parents up ends. */
public enum class Top {
    /** At the root, where the device lists items. */
    ROOT,

    /** In the trash. */
    TRASH,

    /**
     * At a missing folder or in a parent cycle, which [Stray] lists the topmost items of; an app
     * should show such an item with a warning.
     */
    STRAY,
}

/** Where an item sits: the [Root], the [Trash], a [Folder], or an id the library holds no folder of. */
public sealed interface Location {
    /** Under [id], which is not a folder the library holds, which makes the item [Top.STRAY]. */
    public data class Missing(public val id: ItemId) : Location
}

/** A place that holds items and makes new ones: the [Root], the [Trash] or a [Folder]. */
public sealed interface Place : Location {
    /** The items directly inside, in id order. */
    public fun children(): List<Entry>

    /** Creates a folder here, which the next sync sends. */
    public fun createFolder(name: String): Folder

    /**
     * Creates a pdf or epub document named [name] here from [body], which the next sync sends,
     * throwing [CreateException].
     */
    public suspend fun createDocument(
        name: String,
        body: DocumentBody,
        options: DocumentOptions = DocumentOptions(),
    ): Document

    /**
     * Creates a template of [definition] here, named as the definition names itself, which the next
     * sync sends, throwing [CreateException.Store] if the store cannot keep it and
     * [CreateException.NotHeld] if the library no longer holds the folder.
     */
    public suspend fun createTemplate(definition: Definition): LibraryTemplate
}

/** The top level of a library. */
public class Root internal constructor(internal val library: Library) : Place {
    override fun children(): List<Entry> = library.items(rust { library.ffi.children(FfiPlace.Root) }.bytes).items

    override fun createFolder(name: String): Folder = library.created(FfiPlace.Root, name)

    override suspend fun createDocument(name: String, body: DocumentBody, options: DocumentOptions): Document =
        library.createdDocument(FfiPlace.Root, name, body, options)

    override suspend fun createTemplate(definition: Definition): LibraryTemplate =
        library.createdTemplate(FfiPlace.Root, definition)

    override fun equals(other: Any?): Boolean = other is Root && other.library === library

    override fun hashCode(): Int = library.hashCode()

    override fun toString(): String = "Root"
}

/** The trash of a library. */
public class Trash internal constructor(internal val library: Library) : Place {
    override fun children(): List<Entry> = library.items(rust { library.ffi.children(FfiPlace.Trash) }.bytes).items

    override fun createFolder(name: String): Folder = library.created(FfiPlace.Trash, name)

    override suspend fun createDocument(name: String, body: DocumentBody, options: DocumentOptions): Document =
        library.createdDocument(FfiPlace.Trash, name, body, options)

    override suspend fun createTemplate(definition: Definition): LibraryTemplate =
        library.createdTemplate(FfiPlace.Trash, definition)

    /** Purges everything in the trash at the next sync, and returns the ids queued to purge. */
    public fun purge(): List<ItemId> = rust { library.ffi.purgeTrash() }

    /**
     * Purges exactly [ids] at the next sync, together, each in the trash or in a folder there, and
     * not what is inside them; throws [PurgeException], purging nothing, if one is not.
     */
    public fun purgeItems(ids: List<ItemId>): Unit = rust { library.ffi.purgeTrashItems(ids) }

    /** Everything in the trash, folders and what is inside them, as [purge] would purge it now. */
    public fun all(): List<Entry> = library.items(rust { library.ffi.trashAll() }.bytes).items

    override fun equals(other: Any?): Boolean = other is Trash && other.library === library

    override fun hashCode(): Int = library.hashCode() + 1

    override fun toString(): String = "Trash"
}

/** The items under neither the root nor the trash, whose folder is missing or whose parents lead back to them. */
public class Stray internal constructor(internal val library: Library) {
    /** The topmost stray items, in id order. */
    public fun children(): List<Entry> = library.items(rust { library.ffi.stray() }.bytes).items
}

/** A file the account lists for an item. */
public class EntryFile internal constructor(
    private val entry: Entry,
    /** Which of the item's files it is. */
    public val name: FileName,
    /** Its hash. */
    public val hash: FileHash,
    /** Its size in bytes. */
    public val size: Long,
) {
    /** The kind of body it is, or null for a file that is not a document's body. */
    public val bodyKind: BodyKind? get() = ((name as? FileName.Role)?.role as? FileRole.Body)?.kind

    /** The file as the account has it, without this device's unsent edits, throwing [FileException]. */
    public suspend fun bytes(): ByteArray = rust { entry.library.ffi.fileBytes(entry.id, name.spelled(entry.id)) }

    /** Whether the platform's store holds the file, throwing [FileException]. */
    public suspend fun isStored(): Boolean = rust { entry.library.ffi.isStored(entry.id, name.spelled(entry.id)) }

    /**
     * Fetches the file into the platform's store, unless it holds it, so it reads offline,
     * throwing [FileException]; a document's body is streamed into the store.
     *
     * [onProgress] hears a body as it arrives, and any other file, or one the store holds, once at
     * its whole size. Cancelling the call stops the download where it is, storing nothing.
     */
    public suspend fun store(onProgress: ((DownloadProgress) -> Unit)? = null): Unit = hearingDownload(onProgress) {
        rust { entry.library.ffi.storeFile(entry.id, name.spelled(entry.id), it) }
    }

    override fun toString(): String = "EntryFile(${name.spelled(entry.id)})"
}

/**
 * A document, a folder or a template of a [Library], as the library held it when the handle was made.
 *
 * Each edit acts on the item by its id and returns the item as it is now. A call on an item the
 * library no longer holds, as after a purge, throws the not-held exception of its family.
 */
@Suppress("TooManyFunctions")
public sealed class Entry(internal val library: Library, private val record: ItemRecord, private val batch: Batch?) {
    /** The id, which finds the item again. */
    public val id: ItemId get() = record.id

    /** The name shown on the device. */
    public val name: String get() = record.name

    /** Whether it is starred. */
    public val starred: Boolean get() = record.starred

    /**
     * Whether the last sync could not read it as the account holds it, so it shows as it was last
     * read, or, never read, with only what its `.metadata` and file list give; an app should show
     * it with a warning.
     */
    public val unreadable: Boolean get() = record.unreadable

    /** The tags, with the edits not yet sent; a template has none. */
    public val tags: List<String> get() = record.tags

    /** The tags as the account last listed them, throwing [NotHeldException] if it was purged. */
    public fun accountTags(): List<String> = rust { library.ffi.accountTags(id) }

    /** Its `.content` as the account last listed it, if it has one, throwing [NotHeldException]. */
    public open fun accountContent(): Content? = rust { library.ffi.accountContent(id) }?.public()

    /** The size in bytes of all its files, as the account reports it. */
    public val accountSizeBytes: Long get() = record.accountSizeBytes

    /** The hash the account lists it at, or null if no fetch has seen it. */
    public val hash: FileHash? get() = record.hash

    /** The time it was last renamed or read, in epoch milliseconds. */
    public val modifiedAt: Long get() = record.modifiedAt

    /** The files the account lists for it. */
    public val files: List<EntryFile> by lazy {
        record.files.map { (name, hash, size) -> EntryFile(this, name, hash, size) }
    }

    /** The file [name] the account lists for it, if it lists one. */
    public fun file(name: FileName): EntryFile? = files.firstOrNull { it.name == name }

    /**
     * Fetches each file the account lists for it into the platform's store, unless it holds it,
     * so it reads offline, throwing [FileException] for the first file that failed.
     */
    public suspend fun storeFiles(): Unit = rust { library.ffi.storeFiles(id) }

    /**
     * Everything inside it, through folders, each once, as [purgeAll] would purge it with it now,
     * throwing [NotHeldException] if it was purged.
     */
    public fun descendants(): List<Entry> = library.items(rust { library.ffi.descendants(id) }.bytes).items

    /** Where following its parents up ends. */
    public val top: Top get() = Top.entries[record.top]

    /** Where it sits. */
    public val parent: Location
        get() = when (record.parentKind) {
            0 -> library.root()
            1 -> library.trash()
            2 -> {
                val id = record.parentId
                (batch?.folder(id) ?: library.folder(id)) ?: Location.Missing(id)
            }
            else -> Location.Missing(record.parentId)
        }

    /** the handle as one call left it */
    internal fun refreshed(items: ByteArray): Entry = library.items(items).items.single()

    /** Renames it, throwing [NotHeldException] if it was purged. */
    public open fun rename(name: String): Entry = refreshed(rust { library.ffi.rename(id, name) }.bytes)

    /** Moves it to [place], including into and out of the trash, throwing [MoveException]. */
    public open fun moveTo(place: Place): Entry = refreshed(rust { library.ffi.moveTo(id, place.ffi()) }.bytes)

    /** Moves it to the trash, throwing [NotHeldException] if it was purged. */
    public open fun trash(): Entry = refreshed(rust { library.ffi.trash(id) }.bytes)

    /** Moves it out of the trash to the root, throwing [RestoreException]. */
    public open fun restore(): Entry = refreshed(rust { library.ffi.restore(id, null) }.bytes)

    /** Moves it out of the trash into [folder], throwing [RestoreException]. */
    public open fun restoreInto(folder: Folder): Entry {
        if (folder.library !== library) {
            throw RestoreException.ParentInOtherLibrary(id, folder.id, "the folder is of another library")
        }
        return refreshed(rust { library.ffi.restore(id, folder.id) }.bytes)
    }

    /** Stars or unstars it, throwing [NotHeldException] if it was purged. */
    public open fun star(starred: Boolean): Entry = refreshed(rust { library.ffi.star(id, starred) }.bytes)

    /** adds the tag [name] or removes it, and returns the item as it is now */
    internal suspend fun tagged(name: String, add: Boolean): Entry =
        refreshed(rust { library.ffi.tag(id, name, add) }.bytes)

    /**
     * Removes it from the account for good at the next sync, throwing [NotHeldException] if it was
     * purged; what is inside a folder stays and becomes [Top.STRAY].
     */
    public fun purge(): Unit = rust { library.ffi.purge(id) }

    /**
     * Removes it and everything inside it from the account for good at the next sync, and returns
     * the ids queued to purge, its own included; throws [NotHeldException] if it was purged.
     */
    public fun purgeAll(): List<ItemId> = rust { library.ffi.purgeAll(id) }

    /** The size in bytes of its files that the store holds, throwing [FileException]. */
    public suspend fun localSizeBytes(): Long = rust { library.ffi.localSizeBytes(id) }.toLong()

    override fun toString(): String = "${this::class.simpleName}($id, $name)"

    private fun Place.ffi(): FfiPlace = when (this) {
        is Root -> FfiPlace.Root
        is Trash -> FfiPlace.Trash
        is Folder -> {
            if (library !== this@Entry.library) {
                throw MoveException.ParentInOtherLibrary(this@Entry.id, id, "the folder is of another library")
            }
            FfiPlace.Folder(id)
        }
    }
}

/** A folder of a [Library]. */
@Suppress("TooManyFunctions")
public class Folder internal constructor(library: Library, record: ItemRecord, batch: Batch?) :
    Entry(library, record, batch), Place {
    override fun children(): List<Entry> = library.items(rust { library.ffi.children(FfiPlace.Folder(id)) }.bytes).items

    override fun createFolder(name: String): Folder = library.created(FfiPlace.Folder(id), name)

    override suspend fun createDocument(name: String, body: DocumentBody, options: DocumentOptions): Document =
        library.createdDocument(FfiPlace.Folder(id), name, body, options)

    override suspend fun createTemplate(definition: Definition): LibraryTemplate =
        library.createdTemplate(FfiPlace.Folder(id), definition)

    /** Its `.content` with the edits not yet sent, a copy read offline, throwing [ContentException]. */
    public suspend fun content(): FolderContent = FolderContent(rust { library.ffi.folderContent(id) })

    override fun accountContent(): FolderContent? = super.accountContent() as FolderContent?

    override fun rename(name: String): Folder = super.rename(name) as Folder

    override fun moveTo(place: Place): Folder = super.moveTo(place) as Folder

    override fun trash(): Folder = super.trash() as Folder

    override fun restore(): Folder = super.restore() as Folder

    override fun restoreInto(folder: Folder): Folder = super.restoreInto(folder) as Folder

    override fun star(starred: Boolean): Folder = super.star(starred) as Folder

    /** Adds the tag [name], unless it has it, throwing [ContentException]. */
    public suspend fun addTag(name: String): Folder = tagged(name, add = true) as Folder

    /** Removes the tag [name], throwing [ContentException]. */
    public suspend fun removeTag(name: String): Folder = tagged(name, add = false) as Folder
}

/** A pdf, epub or notebook of a [Library]. */
@Suppress("TooManyFunctions")
public class Document internal constructor(library: Library, private val record: ItemRecord, batch: Batch?) :
    Entry(library, record, batch) {
    /** What the document is made from. */
    public val kind: DocumentKind
        get() = when (record.fileType) {
            0 -> DocumentKind.PDF
            1 -> DocumentKind.EPUB
            else -> DocumentKind.NOTEBOOK
        }

    /** The place in the page order of the page the reader was last on, counting from zero. */
    public val lastOpenedIndex: Int? get() = record.lastOpenedIndex

    /** A document's body, read, with its [kind]. */
    public class Body internal constructor(
        /** What kind it is. */
        public val kind: BodyKind,
        /** Its bytes. */
        public val bytes: ByteArray,
    )

    /**
     * The file of the body of [kind], or with null the body of the document's own type, and the
     * other if it has none.
     */
    public fun bodyFile(kind: BodyKind? = null): EntryFile? {
        fun of(wanted: BodyKind): EntryFile? = files.firstOrNull { it.name == FileName.Role(FileRole.Body(wanted)) }
        return if (kind != null) {
            of(kind)
        } else {
            val own = if (this.kind == DocumentKind.EPUB) BodyKind.EPUB else BodyKind.PDF
            of(own) ?: of(if (own == BodyKind.PDF) BodyKind.EPUB else BodyKind.PDF)
        }
    }

    /** The body picked as [bodyFile] picks it, fetched if need be, throwing [BodyException]. */
    public suspend fun body(kind: BodyKind? = null): Body {
        val read = rust { library.ffi.body(id, kind?.ffi()) }
        return Body(read.kind.public(), read.bytes)
    }

    /**
     * Fetches the body picked as [bodyFile] picks it into the platform's store, if it is not there,
     * and returns it, throwing [StoreBodyException]; [Place.createDocument] takes it.
     *
     * [onProgress] hears the body as it arrives, or once at its whole size if the store holds it.
     * Cancelling the call stops the download where it is, storing nothing.
     */
    public suspend fun storeBody(
        kind: BodyKind? = null,
        onProgress: ((DownloadProgress) -> Unit)? = null,
    ): StoredDocumentBody = StoredDocumentBody(
        hearingDownload(onProgress) { rust { library.ffi.storeBody(id, kind?.ffi(), it) } },
    )

    /** Its `.content` with the edits not yet sent, a copy read offline, throwing [ContentException]. */
    public suspend fun content(): DocumentContent = DocumentContent(rust { library.ffi.documentContent(id) })

    override fun accountContent(): DocumentContent? = super.accountContent() as DocumentContent?

    /** Sets one field of its `.content`, which the next sync sends, throwing [ContentException]. */
    public suspend fun setField(field: ContentField): Document =
        refreshed(rust { library.ffi.setField(id, field.ffi()) }.bytes) as Document

    /** The page [id], or null if the document with its unsent edits does not list it, throwing [ContentException]. */
    public suspend fun page(id: PageId): DocumentPage? = pages().firstOrNull { it.id == id }

    /**
     * Its pages in order, with the edits not yet sent, throwing [ContentException]; a PDF or EPUB
     * that lists no page ids has a page with no id for each page of its file.
     */
    public suspend fun pages(): List<DocumentPage> = rust { library.ffi.pages(id) }.map { DocumentPage(this, it) }

    /**
     * The number of pages [pages] hands out, with the edits not yet sent, as the library holds
     * the document now, throwing [NotHeldException] if it was purged.
     */
    public val pageCount: Int get() = rust { library.ffi.pageCount(id) }.toInt()

    /**
     * Whether the document is an EPUB the tablet never laid out, which lists no page ids until
     * [setPageCount] or [givePageIds] gives it some, throwing [NotHeldException] if it was purged.
     */
    public val needsPageIds: Boolean get() = rust { library.ffi.needsPageIds(id) }

    /**
     * Gives an EPUB that lists no page ids [count] of them, as [setPageCount] does, unless it
     * [needs none][needsPageIds], throwing as [setPageCount] does.
     */
    public suspend fun givePageIds(count: Int): Document {
        require(count >= 0) { "a page count is not negative: $count" }
        return refreshed(rust { library.ffi.givePageIds(id, count.toUInt()) }.bytes) as Document
    }

    /**
     * The document as a zip of its files, with the edits not yet sent, as
     * [cc.hafa.rmapikt.Client.documentArchive] writes one, throwing [ExportException].
     */
    public suspend fun archive(): ByteArray = rust { library.ffi.archive(id) }

    /**
     * Writes the zip [archive] makes to [out], fetching and zipping a file at a time, so no more
     * than about one file is held at once; throws as [archive] does, having written part of it.
     * [out] is left open.
     */
    public suspend fun archive(out: OutputStream) {
        rust { library.ffi.archiveChunks(id) }.use { chunks ->
            while (true) {
                val chunk = rust { chunks.nextChunk() } ?: break
                withContext(Dispatchers.IO) { out.write(chunk) }
            }
        }
    }

    /**
     * The kinds of body it has, the EPUB first and then the PDF, as the account lists them,
     * whatever order its files are in; throws [NotHeldException] if it was purged.
     */
    public val bodies: List<BodyKind> get() = rust { library.ffi.bodies(id) }.map { it.public() }

    /**
     * Adds a blank page at [position] and returns it, throwing [ContentException]. It edits the
     * page list, `cPages`, when the document has one, and else its `pages` list, when that lists
     * ids; a document with neither throws [ContentException.Edit] with
     * [cc.hafa.rmapikt.ContentEditException.NoPageList] until [setPages] or [setPageCount] gives
     * it ids.
     */
    public suspend fun addPage(position: PagePosition): DocumentPage {
        val added = rust { library.ffi.addPage(id, position.ffi(), null) }
        return DocumentPage(refreshed(added.document.bytes) as Document, added.page)
    }

    /**
     * Sets the page ids of a document without a page list as [cc.hafa.rmapikt.files.DocumentContent.setPages] does.
     *
     * @throws ContentException [ContentException.Edit] with
     *   [cc.hafa.rmapikt.ContentEditException.HasPageList] if the document has a page list, or
     *   [cc.hafa.rmapikt.ContentEditException.DuplicatePage] if [pages] lists an id twice
     */
    public suspend fun setPages(pages: List<PageId>): Document =
        refreshed(rust { library.ffi.setPages(id, pages) }.bytes) as Document

    /**
     * Sets an EPUB's page ids to [count], keeping those it lists in order, as [setPages] sets them.
     *
     * @throws IllegalArgumentException if [count] is negative
     * @throws ContentException [ContentException.Edit] with
     *   [cc.hafa.rmapikt.ContentEditException.HasPdf] if the document has a PDF,
     *   [cc.hafa.rmapikt.ContentEditException.NotEpub] if it is not an EPUB, or
     *   [cc.hafa.rmapikt.ContentEditException.HasPageList] if it has a page list
     */
    public suspend fun setPageCount(count: Int): Document {
        require(count >= 0) { "a page count is not negative: $count" }
        return refreshed(rust { library.ffi.setPageCount(id, count.toUInt()) }.bytes) as Document
    }

    /**
     * Sets the page the reader was last on by its index, throwing as [setPageCount] does and
     * [IllegalArgumentException] if [index] is negative.
     *
     * An EPUB with no PDF and no page list that lists [index] page ids or fewer first gets ids up
     * to that page, as [setPageCount] gives them, keeping those it lists, as the reMarkable Mac app
     * does, since the tablet ignores a page past the ids listed.
     */
    public suspend fun setLastOpenedIndex(index: Int): Document {
        require(index >= 0) { "a page index is not negative: $index" }
        return refreshed(rust { library.ffi.setLastOpenedIndex(id, index.toUInt()) }.bytes) as Document
    }

    /** The page the reader was last on, if the document still lists it, throwing [ContentException]. */
    public suspend fun lastOpenedPage(): DocumentPage? =
        rust { library.ffi.lastOpenedPage(id) }?.let { DocumentPage(this, it) }

    override fun rename(name: String): Document = super.rename(name) as Document

    override fun moveTo(place: Place): Document = super.moveTo(place) as Document

    override fun trash(): Document = super.trash() as Document

    override fun restore(): Document = super.restore() as Document

    override fun restoreInto(folder: Folder): Document = super.restoreInto(folder) as Document

    override fun star(starred: Boolean): Document = super.star(starred) as Document

    /** Adds the tag [name], unless it has it, throwing [ContentException]. */
    public suspend fun addTag(name: String): Document = tagged(name, add = true) as Document

    /** Removes the tag [name], throwing [ContentException]. */
    public suspend fun removeTag(name: String): Document = tagged(name, add = false) as Document
}

/**
 * A template item of a [Library], whose definition its `.template` holds.
 *
 * [definition] reads the definition with the edits not yet sent, offline once a sync stored it, and
 * [putDefinition] queues the edits made with its setters; the next sync merges them field by field
 * with the account's copy, where of a field both changed the later change wins. A template has no
 * tags.
 */
public class LibraryTemplate internal constructor(library: Library, record: ItemRecord, batch: Batch?) :
    Entry(library, record, batch) {
    /** Its definition with the edits not yet sent, fetched if need be, throwing [DefinitionException]. */
    public suspend fun definition(): Definition = Definition(rust { library.ffi.definition(id) })

    /**
     * Queues the edits made to [definition] since it was read or last put, takes them as made, and
     * returns the template as it is now, throwing [DefinitionException]. Until this returns,
     * [definition]'s setters and another put of it throw [IllegalStateException].
     */
    public suspend fun putDefinition(definition: Definition): LibraryTemplate =
        refreshed(edited(rust { library.ffi.putDefinition(id, definition.handle) }).bytes) as LibraryTemplate

    override fun rename(name: String): LibraryTemplate = super.rename(name) as LibraryTemplate

    override fun moveTo(place: Place): LibraryTemplate = super.moveTo(place) as LibraryTemplate

    override fun trash(): LibraryTemplate = super.trash() as LibraryTemplate

    override fun restore(): LibraryTemplate = super.restore() as LibraryTemplate

    override fun restoreInto(folder: Folder): LibraryTemplate = super.restoreInto(folder) as LibraryTemplate

    override fun star(starred: Boolean): LibraryTemplate = super.star(starred) as LibraryTemplate
}

internal fun PagePosition.ffi(): FfiPagePosition = when (this) {
    PagePosition.START -> FfiPagePosition.START
    PagePosition.END -> FfiPagePosition.END
}

/** Every item of a library as it was at [version], in id order. */
public class Entries internal constructor(
    /** The library's version these items are from. */
    public val version: LibraryVersion,
    items: List<Entry>,
) : List<Entry> by items

/** What changed in a library since a version, as [Library.changesSince] reads it. */
public class Changes internal constructor(
    /** The library's version these changes bring a reader to. */
    public val version: LibraryVersion,
    /** The items made or changed, as they are now, in id order. */
    public val changed: List<Entry>,
    /** The ids of the items removed, in id order. */
    public val removed: List<ItemId>,
)

/** the items of one buffer, which find each other's folders */
internal class Batch(buffer: ItemsBuffer, library: Library) {
    val version: LibraryVersion = LibraryVersion(buffer.stamp, buffer.number)
    val items: List<Entry> = List(buffer.count) { index ->
        val record = ItemRecord(buffer, buffer.item(index))
        when {
            record.isFolder -> Folder(library, record, this)
            record.isTemplate -> LibraryTemplate(library, record, this)
            else -> Document(library, record, this)
        }
    }
    val removed: List<ItemId> = List(buffer.removedCount, buffer::removed)
    private val folders: Map<ItemId, Folder> by lazy { items.filterIsInstance<Folder>().associateBy { it.id } }

    fun folder(id: ItemId): Folder? = folders[id]
}
