package cc.hafa.rmapikt.ffi

import com.sun.jna.Pointer

/**
 * How many bytes it takes for crossing by address to be cheaper than crossing with the call:
 * the bindings carry a byte array through a loop over its bytes on the core's side, and
 * crossing by address costs a call or two more. The core's own number, so both sides agree.
 */
private val parkedSize: Int by lazy { parkedFrom().toInt() }

/**
 * The bytes the core handed out: the ones that came with the call, or a copy of the ones it
 * left in its own memory, made in one move before letting them go.
 */
internal fun Payload.bytes(): ByteArray = when (this) {
    is Payload.Inline -> bytes
    is Payload.Parked -> held.use {
        ByteArray(size.toInt()).also { Pointer(address.toLong()).read(0L, it, 0, it.size) }
    }
    is Payload.Lent -> error("the core lends no bytes")
}

/** bytes the core copies into its own memory by being told where that is */
private class Lending(private val bytes: ByteArray) : LentBytes {
    override fun copyTo(address: ULong) {
        Pointer(address.toLong()).write(0L, bytes, 0, bytes.size)
    }
}

/**
 * Bytes on their way to the core: with the call when few, and otherwise copied by the core
 * in one move. The bindings ask for this more than once for a value they send, so it copies
 * nothing itself.
 */
internal fun payload(bytes: ByteArray): Payload =
    if (bytes.size < parkedSize) Payload.Inline(bytes) else Payload.Lent(Lending(bytes), bytes.size.toULong())
