@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.bench

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.Destination
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.Notification
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.platform.Blob
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.BodyHashes
import cc.hafa.rmapikt.platform.BodySource
import cc.hafa.rmapikt.platform.Downloaded
import cc.hafa.rmapikt.platform.Frame
import cc.hafa.rmapikt.platform.Handshake
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.Request
import cc.hafa.rmapikt.platform.Response
import cc.hafa.rmapikt.platform.Socket
import cc.hafa.rmapikt.platform.StateStore
import cc.hafa.rmapikt.platform.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

private const val MEGABYTE = 1024 * 1024
private const val NANOS_PER_MILLI = 1e6
private const val WRITE_AFTER_MILLIS = 500L
private const val TIMED_RUNS = 3

/** the largest listing also timed as a call for each item, which shows the batching as well as a larger one */
private const val FAN_OUT_MOST = 1400

/** every call the core makes into Kotlin, by the method it calls */
class Crossings {
    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    /** one more call of [method] */
    fun count(method: String) {
        counts.computeIfAbsent(method) { AtomicInteger() }.incrementAndGet()
    }

    /** the counts so far, by method in name order, and starts again from nothing */
    fun take(): Map<String, Int> {
        val taken = counts.entries.associate { (method, count) -> method to count.get() }.toSortedMap()
        counts.clear()
        return taken
    }
}

private class CountingStore(private val base: Store, private val crossings: Crossings) : Store {
    override suspend fun has(hashes: List<FileHash>): List<Boolean> {
        crossings.count("store.has")
        return base.has(hashes)
    }

    override suspend fun get(hash: FileHash): ByteArray? {
        crossings.count("store.get")
        return base.get(hash)
    }

    override suspend fun put(blobs: List<Blob>) {
        crossings.count("store.put")
        base.put(blobs)
    }

    override suspend fun retain(keep: Set<FileHash>) {
        crossings.count("store.retain")
        base.retain(keep)
    }
}

/**
 * The fake cloud's platform with every call into it counted, its sockets opened after a round
 * trip and each frame arriving half of one late.
 */
class CountingPlatform(
    private val base: Platform,
    val cloud: BenchCloud,
    val crossings: Crossings = Crossings(),
) : Platform {
    override suspend fun <T> lending(bytes: ByteArray, block: suspend (BodySource?) -> T): T =
        base.lending(bytes, block)

    override val store: Store = CountingStore(base.store, crossings)

    override val state: StateStore get() = base.state

    override val maxBatch: Int get() = base.maxBatch

    override suspend fun sendMany(requests: List<Request>): List<Result<Response>> {
        crossings.count("sendMany")
        return base.sendMany(requests)
    }

    override suspend fun upload(request: Request, source: BodySource): Response {
        crossings.count("upload")
        return base.upload(request, source)
    }

    override suspend fun download(request: Request, received: (bytes: Long) -> Unit): Downloaded {
        crossings.count("download")
        return base.download(request, received)
    }

    override suspend fun hash(source: BodySource): BodyHashes {
        crossings.count("hashes")
        return base.hash(source)
    }

    override suspend fun keep(body: Body): BodyHashes {
        crossings.count("keep")
        return base.keep(body)
    }

    override suspend fun connect(request: Request): Handshake {
        crossings.count("connect")
        cloud.network?.let { delay(it.roundTripNanos() / NANOS_PER_MILLI.toLong()) }
        return when (val handshake = base.connect(request)) {
            is Handshake.Open -> Handshake.Open(LateSocket(handshake.socket, cloud, crossings))
            is Handshake.Refused -> handshake
        }
    }

    override suspend fun sleep(duration: Duration) {
        crossings.count("sleep")
        base.sleep(duration)
    }
}

/** a socket whose every call is counted, and whose frames arrive half a round trip late */
private class LateSocket(private val base: Socket, private val cloud: BenchCloud, private val crossings: Crossings) :
    Socket {
    override suspend fun receive(): Frame {
        crossings.count("socket.receive")
        val frame = base.receive()
        cloud.network?.let { delay(it.roundTripNanos() / 2 / NANOS_PER_MILLI.toLong()) }
        return frame
    }

    override suspend fun close() {
        crossings.count("socket.hangUp")
        base.close()
    }

    override fun release() {
        crossings.count("socket.release")
        base.release()
    }
}

