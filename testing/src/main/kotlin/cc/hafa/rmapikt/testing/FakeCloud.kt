package cc.hafa.rmapikt.testing

import cc.hafa.rmapikt.AccountId
import cc.hafa.rmapikt.ClientOptions
import cc.hafa.rmapikt.DeviceId
import cc.hafa.rmapikt.DeviceToken
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.SessionToken
import cc.hafa.rmapikt.platform.BlobStore
import cc.hafa.rmapikt.platform.Frame
import cc.hafa.rmapikt.platform.Handshake
import cc.hafa.rmapikt.platform.Header
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.platform.Method
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.Request
import cc.hafa.rmapikt.platform.Response
import cc.hafa.rmapikt.platform.Socket
import cc.hafa.rmapikt.platform.StateStore
import cc.hafa.rmapikt.platform.TransportException
import cc.hafa.rmapikt.raw.Generation
import cc.hafa.rmapikt.testing.ffi.FfiCloudException
import cc.hafa.rmapikt.testing.ffi.FfiCloudFrame
import cc.hafa.rmapikt.testing.ffi.FfiCloudHandshake
import cc.hafa.rmapikt.testing.ffi.FfiCloudHeader
import cc.hafa.rmapikt.testing.ffi.FfiCloudItem
import cc.hafa.rmapikt.testing.ffi.FfiCloudKind
import cc.hafa.rmapikt.testing.ffi.FfiCloudMethod
import cc.hafa.rmapikt.testing.ffi.FfiCloudRequest
import cc.hafa.rmapikt.testing.ffi.FfiCloudSocket
import cc.hafa.rmapikt.testing.ffi.FfiFakeCloud
import cc.hafa.rmapikt.testing.ffi.FfiLoggedRequest
import cc.hafa.rmapikt.testing.ffi.FfiMetadataEdit
import cc.hafa.rmapikt.testing.ffi.FfiNotebookPage
import cc.hafa.rmapikt.testing.ffi.FfiSeededFile
import cc.hafa.rmapikt.testing.ffi.FfiSeeding
import cc.hafa.rmapikt.testing.ffi.cloudDefaults
import cc.hafa.rmapikt.testing.ffi.cloudHosts
import cc.hafa.rmapikt.testing.ffi.cloudSeededAt
import cc.hafa.rmapikt.testing.ffi.cloudSessionToken
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

private val defaults = cloudDefaults()
private val hosts = cloudHosts()

/** The device a [FakeCloud]'s tokens name unless told otherwise. */
public val DEVICE_ID: DeviceId = DeviceId(defaults.deviceId)

/** The account a [FakeCloud]'s tokens name unless told otherwise. */
public val ACCOUNT_ID: AccountId = AccountId(defaults.accountId)

/** When every seeded item was made and last changed, in milliseconds since the epoch. */
public val SEEDED_AT: Long = cloudSeededAt().toLong()

/** more than a platform lets out at once, so its own limit is the one that binds */
private const val CLIENT_REQUESTS = 64

/** One item of a [FakeCloud]'s account, as its root index and `.metadata` say. */
public data class CloudItem(
    /** The item's id. */
    val id: ItemId,
    /** The hash of its index. */
    val hash: FileHash,
    /** Its name, empty if its `.metadata` is missing or unreadable. */
    val name: String,
    /** Its kind, or null if its `.metadata` is missing or unreadable. */
    val kind: ItemKind?,
    /** Its parent, or null if its `.metadata` is missing or unreadable. */
    val parent: Parent?,
    /** Whether its `.metadata` says it is deleted. */
    val deleted: Boolean,
)

/** One request a [FakeCloud] was sent, as it arrived. */
public class LoggedRequest(
    /** The method. */
    public val method: Method,
    /** The full url. */
    public val url: String,
    /** The headers, in order. */
    public val headers: List<Header>,
    /** The body, empty for none. */
    public val body: ByteArray,
    /** The status answered, or null for a request that failed at the transport. */
    public val status: Int?,
) {
    /** The value of the first header named [name], ignoring case, if any. */
    public fun header(name: String): String? = headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value

    /** The body as UTF-8 text. */
    public val text: String get() = body.toString(Charsets.UTF_8)

    override fun toString(): String = "$method $url -> $status"
}

