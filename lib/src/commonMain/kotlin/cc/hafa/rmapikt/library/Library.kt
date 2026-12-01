package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.DocumentOptions
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.RmapiException
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.ffi.FfiDocumentBody
import cc.hafa.rmapikt.ffi.FfiLibrary
import cc.hafa.rmapikt.ffi.FfiLibraryOptions
import cc.hafa.rmapikt.ffi.FfiLibraryVersion
import cc.hafa.rmapikt.ffi.FfiPlace
import cc.hafa.rmapikt.ffi.FfiSyncListener
import cc.hafa.rmapikt.ffi.FfiSyncOutcome
import cc.hafa.rmapikt.ffi.FfiSyncProgress
import cc.hafa.rmapikt.ffi.defaultLibraryOptions
import cc.hafa.rmapikt.ffi.eraseLibrary
import cc.hafa.rmapikt.ffi.takeFailedLoad
import cc.hafa.rmapikt.files.PageSize
import cc.hafa.rmapikt.files.PageTemplate
import cc.hafa.rmapikt.files.TemplateDrawing
import cc.hafa.rmapikt.files.readDrawing
import cc.hafa.rmapikt.files.Template as Definition
import cc.hafa.rmapikt.platform.HandoffBlobStore
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.PlatformAdapter
import cc.hafa.rmapikt.platform.ffi
import cc.hafa.rmapikt.rust
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/** The choices made when a library is loaded. */
public data class LibraryOptions(
    /** Whether a sync fetches each document's pages ahead of their first read. */
    public val fetchPages: Boolean = DEFAULTS.fetchPages,
) {
    private companion object {
        val DEFAULTS: FfiLibraryOptions = defaultLibraryOptions()
    }
}

/** A version of one library, which moves with every change it shows and which only that library understands. */
public class LibraryVersion internal constructor(internal val stamp: Int, internal val number: Long) {
    internal fun ffi(): FfiLibraryVersion = FfiLibraryVersion(stamp.toUInt(), number.toULong())

    override fun equals(other: Any?): Boolean =
        other is LibraryVersion && other.stamp == stamp && other.number == number

    override fun hashCode(): Int = stamp * 31 + number.hashCode()

    override fun toString(): String = "LibraryVersion(${stamp.toUInt()}:${number.toULong()})"
}

internal fun FfiLibraryVersion.public(): LibraryVersion = LibraryVersion(stamp.toInt(), number.toLong())

/**
 * A local copy of an account that works offline and syncs.
 *
 * [load] builds one on a [Client] from what it saved through the platform's state store. An edit
 * shows at once and waits in a queue until [sync] merges it with the account and sends it; the
 * library saves itself before and after each sync, and [save] saves sooner. [root], [trash],
 * [stray], [document], [folder], [template], [entry] and [entries] hand out the items, as handles that act
 * by id. [changes] says when the library changes.
 *
 * ```
 * val library = Library.load(client)
 * library.sync()
 * val notes = library.root().children().filterIsInstance<Document>().first { it.name == "notes" }
 * notes.pages().first().open(DeviceModel.RM110) { page ->
 *     page.edit().addLayer("ink")
 * }
 * library.sync()
 * ```
 *
 * The client keeps working while it is loaded: its calls reach the library's client. [signOut]
 * ends the library and the client, and the files read through it. Calls that are not `suspend`
 * run on the calling thread; keep large pages and listings off the main thread.
 */
