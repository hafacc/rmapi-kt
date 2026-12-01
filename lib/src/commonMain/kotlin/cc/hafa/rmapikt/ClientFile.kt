package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiBatchRun
import cc.hafa.rmapikt.ffi.FfiClientPage
import cc.hafa.rmapikt.ffi.FfiContent
import cc.hafa.rmapikt.ffi.FfiDocumentContent
import cc.hafa.rmapikt.ffi.FfiFolderContent
import cc.hafa.rmapikt.ffi.FfiHeldFile
import cc.hafa.rmapikt.ffi.FfiHeldPage
import cc.hafa.rmapikt.ffi.FfiHeldRun
import cc.hafa.rmapikt.ffi.FfiMetadata
import cc.hafa.rmapikt.ffi.FfiOnConflict
import cc.hafa.rmapikt.ffi.FfiPage
import cc.hafa.rmapikt.ffi.FfiPageData
import cc.hafa.rmapikt.ffi.FfiPageHighlights
import cc.hafa.rmapikt.ffi.FfiPageMetadata
import cc.hafa.rmapikt.ffi.FfiRef
import cc.hafa.rmapikt.ffi.FfiTemplate
import cc.hafa.rmapikt.ffi.FfiTemplateContent
import cc.hafa.rmapikt.files.Content
import cc.hafa.rmapikt.files.DocumentContent
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.FolderContent
import cc.hafa.rmapikt.files.Metadata
import cc.hafa.rmapikt.files.PUT_RUNNING
import cc.hafa.rmapikt.files.PageData
import cc.hafa.rmapikt.files.PageHighlights
import cc.hafa.rmapikt.files.PageMetadata
import cc.hafa.rmapikt.files.Template
import cc.hafa.rmapikt.files.TemplateContent
import cc.hafa.rmapikt.files.edited
import cc.hafa.rmapikt.files.page.MergeException
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.PageEditor
import cc.hafa.rmapikt.files.page.PageView
import cc.hafa.rmapikt.kind.Document
import cc.hafa.rmapikt.kind.Folder
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.kind.Template as TemplateKind
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/** What a [ClientFile.push] does when the account's copy changed since the read. */
public enum class OnConflict {
    /** Throw [PushException.HashChanged], leaving the file and its reference as they were. */
    FAIL,

    /**
     * Read the account's copy, merge the edits onto it as the file's `merge` does, and push
     * that, up to [ClientOptions.maxGenerationRetries] times.
     */
    MERGE,
    ;

    internal fun ffi(): FfiOnConflict = when (this) {
        FAIL -> FfiOnConflict.FAIL
        MERGE -> FfiOnConflict.MERGE
    }
}

/**
 * An item's file read through a [Client], held with the client and the item's reference, to
 * edit and [push] back.
 *
 * Each is the file it holds, read and edited with that file's own getters and setters: a
 * [ClientMetadata] is a [Metadata], a [ClientDocumentContent], [ClientFolderContent] or
 * [ClientTemplateContent] the `.content` of its kind, a [ClientTemplate] a [Template], and a
 * [ClientPage] a page, edited with [ClientPage.edit], and a [ClientPageData],
 * [ClientPageMetadata] or [ClientHighlights] a [PageData], [PageMetadata] or [PageHighlights].
 * Each file's `merge` takes a newer copy's changes in and keeps where the file was read from,
 * and each one's `intoInner` gives the item's reference and the file, no longer held, with
 * the page's id between them for a page, its layer names or its highlights, and leaves the
 * object it was called on closed.
 *
 * [push] writes the edits in one root write and moves [item] on to the reference written; the
 * file then holds what was written, with no edits, so it can be edited and pushed again. A file
 * with no edits writes nothing and succeeds, whatever the account holds, and stays as it was.
 * When the account's copy of an edited file changed since the read,
 * [OnConflict.FAIL], the default, throws [PushException.HashChanged], and [OnConflict.MERGE]
 * merges the edits onto the newer copy and pushes that. [pull] makes that merge alone. A failed
 * push or pull leaves the file and [item] as they were. A [Batch] from [Client.batch] does the
 * same for many files, of any items, at once.
 *
 * Until a push, pull or put of the file returns, its setters and another push, pull or put of
 * it throw [IllegalStateException]. After its `intoInner` or its `close`, every call on the
 * object throws [IllegalStateException]. After the client's library signs out, a [push] of a
 * file with no edits still succeeds and sends nothing, and a [push] with edits or a [pull]
 * throws [IllegalStateException].
 *
 * ```
 * val content = client.content(document)
 * content.addTag("work")
 * val item = content.push(OnConflict.MERGE)
 * ```
 */
