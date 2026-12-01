package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.AccountId
import cc.hafa.rmapikt.FileHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.HashingSink
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.Sink
import okio.Source
import okio.buffer
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** what a part-written blob is named while it is written */
private const val PARTIAL = ".partial-"

/** how long a part-written blob goes unwritten before it is taken for one whose write died */
private const val ABANDONED_AFTER_MS = 60 * 60 * 1000L

/** A blob a store holds, to read as a stream: [open] may be called more than once. */
public class StoredBlob(
    /** The blob's length in bytes. */
    public val size: Long,
    /** Opens the blob to read. */
    public val open: () -> Source,
)

/** What [BlobStore.keep] stored: the [hash] it is held under, and its [size] in bytes. */
public data class StoredBody(
    /** The SHA-256 the body is held under. */
    public val hash: FileHash,
    /** The body's length in bytes. */
    public val size: Long,
)

/**
 * Where an [OkHttpPlatform] keeps blobs: a [Store] that also streams them, so a pdf or epub
 * passes between the account and the store without being held in memory.
 *
 * A mirror, not a cache: nothing is dropped for being old or large, only for no longer being
 * named by the account, which is [retain].
 */
public interface BlobStore : Store {
    /** The blob as a stream, to hash or send without holding it, if it is held. */
    public suspend fun read(hash: FileHash): StoredBlob?

    /**
     * Stores what [write] writes to the sink it is handed, hashing it on the way, under the
     * SHA-256 it turns out to have, and says what that is. Nothing is kept if [write] throws.
     */
    public suspend fun keep(write: suspend (Sink) -> Unit): StoredBody
}

/**
 * A [BlobStore] that forgets everything when the process does.
 *
 * For tests, and for a library that is synced afresh on every launch. An app that keeps its
 * library between launches keeps its blobs too, in a [FileBlobStore].
 */
public class MemoryBlobStore : BlobStore {
    private val blobs = ConcurrentHashMap<FileHash, ByteArray>()

    /** How many blobs are held. */
    public val size: Int get() = blobs.size

    override suspend fun has(hashes: List<FileHash>): List<Boolean> = hashes.map(blobs::containsKey)

    override suspend fun get(hash: FileHash): ByteArray? = blobs[hash]

    /** the blob, which is held no longer */
    internal fun take(hash: FileHash): ByteArray? = blobs.remove(hash)

    override suspend fun put(blobs: List<Blob>) {
        for (blob in blobs) this.blobs[blob.hash] = blob.bytes
    }

    override suspend fun retain(keep: Set<FileHash>) {
        blobs.keys.retainAll(keep)
    }

    override suspend fun read(hash: FileHash): StoredBlob? =
        blobs[hash]?.let { bytes -> StoredBlob(bytes.size.toLong()) { Buffer().write(bytes) } }

    override suspend fun keep(write: suspend (Sink) -> Unit): StoredBody {
        val held = Buffer()
        val hashing = HashingSink.sha256(held)
        write(hashing)
        val hash = FileHash(hashing.hash.hex())
        val bytes = held.readByteArray()
        blobs[hash] = bytes
        return StoredBody(hash, bytes.size.toLong())
    }
}

/**
 * A [BlobStore] that holds a blob in memory only until [get] reads it, once.
 *
 * For a client with no library: a pdf or epub read with [cc.hafa.rmapikt.Client.body] passes
 * through it and is not kept. One downloaded and never read stays until [retain] drops it.
 * Not for a library, which reads what it stores more than once.
 */
public class HandoffBlobStore private constructor(private val held: MemoryBlobStore) : BlobStore by held {
    /** An empty store. */
    public constructor() : this(MemoryBlobStore())

    /** How many blobs are waiting to be read. */
    public val size: Int get() = held.size

    override suspend fun get(hash: FileHash): ByteArray? = held.take(hash)
}

/**
 * A [BlobStore] over a directory, one file per blob named by its hash, through Okio.
 *
 * A blob is written beside its place and moved there once whole, so a file under a hash is
 * always the whole of what that hash names. A [retain] that keeps nothing, as signing out does,
 * removes the directory, and with [forAccount] the account's directory once it is empty.
 */
