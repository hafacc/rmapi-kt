@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.AuthorException
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.ffi.FfiAuthorException
import cc.hafa.rmapikt.ffi.FfiConflictReason
import cc.hafa.rmapikt.ffi.FfiContentConflict
import cc.hafa.rmapikt.ffi.FfiDocumentFile
import cc.hafa.rmapikt.ffi.FfiEditableFile
import cc.hafa.rmapikt.ffi.FfiFileConflict
import cc.hafa.rmapikt.ffi.FfiLostChange
import cc.hafa.rmapikt.ffi.FfiLostReason
import cc.hafa.rmapikt.ffi.FfiParent
import cc.hafa.rmapikt.ffi.FfiResolveException
import cc.hafa.rmapikt.ffi.FfiRootBackup
import cc.hafa.rmapikt.ffi.FfiSyncFailureKind
import cc.hafa.rmapikt.ffi.FfiSyncOutcome
import cc.hafa.rmapikt.ffi.FfiSyncProgress
import cc.hafa.rmapikt.ffi.FfiSyncReport
import cc.hafa.rmapikt.ffi.FfiSyncStatus
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.page.MergeException
import cc.hafa.rmapikt.files.page.ResolveException
import cc.hafa.rmapikt.files.page.public
import cc.hafa.rmapikt.files.page.publicOrNull
import cc.hafa.rmapikt.publicOrNull
import cc.hafa.rmapikt.raw.Generation
import cc.hafa.rmapikt.rust

/** How a sync runs. */
public data class SyncOptions(
    /** Whether a call may share a sync another caller ran meanwhile. */
    public val joinRunning: Boolean = true,
)

/** The progress a sync reports as it runs. */
public sealed interface SyncProgress {
    /**
     * Reading the account: [loaded] of [total] items, [discovered] of them at a state this device
     * had not seen, and [last], the item just read or skipped, if the step follows a read.
     */
    public data class Fetching(
        public val loaded: Long,
        public val total: Long,
        public val discovered: Long,
        public val last: ItemId? = null,
    ) : SyncProgress

    /** Sending queued edits: [sent] of [total] files, [sentBytes] of [totalBytes] bytes. */
    public data class Sending(
        public val sent: Long,
        public val total: Long,
        public val sentBytes: Long = 0,
        public val totalBytes: Long = 0,
    ) : SyncProgress
}

internal fun FfiSyncProgress.public(): SyncProgress = when (this) {
    is FfiSyncProgress.Fetching -> SyncProgress.Fetching(
        loaded.toLong(),
        total.toLong(),
        discovered.toLong(),
        last,
    )
    is FfiSyncProgress.Sending -> SyncProgress.Sending(
        sent.toLong(),
        total.toLong(),
        sentBytes.toLong(),
        totalBytes.toLong(),
    )
}

/** What a caller can do about a [SyncFailure]. */
public enum class SyncFailureKind {
    /** The account could not be reached, so syncing again later may succeed. */
    OFFLINE,

    /** The account refused the session and the client could not renew it. */
    UNAUTHORIZED,

    /** Another failure that syncing again later may get past. */
    TRANSIENT,

    /** A failure that syncing again will meet again. */
    OTHER,
}

/** The last sync that failed: [at] in epoch milliseconds, its [message], and what [kind] it was. */
public data class SyncFailure(public val at: Long, public val message: String, public val kind: SyncFailureKind) {
    /** Whether syncing again later may succeed. */
    public val isTransient: Boolean get() = kind == SyncFailureKind.OFFLINE || kind == SyncFailureKind.TRANSIENT
}

/** What a library's syncs are doing. */
public data class SyncStatus(
    /** The number of syncs in flight, including ones waiting behind another. */
    public val active: Int,
    /** The progress of the running fetch, if any. */
    public val fetching: SyncProgress.Fetching?,
    /** The progress of the running write, if any. */
    public val sending: SyncProgress.Sending?,
    /** The last sync that failed, cleared when one succeeds. */
    public val lastFailure: SyncFailure?,
) {
    /** Whether any sync is in flight. */
    public val isRunning: Boolean get() = active > 0
}

