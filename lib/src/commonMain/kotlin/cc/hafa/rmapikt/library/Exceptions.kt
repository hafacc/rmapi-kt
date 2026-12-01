@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.AccountException
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.ContentEditException
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.LayoutException
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.RmapiException
import cc.hafa.rmapikt.ffi.FfiAccountError
import cc.hafa.rmapikt.ffi.FfiConflictException
import cc.hafa.rmapikt.ffi.FfiContentException
import cc.hafa.rmapikt.ffi.FfiCopyError
import cc.hafa.rmapikt.ffi.FfiFetchException
import cc.hafa.rmapikt.ffi.FfiFileException
import cc.hafa.rmapikt.ffi.FfiLibraryBodyException
import cc.hafa.rmapikt.ffi.FfiLibraryCreateException
import cc.hafa.rmapikt.ffi.FfiDefinitionException
import cc.hafa.rmapikt.ffi.FfiDrawingException
import cc.hafa.rmapikt.ffi.FfiLayoutException
import cc.hafa.rmapikt.ffi.FfiLibraryExportException
import cc.hafa.rmapikt.ffi.FfiLibraryOpenPageException
import cc.hafa.rmapikt.ffi.FfiLibraryPageException
import cc.hafa.rmapikt.ffi.FfiLibraryMoveException
import cc.hafa.rmapikt.ffi.FfiLibraryRestoreException
import cc.hafa.rmapikt.ffi.FfiLibraryOptions
import cc.hafa.rmapikt.ffi.FfiLoadException
import cc.hafa.rmapikt.ffi.FfiLoadFailed
import cc.hafa.rmapikt.ffi.FfiNotHeldException
import cc.hafa.rmapikt.ffi.FfiPlatformException
import cc.hafa.rmapikt.ffi.FfiPurgeException
import cc.hafa.rmapikt.ffi.FfiSignOutException
import cc.hafa.rmapikt.ffi.FfiStoreBodyException
import cc.hafa.rmapikt.ffi.FfiSyncException
import cc.hafa.rmapikt.ffi.FfiSyncFailed
import cc.hafa.rmapikt.ffi.FfiUntilSentException
import cc.hafa.rmapikt.platform.StoreFailures
import cc.hafa.rmapikt.public
import java.util.concurrent.atomic.AtomicReference

/** A [Library.signOut] while an open page, a stream or a call still holds the library, which stays. */
public class LibraryInUseException internal constructor(message: String) : RmapiException(message)

/** The platform's store or state store failed, with the platform's [reason]. */
public class PlatformException internal constructor(
    public val reason: String,
    message: String,
    failure: Throwable? = null,
) : RmapiException(message, failure) {
    override val heldStoreError: Throwable? get() = cause
}

/** The library holds no item [id], as for a handle of an item purged since: the core's `NotHeld`. */
public class NotHeldException internal constructor(public val id: ItemId, message: String) : RmapiException(message)

/** Why a page's local copy could not be read, the core's `CopyError`. */
public sealed class CopyException(message: String, private val fields: List<Any?> = emptyList()) :
    RmapiException(message) {
    /** The page's file is not a version 6 page, the one kind that is edited. */
    public class NotEditable internal constructor(message: String) : CopyException(message)

    /** The store no longer holds the copy [hash]. */
    public class Unavailable internal constructor(public val hash: FileHash, message: String) :
        CopyException(message, listOf(hash))

    /** The copy [hash], or an edit saved against it, could not be read. */
    public class Damaged internal constructor(public val hash: FileHash, message: String) :
        CopyException(message, listOf(hash))

    /** A failure of a kind this version does not name. */
    public class Other internal constructor(message: String) : CopyException(message)

    /** Whether [other] is the same failure: of the same kind, with the same message and details. */
    override fun equals(other: Any?): Boolean =
        other is CopyException && other::class == this::class && other.message == message && other.fields == fields

    override fun hashCode(): Int = 31 * (31 * this::class.hashCode() + message.hashCode()) + fields.hashCode()
}

/** Why a library move failed. */
public sealed class MoveException(message: String) : RmapiException(message) {
    /** The library holds no item [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : MoveException(message)

    /** Folder [parent] is item [id] or inside it. */
    public class ParentInsideItem internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) :
        MoveException(message)

    /** Folder [parent] is of another library. */
    public class ParentInOtherLibrary internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : MoveException(message)
}

