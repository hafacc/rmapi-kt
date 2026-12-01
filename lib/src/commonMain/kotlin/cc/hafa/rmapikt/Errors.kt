@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiAccountError
import cc.hafa.rmapikt.ffi.FfiAllPagesException
import cc.hafa.rmapikt.ffi.FfiArchiveException
import cc.hafa.rmapikt.ffi.FfiAuthorException
import cc.hafa.rmapikt.ffi.FfiBodyException
import cc.hafa.rmapikt.ffi.FfiBodyKind
import cc.hafa.rmapikt.ffi.FfiContentEditException
import cc.hafa.rmapikt.ffi.FfiContentMergeException
import cc.hafa.rmapikt.ffi.FfiCreateDocumentException
import cc.hafa.rmapikt.ffi.FfiCreateException
import cc.hafa.rmapikt.ffi.FfiException
import cc.hafa.rmapikt.ffi.FfiExportException
import cc.hafa.rmapikt.ffi.FfiImportException
import cc.hafa.rmapikt.ffi.FfiItemException
import cc.hafa.rmapikt.ffi.FfiKindException
import cc.hafa.rmapikt.ffi.FfiLayoutException
import cc.hafa.rmapikt.ffi.FfiMoveException
import cc.hafa.rmapikt.ffi.FfiMoveManyException
import cc.hafa.rmapikt.ffi.FfiOpenPageException
import cc.hafa.rmapikt.ffi.FfiOtherDeviceException
import cc.hafa.rmapikt.ffi.FfiPageCountException
import cc.hafa.rmapikt.ffi.FfiPageException
import cc.hafa.rmapikt.ffi.FfiParseException
import cc.hafa.rmapikt.ffi.FfiPullException
import cc.hafa.rmapikt.ffi.FfiPurgeItemsException
import cc.hafa.rmapikt.ffi.FfiPushException
import cc.hafa.rmapikt.ffi.FfiPutPageException
import cc.hafa.rmapikt.ffi.FfiRestoreException
import cc.hafa.rmapikt.files.AuthorUuid
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.authorUuidOf
import cc.hafa.rmapikt.files.public as fileNamePublic
import cc.hafa.rmapikt.files.page.public
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.platform.StoreFailures
import cc.hafa.rmapikt.raw.Generation

private const val REQUEST_TIMEOUT = 408
private const val TOO_MANY_REQUESTS = 429
private const val UNAUTHORIZED = 401
private const val FORBIDDEN = 403
private val SERVER_ERRORS = 500..599

/**
 * Every exception the core throws.
 *
 * A family of the core's errors is a sealed subclass with the same variants, such as
 * [ItemException]. A family's `Account` variant holds the [AccountException] of the request
 * that failed as its cause, and these checks read through to it.
 */
public abstract class RmapiException internal constructor(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    internal open val heldStoreError: Throwable? get() = null

    /**
     * What the platform's [cc.hafa.rmapikt.platform.Store] or
     * [cc.hafa.rmapikt.platform.StateStore] threw, unchanged, when a failure of one is behind
     * this; it is also the cause of the variant that names the store's failure.
     */
    public fun storeError(): Throwable? = heldStoreError ?: (cause as? RmapiException)?.storeError()

    /** The http status of a refusal, if a request was refused. */
    public open val status: Int? get() = (cause as? RmapiException)?.status

    /** Whether a request got no answer. */
    public open val isOffline: Boolean get() = (cause as? RmapiException)?.isOffline ?: false

    /** Whether another client wrote the root first. */
    public open val isGenerationConflict: Boolean get() = (cause as? RmapiException)?.isGenerationConflict ?: false

    /** Whether the account refused the session with a 401 or 403. */
    public val isUnauthorized: Boolean get() = status == UNAUTHORIZED || status == FORBIDDEN

    /**
     * Whether the same call may succeed later: after no answer, a 408, 429 or 5xx, a lost race,
     * or a blob that did not match its hash.
     */
    public open val isTransient: Boolean get() = (cause as? RmapiException)?.isTransient ?: false
}

/** this reference, of the kind of [item], which names the same item */
private fun <K : Kind> ItemRef<Kind>.sameKindAs(item: ItemRef<K>): ItemRef<K> {
    require(id == item.id) { "$item names another item than $this" }
    @Suppress("UNCHECKED_CAST")
    return this as ItemRef<K>
}