/** the shipped platform over the bench's cloud, counting its crossings */
fun countingPlatform(cloud: BenchCloud, crossings: Crossings = Crossings()): CountingPlatform {
    val shipped = object : Platform by OkHttpPlatform(MemoryBlobStore(), CopiedState(), cloud.httpClient()) {
        override suspend fun connect(request: Request): Handshake = CloudCost.answering { cloud.cloud.connect(request) }
    }
    return CountingPlatform(shipped, cloud, crossings)
}

/** a client of the bench's cloud over [platform] */
fun benchClient(platform: CountingPlatform): Client =
    Client.fromSession(platform.cloud.session, platform, platform.cloud.options)

/**
 * One operation of `bench/network.json`, by its [name], or a variant of one, which sends the
 * same requests in another way: what a run needs made first, untimed, and the run itself.
 */
private class NetScenario(
    val name: String,
    val items: Int,
    /** the requests it must send */
    val requests: Int,
    val prepare: suspend (BenchCloud) -> Any?,
    val run: suspend (CountingPlatform, Any?) -> Unit,
    val finish: (BenchCloud, Any?) -> Unit = { _, _ -> },
)

/** the operation [operation] of `bench/network.json` names, and its variants */
@Suppress("LongMethod", "CyclomaticComplexMethod")
private fun scenariosOf(operation: JsonObject): List<NetScenario> {
    val name = operation.getValue("name").jsonPrimitive.content
    val items = operation.getValue("items").jsonPrimitive.int
    val requests = operation.getValue("requests").jsonPrimitive.int
    fun scenario(
        suffix: String = "",
        prepare: suspend (BenchCloud) -> Any? = {},
        finish: (BenchCloud, Any?) -> Unit = { _, _ -> },
        run: suspend (CountingPlatform, Any?) -> Unit,
    ) = NetScenario(name + suffix, items, requests, prepare, run, finish)
    return when (val run = operation.getValue("run").jsonPrimitive.content) {
        "list" -> listOfNotNull(
            scenario { platform, _ ->
                val listed = benchClient(platform).listItems().items.size
                check(listed == items) { "listed $listed of $items" }
            },
            // Each call is a future of its own to the core, which batches only what one future
            // asks for, so these share a batch by luck.
            scenario(", a call for each") { platform, _ ->
                val api = benchClient(platform)
                coroutineScope { api.listRefs().map { ref -> async { api.metadata(ref) } }.awaitAll() }
            }.takeIf { items <= FAN_OUT_MOST },
        )
        "put" -> {
            val bytes = operation.getValue("megabytes").jsonPrimitive.int * MEGABYTE
            val forget = { cloud: BenchCloud, _: Any? -> cloud.forgetBlobsOver(MEGABYTE.toLong()) }
            listOf(
                scenario(prepare = { pdfBytes(bytes) }, finish = forget) { platform, pdf ->
                    val body = DocumentBody.Given(Body.Bytes(pdf as ByteArray), BodyKind.PDF)
                    benchClient(platform).createDocument("big", body)
                },
                scenario(
                    " from a file",
                    prepare = { File.createTempFile("bench", ".pdf").also { it.writeBytes(pdfBytes(bytes)) } },
                    finish = { cloud, pdf ->
                        forget(cloud, pdf)
                        (pdf as File).delete()
                    },
                ) { platform, pdf ->
                    val body = DocumentBody.Given(Body.File((pdf as File).path), BodyKind.PDF)
                    benchClient(platform).createDocument("big", body)
                },
            )
        }
        "first_sync" -> listOf(
            scenario { platform, _ ->
                Library.load(benchClient(platform)).let {
                    it.sync()
                    it.save()
                }
            },
        )
        "renames" -> {
            val renames = operation.getValue("renames").jsonPrimitive.int
            listOf(
                scenario(
                    prepare = { cloud ->
                        val platform = countingPlatform(cloud)
                        SyncedOver(platform, Library.load(benchClient(platform)).also { it.sync() })
                    },
                ) { _, state ->
                    val library = (state as SyncedOver).library
                    library.entries().take(renames).forEach { it.rename("renamed ${it.name}") }
                    library.sync()
                    library.save()
                },
            )
        }
        "notification" -> listOf(
            scenario(prepare = { cloud -> benchClient(countingPlatform(cloud)) }) { platform, writer ->
                val listener = benchClient(platform)
                coroutineScope {
                    val heard = async { listener.notifications().filterIsInstance<Notification.Synced>().first() }
                    // after the socket is open, as a write from another device would come
                    delay(WRITE_AFTER_MILLIS)
                    (writer as Client).createFolder("new", Destination.Root)
                    heard.await()
                    listener.refresh()
                    listener.listRefs()
                }
            },
        )
        else -> error("bench/network.json names an operation of no known kind: $run")
    }
}

