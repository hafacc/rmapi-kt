package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiPageHighlightsFile
import cc.hafa.rmapikt.ffi.FfiPageMetadataFile
import cc.hafa.rmapikt.ffi.FfiBody
import cc.hafa.rmapikt.ffi.FfiClient
import cc.hafa.rmapikt.ffi.FfiClientOptions
import cc.hafa.rmapikt.ffi.FfiNotification
import cc.hafa.rmapikt.ffi.FfiClientPage
import cc.hafa.rmapikt.ffi.FfiContent
import cc.hafa.rmapikt.ffi.FfiClientState
import cc.hafa.rmapikt.ffi.FfiPagePut
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.PageView
import cc.hafa.rmapikt.files.page.ffi
import cc.hafa.rmapikt.ffi.FfiDocumentBody
import cc.hafa.rmapikt.ffi.FfiItemKind
import cc.hafa.rmapikt.ffi.defaultClientOptions
import cc.hafa.rmapikt.files.DocumentContent
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FolderContent
import cc.hafa.rmapikt.files.Metadata
import cc.hafa.rmapikt.files.PageData
import cc.hafa.rmapikt.files.PageHighlights
import cc.hafa.rmapikt.files.PageMetadata
import cc.hafa.rmapikt.files.Template
import cc.hafa.rmapikt.files.edited
import cc.hafa.rmapikt.files.TemplateContent
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.BlobStore
import cc.hafa.rmapikt.platform.HandoffBlobStore
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.PlatformAdapter
import cc.hafa.rmapikt.platform.StoreException
import cc.hafa.rmapikt.platform.StoreReading
import cc.hafa.rmapikt.platform.ffi
import cc.hafa.rmapikt.platform.storing
import cc.hafa.rmapikt.raw.RawClient
import cc.hafa.rmapikt.raw.RootIndex
import cc.hafa.rmapikt.raw.RootInfo
import cc.hafa.rmapikt.raw.public
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import okio.Sink
import okio.buffer
import okio.use

/** The options of a [Client]; an [IllegalArgumentException] for a negative count. */
public data class ClientOptions(
    /** The host that issues device and session tokens. */
    public val authHost: String = AUTH_HOST,
    /** The host of the blob store and the root pointer. */
    public val rawHost: String = RAW_HOST,
    /** The host of the ingestion endpoint. */
    public val uploadHost: String = UPLOAD_HOST,
    /** The most characters of text the client's cache holds. */
    public val maxCacheChars: Long = DEFAULTS.maxCacheChars.toLong(),
    /** How many times an edit is retried after another client wrote the root first. */
    public val maxGenerationRetries: Int = DEFAULTS.maxGenerationRetries.toInt(),
    /** How many times one request renews a refused session before it fails, 0 for never. */
    public val maxSessionRenewals: Int = DEFAULTS.maxSessionRenewals.toInt(),
    /** The name the client's page-editing id comes from, unique per program on a token. */
    public val name: String = DEFAULTS.name,
) {
    init {
        require(maxCacheChars >= 0) { "a character count is not negative: $maxCacheChars" }
        require(maxGenerationRetries >= 0) { "a retry count is not negative: $maxGenerationRetries" }
        require(maxSessionRenewals >= 0) { "a renewal count is not negative: $maxSessionRenewals" }
    }

    internal fun ffi(): FfiClientOptions = FfiClientOptions(
        authHost,
        rawHost,
        uploadHost,
        maxCacheChars.toULong(),
        maxGenerationRetries.toUInt(),
        maxSessionRenewals.toUInt(),
        name,
    )

    /** The account's hosts. */
    public companion object {
        private val DEFAULTS: FfiClientOptions = defaultClientOptions()

        /** The default host that issues device and session tokens. */
        public val AUTH_HOST: String = DEFAULTS.authHost

        /** The default host of the blob store and the root pointer. */
        public val RAW_HOST: String = DEFAULTS.rawHost

        /** The default host of the ingestion endpoint. */
        public val UPLOAD_HOST: String = DEFAULTS.uploadHost
    }
}

