@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.bench

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.platform.Body
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.SavedState
import cc.hafa.rmapikt.platform.StateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

private const val LISTING_SMALL = 1400
private const val LISTING_LARGE = 5000
private const val RENAMES = 100
private const val RENAME_STRIDE = 7
private const val OFFLINE_EDITS = 1000
private const val MEGABYTE = 1024 * 1024
private const val SAMPLE_MILLIS = 1L
private const val NANOS_PER_MILLI = 1e6
private const val P10 = 0.1
private const val P90 = 0.9

/** what the runtime offers for memory */
interface MemoryProbe {
    /** collects garbage as far as the runtime allows */
    fun gc()

    /** the runtime's memory figures, in bytes, by name */
    fun read(): Map<String, Long>
}

/** where the scenarios run: its name, how to read its memory, and the real pages */
data class Platform(val name: String, val probe: MemoryProbe, val pages: List<BenchPage>)

/** a real page, by the path it was read from */
class BenchPage(val name: String, val bytes: ByteArray)

/** a state store holding a copy of [saved], so each run of a scenario starts from the same state */
class CopiedState(saved: SavedState = SavedState(null, emptyList())) : StateStore {
    private val lock = Mutex()
    private var snapshot: ByteArray? = saved.snapshot
    private val records = ArrayList(saved.records)

    override suspend fun append(records: List<ByteArray>): Unit = lock.withLock { this.records.addAll(records) }

    override suspend fun replace(snapshot: ByteArray): Unit = lock.withLock {
        this.snapshot = snapshot
        records.clear()
    }

    override suspend fun load(): SavedState = lock.withLock { SavedState(snapshot, records.toList()) }

    override suspend fun clear(): Unit = lock.withLock {
        snapshot = null
        records.clear()
    }
}

/** a client over the cloud with its own http client, which [close] lets go of */
class BenchClient(cloud: BenchCloud, state: StateStore = CopiedState(), blobs: MemoryBlobStore = MemoryBlobStore()) :
    AutoCloseable {
    private val http: OkHttpClient = cloud.httpClient()

    /** the client */
    val api: Client = Client.fromSession(cloud.session, OkHttpPlatform(blobs, state, http), cloud.options)

    override fun close() {
        http.dispatcher.executorService.shutdown()
    }
}

/** what a scenario runs with */
class Context(val pages: List<BenchPage>)

/** one scenario: what it needs set up, and one repetition of it */
class Scenario(
    val warmup: Int,
    val repeat: Int,
    val setup: suspend (Context) -> Any,
    /** untimed, before each repetition; its result is what [run] gets */
    val prepare: suspend (Context, Any, Int) -> Any = { _, state, _ -> state },
    /** one timed repetition; what it returns is held for the steady-state memory */
    val run: suspend (Context, Any, Int) -> Any,
)

private fun account(context: Context, items: Int) = BenchCloud(items, context.pages.map { it.bytes })

private fun codec(step: String, largest: Boolean) = Scenario(
    warmup = 20,
    repeat = 30,
    setup = { context ->
        val pages = if (largest) context.pages.sortedByDescending { it.bytes.size }.take(3) else context.pages
        pages.map { it.bytes }
    },
    run = { _, state, _ ->
        @Suppress("UNCHECKED_CAST")
        (state as List<ByteArray>).map { bytes ->
            when (step) {
                "parse" -> Page.read(bytes)
                "resolve" -> Page.read(bytes).changesSince()
                else -> Page.read(bytes).toBytes()
            }
        }
    },
)

/** every item's `.metadata`, and `.content` too if [withContent], with each name read */
private suspend fun readAll(client: Client, withContent: Boolean): List<Any> {
    val listing = if (withContent) client.listItemsWithContent() else client.listItems()
    check(listing.unreadable.isEmpty()) { "${listing.unreadable.size} items were unreadable" }
    check(listing.items.all { it.metadata.name.isNotEmpty() }) { "an item has no name" }
    return listing.items
}

private class Warm(val cloud: BenchCloud, val client: BenchClient?)

private fun listing(items: Int, withContent: Boolean, warm: Boolean) = Scenario(
    warmup = if (items > LISTING_SMALL) 2 else 5,
    repeat = if (items > LISTING_SMALL) 5 else 10,
    setup = { context ->
        val cloud = account(context, items)
        val client = if (warm) BenchClient(cloud).also { readAll(it.api, withContent) } else null
        Warm(cloud, client)
    },
    run = { _, state, _ ->
        val (cloud, client) = (state as Warm).let { it.cloud to it.client }
        if (client != null) {
            readAll(client.api, withContent)
        } else {
            BenchClient(cloud).use { readAll(it.api, withContent) }
        }
    },
)

