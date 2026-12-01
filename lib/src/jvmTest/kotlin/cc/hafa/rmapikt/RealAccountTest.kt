package cc.hafa.rmapikt

import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.library.Top
import cc.hafa.rmapikt.platform.BodySource
import cc.hafa.rmapikt.platform.Downloaded
import cc.hafa.rmapikt.platform.Handshake
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.platform.Method
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.Request
import cc.hafa.rmapikt.platform.Response
import cc.hafa.rmapikt.raw.ItemFile
import cc.hafa.rmapikt.raw.ItemIndex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val DEFAULT_MAX_REQUESTS = 300
private const val ITEMS_CHECKED = 20
private const val PAGES_CHECKED = 5
private const val CURRENT_PAGE_VERSION = 6

/** A request the guard refused, which would have written to the account. */
private class WriteRefused(what: String) : IllegalStateException("refused a write: $what")

/**
 * [inner], refusing anything but reads: every request must be a `GET`, but for the session
 * token's `POST` to the auth host, and no upload is made. It refuses every request past
 * [maxRequests].
 */
private class ReadOnlyPlatform(private val inner: Platform, authHost: String, private val maxRequests: Int) :
    Platform by inner {
    private val sessionUrl = "$authHost/token/json/2/user/new"
    private val count = AtomicInteger()

    val requests: Int get() = count.get()

    private fun check(request: Request) {
        val allowed = request.method == Method.GET || (request.method == Method.POST && request.url == sessionUrl)
        if (!allowed) throw WriteRefused("${request.method} to ${URI(request.url).host}")
        check(count.incrementAndGet() <= maxRequests) { "over $maxRequests requests" }
    }

    override suspend fun sendMany(requests: List<Request>): List<Result<Response>> {
        requests.forEach(::check)
        return inner.sendMany(requests)
    }

    override suspend fun upload(request: Request, source: BodySource): Response = throw WriteRefused("an upload")

    override suspend fun download(request: Request, received: (bytes: Long) -> Unit): Downloaded {
        check(request)
        return inner.download(request, received)
    }

    override suspend fun connect(request: Request): Handshake {
        check(request)
        return inner.connect(request)
    }
}

/**
 * Read-only checks against the real account whose device token `~/.rmapi-device-token` holds, run only
 * with `-Prmapi.real=true`. The token never leaves the process, and only counts are printed.
 */
class RealAccountTest {
    private val indexes = HashMap<ItemId, ItemIndex>()

    private fun token(): DeviceToken {
        val source = File(System.getProperty("user.home"), ".rmapi-device-token")
        val text = source.takeIf { it.isFile }?.readText()?.trim() ?: error("no device token in $source")
        // the parse failure is replaced, so no message can carry the token's text
        return runCatching { DeviceToken.parse(text) }.getOrNull() ?: error("the device token did not parse")
    }

    private suspend fun Client.indexOf(listed: ListedItem): ItemIndex =
        indexes.getOrPut(listed.item.id) { raw.itemIndex(listed.item) }

    @Test
    fun readsTheAccountAsTheCoreWritesIt(): Unit = runBlocking {
        assumeTrue(System.getProperty("rmapi.real") == "true", "run with -Prmapi.real=true")
        val maxRequests = System.getProperty("rmapi.real.maxRequests")?.toIntOrNull() ?: DEFAULT_MAX_REQUESTS
        val options = ClientOptions()
        val platform = ReadOnlyPlatform(
            OkHttpPlatform(MemoryBlobStore(), MemoryStateStore()),
            options.authHost,
            maxRequests,
        )
        val client = Client(token(), platform, options)

        val listing = client.listItems()
        val kinds = listing.items.groupingBy { it.metadata.kind }.eachCount()
        println("listed ${listing.items.size} items, ${listing.unreadable.size} unreadable; kinds $kinds")
        println("requests after listing: ${platform.requests}")

        val (metadataDiffer, contentDiffer) = client.checkFiles(listing.items.take(ITEMS_CHECKED))
        println("pages checked: ${client.checkPages(listing)}; requests: ${platform.requests}")
        checkLibrary(client, listing)
        println("requests: ${platform.requests}")
        assertEquals(0, metadataDiffer, "metadata written back differs")
        assertEquals(0, contentDiffer, "content written back differs")
    }

