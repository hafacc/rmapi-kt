package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiDownloadListener
import cc.hafa.rmapikt.ffi.FfiDownloadProgress
import kotlin.concurrent.Volatile

/** How much of one file a download has read: [received] bytes of its [size], as the account's index gives it. */
public data class DownloadProgress(public val received: Long, public val size: Long)

/** runs [download] with [onProgress] as its listener, throwing what [onProgress] threw once it ends */
internal suspend fun <T> hearingDownload(
    onProgress: ((DownloadProgress) -> Unit)?,
    download: suspend (FfiDownloadListener?) -> T,
): T {
    val listener = onProgress?.let(::DownloadListener)
    val done = try {
        download(listener)
    } catch (failure: RmapiException) {
        listener?.failure?.let(failure::addSuppressed)
        throw failure
    }
    listener?.failure?.let { throw it }
    return done
}

// a listener that throws would panic the core, so what it throws waits for the download to end
@Suppress("TooGenericExceptionCaught")
private class DownloadListener(private val onProgress: (DownloadProgress) -> Unit) : FfiDownloadListener {
    @Volatile
    var failure: Throwable? = null

    override fun onProgress(progress: FfiDownloadProgress) {
        if (failure == null) {
            try {
                onProgress.invoke(DownloadProgress(progress.received.toLong(), progress.size.toLong()))
            } catch (thrown: Throwable) {
                failure = thrown
            }
        }
    }
}