private val renames = Scenario(
    warmup = 2,
    repeat = 7,
    setup = { context -> account(context, LISTING_SMALL) },
    run = { _, state, iteration ->
        BenchClient(state as BenchCloud).use { client ->
            val refs = client.api.listRefs()
            (0 until RENAMES).mapNotNull { index ->
                refs.getOrNull(index * RENAME_STRIDE)?.let { client.api.rename(it, "renamed $iteration $index") }
            }
        }
    },
)

/** deterministic bytes that do not compress, starting like a pdf */
fun pdfBytes(size: Int): ByteArray {
    val bytes = ByteArray(size)
    var state = 0x9e3779b9.toInt()
    for (index in 0 until size) {
        state = state xor (state shl 13)
        state = state xor (state ushr 17)
        state = state xor (state shl 5)
        bytes[index] = state.toByte()
    }
    "%PDF-1.4\n".toByteArray().copyInto(bytes)
    return bytes
}

private class Upload(val cloud: BenchCloud, val bytes: ByteArray)

private fun putPdf(megabytes: Int) = Scenario(
    warmup = 2,
    repeat = if (megabytes > 10) 5 else 10,
    setup = { context -> Upload(account(context, LISTING_SMALL), pdfBytes(megabytes * MEGABYTE)) },
    run = { _, state, iteration ->
        val upload = state as Upload
        BenchClient(upload.cloud).use {
            it.api.createDocument("big $iteration", DocumentBody.Given(Body.Bytes(upload.bytes), BodyKind.PDF))
        }.also { upload.cloud.forgetBlobsOver(MEGABYTE.toLong()) }
    },
)

/** a library loaded over the cloud from [state], with the client it runs on */
private class Opened(val client: BenchClient, val library: Library)

private suspend fun open(cloud: BenchCloud, state: StateStore, blobs: MemoryBlobStore = MemoryBlobStore()): Opened {
    val client = BenchClient(cloud, state, blobs)
    return Opened(client, Library.load(client.api))
}

private class Synced(
    val cloud: BenchCloud,
    val blobs: MemoryBlobStore,
    val opened: Opened,
    val saved: SavedState,
)

private suspend fun synced(context: Context): Synced {
    val cloud = account(context, LISTING_SMALL)
    val blobs = MemoryBlobStore()
    val state = CopiedState()
    val opened = open(cloud, state, blobs)
    opened.library.sync()
    opened.library.save()
    return Synced(cloud, blobs, opened, state.load())
}

/** renames [OFFLINE_EDITS] items one at a time, saving after each as an app would */
private suspend fun offlineEdits(library: Library, iteration: Int) {
    val entries = library.entries()
    for (index in 0 until OFFLINE_EDITS) {
        entries[index % entries.size].rename("offline $iteration $index")
        library.save()
    }
}

private val firstSync = Scenario(
    warmup = 2,
    repeat = 5,
    setup = { context -> account(context, LISTING_SMALL) },
    run = { _, state, _ ->
        open(state as BenchCloud, CopiedState()).also {
            it.library.sync()
            it.library.save()
            it.client.close()
        }
    },
)

private val idleSync = Scenario(
    warmup = 2,
    repeat = 10,
    setup = ::synced,
    run = { _, state, _ ->
        (state as Synced).opened.library.let {
            it.sync()
            it.save()
        }
    },
)

private val edits = Scenario(
    warmup = 1,
    repeat = 5,
    setup = ::synced,
    // a library of its own each time, so edits do not pile up across runs
    prepare = { _, state, _ -> (state as Synced).let { open(it.cloud, CopiedState(it.saved), it.blobs) } },
    run = { _, opened, iteration ->
        (opened as Opened).let {
            offlineEdits(it.library, iteration)
            it.client.close()
        }
    },
)

private val reopen = Scenario(
    warmup = 2,
    repeat = 10,
    setup = { context ->
        val synced = synced(context)
        val state = CopiedState(synced.saved)
        val edited = open(synced.cloud, state, synced.blobs)
        offlineEdits(edited.library, 0)
        edited.client.close()
        Synced(synced.cloud, synced.blobs, synced.opened, state.load())
    },
    run = { _, state, _ ->
        (state as Synced).let { open(it.cloud, CopiedState(it.saved), it.blobs) }.also {
            it.library.entries()
            it.client.close()
        }
    },
)