public sealed interface ClientFile<out K : Kind> : AutoCloseable {
    /** The item's reference, as of the read or the last push or pull. */
    public val item: ItemRef<K>

    /**
     * Writes the file's edits and returns the item's new reference, which [item] then holds.
     *
     * @throws PushException [PushException.NotFound] if the account no longer lists the item,
     *   [PushException.HashChanged] if its file changed since the read and [onConflict] is
     *   [OnConflict.FAIL] or the merges ran out, [PushException.PageNotFound] for a page the
     *   document does not list, and [PushException.Merge] for edits that could not be merged
     *   onto the account's copy
     */
    public suspend fun push(onConflict: OnConflict = OnConflict.FAIL): ItemRef<K>

    /**
     * Reads the account's copy of the file and merges the edits onto it, as the file's `merge`
     * does, moving [item] on to the reference the account lists now; nothing is written.
     *
     * @throws PullException [PullException.NotFound] if the account no longer lists the item,
     *   and [PullException.Merge] for edits that could not be merged
     */
    public suspend fun pull()
}

private const val NOT_HELD = "the file is closed or no longer held with its client"

private const val LET_GO = "the file was closed or let go of with intoInner"

/** what a file object's `toString` shows for the item once the file is no longer held */
private const val NO_ITEM = "not held"

private const val ONE_RUNNING = "a push, pull or put of one of the files is running; try once that returns"

private const val ONE_NOT_HELD = "one of the files is closed or no longer held with its client"

/** the reference a held file object gives, of the kind its read named */
private fun <K : Kind> itemOf(ref: FfiRef?): ItemRef<K> = checkNotNull(ref) { NOT_HELD }.typed()

/** the reference a push, pull or into-inner of a held file object gave */
private fun <K : Kind> FfiHeldRun.item(): ItemRef<K> = when (this) {
    is FfiHeldRun.Ran -> item.typed()
    FfiHeldRun.Running -> error(PUT_RUNNING)
    FfiHeldRun.NotHeld -> error(NOT_HELD)
}

/** a push or pull of a file read through this client, run as [pushed] runs one */
private inline fun <K : Kind> Client.moved(run: () -> FfiHeldRun): ItemRef<K> = pushed { rust(run) }.item()

/**
 * [run], a push or pull the core runs as it would with no sign-out, so a push of no edits
 * succeeds; one the core refuses fails as the client's calls do after a sign-out
 */
internal inline fun <T> Client.pushed(run: () -> T): T = try {
    run()
} catch (failure: RmapiException) {
    try {
        usable()
    } catch (refused: IllegalStateException) {
        refused.initCause(failure)
        throw refused
    }
    throw failure
}

/** fail a push or pull of many files that one of them refused */
internal fun FfiBatchRun.ran() {
    when (this) {
        FfiBatchRun.RAN -> Unit
        FfiBatchRun.RUNNING -> error(ONE_RUNNING)
        FfiBatchRun.NOT_HELD -> error(ONE_NOT_HELD)
    }
}

/** An item's `.metadata` read through a [Client], to edit and [push]. */
public class ClientMetadata<out K : Kind> internal constructor(internal val client: Client, handle: FfiMetadata) :
    Metadata(handle),
    ClientFile<K> {
    @Volatile
    private var held: FfiMetadata? = handle

    override val handle: FfiMetadata get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: ItemRef<K> get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): ItemRef<K> = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<K> { handle.pull() }
    }

    /** The item's reference and the file, no longer held; every call on this then throws [IllegalStateException]. */
    public fun intoInner(): Pair<ItemRef<K>, Metadata> {
        val file = handle
        val item = file.intoInner().item<K>()
        held = null
        return item to Metadata(file)
    }

    override fun toString(): String = "ClientMetadata(${held?.heldItem()?.typed<K>() ?: NO_ITEM})"
}