/** A request to the account that failed, the core's `Error`. */
public sealed class AccountException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The request got no answer; [reason] is the platform's. */
    public class Transport internal constructor(public val reason: String, message: String) :
        AccountException(message) {
        override val isOffline: Boolean get() = true
        override val isTransient: Boolean get() = true
    }

    /**
     * The platform's blob store or state store failed, such as on a full disk; [reason] is the
     * platform's, from the [cc.hafa.rmapikt.platform.StoreException] it threw.
     */
    public class Store internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : AccountException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** Another client wrote the root first; [sent] is the stale generation this one sent. */
    public class GenerationConflict internal constructor(public val sent: Generation, message: String) :
        AccountException(message) {
        override val isGenerationConflict: Boolean get() = true
        override val isTransient: Boolean get() = true
    }

    /** The server answered outside 2xx with [body]. */
    public class Status internal constructor(status: Int, public val body: ByteArray, message: String) :
        AccountException(message) {
        override val status: Int = status
        override val isTransient: Boolean
            get() = status == REQUEST_TIMEOUT || status == TOO_MANY_REQUESTS || status in SERVER_ERRORS
    }

    /**
     * Something the account sent did not match what the core expects. [kind] is the core's
     * name for why, such as `NotAUuid` or `HashMismatch`, and [text] the text that failed, if
     * it came from the server.
     */
    public class Validation internal constructor(public val kind: String, public val text: String?, message: String) :
        AccountException(message) {
        override val isTransient: Boolean get() = kind == "HashMismatch"
    }

    /** The platform gave [answered] answers to [asked] requests. */
    public class Unanswered internal constructor(public val asked: Long, public val answered: Long, message: String) :
        AccountException(message)

    override val status: Int? get() = null
    override val isOffline: Boolean get() = false
    override val isGenerationConflict: Boolean get() = false
    override val isTransient: Boolean get() = false
}

/** Why an edit of one item failed. */
public sealed class ItemException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        ItemException(error.message!!, error)

    /** The item changed since the reference was read, and is now at [current], of the same kind. */
    public class HashChanged internal constructor(public val current: ItemRef<Kind>, message: String) :
        ItemException(message) {
        /** [current] with the kind of [item], the reference the call was given. */
        public fun <K : Kind> currentOf(item: ItemRef<K>): ItemRef<K> = current.sameKindAs(item)
    }

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : ItemException(message)
}

/** Why a [ClientFile.push] failed; the file and its reference are left as they were. */
public sealed class PushException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        PushException(error.message!!, error)

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : PushException(message)

    /**
     * The account's copy of the file changed since the read, and the item is now at [current],
     * of the same kind.
     */
    public class HashChanged internal constructor(public val current: ItemRef<Kind>, message: String) :
        PushException(message) {
        /** [current] with the kind of [item], the reference of the file pushed. */
        public fun <K : Kind> currentOf(item: ItemRef<K>): ItemRef<K> = current.sameKindAs(item)
    }

    /** Document [id] does not list [page], whose file was to be written. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        PushException(message)

    /**
     * The edits could not be merged onto the account's newer copy, as [error] says: a
     * [ContentMergeException] for a `.content`, or a page's
     * [cc.hafa.rmapikt.files.page.MergeException].
     */
    public class Merge internal constructor(public val error: RmapiException) : PushException(error.message!!, error)

    /** Template [id] is given one new name by its `.metadata` and another by its definition in one push. */
    public class TwoNames internal constructor(public val id: ItemId, message: String) : PushException(message)
}

/** Why a [ClientFile.pull] failed; the file and its reference are left as they were. */
public sealed class PullException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        PullException(error.message!!, error)

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : PullException(message)

    /**
     * The edits could not be merged onto the account's newer copy, as [error] says: a
     * [ContentMergeException] for a `.content`, or a page's
     * [cc.hafa.rmapikt.files.page.MergeException].
     */
    public class Merge internal constructor(public val error: RmapiException) : PullException(error.message!!, error)
}

/** Why [Batch.add] or [Batch.extend] refused a file; the batch is left as it was. */
public sealed class AddException(message: String) : RmapiException(message) {
    /** The file was read through another client. */
    public class OtherClient internal constructor(message: String) : AddException(message)

    /** The batch already holds a copy of the file [file] of item [id]. */
    public class FileTwice internal constructor(public val id: ItemId, public val file: FileName, message: String) :
        AddException(message)
}

