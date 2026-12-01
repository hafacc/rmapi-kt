package cc.hafa.rmapikt.bench

import com.sun.jna.Native
import com.sun.jna.Platform as JnaPlatform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.system.exitProcess

private const val GC_SETTLE_MILLIS = 50L
private const val LOGGED_CHARS = 200

/** `malloc_statistics_t` from macOS's `<malloc/malloc.h>` */
@Structure.FieldOrder("blocksInUse", "sizeInUse", "maxSizeInUse", "sizeAllocated")
class MallocStatistics : Structure() {
    @JvmField var blocksInUse: Int = 0

    @JvmField var sizeInUse: Long = 0

    @JvmField var maxSizeInUse: Long = 0

    @JvmField var sizeAllocated: Long = 0
}

private object LibSystem {
    init {
        Native.register("System")
    }

    @JvmStatic
    external fun malloc_zone_statistics(zone: Pointer?, stats: MallocStatistics)
}

/** the JVM heap, and on macOS every malloc zone, which is where the Rust core allocates */
private object JvmProbe : MemoryProbe {
    private val memory = ManagementFactory.getMemoryMXBean()

    @Suppress("ExplicitGarbageCollectionCall")
    override fun gc() {
        System.gc()
        System.gc()
        Thread.sleep(GC_SETTLE_MILLIS)
    }

    override fun read(): Map<String, Long> {
        val figures = mutableMapOf("javaHeap" to memory.heapMemoryUsage.used)
        if (JnaPlatform.isMac()) {
            val stats = MallocStatistics()
            LibSystem.malloc_zone_statistics(null, stats)
            stats.read()
            figures["nativeHeap"] = stats.sizeInUse
        }
        return figures
    }
}

private fun pages(dir: File): List<BenchPage> =
    dir.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.flatMap { document ->
        document.listFiles().orEmpty().filter { it.name.endsWith(".rm") }.sortedBy { it.name }
            .map { BenchPage("${document.name}/${it.name}", it.readBytes()) }
    }

private fun pagesDir() = File(System.getProperty("rmapi.testdata.private") ?: "../../testdata/private/pages")

private fun jvmName() = "jvm ${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}"

/**
 * the client and library over a simulated network, in this JVM, its lines written as a json
 * array; false when an operation sent another number of requests than `bench/network.json` says
 */
private fun runNet(out: File, prefix: String): Boolean {
    val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    val shared = File(System.getProperty("rmapi.benchNetwork") ?: "../../bench/network.json").readText()
    // the committed pages, as the other clients' network benchmarks seed their notebooks with
    val committed = File(System.getProperty("rmapi.testdata.rm") ?: "../../testdata/rm")
    val pages = committed.listFiles().orEmpty().filter { it.name.endsWith(".rm") }.sortedBy { it.name }
        .map { it.readBytes() }
    val results = runNetwork(jvmName(), shared, pages, prefix, system::getProcessCpuTime) { System.err.println(it) }
    out.parentFile?.mkdirs()
    out.writeText(results.lines.joinToString(",\n", "[\n", "\n]\n"))
    if (results.differing.isNotEmpty()) {
        System.err.println("request counts differ from bench/network.json:\n" + results.differing.joinToString("\n"))
    }
    return results.differing.isEmpty()
}

private fun meters(): Meters {
    val system = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    return Meters(JvmProbe, system::getProcessCpuTime) {
        threads.getThreadAllocatedBytes(threads.allThreadIds).filter { it > 0 }.sum()
    }
}

/** the page and listing scenarios, each in a JVM of its own */
private fun runPages(out: File, prefix: String) {
    collect(out, pageScenarios.keys.filter { it.startsWith(prefix) }.map { listOf("page", it) })
}

/**
 * `<scenario> <time|memory>` runs one and prints its json line; `all <out.json> [prefix]` runs
 * every scenario whose name starts with `prefix`, each in a JVM of its own with this one's
 * classpath, and writes their lines as a json array; `net <out.json> [prefix]` runs the
 * network scenarios; `pages <out.json> [prefix]` runs the page and listing scenarios the same
 * way as `all`, and `page <scenario>` one of them.
 */
fun main(args: Array<String>) {
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    CloudCost.meters = ThreadMeters(threads::getCurrentThreadCpuTime, threads::getCurrentThreadAllocatedBytes)
    if (args.firstOrNull() == "net") {
        val matched = runNet(File(args.getOrElse(1) { "bench-net.json" }), args.getOrElse(2) { "" })
        exitProcess(if (matched) 0 else 1)
    } else if (args.firstOrNull() == "pages") {
        runPages(File(args.getOrElse(1) { "bench-pages.json" }), args.getOrElse(2) { "" })
    } else if (args.firstOrNull() == "page") {
        println(runPageScenario(jvmName(), args[1], meters()))
        exitProcess(0)
    } else if (args.firstOrNull() == "all") {
        runAll(File(args.getOrElse(1) { "bench-jvm.json" }), args.getOrElse(2) { "" })
    } else {
        val (scenario, mode) = args
        val platform = benchPlatform()
        val first = firstCalls(platform.pages.first().bytes)
        println(runScenario(platform, scenario, mode, first))
        // without waiting out the idle threads of the clients a scenario leaves open
        exitProcess(0)
    }
}

private fun runAll(out: File, prefix: String) {
    val runs = scenarios.keys.filter { it.startsWith(prefix) }.flatMap { scenario ->
        listOf("time", "memory").map { listOf(scenario, it) }
    }
    collect(out, runs)
}

/** this JVM, its memory and the real pages, for a scenario to run on */
private fun benchPlatform(): Platform = Platform(jvmName(), JvmProbe, pages(pagesDir()))

/**
 * runs this benchmark once for each of [runs], each in a JVM of its own with this one's
 * classpath, and writes the lines they print as a json array
 */
private fun collect(out: File, runs: List<List<String>>) {
    val java = File(System.getProperty("java.home"), "bin/java").path
    val jvmArgs = ManagementFactory.getRuntimeMXBean().inputArguments
        .filter { it.startsWith("-Xm") || it.startsWith("-D") }
    val command = listOf(java) + jvmArgs +
        listOf("-cp", System.getProperty("java.class.path"), "cc.hafa.rmapikt.bench.BenchMainKt")
    val recordings = System.getProperty("rmapi.benchJfr")
    val lines = runs.mapNotNull { run ->
        val recording = recordings?.let {
            listOf(
                "-XX:StartFlightRecording=filename=$it/${run.joinToString("_")}.jfr,settings=profile",
                // the recorder's startup notes go to standard output, which carries the result
                "-Xlog:jfr+startup=off",
            )
        }.orEmpty()
        val child = ProcessBuilder(command.take(1) + recording + command.drop(1) + run)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        val line = child.inputStream.bufferedReader().readText().trim()
        val status = child.waitFor()
        System.err.println("jvm ${run.joinToString(" ")} exit $status ${line.take(LOGGED_CHARS)}")
        line.takeIf { status == 0 && it.isNotEmpty() }
    }
    out.parentFile?.mkdirs()
    out.writeText(lines.joinToString(",\n", "[\n", "\n]\n"))
}
