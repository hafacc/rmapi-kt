package cc.hafa.rmapikt.ffi

import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.PageId

private const val FORMAT_VERSION = 3
private const val HASH = 32
private const val ABSENT = -1
private const val BYTE_MASK = 0xff
private const val HEX_DIGITS = "0123456789abcdef"
private const val NIBBLE = 4
private const val LOW_NIBBLE = 0xf
private const val BITS_PER_BYTE = 8
private const val INT_BYTES = 4
private const val LONG_BYTES = 8

/** the bytes of an item id */
internal const val ITEM_ID = 16

/** the byte indexes a uuid's text has a dash before */
private val UUID_DASHES = setOf(4, 6, 8, 10)

/** a buffer of [kind] from `rmapi::views`, its header [header] bytes, read by offset */
@Suppress("TooManyFunctions")
internal open class ViewBuffer(private val bytes: ByteArray, kind: Int, header: Int) {
    init {
        require(
            bytes.size >= header &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'M'.code.toByte() &&
                u8(2) == kind &&
                u8(3) == FORMAT_VERSION &&
                u32(INT_BYTES) == bytes.size,
        ) { "not a buffer of kind $kind, format $FORMAT_VERSION" }
    }

    fun u8(at: Int): Int = bytes[at].toInt() and BYTE_MASK

    fun u32(at: Int): Int = (0 until INT_BYTES).fold(0) { value, index ->
        value or (u8(at + index) shl (index * BITS_PER_BYTE))
    }

    fun u64(at: Int): Long = (0 until LONG_BYTES).fold(0L) { value, index ->
        value or (u8(at + index).toLong() shl (index * BITS_PER_BYTE))
    }

    fun f32(at: Int): Float = Float.fromBits(u32(at))

    fun f64(at: Int): Double = Double.fromBits(u64(at))

    fun text(at: Int): String? {
        val offset = u32(at)
        return if (offset == ABSENT) null else bytes.decodeToString(offset, offset + u32(at + INT_BYTES))
    }

    /** the start of each entry of the list whose offset is at [at] */
    fun list(at: Int, entry: Int): List<Int> {
        val offset = u32(at)
        return if (offset == ABSENT) emptyList() else List(u32(offset)) { offset + INT_BYTES + it * entry }
    }

    private fun hex(at: Int, count: Int, dashes: Set<Int>): String = buildString {
        for (index in 0 until count) {
            if (index in dashes) append('-')
            val byte = u8(at + index)
            append(HEX_DIGITS[byte shr NIBBLE]).append(HEX_DIGITS[byte and LOW_NIBBLE])
        }
    }

    fun uuid(at: Int): String = hex(at, ITEM_ID, UUID_DASHES)

    fun itemId(at: Int): ItemId = ItemId(uuid(at))

    fun pageId(at: Int): PageId = PageId(uuid(at))

    fun hash(at: Int): FileHash = FileHash(hex(at, HASH, emptySet()))
}

/** every item of a library and its version, a buffer of kind 3 */
internal class LibraryItems(val bytes: ByteArray)

/** the changed items, removed ids and new version of a library, a buffer of kind 3 */
internal class LibraryChanges(val bytes: ByteArray)

/** the account's items with the files that were read, a buffer of kind 4 */
internal class ItemListing(val bytes: ByteArray)

/** what a page shows differently since a version, a buffer of kind 1 */
internal class PageChanges(val bytes: ByteArray)

/** what a template draws on a page, a buffer of kind 5 */
internal class TemplateMarks(val bytes: ByteArray)