/** Why a [Trash.purgeItems] failed; nothing was purged. */
public sealed class PurgeException(message: String) : RmapiException(message) {
    /** The library holds no item [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : PurgeException(message)

    /** Neither item [id] nor a folder it is in is in the trash. */
    public class NotInTrash internal constructor(public val id: ItemId, message: String) : PurgeException(message)
}

/** Why a library restore failed. */
public sealed class RestoreException(message: String) : RmapiException(message) {
    /** The library holds no item [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : RestoreException(message)

    /** Neither item [id] nor a folder it is in is in the trash. */
    public class NotInTrash internal constructor(public val id: ItemId, message: String) : RestoreException(message)

    /** Folder [parent] is item [id] or inside it. */
    public class ParentInsideItem internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) :
        RestoreException(message)

    /** Folder [parent] is in the trash. */
    public class ParentInTrash internal constructor(public val id: ItemId, public val parent: ItemId, message: String) :
        RestoreException(message)

    /** Folder [parent] is of another library. */
    public class ParentInOtherLibrary internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : RestoreException(message)
}

/** Why creating a document in the library failed. */
public sealed class CreateException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The platform could not read the body, for [reason]. */
    public class Body internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : CreateException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : CreateException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The store does not hold the body [hash] named. */
    public class Unavailable internal constructor(public val hash: FileHash, message: String) : CreateException(message)

    /** The library no longer holds the folder [id] to create in. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : CreateException(message)
}

/** Why reading a document's body failed. */
public sealed class BodyException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        BodyException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : BodyException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no document [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : BodyException(message)

    /** Document [id] has no body of [kind], where null is its own type's. */
    public class NoBody internal constructor(public val id: ItemId, public val kind: BodyKind?, message: String) :
        BodyException(message)

    /** The store dropped the body [hash] before it was read. */
    public class Unavailable internal constructor(public val hash: FileHash, message: String) : BodyException(message)
}

/** Why storing a document's body failed. */
public sealed class StoreBodyException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        StoreBodyException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : StoreBodyException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no document [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : StoreBodyException(message)

    /** Document [id] has no body of [kind], where null is its own type's. */
    public class NoBody internal constructor(public val id: ItemId, public val kind: BodyKind?, message: String) :
        StoreBodyException(message)
}

/** Why a library call on a document's or folder's `.content` failed; these calls work offline. */
public sealed class ContentException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : ContentException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no item [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : ContentException(message)

    /** The `.content` the account holds for item [id] is missing or not of its [kind]. */
    public class WrongContent internal constructor(public val id: ItemId, public val kind: ItemKind, message: String) :
        ContentException(message)

    /** Document [id] no longer lists [page]. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        ContentException(message)

    /** [page] is of another document. */
    public class OtherDocument internal constructor(public val page: PageId, message: String) :
        ContentException(message)

    /** The local copy the edit builds on could not be read. */
    public class Copy internal constructor(public val error: CopyException) : ContentException(error.message!!, error)

    /** The page list could not be edited, as [error] says, or null for a failure a newer core added. */
    public class Edit internal constructor(public val error: ContentEditException?, message: String) :
        ContentException(message, error)
}

/** Why a library page's [DocumentPage.read] or [DocumentPage.highlights] failed. */
public sealed class PageException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        PageException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : PageException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no document [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : PageException(message)

    /** The `.content` the account holds for item [id] is missing or not a document's. */
    public class WrongContent internal constructor(public val id: ItemId, public val kind: ItemKind, message: String) :
        PageException(message)

    /** Document [id] no longer lists [page]. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        PageException(message)

    /** The page, or the edits to it or to the `.content`, could not be read. */
    public class Copy internal constructor(public val error: CopyException) : PageException(error.message!!, error)
}

/** Why a library page's [DocumentPage.open] failed. */
public sealed class OpenPageException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        OpenPageException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : OpenPageException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no document [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : OpenPageException(message)

    /** The `.content` the account holds for item [id] is missing or not a document's. */
    public class WrongContent internal constructor(public val id: ItemId, public val kind: ItemKind, message: String) :
        OpenPageException(message)

    /** Document [id] no longer lists [page]. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        OpenPageException(message)

    /** Document [id] lists no page ids, which [Document.setPages] or [Document.setPageCount] gives it. */
    public class NoPageIds internal constructor(public val id: ItemId, message: String) : OpenPageException(message)

    /** The page is not a version 6 page, or it or the edits to it could not be read. */
    public class Copy internal constructor(public val error: CopyException) : OpenPageException(error.message!!, error)

    /** [page] of document [id] is already open, here or through the library's client. */
    public class AlreadyOpen internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        OpenPageException(message)
}

