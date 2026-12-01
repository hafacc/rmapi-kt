package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.AccountException
import cc.hafa.rmapikt.BodyException
import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.CreateDocumentException
import cc.hafa.rmapikt.DocumentBody
import cc.hafa.rmapikt.DocumentRef
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.RmapiException
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.library.LostReason
import cc.hafa.rmapikt.library.CreateException as LibraryCreateException
import cc.hafa.rmapikt.library.StoreBodyException
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.ForwardingSink
import okio.ForwardingSource
import okio.Sink
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class StoreFailureTest {
    private val cloud = FakeCloud()
    private val pdf = "%PDF-1.4 a body".toByteArray()

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    /** a store call that fails; [KEEP_WRITE] is a write to the sink `keep` hands out, [SOURCE] a blob's read */
    private enum class Failing { KEEP, KEEP_WRITE, PUT, READ, OPEN, SOURCE }

    /** a store whose call [failing] throws [thrown] while [armed], and which holds blobs in memory otherwise */
    private class FailingStore(
        private val failing: Failing?,
        private val thrown: Throwable,
        private val held: MemoryBlobStore = MemoryBlobStore(),
    ) : BlobStore by held {
        var armed = failing != null

        private fun fails(call: Failing): Boolean = armed && failing == call

        override suspend fun keep(write: suspend (Sink) -> Unit): StoredBody {
            if (fails(Failing.KEEP)) throw thrown
            return held.keep { sink ->
                if (fails(Failing.KEEP_WRITE)) {
                    write(
                        object : ForwardingSink(sink) {
                            override fun write(source: Buffer, byteCount: Long): Unit = throw thrown
                        },
                    )
                } else {
                    write(sink)
                }
            }
        }

        override suspend fun put(blobs: List<Blob>) {
            if (fails(Failing.PUT)) throw thrown
            held.put(blobs)
        }

        override suspend fun read(hash: FileHash): StoredBlob? {
            if (fails(Failing.READ)) throw thrown
            val blob = held.read(hash) ?: return null
            return StoredBlob(blob.size) {
                if (fails(Failing.OPEN)) throw thrown
                val source = blob.open()
                if (fails(Failing.SOURCE)) {
                    object : ForwardingSource(source) {
                        override fun read(sink: Buffer, byteCount: Long): Long = throw thrown
                    }
                } else {
                    source
                }
            }
        }
    }

    private fun client(store: BlobStore): Client =
        Client.fromSession(cloud.newSession(), cloud.platform(store = store), cloud.options())

    private suspend fun Client.seeded(): DocumentRef {
        val id = cloud.seed { pdf("a paper", pdf) }
        return checkDocument(listRefs().single { it.id == id })
    }

    /** checks [failure] is a store failure that gives back [thrown] itself, as [variant]'s cause too */
    private fun assertGivesBack(thrown: Throwable, failure: RmapiException, variant: Throwable) {
        assertSame(thrown, failure.storeError())
        assertSame(thrown, variant.cause)
        assertFalse(failure.isOffline)
        assertFalse(failure.isTransient)
    }

    @Test
    fun aDownloadIntoAFailingStoreGivesBackWhatTheStoreThrew(): Unit = runBlocking {
        for (failing in listOf(Failing.KEEP, Failing.KEEP_WRITE)) {
            val thrown = IOException("no space left")
            val client = client(FailingStore(failing, thrown))
            val failure = assertFailsWith<BodyException.Account>("$failing") { client.storeBody(client.seeded()) }
            val store = assertIs<AccountException.Store>(failure.error, "$failing")
            assertGivesBack(thrown, failure, store)
            assertEquals(true, "no space left" in store.reason, store.reason)
        }
    }

    @Test
    fun aStoreThatThrowsSomethingOtherThanAnIOExceptionIsGivenBackToo(): Unit = runBlocking {
        val thrown = IllegalStateException("the disk is gone")
        val client = client(FailingStore(Failing.KEEP_WRITE, thrown))
        val failure = assertFailsWith<BodyException.Account> { client.storeBody(client.seeded()) }
        assertGivesBack(thrown, failure, failure.error)
    }

    @Test
    fun aStoreExceptionTheStoreThrowsIsGivenBackAsItIs(): Unit = runBlocking {
        val thrown = StoreException("full", IOException("no space left"))
        val client = client(FailingStore(Failing.KEEP, thrown))
        val failure = assertFailsWith<BodyException.Account> { client.storeBody(client.seeded()) }
        assertGivesBack(thrown, failure, failure.error)
    }

    @Test
    fun readingABodyBackFromAFailingStoreGivesBackWhatTheStoreThrew(): Unit = runBlocking {
        for (failing in listOf(Failing.READ, Failing.OPEN, Failing.SOURCE)) {
            val thrown = IOException("unreadable")
            val store = FailingStore(failing, thrown).apply { armed = false }
            val client = client(store)
            val document = client.seeded()
            client.storeBody(document)
            store.armed = true
            val failure = assertFailsWith<BodyException.Account>("$failing") { client.body(document, Buffer()) }
            assertGivesBack(thrown, failure, failure.error)
        }
    }

    @Test
    fun readingABodyBackFromAStoreThatOnlyGetsGivesBackWhatItThrew(): Unit = runBlocking {
        val thrown = IOException("unreadable")
        val okHttp = cloud.platform()
        val platform = object : Platform by okHttp {
            override val store: Store = object : Store by okHttp.store {
                override suspend fun get(hash: FileHash): ByteArray = throw thrown
            }
        }
        val client = Client.fromSession(cloud.newSession(), platform, cloud.options())
        val failure = assertFailsWith<BodyException.Account> { client.body(client.seeded(), Buffer()) }
        assertGivesBack(thrown, failure, failure.error)
    }

    @Test
    fun sendingABodyFromAFailingStoreGivesBackWhatTheStoreThrew(): Unit = runBlocking {
        for (failing in listOf(Failing.READ, Failing.OPEN, Failing.SOURCE)) {
            val thrown = IOException("unreadable")
            val store = FailingStore(failing, thrown).apply { armed = false }
            val client = client(store)
            val stored = client.storeBody(client.seeded())
            store.armed = true
            val failure = assertFailsWith<CreateDocumentException>("$failing") {
                client.createDocument("a copy", DocumentBody.Stored(stored))
            }
            assertGivesBack(thrown, failure, (failure as? CreateDocumentException.Account)?.error ?: failure)
        }
    }

    @Test
    fun aLibraryKeepingANewBodyInAFailingStoreGivesBackWhatTheStoreThrew(): Unit = runBlocking {
        val file = Files.createTempFile("body", ".pdf")
        try {
            Files.write(file, pdf)
            val bodies = listOf(
                Failing.KEEP to Body.File(file.toString()),
                Failing.KEEP_WRITE to Body.File(file.toString()),
                Failing.PUT to Body.Bytes(pdf),
            )
            for ((failing, body) in bodies) {
                val thrown = IOException("no space left")
                val library = Library.load(client(FailingStore(failing, thrown)))
                val failure = assertFailsWith<LibraryCreateException.Store>("$failing") {
                    library.root().createDocument("a paper", DocumentBody.Given(body, BodyKind.PDF))
                }
                assertGivesBack(thrown, failure, failure)
            }
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun aLibraryStoringABodyInAFailingStoreGivesBackWhatTheStoreThrew(): Unit = runBlocking {
        for (failing in listOf(Failing.KEEP, Failing.KEEP_WRITE)) {
            val id = cloud.seed { pdf("a paper", pdf) }
            val thrown = IOException("no space left")
            val store = FailingStore(failing, thrown).apply { armed = false }
            val library = Library.load(client(store))
            library.sync()
            store.armed = true
            val document = checkNotNull(library.document(id))
            val failure = assertFailsWith<StoreBodyException>("$failing") { document.storeBody() }
            assertSame(thrown, failure.storeError(), "$failing")
            assertSame(thrown, generateSequence<Throwable>(failure) { it.cause }.first { it.cause === thrown }.cause)
        }
    }

    @Test
    fun aStoredBodyTheStoreNoLongerHoldsIsUnavailableNotAStoreFailure(): Unit = runBlocking {
        val store = MemoryBlobStore()
        val client = client(store)
        val stored = client.storeBody(client.seeded())
        store.retain(emptySet())
        val failure = assertFailsWith<CreateDocumentException.Unavailable> {
            client.createDocument("a copy", DocumentBody.Stored(stored))
        }
        assertEquals(stored.sha256, failure.hash)
        assertNull(failure.storeError())
        assertNull(failure.cause)
    }

    @Test
    fun aBodyTheStoreDropsBeforeItIsReadBackIsUnavailable(): Unit = runBlocking {
        val held = MemoryBlobStore()
        val dropping = object : BlobStore by held {
            override suspend fun get(hash: FileHash): ByteArray? = null

            override suspend fun read(hash: FileHash): StoredBlob? = null
        }
        val client = client(dropping)
        val document = client.seeded()
        val failure = assertFailsWith<BodyException.Unavailable> { client.body(document, Buffer()) }
        assertEquals(client.storeBody(document).sha256, failure.hash)
        assertNull(failure.storeError())
    }

    @Test
    fun aLibraryBodyThePlatformCannotFindToSendIsGivenUpNotAStoreFailure(): Unit = runBlocking {
        val held = MemoryBlobStore()
        val claimsAll = object : BlobStore by held {
            override suspend fun has(hashes: List<FileHash>): List<Boolean> = hashes.map { true }
        }
        val library = Library.load(client(claimsAll))
        library.sync()
        val document = library.root().createDocument("a paper", DocumentBody.Given(Body.Bytes(pdf), BodyKind.PDF))
        held.retain(emptySet())
        val lost = library.sync().report.lostEdits
        assertEquals(listOf(document.id), lost.map { it.id }.distinct())
        assertEquals(setOf(LostReason.NO_BODY), lost.map { it.reason }.toSet())
    }

    @Test
    fun aRequestThatFailsIsStillNoAnswer(): Unit = runBlocking {
        val id = cloud.seed { pdf("a paper", pdf) }
        val client = Client.fromSession(cloud.newSession(), cloud.platform(maxTransientRetries = 0), cloud.options())
        val document = client.checkDocument(client.listRefs().single { it.id == id })

        cloud.dropRequests(Int.MAX_VALUE)
        val failure = assertFailsWith<BodyException.Account> { client.body(document, Buffer()) }
        assertIs<AccountException.Transport>(failure.error)
    }
}