public class FileBlobStore private constructor(
    private val directory: Path,
    private val fileSystem: FileSystem,
    /** whether [directory]'s parent is the account's own, removed once it is empty */
    private val inAccount: Boolean,
) : BlobStore {
    /** A store over [directory] on [fileSystem]. */
    public constructor(directory: Path, fileSystem: FileSystem = FileSystem.SYSTEM) : this(directory, fileSystem, false)

    /** A store over [directory] on the system's file system. */
    public constructor(directory: File) : this(directory.toOkioPath())

    /** Making a store of one account's blobs. */
    public companion object {
        /**
         * A store of [account]'s blobs in `<directory>/<account>/blobs` on [fileSystem], where
         * `<account>` is its [AccountId.storageName], so another account's store in [directory]
         * holds none of them.
         */
        public fun forAccount(
            directory: Path,
            account: AccountId,
            fileSystem: FileSystem = FileSystem.SYSTEM,
        ): FileBlobStore = FileBlobStore(directory / account.storageName / "blobs", fileSystem, true)

        /** A store of [account]'s blobs in `<directory>/<account>/blobs` on the system's file system. */
        public fun forAccount(directory: File, account: AccountId): FileBlobStore =
            forAccount(directory.toOkioPath(), account)
    }

    /** Where the blob named [hash] is kept, whether or not it is held. */
    public fun path(hash: FileHash): Path = directory / hash.value

    private fun partial(): Path {
        fileSystem.createDirectories(directory)
        return directory / (PARTIAL + UUID.randomUUID())
    }

    override suspend fun has(hashes: List<FileHash>): List<Boolean> = withContext(Dispatchers.IO) {
        hashes.map { fileSystem.exists(path(it)) }
    }

    override suspend fun get(hash: FileHash): ByteArray? = withContext(Dispatchers.IO) {
        val path = path(hash)
        if (fileSystem.exists(path)) fileSystem.read(path) { readByteArray() } else null
    }

    override suspend fun put(blobs: List<Blob>): Unit = withContext(Dispatchers.IO) {
        for (blob in blobs) {
            val written = partial()
            try {
                fileSystem.write(written) { write(blob.bytes) }
                fileSystem.atomicMove(written, path(blob.hash))
            } finally {
                fileSystem.delete(written, mustExist = false)
            }
        }
    }

    override suspend fun retain(keep: Set<FileHash>): Unit = withContext(Dispatchers.IO) {
        val kept = keep.mapTo(HashSet()) { it.value }
        // a blob still being written has no hash to be kept by; keeping nothing drops those too
        val abandonedBefore = if (kept.isEmpty()) Long.MAX_VALUE else System.currentTimeMillis() - ABANDONED_AFTER_MS
        fileSystem.listOrNull(directory)
            ?.filter { it.name !in kept && !beingWritten(it, abandonedBefore) }
            ?.forEach { fileSystem.delete(it, mustExist = false) }
        if (kept.isEmpty()) fileSystem.deleteIfEmpty(directory, inAccount)
    }

    private fun beingWritten(path: Path, abandonedBefore: Long): Boolean =
        path.name.startsWith(PARTIAL) &&
            (fileSystem.metadataOrNull(path)?.lastModifiedAtMillis ?: Long.MAX_VALUE) >= abandonedBefore

    override suspend fun read(hash: FileHash): StoredBlob? = withContext(Dispatchers.IO) {
        val path = path(hash)
        fileSystem.metadataOrNull(path)?.size?.let { size -> StoredBlob(size) { fileSystem.source(path) } }
    }

    override suspend fun keep(write: suspend (Sink) -> Unit): StoredBody = withContext(Dispatchers.IO) {
        val written = partial()
        try {
            val hashing = HashingSink.sha256(fileSystem.sink(written))
            hashing.buffer().use { sink -> write(sink) }
            val hash = FileHash(hashing.hash.hex())
            val size = checkNotNull(fileSystem.metadata(written).size)
            fileSystem.atomicMove(written, path(hash))
            StoredBody(hash, size)
        } finally {
            fileSystem.delete(written, mustExist = false)
        }
    }
}

/** Deletes [directory] if it is there and empty, and then its parent too if [parent] says so. */
internal fun FileSystem.deleteIfEmpty(directory: Path, parent: Boolean) {
    if (listOrNull(directory)?.isEmpty() == true) delete(directory, mustExist = false)
    val above = directory.parent
    if (parent && above != null) deleteIfEmpty(above, parent = false)
}
