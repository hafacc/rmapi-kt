package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.files.Template as Definition
import cc.hafa.rmapikt.platform.BlobStore
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.StoredBlob
import cc.hafa.rmapikt.testing.FakeCloud
import cc.hafa.rmapikt.testing.SEEDED_AT
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** A file lent to a put: its setters and other puts of it refused until the put returns. */
class PutRunningTest {
    private val cloud = FakeCloud()

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private fun seedTemplate(name: String): ItemId = cloud.seed {
        val id = newItemId()
        val metadata = """{"createdTime":"$SEEDED_AT","lastModified":"$SEEDED_AT","parent":"",""" +
            """"pinned":false,"type":"TemplateType","visibleName":"$name"}"""
        item(
            id,
            mapOf(
                "$id.metadata" to metadata.toByteArray(),
                "$id.content" to "null".toByteArray(),
                "$id.template" to Definition.create(name).toBytes(),
            ),
        )
    }

    @Test
    fun `a definition's setters and puts throw while a put of it runs`(): Unit = runBlocking {
        val id = seedTemplate("ruled")
        val blobs = MemoryBlobStore()
        val reading = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var gated = false
        suspend fun held() {
            if (gated) {
                reading.complete(Unit)
                gate.await()
            }
        }
        val store = object : BlobStore by blobs {
            override suspend fun get(hash: FileHash): ByteArray? = held().let { blobs.get(hash) }

            override suspend fun read(hash: FileHash): StoredBlob? = held().let { blobs.read(hash) }
        }
        val client = Client.fromSession(cloud.newSession(), cloud.platform(store), cloud.options())
        val library = Library.load(client)
        library.sync()
        val template = assertNotNull(library.template(id))
        val definition = template.definition().setAuthor("me")
        gated = true
        val put = async { template.putDefinition(definition) }
        reading.await()
        assertFailsWith<IllegalStateException> { definition.setAuthor("you") }
        assertFailsWith<IllegalStateException> { template.putDefinition(definition) }
        gated = false
        gate.complete(Unit)
        put.await()
        assertEquals("you", definition.setAuthor("you").author)
        assertEquals("you", template.putDefinition(definition).definition().author)
    }
}