/** Why [Client.checkDocument], [Client.checkFolder] or [Client.checkTemplate] failed. */
public sealed class KindException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        KindException(error.message!!, error)

    /** Item [id] is [actual], not [expected]. */
    public class WrongKind internal constructor(
        public val id: ItemId,
        public val expected: ItemKind,
        public val actual: ItemKind,
        message: String,
    ) : KindException(message)
}

/** Why a move failed. */
public sealed class MoveException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        MoveException(error.message!!, error)

    /** The item changed since the reference was read, and is now at [current], of the same kind. */
    public class HashChanged internal constructor(public val current: ItemRef<Kind>, message: String) :
        MoveException(message) {
        /** [current] with the kind of [item], the reference the call was given. */
        public fun <K : Kind> currentOf(item: ItemRef<K>): ItemRef<K> = current.sameKindAs(item)
    }

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : MoveException(message)

    /** Folder [parent] is item [id] or inside it. */
    public class ParentInsideItem internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : MoveException(message)

    /** Folder [parent], where item [id] was to go, does not exist. */
    public class ParentNotFound internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : MoveException(message)
}

/** Why a move of many items failed. */
public sealed class MoveManyException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        MoveManyException(error.message!!, error)

    /** Folder [parent] is item [id] or inside it. */
    public class ParentInsideItem internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : MoveManyException(message)

    /** Folder [parent], where item [id] was to go, does not exist. */
    public class ParentNotFound internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : MoveManyException(message)
}

/** Why a [Client.purgeTrashItems] failed; nothing was deleted. */
public sealed class PurgeItemsException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        PurgeItemsException(error.message!!, error)

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : PurgeItemsException(message)

    /** Neither item [id] nor a folder it is in is in the trash. */
    public class NotInTrash internal constructor(public val id: ItemId, message: String) : PurgeItemsException(message)
}

/** Why a restore failed. */
public sealed class RestoreException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        RestoreException(error.message!!, error)

    /** The item changed since the reference was read, and is now at [current], of the same kind. */
    public class HashChanged internal constructor(public val current: ItemRef<Kind>, message: String) :
        RestoreException(message) {
        /** [current] with the kind of [item], the reference the call was given. */
        public fun <K : Kind> currentOf(item: ItemRef<K>): ItemRef<K> = current.sameKindAs(item)
    }

    /** The account lists no item [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : RestoreException(message)

    /** Item [id] is not in the trash. */
    public class NotInTrash internal constructor(public val id: ItemId, message: String) : RestoreException(message)

    /** Folder [parent], where item [id] was to go, is in the trash. */
    public class ParentInTrash internal constructor(public val id: ItemId, public val parent: ItemId, message: String) :
        RestoreException(message)

    /** Folder [parent] is item [id] or inside it. */
    public class ParentInsideItem internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : RestoreException(message)

    /** Folder [parent], where item [id] was to go, does not exist. */
    public class ParentNotFound internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : RestoreException(message)
}

/** Why a folder's or template's create failed. */
public sealed class CreateException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        CreateException(error.message!!, error)

    /** Folder [parent], where the item was to go, does not exist. */
    public class ParentNotFound internal constructor(public val parent: ItemId, message: String) :
        CreateException(message)
}

/** Why [Client.createDocument] failed. */
public sealed class CreateDocumentException(message: String, cause: Throwable? = null) :
    RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        CreateDocumentException(error.message!!, error)

    /** The body could not be read; [reason] is the platform's. */
    public class Body internal constructor(
        public val reason: String,
        message: String,
        failure: Throwable? = null,
    ) : CreateDocumentException(message, failure) {
        override val heldStoreError: Throwable? get() = cause
    }

    /** Folder [parent], where the document was to go, does not exist. */
    public class ParentNotFound internal constructor(public val parent: ItemId, message: String) :
        CreateDocumentException(message)

    /** The store does not hold the stored body [hash] named. */
    public class Unavailable internal constructor(public val hash: FileHash, message: String) :
        CreateDocumentException(message)
}

/** Why a read of one page's files failed. */
public sealed class PageException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        PageException(error.message!!, error)

    /** Document [id] has no page [page]. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        PageException(message)
}

/** Why a page to edit could not be read. */
public sealed class OpenPageException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        OpenPageException(error.message!!, error)

    /** The client already holds a copy of page [page] of document [id]. */
    public class AlreadyOpen internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        OpenPageException(message)

    /** Document [id] has no page [page]. */
    public class PageNotFound internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        OpenPageException(message)
}