/** Why a template's [LibraryTemplate.definition] or [LibraryTemplate.putDefinition] failed. */
public sealed class DefinitionException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        DefinitionException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : DefinitionException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no template [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : DefinitionException(message)

    /** The account lists no `.template`, the definition, for template [id]. */
    public class NoDefinition internal constructor(public val id: ItemId, message: String) :
        DefinitionException(message)

    /** The definition, or the edits to it, could not be read. */
    public class Copy internal constructor(public val error: CopyException) :
        DefinitionException(error.message!!, error)
}

/** Why a [Library.templateDrawing] failed. */
public sealed class DrawingException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        DrawingException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : DrawingException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no template item [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : DrawingException(message)

    /** The account lists no `.template`, the definition, for template [id]. */
    public class NoDefinition internal constructor(public val id: ItemId, message: String) : DrawingException(message)

    /** The template is a [cc.hafa.rmapikt.files.PageTemplate.OnTablet], which rmapi has no version of. */
    public class OnTablet internal constructor(message: String) : DrawingException(message)

    /** The definition, or the edits to it, could not be read. */
    public class Copy internal constructor(public val error: CopyException) : DrawingException(error.message!!, error)

    /** The definition could not be laid out. */
    public class Layout internal constructor(public val error: LayoutException) :
        DrawingException(error.message!!, error)
}

/** Why a library document's [Document.archive] failed. */
public sealed class ExportException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        ExportException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : ExportException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no document [id]. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : ExportException(message)

    /** A page, or the edits to it or to the `.content`, could not be read. */
    public class Copy internal constructor(public val error: CopyException) : ExportException(error.message!!, error)

    /** The archive could not be written. */
    public class Unwritable internal constructor(message: String) : ExportException(message)
}

/** Why reading a conflict's local copy failed. */
public sealed class ConflictException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : ConflictException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The local copy was discarded or could not be read. */
    public class Copy internal constructor(public val error: CopyException) : ConflictException(error.message!!, error)
}

/** Why a sync failed. */
public sealed class SyncException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        SyncException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : SyncException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library could not be saved through the platform's state store, for [reason]. */
    public class Save internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : SyncException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }
}

/** Why fetching for the library failed. */
public sealed class FetchException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        FetchException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : FetchException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }
}

/** Why reading an item's file failed. */
public sealed class FileException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A call of the library's client failed. */
    public class Account internal constructor(public val error: AccountException) :
        FileException(error.message!!, error)

    /** The platform's store failed, for [reason]. */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : FileException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The library holds no item [id], or it no longer lists the file. */
    public class NotHeld internal constructor(public val id: ItemId, message: String) : FileException(message)
}

/** Why [Library.syncUntilSent] failed, after which the edits stay queued. */
public sealed class UntilSentException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A sync failed in a way an immediate retry would not get past, such as being offline. */
    public class Sync internal constructor(public val error: SyncException) : UntilSentException(error.message!!, error)

    /** The retries ran past the timeout, with the [last] failure if there was one. */
    public class TimedOut internal constructor(public val last: AccountException?, message: String) :
        UntilSentException(message, last) {
        override val isTransient: Boolean get() = true
    }

    /** Edits made before the call are of items [ids], which the account holds in a form the library cannot read. */
    public class Withheld internal constructor(public val ids: List<ItemId>, message: String) :
        UntilSentException(message)
}

/**
 * Why [Library.load] failed, which leaves the client on its own and usable, and which can start
 * an empty library of the client in place with [startFresh].
 *
 * It holds native memory until [startFresh] or [close]; closing is optional.
 */
