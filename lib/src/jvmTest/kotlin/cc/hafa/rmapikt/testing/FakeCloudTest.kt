package cc.hafa.rmapikt.testing

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.DeviceId
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.platform.Frame
import cc.hafa.rmapikt.platform.Handshake
import cc.hafa.rmapikt.platform.Header
import cc.hafa.rmapikt.platform.Method
import cc.hafa.rmapikt.platform.Request
import cc.hafa.rmapikt.platform.TransportException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeCloudTest {
    private val cloud = FakeCloud()
    private val session = cloud.newSession().reveal()
    private val rawHost = cloud.options().rawHost

    @AfterTest
    fun teardown() {
        cloud.close()
    }

    private fun call(
        method: String,
        url: String,
        body: ByteArray? = null,
        headers: Map<String, String> = mapOf("Authorization" to "Bearer $session"),
    ): Pair<Int, String> {
        val builder = okhttp3.Request.Builder().url(url)
            .method(method, body?.toRequestBody("application/octet-stream".toMediaType()))
        headers.forEach { (name, value) -> builder.header(name, value) }
        return cloud.httpClient.newCall(builder.build()).execute().use { it.code to it.body.string() }
    }

    private fun rootRead(): Pair<Int, String> = call("GET", "$rawHost/sync/v4/root")

    private fun socketRequest(token: String = session) = Request(
        Method.GET,
        "$rawHost/notifications/ws/json/1",
        listOf(Header("Authorization", "Bearer $token")),
        null,
        retryable = false,
        statusOnly = false,
    )

    @Test
    fun closesOnceAndRefusesCallsAfter() {
        cloud.close()
        cloud.close()
        assertFailsWith<IllegalStateException> { cloud.hangUp() }
    }

    @Test
    fun namesTheDefaultDeviceAndAccount() {
        assertEquals(DEVICE_ID, cloud.deviceId)
        assertEquals(DEVICE_ID, cloud.deviceToken.device)
        assertEquals(ACCOUNT_ID, cloud.deviceToken.account)
        assertEquals(DEVICE_ID, cloud.newSession().device)
        assertEquals(DeviceId("tablet"), cloud.newSession(DeviceId("tablet")).device)
    }

    @Test
    fun seedsItemsAndReadsThemBack() {
        val (folder, pdf, notebook) = cloud.seed {
            val folder = folder("reading")
            val paper = pdf("paper", "%PDF-1.4".toByteArray(), Parent.Folder(folder))
            Triple(folder, paper, notebook("notes", listOf(ByteArray(3), null)))
        }
        val items = cloud.items().associateBy { it.id }
        assertEquals(3, items.size)
        assertEquals("reading", items.getValue(folder).name)
        assertEquals(ItemKind.FOLDER, items.getValue(folder).kind)
        assertEquals(Parent.Folder(folder), items.getValue(pdf).parent)
        assertEquals(Parent.Root, items.getValue(notebook.first).parent)
        assertEquals(2, cloud.generation.value)
        assertContentEquals("%PDF-1.4".toByteArray(), cloud.file(pdf, "$pdf.pdf"))
        val (id, pages) = notebook
        assertContains(cloud.fileNames(id), "$id/${pages.first()}.rm")
        assertTrue(cloud.isWhole())

        assertNotNull(cloud.metadataEdit(pdf)).setName("renamed").setParent(Parent.Trash).put()
        assertEquals("renamed", cloud.item(pdf)?.name)
        assertEquals(Parent.Trash, cloud.item(pdf)?.parent)
        val written = cloud.writeFile(pdf, "$pdf.pdf", "%PDF-1.7".toByteArray())
        assertEquals(written, cloud.item(pdf)?.hash)
        cloud.removeItem(pdf)
        assertNull(cloud.item(pdf))
        assertFailsWith<IllegalStateException> { cloud.removeFile(pdf, "$pdf.pdf") }
    }

    @Test
    fun answersHttpAtItsHosts() {
        assertEquals(200, rootRead().first)
        assertEquals(401, call("GET", "$rawHost/sync/v4/root", headers = emptyMap()).first)
        val device = mapOf("Authorization" to "Bearer ${cloud.deviceToken.reveal()}")
        assertEquals(401, call("GET", "$rawHost/sync/v4/root", headers = device).first)
        val (status, token) = call("POST", cloud.options().authHost + "/token/json/2/user/new", ByteArray(0), device)
        assertEquals(200, status)
        assertEquals(cloud.deviceId, cloud.newSession().device)
        assertEquals(token, cloud.newSession().reveal())
        cloud.expireAllSessions()
        assertEquals(401, rootRead().first)
        cloud.revokeDevice()
        assertEquals(401, call("POST", cloud.options().authHost + "/token/json/2/user/new", ByteArray(0), device).first)
    }

    @Test
    fun logsWhatItWasSent() {
        rootRead()
        val logged = cloud.requests().single()
        assertEquals(Method.GET, logged.method)
        assertEquals("$rawHost/sync/v4/root", logged.url)
        assertEquals("Bearer $session", logged.header("authorization"))
        assertEquals(200, logged.status)
        assertEquals(1, cloud.traffic().rootReads)
        cloud.resetTraffic()
        assertEquals(0, cloud.traffic().requests)

        FakeCloud(checks = false).use { unchecked ->
            unchecked.answer(socketRequest())
            assertEquals(1, unchecked.traffic().requests)
            assertTrue(unchecked.requests().isEmpty())
        }
    }

    @Test
    fun failsAsTheSwitchesSay() {
        cloud.serverErrors(1)
        assertEquals(503, rootRead().first)
        cloud.dropRequests(1)
        assertFailsWith<IOException> { rootRead() }
        cloud.answerNext(429, "slow down".toByteArray())
        assertEquals(429 to "slow down", rootRead())
        cloud.refuseSessions(1)
        assertEquals(401, rootRead().first)
        cloud.expireSession(cloud.newSession())
        assertEquals(401, rootRead().first)
        cloud.setOffline(true)
        assertFailsWith<TransportException> { cloud.answer(socketRequest()) }
        assertFailsWith<TransportException> { cloud.connect(socketRequest()) }
        cloud.setOffline(false)
        assertEquals(6, cloud.traffic().requests)
        assertNull(cloud.requests()[1].status)
    }

    @Test
    fun opensSocketsThatHearAnnouncements(): Unit = runBlocking {
        val refused = assertIs<Handshake.Refused>(cloud.connect(socketRequest(cloud.deviceToken.reveal())))
        assertEquals(401, refused.response.status)
        val socket = assertIs<Handshake.Open>(cloud.connect(socketRequest())).socket
        assertEquals(1, cloud.openSockets)
        cloud.announce(DeviceId("tablet"))
        val frame = assertIs<Frame.Text>(socket.receive())
        assertContains(frame.text, "\"sourceDeviceID\":\"tablet\"")
        assertContains(frame.text, "SyncComplete")
        cloud.hangUp()
        assertEquals(Frame.Closed, socket.receive())
        assertEquals(0, cloud.openSockets)

        val released = assertIs<Handshake.Open>(cloud.connect(socketRequest())).socket
        released.release()
        assertEquals(0, cloud.openSockets)
        assertEquals(3, cloud.handshakes().size)
    }

    @Test
    fun aClientOfItsPlatformFetchesASessionAndHearsItsOwnWrites(): Unit = runBlocking {
        val client = Client(cloud.deviceToken, cloud.platform(), cloud.options())
        assertEquals(cloud.deviceId, client.deviceId)
        assertEquals(0, cloud.traffic().sessionFetches)
        client.refresh()
        assertEquals(1, cloud.traffic().sessionFetches)
        val folder = client.createFolder("papers")
        assertEquals(ItemKind.FOLDER, cloud.item(folder.id)?.kind)
    }
}