/** every scenario, by the name `js/bench/scenarios.ts` gives it */
val scenarios: Map<String, Scenario> = linkedMapOf(
    "codec.parse.all" to codec("parse", false),
    "codec.resolve.all" to codec("resolve", false),
    "codec.roundTrip.all" to codec("roundTrip", false),
    "codec.parse.largest3" to codec("parse", true),
    "codec.resolve.largest3" to codec("resolve", true),
    "codec.roundTrip.largest3" to codec("roundTrip", true),
    "list.metadata.1400" to listing(LISTING_SMALL, withContent = false, warm = false),
    "list.metadata+content.1400" to listing(LISTING_SMALL, withContent = true, warm = false),
    "list.metadata+content.1400.warm" to listing(LISTING_SMALL, withContent = true, warm = true),
    "list.metadata.5000" to listing(LISTING_LARGE, withContent = false, warm = false),
    "list.metadata+content.5000" to listing(LISTING_LARGE, withContent = true, warm = false),
    "edit.rename100" to renames,
    "edit.putPdf.5MB" to putPdf(5),
    "edit.putPdf.50MB" to putPdf(50),
    "offline.firstSync.1400" to firstSync,
    "offline.idleSync.1400" to idleSync,
    "offline.edits1000+save" to edits,
    "offline.reopen.snapshot+1000log" to reopen,
)

private fun quantile(sorted: List<Double>, at: Double): Double {
    val position = (sorted.size - 1) * at
    val low = sorted[position.toInt()]
    val high = sorted[kotlin.math.ceil(position).toInt()]
    return low + (high - low) * (position - position.toInt())
}

private fun jsonMap(values: Map<String, Long>): String =
    values.entries.joinToString(",", "{", "}") { (key, value) -> "\"$key\":$value" }

/**
 * Runs the scenario [name], warm-up and timed repetitions or one sampled run for
 * memory, and returns its result as one line of json. The times leave out what the cloud
 * took to answer ([CloudCost]).
 */
@Suppress("LongMethod")
fun runScenario(
    platform: Platform,
    name: String,
    mode: String,
    extra: Map<String, Double> = emptyMap(),
): String {
    val (platformName, probe, pages) = platform
    val scenario = scenarios.getValue(name)
    val context = Context(pages)
    val fields = runBlocking(Dispatchers.Default) {
        // what a cloud remembers is on the Java heap, so only a timing run lets it remember
        RememberedReads.remember = mode == "time"
        val state = scenario.setup(context)
        if (mode == "time") {
            repeat(scenario.warmup) { index ->
                scenario.run(context, scenario.prepare(context, state, -1 - index), -1 - index)
            }
            val times = (0 until scenario.repeat).map { index ->
                val input = scenario.prepare(context, state, index)
                probe.gc()
                val answered = CloudCost.read()
                val start = System.nanoTime()
                scenario.run(context, input, index)
                val elapsed = System.nanoTime() - start
                (elapsed - (CloudCost.read() - answered).wallNanos) / NANOS_PER_MILLI
            }
            val sorted = times.sorted()
            "\"times_ms\":${times.joinToString(",", "[", "]")}," +
                "\"median_ms\":${quantile(sorted, 0.5)},\"p10_ms\":${quantile(sorted, P10)}," +
                "\"p90_ms\":${quantile(sorted, P90)}"
        } else {
            val input = scenario.prepare(context, state, 0)
            probe.gc()
            val before = probe.read()
            val peak = before.toMutableMap()
            val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
            val sampler = Thread {
                while (sampling.get()) {
                    probe.read().forEach { (key, value) -> peak.merge(key, value, ::maxOf) }
                    Thread.sleep(SAMPLE_MILLIS)
                }
            }
            sampler.start()
            val held = scenario.run(context, input, 0)
            sampling.set(false)
            sampler.join()
            probe.read().forEach { (key, value) -> peak.merge(key, value, ::maxOf) }
            probe.gc()
            val steady = probe.read()
            // what a repetition made stays alive until the steady figures are read
            java.lang.ref.Reference.reachabilityFence(held)
            "\"memory_before\":${jsonMap(before)},\"memory_peak\":${jsonMap(peak)}," +
                "\"memory_steady\":${jsonMap(steady)}"
        }
    }
    val extras = extra.entries.joinToString("") { (key, value) -> ",\"$key\":$value" }
    return "{\"platform\":\"$platformName\",\"scenario\":\"$name\"," +
        "\"mode\":\"$mode\",$fields$extras}"
}

/** The first calls into the core in a fresh process: loading its library, and its first page resolve. */
fun firstCalls(page: ByteArray): Map<String, Double> {
    val start = System.nanoTime()
    Page.blank(DeviceModel.RM110)
    val loaded = System.nanoTime()
    Page.read(page).changesSince()
    val first = System.nanoTime()
    return mapOf(
        "load_ms" to (loaded - start) / NANOS_PER_MILLI,
        "first_call_ms" to (first - loaded) / NANOS_PER_MILLI,
    )
}