/**
 * A client of one reMarkable account, with one call for each thing done to it.
 *
 * Make one from a [DeviceToken] without going online, or with [fromSession] from a session
 * token; the [Platform] defaults to an [OkHttpPlatform] and the [ClientOptions] to the
 * account's hosts. Every call that goes online is a `suspend fun` and throws the
 * [RmapiException] family of its Rust error. An edit takes the [ItemRef] it read and returns
 * the item's new one, and fails with `HashChanged` if the item changed since. [metadata],
 * [content], [template], [page], [pageData], [pageMetadata] and [highlights] read a file held
 * with the client and the item's reference, a [ClientFile] to edit and push back; the `put`
 * calls write a file given whole. [raw] reaches the protocol below.
 *
 * ```
 * val client = Client(DeviceToken.parse(saved))
 * val listing = client.listItems()
 * val folder = client.createFolder("reading")
 * client.rename(folder, "read")
 * ```
 *
 * Once loaded into a [cc.hafa.rmapikt.library.Library], every call throws
 * [IllegalStateException] while the load runs and after the library signs out. Calls that are
 * not `suspend` run on the calling thread; keep large pages and listings off the main thread.
 */
@Suppress("TooManyFunctions")
public class Client internal constructor(internal val ffi: FfiClient, internal val platform: Platform) : AutoCloseable {
    /**
     * Makes a client of [token] without going online; the first call that needs a session
     * fetches one, and throws that fetch's error if it fails.
     */
    public constructor(
        token: DeviceToken,
        platform: Platform = OkHttpPlatform(),
        options: ClientOptions = ClientOptions(),
    ) : this(FfiClient(PlatformAdapter(platform), token, options.ffi()), platform)

    internal val handle: FfiClient get() = usable()

    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = ffi.destroy()

    /** the client to call; [IllegalStateException] while it loads into a library or after that signed out */
    internal fun usable(): FfiClient = when (ffi.state()) {
        FfiClientState.USABLE -> ffi
        FfiClientState.LOADING -> error("the client is being loaded into a library")
        FfiClientState.SIGNED_OUT -> error("the client's library signed out")
    }

    /** the library this client was loaded into, handed out again so its handles compare as one library's */
    @Volatile
    internal var library: Library? = null

    /** This client's device. */
    public val deviceId: DeviceId get() = rust { handle.deviceId() }

    /** The account's blobs and root, one request at a time, sharing this client's session and cache. */
    public val raw: RawClient by lazy { RawClient(handle.raw()) }

    /** Uses [session] from now on, throwing [OtherDeviceException] for a session of another device. */
    public fun setSession(session: SessionToken): Unit = rust { handle.setSession(session) }

    /** Reads the root afresh. */
    public suspend fun refresh(): RootInfo = rust { handle.refresh().public() }

    /** The root index the client last read. */
    public suspend fun rootIndex(): RootIndex = rust { RootIndex(handle.rootIndex()) }

    /** A reference to every item of the account, each of its kind. */
    public suspend fun listRefs(): List<ItemRef<Kind>> = rust { handle.listRefs().map { it.public() } }

    /** Every item of the account with its metadata. */
    public suspend fun listItems(): Listing = listing(withContent = false)

    /** Every item of the account with its metadata and its content. */
    public suspend fun listItemsWithContent(): Listing = listing(withContent = true)

    private suspend fun listing(withContent: Boolean): Listing = rust {
        val listing = handle.listItems(withContent)
        Listing(listedItems(listing.items, listing.files), listing.unreadable.map { it.public() })
    }

    /** [item]'s reference as a document's, throwing [KindException.WrongKind] for another kind. */
    public suspend fun checkDocument(item: ItemRef<*>): DocumentRef =
        rust { handle.checkKind(item.ffi(), FfiItemKind.DOCUMENT).typed() }

    /** [item]'s reference as a folder's, throwing [KindException.WrongKind] for another kind. */
    public suspend fun checkFolder(item: ItemRef<*>): FolderRef =
        rust { handle.checkKind(item.ffi(), FfiItemKind.FOLDER).typed() }