/** How many requests of each kind a [FakeCloud] was sent, whatever it answered. */
public data class Traffic(
    /** Every request. */
    val requests: Int,
    /** Reads of the root pointer. */
    val rootReads: Int,
    /** Writes of the root pointer. */
    val rootWrites: Int,
    /** Reads of a blob. */
    val blobReads: Int,
    /** Writes of a blob. */
    val blobWrites: Int,
    /** Bytes of blob bodies answered. */
    val blobBytesRead: Long,
    /** Session tokens asked for, refused or not. */
    val sessionFetches: Int,
    /** Uploads to the ingestion endpoint. */
    val ingests: Int,
    /** Notification sockets opened. */
    val socketsOpened: Int,
)

/**
 * An in-memory reMarkable account, the Rust core's own, for tests of rmapi-kt and of the apps
 * that use it.
 *
 * It answers what the core sends, as the account does: device registration and session tokens
 * at [ClientOptions.authHost], the root pointer with its generation and the blobs by hash at
 * [ClientOptions.rawHost], the ingestion endpoint at [ClientOptions.uploadHost], and the
 * notification socket. With [checks] on it refuses what the account refuses, as answers: a
 * token that proves nothing, a blob whose name, checksum or hash is wrong, a root write at
 * another generation or naming a blob never sent. Off, as for a benchmark, it keeps no request
 * log and checks nothing a benchmark would pay for. Point a client at it with [options] and
 * [platform], whose requests [httpClient] answers without a network:
 *
 * ```
 * FakeCloud().use { cloud ->
 *     val folder = cloud.seed { folder("reading") }
 *     val client = Client(cloud.deviceToken, cloud.platform(), cloud.options())
 * }
 * ```
 *
 * Seed it with [seed], break it with the failure switches such as [dropRequests], and read back
 * what a client left with [items], [file] and [isWhole]. Every id it mints is minted in order,
 * so a test runs the same each time.
 */