public sealed class LoadException(message: String, cause: Throwable? = null) :
    RmapiException(message, cause),
    AutoCloseable {
    private val failed = AtomicReference<FfiLoadFailed?>(null)
    private var client: Client? = null

    internal fun held(failed: FfiLoadFailed?, client: Client) {
        this.client = client
        this.failed.set(failed)
    }

    /**
     * Clears the platform's state store and starts an empty library of the client the load was
     * given, which drops the edits the state held; the blobs in the store stay. It runs to the
     * end even if the caller is canceled.
     *
     * It works once: a second call, one after [close], and one of an [InUse] failure throw
     * [IllegalStateException]. Throws [LoadException.State] if the state store could not be
     * cleared, whose own [startFresh] tries again, and [LoadException.InUse] while the client is
     * loading or loaded.
     */
    public suspend fun startFresh(options: LibraryOptions = LibraryOptions()): Library {
        val handle = checkNotNull(failed.getAndSet(null)) { "this failed load has started fresh or was closed" }
        val owner = checkNotNull(client)
        return try {
            Library.loadedBy(owner) { handle.startFresh(FfiLibraryOptions(options.fetchPages)) }
        } finally {
            handle.destroy()
        }
    }

    /** Frees the native memory now; a later [startFresh] throws [IllegalStateException]. */
    override fun close() {
        failed.getAndSet(null)?.destroy()
    }

    /** The platform's state store could not be read, for [reason]. */
    public class State internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : LoadException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** The state was written in version [found], where this build writes [expected]. */
    public class Version internal constructor(public val found: Int, public val expected: Int, message: String) :
        LoadException(message)

    /** The saved bytes are not a snapshot or a log entry. */
    public class Malformed internal constructor(message: String) : LoadException(message)

    /** The log holds entry [found] where entry [expected] should be next. */
    public class Gap internal constructor(public val expected: Long, public val found: Long, message: String) :
        LoadException(message)

    /** Another load of the client is running. */
    public class InUse internal constructor(message: String) : LoadException(message)
}

internal fun FfiCopyError.public(): CopyException = when (this) {
    is FfiCopyError.NotEditable -> CopyException.NotEditable(description)
    is FfiCopyError.Unavailable -> CopyException.Unavailable(hash, description)
    is FfiCopyError.Damaged -> CopyException.Damaged(hash, description)
    is FfiCopyError.Other -> CopyException.Other(description)
}

private fun FfiLayoutException.layout(): LayoutException? = when (this) {
    is FfiLayoutException.Undefined -> LayoutException.Undefined(description)
    is FfiLayoutException.Malformed -> LayoutException.Malformed(description)
    is FfiLayoutException.TooLarge -> LayoutException.TooLarge(description)
    is FfiLayoutException.PageSize -> null
}

internal fun FfiSyncFailed.public(): SyncException = when (this) {
    is FfiSyncFailed.Account -> SyncException.Account(error.public())
    is FfiSyncFailed.Store -> SyncException.Store(reason, description, StoreFailures.find(failure))
    is FfiSyncFailed.Save -> SyncException.Save(reason, description, StoreFailures.find(failure))
}

private fun FfiAccountError.account(): AccountException = public()

