@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.bench

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.files.DocumentKind
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.InstallId
import cc.hafa.rmapikt.files.page.LayerEditor
import cc.hafa.rmapikt.files.page.NewStroke
import cc.hafa.rmapikt.files.page.POINT_FIELDS
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.PageChanges
import cc.hafa.rmapikt.files.page.PageVersion
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.library.Document
import cc.hafa.rmapikt.library.DocumentPage
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.library.OpenPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sin

private const val WARMUP = 5
private const val REPEAT = 7
private const val NANOS_PER_MILLI = 1e6
private const val RM_HEADER_LENGTH = 43
private const val CALLS = 1000
private const val WARM_RUNS = 300
private const val FEWEST_WARM_RUNS = 10
private val TABLET = InstallId.parse("495ba59f-c943-2b5c-b455-3682f6948906")

/** how many points each drawn stroke has */
const val STROKE_POINTS: Int = 100

/** how many strokes the pages drawn on start with */
val PAGE_SIZES: List<Int> = listOf(100, 5000)

/** how many items the accounts listed hold */
val LISTING_SIZES: List<Int> = listOf(1400, 5000)

/** what the page benchmarks read off the runtime */
class Meters(
    val probe: MemoryProbe,
    /** the processor time this process has used, in nanoseconds */
    val cpuNanos: () -> Long,
    /** how many bytes this process has allocated on the Java heap, ever */
    val allocatedBytes: () -> Long,
)

/** calls across the boundary in one run, by direction */
class Counts {
    /** Kotlin calling the core, counted by the scenario at each call */
    var down: Int = 0

    /** the core calling its platform */
    val up: Crossings = Crossings()
}

/** one scenario: what a round needs made first, untimed, the round, and what ends it */
class PageScenario(
    val prepare: suspend (Counts) -> Any,
    val run: suspend (Any, Counts) -> Unit,
    val finish: suspend (Any) -> Unit = {},
)

/** a version 6 page with nothing on it */
fun blankPage(): ByteArray = "reMarkable .lines file, version=6".padEnd(RM_HEADER_LENGTH).toByteArray()

/** a hundred points along a short curve, as one pen stroke has them */
private fun stroke(): NewStroke {
    val points = FloatArray(STROKE_POINTS * POINT_FIELDS)
    for (step in 0 until STROKE_POINTS) {
        floatArrayOf(100f + step, 200f + sin(step / 10.0).toFloat() * 20f, 40f, 16f, 128f, 204f)
            .copyInto(points, step * POINT_FIELDS)
    }
    return NewStroke(Pen.FINELINER_2, Color.BLACK, points, thicknessScale = 2.0)
}

private val drawn = ConcurrentHashMap<Int, ByteArray>()

/** a page of one layer holding [strokes] strokes, as bytes */
fun drawnPage(strokes: Int): ByteArray = drawn.computeIfAbsent(strokes) {
    val page = Page.blank(DeviceModel.RM110)
    val line = stroke()
    page.editAs(TABLET).addLayer("Layer 1").addStrokes(List(strokes) { line })
    page.toBytes()
}

/** how many strokes the changes show, every point of them read as drawing them would */
private fun PageChanges.read(): Int {
    var sum = 0f
    val shown = strokes.filterNotNull()
    for (stroke in shown) {
        for (index in 0 until stroke.pointCount) sum += stroke.x(index)
    }
    check(sum > 0f) { "the page has no points" }
    return shown.size
}

/** a page held open until [close], since a library's page is open only inside [DocumentPage.open] */
private class Holding(val page: OpenPage, private val release: CompletableDeferred<Unit>, private val job: Job) {
    suspend fun close() {
        release.complete(Unit)
        job.join()
    }
}

private suspend fun hold(page: DocumentPage): Holding {
    val opened = CompletableDeferred<OpenPage>()
    val release = CompletableDeferred<Unit>()
    val job = CoroutineScope(Dispatchers.Default).launch {
        page.open(DeviceModel.RM110) { open ->
            opened.complete(open)
            release.await()
        }
    }
    return Holding(opened.await(), release, job)
}

/** a library synced with an account holding a notebook whose pages are each the drawn page */
private class Held(val library: Library, val page: DocumentPage, val warm: DocumentPage) {
    var open: Holding? = null
    var layer: LayerEditor? = null
    var seen: PageVersion? = null
}

private suspend fun held(strokes: Int, counts: Counts): Held {
    val cloud = BenchCloud(3, listOf(drawnPage(strokes)))
    val library = Library.load(benchClient(countingPlatform(cloud, counts.up)))
    library.sync()
    library.save()
    val notebook = library.entries().filterIsInstance<Document>().first { it.kind == DocumentKind.NOTEBOOK }
    val (page, warm) = notebook.pages()
    return Held(library, page, warm)
}

private fun OpenPage.drawingLayer(): LayerEditor = checkNotNull(edit().layer(layers().first().id))

/**
 * the library with its first page open, after [warm] has run [runs] times on its second, so
 * that what is timed is not the first run of anything
 */
private suspend fun opened(
    strokes: Int,
    counts: Counts,
    runs: Int = WARM_RUNS,
    warm: (OpenPage, LayerEditor) -> Unit,
): Held =
    held(strokes, counts).also { held ->
        held.warm.open(DeviceModel.RM110) { page ->
            val layer = page.drawingLayer()
            repeat(runs) {
                warm(page, layer)
                held.library.save()
            }
        }
        val open = hold(held.page)
        held.open = open
        held.layer = open.page.drawingLayer()
    }