@Suppress("TooManyFunctions")
public class FakeCloud(
    /** The device [deviceToken] names. */
    public val deviceId: DeviceId = DEVICE_ID,
    /** The account every token it issues names. */
    public val account: AccountId = ACCOUNT_ID,
    /** Whether it logs requests and refuses what the account refuses. */
    public val checks: Boolean = true,
) : AutoCloseable {
    private val cloud = FfiFakeCloud(deviceId.value, account.value, checks)
    private val number = cloud.number()
    private val closed = AtomicBoolean(false)

    /** The token of the device [deviceId], as registering returns it. */
    public val deviceToken: DeviceToken = DeviceToken.parse(cloud.deviceToken())

    /** An http client whose every request the account answers, with no network between. */
    public val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = CLIENT_REQUESTS
                maxRequestsPerHost = CLIENT_REQUESTS
            },
        )
        .addInterceptor(Answering(number))
        .build()

    /** [base] pointed at this account. */
    public fun options(base: ClientOptions = ClientOptions()): ClientOptions =
        base.copy(authHost = hosts.authHost, rawHost = hosts.rawHost, uploadHost = hosts.uploadHost)

    /** An [OkHttpPlatform] over [httpClient], whose sockets this account opens. */
    public fun platform(
        store: BlobStore = MemoryBlobStore(),
        state: StateStore = MemoryStateStore(),
        maxTransientRetries: Int = 3,
    ): Platform = object : Platform by OkHttpPlatform(store, state, httpClient, maxTransientRetries) {
        override suspend fun connect(request: Request): Handshake = this@FakeCloud.connect(request)
    }

    /** Answers [request] as the network and the account would, throwing [TransportException] where it failed. */
    public fun answer(request: Request): Response {
        val sent = LaneRequest(
            request.method,
            request.url,
            request.headers.map { it.name to it.value },
            request.body,
        )
        val answered = try {
            Lanes.answer(number, sent)
        } catch (unreachable: IOException) {
            throw TransportException(unreachable.message.orEmpty(), unreachable)
        }
        return Response(answered.status, answered.body)
    }

    /** Opens a notification socket, or gives the response that refused it, throwing [TransportException] offline. */
    public fun connect(request: Request): Handshake =
        when (val handshake = unreachableAsTransport { cloud.connect(request.ffi()) }) {
            is FfiCloudHandshake.Open -> Handshake.Open(CloudSocket(handshake.socket))
            is FfiCloudHandshake.Refused ->
                Handshake.Refused(Response(handshake.response.status.toInt(), handshake.response.body))
        }

    /** A session token for [device], as the auth host issues one. */
    public fun newSession(device: DeviceId = deviceId): SessionToken =
        SessionToken.parse(cloudSessionToken(device.value))

    /** A new item id, minted in order. */
    public fun newItemId(): ItemId = ItemId.parse(cloud.newItemId())

    /** A new page id, minted in order. */
    public fun newPageId(): PageId = PageId.parse(cloud.newPageId())

    /**
     * Adds the items [block] names in one root write, as one sync of another device would, and
     * returns what [block] returns.
     */
    public fun <T> seed(block: Seeding.() -> T): T {
        val seeding = Seeding(this, cloud.seeding())
        val result = seeding.block()
        orIllegal { seeding.inner.put() }
        return result
    }

    /** The hash of the root index. */
    public val rootHash: FileHash get() = FileHash.parse(cloud.rootHash())

    /** The account's generation, which each move of the root raises. */
    public val generation: Generation get() = Generation(cloud.generation().toLong())

    /** Every item the root index lists, in the order of their ids. */
    public fun items(): List<CloudItem> = cloud.items().map { it.public() }

    /** The item [id], or null if the account has none. */
    public fun item(id: ItemId): CloudItem? = cloud.item(id.value)?.public()

    /** The names of item [id]'s files, as its index lists them. */
    public fun fileNames(id: ItemId): List<String> = cloud.fileNames(id.value)

    /** Item [id]'s file named [name] in full, such as `<id>.content`, or null. */
    public fun file(id: ItemId, name: String): ByteArray? = cloud.file(id.value, name)

    /** The blob stored under [hash], whether seeded or written by a client. */
    public fun blob(hash: FileHash): ByteArray? = orIllegal { cloud.blob(hash.value) }

    /** Whether every blob the account's indexes name is stored. */
    public fun isWhole(): Boolean = cloud.isWhole()

    /**
     * Writes item [id]'s file [name] as another device would, moving the generation, and
     * returns the hash of the item's new index; throws [IllegalStateException] if the account
     * has no item [id].
     */
    public fun writeFile(id: ItemId, name: String, bytes: ByteArray): FileHash =
        FileHash.parse(orIllegal { cloud.writeFile(id.value, name, bytes) })

    /**
     * Drops item [id]'s file [name], as a half-written upload leaves it, moving the generation,
     * and returns the hash of the item's new index; throws [IllegalStateException] if the
     * account has no item [id].
     */
    public fun removeFile(id: ItemId, name: String): FileHash =
        FileHash.parse(orIllegal { cloud.removeFile(id.value, name) })

    /** Removes item [id] from the root index, as a purge by another device does, moving the generation. */
    public fun removeItem(id: ItemId): Unit = cloud.removeItem(id.value)

    /** Item [id]'s `.metadata` to edit and [put][MetadataEdit.put] back, or null if it has no readable one. */
    public fun metadataEdit(id: ItemId): MetadataEdit? = cloud.metadataEdit(id.value)?.let(::MetadataEdit)

    /** Forgets every blob larger than [bytes], so a benchmark's large uploads are not kept. */
    public fun forgetBlobsOver(bytes: Long): Unit = cloud.forgetBlobsOver(bytes.toULong())

    /** How many requests of each kind the account was sent. */
    public fun traffic(): Traffic = cloud.traffic().let {
        Traffic(
            requests = it.requests.toInt(),
            rootReads = it.rootReads.toInt(),
            rootWrites = it.rootWrites.toInt(),
            blobReads = it.blobReads.toInt(),
            blobWrites = it.blobWrites.toInt(),
            blobBytesRead = it.blobBytesRead.toLong(),
            sessionFetches = it.sessionFetches.toInt(),
            ingests = it.ingests.toInt(),
            socketsOpened = it.socketsOpened.toInt(),
        )
    }

    /** Every request the account was sent, in order, kept only with [checks] on. */
    public fun requests(): List<LoggedRequest> = cloud.requests().map { it.public() }

    /** Forgets the requests sent and their counts. */
    public fun resetTraffic(): Unit = cloud.resetTraffic()

    /** Makes each of the next [count] root writes lose, as though another device wrote first. */
    public fun stealRaces(count: Int): Unit = cloud.stealRaces(count.toULong())

    /** Fails each of the next [count] requests at the transport before acting on it. */
    public fun dropRequests(count: Int): Unit = cloud.dropRequests(count.toULong())

    /** Acts on each of the next [count] requests and then fails it at the transport, the answer lost. */
    public fun loseAnswers(count: Int): Unit = cloud.loseAnswers(count.toULong())

    /** Fails every request and every socket at the transport, as with no network, or stops. */
    public fun setOffline(offline: Boolean): Unit = cloud.setOffline(offline)

    /** Answers each of the next [count] requests with a 503, doing nothing. */
    public fun serverErrors(count: Int): Unit = cloud.serverErrors(count.toULong())

    /** Answers each of the next [count] requests other than a token's with a 401, as for an expired session. */
    public fun refuseSessions(count: Int): Unit = cloud.refuseSessions(count.toULong())

    /** Answers every request that carries [session] with a 401, as once it expired. */
    public fun expireSession(session: SessionToken): Unit = cloud.expireSession(session.reveal())

    /** Answers every request that carries a session token the auth host issued so far with a 401. */
    public fun expireAllSessions(): Unit = cloud.expireAllSessions()

    /** Answers every session fetch with a 401, as for a device token that was revoked. */
    public fun revokeDevice(): Unit = cloud.revokeDevice()

    /** Answers each of the next [count] session fetches with a 503, as a busy auth host does. */
    public fun busyAuth(count: Int): Unit = cloud.busyAuth(count.toULong())

    /** Answers each of the next [count] root reads with the root before the latest move. */
    public fun serveStaleRoots(count: Int): Unit = cloud.serveStaleRoots(count.toULong())

    /** Answers each of the next [count] blob reads with a 200 and only the first half of the blob. */
    public fun truncateReads(count: Int): Unit = cloud.truncateReads(count.toULong())

    /** Answers every read of the blob [hash] with a 503, as a server failing one file would. */
    public fun refuseReadsOf(hash: FileHash): Unit = orIllegal { cloud.refuseReadsOf(hash.value) }

    /** Answers the reads of the blob [hash] again, after [refuseReadsOf]. */
    public fun allowReadsOf(hash: FileHash): Unit = orIllegal { cloud.allowReadsOf(hash.value) }

    /** Answers the next request with [status] and [body], doing nothing; queued in order. */
    public fun answerNext(status: Int, body: ByteArray = ByteArray(0)): Unit =
        cloud.answerNext(status.toUShort(), body)

    /** Whether a root write that asks to tell other devices sends a sync event to every open socket. */
    public var notifyOnRootWrite: Boolean = true
        set(notify) {
            cloud.setNotifyOnRootWrite(notify)
            field = notify
        }

    /** How many notification sockets are open. */
    public val openSockets: Int get() = cloud.openSockets().toInt()

    /** The headers of every notification socket handshake, in order. */
    public fun handshakes(): List<List<Header>> =
        cloud.handshakes().map { headers -> headers.map { Header(it.name, it.value) } }

    /** Tells every open notification socket that [device] sent [event], such as `SyncComplete`. */
    public fun announce(device: DeviceId, event: String = "SyncComplete"): Unit = cloud.announce(device.value, event)

    /** Closes every open notification socket from the account's side, as it does every few minutes. */
    public fun hangUp(): Unit = cloud.hangUp()

    /** Closes every open notification socket and lets go of the account; closing again does nothing. */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            cloud.hangUp()
            httpClient.dispatcher.executorService.shutdown()
            cloud.close()
        }
    }
}