    /** [item]'s reference as a template's, throwing [KindException.WrongKind] for another kind. */
    public suspend fun checkTemplate(item: ItemRef<*>): TemplateRef =
        rust { handle.checkKind(item.ffi(), FfiItemKind.TEMPLATE).typed() }

    /** [item]'s `.metadata`, held with this client and [item] to edit and [ClientFile.push]. */
    public suspend fun <K : Kind> metadata(item: ItemRef<K>): ClientMetadata<K> =
        ClientMetadata(this, rust { handle.metadata(item.ffi()) })

    /**
     * Writes [metadata] as [item]'s `.metadata`, then holds what was written, as
     * [ClientFile.push] with [OnConflict.FAIL] does. Until this returns, [metadata]'s setters
     * and another push, pull or put of it throw [IllegalStateException].
     */
    public suspend fun <K : Kind> putMetadata(item: ItemRef<K>, metadata: Metadata): ItemRef<K> =
        edited(rust { handle.putMetadata(item.ffi(), metadata.handle) }).typed()

    /** [item]'s `.content`, of its kind, held with this client and [item] to edit and [ClientFile.push]. */
    public suspend fun content(item: ItemRef<*>): ClientContent<Kind> = rust { handle.content(item.ffi()).held(this) }

    /** A document's `.content`, held with this client and [item]. */
    @JvmName("documentContent")
    public suspend fun content(item: DocumentRef): ClientDocumentContent =
        rust { ClientDocumentContent(this, (handle.content(item.ffi()) as FfiContent.Document).content) }

    /** A folder's `.content`, held with this client and [item]. */
    @JvmName("folderContent")
    public suspend fun content(item: FolderRef): ClientFolderContent =
        rust { ClientFolderContent(this, (handle.content(item.ffi()) as FfiContent.Folder).content) }

    /** A template's `.content`, held with this client and [item]. */
    @JvmName("templateContent")
    public suspend fun content(item: TemplateRef): ClientTemplateContent =
        rust { ClientTemplateContent(this, (handle.content(item.ffi()) as FfiContent.Template).content) }

    /**
     * Writes [content] as a document's `.content`, then holds what was written, as
     * [ClientFile.push] with [OnConflict.FAIL] does. Until this returns, [content]'s setters
     * and another push, pull or put of it throw [IllegalStateException].
     */
    @JvmName("putDocumentContent")
    public suspend fun putContent(item: DocumentRef, content: DocumentContent): DocumentRef =
        edited(rust { handle.putContent(item.ffi(), content.ffi()) }).typed()

    /** Writes [content] as a folder's `.content`, as the document's [putContent] does. */
    @JvmName("putFolderContent")
    public suspend fun putContent(item: FolderRef, content: FolderContent): FolderRef =
        edited(rust { handle.putContent(item.ffi(), content.ffi()) }).typed()

    /** Writes [content] as a template's `.content`, as the document's [putContent] does. */
    @JvmName("putTemplateContent")
    public suspend fun putContent(item: TemplateRef, content: TemplateContent): TemplateRef =
        edited(rust { handle.putContent(item.ffi(), content.ffi()) }).typed()

    /** An empty [Batch] of files of this client, to push or pull together. */
    public fun batch(): Batch = Batch(this)

    /**
     * Pushes [files] as a [Batch] of them does.
     *
     * @throws AddException as [Batch.add] refuses a file, before any request
     * @throws PushException as [Batch.push] does
     */
    public suspend fun pushAll(files: List<ClientFile<*>>, onConflict: OnConflict = OnConflict.FAIL): Unit =
        batch().extend(files).push(onConflict)

    /**
     * Pulls [files] as a [Batch] of them does.
     *
     * @throws AddException as [Batch.add] refuses a file, before any request
     * @throws PullException as [Batch.pull] does
     */
    public suspend fun pullAll(files: List<ClientFile<*>>): Unit = batch().extend(files).pull()

