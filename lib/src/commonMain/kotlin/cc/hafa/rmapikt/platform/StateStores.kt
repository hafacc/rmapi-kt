package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.AccountId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.buffer
import java.io.File
import java.io.IOException

/** what a record's length is written as, ahead of it */
private const val LENGTH_BYTES = 4

/**
 * A [StateStore] that forgets everything when the process does.
 *
 * For tests, and for a library that is synced afresh on every launch.
 */
public class MemoryStateStore : StateStore {
    private val lock = Mutex()
    private var snapshot: ByteArray? = null
    private val records = ArrayList<ByteArray>()

    override suspend fun append(records: List<ByteArray>): Unit = lock.withLock { this.records.addAll(records) }

    override suspend fun replace(snapshot: ByteArray): Unit = lock.withLock {
        this.snapshot = snapshot
        records.clear()
    }

    override suspend fun load(): SavedState = lock.withLock { SavedState(snapshot, records.toList()) }

    override suspend fun clear(): Unit = lock.withLock {
        snapshot = null
        records.clear()
    }
}

/**
 * A [StateStore] over a directory, through Okio: the snapshot in one file, and the records
 * after it in another, each after its length.
 *
 * The snapshot is written beside its place and moved there once whole. A record cut short by
 * a crash is dropped when the records are next read, with any after it. [clear], as signing
 * out does, removes the directory, and with [forAccount] the account's directory once it is
 * empty.
 */
public class FileStateStore private constructor(
    private val directory: Path,
    private val fileSystem: FileSystem,
    /** whether [directory]'s parent is the account's own, removed once it is empty */
    private val inAccount: Boolean,
) : StateStore {
    /** A store over [directory] on [fileSystem]. */
    public constructor(directory: Path, fileSystem: FileSystem = FileSystem.SYSTEM) : this(directory, fileSystem, false)

    /** A store over [directory] on the system's file system. */
    public constructor(directory: File) : this(directory.toOkioPath())

    /** Making a store of one account's saved state. */
    public companion object {
        /**
         * A store of [account]'s saved state in `<directory>/<account>/state` on [fileSystem],
         * where `<account>` is its [AccountId.storageName], so another account's store in
         * [directory] holds none of it.
         */
        public fun forAccount(
            directory: Path,
            account: AccountId,
            fileSystem: FileSystem = FileSystem.SYSTEM,
        ): FileStateStore = FileStateStore(directory / account.storageName / "state", fileSystem, true)

        /** A store of [account]'s saved state in `<directory>/<account>/state` on the system's file system. */
        public fun forAccount(directory: File, account: AccountId): FileStateStore =
            forAccount(directory.toOkioPath(), account)
    }

    private val lock = Mutex()
    private val snapshotPath = directory / "snapshot"
    private val recordsPath = directory / "records"
    private val partialPath = directory / "snapshot.partial"

    override suspend fun append(records: List<ByteArray>): Unit = locked {
        fileSystem.createDirectories(directory)
        fileSystem.openReadWrite(recordsPath).use { handle ->
            val start = handle.size()
            try {
                handle.appendingSink().buffer().use { sink ->
                    for (record in records) {
                        sink.writeInt(record.size)
                        sink.write(record)
                    }
                }
            } catch (failure: IOException) {
                // a part-written record would hide every record appended after it
                handle.resize(start)
                throw failure
            }
        }
    }

    override suspend fun replace(snapshot: ByteArray): Unit = locked {
        fileSystem.createDirectories(directory)
        val written = partialPath
        fileSystem.write(written) { write(snapshot) }
        fileSystem.atomicMove(written, snapshotPath)
        // a crash before this leaves records the snapshot covers, which the library skips on load
        fileSystem.delete(recordsPath, mustExist = false)
    }

    override suspend fun load(): SavedState = locked {
        val snapshot = if (fileSystem.exists(snapshotPath)) fileSystem.read(snapshotPath) { readByteArray() } else null
        SavedState(snapshot, readRecords())
    }

    override suspend fun clear(): Unit = locked {
        fileSystem.delete(recordsPath, mustExist = false)
        fileSystem.delete(snapshotPath, mustExist = false)
        fileSystem.delete(partialPath, mustExist = false)
        fileSystem.deleteIfEmpty(directory, inAccount)
    }

    private fun readRecords(): List<ByteArray> {
        if (!fileSystem.exists(recordsPath)) return emptyList()
        val buffer = Buffer().apply { fileSystem.read(recordsPath) { readAll(this@apply) } }
        val records = ArrayList<ByteArray>()
        while (buffer.size >= LENGTH_BYTES) {
            val length = buffer.peek().readInt()
            if (length < 0 || buffer.size < LENGTH_BYTES + length.toLong()) break
            buffer.skip(LENGTH_BYTES.toLong())
            records.add(buffer.readByteArray(length.toLong()))
        }
        // a record cut short would hide every record appended after it
        if (buffer.size > 0) {
            fileSystem.write(recordsPath) {
                for (record in records) {
                    writeInt(record.size)
                    write(record)
                }
            }
        }
        return records
    }

    private suspend fun <T> locked(work: () -> T): T = lock.withLock { withContext(Dispatchers.IO) { work() } }
}
