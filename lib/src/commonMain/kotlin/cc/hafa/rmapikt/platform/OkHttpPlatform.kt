package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.FileHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request as OkRequest
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response as OkResponse
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.coroutines.executeAsync
import okio.Buffer
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.ForwardingSource
import okio.HashingSource
import okio.Source
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32C
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private const val BASE_BACKOFF_MS = 200L
private const val MAX_BACKOFF_MS = 30_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val TOO_MANY_REQUESTS = 429
private const val FIRST_SERVER_ERROR = 500
private const val NORMAL_CLOSURE = 1000

/** past this the doubling is capped anyway, and shifting further would overflow */
private const val MAX_SHIFT = 20

/** how much of a body is read at a time while hashing it */
private const val PIECE = 64 * 1024

/** how many requests of a batch are in flight at once, unless set */
private const val DEFAULT_CONCURRENCY = 32

/** how many requests a batch carries, and how many blobs one call to the store, unless set */
private const val DEFAULT_MAX_BATCH = 1024

/**
 * Shared, so a defaulted platform does not open a connection pool of its own. Its dispatcher
 * lets a whole batch out to one host at once, where OkHttp's own allows five.
 */
internal val defaultClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = DEFAULT_CONCURRENCY })
        .build()
}

/** lets [concurrency] requests out at once, to one host or to several, if it let fewer out before */
private fun Dispatcher.allow(concurrency: Int) {
    maxRequests = max(maxRequests, concurrency)
    maxRequestsPerHost = max(maxRequestsPerHost, concurrency)
}

/** The SHA-256, crc32c and length of what [source] holds, reading it to its end and closing it. */
public fun hashesOf(source: Source): BodyHashes {
    val digest = MessageDigest.getInstance("SHA-256")
    val crc = CRC32C()
    var size = 0L
    val piece = ByteArray(PIECE)
    source.buffer().use { buffered ->
        while (true) {
            val read = buffered.read(piece)
            if (read < 0) break
            digest.update(piece, 0, read)
            crc.update(piece, 0, read)
            size += read
        }
    }
    return BodyHashes(FileHash(digest.digest().toByteString().hex()), crc.value.toUInt(), size)
}

/** The SHA-256, crc32c and length of [bytes]. */
public fun hashesOf(bytes: ByteArray): BodyHashes = BodyHashes(
    FileHash(MessageDigest.getInstance("SHA-256").digest(bytes).toByteString().hex()),
    CRC32C().apply { update(bytes) }.value.toUInt(),
    bytes.size.toLong(),
)

/**
 * The [Platform] for Android and the JVM: OkHttp for requests and the notification socket,
 * `MessageDigest` and `CRC32C` for hashes, [store] for blobs, [state] for a library's saved
 * state, and coroutines for its timer.
 *
 * Both stores default to memory, the blob store a [HandoffBlobStore] that keeps a body only
 * until it is read; a library needs a [FileBlobStore] or [MemoryBlobStore] instead. Kept in
 * files with `forAccount`, as below, each account's are in a directory of its own, which
 * signing out removes. A batch
 * of requests goes out up to [concurrency] at a time, and each request is answered or fails
 * on its own. A network failure, a 5xx or a 429 is retried with jittered backoff, waiting at
 * least as long as the answer's `Retry-After` asks, up to 30 seconds, only for a request the
 * core marks retryable. A pdf or epub is streamed between the account, a file
 * and [store], hashed on the way, so its bytes never cross into the core. To replace a part,
 * pass your own store or OkHttp client, or wrap this in a [Platform] that delegates to it
 * with `by`.
 *
 * ```
 * val platform = OkHttpPlatform(
 *     store = FileBlobStore.forAccount(context.filesDir, device.account),
 *     state = FileStateStore.forAccount(context.filesDir, device.account),
 * )
 * val client = Client(device, platform)
 * ```
 *
 * @param httpClient the OkHttp client, whose dispatcher must let [concurrency] requests out
 *   to one host for a batch to go out at once; the default one does
 * @param maxTransientRetries how many times a retryable request is sent again
 * @param concurrency how many requests of a batch are in flight at once
 * @param pingInterval how often the notification socket pings, to notice a network that went away
 * @param random the randomness of the backoff
 */