    /** Renames [item] to [name]. */
    public suspend fun <K : Kind> rename(item: ItemRef<K>, name: String): ItemRef<K> =
        rust { handle.rename(item.ffi(), name).typed() }

    /** Moves [item] to [destination]. */
    public suspend fun <K : Kind> moveTo(item: ItemRef<K>, destination: Destination): ItemRef<K> =
        rust { handle.moveTo(item.ffi(), destination.ffi()).typed() }

    /** Moves [item] to the trash. */
    public suspend fun <K : Kind> trash(item: ItemRef<K>): ItemRef<K> = rust { handle.trash(item.ffi()).typed() }

    /** Takes [item] out of the trash to the root. */
    public suspend fun <K : Kind> restore(item: ItemRef<K>): ItemRef<K> = rust { handle.restore(item.ffi()).typed() }

    /** Takes [item] out of the trash into [folder]. */
    public suspend fun <K : Kind> restoreInto(item: ItemRef<K>, folder: FolderRef): ItemRef<K> =
        rust { handle.restoreInto(item.ffi(), folder.ffi()).typed() }

    /** Stars or unstars [item]. */
    public suspend fun <K : Kind> star(item: ItemRef<K>, starred: Boolean): ItemRef<K> =
        rust { handle.star(item.ffi(), starred).typed() }

    /** Deletes [item] from the account for good. */
    public suspend fun purge(item: ItemRef<*>): Unit = rust { handle.purge(item.ffi()) }

    /** Deletes [folder] and everything in it for good, giving the id of every item deleted. */
    public suspend fun purgeAll(folder: FolderRef): List<ItemId> = rust { handle.purgeAll(folder.ffi()) }

    /** Deletes everything in the trash for good, giving the id of every item deleted. */
    public suspend fun purgeTrash(): List<ItemId> = rust { handle.purgeTrash() }

    /**
     * Deletes exactly [ids] for good in one root write, each in the trash or in a folder there,
     * and not what is inside them; throws [PurgeItemsException], deleting nothing, if one is not.
     */
    public suspend fun purgeTrashItems(ids: List<ItemId>): Unit = rust { handle.purgeTrashItems(ids) }

    /** Moves every one of [items] to [destination] in one root write. */
    public suspend fun <K : Kind> moveMany(items: List<ItemRef<K>>, destination: Destination): ManyResult<K> =
        rust { handle.moveMany(items.map { it.ffi() }, destination.ffi()).public() }

    /** Moves every one of [items] to the trash in one root write. */
    public suspend fun <K : Kind> trashMany(items: List<ItemRef<K>>): ManyResult<K> =
        rust { handle.trashMany(items.map { it.ffi() }).public() }

    /** Deletes every one of [items] for good in one root write. */
    public suspend fun <K : Kind> purgeMany(items: List<ItemRef<K>>): ManyResult<K> =
        rust { handle.purgeMany(items.map { it.ffi() }).public() }

    /**
     * Makes a document named [name] from [body] in [destination].
     *
     * Bytes given to an [OkHttpPlatform] are sent from where they are, without a copy into the
     * core, and hashed unless they come with their hashes. Throws [CreateDocumentException].
     */
    public suspend fun createDocument(
        name: String,
        body: DocumentBody,
        destination: Destination = Destination.Root,
        options: DocumentOptions = DocumentOptions(),
    ): DocumentRef {
        suspend fun create(body: FfiDocumentBody): DocumentRef =
            rust { handle.createDocument(name, body, destination.ffi(), options.ffi()).typed() }
        return when (body) {
            is DocumentBody.Stored -> create(FfiDocumentBody.Stored(body.body.handle))
            is DocumentBody.Given -> {
                val kind = body.kind.ffi()
                when (val given = body.body) {
                    is Body.Bytes -> platform.lending(given) { source ->
                        if (source == null) {
                            create(FfiDocumentBody.Given(given.ffi(), kind))
                        } else {
                            create(FfiDocumentBody.Given(FfiBody.Held(platform.hash(source).ffi()), kind))
                        }
                    }
                    is Body.File -> create(FfiDocumentBody.Given(given.ffi(), kind))
                }
            }
        }
    }