    /** how many of [items]' metadata and content files write back other bytes */
    private suspend fun Client.checkFiles(items: List<ListedItem>): Pair<Int, Int> {
        var metadataDiffer = 0
        var contentDiffer = 0
        for (listed in items) {
            val files = indexOf(listed).files
            val metadataBlob = raw.blob(files.single { it.name == FileName.Role(FileRole.Metadata) })
            val contentBlob = raw.blob(files.single { it.name == FileName.Role(FileRole.Content) })
            // the core writes its own layout, so the files must hold the same JSON, not the same bytes
            if (json(metadata(listed.item).toBytes()) != json(metadataBlob)) metadataDiffer++
            if (json(content(listed.item).toBytes()) != json(contentBlob)) contentDiffer++
        }
        println("of ${items.size} items, written back as other JSON: $metadataDiffer metadata, $contentDiffer content")
        return metadataDiffer to contentDiffer
    }

    /** checks the first pages of the listed documents, giving how many */
    private suspend fun Client.checkPages(listing: Listing): Int {
        var checked = 0
        val documents = listing.items.filter { it.metadata.kind == ItemKind.DOCUMENT }.iterator()
        while (checked < PAGES_CHECKED && documents.hasNext()) {
            val listed = documents.next()
            val pageFiles = indexOf(listed).files.filter { it.name is FileName.Page }.take(PAGES_CHECKED - checked)
            if (pageFiles.isNotEmpty()) {
                val document = checkDocument(listed.item)
                pageFiles.forEach { checkPage(document, it) }
                checked += pageFiles.size
            }
        }
        return checked
    }

    private suspend fun Client.checkPage(document: DocumentRef, file: ItemFile) {
        val page = checkNotNull(accountPage(document, (file.name as FileName.Page).page))
        assertContentEquals(raw.blob(file), page.toBytes(), "a page wrote back other bytes")
        val layers = page.layers()
        val strokes = layers.sumOf { it.strokes.size }
        val highlights = layers.sumOf { it.highlights.size }
        val version = page.legacyVersion ?: CURRENT_PAGE_VERSION
        val shown = "${layers.size} layers, $strokes strokes, $highlights highlights"
        println("page of ${file.size} bytes: v$version, $shown")
    }

    private suspend fun checkLibrary(client: Client, listing: Listing) {
        val library = Library.load(client)
        library.sync()
        val entries = library.entries()
        // the library holds documents and folders, not templates
        val listed = listing.items.filter { it.metadata.kind != ItemKind.TEMPLATE }.map { it.item.id }.toSet()
        val unreadable = listing.unreadable.map { it.item.id }.toSet()
        val held = entries.map { it.id }.toSet()
        println("library holds ${entries.size} entries; tops ${entries.groupingBy { it.top }.eachCount()}")
        assertTrue(held.containsAll(listed), "the library misses ${(listed - held).size} listed items")
        val unlisted = held - listing.items.map { it.item.id }.toSet() - unreadable
        assertTrue(unlisted.isEmpty(), "the library holds ${unlisted.size} unlisted items")
        val stray = entries.filter { it.top == Top.STRAY }.map { it.id }.toSet().intersect(listed)
        assertEquals(strayOf(listing), stray, "stray entries differ from items under a missing parent")
    }

    /** the listed items whose parents up end at a folder the listing lacks, or go round */
    private fun strayOf(listing: Listing): Set<ItemId> {
        val parents = listing.items.associate { it.item.id to it.metadata.parent }
        return parents.keys.filterTo(HashSet()) { start ->
            val seen = HashSet<ItemId>()
            var parent = parents[start] as? Parent.Folder
            while (parent != null && parent.id in parents && seen.add(parent.id)) {
                parent = parents[parent.id] as? Parent.Folder
            }
            parent != null
        }
    }
}

/** [bytes] as a JSON tree, which compares numbers by their text */
private fun json(bytes: ByteArray): JsonElement = Json.parseToJsonElement(bytes.decodeToString())