private suspend fun close(state: Any) {
    (state as Held).open?.close()
}

private fun libraryOpen(strokes: Int) = PageScenario(
    prepare = { counts -> held(strokes, counts) },
    run = { state, counts ->
        val held = state as Held
        counts.down += 3
        held.page.open(DeviceModel.RM110) { page ->
            check(page.changesSince().read() == strokes) { "the page did not open" }
        }
    },
)

private fun libraryDraw(strokes: Int, drawing: Int): PageScenario {
    val lines = stroke().let { line -> List(drawing) { line } }
    return PageScenario(
        prepare = { counts ->
            opened(strokes, counts, maxOf(WARM_RUNS / drawing, FEWEST_WARM_RUNS)) { _, layer ->
                layer.addStrokes(lines)
            }
        },
        run = { state, counts ->
            val held = state as Held
            counts.down += 2
            checkNotNull(held.layer).addStrokes(lines)
            held.library.save()
        },
        finish = ::close,
    )
}

private fun libraryChanges(strokes: Int): PageScenario {
    val line = listOf(stroke())
    return PageScenario(
        prepare = { counts ->
            opened(strokes, counts) { page, layer ->
                val seen = page.version
                layer.addStrokes(line)
                page.changesSince(seen).read()
            }.also {
                val page = checkNotNull(it.open).page
                it.seen = page.version
                checkNotNull(it.layer).addStrokes(line)
            }
        },
        run = { state, counts ->
            val held = state as Held
            counts.down += 1
            check(checkNotNull(held.open).page.changesSince(held.seen).read() == 1) { "the stroke is not shown" }
        },
        finish = ::close,
    )
}

private fun listing(items: Int): PageScenario {
    // one account for every round, so a round's reads can be answered from RememberedReads
    val cloud by lazy { BenchCloud(items, listOf(blankPage())) }
    return PageScenario(
        prepare = { counts -> benchClient(countingPlatform(cloud, counts.up)) },
        run = { api, counts ->
            counts.down += 1
            val named = (api as Client).listItems().items.count { it.metadata.name.isNotEmpty() }
            check(named == items) { "listed $named of $items" }
        },
    )
}

/** a thousand calls that do nothing but cross into the core and back, on a page of its own */
private fun calls() = PageScenario(
    prepare = { Page.blank(DeviceModel.RM110).also { page -> repeat(CALLS * 20) { page.version } } },
    run = { page, counts ->
        counts.down += CALLS
        val first = (page as Page).version
        repeat(CALLS) { check(page.version == first) { "a page nothing changed has moved" } }
    },
)

/** every scenario, by the name `js/bench/pages.ts` gives it */
val pageScenarios: Map<String, PageScenario> = buildMap {
    put("call.1000", calls())
    for (strokes in PAGE_SIZES) {
        put("page.open.$strokes", libraryOpen(strokes))
        put("page.draw1.$strokes", libraryDraw(strokes, 1))
        put("page.draw500.$strokes", libraryDraw(strokes, 500))
        put("page.changes.$strokes", libraryChanges(strokes))
    }
    for (items in LISTING_SIZES) {
        put("list.$items", listing(items))
    }
}

private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

/**
 * Runs one scenario, a few rounds to warm up and then timed ones, and returns its figures as
 * one line of json: the wall and processor time of the median round, the calls across the
 * boundary each way, and the Java heap a round allocates, each less what the cloud took to
 * answer ([CloudCost]); and the Java and native heaps in use once a last round is done, with
 * nothing in [RememberedReads].
 */
fun runPageScenario(platformName: String, name: String, meters: Meters): String {
    val scenario = pageScenarios.getValue(name)
    val counts = Counts()
    val walls = mutableListOf<Double>()
    val cpus = mutableListOf<Double>()
    val allocated = mutableListOf<Double>()
    var held: Map<String, Long> = emptyMap()
    var up: Map<String, Int> = emptyMap()
    var down = 0
    runBlocking(Dispatchers.Default) {
        RememberedReads.remember = true
        for (round in -WARMUP..REPEAT) {
            val state = scenario.prepare(counts)
            if (round == REPEAT) {
                RememberedReads.remember = false
                RememberedReads.clear()
            }
            meters.probe.gc()
            counts.down = 0
            counts.up.take()
            val answered = CloudCost.read()
            val bytes = meters.allocatedBytes()
            val cpu = meters.cpuNanos()
            val start = System.nanoTime()
            scenario.run(state, counts)
            val elapsed = System.nanoTime() - start
            val usedNanos = meters.cpuNanos() - cpu
            val madeBytes = meters.allocatedBytes() - bytes
            val cloudShare = CloudCost.read() - answered
            if (round in 0 until REPEAT) {
                walls += (elapsed - cloudShare.wallNanos) / NANOS_PER_MILLI
                cpus += (usedNanos - cloudShare.cpuNanos) / NANOS_PER_MILLI
                allocated += (madeBytes - cloudShare.allocatedBytes).toDouble()
                down = counts.down
                up = counts.up.take()
            } else if (round == REPEAT) {
                meters.probe.gc()
                held = meters.probe.read()
            }
            scenario.finish(state)
        }
    }
    val heaps = held.entries.joinToString("") { (key, value) -> ",\"$key\":$value" }
    return "{\"platform\":\"$platformName\",\"scenario\":\"$name\"," +
        "\"wall_ms\":${median(walls)},\"cpu_ms\":${median(cpus)},\"down\":$down," +
        "\"up\":${up.values.sum()},\"allocated_bytes\":${median(allocated).toLong()}$heaps}"
}
