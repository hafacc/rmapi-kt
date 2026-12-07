package cc.hafa.rmapikt.platform

import cc.hafa.rmapikt.Client
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.Notification
import cc.hafa.rmapikt.SessionToken
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Response as OkResponse
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.Sink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val SOCKET_ROUNDS = 20

class OkHttpPlatformTest {
    private val server = MockWebServer().also { it.start() }
    private val http = OkHttpClient()
    private val store = MemoryBlobStore()

    // no jitter, so a retry does not wait
    private val platform = OkHttpPlatform(store, httpClient = http, maxTransientRetries = 2, random = ZeroRandom)

    private object ZeroRandom : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    @AfterTest
    fun shutdown() {
        server.close()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    private fun request(
        retryable: Boolean,
        body: ByteArray? = null,
        path: String = "/thing",
        url: String = server.url(path).toString(),
        statusOnly: Boolean = false,
    ) = Request(
        if (body == null) Method.GET else Method.PUT,
        url,
        listOf(Header("rm-filename", "a.metadata")),
        body,
        retryable,
        statusOnly,
    )

    private fun socketRequest(url: String, vararg headers: Header) =
        Request(Method.GET, url, headers.toList(), null, retryable = true, statusOnly = false)

    private fun put() = Request(Method.PUT, server.url("/body").toString(), emptyList(), null, true, false)

    private suspend fun send(request: Request): Response = platform.sendMany(listOf(request)).single().getOrThrow()

    @Test
    fun aTransientStatusIsRetriedWhenTheRequestAllowsIt(): Unit = runBlocking {
        server.enqueue(MockResponse(code = 503))
        server.enqueue(MockResponse(code = 200, body = "fine"))
        val answer = send(request(retryable = true, body = "sent".toByteArray()))
        assertEquals(200, answer.status)
        assertContentEquals("fine".toByteArray(), answer.body)
        val first = server.takeRequest()
        assertEquals("PUT" to "a.metadata", first.method to first.headers["rm-filename"])
        assertEquals("sent", first.body?.utf8())
    }

    @Test
    fun aRetryWaitsAsLongAsTheAnswerAsks(): Unit = runBlocking {
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "1").build())
        server.enqueue(MockResponse(code = 200, body = "fine"))
        val started = System.nanoTime()
        assertEquals(200, send(request(retryable = true)).status)
        assertTrue(System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1))
    }

    @Test
    fun anAnswerCarriesTheHashOfItsBody(): Unit = runBlocking {
        server.enqueue(MockResponse(code = 200, body = "hashed"))
        val answer = send(request(retryable = false))
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest("hashed".toByteArray())
        assertContentEquals(expected, answer.sha256)
    }

    @Test
    fun aRequestThatMustNotBeRepeatedGetsTheStatusItWasAnsweredWith(): Unit = runBlocking {
        server.enqueue(MockResponse(code = 503))
        assertEquals(503, send(request(retryable = false)).status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aStatusThatIsNotTransientIsAnAnswerNotAFailure(): Unit = runBlocking {
        server.enqueue(MockResponse(code = 412, body = "stale"))
        assertEquals(412, send(request(retryable = true)).status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun noAnswerAtAllIsATransportFailure(): Unit = runBlocking {
        server.close()
        assertTrue(platform.sendMany(listOf(request(retryable = false))).single().isFailure)
        assertFailsWith<TransportException> { platform.download(request(retryable = false)) {} }
        platform.sleep(1.milliseconds)
    }

    @Test
    fun aRequestWithNoAnswerFailsAloneInItsBatch(): Unit = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse(code = 200, body = request.url.encodedPath)
        }
        val nowhere = MockWebServer().also { it.start() }
        val unanswered = request(retryable = false, url = nowhere.url("/gone").toString())
        nowhere.close()
        val outcomes = platform.sendMany(
            listOf(request(retryable = true, path = "/one"), unanswered, request(retryable = true, path = "/three")),
        )
        assertEquals("/one", outcomes[0].getOrThrow().body.decodeToString())
        assertTrue(outcomes[1].isFailure)
        assertEquals("/three", outcomes[2].getOrThrow().body.decodeToString())
    }

    @Test
    fun aRequestForTheStatusAloneIsAnsweredWithoutReadingTheBody(): Unit = runBlocking {
        // a mebibyte at a kibibyte a second, which reading would take minutes over
        server.enqueue(
            MockResponse.Builder()
                .body(Buffer().write(ByteArray(1 shl 20)))
                .throttleBody(1024, 1, TimeUnit.SECONDS)
                .build(),
        )
        val answer = withTimeout(10.seconds) { send(request(retryable = true, statusOnly = true)) }
        assertEquals(200, answer.status)
        assertEquals(0, answer.body.size)
    }

    @Test
    fun aBatchIsAnsweredInTheOrderItWasAsked(): Unit = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse(code = 200, body = request.url.encodedPath)
        }
        val paths = (0 until 40).map { "/item/$it" }
        val answers = platform.sendMany(paths.map { request(retryable = true, path = it) })
        assertEquals(paths, answers.map { it.getOrThrow().body.decodeToString() })
    }

    @Test
    fun aBodyIsHashedAndSentFromAFileFromTheStoreAndFromBytesItWasLent(): Unit = runBlocking {
        val bytes = "The quick brown fox jumps over the lazy dog".toByteArray()
        val expected = BodyHashes(
            FileHash.parse("d7a8fbb307d7809469ca9abcb0082e4f8d5651e46d3cdb762d02d0bf37c9e592"),
            0x22620404u,
            43,
        )
        assertEquals(expected, hashesOf(bytes))
        val home = createTempDirectory("bodies").toFile()
        try {
            val file = home.resolve("a.pdf").also { it.writeBytes(bytes) }
            val files = FileBlobStore(home.resolve("store"))
            files.put(listOf(Blob(expected.sha256, bytes)))
            val onDisk = OkHttpPlatform(files, httpClient = http)
            val sources = listOf<Pair<Platform, BodySource>>(
                platform to BodySource.Given(Body.File(file.path)),
                platform to BodySource.Given(Body.Bytes(bytes)),
                onDisk to BodySource.Stored(expected.sha256),
            )
            for ((sender, source) in sources) {
                assertEquals(expected, sender.hash(source))
                server.enqueue(MockResponse(code = 200))
                assertEquals(200, sender.upload(put(), source).status)
                assertEquals("The quick brown fox jumps over the lazy dog", server.takeRequest().body?.utf8())
            }
            // a platform that wraps another by delegation lends as the other does
            val wrapping = object : Platform by platform {}
            wrapping.lending(Body.Bytes(bytes)) { lent ->
                assertEquals(BodySource.Stored(expected.sha256), lent)
                assertEquals(expected, platform.hash(lent!!))
                server.enqueue(MockResponse(code = 200))
                platform.upload(put(), lent)
                assertEquals(bytes.size.toLong(), server.takeRequest().bodySize)
            }
            // given hashes are trusted rather than worked out again, as they are for a file
            val claimed = BodyHashes(expected.sha256, 0u, 1)
            assertEquals(claimed, platform.hash(BodySource.Given(Body.File(file.path, claimed))))
            assertEquals(claimed, platform.hash(BodySource.Given(Body.Bytes(bytes, claimed))))
            platform.lending(Body.Bytes(bytes, claimed)) { lent -> assertEquals(claimed, platform.hash(lent!!)) }
            assertEquals(0, store.size, "lent, not stored")
            val other = "another body".toByteArray()
            assertEquals(expected, onDisk.keep(Body.File(file.path)))
            assertEquals(hashesOf(other), onDisk.keep(Body.Bytes(other)))
            assertContentEquals(other, files.get(hashesOf(other).sha256))
            assertFailsWith<TransportException> { onDisk.keep(Body.File(home.resolve("missing").path)) }
            val gone = BodySource.Stored(expected.sha256)
            val missing = assertFailsWith<UnavailableException> { platform.hash(gone) }
            assertEquals(expected.sha256, missing.hash)
            assertFalse(IOException::class.java.isInstance(missing), "not a failure of the store")
            assertEquals(expected.sha256, assertFailsWith<UnavailableException> { platform.upload(put(), gone) }.hash)
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun aDownloadLandsInTheStoreUnderTheHashOfWhatArrived(): Unit = runBlocking {
        val bytes = "a body".toByteArray()
        val hash = hashesOf(bytes).sha256
        server.enqueue(MockResponse(code = 200, body = "a body"))
        val received = mutableListOf<Long>()
        assertEquals(
            Downloaded.Stored(hash, bytes.size.toLong()),
            platform.download(request(retryable = true)) { received += it },
        )
        assertEquals(listOf(0L, bytes.size.toLong()), listOf(received.first(), received.last()))
        assertContentEquals(bytes, store.get(hash))
        assertEquals(listOf(true, false), store.has(listOf(hash, FileHash.parse("0".repeat(64)))))

        server.enqueue(MockResponse(code = 404, body = "gone"))
        val refused = assertIs<Downloaded.Refused>(platform.download(request(retryable = true)) {})
        assertEquals(404, refused.response.status)
        assertEquals(1, store.size)
        store.retain(emptySet())
        assertNull(store.get(hash))
    }

    @Test
    fun aDownloadCancelledPartwayStopsAtOnceAndStoresNothing(): Unit = runBlocking {
        val body = Buffer().write(ByteArray(64 * 1024))
        server.enqueue(
            MockResponse.Builder().code(200).body(body).throttleBody(1024, 100, TimeUnit.MILLISECONDS).build(),
        )
        val arrived = CompletableDeferred<Unit>()
        val download = async {
            platform.download(request(retryable = true)) { if (it > 0) arrived.complete(Unit) }
        }
        withTimeout(5.seconds) { arrived.await() }
        // the whole body would take over six seconds more
        withTimeout(2.seconds) { download.cancelAndJoin() }
        assertEquals(0, store.size)
    }

    @Test
    fun aStoreFailureWhileDownloadingIsNotRetried(): Unit = runBlocking {
        val full = object : BlobStore by store {
            override suspend fun keep(write: suspend (Sink) -> Unit): StoredBody = throw IOException("no space left")
        }
        val failing = OkHttpPlatform(full, httpClient = http, maxTransientRetries = 2, random = ZeroRandom)
        repeat(3) { server.enqueue(MockResponse(code = 200, body = "a body")) }
        assertFailsWith<StoreException> { failing.download(request(retryable = true)) {} }
        assertEquals(1, server.requestCount)
    }

    private fun upgrade(send: (WebSocket) -> Unit) = MockResponse.Builder()
        .webSocketUpgrade(
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: OkResponse) = send(webSocket)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }
            },
        )
        .build()

    private fun socketUrl() = server.url("/socket").toString().replaceFirst("http", "ws")

    @Test
    fun aSocketIsReadByPullingUntilTheServerEndsIt(): Unit = runBlocking {
        server.enqueue(
            upgrade { socket ->
                socket.send("first")
                socket.close(1000, null)
            },
        )
        val handshake = platform.connect(socketRequest(socketUrl(), Header("Authorization", "Bearer token")))
        val socket = assertIs<Handshake.Open>(handshake).socket
        withTimeout(10.seconds) {
            assertEquals(Frame.Text("first"), socket.receive())
            assertEquals(Frame.Closed, socket.receive())
        }
        socket.close()
        assertEquals("Bearer token", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun aRefusedUpgradeIsAnAnswerAndNoAnswerAFailure(): Unit = runBlocking {
        server.enqueue(MockResponse(code = 401, body = "expired"))
        val refused = assertIs<Handshake.Refused>(platform.connect(socketRequest(socketUrl())))
        assertEquals(401 to "expired", refused.response.status to refused.response.body.decodeToString())
        val url = socketUrl()
        server.close()
        assertFailsWith<TransportException> { platform.connect(socketRequest(url)) }
    }

    @Test
    fun theSharedClientLetsAWholeBatchOutToOneHost() {
        OkHttpPlatform(concurrency = 48)
        assertTrue(defaultClient.dispatcher.maxRequestsPerHost >= 48)
        assertTrue(defaultClient.dispatcher.maxRequests >= 48)
    }

    private val syncFrame = """{"message":{"attributes":{"event":"SyncComplete","sourceDeviceID":"a tablet",""" +
        """"auth0UserID":"auth0|someone"},"messageid":"7"}}"""

    private fun client(): Client {
        val host = server.url("/").toString().removeSuffix("/")
        val session = SessionToken.parse("a.eyJkZXZpY2UtaWQiOiJkIn0.s")
        return Client.fromSession(session, platform, ClientOptions(authHost = host, rawHost = host))
    }

    @Test
    fun syncEventsArriveAsAFlowThroughThePlatformsSocket(): Unit = runBlocking {
        server.enqueue(upgrade { socket -> socket.send(syncFrame) })
        val event = withTimeout(10.seconds) {
            client().notifications().filterIsInstance<Notification.Synced>().first().event
        }
        assertEquals("a tablet" to "7", event.attributes.sourceDeviceId.value to event.messageId)
        val opened = server.takeRequest()
        assertEquals("/notifications/ws/json/1", opened.url.encodedPath)
        assertEquals("Bearer a.eyJkZXZpY2UtaWQiOiJkIn0.s", opened.headers["Authorization"])
    }

    @Test
    fun cancelingTheFlowClosesTheSocket(): Unit = runBlocking {
        // a cancel that lands while the socket opens is the case that once left it open
        repeat(SOCKET_ROUNDS) {
            val opened = CompletableDeferred<Unit>()
            val gone = CompletableDeferred<Unit>()
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: OkResponse) {
                                opened.complete(Unit)
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                webSocket.close(code, null)
                                gone.complete(Unit)
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: OkResponse?) {
                                gone.complete(Unit)
                            }
                        },
                    )
                    .build(),
            )
            val collecting = async { client().notifications().first() }
            withTimeout(10.seconds) { opened.await() }
            withTimeout(10.seconds) { collecting.cancelAndJoin() }
            withTimeout(10.seconds) { gone.await() }
        }
    }
}