/** Why the pages of a document to edit could not be read. */
public sealed class AllPagesException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        AllPagesException(error.message!!, error)

    /** The client already holds a copy of page [page] of document [id]. */
    public class AlreadyOpen internal constructor(public val id: ItemId, public val page: PageId, message: String) :
        AllPagesException(message)
}

/** The client already holds a copy of page [page] of document [id], the core's `AlreadyOpen`. */
public class AlreadyOpenException internal constructor(
    public val id: ItemId,
    public val page: PageId,
    message: String,
) : RmapiException(message)

/** Why a write of pages' files failed. */
public sealed class PutPageException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        PutPageException(error.message!!, error)

    /** The document changed since the reference was read, and is now at [current]. */
    public class HashChanged internal constructor(public val current: DocumentRef, message: String) :
        PutPageException(message)

    /** The account lists no document [id]. */
    public class NotFound internal constructor(public val id: ItemId, message: String) : PutPageException(message)

    /** Document [id] has none of [pages]. */
    public class PagesNotFound internal constructor(
        public val id: ItemId,
        public val pages: List<PageId>,
        message: String,
    ) : PutPageException(message)

    /** The file [file] of document [id] was listed twice, under one page or two; nothing was written. */
    public class FileTwice internal constructor(public val id: ItemId, public val file: FileName, message: String) :
        PutPageException(message)
}

/** Why a document's pdf or epub could not be read. */
public sealed class BodyException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        BodyException(error.message!!, error)

    /** Document [id] has no body of [kind], where null is its own type's. */
    public class NoBody internal constructor(public val id: ItemId, public val kind: BodyKind?, message: String) :
        BodyException(message)

    /** The store dropped the body [hash] before [Client.body] read it back. */
    public class Unavailable internal constructor(public val hash: FileHash, message: String) : BodyException(message)
}

/** Why a document archive could not be read. */
public sealed class ArchiveException(message: String) : RmapiException(message) {
    /** The archive's `.metadata` cannot be read. */
    public class Metadata internal constructor(message: String) : ArchiveException(message)

    /** The file at [path] is named for item [id], not the archive's. */
    public class MisnamedFile internal constructor(public val id: String, public val path: String, message: String) :
        ArchiveException(message)

    /** A `.metadata` at [path] is not at the top of the archive. */
    public class NestedMetadata internal constructor(public val path: String, message: String) :
        ArchiveException(message)

    /** The archive has no `.metadata`. */
    public class NoMetadata internal constructor(message: String) : ArchiveException(message)

    /** The archive holds a [kind], not a document. */
    public class NotADocument internal constructor(public val kind: ItemKind, message: String) :
        ArchiveException(message)

    /** The archive unpacks to more than [limit] bytes. */
    public class TooLarge internal constructor(public val limit: Long, message: String) : ArchiveException(message)

    /** The archive is not a zip that can be read. */
    public class Unreadable internal constructor(message: String) : ArchiveException(message)

    /** The file at [path] has a name that cannot be used. */
    public class UnusableName internal constructor(public val path: String, message: String) : ArchiveException(message)
}

/** Why a document archive could not be imported. */
public sealed class ImportException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        ImportException(error.message!!, error)

    /** The archive could not be read. */
    public class Archive internal constructor(public val error: ArchiveException) :
        ImportException(error.message!!, error)

    /** Item [parent], which the archive puts document [id] in, is not a folder. */
    public class ParentNotAFolder internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : ImportException(message)

    /** Folder [parent], which the archive puts document [id] in, does not exist. */
    public class ParentNotFound internal constructor(
        public val id: ItemId,
        public val parent: ItemId,
        message: String,
    ) : ImportException(message)
}

/** Why a document archive could not be made. */
public sealed class ExportException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** A request failed. */
    public class Account internal constructor(public val error: AccountException) :
        ExportException(error.message!!, error)

    /** The archive could not be written. */
    public class Unwritable internal constructor(message: String) : ExportException(message)
}

/** Why an edit of a document's `.content` failed. */
public sealed class ContentEditException(message: String) : RmapiException(message) {
    /** The document has no page [page]. */
    public class PageNotFound internal constructor(public val page: PageId, message: String) :
        ContentEditException(message)

    /** The document's `.content` has no page list to edit. */
    public class NoPageList internal constructor(message: String) : ContentEditException(message)

