package cc.hafa.rmapikt.testing

import cc.hafa.rmapikt.testing.ffi.cloudLaneAnswer
import cc.hafa.rmapikt.testing.ffi.cloudLaneNew
import cc.hafa.rmapikt.testing.ffi.cloudLaneRequest
import cc.hafa.rmapikt.testing.ffi.cloudLaneResponse
import cc.hafa.rmapikt.platform.Method
import com.sun.jna.Pointer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue

/** the room a lane's buffers are given, and are given back once a large request or answer is done */
private const val ROOM = 64 * 1024

/** the four bytes a count or a length takes */
private const val COUNT_BYTES = 4

/** the bytes ahead of an answer's body: what it is, and its status */
private const val ANSWER_HEAD = 3
private const val ANSWERED = 0
private const val UNREACHABLE = 1

/** a request as a lane packs it: the method, the url, the headers and the body */
internal class LaneRequest(
    val method: Method,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray?,
)

/** an answer out of a lane */
internal class LaneAnswer(val status: Int, val body: ByteArray)

/** a lane of the Rust cloud: its number, and where its buffers are and how large */
private class Lane(val number: ULong) {
    var request: Pointer? = null
    var requestRoom = 0
    var response: Pointer? = null
    var responseRoom = 0
}

/**
 * Answers requests in one call into the Rust cloud each, packing a request into a lane's
 * buffer by address and reading its answer out the same way; each request at once takes a lane
 * of its own, and lanes are kept for the next.
 */
internal object Lanes {
    private val free = ConcurrentLinkedQueue<Lane>()

    /** the cloud numbered [cloud]'s answer to [request], throwing [IOException] where it failed at the transport */
    fun answer(cloud: ULong, request: LaneRequest): LaneAnswer {
        val packed = pack(request)
        val lane = free.poll() ?: Lane(cloudLaneNew())
        try {
            val sent = lane.requestFor(packed.size)
            sent.write(0, packed, 0, packed.size)
            val length = cloudLaneAnswer(cloud, lane.number, packed.size.toULong())
            check(length != Long.MIN_VALUE) { "the cloud's lane was in use" }
            val answered = if (length < 0) lane.responseFor(-length) else checkNotNull(lane.response)
            val size = kotlin.math.abs(length).toInt()
            val head = ByteArray(minOf(ANSWER_HEAD, size)).also { answered.read(0, it, 0, it.size) }
            val answer = when (head.first().toInt()) {
                ANSWERED -> {
                    val body = ByteArray(size - ANSWER_HEAD)
                    answered.read(ANSWER_HEAD.toLong(), body, 0, body.size)
                    LaneAnswer((head[1].toInt() and 0xff) or ((head[2].toInt() and 0xff) shl Byte.SIZE_BITS), body)
                }
                else -> {
                    val text = ByteArray(size - 1).also { answered.read(1, it, 0, it.size) }.toString(Charsets.UTF_8)
                    if (head.first().toInt() == UNREACHABLE) throw IOException(text) else error(text)
                }
            }
            lane.shrink()
            return answer
        } finally {
            free.add(lane)
        }
    }

    private fun Lane.requestFor(size: Int): Pointer {
        val held = request
        return if (held != null && size <= requestRoom) {
            held
        } else {
            requestRoom = maxOf(size, ROOM)
            Pointer(cloudLaneRequest(number, requestRoom.toULong()).toLong()).also { request = it }
        }
    }

    private fun Lane.responseFor(size: Long): Pointer {
        responseRoom = maxOf(size.toInt(), ROOM)
        return Pointer(cloudLaneResponse(number, responseRoom.toULong()).toLong()).also { response = it }
    }

    /** gives a lane's buffers their usual room back after a large request or answer */
    private fun Lane.shrink() {
        if (requestRoom > ROOM) {
            requestRoom = ROOM
            request = Pointer(cloudLaneRequest(number, ROOM.toULong()).toLong())
        }
        if (responseRoom > ROOM) responseFor(ROOM.toLong())
    }

    private fun pack(request: LaneRequest): ByteArray {
        val url = request.url.toByteArray()
        val headers = request.headers.map { (name, value) -> name.toByteArray() to value.toByteArray() }
        val body = request.body
        val size = 1 + COUNT_BYTES + url.size + COUNT_BYTES +
            headers.sumOf { (name, value) -> 2 * COUNT_BYTES + name.size + value.size } +
            1 + (body?.let { COUNT_BYTES + it.size } ?: 0)
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(
            when (request.method) {
                Method.GET -> 0
                Method.PUT -> 1
                Method.POST -> 2
            }.toByte(),
        )
        buffer.putInt(url.size).put(url)
        buffer.putInt(headers.size)
        for ((name, value) in headers) buffer.putInt(name.size).put(name).putInt(value.size).put(value)
        if (body == null) {
            buffer.put(0)
        } else {
            buffer.put(1).putInt(body.size).put(body)
        }
        return buffer.array()
    }
}
