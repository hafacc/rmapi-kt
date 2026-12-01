package cc.hafa.rmapikt.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class BlobStoreTest {
    private fun blob(text: String): Blob = text.toByteArray().let { Blob(hashesOf(it).sha256, it) }

    @Test
    fun `dropping what the account no longer names spares a blob still being written`(): Unit = runBlocking {
        val home = createTempDirectory("blobs").toFile()
        try {
            val store = FileBlobStore(home)
            val named = blob("named by the account")
            val dropped = blob("named no longer")
            store.put(listOf(named, dropped))

            val written = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val keeping = async {
                store.keep { sink ->
                    sink.write(Buffer().writeUtf8("a body"), 6)
                    sink.flush()
                    written.complete(Unit)
                    finish.await()
                }
            }
            withTimeout(10.seconds) { written.await() }
            // one a process that died left behind, long enough ago to tell
            val abandoned = home.resolve(".partial-left-behind").also {
                it.writeText("half a body")
                it.setLastModified(System.currentTimeMillis() - 2.hours.inWholeMilliseconds)
            }

            store.retain(setOf(named.hash))
            assertEquals(listOf(true, false), store.has(listOf(named.hash, dropped.hash)))
            assertFalse(abandoned.exists())

            finish.complete(Unit)
            val kept = withTimeout(10.seconds) { keeping.await() }
            assertContentEquals("a body".toByteArray(), store.get(kept.hash))
            assertEquals(setOf(named.hash.value, kept.hash.value), home.list().orEmpty().toSet())

            store.retain(emptySet())
            assertTrue(home.list().orEmpty().isEmpty())
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun `a handoff store holds a blob until it is read`(): Unit = runBlocking {
        val store = HandoffBlobStore()
        val blob = blob("a body")
        store.put(listOf(blob))
        assertEquals(listOf(true), store.has(listOf(blob.hash)))
        assertContentEquals(blob.bytes, store.get(blob.hash))
        assertNull(store.get(blob.hash))
        assertEquals(0, store.size)
    }
}