/**
 * An item's `.content` read through a [Client], of its kind: a [ClientDocumentContent],
 * [ClientFolderContent] or [ClientTemplateContent], each the [Content] of its kind.
 */
public sealed interface ClientContent<out K : Kind> : ClientFile<K> {
    /** Every key this version does not read into a field. */
    public val extra: JsonObject

    /** Whether an edit changed this copy since it was read. */
    public val hasEdits: Boolean

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray
}

/** A document's `.content` read through a [Client], to edit and [push]. */
public class ClientDocumentContent internal constructor(internal val client: Client, handle: FfiDocumentContent) :
    DocumentContent(handle),
    ClientContent<Document> {
    @Volatile
    private var held: FfiDocumentContent? = handle

    override val handle: FfiDocumentContent get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: DocumentRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): DocumentRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Document> { handle.pull() }
    }

    /**
     * The document's reference and the file, no longer held; every call on this then throws
     * [IllegalStateException].
     */
    public fun intoInner(): Pair<DocumentRef, DocumentContent> {
        val file = handle
        val item = file.intoInner().item<Document>()
        held = null
        return item to DocumentContent(file)
    }

    /**
     * Sets an EPUB's page ids to [count], keeping those it lists in order, once a read finds no PDF; returns this.
     *
     * @throws PageCountException [PageCountException.Account] if the file list could not be
     *   read, and [PageCountException.Edit] with [ContentEditException.HasPdf] if the document
     *   has a PDF, [ContentEditException.NotEpub] if it is not an EPUB, and
     *   [ContentEditException.HasPageList] if it has a page list; the file is then left as it was
     * @throws IllegalArgumentException if [count] is negative
     */
    public suspend fun setPageCount(count: Int): ClientDocumentContent = apply {
        require(count >= 0) { "a page count is not negative: $count" }
        client.usable()
        edited(rust { handle.setPageCount(count.toUInt()) })
    }

    override fun toString(): String = "ClientDocumentContent(${held?.heldItem()?.typed<Document>() ?: NO_ITEM})"
}

/** A folder's `.content` read through a [Client], to edit and [push]. */
public class ClientFolderContent internal constructor(internal val client: Client, handle: FfiFolderContent) :
    FolderContent(handle),
    ClientContent<Folder> {
    @Volatile
    private var held: FfiFolderContent? = handle

    override val handle: FfiFolderContent get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: FolderRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): FolderRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Folder> { handle.pull() }
    }

    /** The folder's reference and the file, no longer held; every call on this then throws [IllegalStateException]. */
    public fun intoInner(): Pair<FolderRef, FolderContent> {
        val file = handle
        val item = file.intoInner().item<Folder>()
        held = null
        return item to FolderContent(file)
    }

    override fun toString(): String = "ClientFolderContent(${held?.heldItem()?.typed<Folder>() ?: NO_ITEM})"
}

/** A template's `.content` read through a [Client], to edit and [push]. */
public class ClientTemplateContent internal constructor(internal val client: Client, handle: FfiTemplateContent) :
    TemplateContent(handle),
    ClientContent<TemplateKind> {
    @Volatile
    private var held: FfiTemplateContent? = handle

    override val handle: FfiTemplateContent get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: TemplateRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): TemplateRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<TemplateKind> { handle.pull() }
    }

    /**
     * The template's reference and the file, no longer held; every call on this then throws
     * [IllegalStateException].
     */
    public fun intoInner(): Pair<TemplateRef, TemplateContent> {
        val file = handle
        val item = file.intoInner().item<TemplateKind>()
        held = null
        return item to TemplateContent(file)
    }

    override fun toString(): String =
        "ClientTemplateContent(${held?.heldItem()?.typed<TemplateKind>() ?: NO_ITEM})"
}