    /** No place is left between two pages to put another. */
    public class NoRoom internal constructor(message: String) : ContentEditException(message)

    /** The table of the devices that edited the document has no room for another. */
    public class AuthorsFull internal constructor(message: String) : ContentEditException(message)

    /** The table of the devices that edited the document cannot be read. */
    public class DamagedAuthorTable internal constructor(message: String) : ContentEditException(message)

    /** The counters that order the document's edits are used up. */
    public class CountersUsedUp internal constructor(message: String) : ContentEditException(message)

    /** The document has a page list, `cPages`, which its page ids come from. */
    public class HasPageList internal constructor(message: String) : ContentEditException(message)

    /** The page ids list [page] more than once. */
    public class DuplicatePage internal constructor(public val page: PageId, message: String) :
        ContentEditException(message)

    /** The document is not an EPUB, whose page count is a layout the device works out. */
    public class NotEpub internal constructor(message: String) : ContentEditException(message)

    /** The document has a PDF, which fixes its page count. */
    public class HasPdf internal constructor(message: String) : ContentEditException(message)
}

/** Why [ClientDocumentContent.setPageCount] failed. */
public sealed class PageCountException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The document's files could not be listed. */
    public class Account internal constructor(public val error: AccountException) :
        PageCountException(error.message!!, error)

    /** The document's page ids cannot be set to a count, as [error] says. */
    public class Edit internal constructor(public val error: ContentEditException) :
        PageCountException(error.message!!, error)
}

internal fun FfiContentEditException.public(): ContentEditException = when (this) {
    is FfiContentEditException.PageNotFound -> ContentEditException.PageNotFound(page, description)
    is FfiContentEditException.NoPageList -> ContentEditException.NoPageList(description)
    is FfiContentEditException.NoRoom -> ContentEditException.NoRoom(description)
    is FfiContentEditException.AuthorsFull -> ContentEditException.AuthorsFull(description)
    is FfiContentEditException.DamagedAuthorTable -> ContentEditException.DamagedAuthorTable(description)
    is FfiContentEditException.CountersUsedUp -> ContentEditException.CountersUsedUp(description)
    is FfiContentEditException.HasPageList -> ContentEditException.HasPageList(description)
    is FfiContentEditException.DuplicatePage -> ContentEditException.DuplicatePage(page, description)
    is FfiContentEditException.NotEpub -> ContentEditException.NotEpub(description)
    is FfiContentEditException.HasPdf -> ContentEditException.HasPdf(description)
}

/** A template that could not be laid out, from `Template.layout`. */
public sealed class LayoutException(message: String) : RmapiException(message) {
    /** An expression names something nothing defines. */
    public class Undefined internal constructor(message: String) : LayoutException(message)

    /** A value is not as the format writes it, or is too large to draw. */
    public class Malformed internal constructor(message: String) : LayoutException(message)

    /** It tiles without end, nests too deep, takes too much work, or draws more than a page could show. */
    public class TooLarge internal constructor(message: String) : LayoutException(message)
}

/** Why two author tables cannot be combined, the core's `AuthorError`. */
public sealed class AuthorException(message: String, private val fields: List<Any?> = emptyList()) :
    RmapiException(message) {
    /** One table gives author number [author] to two uuids, or names a uuid twice, the second time as [author]. */
    public class Damaged internal constructor(public val author: Int, message: String) :
        AuthorException(message, listOf(author))

    /** The two tables give [uuid] different author numbers. */
    public class Moved internal constructor(public val uuid: AuthorUuid, message: String) :
        AuthorException(message, listOf(uuid))

    /** Every author number a file can name is taken. */
    public class Full internal constructor(message: String) : AuthorException(message)

    /** Author [author] would move to another number in a file with ids that cannot be read. */
    public class Unmovable internal constructor(public val author: Int, message: String) :
        AuthorException(message, listOf(author))

    /** Whether [other] is the same failure: of the same kind, with the same message and details. */
    override fun equals(other: Any?): Boolean =
        other is AuthorException && other::class == this::class && other.message == message && other.fields == fields

    override fun hashCode(): Int = 31 * (31 * this::class.hashCode() + message.hashCode()) + fields.hashCode()
}