@Suppress("TooManyFunctions")
public class Library private constructor(
    internal val ffi: FfiLibrary,
    /** The client the library syncs with. */
    public val client: Client,
) : AutoCloseable {
    /** The library's current version. */
    public val version: LibraryVersion get() = rust { ffi.version() }.public()

    /**
     * Frees the native memory of the library and its client now, not when collected, without
     * signing out; later calls on either throw [IllegalStateException]. What it last saved stays
     * for a later [load], so [save] first keeps the edits made since.
     */
    override fun close() {
        ffi.destroy()
        client.close()
    }

    internal fun items(bytes: ByteArray): Batch = Batch(ItemsBuffer(bytes), this)

    internal fun created(place: FfiPlace, name: String): Folder =
        items(rust { ffi.createFolder(place, name) }.bytes).items.single() as Folder

    internal suspend fun createdTemplate(place: FfiPlace, definition: Definition): LibraryTemplate =
        items(rust { ffi.createTemplate(place, definition.handle) }.bytes).items.single() as LibraryTemplate

    internal suspend fun createdDocument(
        place: FfiPlace,
        name: String,
        body: DocumentBody,
        options: DocumentOptions,
    ): Document {
        // the library keeps the body in its store until a sync sends it, so it is never lent
        val kept = when (body) {
            is DocumentBody.Stored -> FfiDocumentBody.Stored(body.body.handle)
            is DocumentBody.Given -> FfiDocumentBody.Given(body.body.ffi(), body.kind.ffi())
        }
        return items(rust { ffi.createDocument(place, name, kept, options.ffi()) }.bytes).items.single() as Document
    }

    /** The top level. */
    public fun root(): Root = Root(this)

    /** The trash. */
    public fun trash(): Trash = Trash(this)

    /** The items under neither the root nor the trash. */
    public fun stray(): Stray = Stray(this)

    /** The document, folder or template [id], or null if the library holds none. */
    public fun entry(id: ItemId): Entry? = rust { ffi.entry(id) }?.let { items(it.bytes).items.single() }

    /** The document [id], or null if the library holds no document of that id. */
    public fun document(id: ItemId): Document? = entry(id) as? Document

    /** The folder [id], or null if the library holds no folder of that id. */
    public fun folder(id: ItemId): Folder? = entry(id) as? Folder

    /** The template [id], or null if the library holds no template of that id. */
    public fun template(id: ItemId): LibraryTemplate? = entry(id) as? LibraryTemplate

    /** Every item as it is now, including edits not yet sent. */
    public fun entries(): Entries {
        val batch = items(rust { ffi.entries() }.bytes)
        return Entries(batch.version, batch.items)
    }

    /** The changes after [version], or null if the library no longer remembers it; read [entries] again then. */
    public fun changesSince(version: LibraryVersion): Changes? = rust { ffi.changesSince(version.ffi()) }?.let {
        val batch = items(it.bytes)
        Changes(batch.version, batch.items, batch.removed)
    }

    /** The document files whose local edits were not sent, kept to read and discard. */
    public fun conflicts(): List<Conflict> = rust { ffi.conflicts() }.map { Conflict(this, it.public()) }

    /**
     * Each new version of the library, as it changes, starting after [since], or after the
     * version when collection starts if null.
     *
     * Pass the version of an [Entries] or [Changes] read earlier to hear of a change made
     * since that read, which a collection started later would otherwise miss. While it waits
     * for a change the library is in use, and [signOut] throws [LibraryInUseException]; a
     * [signOut] while the collector handles a version goes ahead, and the flow then throws
     * [IllegalStateException] at its next wait.
     */
    public fun changes(since: LibraryVersion? = null): Flow<LibraryVersion> = flow {
        var seen = since ?: version
        while (true) {
            seen = rust { ffi.waitForChange(seen.ffi()) }.public()
            emit(seen)
        }
    }

    /**
     * Fetches the account, merges it with the library and sends the queued edits in one write,
     * throwing [SyncException].
     *
     * [onProgress] hears each step on the thread the sync runs on; if it throws, it hears no
     * more, and the sync runs to its end and then throws that. The outcome's report lists what
     * did not go as asked. Canceling keeps every queued edit.
     */
    public suspend fun sync(
        options: SyncOptions = SyncOptions(),
        onProgress: ((SyncProgress) -> Unit)? = null,
    ): SyncOutcome = hearing(onProgress) { listener -> ffi.sync(options.joinRunning, listener) }

    /**
     * Syncs until every edit made before the call is in the account, or [timeout] passes,
     * throwing [UntilSentException]; [onProgress] hears each step of each pass, as for [sync].
     */
    public suspend fun syncUntilSent(
        timeout: Duration,
        onProgress: ((SyncProgress) -> Unit)? = null,
    ): SyncOutcome = hearing(onProgress) { listener ->
        ffi.syncUntilSent(timeout.inWholeMilliseconds.coerceAtLeast(0).toULong(), listener)
    }

    /** runs [sync] with [onProgress] as its listener, throwing what [onProgress] threw once it ends */
    private suspend fun hearing(
        onProgress: ((SyncProgress) -> Unit)?,
        sync: suspend (FfiSyncListener?) -> FfiSyncOutcome,
    ): SyncOutcome {
        val listener = onProgress?.let(::Listener)
        val outcome = try {
            rust { sync(listener) }
        } catch (failure: RmapiException) {
            listener?.failure?.let(failure::addSuppressed)
            throw failure
        }
        listener?.failure?.let { throw it }
        return outcome.public()
    }

    // a listener that throws would panic the core, so what it throws waits for the sync to end
    @Suppress("TooGenericExceptionCaught")
    private class Listener(private val onProgress: (SyncProgress) -> Unit) : FfiSyncListener {
        @Volatile
        var failure: Throwable? = null

        override fun onProgress(progress: FfiSyncProgress) {
            if (failure == null) {
                try {
                    onProgress.invoke(progress.public())
                } catch (thrown: Throwable) {
                    failure = thrown
                }
            }
        }
    }

    /** Saves the edits made since the last save, throwing [PlatformException] if the state store fails. */
    public suspend fun save(): Unit = rust { ffi.save() }

    /** What the library's syncs are doing now. */
    public val status: SyncStatus get() = rust { ffi.status() }.public()

    /** The time a fetch last finished, in epoch milliseconds, if one has. */
    public val lastSyncedAt: Long? get() = rust { ffi.lastSyncedAt() }?.toLong()

    /** The number of local edits waiting to be sent. */
    public val unsent: Int get() = rust { ffi.unsent() }.toInt()

    /** The last roots replaced by writes that purged something, oldest first. */
    public fun rootHistory(): List<RootBackup> = rust { ffi.rootHistory() }.map { it.public() }

    /**
     * What [template] draws on a page of [size]: a paper of the tablet's as rmapi's version of it,
     * and a template item as its [LibraryTemplate.definition] with the edits not yet sent; throws
     * [DrawingException], with [DrawingException.NotHeld] for a template item the library does not
     * hold and [DrawingException.OnTablet] for a [PageTemplate.OnTablet].
     */
    public suspend fun templateDrawing(template: PageTemplate, size: PageSize): TemplateDrawing =
        readDrawing(rust { ffi.templateDrawing(template.ffi(), size.width, size.height, size.pageHeight) }.bytes)

    /** The tag names the library uses, sorted, throwing [PlatformException] if the store fails. */
    public suspend fun tags(): List<String> = rust { ffi.tags() }

    /**
     * Deletes blobs in the store that no listed item, queued edit or open page refers to, throwing
     * [FetchException].
     */
    public suspend fun pruneStore(): Unit = rust { ffi.pruneStore() }

    /**
     * Empties the store, the blob cache and the saved state (with `forAccount`, the account's
     * directory), and ends the library, its client and the files read through it, whose calls
     * then throw [IllegalStateException]; running [Client.notifications] end as unauthorized.
     * It runs to the end even if the caller is canceled.
     *
     * @throws LibraryInUseException while an open page, a [changes] collector or a call holds it
     * @throws PlatformException if the stores could not be emptied
     */
    public suspend fun signOut(): Unit = withContext(NonCancellable) { rust { ffi.signOut() } }

    /** Loading a library. */
    public companion object {
        /**
         * Rebuilds the library of [client] from what it saved through the platform's state store,
         * offline, or starts it empty under the client's device. State saved under another
         * device, as by an earlier sign-in, is cleared and the library starts empty, since its
         * unsent edits cannot be sent from this one; the blobs in the store stay.
         *
         * Throws [LoadException], after which the client works on its own as before, and whose
         * [LoadException.startFresh] starts an empty library of the client in place. A client already
         * loaded gives its library again. It runs to the end even if the caller is canceled, so
         * the client is never lost. Throws [IllegalStateException] for a client whose library
         * signed out or is loading, and [IllegalArgumentException] for a platform whose store is a
         * [HandoffBlobStore], which does not keep bodies.
         */
        public suspend fun load(client: Client, options: LibraryOptions = LibraryOptions()): Library {
            require(client.platform.store !is HandoffBlobStore) {
                "a library needs a store that keeps bodies, such as FileBlobStore, not HandoffBlobStore"
            }
            val handle = client.handle
            return client.library ?: loadedBy(client) { FfiLibrary.load(handle, FfiLibraryOptions(options.fetchPages)) }
        }

        /** the library [run] loads of [client], which it then holds; a [LoadException] keeps the failed load */
        internal suspend fun loadedBy(client: Client, run: suspend () -> FfiLibrary): Library =
            withContext(NonCancellable) {
                val ffi = try {
                    rust { run() }
                } catch (failure: LoadException) {
                    failure.held(takeFailedLoad(client.handle), client)
                    throw failure
                }
                Library(ffi, client).also { client.library = it }
            }

        /**
         * Empties [platform]'s store and saved state, as [signOut] does, with no library loaded, as
         * for one that would not load; a client of the platform stays signed in. Throws
         * [PlatformException] if the store or the state store could not be emptied.
         */
        public suspend fun erase(platform: Platform): Unit =
            withContext(NonCancellable) { rust { eraseLibrary(PlatformAdapter(platform)) } }
    }
}