internal fun FfiSyncStatus.public(): SyncStatus = SyncStatus(
    active.toInt(),
    fetching?.public() as SyncProgress.Fetching?,
    sending?.public() as SyncProgress.Sending?,
    lastFailure?.let { failure ->
        val kind = when (failure.kind) {
            FfiSyncFailureKind.OFFLINE -> SyncFailureKind.OFFLINE
            FfiSyncFailureKind.UNAUTHORIZED -> SyncFailureKind.UNAUTHORIZED
            FfiSyncFailureKind.TRANSIENT -> SyncFailureKind.TRANSIENT
            FfiSyncFailureKind.OTHER -> SyncFailureKind.OTHER
        }
        SyncFailure(failure.at.toLong(), failure.message, kind)
    },
)

/**
 * A root the account had just before a write purged something: its [hash], [generation], and
 * when it was [replacedAt].
 */
public data class RootBackup(public val hash: FileHash, public val generation: Generation, public val replacedAt: Long)

internal fun FfiRootBackup.public(): RootBackup = RootBackup(hash, generation, replacedAt.toLong())

/** A file of an item that the library edits. */
public sealed interface EditableFile {
    /** The `.content` file, which lists the pages. */
    public data object Content : EditableFile

    /** The `.rm` file of [page]. */
    public data class Page(public val page: PageId) : EditableFile

    /** A template's definition, its `.template`. */
    public data object Template : EditableFile

    /** The file's name within its item. */
    public val fileName: FileName
        get() = when (this) {
            is Content -> FileName.Role(FileRole.Content)
            is Page -> FileName.Page(page)
            is Template -> FileName.Role(FileRole.Template)
        }
}

internal fun FfiEditableFile.public(): EditableFile = when (this) {
    is FfiEditableFile.Content -> EditableFile.Content
    is FfiEditableFile.Page -> EditableFile.Page(page)
    is FfiEditableFile.Template -> EditableFile.Template
}

internal fun EditableFile.ffi(): FfiEditableFile = when (this) {
    is EditableFile.Content -> FfiEditableFile.Content
    is EditableFile.Page -> FfiEditableFile.Page(page)
    is EditableFile.Template -> FfiEditableFile.Template
}

/** Why a file's local edits were not sent. */
public sealed interface ConflictReason {
    /** The page could not be merged with the account's copy, as [error] says. */
    public data class Page(public val error: MergeException) : ConflictReason

    /** The merged page does not resolve, as [error] says. */
    public data class Unresolved(public val error: ResolveException) : ConflictReason

    /** The `.content` could not be merged with the account's copy, as [conflict] says. */
    public data class Content(public val conflict: ContentConflict) : ConflictReason

    /** The account no longer has the document. */
    public data object Purged : ConflictReason

    /** The document no longer lists the page. */
    public data object PageDeleted : ConflictReason

    /** The local copy the edits build on could not be read. */
    public data class Unreadable(public val error: CopyException) : ConflictReason

    /** Another device purged the document, and a file needed to put it back was not found. */
    public data object Unrecoverable : ConflictReason

    /** The account's copy the edits merge with is not a page or `.content` this library edits. */
    public data object AccountUnreadable : ConflictReason

    /** A reason this version does not know, as its [message] says. */
    public data class Other(public val message: String) : ConflictReason
}

/** Why a `.content` did not merge with the account's copy, the core's `ContentConflict`. */
public sealed interface ContentConflict {
    /** The `cPages` author tables cannot be combined, as [error] says. */
    public data class Authors(public val error: AuthorException) : ContentConflict

    /** The sides are different kinds of item. */
    public data object Kinds : ContentConflict

    /** The merge is not a `.content` this library reads. */
    public data object Unreadable : ContentConflict
}

private fun FfiContentConflict.reason(): ConflictReason = when (this) {
    is FfiContentConflict.Other -> ConflictReason.Other(description)
    is FfiContentConflict.Authors -> when (val error = error) {
        is FfiAuthorException.Other -> ConflictReason.Other(error.description)
        else -> ConflictReason.Content(ContentConflict.Authors(checkNotNull(error.publicOrNull())))
    }
    is FfiContentConflict.Kinds -> ConflictReason.Content(ContentConflict.Kinds)
    is FfiContentConflict.Unreadable -> ConflictReason.Content(ContentConflict.Unreadable)
}