/**
 * Items to add to a [FakeCloud] as another device would, written in one root write when
 * [FakeCloud.seed] returns. A parent defaults to the root.
 */
public class Seeding internal constructor(
    private val cloud: FakeCloud,
    internal val inner: FfiSeeding,
) {
    /** Adds a folder named [name] under [parent], and returns its id. */
    public fun folder(name: String, parent: Parent = Parent.Root): ItemId =
        minted { id -> inner.folder(id.value, name, parent.text()) }

    /** Adds a pdf named [name] under [parent] with [body] as its file, and returns its id. */
    public fun pdf(name: String, body: ByteArray, parent: Parent = Parent.Root): ItemId =
        minted { id -> inner.pdf(id.value, name, parent.text(), body) }

    /** Adds an epub named [name] under [parent] with [body] as its file, and returns its id. */
    public fun epub(name: String, body: ByteArray, parent: Parent = Parent.Root): ItemId =
        minted { id -> inner.epub(id.value, name, parent.text(), body) }

    /**
     * Adds a notebook named [name] under [parent] whose pages are the `.rm` files [pages], in
     * order, null for a page never drawn on, and returns its id and its pages' ids.
     */
    public fun notebook(
        name: String,
        pages: List<ByteArray?>,
        parent: Parent = Parent.Root,
    ): Pair<ItemId, List<PageId>> {
        val pageIds = pages.map { cloud.newPageId() }
        val listed = pageIds.zip(pages) { page, rm -> FfiNotebookPage(page.value, rm) }
        val id = minted { id -> inner.notebook(id.value, name, parent.text(), listed) }
        return id to pageIds
    }

    /** Adds a template named [name] under [parent] whose `.template` is [definition], and returns its id. */
    public fun template(name: String, definition: ByteArray, parent: Parent = Parent.Root): ItemId =
        minted { id -> inner.template(id.value, name, parent.text(), definition) }

    /**
     * Adds an item made of exactly [files], each named in full as the account lists it (such
     * as `<id>.metadata` or `<id>/<page>.rm`), under [id], and returns [id].
     */
    public fun item(id: ItemId, files: Map<String, ByteArray>): ItemId {
        inner.files(id.value, files.map { (name, bytes) -> FfiSeededFile(name, bytes) })
        return id
    }

    /**
     * Adds the account the benchmarks share, of [items] items: a tenth folders, half pdfs, and
     * the rest notebooks of one to three pages, each the next of [pages] in turn.
     */
    public fun sampleAccount(items: Int, pages: List<ByteArray>) {
        inner.sampleAccount(items.toUInt(), pages)
    }

    /** A new item id, minted in order, for [item]. */
    public fun newItemId(): ItemId = cloud.newItemId()

    private inline fun minted(add: (ItemId) -> Unit): ItemId {
        val id = cloud.newItemId()
        orIllegal { add(id) }
        return id
    }
}