@Suppress("TooManyFunctions", "LongParameterList")
public class OkHttpPlatform(
    override val store: BlobStore = HandoffBlobStore(),
    override val state: StateStore = MemoryStateStore(),
    private val httpClient: OkHttpClient = defaultClient,
    private val maxTransientRetries: Int = 3,
    concurrency: Int = DEFAULT_CONCURRENCY,
    pingInterval: Duration = 30.seconds,
    private val random: Random = Random,
    override val maxBatch: Int = DEFAULT_MAX_BATCH,
) : Platform {
    private val inFlight = Semaphore(concurrency)

    init {
        require(maxBatch > 0) { "maxBatch must be at least 1, not $maxBatch" }
        if (httpClient === defaultClient) httpClient.dispatcher.allow(concurrency)
    }

    /** a socket is quiet by design, so pings are what notice a network that went away */
    private val socketClient: OkHttpClient by lazy {
        httpClient.newBuilder().pingInterval(pingInterval.toJavaDuration()).build()
    }

    private class Lent(val bytes: ByteArray, val hashes: BodyHashes, val holders: Int)

    private val lent = ConcurrentHashMap<FileHash, Lent>()

    override suspend fun <T> lending(body: Body.Bytes, block: suspend (BodySource?) -> T): T {
        val bytes = body.bytes
        val hashes = body.hashes ?: withContext(Dispatchers.Default) { hashesOf(bytes) }
        val hash = hashes.sha256
        lent.compute(hash) { _, held -> Lent(bytes, hashes, (held?.holders ?: 0) + 1) }
        try {
            return block(BodySource.Stored(hash))
        } finally {
            lent.compute(hash) { _, held ->
                held?.takeIf { it.holders > 1 }?.let { Lent(bytes, hashes, it.holders - 1) }
            }
        }
    }

    // the core carries a failure as its text, so the text is all of it that crosses
    @Suppress("SwallowedException")
    override suspend fun sendMany(requests: List<Request>): List<Result<Response>> = withContext(Dispatchers.IO) {
        requests.map { request ->
            async {
                try {
                    inFlight.withPermit {
                        Result.success(
                            send(request, request.body?.toRequestBody()) { response ->
                                if (request.statusOnly) {
                                    Response(response.code, ByteArray(0), EMPTY_SHA256.copyOf())
                                } else {
                                    response.hashedAnswer()
                                }
                            },
                        )
                    }
                } catch (error: IOException) {
                    Result.failure(TransportException(error.toString(), error))
                }
            }
        }.awaitAll()
    }

    override suspend fun upload(request: Request, source: BodySource): Response = guarded {
        send(request, requestBody(source)) { response -> response.answer() }
    }

    override suspend fun download(request: Request, received: (bytes: Long) -> Unit): Downloaded = guarded {
        send(request, null) { response ->
            if (response.isSuccessful) {
                val kept = storing {
                    store.keep { sink ->
                        val buffered = sink.buffer()
                        val source = ReadFailing(response.body.source())
                        val piece = Buffer()
                        var arrived = 0L
                        received(arrived)
                        while (true) {
                            val read = source.read(piece, PIECE.toLong())
                            if (read < 0) break
                            buffered.write(piece, read)
                            arrived += read
                            received(arrived)
                            currentCoroutineContext().ensureActive()
                        }
                        buffered.emit()
                    }
                }
                Downloaded.Stored(kept.hash, kept.size)
            } else {
                Downloaded.Refused(response.answer())
            }
        }
    }

    override suspend fun hash(source: BodySource): BodyHashes = guarded {
        when (source) {
            is BodySource.Stored ->
                lent[source.hash]?.hashes ?: storing { hashesOf(stored(source.hash).open()) }
            is BodySource.Given -> when (val body = source.body) {
                is Body.File -> body.hashes ?: hashesOf(File(body.path).source())
                is Body.Bytes -> body.hashes ?: hashesOf(body.bytes)
            }
        }
    }

    override suspend fun keep(body: Body): BodyHashes = guarded {
        when (body) {
            is Body.Bytes -> hashesOf(body.bytes).also { hashes ->
                storing {
                    if (!store.has(listOf(hashes.sha256)).single()) store.put(listOf(Blob(hashes.sha256, body.bytes)))
                }
            }
            is Body.File -> {
                val crc = CRC32C()
                // opened before the store is, so a file that cannot be opened is not the store's failure
                val kept = ReadFailing(File(body.path).source()).buffer().use { source ->
                    storing {
                        store.keep { sink ->
                            val buffered = sink.buffer()
                            val piece = ByteArray(PIECE)
                            while (true) {
                                val read = source.read(piece)
                                if (read < 0) break
                                crc.update(piece, 0, read)
                                buffered.write(piece, 0, read)
                            }
                            buffered.emit()
                        }
                    }
                }
                BodyHashes(kept.hash, crc.value.toUInt(), kept.size)
            }
        }
    }

    override suspend fun connect(request: Request): Handshake {
        val upgrade = OkRequest.Builder()
            .url(request.url)
            .apply { request.headers.forEach { header -> addHeader(header.name, header.value) } }
            .build()
        val socket = OkHttpSocket()
        val webSocket = socketClient.newWebSocket(upgrade, socket)
        return try {
            socket.opened.await()
        } catch (canceled: CancellationException) {
            webSocket.cancel()
            throw canceled
        }
    }

    override suspend fun sleep(duration: Duration) {
        delay(duration)
    }

    private suspend fun stored(hash: FileHash): StoredBlob =
        storing { store.read(hash) } ?: throw UnavailableException(hash)

    private suspend fun requestBody(source: BodySource): RequestBody = when (source) {
        is BodySource.Stored -> lent[source.hash]?.bytes?.toRequestBody() ?: Streamed(stored(source.hash))
        is BodySource.Given -> when (val body = source.body) {
            is Body.File -> File(body.path).asRequestBody()
            is Body.Bytes -> body.bytes.toRequestBody()
        }
    }

    /** a stored blob as a request body, read afresh each time it is sent */
    private class Streamed(private val blob: StoredBlob) : RequestBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = blob.size

        override fun writeTo(sink: BufferedSink) {
            storing { blob.open() }.use { source -> sink.writeAll(StoreReading(source)) }
        }
    }

    /**
     * Sends [request] with [body], reading its answer with [read], and sends it again after a
     * network failure, a 5xx or a 429 while it is retryable and attempts remain. A failure
     * while [read] reads the body counts as a network failure.
     */
    private suspend fun <T> send(request: Request, body: RequestBody?, read: suspend (OkResponse) -> T): T {
        val built = OkRequest.Builder()
            .url(request.url)
            .apply { request.headers.forEach { header -> addHeader(header.name, header.value) } }
            .method(request.method.name, body)
            .build()
        var attempt = 0
        while (true) {
            val retriesLeft = request.retryable && attempt < maxTransientRetries
            when (val outcome = attemptOnce(built, retriesLeft, read)) {
                is Attempt.Answered -> return outcome.value
                is Attempt.Again -> {
                    delay(backoff(attempt, outcome.atLeastMs))
                    attempt++
                }
            }
        }
    }

    // a failure that is retried is superseded by the retry's outcome
    @Suppress("SwallowedException")
    private suspend fun <T> attemptOnce(
        request: OkRequest,
        retriesLeft: Boolean,
        read: suspend (OkResponse) -> T,
    ): Attempt<T> = try {
        val call = httpClient.newCall(request)
        call.executeAsync().use { response ->
            cancelledWith(call) {
                if (retriesLeft && isTransient(response.code)) {
                    Attempt.Again(response.retryAfterMs())
                } else {
                    Attempt.Answered(read(response))
                }
            }
        }
    } catch (failure: StoreException) {
        throw failure
    } catch (error: IOException) {
        if (retriesLeft) Attempt.Again(0) else throw error
    }

    private fun backoff(attempt: Int, atLeastMs: Long): Long = max(
        random.nextLong(min(BASE_BACKOFF_MS shl min(attempt, MAX_SHIFT), MAX_BACKOFF_MS) + 1),
        min(atLeastMs, MAX_BACKOFF_MS),
    )
}