    /** Makes a folder named [name] in [destination]. */
    public suspend fun createFolder(name: String, destination: Destination = Destination.Root): FolderRef =
        rust { handle.createFolder(name, destination.ffi()).typed() }

    /**
     * Has the platform's store hold [item]'s pdf or epub: the one of [kind], or of its own type
     * when null, with [onProgress] hearing it as it arrives. Cancelling the call stops the download
     * where it is, storing nothing.
     */
    public suspend fun storeBody(
        item: DocumentRef,
        kind: BodyKind? = null,
        onProgress: ((DownloadProgress) -> Unit)? = null,
    ): StoredDocumentBody = hearingDownload(onProgress) {
        rust { StoredDocumentBody(handle.storeBody(item.ffi(), kind?.ffi(), it)) }
    }

    /**
     * Writes [item]'s pdf or epub to [sink], the one of [kind] or of its own type when null,
     * and gives which it was. A [BlobStore] streams it without holding it in memory. [sink] is
     * flushed, not closed. A failure of the store, reading it back too, is an
     * [AccountException.Store] inside a [BodyException.Account], and a body the store drops
     * before it is read back is a [BodyException.Unavailable].
     */
    public suspend fun body(item: DocumentRef, sink: Sink, kind: BodyKind? = null): BodyKind {
        val stored = storeBody(item, kind)
        val store = platform.store
        try {
            withContext(Dispatchers.IO) {
                val streamed = storing {
                    (store as? BlobStore)?.takeUnless { it is HandoffBlobStore }?.read(stored.sha256)
                }
                val buffered = sink.buffer()
                if (streamed != null) {
                    storing { streamed.open() }.use { source -> buffered.writeAll(StoreReading(source)) }
                } else {
                    val hash = stored.sha256
                    val bytes = storing { store.get(hash) }
                        ?: throw BodyException.Unavailable(hash, "the store does not hold blob $hash")
                    buffered.write(bytes)
                }
                buffered.flush()
            }
        } catch (failure: StoreException) {
            val reason = failure.message ?: failure.toString()
            val error = AccountException.Store(reason, "the store failed: $reason", failure.thrown ?: failure)
            throw BodyException.Account(error)
        }
        return stored.kind
    }

    /** Makes a template from [template], named as it names itself, in [destination]. */
    public suspend fun createTemplate(template: Template, destination: Destination = Destination.Root): TemplateRef =
        rust { handle.createTemplate(template.handle, destination.ffi()).typed() }

    /** A template's `.template`, held with this client and [item] to edit and [ClientFile.push]. */
    public suspend fun template(item: TemplateRef): ClientTemplate =
        ClientTemplate(this, rust { handle.template(item.ffi()) })

    /**
     * Writes [template] as a template's `.template`, then holds what was written, as
     * [ClientFile.push] with [OnConflict.FAIL] does. Until this returns, [template]'s setters
     * and another push, pull or put of it throw [IllegalStateException].
     */
    public suspend fun putTemplate(item: TemplateRef, template: Template): TemplateRef =
        edited(rust { handle.putTemplate(item.ffi(), template.handle) }).typed()

    /**
     * A document's `.pagedata`, held with this client and [item] to edit and [ClientFile.push];
     * a document without one reads as one that names no template.
     */
    public suspend fun pageData(item: DocumentRef): ClientPageData =
        ClientPageData(this, rust { handle.pageData(item.ffi()) })

    /**
     * Writes [data] as a document's `.pagedata`, then holds what was written, as [putMetadata]
     * does with its file.
     */
    public suspend fun putPageData(item: DocumentRef, data: PageData): DocumentRef =
        edited(rust { handle.putPageData(item.ffi(), data.handle) }).typed()

    /**
     * The metadata file of [page] of a document, held with this client and [item] to edit and
     * [ClientFile.push]; a page without one reads as one with no layers.
     */
    public suspend fun pageMetadata(item: DocumentRef, page: PageId): ClientPageMetadata =
        rust { handle.pageMetadata(item.ffi(), page) }.let { ClientPageMetadata(this, it.file, it.page) }