/** An item's `.metadata` to edit, written back as another device would by [put]. */
public class MetadataEdit internal constructor(private val edit: FfiMetadataEdit) {
    /** Sets the name shown on the device. */
    public fun setName(name: String): MetadataEdit = apply { edit.setName(name) }

    /** Sets where the item lives. */
    public fun setParent(parent: Parent): MetadataEdit = apply { orIllegal { edit.setParent(parent.text()) } }

    /** Sets whether the item is starred. */
    public fun setStarred(starred: Boolean): MetadataEdit = apply { edit.setStarred(starred) }

    /** Sets whether the item is deleted. */
    public fun setDeleted(deleted: Boolean): MetadataEdit = apply { edit.setDeleted(deleted) }

    /** Sets when the item last changed, in milliseconds since the epoch. */
    public fun setLastModified(millis: Long): MetadataEdit = apply { edit.setLastModified(millis.toULong()) }

    /**
     * Writes the `.metadata` back, moving the generation, and returns the hash of the item's
     * new index; throws [IllegalStateException] if the account no longer has the item.
     */
    public fun put(): FileHash = FileHash.parse(orIllegal { edit.put() })
}

/** answers every request from the account, with no network between */
private class Answering(private val cloud: ULong) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        val method = when (request.method) {
            "GET" -> Method.GET
            "PUT" -> Method.PUT
            "POST" -> Method.POST
            else -> throw IOException("the fake cloud answers no ${request.method}")
        }
        val body = request.body?.let { sent -> Buffer().also(sent::writeTo).readByteArray() }
        val headers = request.headers.map { (name, value) -> name to value }
        val answered = Lanes.answer(cloud, LaneRequest(method, request.url.toString(), headers, body))
        return okhttp3.Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(answered.status)
            .message("")
            .body(answered.body.toResponseBody())
            .build()
    }
}

