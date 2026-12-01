package cc.hafa.rmapikt.testing

import cc.hafa.rmapikt.AccountException
import cc.hafa.rmapikt.BodyException
import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.ExceptionFactories
import cc.hafa.rmapikt.ForTesting
import cc.hafa.rmapikt.ItemException
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.MoveException
import cc.hafa.rmapikt.library.FetchException
import cc.hafa.rmapikt.library.LibraryInUseException
import cc.hafa.rmapikt.library.NotHeldException
import cc.hafa.rmapikt.library.StoreBodyException
import cc.hafa.rmapikt.library.SyncException
import cc.hafa.rmapikt.raw.Generation
import cc.hafa.rmapikt.library.BodyException as LibraryBodyException

/**
 * rmapi-kt's exceptions, built as the core would throw them, for a test's own fake platform
 * or for checking how an app maps them. A store failure given what the store threw gives it
 * back from `storeError()` and as its cause.
 */
@OptIn(ForTesting::class)
@Suppress("TooManyFunctions")
public object Failures {
    /** A request that got no answer, for [reason]. */
    public fun transport(reason: String): AccountException.Transport = ExceptionFactories.transport(reason)

    /** A failure of the platform's blob store or state store, for [reason], which threw [error], if given. */
    public fun store(reason: String, error: Throwable? = null): AccountException.Store =
        ExceptionFactories.store(reason, error)

    /** A failure of the platform's blob store or state store, which threw [error], for its text. */
    public fun store(error: Throwable): AccountException.Store = ExceptionFactories.store(error.reason(), error)

    /** A refusal with http [status] and [body]. */
    public fun status(status: Int, body: ByteArray = ByteArray(0)): AccountException.Status =
        ExceptionFactories.status(status, body)

    /** Something the account sent that the core cannot read, for the core's [kind] of reason. */
    public fun validation(kind: String, text: String? = null): AccountException.Validation =
        ExceptionFactories.validation(kind, text)

    /** A root write that lost to another client's, having sent [sent]. */
    public fun generationConflict(sent: Generation): AccountException.GenerationConflict =
        ExceptionFactories.generationConflict(sent)

    /** An edit of one item that failed with [error]. */
    public fun item(error: AccountException): ItemException.Account = ExceptionFactories.item(error)

    /** A move that failed with [error]. */
    public fun move(error: AccountException): MoveException.Account = ExceptionFactories.move(error)

    /** A client's read of a body that failed with [error]. */
    public fun body(error: AccountException): BodyException.Account = ExceptionFactories.body(error)

    /** A client's read of document [id], which has no body of [kind]. */
    public fun noBody(id: ItemId, kind: BodyKind?): BodyException.NoBody = ExceptionFactories.noBody(id, kind)

    /** A library's read of a body that failed with [error]. */
    public fun libraryBody(error: AccountException): LibraryBodyException.Account =
        ExceptionFactories.libraryBody(error)

    /** A library's storing of a body that failed with [error]. */
    public fun storeBody(error: AccountException): StoreBodyException.Account = ExceptionFactories.storeBody(error)

    /** A library's storing of document [id]'s body, which has none of [kind]. */
    public fun storeNoBody(id: ItemId, kind: BodyKind?): StoreBodyException.NoBody =
        ExceptionFactories.storeNoBody(id, kind)

    /** A sync that failed with [error]. */
    public fun sync(error: AccountException): SyncException.Account = ExceptionFactories.sync(error)

    /** A sync whose store failed, for [reason], having thrown [error], if given. */
    public fun syncStore(reason: String, error: Throwable? = null): SyncException.Store =
        ExceptionFactories.syncStore(reason, error)

    /** A sync whose store threw [error], for its text. */
    public fun syncStore(error: Throwable): SyncException.Store = ExceptionFactories.syncStore(error.reason(), error)

    /** A fetch of a library's file that failed with [error]. */
    public fun fetch(error: AccountException): FetchException.Account = ExceptionFactories.fetch(error)

    /** A sign-out while something still holds the library. */
    public fun libraryInUse(): LibraryInUseException = ExceptionFactories.libraryInUse()

    /** A call on item [id], which the library no longer holds. */
    public fun notHeld(id: ItemId): NotHeldException = ExceptionFactories.notHeld(id)
}

/** the reason a platform gives for this, as its store's failure */
private fun Throwable.reason(): String = message ?: toString()