/** the public exception, or null for a failure a newer core added */
internal fun FfiAuthorException.publicOrNull(): AuthorException? = when (this) {
    is FfiAuthorException.Damaged -> AuthorException.Damaged(author.toInt(), description)
    is FfiAuthorException.Moved -> AuthorException.Moved(authorUuidOf(uuid), description)
    is FfiAuthorException.Full -> AuthorException.Full(description)
    is FfiAuthorException.Unmovable -> AuthorException.Unmovable(author.toInt(), description)
    is FfiAuthorException.Other -> null
}

/** Why two copies of a `.content` could not be merged. */
public sealed class ContentMergeException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The copies are of different kinds of item. */
    public class Kinds internal constructor(message: String) : ContentMergeException(message)

    /** The copies' tables of the devices that edited them disagree, as [error] says. */
    public class Authors internal constructor(public val error: AuthorException, message: String) :
        ContentMergeException(message, error)

    /** A copy cannot be read. */
    public class Unreadable internal constructor(message: String) : ContentMergeException(message)
}

/** Why text is not a device or session token, the core's `TokenError`. */
public sealed class TokenException(message: String) : IllegalArgumentException(message) {
    /** The text is not a JWT. */
    public class NotAJwt internal constructor(message: String) : TokenException(message)

    /** The JWT has no `device-id` claim. */
    public class NoDeviceId internal constructor(message: String) : TokenException(message)

    /** The device token has no `auth0-userid` claim. */
    public class NoAccount internal constructor(message: String) : TokenException(message)
}

/** A connect code of [found] characters where one has eight, the core's `ConnectCodeError`. */
public class ConnectCodeException internal constructor(public val found: Int, message: String) :
    IllegalArgumentException(message)

/** Text that is not an id, the core's `ParseIdError`. */
public class ParseIdException internal constructor(message: String) : IllegalArgumentException(message)

/** Text that is not a file hash, the core's `ParseHashError`. */
public class ParseHashException internal constructor(message: String) : IllegalArgumentException(message)

/** A session token issued to device [found], where the client's is [expected], the core's `OtherDevice`. */
public class OtherDeviceException internal constructor(
    public val expected: DeviceId,
    public val found: DeviceId,
    message: String,
) : RmapiException(message)

/** The kind of a document's body. */
public enum class BodyKind {
    /** A pdf. */
    PDF,

    /** An epub. */
    EPUB,
    ;

    /** The extension the body is stored under. */
    public val extension: String
        get() = when (this) {
            PDF -> "pdf"
            EPUB -> "epub"
        }

    /** The content type the ingestion endpoint expects for it. */
    public val mime: String
        get() = when (this) {
            PDF -> "application/pdf"
            EPUB -> "application/epub+zip"
        }
}

internal fun FfiBodyKind.public(): BodyKind = when (this) {
    FfiBodyKind.PDF -> BodyKind.PDF
    FfiBodyKind.EPUB -> BodyKind.EPUB
}

internal fun BodyKind.ffi(): FfiBodyKind = when (this) {
    BodyKind.PDF -> FfiBodyKind.PDF
    BodyKind.EPUB -> FfiBodyKind.EPUB
}

internal fun FfiAccountError.public(): AccountException = when (this) {
    is FfiAccountError.Transport -> AccountException.Transport(reason, description)
    is FfiAccountError.Store -> AccountException.Store(reason, description, StoreFailures.find(failure))
    is FfiAccountError.GenerationConflict -> AccountException.GenerationConflict(sent, description)
    is FfiAccountError.Status -> AccountException.Status(status.toInt(), body, description)
    is FfiAccountError.Validation -> AccountException.Validation(error.kind, error.text, error.description)
    is FfiAccountError.Unanswered -> AccountException.Unanswered(asked.toLong(), answered.toLong(), description)
}