    /** The metadata file of every page of a document that has one, in page order, held as [pageMetadata] holds one. */
    public suspend fun allPageMetadata(item: DocumentRef): List<ClientPageMetadata> =
        rust { handle.allPageMetadata(item.ffi()) }.map { ClientPageMetadata(this, it.file, it.page) }

    /** Writes [metadata] as the metadata file of [page], as [putMetadata] does with its file. */
    public suspend fun putPageMetadata(item: DocumentRef, page: PageId, metadata: PageMetadata): DocumentRef =
        putManyPageMetadata(item, mapOf(page to metadata))

    /**
     * Writes the metadata file of each page of [pages] in one root write, as [putPageMetadata] does.
     *
     * @throws PutPageException.FileTwice if one file object is under two pages
     */
    public suspend fun putManyPageMetadata(item: DocumentRef, pages: Map<PageId, PageMetadata>): DocumentRef {
        val files = pages.map { (page, file) -> FfiPageMetadataFile(page, file.handle) }
        requireDistinct(item, files.map { it.page to it.file }, FileName::PageMetadata)
        return rust { edited(handle.putManyPageMetadata(item.ffi(), files)).typed() }
    }

    /**
     * The highlights of [page] of a document, held with this client and [item] to edit and
     * [ClientFile.push]; a page without them reads as one with none.
     */
    public suspend fun highlights(item: DocumentRef, page: PageId): ClientHighlights =
        rust { handle.highlights(item.ffi(), page) }.let { ClientHighlights(this, it.file, it.page) }

    /** The highlights of every page of a document that has any, in page order, held as [highlights] holds one. */
    public suspend fun allHighlights(item: DocumentRef): List<ClientHighlights> =
        rust { handle.allHighlights(item.ffi()) }.map { ClientHighlights(this, it.file, it.page) }

    /** Writes [highlights] as the highlights of [page], as [putMetadata] does with its file. */
    public suspend fun putHighlights(item: DocumentRef, page: PageId, highlights: PageHighlights): DocumentRef =
        putManyHighlights(item, mapOf(page to highlights))

    /**
     * Writes the highlights of each page of [pages] in one root write, as [putHighlights] does.
     *
     * @throws PutPageException.FileTwice if one file object is under two pages
     */
    public suspend fun putManyHighlights(item: DocumentRef, pages: Map<PageId, PageHighlights>): DocumentRef {
        val files = pages.map { (page, file) -> FfiPageHighlightsFile(page, file.handle) }
        requireDistinct(item, files.map { it.page to it.file }, FileName::Highlights)
        return rust { edited(handle.putManyHighlights(item.ffi(), files)).typed() }
    }

    /** A document as a zip archive of its files, as the tablet's desktop app exports it. */
    public suspend fun documentArchive(item: DocumentRef): ByteArray = rust { handle.documentArchive(item.ffi()) }

    /** Makes a document from [archive], a zip of its files. */
    public suspend fun createDocumentFromArchive(
        archive: ByteArray,
        options: ArchiveOptions = ArchiveOptions(),
    ): DocumentRef = rust { handle.createDocumentFromArchive(archive, options.ffi()).typed() }

    /** Drops what the cache holds of files the account no longer names. */
    public suspend fun pruneCache(): Unit = rust { handle.pruneCache() }

    /**
     * The account's sync notifications: one for each device that finishes syncing, and
     * [Notification.Reconnected] when the socket opens again after it ended.
     *
     * Collecting opens a socket and reopens it with a growing wait when it drops, for as long
     * as the account may still answer; it fails when the session is refused, the account
     * refuses the socket for good, or the client signs out. Canceling the collection closes it.
     */
    public fun notifications(): Flow<Notification> = flow {
        val stream = rust { handle.notifications() }
        try {
            while (true) {
                val notification = when (val next = rust { stream.next() }) {
                    is FfiNotification.Synced -> Notification.Synced(syncEventOf(next.json))
                    FfiNotification.Reconnected -> Notification.Reconnected
                }
                emit(notification)
            }
        } finally {
            withContext(NonCancellable) { stream.hangUp() }
            stream.destroy()
        }
    }

