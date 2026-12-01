package cc.hafa.rmapikt.raw

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.DeviceToken
import cc.hafa.rmapikt.DocumentRef
import cc.hafa.rmapikt.DownloadProgress
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.FolderRef
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ItemRef
import cc.hafa.rmapikt.OtherDeviceException
import cc.hafa.rmapikt.SessionToken
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.hearingDownload
import cc.hafa.rmapikt.ffi.FfiBlobName
import cc.hafa.rmapikt.ffi.FfiClient
import cc.hafa.rmapikt.ffi.FfiIndexEntry
import cc.hafa.rmapikt.ffi.FfiItemFile
import cc.hafa.rmapikt.ffi.FfiItemIndex
import cc.hafa.rmapikt.ffi.FfiRawClient
import cc.hafa.rmapikt.ffi.FfiRootEntry
import cc.hafa.rmapikt.ffi.FfiRootIndex
import cc.hafa.rmapikt.ffi.FfiRootInfo
import cc.hafa.rmapikt.ffi.FfiRootUpdate
import cc.hafa.rmapikt.ffi.FfiStagedBlob
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.ffi
import cc.hafa.rmapikt.files.public
import cc.hafa.rmapikt.kind.AnyKind
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.BodyHashes
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.PlatformAdapter
import cc.hafa.rmapikt.platform.ffi
import cc.hafa.rmapikt.platform.public
import cc.hafa.rmapikt.public
import cc.hafa.rmapikt.rust
import cc.hafa.rmapikt.typed

/** The account's root: the [hash] of its root index, its [generation], and its [schemaVersion]. */
public data class RootInfo(
    /** The hash of the root index. */
    public val hash: FileHash,
    /** The count of root writes, which a write names. */
    public val generation: Generation,
    /** The version of the account's layout, 3 or 4. */
    public val schemaVersion: Int,
)

/** What a root write left: the new root's [hash] and [generation]. */
public data class RootUpdate(
    /** The hash of the root index written. */
    public val hash: FileHash,
    /** The generation it was written at. */
    public val generation: Generation,
)

/** Whether a root write tells the account's other devices at once. */
public enum class Broadcast {
    /** They are told at once. */
    NOTIFY,

    /** They are not told. */
    SILENT,
}

/** One file of item [id]: its [name], [hash] and [size]. */
public data class ItemFile(
    /** The item it belongs to. */
    public val id: ItemId,
    /** Its name. */
    public val name: FileName,
    /** The SHA-256 of its bytes. */
    public val hash: FileHash,
    /** Its length in bytes. */
    public val size: ULong,
) {
    internal fun ffi(): FfiItemFile = FfiItemFile(id, name.ffi(), hash, size)
}

internal fun FfiItemFile.public(): ItemFile = ItemFile(id, name.public(), hash, size)

/** A line of an index this version does not read as an item or a file, kept as written. */
public data class IndexEntry(
    /** Whether it names an index rather than a file. */
    public val isIndex: Boolean,
    /** The hash it names. */
    public val hash: FileHash,
    /** Its name. */
    public val name: String,
    /** How many files it says are under it. */
    public val subfiles: UInt,
    /** Its length in bytes. */
    public val size: ULong,
)

internal fun FfiIndexEntry.public(): IndexEntry = IndexEntry(isIndex, hash, name, subfiles, size)

/** One item of the root index: its [id], the [hash] of its index, and what is under it. */
public data class RootEntry(
    /** The item's id. */
    public val id: ItemId,
    /** The hash of its index. */
    public val hash: FileHash,
    /** How many files it has. */
    public val subfiles: UInt,
    /** The sum of its files' lengths. */
    public val size: ULong,
) {
    internal fun ffi(): FfiRootEntry = FfiRootEntry(id, hash, subfiles, size)
}

internal fun FfiRootEntry.public(): RootEntry = RootEntry(id, hash, subfiles, size)

/** The root index: one entry for each item of the account. */
public class RootIndex internal constructor(internal val handle: FfiRootIndex) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The items, in the index's order. */
    public val items: List<RootEntry> get() = handle.items().map { it.public() }

    /** The lines that name no item, kept as written. */
    public val other: List<IndexEntry> get() = handle.other().map { it.public() }

    /** Adds or replaces the entry of [entry]'s item, giving the one it replaced. */
    public fun insert(entry: RootEntry): RootEntry? = handle.insert(entry.ffi())?.public()

    /** Removes item [id], giving its entry. */
    public fun remove(id: ItemId): RootEntry? = handle.remove(id)?.public()

    /** The entry of item [id], or null if the index does not list it. */
    public fun get(id: ItemId): RootEntry? = handle.get(id)?.public()

    /** Whether the index lists [item] at that state. */
    public fun lists(item: ItemRef<*>): Boolean = get(item.id)?.hash == item.hash

    /** Keeps only the items [keep] is true for. */
    public fun retain(keep: (RootEntry) -> Boolean) {
        handle.retainIds(items.filter(keep).map { it.id })
    }

    /** Every item at the state the index lists it. */
    public fun refs(): List<ItemRef<AnyKind>> = items.map { ItemRef.of(it.id, it.hash) }

    /** Reading and making a root index. */
    public companion object {
        /** An index of [items]. */
        public fun create(items: List<RootEntry>): RootIndex = RootIndex(FfiRootIndex.create(items.map { it.ffi() }))

        /** Reads a root index, throwing [IllegalArgumentException] for bytes that are not one. */
        public fun parse(bytes: ByteArray): RootIndex = rust { RootIndex(FfiRootIndex.parse(bytes)) }
    }
}

