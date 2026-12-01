package cc.hafa.rmapikt.bench

import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.SessionToken
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val NANOS_PER_SECOND = 1e9
private const val NANOS_PER_MILLI = 1_000_000L
private const val JITTER_BITS = 53
private const val HTTP_OK = 200
private val serials = AtomicInteger()

/** what the calling thread has used so far, as the runtime reads it */
class ThreadMeters(
    /** the processor time the calling thread has used, in nanoseconds */
    val cpuNanos: () -> Long,
    /** the bytes the calling thread has allocated on the Java heap, or 0 where the runtime cannot say */
    val allocatedBytes: () -> Long,
)

/** what the cloud took to answer, summed over its requests */
data class CloudShare(
    /** how long at least one request was being answered, in nanoseconds */
    val wallNanos: Long,
    /** the processor time answering used on every thread, in nanoseconds */
    val cpuNanos: Long,
    /** the bytes answering allocated on the Java heap */
    val allocatedBytes: Long,
) {
    /** what the cloud took since [earlier] */
    operator fun minus(earlier: CloudShare): CloudShare = CloudShare(
        wallNanos - earlier.wallNanos,
        cpuNanos - earlier.cpuNanos,
        allocatedBytes - earlier.allocatedBytes,
    )
}

/**
 * What every [BenchCloud] has taken to answer, which the benchmarks take off their figures so
 * that they measure rmapi alone.
 *
 * The processor time and allocation are each request's own, read off the thread that answered
 * it with [meters]. The wall time is how long at least one request was being answered: the
 * client waits on the cloud then, though its other threads may still be working.
 */
object CloudCost {
    /** how the calling thread's use is read; nothing is counted until it is set */
    @Volatile
    var meters: ThreadMeters = ThreadMeters({ 0L }, { 0L })

    private val lock = Any()
    private var answering = 0
    private var since = 0L
    private var wallNanos = 0L
    private val cpuNanos = AtomicLong()
    private val allocatedBytes = AtomicLong()

    /** runs [answer], counting what it takes as the cloud's */
    fun <T> answering(answer: () -> T): T {
        val meters = meters
        val allocated = meters.allocatedBytes()
        val cpu = meters.cpuNanos()
        synchronized(lock) {
            if (answering++ == 0) since = System.nanoTime()
        }
        try {
            return answer()
        } finally {
            synchronized(lock) {
                if (--answering == 0) wallNanos += System.nanoTime() - since
            }
            cpuNanos.addAndGet(meters.cpuNanos() - cpu)
            allocatedBytes.addAndGet(meters.allocatedBytes() - allocated)
        }
    }

    /** what the cloud has taken so far */
    fun read(): CloudShare {
        val wall = synchronized(lock) { wallNanos + if (answering > 0) System.nanoTime() - since else 0L }
        return CloudShare(wall, cpuNanos.get(), allocatedBytes.get())
    }
}

/**
 * The blobs every [BenchCloud] has answered a read of, so that a read asked for again is
 * answered from here, in Kotlin, rather than across to the Rust cloud: a blob's bytes are
 * named by its hash and never change. A benchmark that reads only times turns it on; one that
 * reads memory leaves it off, or [clear]s it first, since what it keeps is on the Java heap.
 */
object RememberedReads {
    /** whether reads are kept and answered from here (default: false) */
    @Volatile
    var remember: Boolean = false

    private val kept = ConcurrentHashMap<String, ByteArray>()

    internal operator fun get(key: String): ByteArray? = if (remember) kept[key] else null

    internal operator fun set(key: String, bytes: ByteArray) {
        if (remember) kept[key] = bytes
    }

    /** forgets every blob larger than [bytes] */
    fun forgetOver(bytes: Long) {
        kept.values.removeIf { it.size > bytes }
    }

    /** forgets every blob */
    fun clear(): Unit = kept.clear()
}

/** more than any network modeled here lets through at once, so the network's own limit is the one that binds */
private const val CLIENT_REQUESTS = 64

/**
 * How long the network between a client and the cloud takes: a round trip of [roundTripMillis]
 * give or take the share [jitter], [bytesPerSecond] of bandwidth for a body either way, and
 * [inFlight] requests under way at once, the rest waiting their turn.
 */