    /**
     * Page [page] of [document], held by this client to edit and [ClientFile.push], or null if
     * the page was never drawn on; close it, or `use` it, since the client hands out one copy
     * of a page at a time.
     */
    public suspend fun page(document: DocumentRef, page: PageId): ClientPage? =
        rust { handle.page(document.ffi(), page) }?.let { ClientPage.of(this, it) }

    /** The account's copy of page [page] of [document], not held, or null if it was never drawn on. */
    public suspend fun accountPage(document: DocumentRef, page: PageId): Page? =
        rust { handle.accountPage(document.ffi(), page) }?.let(::Page)

    /** Every page of [document] that was drawn on, each held by this client as [page] holds one. */
    public suspend fun allPages(document: DocumentRef): List<ClientPage> =
        rust { handle.allPages(document.ffi()) }.map { ClientPage.of(this, it) }

    /** Writes [value] as page [page] of [document], returning the document's new reference. */
    public suspend fun putPage(document: DocumentRef, page: PageId, value: PageView): DocumentRef =
        rust { handle.putPage(document.ffi(), page, value.handle).typed() }

    /** Writes each of [pages] as the page of its id, in one write, returning the document's new reference. */
    public suspend fun putManyPages(document: DocumentRef, pages: Map<PageId, PageView>): DocumentRef = rust {
        handle.putManyPages(document.ffi(), pages.map { (id, value) -> FfiPagePut(id, value.handle) }).typed()
    }

    /**
     * A copy of [value], held by this client as page [page] of [document], to push a page
     * read or made elsewhere; a push writes it once the account has no copy of the page, or
     * merges it onto the account's.
     *
     * @throws AlreadyOpenException if the client holds the page already
     */
    public fun adopt(document: DocumentRef, page: PageId, value: PageView): ClientPage =
        held { handle.adopt(document.ffi(), page, value.handle) }

    /**
     * A blank page as a tablet of [model] makes it, held by this client as page [page] of
     * [document]: a page the document lists, or one a `.content` pushed with it in a [batch]
     * lists, such as the id [DocumentContent.addPage] returned.
     *
     * @throws AlreadyOpenException if the client holds the page already
     */
    public fun blankPage(document: DocumentRef, page: PageId, model: DeviceModel): ClientPage =
        held { handle.blankPage(document.ffi(), page, model.ffi()) }

    private inline fun held(block: () -> FfiClientPage): ClientPage = try {
        ClientPage.of(this, rust(block))
    } catch (open: OpenPageException) {
        throw when (open) {
            is OpenPageException.AlreadyOpen -> AlreadyOpenException(open.id, open.page, open.message!!)
            else -> IllegalStateException(open.message, open)
        }
    }

    /** Making a client from a session. */
    public companion object {
        /**
         * Makes a client of [session] without going online; it cannot renew the session, so a
         * refused call throws an exception whose `isUnauthorized` is true, and [setSession]
         * gives it a new one.
         */
        public fun fromSession(
            session: SessionToken,
            platform: Platform = OkHttpPlatform(),
            options: ClientOptions = ClientOptions(),
        ): Client = Client(FfiClient.fromSession(PlatformAdapter(platform), session, options.ffi()), platform)
    }
}

/**
 * require each file object of [files] to be under one page of [item], since one put cannot write a
 * file under two; the file [name] gives of the later page otherwise
 */
private fun requireDistinct(item: DocumentRef, files: List<Pair<PageId, Any>>, name: (PageId) -> FileName) {
    files.forEachIndexed { index, (page, file) ->
        val earlier = files.take(index).firstOrNull { (_, other) -> other === file }
        if (earlier != null) {
            throw PutPageException.FileTwice(
                item.id,
                name(page),
                "one file object is under pages ${earlier.first} and $page of document ${item.id}",
            )
        }
    }
}