/** A template's `.template` read through a [Client], to edit and [push]. */
public class ClientTemplate internal constructor(internal val client: Client, handle: FfiTemplate) :
    Template(handle),
    ClientFile<TemplateKind> {
    @Volatile
    private var held: FfiTemplate? = handle

    override val handle: FfiTemplate get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: TemplateRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): TemplateRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<TemplateKind> { handle.pull() }
    }

    /**
     * The template's reference and the file, no longer held; every call on this then throws
     * [IllegalStateException].
     */
    public fun intoInner(): Pair<TemplateRef, Template> {
        val file = handle
        val item = file.intoInner().item<TemplateKind>()
        held = null
        return item to Template(file)
    }

    override fun toString(): String = "ClientTemplate(${held?.heldItem()?.typed<TemplateKind>() ?: NO_ITEM})"
}

/**
 * A page of a document read through a [Client], which it edits as its own install, to [push].
 *
 * The client holds one copy of a page at a time and refuses a second until this is closed:
 * [close] it, `use` it, or take the page out with [intoInner]. Every call throws
 * [IllegalStateException] once it is closed.
 */
public class ClientPage internal constructor(
    internal val client: Client,
    handle: FfiPage,
    /** The id of the document the page is of. */
    public val document: ItemId,
    /** The page's id. */
    public val id: PageId,
) : PageView(handle),
    ClientFile<Document>,
    AutoCloseable {
    override val item: DocumentRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): DocumentRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Document> { handle.pull() }
    }

    /** The calls that edit the page, as the client. */
    public fun edit(): PageEditor = PageEditor(handle, null)

    /**
     * Puts this page's edits on [newer], a newer copy such as the account's, and holds that, as
     * [Page.merge] does, keeping where this one was read from.
     *
     * @throws MergeException when they disagree where no rule decides; the page is left as it was
     */
    public fun merge(newer: PageView): Unit = rust { handle.merge(newer.handle) }

    /**
     * The document's reference, the page's id and the page, no longer held by the client, which
     * closes this.
     */
    public fun intoInner(): Triple<DocumentRef, PageId, Page> = when (val run = handle.intoInner()) {
        is FfiHeldPage.Ran -> Triple(run.item.typed<Document>(), id, Page(run.page))
        FfiHeldPage.Running -> error(PUT_RUNNING)
        FfiHeldPage.NotHeld -> error(NOT_HELD)
    }

    /** Lets the client hand the page out again and frees it; a page already closed is left as it is. */
    override fun close(): Unit = handle.release()

    override fun toString(): String = "ClientPage($document $id)"

    internal companion object {
        fun of(client: Client, page: FfiClientPage): ClientPage = ClientPage(client, page.page, page.document, page.id)
    }
}

/**
 * A document's `.pagedata`, the template name of each page, read through a [Client], to edit
 * and [push]; a document without one reads as one that names no template.
 */
public class ClientPageData internal constructor(internal val client: Client, handle: FfiPageData) :
    PageData(handle),
    ClientFile<Document> {
    @Volatile
    private var held: FfiPageData? = handle

    override val handle: FfiPageData get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: DocumentRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): DocumentRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Document> { handle.pull() }
    }

    /**
     * The document's reference and the file, no longer held; every call on this then throws
     * [IllegalStateException].
     */
    public fun intoInner(): Pair<DocumentRef, PageData> {
        val file = handle
        val item = file.intoInner().item<Document>()
        held = null
        return item to PageData(file)
    }

    override fun toString(): String = "ClientPageData(${held?.heldItem()?.typed<Document>() ?: NO_ITEM})"
}

/**
 * The metadata file of page [id], its layer names, read through a [Client], to edit and
 * [push]; a page without one reads as one with no layers.
 */
public class ClientPageMetadata internal constructor(
    internal val client: Client,
    handle: FfiPageMetadata,
    /** The page's id. */
    public val id: PageId,
) : PageMetadata(handle),
    ClientFile<Document> {
    @Volatile
    private var held: FfiPageMetadata? = handle

    override val handle: FfiPageMetadata get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: DocumentRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): DocumentRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Document> { handle.pull() }
    }

    /**
     * The document's reference, the page's id and the file, no longer held; every call on this then
     * throws [IllegalStateException].
     */
    public fun intoInner(): Triple<DocumentRef, PageId, PageMetadata> {
        val file = handle
        val item = file.intoInner().item<Document>()
        held = null
        return Triple(item, id, PageMetadata(file))
    }

    override fun toString(): String = "ClientPageMetadata(${held?.heldItem()?.typed<Document>() ?: NO_ITEM} $id)"
}