/** An item's index: one entry for each of its files. */
public class ItemIndex internal constructor(internal val handle: FfiItemIndex) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The files, in the index's order. */
    public val files: List<ItemFile> get() = handle.files().map { it.public() }

    /** The lines that name no file, kept as written. */
    public val other: List<IndexEntry> get() = handle.other().map { it.public() }

    /** Adds or replaces the file of [file]'s name, giving the one it replaced. */
    public fun insert(file: ItemFile): ItemFile? = handle.insert(file.ffi())?.public()

    /** The file named [name], or null if the index lists none. */
    public fun get(name: FileName): ItemFile? = files.firstOrNull { it.name == name }

    /** The file with [role], or null if the index lists none. */
    public fun role(role: FileRole): ItemFile? = get(FileName.Role(role))

    /** Reading and making an item index. */
    public companion object {
        /** An index of [files]. */
        public fun create(files: List<ItemFile>): ItemIndex = ItemIndex(FfiItemIndex.create(files.map { it.ffi() }))

        /** Reads item [item]'s index, throwing [IllegalArgumentException] for bytes that are not one. */
        public fun parse(item: ItemId, bytes: ByteArray): ItemIndex =
            rust { ItemIndex(FfiItemIndex.parse(item, bytes)) }
    }
}

/** The name a blob is read and written under. */
public sealed interface BlobName {
    /** The root index. */
    public data object RootIndex : BlobName

    /** The index of [item]. */
    public data class ItemIndex(public val item: ItemId) : BlobName

    /** File [name] of [item]. */
    public data class File(public val item: ItemId, public val name: FileName) : BlobName
}

internal fun FfiBlobName.public(): BlobName = when (this) {
    is FfiBlobName.RootIndex -> BlobName.RootIndex
    is FfiBlobName.ItemIndex -> BlobName.ItemIndex(item)
    is FfiBlobName.File -> BlobName.File(item, name.public())
}

/** A blob made ready to upload, by its [name], [hash] and [size]. */
public class StagedBlob internal constructor(internal val handle: FfiStagedBlob) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The name it is written under. */
    public val name: BlobName get() = handle.name().public()

    /** The SHA-256 of its bytes. */
    public val hash: FileHash get() = handle.hash()

    /** Its length in bytes. */
    public val size: ULong get() = handle.size()

    /** The item file it is, or null for a root index. */
    public val itemFile: ItemFile? get() = handle.itemFile()?.public()
}

/** An item index made ready to upload, with the root [entry] that names it. */
public class StagedIndex internal constructor(
    /** The root index's entry for the item. */
    public val entry: RootEntry,
    /** The index's blob. */
    public val blob: StagedBlob,
)

/**
 * The account's blobs and root, one request at a time: what [cc.hafa.rmapikt.Client] is built on.
 *
 * Get one from [cc.hafa.rmapikt.Client.raw], which shares the client's session and cache, or
 * make one on its own from a [DeviceToken] without going online, or with [fromSession].
 */