/** the public exception of one of this package's families, or null for another */
@Suppress("CyclomaticComplexMethod", "LongMethod")
internal val libraryPublic: (Throwable) -> Throwable? = { error ->
    when (error) {
        is FfiNotHeldException.NotHeld -> NotHeldException(error.id, error.description)
        is FfiNotHeldException.SignedOut -> IllegalStateException(error.description)
        is FfiLibraryMoveException.NotHeld -> MoveException.NotHeld(error.id, error.description)
        is FfiLibraryMoveException.ParentInsideItem ->
            MoveException.ParentInsideItem(error.id, error.parent, error.description)
        is FfiLibraryMoveException.ParentInOtherLibrary ->
            MoveException.ParentInOtherLibrary(error.id, error.parent, error.description)
        is FfiLibraryMoveException.SignedOut -> IllegalStateException(error.description)
        is FfiLibraryRestoreException.NotHeld -> RestoreException.NotHeld(error.id, error.description)
        is FfiLibraryRestoreException.NotInTrash -> RestoreException.NotInTrash(error.id, error.description)
        is FfiLibraryRestoreException.ParentInsideItem ->
            RestoreException.ParentInsideItem(error.id, error.parent, error.description)
        is FfiLibraryRestoreException.ParentInTrash ->
            RestoreException.ParentInTrash(error.id, error.parent, error.description)
        is FfiLibraryRestoreException.ParentInOtherLibrary ->
            RestoreException.ParentInOtherLibrary(error.id, error.parent, error.description)
        is FfiLibraryRestoreException.SignedOut -> IllegalStateException(error.description)
        is FfiPurgeException.NotHeld -> PurgeException.NotHeld(error.id, error.description)
        is FfiPurgeException.NotInTrash -> PurgeException.NotInTrash(error.id, error.description)
        is FfiPurgeException.SignedOut -> IllegalStateException(error.description)
        is FfiLibraryCreateException.Body ->
            CreateException.Body(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiLibraryCreateException.Store ->
            CreateException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiLibraryCreateException.Unavailable -> CreateException.Unavailable(error.hash, error.description)
        is FfiLibraryCreateException.NotHeld -> CreateException.NotHeld(error.id, error.description)
        is FfiLibraryCreateException.SignedOut -> IllegalStateException(error.description)
        is FfiLibraryBodyException.Account -> BodyException.Account(error.error.account())
        is FfiLibraryBodyException.Store ->
            BodyException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiLibraryBodyException.NotHeld -> BodyException.NotHeld(error.id, error.description)
        is FfiLibraryBodyException.NoBody -> BodyException.NoBody(error.id, error.kind?.public(), error.description)
        is FfiLibraryBodyException.Unavailable -> BodyException.Unavailable(error.hash, error.description)
        is FfiLibraryBodyException.SignedOut -> IllegalStateException(error.description)
        is FfiStoreBodyException.Account -> StoreBodyException.Account(error.error.account())
        is FfiStoreBodyException.Store ->
            StoreBodyException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiStoreBodyException.NotHeld -> StoreBodyException.NotHeld(error.id, error.description)
        is FfiStoreBodyException.NoBody ->
            StoreBodyException.NoBody(error.id, error.kind?.public(), error.description)
        is FfiStoreBodyException.SignedOut -> IllegalStateException(error.description)
        is FfiContentException -> error.content()
        is FfiLibraryPageException -> error.page()
        is FfiLibraryOpenPageException -> error.open()
        is FfiDefinitionException -> error.definition()
        is FfiDrawingException -> error.drawing()
        is FfiLibraryExportException -> error.export()
        is FfiConflictException.Store ->
            ConflictException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiConflictException.Copy -> ConflictException.Copy(error.error.public())
        is FfiConflictException.SignedOut -> IllegalStateException(error.description)
        is FfiSyncException.Account -> SyncException.Account(error.error.account())
        is FfiSyncException.Store ->
            SyncException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiSyncException.Save ->
            SyncException.Save(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiSyncException.SignedOut -> IllegalStateException(error.description)
        is FfiFetchException.Account -> FetchException.Account(error.error.account())
        is FfiFetchException.Store ->
            FetchException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiFetchException.SignedOut -> IllegalStateException(error.description)
        is FfiFileException.Account -> FileException.Account(error.error.account())
        is FfiFileException.Store ->
            FileException.Store(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiFileException.NotHeld -> FileException.NotHeld(error.id, error.description)
        is FfiFileException.SignedOut -> IllegalStateException(error.description)
        is FfiUntilSentException.Sync -> UntilSentException.Sync(error.error.public())
        is FfiUntilSentException.TimedOut -> UntilSentException.TimedOut(error.last?.account(), error.description)
        is FfiUntilSentException.Withheld -> UntilSentException.Withheld(error.ids, error.description)
        is FfiUntilSentException.SignedOut -> IllegalStateException(error.description)
        is FfiLoadException.State ->
            LoadException.State(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiLoadException.Version ->
            LoadException.Version(error.found.toInt(), error.expected.toInt(), error.description)
        is FfiLoadException.Malformed -> LoadException.Malformed(error.description)
        is FfiLoadException.Gap -> LoadException.Gap(error.expected.toLong(), error.found.toLong(), error.description)
        is FfiLoadException.InUse -> LoadException.InUse(error.description)
        is FfiLoadException.SignedOut -> IllegalStateException(error.description)
        is FfiPlatformException.Platform ->
            PlatformException(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiPlatformException.SignedOut -> IllegalStateException(error.description)
        is FfiSignOutException.Platform ->
            PlatformException(error.reason, error.description, StoreFailures.find(error.failure))
        is FfiSignOutException.InUse -> LibraryInUseException(error.description)
        is FfiSignOutException.SignedOut -> IllegalStateException(error.description)
        else -> null
    }
}

private fun FfiContentException.content(): Throwable = when (this) {
    is FfiContentException.Store -> ContentException.Store(reason, description, StoreFailures.find(failure))
    is FfiContentException.NotHeld -> ContentException.NotHeld(id, description)
    is FfiContentException.WrongContent -> ContentException.WrongContent(id, kind.public(), description)
    is FfiContentException.PageNotFound -> ContentException.PageNotFound(id, page, description)
    is FfiContentException.OtherDocument -> ContentException.OtherDocument(page, description)
    is FfiContentException.Copy -> ContentException.Copy(error.public())
    is FfiContentException.Edit -> ContentException.Edit(error?.public(), description)
    is FfiContentException.SignedOut -> IllegalStateException(description)
}

private fun FfiLibraryPageException.page(): Throwable = when (this) {
    is FfiLibraryPageException.Account -> PageException.Account(error.account())
    is FfiLibraryPageException.Store -> PageException.Store(reason, description, StoreFailures.find(failure))
    is FfiLibraryPageException.NotHeld -> PageException.NotHeld(id, description)
    is FfiLibraryPageException.WrongContent -> PageException.WrongContent(id, kind.public(), description)
    is FfiLibraryPageException.PageNotFound -> PageException.PageNotFound(id, page, description)
    is FfiLibraryPageException.Copy -> PageException.Copy(error.public())
    is FfiLibraryPageException.SignedOut -> IllegalStateException(description)
}

private fun FfiLibraryOpenPageException.open(): Throwable = when (this) {
    is FfiLibraryOpenPageException.Account -> OpenPageException.Account(error.account())
    is FfiLibraryOpenPageException.Store -> OpenPageException.Store(reason, description, StoreFailures.find(failure))
    is FfiLibraryOpenPageException.NotHeld -> OpenPageException.NotHeld(id, description)
    is FfiLibraryOpenPageException.WrongContent -> OpenPageException.WrongContent(id, kind.public(), description)
    is FfiLibraryOpenPageException.PageNotFound -> OpenPageException.PageNotFound(id, page, description)
    is FfiLibraryOpenPageException.NoPageIds -> OpenPageException.NoPageIds(id, description)
    is FfiLibraryOpenPageException.Copy -> OpenPageException.Copy(error.public())
    is FfiLibraryOpenPageException.AlreadyOpen -> OpenPageException.AlreadyOpen(id, page, description)
    is FfiLibraryOpenPageException.SignedOut -> IllegalStateException(description)
}

private fun FfiDefinitionException.definition(): Throwable = when (this) {
    is FfiDefinitionException.Account -> DefinitionException.Account(error.account())
    is FfiDefinitionException.Store -> DefinitionException.Store(reason, description, StoreFailures.find(failure))
    is FfiDefinitionException.NotHeld -> DefinitionException.NotHeld(id, description)
    is FfiDefinitionException.NoDefinition -> DefinitionException.NoDefinition(id, description)
    is FfiDefinitionException.Copy -> DefinitionException.Copy(error.public())
    is FfiDefinitionException.SignedOut -> IllegalStateException(description)
}

private fun FfiDrawingException.drawing(): Throwable = when (this) {
    is FfiDrawingException.Account -> DrawingException.Account(error.account())
    is FfiDrawingException.Store -> DrawingException.Store(reason, description, StoreFailures.find(failure))
    is FfiDrawingException.NotHeld -> DrawingException.NotHeld(id, description)
    is FfiDrawingException.NoDefinition -> DrawingException.NoDefinition(id, description)
    is FfiDrawingException.OnTablet -> DrawingException.OnTablet(description)
    is FfiDrawingException.Copy -> DrawingException.Copy(error.public())
    is FfiDrawingException.Layout ->
        error.layout()?.let(DrawingException::Layout) ?: IllegalArgumentException(description)
    is FfiDrawingException.SignedOut -> IllegalStateException(description)
}

private fun FfiLibraryExportException.export(): Throwable = when (this) {
    is FfiLibraryExportException.Account -> ExportException.Account(error.account())
    is FfiLibraryExportException.Store -> ExportException.Store(reason, description, StoreFailures.find(failure))
    is FfiLibraryExportException.NotHeld -> ExportException.NotHeld(id, description)
    is FfiLibraryExportException.Copy -> ExportException.Copy(error.public())
    is FfiLibraryExportException.Unwritable -> ExportException.Unwritable(description)
    is FfiLibraryExportException.SignedOut -> IllegalStateException(description)
}
