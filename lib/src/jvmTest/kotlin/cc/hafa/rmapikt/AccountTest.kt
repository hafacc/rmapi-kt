package cc.hafa.rmapikt

import cc.hafa.rmapikt.files.DocumentKind
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole
import cc.hafa.rmapikt.files.PageLayer
import cc.hafa.rmapikt.files.PageMetadata
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.raw.BlobName
import cc.hafa.rmapikt.raw.Broadcast
import cc.hafa.rmapikt.raw.RawClient
import cc.hafa.rmapikt.raw.RootEntry
import cc.hafa.rmapikt.raw.RootIndex
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.assertContains
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** a time after any the fake cloud seeds, in epoch milliseconds */

class AccountTest {
    private val cloud = FakeCloud()

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private fun client(): Client = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())

    @Test
    fun registersADeviceAndFetchesItsSessions(): Unit = runBlocking {
        val device = DeviceId("33333333-4444-4555-8666-000000000003")
        // the account registers every device as the one it was made for
        FakeCloud(deviceId = device).use { registering ->
            val token = DeviceToken.register(
                ConnectCode.parse("abcdefgh"),
                DeviceDescription.DESKTOP_LINUX,
                device,
                registering.platform(),
                registering.options(),
            )
            assertContains(registering.requests().single().text, "\"deviceID\":\"$device\"")
            val session = SessionToken.fetch(token, registering.platform(), registering.options())
            assertEquals(device, session.device)
            assertEquals(device, token.device)
            assertEquals(device, Client(token, registering.platform(), registering.options()).deviceId)
        }
        assertFailsWith<IllegalArgumentException> { ConnectCode.parse("short") }
    }

    @Test
    fun refusesASessionOfAnotherDevice() {
        val client = client()
        val other = cloud.newSession(DeviceId("44444444-5555-4666-8777-000000000004"))
        val refused = assertFailsWith<OtherDeviceException> { client.setSession(other) }
        assertEquals(cloud.deviceId, refused.expected)
    }

    @Test
    fun streamsSyncNotificationsUntilCanceled(): Unit = runBlocking {
        val client = client()
        val source = DeviceId("tablet")
        val events = async { client.notifications().filterIsInstance<Notification.Synced>().take(2).toList() }
        withTimeout(10.seconds) {
            while (cloud.openSockets == 0) yield()
        }
        cloud.announce(source)
        cloud.announce(source)
        val received = withTimeout(10.seconds) { events.await() }
        assertEquals(listOf(source, source), received.map { it.event.attributes.sourceDeviceId })
        assertEquals(SyncEventKind.SYNC_COMPLETE, received.first().event.attributes.event)
        assertTrue(received.first().event.isFrom(source))
        withTimeout(10.seconds) {
            while (cloud.openSockets != 0) yield()
        }
    }

    @Test
    fun aRootWriteThatNotifiesReachesTheStream(): Unit = runBlocking {
        val client = client()
        val event = async { client.notifications().filterIsInstance<Notification.Synced>().first().event }
        withTimeout(10.seconds) {
            while (cloud.openSockets == 0) yield()
        }
        client.createFolder("papers")
        assertEquals(cloud.deviceId, withTimeout(10.seconds) { event.await() }.attributes.sourceDeviceId)
    }

    @Test
    fun anOpenStreamEndsAsUnauthorizedOnceItsLibrarySignsOut(): Unit = runBlocking {
        val platform = cloud.platform(MemoryBlobStore(), MemoryStateStore())
        val library = Library.load(Client.fromSession(cloud.newSession(), platform, cloud.options()))
        val seen = Channel<Notification>(Channel.UNLIMITED)
        val collecting = async { runCatching { library.client.notifications().collect(seen::send) } }
        withTimeout(10.seconds) {
            while (cloud.openSockets == 0) yield()
        }
        cloud.announce(DeviceId("tablet"))
        withTimeout(10.seconds) { seen.receive() }
        library.signOut()
        cloud.announce(DeviceId("tablet"))
        val ended = withTimeout(10.seconds) { collecting.await() }.exceptionOrNull()
        assertTrue(assertIs<AccountException>(ended).isUnauthorized)
        assertNull(seen.tryReceive().getOrNull())
    }

    @Test
    fun aTokenOrCodeThatDoesNotReadSaysWhy() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun jwt(claims: String): String = "e30.${encoder.encodeToString(claims.toByteArray())}.signature"

        assertFailsWith<TokenException.NotAJwt> { SessionToken.parse("not a token") }
        assertFailsWith<TokenException.NoDeviceId> { SessionToken.parse(jwt("{}")) }
        assertFailsWith<TokenException.NoAccount> { DeviceToken.parse(jwt("""{"device-id":"a device"}""")) }
        assertEquals(5, assertFailsWith<ConnectCodeException> { ConnectCode.parse("short") }.found)
        assertFailsWith<ParseIdException> { ItemId.parse("not an id") }
        assertFailsWith<ParseHashException> { FileHash.parse("not a hash") }
    }

    @Test
    fun aRawClientIsMadeOnItsOwnAndRefusesASessionOfAnotherDevice(): Unit = runBlocking {
        val raw = RawClient.fromSession(cloud.newSession(), cloud.platform(), cloud.options())
        assertEquals(cloud.rootHash, raw.root().hash)
        raw.setSession(cloud.newSession())
        val other = cloud.newSession(DeviceId("44444444-5555-4666-8777-000000000004"))
        assertEquals(cloud.deviceId, assertFailsWith<OtherDeviceException> { raw.setSession(other) }.expected)
    }

    @Test
    fun readsAndWritesTheAccountOneBlobAtATime(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF raw".toByteArray()) }
        val raw = client().raw
        val root = raw.root()
        assertEquals(cloud.rootHash, root.hash)

        val index = raw.rootIndex(root.hash)
        val entry = index.items.single { it.id == pdf }
        val item = ItemRef.of(pdf, entry.hash)
        val files = raw.itemIndex(item).files
        val body = files.single { it.name == FileName.Role(FileRole.Body(BodyKind.PDF)) }
        assertContentEquals("%PDF raw".toByteArray(), raw.blob(body))
        assertEquals("$pdf.pdf", body.name.spelled(pdf))
        assertEquals(FileName.Role(FileRole.Content), FileName.parse(pdf, "$pdf.content"))
        assertTrue(raw.missing(files).isEmpty())

        val emptied = RootIndex.create(index.items.filter { it.id != pdf })
        val staged = raw.stageRootIndex(emptied)
        raw.upload(listOf(staged))
        val written = raw.putRoot(staged.hash, root.generation, Broadcast.SILENT)
        assertEquals(staged.hash, written.hash)
        assertEquals(staged.hash, cloud.rootHash)
        assertTrue(cloud.items().isEmpty())

        assertFailsWith<AccountException.GenerationConflict> {
            raw.putRoot(root.hash, root.generation, Broadcast.SILENT)
        }
    }

    @Test
    fun anIndexFindsItsEntriesAndAStagedBlobKnowsItsName(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF raw".toByteArray()) }
        val raw = client().raw
        val index = raw.rootIndex(raw.root().hash)
        val entry = assertNotNull(index.get(pdf))
        val item = ItemRef.of(pdf, entry.hash)
        assertTrue(index.lists(item))
        assertEquals(listOf(item), index.refs())
        assertFalse(index.lists(ItemRef.of(pdf, FileHash.of("other".toByteArray()))))
        assertNull(index.get(ItemId.mint()))

        val files = raw.itemIndex(item)
        val content = assertNotNull(files.role(FileRole.Content))
        assertEquals(content, files.get(FileName.Role(FileRole.Content)))
        assertNull(files.role(FileRole.Template))

        index.retain { it.id != pdf }
        assertTrue(index.items.isEmpty())
        assertEquals(BlobName.RootIndex, raw.stageRootIndex(index).name)
        assertEquals(BlobName.ItemIndex(pdf), raw.stageItemIndex(pdf, files, 3).blob.name)
        val page = PageId.mint()
        val metadata = PageMetadata(listOf(PageLayer("Layer 1")))
        val staged = raw.stageFile(pdf, FileName.PageMetadata(page), metadata.toBytes())
        assertEquals(BlobName.File(pdf, FileName.PageMetadata(page)), staged.name)
        assertEquals(FileHash.of(metadata.toBytes()), staged.hash)
    }

    @Test
    fun oneStagedBlobUploadsAlone(): Unit = runBlocking {
        val pdf = cloud.seed { pdf("a paper", "%PDF raw".toByteArray()) }
        val raw = client().raw
        val staged = raw.stageText(pdf, FileName.Role(FileRole.PageData), "Blank\n")
        val file = assertNotNull(staged.itemFile)
        assertEquals(listOf(file), raw.missing(listOf(file)))
        raw.upload(staged)
        assertEquals(emptyList(), raw.missing(listOf(file)))
    }

    @Test
    fun anIndexEntryHoldsTheWholeUnsignedRange() {
        val id = ItemId.mint()
        val entry = RootEntry(id, FileHash.of("x".toByteArray()), UInt.MAX_VALUE, ULong.MAX_VALUE)
        val index = RootIndex.create(listOf(entry))
        assertEquals(entry, index.get(id))
    }

    @Test
    fun aSyncEventKeepsTheKeysItDoesNotRead() {
        val event = syncEventOf(
            """{"attributes":{"event":"SyncComplete","sourceDeviceID":"tablet","auth0UserID":"auth0|me",""" +
                """"newAttribute":1},"messageid":"m","newField":"x"}""",
        )
        assertEquals(DeviceId("tablet"), event.attributes.sourceDeviceId)
        assertEquals(JsonObject(mapOf("newAttribute" to JsonPrimitive(1))), event.attributes.extra)
        assertEquals(JsonObject(mapOf("newField" to JsonPrimitive("x"))), event.extra)
    }

    @Test
    fun theDefaultsAreNamed() {
        assertEquals("https://webapp-prod.cloud.remarkable.engineering", ClientOptions.AUTH_HOST)
        assertEquals("https://eu.tectonic.remarkable.com", ClientOptions().rawHost)
        assertEquals(ClientOptions.RAW_HOST, ClientOptions().rawHost)
        assertEquals("https://internal.cloud.remarkable.com", ClientOptions.UPLOAD_HOST)
        assertEquals(1L shl 30, ArchiveOptions.DEFAULT_MAX_BYTES)
        assertEquals(ArchiveOptions.DEFAULT_MAX_BYTES, ArchiveOptions().maxBytes)
        assertEquals("application/epub+zip", BodyKind.EPUB.mime)
        assertEquals("pdf", BodyKind.PDF.extension)
        assertEquals("notebook", DocumentKind.NOTEBOOK.extension)
        assertNotEquals(ItemId.mint(), ItemId.mint())
    }

    @Test
    fun ingestsThroughTheUploadEndpoint(): Unit = runBlocking {
        val raw = client().raw
        val folder = raw.ingestFolder("papers")
        assertEquals(ItemKind.FOLDER, folder.kind)
        val document = raw.ingest("a paper", BodyKind.PDF, cc.hafa.rmapikt.platform.Body.Bytes("%PDF".toByteArray()))
        assertEquals("a paper", cloud.item(document.id)!!.name)
    }
}