internal fun FfiConflictReason.public(): ConflictReason = when (this) {
    is FfiConflictReason.Page -> when (val thrown = error.public()) {
        is MergeException -> ConflictReason.Page(thrown)
        else -> ConflictReason.Other(thrown.message.orEmpty())
    }
    is FfiConflictReason.Unresolved -> when (val error = error) {
        is FfiResolveException.Other -> ConflictReason.Other(error.description)
        else -> ConflictReason.Unresolved(checkNotNull(error.publicOrNull()))
    }
    is FfiConflictReason.Content -> conflict.reason()
    is FfiConflictReason.Purged -> ConflictReason.Purged
    is FfiConflictReason.PageDeleted -> ConflictReason.PageDeleted
    is FfiConflictReason.Unreadable -> ConflictReason.Unreadable(error.public())
    is FfiConflictReason.Unrecoverable -> ConflictReason.Unrecoverable
    is FfiConflictReason.AccountUnreadable -> ConflictReason.AccountUnreadable
    is FfiConflictReason.Other -> ConflictReason.Other(description)
}

/** A file of document [id] whose local edits, built on the copy [hash], were not sent, and why. */
public data class FileConflict(
    /** The item. */
    public val id: ItemId,
    /** The file. */
    public val file: EditableFile,
    /** Why its edits were not sent. */
    public val reason: ConflictReason,
    /** The hash of the copy the edits build on. */
    public val hash: FileHash,
)

internal fun FfiFileConflict.public(): FileConflict = FileConflict(id, file.public(), reason.public(), hash)

/** A document file whose local edits were not sent, kept until [discard]; [Library.conflicts] lists them. */
public class Conflict internal constructor(
    private val library: Library,
    /** The file and why its edits were not sent. */
    public val file: FileConflict,
) {
    /** The bytes of the file the local edits make, throwing [ConflictException]. */
    public suspend fun bytes(): ByteArray = rust { library.ffi.conflictBytes(file.id, file.file.ffi(), file.hash) }

    /** Discards the local copy and returns whether it was still kept. */
    public fun discard(): Boolean = rust { library.ffi.discardConflict(file.id, file.file.ffi(), file.hash) }
}

/** An edit of what an item is that a sync did not make as asked, or what won over it. */
public sealed interface LostChange {
    /** The item was created. */
    public data object Created : LostChange

    /** The item was renamed to [name]. */
    public data class Renamed(public val name: String) : LostChange

    /** The item was moved to [parent]. */
    public data class Moved(public val parent: Parent) : LostChange

    /** The item was starred or unstarred. */
    public data class Starred(public val starred: Boolean) : LostChange

    /** The page the reader was last on was set to the one at [page] in the page order. */
    public data class LastOpened(public val page: Int) : LostChange

    /** The item was purged. */
    public data object Purged : LostChange
}

private fun FfiLostChange.public(): LostChange = when (this) {
    is FfiLostChange.Created -> LostChange.Created
    is FfiLostChange.Renamed -> LostChange.Renamed(name)
    is FfiLostChange.Moved -> LostChange.Moved(
        when (val moved = parent) {
            is FfiParent.Root -> Parent.Root
            is FfiParent.Trash -> Parent.Trash
            is FfiParent.Folder -> Parent.Folder(moved.id)
        },
    )
    is FfiLostChange.Starred -> LostChange.Starred(starred)
    is FfiLostChange.LastOpened -> LostChange.LastOpened(page.toInt())
    is FfiLostChange.Purged -> LostChange.Purged
}

/** Why an edit was lost. */
public enum class LostReason {
    /** A later change made elsewhere won. */
    OVERRULED,

    /** Another device purged the item. */
    PURGED,

    /** Another device restored the item, which a purge here then left. */
    RESTORED,

    /** Another device moved the item out of a folder purged here, which keeps it. */
    MOVED_OUT,

    /** Another device purged a folder in between, which makes the item stray. */
    FOLDER_PURGED,

