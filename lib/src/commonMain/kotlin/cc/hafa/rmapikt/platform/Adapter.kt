@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ffi.FfiBlob
import cc.hafa.rmapikt.ffi.FfiBody
import cc.hafa.rmapikt.ffi.FfiBodyHashes
import cc.hafa.rmapikt.ffi.FfiBodySource
import cc.hafa.rmapikt.ffi.FfiDownloaded
import cc.hafa.rmapikt.ffi.FfiFrame
import cc.hafa.rmapikt.ffi.FfiHandshake
import cc.hafa.rmapikt.ffi.FfiHeader
import cc.hafa.rmapikt.ffi.FfiMethod
import cc.hafa.rmapikt.ffi.FfiOutcome
import cc.hafa.rmapikt.ffi.FfiPlatform
import cc.hafa.rmapikt.ffi.FfiReceived
import cc.hafa.rmapikt.ffi.FfiRequest
import cc.hafa.rmapikt.ffi.FfiResponse
import cc.hafa.rmapikt.ffi.FfiSavedState
import cc.hafa.rmapikt.ffi.FfiSocket
import cc.hafa.rmapikt.ffi.FfiSocketSlot
import cc.hafa.rmapikt.ffi.FfiStateStore
import cc.hafa.rmapikt.ffi.FfiStore
import cc.hafa.rmapikt.ffi.TransportException as FfiTransportException
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.milliseconds

/**
 * What the platform's stores threw, by the number the core's failure carries it under, so the
 * exception that failure becomes can give it back; the oldest go once [KEPT] are held.
 */
internal object StoreFailures {
    private const val KEPT = 64
    private val held = object : LinkedHashMap<Long, Throwable>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Throwable>?): Boolean = size > KEPT
    }
    private var last = 0L

    /** Keeps [failure], returning the number to find it by. */
    fun keep(failure: Throwable): ULong = synchronized(this) {
        last += 1
        held[last] = failure
        last.toULong()
    }

    /** What was kept under [number], or null for 0 or one no longer held. */
    fun find(number: ULong): Throwable? =
        if (number == 0uL) null else synchronized(this) { held[number.toLong()] }
}

/**
 * runs [work], a call to the host's code, with anything it throws as the core's failure: an
 * [UnavailableException] as the store not holding a body; a [StoreException], or anything a
 * store throws when [store] is set, as a store failure kept in [StoreFailures] as what the
 * store threw; and anything else as a transport failure
 */
@Suppress("TooGenericExceptionCaught", "SwallowedException")
private inline fun <T> foreign(store: Boolean = false, work: () -> T): T = try {
    work()
} catch (canceled: CancellationException) {
    throw canceled
} catch (missing: UnavailableException) {
    throw FfiTransportException.Unavailable(missing.hash)
} catch (failure: StoreException) {
    val reason = failure.message ?: failure.toString()
    throw FfiTransportException.Store(reason, StoreFailures.keep(failure.thrown ?: failure))
} catch (error: Exception) {
    val reason = error.message ?: error.toString()
    if (store) {
        throw FfiTransportException.Store(reason, StoreFailures.keep(error))
    } else {
        throw FfiTransportException.Failed(reason)
    }
}

internal fun FfiMethod.public(): Method = when (this) {
    FfiMethod.GET -> Method.GET
    FfiMethod.POST -> Method.POST
    FfiMethod.PUT -> Method.PUT
}

internal fun FfiRequest.public(): Request =
    Request(method.public(), url, headers.map { Header(it.name, it.value) }, body, retryable, statusOnly)

internal fun Request.ffi(): FfiRequest = FfiRequest(
    when (method) {
        Method.GET -> FfiMethod.GET
        Method.POST -> FfiMethod.POST
        Method.PUT -> FfiMethod.PUT
    },
    url,
    headers.map { FfiHeader(it.name, it.value) },
    body,
    retryable,
    statusOnly,
)

internal fun Response.ffi(): FfiResponse = FfiResponse(status.toUShort(), body)

internal fun FfiResponse.public(): Response = Response(status.toInt(), body)

internal fun BodyHashes.ffi(): FfiBodyHashes = FfiBodyHashes(sha256, crc32c, size.toULong())

internal fun FfiBodyHashes.public(): BodyHashes = BodyHashes(sha256, crc32c, size.toLong())

internal fun Body.ffi(): FfiBody = when (this) {
    is Body.File -> FfiBody.File(path, hashes?.ffi())
    is Body.Bytes -> FfiBody.Bytes(bytes, hashes?.ffi())
}