class Network(
    val roundTripMillis: Double,
    val jitter: Double,
    val bytesPerSecond: Long,
    val inFlight: Int,
) {
    private val slots = Semaphore(inFlight, true)
    private val state = AtomicLong(0x9e3779b97f4a7c15uL.toLong())

    /** one round trip, jittered, in nanoseconds */
    fun roundTripNanos(): Long {
        val drawn = state.updateAndGet { held ->
            var next = held
            next = next xor (next shl 13)
            next = next xor (next ushr 7)
            next xor (next shl 17)
        }
        val unit = (drawn ushr (Long.SIZE_BITS - JITTER_BITS)).toDouble() / (1L shl JITTER_BITS)
        return (roundTripMillis * NANOS_PER_MILLI * (1 + jitter * (2 * unit - 1))).toLong()
    }

    /** waits out one request carrying [bytes] of body, once one of the slots is free */
    fun carry(bytes: Long) {
        slots.acquire()
        try {
            val nanos = roundTripNanos() + (bytes * NANOS_PER_SECOND / bytesPerSecond).toLong()
            Thread.sleep(nanos / NANOS_PER_MILLI, (nanos % NANOS_PER_MILLI).toInt())
        } finally {
            slots.release()
        }
    }

    companion object {
        /** the `network` of `bench/network.json`, whose operations every client's network benchmark runs */
        fun of(shared: String): Network {
            val network = Json.parseToJsonElement(shared).jsonObject.getValue("network").jsonObject
            return Network(
                roundTripMillis = network.getValue("round_trip_ms").jsonPrimitive.double,
                jitter = network.getValue("jitter").jsonPrimitive.double,
                bytesPerSecond = network.getValue("bytes_per_second").jsonPrimitive.long,
                inFlight = network.getValue("in_flight").jsonPrimitive.int,
            )
        }
    }
}

/**
 * The Rust core's in-memory account with its checks off, seeded with its sample account of
 * [items] items, whose notebooks draw their pages from [pages] in turn, as every client's
 * benchmarks seed it: a tenth folders, half pdfs, the rest notebooks of one to three pages.
 * A request takes next to nothing, or what [network] takes; what the account takes to answer
 * it is counted in [CloudCost], and a blob read again may be answered from [RememberedReads].
 */
class BenchCloud(items: Int, pages: List<ByteArray>, @Volatile var network: Network? = null) : AutoCloseable {
    /** the account, to read back and count the requests of */
    val cloud: FakeCloud = FakeCloud(checks = false).also { it.seed { sampleAccount(items, pages) } }

    /** client options pointing every host at the account */
    val options: ClientOptions = cloud.options()

    private val blobs = "${options.rawHost}/sync/v3/files/"

    /** what tells this account's blobs apart from another's in [RememberedReads] */
    private val serial = serials.incrementAndGet()

    /** the requests answered from [RememberedReads] since the count last started */
    private val remembered = AtomicInteger()

    /** a session the account takes */
    val session: SessionToken = cloud.newSession()

    /** called on every request, for sampling memory while a client works */
    @Volatile
    var onRequest: () -> Unit = {}

    /**
     * a client whose every request the account answers, after what [network] takes, with a
     * dispatcher of its own to shut down
     */
    fun httpClient(): OkHttpClient = cloud.httpClient.newBuilder().apply {
        dispatcher(
            Dispatcher().apply {
                maxRequests = CLIENT_REQUESTS
                maxRequestsPerHost = CLIENT_REQUESTS
            },
        )
        interceptors().add(
            0,
            Interceptor { chain ->
                onRequest()
                val sent = chain.request().body?.contentLength()?.coerceAtLeast(0) ?: 0
                val response = CloudCost.answering { answer(chain) }
                network?.carry(sent + response.body.contentLength().coerceAtLeast(0))
                response
            },
        )
    }.build()

    private fun answer(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val key = if (request.method == "GET" && url.startsWith(blobs)) "$serial $url" else null
        val kept = key?.let { RememberedReads[it] }
        return if (kept != null) {
            remembered.incrementAndGet()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(HTTP_OK)
                .message("")
                .body(kept.toResponseBody())
                .build()
        } else {
            val response = chain.proceed(request)
            if (key != null && response.code == HTTP_OK && RememberedReads.remember) {
                val bytes = response.body.bytes()
                RememberedReads[key] = bytes
                response.newBuilder().body(bytes.toResponseBody()).build()
            } else {
                response
            }
        }
    }

    /** how many requests the account has been sent since it was seeded or last [resetRequests] */
    val requests: Int get() = cloud.traffic().requests + remembered.get()

    /** starts the count of [requests] again from none */
    fun resetRequests() {
        cloud.resetTraffic()
        remembered.set(0)
    }

    /** forgets every blob larger than [bytes], so a benchmark's large uploads are not kept */
    fun forgetBlobsOver(bytes: Long) {
        cloud.forgetBlobsOver(bytes)
        RememberedReads.forgetOver(bytes)
    }

    override fun close(): Unit = cloud.close()
}
