package cc.hafa.rmapikt.bench

import android.os.Debug
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "RmapiBench"
private const val GC_SETTLE_MILLIS = 50L
private const val NANOS_PER_MILLI = 1_000_000L

/** where the real pages are pushed with adb; the app reads them through the shell */
private const val PAGES_DIR = "/data/local/tmp/rmapi-bench/pages"

/** where the repository's `bench/network.json` is pushed with adb, beside the pages */
private const val NETWORK_FILE = "/data/local/tmp/rmapi-bench/network.json"

/** where the repository's committed pages, `testdata/rm`, are pushed, for the network scenarios */
private const val COMMITTED_DIR = "/data/local/tmp/rmapi-bench/rm"

/** the Java heap and the native (malloc) heap, which is where the Rust core allocates */
private object AndroidProbe : MemoryProbe {
    private val runtime = Runtime.getRuntime()

    override fun gc() {
        runtime.gc()
        Thread.sleep(GC_SETTLE_MILLIS)
        runtime.gc()
    }

    override fun read(): Map<String, Long> = mapOf(
        "javaHeap" to runtime.totalMemory() - runtime.freeMemory(),
        "nativeHeap" to Debug.getNativeHeapAllocatedSize(),
    )
}

/**
 * The benchmarks on a device, each result logged under the tag `RmapiBench` as a line of
 * json. Skipped unless run with the instrumentation argument `rmapi.bench=true`, after
 * pushing the real pages to [PAGES_DIR]; `rmapi.benchOnly=<prefix>` runs fewer. All run in
 * one process, so the first calls into the core are timed before anything else.
 */
@RunWith(AndroidJUnit4::class)
class BenchDeviceTest {
    init {
        // a thread's allocation is not counted on Android, so the cloud's stays in the figures
        CloudCost.meters = ThreadMeters({ Debug.threadCpuTimeNanos() }, { 0L })
    }

    private fun shell(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
        ).use { it.readBytes() }

    private fun pages(directory: String = PAGES_DIR): List<BenchPage> =
        shell("find $directory -name *.rm").toString(Charsets.UTF_8).lines()
            .filter { it.isNotBlank() }
            .sorted()
            .map { BenchPage(it.removePrefix("$directory/"), shell("cat $it")) }

    /**
     * The network scenarios, skipped unless run with `rmapi.netBench=true`, after pushing
     * `bench/network.json` to [NETWORK_FILE] and `testdata/rm` to [COMMITTED_DIR]; failing when
     * a request count differs from the file's.
     */
    @Test
    fun network() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("rmapi.netBench") == "true")
        val pages = pages(COMMITTED_DIR)
        check(pages.isNotEmpty()) { "no pages under $COMMITTED_DIR" }
        val shared = shell("cat $NETWORK_FILE").toString(Charsets.UTF_8)
        check(shared.isNotBlank()) { "no $NETWORK_FILE" }
        val results = runNetwork(
            "android ${android.os.Build.VERSION.RELEASE} ${android.os.Build.MODEL}",
            shared,
            pages.map { it.bytes },
            arguments.getString("rmapi.benchOnly").orEmpty(),
            { android.os.Process.getElapsedCpuTime() * NANOS_PER_MILLI },
        ) { Log.i(TAG, it) }
        check(results.differing.isEmpty()) {
            "request counts differ from bench/network.json:\n" + results.differing.joinToString("\n")
        }
    }

    /** The page and listing scenarios, skipped unless run with `rmapi.pageBench=true`. */
    @Test
    fun openPages() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("rmapi.pageBench") == "true")
        val only = arguments.getString("rmapi.benchOnly").orEmpty()
        val meters = Meters(AndroidProbe, { android.os.Process.getElapsedCpuTime() * NANOS_PER_MILLI }) {
            Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
        }
        val name = "android ${android.os.Build.VERSION.RELEASE} ${android.os.Build.MODEL}"
        for (scenario in pageScenarios.keys.filter { it.startsWith(only) }) {
            Log.i(TAG, runPageScenario(name, scenario, meters))
        }
    }

    @Test
    fun bench() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("rmapi.bench") == "true")
        val only = arguments.getString("rmapi.benchOnly").orEmpty()
        val pages = pages()
        check(pages.isNotEmpty()) { "no pages under $PAGES_DIR" }
        val first = firstCalls(pages.first().bytes)
        val platform = Platform(
            "android ${android.os.Build.VERSION.RELEASE} ${android.os.Build.MODEL}",
            AndroidProbe,
            pages,
        )
        val runs = scenarios.keys.filter { it.startsWith(only) }.flatMap { scenario ->
            listOf("time", "memory").map { scenario to it }
        }
        for ((scenario, mode) in runs) {
            // a scenario that runs out of memory is a result, and the rest still run
            val line = try {
                runScenario(platform, scenario, mode, first)
            } catch (error: OutOfMemoryError) {
                "{\"platform\":\"${platform.name}\",\"scenario\":\"$scenario\"," +
                    "\"mode\":\"$mode\",\"error\":\"$error\"}"
            }
            Log.i(TAG, line)
        }
    }
}