    /** The document's body was not found. */
    NO_BODY,

    /** Another device purged the document, and it could not be put back. */
    UNRECOVERABLE,
}

/** An edit a sync did not make as asked. */
public data class LostEdit(
    /** The item. */
    public val id: ItemId,
    /** The edit. */
    public val change: LostChange,
    /** Why it was lost. */
    public val reason: LostReason,
    /** The change that won over it, for [LostReason.OVERRULED]. */
    public val overruledBy: LostChange?,
)

/** A document file a sync merged with the account's copy. */
public data class DocumentFile(public val id: ItemId, public val file: EditableFile)

/** The fields of item [id]'s `.content` or `.template`, by name, that both sides changed, the later change kept. */
public data class OverwrittenFields(public val id: ItemId, public val fields: List<String>)

/** What a sync found besides the edits it sent. */
public data class SyncReport(
    /** The number of items at a state this device had not seen. */
    public val discovered: Long,
    /** The edits that did not go as asked. */
    public val lostEdits: List<LostEdit>,
    /** The items an edit named that the account no longer has. */
    public val notFound: List<ItemId>,
    /** The root a write that purged something replaced. */
    public val replacedRoot: RootBackup?,
    /** The items the account holds in a form the library cannot read. */
    public val skipped: List<ItemId>,
    /** The files whose local edits were merged with the account's copy. */
    public val merged: List<DocumentFile>,
    /** The files whose local edits were not sent. */
    public val conflicts: List<FileConflict>,
    /** The `.content` or `.template` fields both sides changed, of which the later change was kept. */
    public val overwritten: List<OverwrittenFields>,
    /** The documents another device purged that were put back for their unsent edits. */
    public val recovered: List<ItemId>,
)

private fun FfiDocumentFile.public(): DocumentFile = DocumentFile(id, file.public())

private fun FfiLostReason.public(): LostReason = when (this) {
    FfiLostReason.OVERRULED -> LostReason.OVERRULED
    FfiLostReason.PURGED -> LostReason.PURGED
    FfiLostReason.RESTORED -> LostReason.RESTORED
    FfiLostReason.MOVED_OUT -> LostReason.MOVED_OUT
    FfiLostReason.FOLDER_PURGED -> LostReason.FOLDER_PURGED
    FfiLostReason.NO_BODY -> LostReason.NO_BODY
    FfiLostReason.UNRECOVERABLE -> LostReason.UNRECOVERABLE
}

private fun FfiSyncReport.public(): SyncReport = SyncReport(
    discovered.toLong(),
    lostEdits.map { LostEdit(it.id, it.change.public(), it.reason.public(), it.overruledBy?.public()) },
    notFound,
    replacedRoot?.public(),
    skipped,
    merged.map { it.public() },
    conflicts.map { it.public() },
    overwritten.map { OverwrittenFields(it.id, it.fields) },
    recovered,
)

/** The outcome of a sync. */
public sealed interface SyncOutcome {
    /** What else the sync found. */
    public val report: SyncReport

    /** The number of edits sent. */
    public val sent: Long get() = 0

    /** The number of races lost on the way. */
    public val retries: Int get() = 0

    /** Nothing needed sending; what the account had new is merged in. */
    public data class UpToDate(override val report: SyncReport) : SyncOutcome

    /** The queued edits were sent, in [passes] passes. */
    public data class Synced(
        override val sent: Long,
        override val retries: Int,
        /** The number of passes run. */
        public val passes: Int,
        override val report: SyncReport,
    ) : SyncOutcome

    /** Another client kept writing first, and the edits are still queued. */
    public data class Contended(override val retries: Int, override val report: SyncReport) : SyncOutcome
}

internal fun FfiSyncOutcome.public(): SyncOutcome = when (this) {
    is FfiSyncOutcome.UpToDate -> SyncOutcome.UpToDate(report.public())
    is FfiSyncOutcome.Synced -> SyncOutcome.Synced(sent.toLong(), retries.toInt(), passes.toInt(), report.public())
    is FfiSyncOutcome.Contended -> SyncOutcome.Contended(retries.toInt(), report.public())
}