/**
 * runs [block], cancelling [call] if the coroutine is cancelled before it ends: a read blocked on
 * the network does not see the coroutine's cancellation, but fails at once when the call is
 */
private suspend fun <T> cancelledWith(call: Call, block: suspend () -> T): T = coroutineScope {
    val ended = AtomicBoolean(false)
    // on the io dispatcher, so it runs while the read it ends blocks this thread
    val watcher = launch(Dispatchers.IO) {
        try {
            awaitCancellation()
        } finally {
            if (!ended.get()) call.cancel()
        }
    }
    try {
        block()
    } finally {
        ended.set(true)
        watcher.cancel()
    }
}

/** what one attempt came to: an answer, or a reason to try again */
private sealed interface Attempt<out T> {
    data class Answered<T>(val value: T) : Attempt<T>

    /** a retry, waiting at least [atLeastMs] */
    data class Again(val atLeastMs: Long) : Attempt<Nothing>
}

/** how long the answer's `Retry-After` asks to wait, in milliseconds */
private fun OkResponse.retryAfterMs(): Long {
    val asked = header("Retry-After") ?: return 0
    val millis = asked.trim().toLongOrNull()?.let { it * MILLIS_PER_SECOND }
        ?: try {
            ZonedDateTime.parse(asked.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() -
                System.currentTimeMillis()
        } catch (unparsed: DateTimeParseException) {
            0
        }
    return max(millis, 0)
}

private fun isTransient(status: Int): Boolean = status >= FIRST_SERVER_ERROR || status == TOO_MANY_REQUESTS

private fun OkResponse.answer(): Response = Response(code, body.bytes())

/** the answer with its body hashed as it is read, so the core need not read it again */
private fun OkResponse.hashedAnswer(): Response {
    val hashing = HashingSource.sha256(body.source())
    val bytes = hashing.buffer().use { it.readByteArray() }
    return Response(code, bytes, hashing.hash.toByteArray())
}

/** the SHA-256 of no bytes, the hash of a status-only answer's empty body */
private val EMPTY_SHA256: ByteArray = MessageDigest.getInstance("SHA-256").digest()

/** runs [work] off the caller's thread, since it reads sockets and files, with what it throws as the core's failure */
// the core carries a failure as its text, so the text is all of it that crosses
@Suppress("SwallowedException")
private suspend fun <T> guarded(work: suspend () -> T): T = try {
    withContext(Dispatchers.IO) { work() }
} catch (failure: StoreException) {
    throw failure
} catch (error: IOException) {
    throw TransportException(error.toString(), error)
}

/** an OkHttp websocket as the core's: the listener feeds a queue, and [receive] takes from it */
private class OkHttpSocket : WebSocketListener(), Socket {
    val opened = CompletableDeferred<Handshake>()
    private val frames = Channel<Result<Frame>>(Channel.UNLIMITED)

    @Volatile
    private var webSocket: WebSocket? = null

    /** whether a closing handshake is under way, which OkHttp then sees through by itself */
    @Volatile
    private var closing = false

    override fun onOpen(webSocket: WebSocket, response: OkResponse) {
        this.webSocket = webSocket
        opened.complete(Handshake.Open(this))
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        frames.trySend(Result.success(Frame.Text(text)))
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        frames.trySend(Result.success(Frame.Binary(bytes.toByteArray())))
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closing = true
        webSocket.close(NORMAL_CLOSURE, null)
        frames.trySend(Result.success(Frame.Closed))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        frames.trySend(Result.success(Frame.Closed))
    }

    // a refusal's body that cannot be read is reported as empty rather than hiding the status
    @Suppress("SwallowedException")
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: OkResponse?) {
        val failure = TransportException(t.toString(), t)
        if (opened.isCompleted) {
            frames.trySend(Result.failure(failure))
        } else if (response == null) {
            opened.completeExceptionally(failure)
        } else {
            val body = try {
                response.body.bytes()
            } catch (unread: IOException) {
                ByteArray(0)
            }
            opened.complete(Handshake.Refused(Response(response.code, body)))
        }
    }

    override suspend fun receive(): Frame = frames.receive().getOrThrow()

    override suspend fun close() {
        closing = true
        webSocket?.close(NORMAL_CLOSURE, null)
    }

    override fun release() {
        if (!closing) webSocket?.cancel()
    }
}

/** a failure to read a response or a caller's file, which [storing] passes on as it is */
internal class ReadFailure(cause: IOException) : IOException(cause.toString(), cause)

/** [source], whose failures are [ReadFailure]s */
private class ReadFailing(source: Source) : ForwardingSource(source) {
    override fun read(sink: Buffer, byteCount: Long): Long = try {
        super.read(sink, byteCount)
    } catch (error: IOException) {
        throw ReadFailure(error)
    }
}

/** [source], a stored blob, whose failures are the store's */
internal class StoreReading(source: Source) : ForwardingSource(source) {
    override fun read(sink: Buffer, byteCount: Long): Long = storing { super.read(sink, byteCount) }
}

/** runs [work], a call to the blob store, with what it throws as a [StoreException], but an [UnavailableException] */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> storing(work: () -> T): T = try {
    work()
} catch (canceled: CancellationException) {
    throw canceled
} catch (passed: ReadFailure) {
    throw passed
} catch (missing: UnavailableException) {
    throw missing
} catch (failure: StoreException) {
    throw failure
} catch (error: Exception) {
    throw StoreException.carrying(error)
}