/**
 * The highlights file of page [id] read through a [Client], to edit and [push]; a page without
 * one reads as one with none.
 */
public class ClientHighlights internal constructor(
    internal val client: Client,
    handle: FfiPageHighlights,
    /** The page's id. */
    public val id: PageId,
) : PageHighlights(handle),
    ClientFile<Document> {
    @Volatile
    private var held: FfiPageHighlights? = handle

    override val handle: FfiPageHighlights get() = checkNotNull(held) { LET_GO }

    override fun close() {
        held?.also { held = null }?.destroy()
    }

    override val item: DocumentRef get() = itemOf(handle.heldItem())

    override suspend fun push(onConflict: OnConflict): DocumentRef = client.moved { handle.push(onConflict.ffi()) }

    override suspend fun pull() {
        client.moved<Document> { handle.pull() }
    }

    /**
     * The document's reference, the page's id and the file, no longer held; every call on this then
     * throws [IllegalStateException].
     */
    public fun intoInner(): Triple<DocumentRef, PageId, PageHighlights> {
        val file = handle
        val item = file.intoInner().item<Document>()
        held = null
        return Triple(item, id, PageHighlights(file))
    }

    override fun toString(): String = "ClientHighlights(${held?.heldItem()?.typed<Document>() ?: NO_ITEM} $id)"
}

/** the file as a [Batch] hands it to the core */
internal fun ClientFile<*>.ffi(): FfiHeldFile = when (this) {
    is ClientMetadata<*> -> FfiHeldFile.Metadata(handle)
    is ClientDocumentContent -> FfiHeldFile.DocumentContent(handle)
    is ClientFolderContent -> FfiHeldFile.FolderContent(handle)
    is ClientTemplateContent -> FfiHeldFile.TemplateContent(handle)
    is ClientTemplate -> FfiHeldFile.Template(handle)
    is ClientPage -> FfiHeldFile.Page(handle)
    is ClientPageData -> FfiHeldFile.PageData(handle)
    is ClientPageMetadata -> FfiHeldFile.PageMetadata(handle)
    is ClientHighlights -> FfiHeldFile.Highlights(handle)
}

/** the client the file was read through */
internal val ClientFile<*>.client: Client
    get() = when (this) {
        is ClientMetadata<*> -> client
        is ClientDocumentContent -> client
        is ClientFolderContent -> client
        is ClientTemplateContent -> client
        is ClientTemplate -> client
        is ClientPage -> client
        is ClientPageData -> client
        is ClientPageMetadata -> client
        is ClientHighlights -> client
    }

/** the file's name in its item */
internal val ClientFile<*>.fileName: FileName
    get() = when (this) {
        is ClientMetadata<*> -> FileName.Role(FileRole.Metadata)
        is ClientContent<*> -> FileName.Role(FileRole.Content)
        is ClientTemplate -> FileName.Role(FileRole.Template)
        is ClientPage -> FileName.Page(id)
        is ClientPageData -> FileName.Role(FileRole.PageData)
        is ClientPageMetadata -> FileName.PageMetadata(id)
        is ClientHighlights -> FileName.Highlights(id)
    }

/** the held `.content`, of the kind the core read */
internal fun FfiContent.held(client: Client): ClientContent<Kind> = when (this) {
    is FfiContent.Document -> ClientDocumentContent(client, content)
    is FfiContent.Folder -> ClientFolderContent(client, content)
    is FfiContent.Template -> ClientTemplateContent(client, content)
}

internal fun Content.ffi(): FfiContent = when (this) {
    is DocumentContent -> FfiContent.Document(handle)
    is FolderContent -> FfiContent.Folder(handle)
    is TemplateContent -> FfiContent.Template(handle)
}