/** a library that has synced, opened over a platform whose counts start again before the run */
private class SyncedOver(val platform: CountingPlatform, val library: Library)

/** one run's figures */
private class Figures(val crossings: Map<String, Int>, val requests: Int, val wallMillis: Double, val cpuMillis: Double)

private fun measure(
    scenario: NetScenario,
    pages: List<ByteArray>,
    network: Network?,
    cpuNanos: () -> Long,
): Figures = BenchCloud(scenario.items, pages).use { cloud ->
    runBlocking(Dispatchers.Default) {
        val state = scenario.prepare(cloud)
        val platform = (state as? SyncedOver)?.platform ?: countingPlatform(cloud)
        platform.crossings.take()
        cloud.resetRequests()
        cloud.network = network
        val answered = CloudCost.read()
        val cpu = cpuNanos()
        val start = System.nanoTime()
        scenario.run(platform, state)
        val elapsed = System.nanoTime() - start
        val used = cpuNanos() - cpu
        val cloudShare = CloudCost.read() - answered
        val wall = (elapsed - cloudShare.wallNanos) / NANOS_PER_MILLI
        val cpuMillis = (used - cloudShare.cpuNanos) / NANOS_PER_MILLI
        cloud.network = null
        val figures = Figures(platform.crossings.take(), cloud.requests, wall, cpuMillis)
        scenario.finish(cloud, state)
        figures
    }
}

private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

/** what [runNetwork] measured: a line of json for each scenario, and each request count that differs */
class NetResults(val lines: List<String>, val differing: List<String>)

/**
 * Runs each operation of [shared], the text of `bench/network.json`, and the variants of each,
 * whose name starts with [prefix], over the network it describes, once without a network to warm
 * up and then timed, and returns a line of json for each: the calls the core made into Kotlin, by
 * method and in all, the requests that went out, and the wall and processor time each run took,
 * less what the cloud took to answer ([CloudCost]). [NetResults.differing] names each run that
 * sent another number of requests than the operation says.
 */
@Suppress("LongParameterList")
fun runNetwork(
    platformName: String,
    shared: String,
    pages: List<ByteArray>,
    prefix: String,
    cpuNanos: () -> Long,
    log: (String) -> Unit = {},
): NetResults {
    val network = Network.of(shared)
    val operations = Json.parseToJsonElement(shared).jsonObject.getValue("operations").jsonArray
    val differing = mutableListOf<String>()
    val chosen = operations.flatMap { scenariosOf(it.jsonObject) }.filter { it.name.startsWith(prefix) }
    val lines = chosen.map { scenario ->
        val runs = listOf(measure(scenario, pages, null, cpuNanos)) +
            (0 until TIMED_RUNS).map { measure(scenario, pages, network, cpuNanos) }
        runs.map { it.requests }.distinct().filter { it != scenario.requests }.forEach { sent ->
            differing += "${scenario.name}: $sent requests, bench/network.json says ${scenario.requests}"
        }
        val timed = runs.drop(1)
        val last = timed.last()
        val byMethod = last.crossings.entries.joinToString(",", "{", "}") { (method, count) -> "\"$method\":$count" }
        val line = "{\"platform\":\"$platformName\",\"scenario\":\"${scenario.name}\"," +
            "\"crossings\":${last.crossings.values.sum()},\"crossings_by_method\":$byMethod," +
            "\"requests\":${last.requests}," +
            "\"wall_ms\":${timed.map { it.wallMillis }},\"median_wall_ms\":${median(timed.map { it.wallMillis })}," +
            "\"cpu_ms\":${timed.map { it.cpuMillis }},\"median_cpu_ms\":${median(timed.map { it.cpuMillis })}}"
        log(line)
        line
    }
    return NetResults(lines, differing)
}