/** a notification socket the account opened */
private class CloudSocket(private val socket: FfiCloudSocket) : Socket {
    override suspend fun receive(): Frame = when (val frame = socket.receive()) {
        is FfiCloudFrame.Text -> Frame.Text(frame.text)
        is FfiCloudFrame.Binary -> Frame.Binary(frame.bytes)
        FfiCloudFrame.Closed -> Frame.Closed
    }

    override suspend fun close(): Unit = socket.hangUp()

    override fun release() {
        socket.hangUp()
        socket.destroy()
    }
}

private fun Request.ffi(): FfiCloudRequest = FfiCloudRequest(
    when (method) {
        Method.GET -> FfiCloudMethod.GET
        Method.PUT -> FfiCloudMethod.PUT
        Method.POST -> FfiCloudMethod.POST
    },
    url,
    headers.map { FfiCloudHeader(it.name, it.value) },
    body,
)

private fun FfiCloudItem.public(): CloudItem = CloudItem(
    id = ItemId.parse(id),
    hash = FileHash.parse(hash),
    name = name,
    kind = when (kind) {
        FfiCloudKind.DOCUMENT -> ItemKind.DOCUMENT
        FfiCloudKind.FOLDER -> ItemKind.FOLDER
        FfiCloudKind.TEMPLATE -> ItemKind.TEMPLATE
        null -> null
    },
    parent = parent?.let(::parentOf),
    deleted = deleted,
)

private fun FfiLoggedRequest.public(): LoggedRequest = LoggedRequest(
    method = when (method) {
        FfiCloudMethod.GET -> Method.GET
        FfiCloudMethod.PUT -> Method.PUT
        FfiCloudMethod.POST -> Method.POST
    },
    url = url,
    headers = headers.map { Header(it.name, it.value) },
    body = body,
    status = status?.toInt(),
)

private fun Parent.text(): String = when (this) {
    Parent.Root -> ""
    Parent.Trash -> "trash"
    is Parent.Folder -> id.value
}

private fun parentOf(text: String): Parent = when (text) {
    "" -> Parent.Root
    "trash" -> Parent.Trash
    else -> Parent.Folder(ItemId.parse(text))
}

/** what [work] gives, with a failure to reach the account thrown as a [TransportException] */
private inline fun <T> unreachableAsTransport(work: () -> T): T = try {
    work()
} catch (unreachable: FfiCloudException.Unreachable) {
    throw TransportException(unreachable.description, unreachable)
}

/**
 * what [work] gives, with an argument that is not what it names thrown as an
 * [IllegalArgumentException] and a change the account could not make as an
 * [IllegalStateException]
 */
private inline fun <T> orIllegal(work: () -> T): T = try {
    work()
} catch (invalid: FfiCloudException.Invalid) {
    throw IllegalArgumentException(invalid.description, invalid)
} catch (unchanged: FfiCloudException.Unchanged) {
    throw IllegalStateException(unchanged.description, unchanged)
}
