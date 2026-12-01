package cc.hafa.rmapikt.ffi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Every suspending call into the core, run on `Dispatchers.Default`.
 *
 * The bindings poll the core's future on whatever thread calls, so a call from Android's main
 * thread would do the core's work there: reading pages, merging, building a listing. The
 * build renames the function the bindings generate under this name to
 * [uniffiRustCallAsyncOnCaller], so every generated call comes through here instead.
 */
@Suppress("LongParameterList")
internal suspend fun <T, F, E : Exception> uniffiRustCallAsync(
    rustFuture: Long,
    pollFunc: (Long, UniffiRustFutureContinuationCallback, Long) -> Unit,
    completeFunc: (Long, UniffiRustCallStatus) -> F,
    freeFunc: (Long) -> Unit,
    liftFunc: (F) -> T,
    errorHandler: UniffiRustCallStatusErrorHandler<E>,
): T {
    var handedOver = false
    try {
        return withContext(Dispatchers.Default) {
            handedOver = true
            uniffiRustCallAsyncOnCaller(rustFuture, pollFunc, completeFunc, freeFunc, liftFunc, errorHandler)
        }
    } finally {
        // the bindings free the future; a call canceled before it started never reached them
        if (!handedOver) freeFunc(rustFuture)
    }
}