/** the public exception of one of the root families, or null for another */
@Suppress("CyclomaticComplexMethod", "LongMethod")
private fun Throwable.rootPublic(): Throwable? = when (this) {
    is FfiException.Account -> error.public()
    is FfiParseException.Invalid -> IllegalArgumentException(description)
    is FfiParseException.TokenNotAJwt -> TokenException.NotAJwt(description)
    is FfiParseException.TokenNoDeviceId -> TokenException.NoDeviceId(description)
    is FfiParseException.TokenNoAccount -> TokenException.NoAccount(description)
    is FfiParseException.ConnectCode -> ConnectCodeException(found.toInt(), description)
    is FfiParseException.Id -> ParseIdException(description)
    is FfiParseException.Hash -> ParseHashException(description)
    is FfiItemException.Account -> ItemException.Account(error.public())
    is FfiItemException.HashChanged -> ItemException.HashChanged(current.public(), description)
    is FfiItemException.NotFound -> ItemException.NotFound(id, description)
    is FfiPurgeItemsException.Account -> PurgeItemsException.Account(error.public())
    is FfiPurgeItemsException.NotFound -> PurgeItemsException.NotFound(id, description)
    is FfiPurgeItemsException.NotInTrash -> PurgeItemsException.NotInTrash(id, description)
    is FfiPushException -> pushPublic()
    is FfiPullException -> pullPublic()
    is FfiKindException.Account -> KindException.Account(error.public())
    is FfiKindException.WrongKind -> KindException.WrongKind(id, expected.public(), actual.public(), description)
    is FfiMoveException.Account -> MoveException.Account(error.public())
    is FfiMoveException.HashChanged -> MoveException.HashChanged(current.public(), description)
    is FfiMoveException.NotFound -> MoveException.NotFound(id, description)
    is FfiMoveException.ParentInsideItem -> MoveException.ParentInsideItem(id, parent, description)
    is FfiMoveException.ParentNotFound -> MoveException.ParentNotFound(id, parent, description)
    is FfiMoveManyException.Account -> MoveManyException.Account(error.public())
    is FfiMoveManyException.ParentInsideItem -> MoveManyException.ParentInsideItem(id, parent, description)
    is FfiMoveManyException.ParentNotFound -> MoveManyException.ParentNotFound(id, parent, description)
    is FfiRestoreException.Account -> RestoreException.Account(error.public())
    is FfiRestoreException.HashChanged -> RestoreException.HashChanged(current.public(), description)
    is FfiRestoreException.NotFound -> RestoreException.NotFound(id, description)
    is FfiRestoreException.NotInTrash -> RestoreException.NotInTrash(id, description)
    is FfiRestoreException.ParentInTrash -> RestoreException.ParentInTrash(id, parent, description)
    is FfiRestoreException.ParentInsideItem -> RestoreException.ParentInsideItem(id, parent, description)
    is FfiRestoreException.ParentNotFound -> RestoreException.ParentNotFound(id, parent, description)
    is FfiCreateException.Account -> CreateException.Account(error.public())
    is FfiCreateException.ParentNotFound -> CreateException.ParentNotFound(parent, description)
    is FfiCreateDocumentException.Account -> CreateDocumentException.Account(error.public())
    is FfiCreateDocumentException.Body ->
        CreateDocumentException.Body(reason, description, StoreFailures.find(failure))
    is FfiCreateDocumentException.ParentNotFound -> CreateDocumentException.ParentNotFound(parent, description)
    is FfiCreateDocumentException.Unavailable -> CreateDocumentException.Unavailable(hash, description)
    is FfiPageException.Account -> PageException.Account(error.public())
    is FfiPageException.PageNotFound -> PageException.PageNotFound(id, page, description)
    is FfiOpenPageException.Account -> OpenPageException.Account(error.public())
    is FfiOpenPageException.AlreadyOpen -> OpenPageException.AlreadyOpen(id, page, description)
    is FfiOpenPageException.PageNotFound -> OpenPageException.PageNotFound(id, page, description)
    is FfiAllPagesException.Account -> AllPagesException.Account(error.public())
    is FfiAllPagesException.AlreadyOpen -> AllPagesException.AlreadyOpen(id, page, description)
    is FfiPutPageException -> putPagePublic()
    is FfiContentEditException -> public()
    is FfiPageCountException.Account -> PageCountException.Account(error.public())
    is FfiPageCountException.Edit -> PageCountException.Edit(error.public())
    is FfiContentMergeException.Kinds -> ContentMergeException.Kinds(description)
    is FfiContentMergeException.Authors ->
        error.publicOrNull()?.let { ContentMergeException.Authors(it, description) }
            ?: IllegalStateException(description)
    is FfiContentMergeException.Unreadable -> ContentMergeException.Unreadable(description)
    is FfiBodyException.Account -> BodyException.Account(error.public())
    is FfiBodyException.NoBody -> BodyException.NoBody(id, kind?.public(), description)
    is FfiArchiveException -> archivePublic()
    is FfiImportException.Account -> ImportException.Account(error.public())
    is FfiImportException.Archive -> ImportException.Archive(error.archivePublic())
    is FfiImportException.ParentNotAFolder -> ImportException.ParentNotAFolder(id, parent, description)
    is FfiImportException.ParentNotFound -> ImportException.ParentNotFound(id, parent, description)
    is FfiExportException.Account -> ExportException.Account(error.public())
    is FfiExportException.Unwritable -> ExportException.Unwritable(description)
    is FfiOtherDeviceException.OtherDevice -> OtherDeviceException(expected, found, description)
    is FfiLayoutException.PageSize -> IllegalArgumentException(description)
    is FfiLayoutException.Undefined -> LayoutException.Undefined(description)
    is FfiLayoutException.Malformed -> LayoutException.Malformed(description)
    is FfiLayoutException.TooLarge -> LayoutException.TooLarge(description)
    else -> null
}