internal fun FfiBody.public(): Body = when (this) {
    is FfiBody.File -> Body.File(path, hashes?.public())
    is FfiBody.Bytes -> Body.Bytes(bytes, hashes?.public())
    is FfiBody.Held -> error("the core keeps and sends a held body by its hash")
}

internal fun FfiBodySource.public(): BodySource = when (this) {
    is FfiBodySource.Stored -> BodySource.Stored(hash)
    is FfiBodySource.Given -> BodySource.Given(body.public())
}

/** [platform] as the bindings' foreign platform */
internal class PlatformAdapter(private val platform: Platform) : FfiPlatform {
    private val store = StoreAdapter(platform.store)
    private val state = StateAdapter(platform.state)

    override suspend fun sendMany(requests: List<FfiRequest>): List<FfiOutcome> = foreign {
        platform.sendMany(requests.map { it.public() }).map { result ->
            result.fold(
                { FfiOutcome.Answered(it.ffi(), it.sha256) },
                { error ->
                    if (error is CancellationException) throw error
                    FfiOutcome.Failed(error.message ?: error.toString())
                },
            )
        }
    }

    override suspend fun upload(request: FfiRequest, source: FfiBodySource): FfiResponse =
        foreign { platform.upload(request.public(), source.public()).ffi() }

    override suspend fun download(request: FfiRequest, received: FfiReceived): FfiDownloaded = foreign {
        val downloaded = platform.download(request.public()) { bytes ->
            received.report(bytes.coerceAtLeast(0).toULong())
        }
        when (downloaded) {
            is Downloaded.Stored -> FfiDownloaded.Stored(downloaded.sha256, downloaded.size.toULong())
            is Downloaded.Refused -> FfiDownloaded.Refused(downloaded.response.ffi())
        }
    }

    override suspend fun hash(source: FfiBodySource): FfiBodyHashes =
        foreign { platform.hash(source.public()).ffi() }

    override suspend fun keep(body: FfiBody): FfiBodyHashes = foreign { platform.keep(body.public()).ffi() }

    override suspend fun connect(request: FfiRequest, slot: FfiSocketSlot): FfiHandshake = slot.use {
        foreign {
            when (val handshake = platform.connect(request.public())) {
                is Handshake.Open -> {
                    slot.fill(SocketAdapter(handshake.socket))
                    FfiHandshake.Open
                }
                is Handshake.Refused -> FfiHandshake.Refused(handshake.response.ffi())
            }
        }
    }

    // the core's sleep cannot fail, and a callback that throws panics the core, so a failed
    // sleep ends early instead
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override suspend fun sleep(millis: ULong) {
        try {
            platform.sleep(millis.toLong().milliseconds)
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (failure: Exception) {
            return
        }
    }

    override fun store(): FfiStore = store

    override fun state(): FfiStateStore = state

    override fun maxBatch(): UInt = platform.maxBatch.toUInt()
}

private class SocketAdapter(private val socket: Socket) : FfiSocket {
    override suspend fun receive(): FfiFrame = foreign {
        when (val frame = socket.receive()) {
            is Frame.Text -> FfiFrame.Text(frame.text)
            is Frame.Binary -> FfiFrame.Binary(frame.bytes)
            Frame.Closed -> FfiFrame.Closed
        }
    }

    override suspend fun hangUp(): Unit = foreign { socket.close() }

    override fun release(): Unit = foreign { socket.release() }
}

private class StoreAdapter(private val store: Store) : FfiStore {
    override suspend fun has(hashes: List<FileHash>): List<Boolean> = foreign(store = true) { store.has(hashes) }

    override suspend fun `get`(hash: FileHash): ByteArray? = foreign(store = true) { store.get(hash) }

    override suspend fun put(blobs: List<FfiBlob>): Unit =
        foreign(store = true) { store.put(blobs.map { Blob(it.hash, it.bytes) }) }

    override suspend fun retain(keep: List<FileHash>): Unit = foreign(store = true) { store.retain(keep.toSet()) }
}

private class StateAdapter(private val state: StateStore) : FfiStateStore {
    override suspend fun append(records: List<ByteArray>): Unit = foreign(store = true) { state.append(records) }

    override suspend fun replace(snapshot: ByteArray): Unit = foreign(store = true) { state.replace(snapshot) }

    override suspend fun load(): FfiSavedState = foreign(store = true) {
        val saved = state.load()
        FfiSavedState(saved.snapshot, saved.records)
    }

    override suspend fun clear(): Unit = foreign(store = true) { state.clear() }
}
