package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.FileHash
import java.io.IOException
import kotlin.time.Duration

/** An http method the core uses. */
public enum class Method {
    /** A read. */
    GET,

    /** A write that makes something. */
    POST,

    /** A write to a place. */
    PUT,
}

/** One header of a request. */
public data class Header(
    /** The header's name. */
    public val name: String,
    /** The header's value. */
    public val value: String,
)

/** A request the core asks the platform to make. */
public class Request(
    /** The method. */
    public val method: Method,
    /** The url. */
    public val url: String,
    /** The headers, in order. */
    public val headers: List<Header>,
    /** The body, if any. */
    public val body: ByteArray?,
    /** Whether sending it twice is harmless, so it may be retried after no answer, a 5xx or a 429. */
    public val retryable: Boolean,
    /** Whether only the status is read, so the body of the answer may be dropped. */
    public val statusOnly: Boolean,
) {
    /** The value of the first header named [name], ignoring case, if any. */
    public fun header(name: String): String? = headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value

    override fun toString(): String = "Request($method $url)"
}

/** The server's answer to a request. */
public class Response(
    /** The http status. */
    public val status: Int,
    /** The body. */
    public val body: ByteArray,
    /**
     * The SHA-256 of [body], 32 bytes, when the platform hashed it as it arrived; when null the
     * core hashes the body itself.
     */
    public val sha256: ByteArray? = null,
) {
    /** Whether the status is 2xx. */
    public val isSuccess: Boolean get() = status in SUCCESS

    override fun toString(): String = "Response($status, ${body.size} bytes)"

    private companion object {
        val SUCCESS = 200..299
    }
}

/** The SHA-256, crc32c and length of a body, which an upload names. */
public data class BodyHashes(
    /** The SHA-256. */
    public val sha256: FileHash,
    /** The crc32c. */
    public val crc32c: UInt,
    /** The length in bytes. */
    public val size: Long,
)

/** A pdf or epub a caller hands in to upload. */
public sealed interface Body {
    /** Its hashes, when computed earlier, which spares the platform reading it to hash it. */
    public val hashes: BodyHashes?

    /** The file at [path], which the platform reads to hash and to send. */
    public data class File(public val path: String, override val hashes: BodyHashes? = null) : Body

    /** [bytes] in memory. */
    public class Bytes(public val bytes: ByteArray, override val hashes: BodyHashes? = null) : Body {
        override fun toString(): String = "Bytes(${bytes.size} bytes)"
    }
}

/** A body for the platform to hash or send. */
public sealed interface BodySource {
    /** The blob the platform's store holds under [hash]. */
    public data class Stored(public val hash: FileHash) : BodySource

    /** A [body] the caller handed in. */
    public data class Given(public val body: Body) : BodySource
}

/** What a [Platform.download] did. */
public sealed interface Downloaded {
    /** The body was stored under [sha256], the SHA-256 of the [size] bytes read. */
    public data class Stored(public val sha256: FileHash, public val size: Long) : Downloaded

    /** The server answered outside 2xx with [response] and nothing was stored. */
    public data class Refused(public val response: Response) : Downloaded
}

/** One blob: [bytes] and [hash], their SHA-256. */
public class Blob(
    /** The SHA-256 of [bytes]. */
    public val hash: FileHash,
    /** The bytes. */
    public val bytes: ByteArray,
) {
    override fun toString(): String = "Blob($hash, ${bytes.size} bytes)"
}

/** A library's saved state: the last [snapshot] and the [records] added after it, in order. */
public class SavedState(
    /** The last snapshot, if one was stored. */
    public val snapshot: ByteArray?,
    /** The records added after it, in order. */
    public val records: List<ByteArray>,
)

/** One message from a notification socket. */
public sealed interface Frame {
    /** A text message. */
    public data class Text(public val text: String) : Frame

    /** A binary message. */
    public class Binary(public val bytes: ByteArray) : Frame

    /** The socket closed in an orderly way. */
    public data object Closed : Frame
}

/** What opening a socket came to. */
public sealed interface Handshake {
    /** The server upgraded the connection to [socket]. */
    public class Open(public val socket: Socket) : Handshake

    /** The server answered the upgrade with an ordinary [response]. */
    public class Refused(public val response: Response) : Handshake
}

/**
 * A failure of the platform: a request or a socket got no answer.
 *
 * Any other exception a platform throws is taken for one of these too, by its text, except
 * one from its [Store] or [StateStore], which is a [StoreException], and an
 * [UnavailableException] from [Platform.upload] or [Platform.hash].
 */