private fun FfiPushException.pushPublic(): Throwable = when (this) {
    is FfiPushException.Account -> PushException.Account(error.public())
    is FfiPushException.NotFound -> PushException.NotFound(id, description)
    is FfiPushException.HashChanged -> PushException.HashChanged(current.public(), description)
    is FfiPushException.PageNotFound -> PushException.PageNotFound(id, page, description)
    is FfiPushException.ContentMerge -> mergePublic(error.rootPublic(), description, PushException::Merge)
    is FfiPushException.PageMerge -> mergePublic(error.public(), description, PushException::Merge)
    is FfiPushException.OtherClient -> AddException.OtherClient(description)
    is FfiPushException.FileTwice -> AddException.FileTwice(id, file.fileNamePublic(), description)
    is FfiPushException.TwoNames -> PushException.TwoNames(id, description)
}

private fun FfiPullException.pullPublic(): Throwable = when (this) {
    is FfiPullException.Account -> PullException.Account(error.public())
    is FfiPullException.NotFound -> PullException.NotFound(id, description)
    is FfiPullException.ContentMerge -> mergePublic(error.rootPublic(), description, PullException::Merge)
    is FfiPullException.PageMerge -> mergePublic(error.public(), description, PullException::Merge)
    is FfiPullException.OtherClient -> AddException.OtherClient(description)
    is FfiPullException.FileTwice -> AddException.FileTwice(id, file.fileNamePublic(), description)
}

private fun mergePublic(error: Throwable?, description: String, merge: (RmapiException) -> RmapiException): Throwable =
    if (error is RmapiException) merge(error) else IllegalStateException(description, error)

private fun FfiPutPageException.putPagePublic(): PutPageException = when (this) {
    is FfiPutPageException.Account -> PutPageException.Account(error.public())
    is FfiPutPageException.HashChanged -> PutPageException.HashChanged(current.typed(), description)
    is FfiPutPageException.NotFound -> PutPageException.NotFound(id, description)
    is FfiPutPageException.PagesNotFound -> PutPageException.PagesNotFound(id, pages, description)
    is FfiPutPageException.FileTwice -> PutPageException.FileTwice(id, file.fileNamePublic(), description)
}

private fun FfiArchiveException.archivePublic(): ArchiveException = when (this) {
    is FfiArchiveException.Metadata -> ArchiveException.Metadata(description)
    is FfiArchiveException.MisnamedFile -> ArchiveException.MisnamedFile(id, path, description)
    is FfiArchiveException.NestedMetadata -> ArchiveException.NestedMetadata(path, description)
    is FfiArchiveException.NoMetadata -> ArchiveException.NoMetadata(description)
    is FfiArchiveException.NotADocument -> ArchiveException.NotADocument(kind.public(), description)
    is FfiArchiveException.TooLarge -> ArchiveException.TooLarge(limit.toLong(), description)
    is FfiArchiveException.Unreadable -> ArchiveException.Unreadable(description)
    is FfiArchiveException.UnusableName -> ArchiveException.UnusableName(path, description)
}

/** what each package adds to turn its families' exceptions public, tried in order */
internal val publicExceptions: List<(Throwable) -> Throwable?> = listOf(
    Throwable::rootPublic,
    cc.hafa.rmapikt.files.page.pagePublic,
    cc.hafa.rmapikt.library.libraryPublic,
)

/** the public exception for one the bindings threw, or the one given */
internal fun Throwable.public(): Throwable {
    for (convert in publicExceptions) convert(this)?.let { return it }
    return this
}

/** runs [block], a call into the core, throwing the public exception for one it throws */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> rust(block: () -> T): T = try {
    block()
} catch (error: Exception) {
    throw error.public()
}
