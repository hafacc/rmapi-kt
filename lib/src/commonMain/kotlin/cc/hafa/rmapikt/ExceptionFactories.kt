@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt

import cc.hafa.rmapikt.library.FetchException
import cc.hafa.rmapikt.library.LibraryInUseException
import cc.hafa.rmapikt.library.NotHeldException
import cc.hafa.rmapikt.library.StoreBodyException
import cc.hafa.rmapikt.library.SyncException
import cc.hafa.rmapikt.raw.Generation
import cc.hafa.rmapikt.library.BodyException as LibraryBodyException

/**
 * Marks [ExceptionFactories], which build this library's exceptions for a test's fake to
 * throw; rmapi-kt-testing re-exports them as `cc.hafa.rmapikt.testing.Failures`.
 */
@RequiresOptIn("Build exceptions only in tests, through rmapi-kt-testing's Failures.", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
public annotation class ForTesting

/** The exceptions the core throws, built as it would, for tests. */
@ForTesting
public object ExceptionFactories {
    /** A request that got no answer, for [reason]. */
    public fun transport(reason: String): AccountException.Transport = AccountException.Transport(reason, reason)

    /** A failure of the platform's blob store or state store, for [reason], with what it threw as [failure]. */
    public fun store(reason: String, failure: Throwable? = null): AccountException.Store =
        AccountException.Store(reason, reason, failure)

    /** A refusal with http [status] and [body]. */
    public fun status(status: Int, body: ByteArray = ByteArray(0)): AccountException.Status =
        AccountException.Status(status, body, "the server answered $status")

    /** Something the account sent that the core cannot read, for the core's [kind] of reason. */
    public fun validation(kind: String, text: String? = null): AccountException.Validation =
        AccountException.Validation(kind, text, "invalid: $kind")

    /** A root write that lost to another client's, having sent [sent]. */
    public fun generationConflict(sent: Generation): AccountException.GenerationConflict =
        AccountException.GenerationConflict(sent, "another client wrote the root first")

    /** An edit of one item that failed with [error]. */
    public fun item(error: AccountException): ItemException.Account = ItemException.Account(error)

    /** A move that failed with [error]. */
    public fun move(error: AccountException): MoveException.Account = MoveException.Account(error)

    /** A client's read of a body that failed with [error]. */
    public fun body(error: AccountException): BodyException.Account = BodyException.Account(error)

    /** A client's read of document [id], which has no body of [kind]. */
    public fun noBody(id: ItemId, kind: BodyKind?): BodyException.NoBody =
        BodyException.NoBody(id, kind, "$id has no body")

    /** A library's read of a body that failed with [error]. */
    public fun libraryBody(error: AccountException): LibraryBodyException.Account = LibraryBodyException.Account(error)

    /** A library's storing of a body that failed with [error]. */
    public fun storeBody(error: AccountException): StoreBodyException.Account = StoreBodyException.Account(error)

    /** A library's storing of document [id]'s body, which has none of [kind]. */
    public fun storeNoBody(id: ItemId, kind: BodyKind?): StoreBodyException.NoBody =
        StoreBodyException.NoBody(id, kind, "$id has no body")

    /** A sync that failed with [error]. */
    public fun sync(error: AccountException): SyncException.Account = SyncException.Account(error)

    /** A sync whose store failed, for [reason], with what it threw as [failure]. */
    public fun syncStore(reason: String, failure: Throwable? = null): SyncException.Store =
        SyncException.Store(reason, reason, failure)

    /** A fetch of a library's file that failed with [error]. */
    public fun fetch(error: AccountException): FetchException.Account = FetchException.Account(error)

    /** A sign-out while something still holds the library. */
    public fun libraryInUse(): LibraryInUseException = LibraryInUseException("the library is in use")

    /** A call on item [id], which the library no longer holds. */
    public fun notHeld(id: ItemId): NotHeldException = NotHeldException(id, "the library holds no item $id")
}