public class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * A failure of the platform's blob store or state store, such as a full disk, which the core
 * reports as [cc.hafa.rmapikt.AccountException.Store] rather than as no answer.
 */
public class StoreException private constructor(
    message: String,
    cause: Throwable?,
    internal val thrown: Throwable?,
) : IOException(message, cause) {
    /** A store failure for [message], caused by [cause]. */
    public constructor(message: String, cause: Throwable? = null) : this(message, cause, null)

    internal companion object {
        /** [error], which a store threw, carried as a store failure that gives it back as itself */
        fun carrying(error: Throwable): StoreException = StoreException(error.toString(), error, error)
    }
}

/**
 * What [Platform.upload] or [Platform.hash] throws when the store does not hold the
 * [BodySource.Stored] blob [hash]: no failure of the store, so never a [StoreException] and
 * never what [cc.hafa.rmapikt.RmapiException.storeError] returns.
 */
public class UnavailableException(public val hash: FileHash) : Exception("the store does not hold blob $hash")

/** An open websocket. */
public interface Socket {
    /** The next message, waiting for one. */
    public suspend fun receive(): Frame

    /** Closes the socket with an orderly handshake. */
    public suspend fun close()

    /** Drops the socket at once, if [close] has not been called; the core calls it when it lets go of the socket. */
    public fun release()
}

/**
 * Where a platform keeps blobs, by their SHA-256: document bodies, and the files a library
 * works on.
 *
 * A put must be atomic, since a truncated blob at a content address reads as valid forever.
 */
public interface Store {
    /** Whether each blob is held, in the order asked, without reading any. */
    public suspend fun has(hashes: List<FileHash>): List<Boolean>

    /** The blob, if it is held. */
    public suspend fun get(hash: FileHash): ByteArray?

    /** Stores each blob under its hash, atomically. */
    public suspend fun put(blobs: List<Blob>)

    /** Deletes every blob [keep] does not name. */
    public suspend fun retain(keep: Set<FileHash>)
}

/**
 * Where a library saves its state: a snapshot, and the records added after it.
 *
 * Every call must be whole or not at all, and [load] must give back what was saved, in order.
 */
public interface StateStore {
    /** Adds [records] after those held. */
    public suspend fun append(records: List<ByteArray>)

    /** Replaces everything held with [snapshot] and no records. */
    public suspend fun replace(snapshot: ByteArray)

    /** Everything held. */
    public suspend fun load(): SavedState

    /** Drops everything held. */
    public suspend fun clear()
}

/**
 * Everything the core needs from its host: requests, hashes, a blob store, a state store,
 * websockets and a timer.
 *
 * [OkHttpPlatform] is the one to use; implement this to replace a part of it, as a test
 * does to stand in for the account. A call throws [TransportException], or any exception,
 * when it gets no answer.
 */
public interface Platform {
    /** The blob store. */
    public val store: Store

    /** The store of a library's saved state. */
    public val state: StateStore

    /** The most requests in one [sendMany], and blobs in one [Store.has] or [Store.put]. */
    public val maxBatch: Int

    /**
     * Makes every request and answers each, in order: a response for any status, or a
     * failure when it got no answer.
     */
    public suspend fun sendMany(requests: List<Request>): List<Result<Response>>

    /** Sends [source] as the body of [request], throwing [UnavailableException] for a stored one the store lacks. */
    public suspend fun upload(request: Request, source: BodySource): Response

    /**
     * Makes the `GET` [request] and stores the body under its SHA-256, whole or not at all,
     * calling [received] with the bytes that have arrived so far as they do, from 0 again if it
     * starts over. Cancelling the call stops the download where it is, storing nothing.
     */
    public suspend fun download(request: Request, received: (bytes: Long) -> Unit): Downloaded

    /** The hashes of [source], throwing [UnavailableException] for a stored one the store lacks. */
    public suspend fun hash(source: BodySource): BodyHashes

    /** Stores [body] under its SHA-256, whole or not at all, and gives its hashes. */
    public suspend fun keep(body: Body): BodyHashes

    /** Opens a websocket with [request]. */
    public suspend fun connect(request: Request): Handshake

    /** Finishes after [duration]. */
    public suspend fun sleep(duration: Duration)

    /**
     * Runs [block] with a source naming [body] that this platform sends from where it is while
     * [block] runs, so its bytes never cross into the core, hashing them unless [body] has its
     * hashes, or with null where it cannot, and the bytes are copied into the core instead. A
     * platform that delegates to another with `by` keeps the other's.
     */
    public suspend fun <T> lending(body: Body.Bytes, block: suspend (BodySource?) -> T): T = block(null)
}