@Suppress("TooManyFunctions")
public class RawClient internal constructor(internal val handle: FfiRawClient) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /**
     * Makes a client of [token] without going online; the first request that needs a session
     * fetches one, and throws that fetch's error if it fails.
     */
    public constructor(
        token: DeviceToken,
        platform: Platform = OkHttpPlatform(),
        options: ClientOptions = ClientOptions(),
    ) : this(FfiClient(PlatformAdapter(platform), token, options.ffi()).raw())

    /** Uses [session] from now on, throwing [OtherDeviceException] for a session of another device. */
    public fun setSession(session: SessionToken): Unit = rust { handle.setSession(session) }

    /** Reads the root. */
    public suspend fun root(): RootInfo = rust { handle.root().public() }

    /** Reads the root index whose hash is [hash]. */
    public suspend fun rootIndex(hash: FileHash): RootIndex = rust { RootIndex(handle.rootIndex(hash)) }

    /** Reads [item]'s index. */
    public suspend fun itemIndex(item: ItemRef<*>): ItemIndex = rust { ItemIndex(handle.itemIndex(item.ffi())) }

    /** Writes the root to [hash] if it is still at [generation], throwing on a lost race. */
    public suspend fun putRoot(hash: FileHash, generation: Generation, broadcast: Broadcast): RootUpdate =
        rust { handle.putRoot(hash, generation, broadcast == Broadcast.NOTIFY).public() }

    /** The bytes of [item]'s index. */
    public suspend fun indexBlob(item: ItemRef<*>): ByteArray = rust { handle.indexBlob(item.ffi()) }

    /** The bytes of [file]. */
    public suspend fun blob(file: ItemFile): ByteArray = rust { handle.blob(file.ffi()) }

    /**
     * Stores [file] in the platform's store without reading it here, giving its length, with
     * [onProgress] hearing it as it arrives. Cancelling the call stops the download where it is,
     * storing nothing.
     */
    public suspend fun download(file: ItemFile, onProgress: ((DownloadProgress) -> Unit)? = null): ULong =
        hearingDownload(onProgress) { rust { handle.download(file.ffi(), it) } }

    /** The hashes of [body]. */
    public suspend fun hashBody(body: Body): BodyHashes = rust { handle.hashBody(body.ffi()).public() }

    /** Uploads [body] as file [name] of [item], whose hashes are [hashes]. */
    public suspend fun sendBody(item: ItemId, name: FileName, body: Body, hashes: BodyHashes): Unit =
        rust { handle.sendBody(item, name.ffi(), body.ffi(), hashes.ffi()) }

    /** Those of [files] the account does not hold. */
    public suspend fun missing(files: List<ItemFile>): List<ItemFile> =
        rust { handle.missing(files.map { it.ffi() }).map { it.public() } }

    /** Makes [bytes] ready to upload as file [name] of [item]. */
    public fun stageFile(item: ItemId, name: FileName, bytes: ByteArray): StagedBlob =
        rust { StagedBlob(handle.stageFile(item, name.ffi(), bytes)) }

    /** Makes [text] ready to upload as file [name] of [item]. */
    public fun stageText(item: ItemId, name: FileName, text: String): StagedBlob =
        rust { StagedBlob(handle.stageText(item, name.ffi(), text)) }

    /** Makes [index] ready to upload as the root index. */
    public fun stageRootIndex(index: RootIndex): StagedBlob = rust { StagedBlob(handle.stageRootIndex(index.handle)) }

    /** Makes [index] ready to upload as [item]'s index, in the layout of [schemaVersion]. */
    public fun stageItemIndex(item: ItemId, index: ItemIndex, schemaVersion: Int): StagedIndex = rust {
        require(schemaVersion >= 0) { "a schema version is not negative: $schemaVersion" }
        val staged = handle.stageItemIndex(item, index.handle, schemaVersion.toUInt())
        StagedIndex(staged.entry.public(), StagedBlob(staged.blob))
    }

    /** Uploads [staged], unless the account holds it. */
    public suspend fun upload(staged: StagedBlob): Unit = rust { handle.uploadOne(staged.handle) }

    /** Uploads every blob of [staged]. */
    public suspend fun upload(staged: List<StagedBlob>): Unit = rust { handle.upload(staged.map { it.handle }) }

    /** Uploads [body] as a new document named [name] through the account's upload endpoint. */
    public suspend fun ingest(name: String, kind: BodyKind, body: Body): DocumentRef =
        rust { handle.ingest(name, kind.ffi(), body.ffi()).typed() }

    /** Makes a folder named [name] through the account's upload endpoint. */
    public suspend fun ingestFolder(name: String): FolderRef = rust { handle.ingestFolder(name).typed() }

    /** The cache, as text to save and [loadCache] later. */
    public fun dumpCache(): String = rust { handle.dumpCache() }

    /** Loads a cache [dump] saved earlier, giving whether it could be read. */
    public fun loadCache(dump: String): Boolean = rust { handle.loadCache(dump) }

    /** Empties the cache. */
    public fun clearCache(): Unit = rust { handle.clearCache() }

    /** Making a client from a session token. */
    public companion object {
        /** Makes a client from [session], which it cannot renew, without going online. */
        public fun fromSession(
            session: SessionToken,
            platform: Platform = OkHttpPlatform(),
            options: ClientOptions = ClientOptions(),
        ): RawClient = RawClient(FfiClient.fromSession(PlatformAdapter(platform), session, options.ffi()).raw())
    }
}

internal fun FfiRootInfo.public(): RootInfo = RootInfo(hash, generation, schemaVersion.toInt())

internal fun FfiRootUpdate.public(): RootUpdate = RootUpdate(hash, generation)
