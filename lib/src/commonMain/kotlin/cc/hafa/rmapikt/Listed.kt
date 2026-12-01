package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiItemKind
import cc.hafa.rmapikt.ffi.FfiListedFiles
import cc.hafa.rmapikt.ffi.FfiRef
import cc.hafa.rmapikt.ffi.ItemListing
import cc.hafa.rmapikt.ffi.ViewBuffer
import cc.hafa.rmapikt.files.Metadata
import cc.hafa.rmapikt.files.public

private const val KIND = 4
private const val HEADER = 16
private const val ITEM = 152
private const val FLAG_ABSENT = 2
private val KINDS = listOf(FfiItemKind.FOLDER, FfiItemKind.DOCUMENT, FfiItemKind.TEMPLATE)

/** a buffer of kind 4 from `rmapi::views`, read by offset */
internal class ListingBuffer(bytes: ByteArray) : ViewBuffer(bytes, KIND, HEADER) {
    val count: Int get() = u32(8)

    fun item(index: Int): Int = HEADER + index * ITEM
}

/** the `.metadata` fields of one item of a listing, read from its buffer when asked */
@Suppress("MagicNumber")
internal class ListedMetadata(private val buffer: ListingBuffer, private val at: Int) {
    val name: String get() = buffer.text(at + 64).orEmpty()
    val parent: Parent
        get() = when (buffer.u8(at + 137)) {
            0 -> Parent.Root
            1 -> Parent.Trash
            else -> Parent.Folder(buffer.itemId(at + 48))
        }
    val kind: ItemKind get() = KINDS[buffer.u8(at + 136)].public()
    val starred: Boolean get() = buffer.u8(at + 138) == 1
    val lastModified: Long get() = buffer.u64(at + 72)
    val createdTime: Long? get() = if (buffer.u8(at + 144) and 1 != 0) buffer.u64(at + 80) else null
    val lastOpened: Long? get() = if (buffer.u8(at + 144) and 2 != 0) buffer.u64(at + 88) else null
    val source: String? get() = buffer.text(at + 96)
    val extra: String? get() = buffer.text(at + 104)
    val lastOpenedPage: Int? get() = buffer.f64(at + 120).takeUnless { it.isNaN() }?.toInt()
    val version: Long? get() = buffer.f64(at + 128).takeUnless { it.isNaN() }?.toLong()
    val deleted: Boolean? get() = flag(139)
    val metadataModified: Boolean? get() = flag(140)
    val modified: Boolean? get() = flag(141)
    val synced: Boolean? get() = flag(142)
    val isNew: Boolean? get() = flag(143)

    private fun flag(field: Int): Boolean? = buffer.u8(at + field).takeUnless { it == FLAG_ABSENT }?.let { it == 1 }
}

/**
 * each item of [listing], with its metadata read from the buffer and the objects of [files]
 * made only when an edit or the content needs one
 */
@Suppress("MagicNumber")
internal fun listedItems(listing: ItemListing, files: FfiListedFiles): List<ListedItem> {
    val buffer = ListingBuffer(listing.bytes)
    return List(buffer.count) { index ->
        val at = buffer.item(index)
        val ref = FfiRef(buffer.itemId(at), buffer.hash(at + 16), KINDS[buffer.u8(at + 136)])
        val metadata = Metadata({ checkNotNull(files.metadata(index.toUInt())) }, ListedMetadata(buffer, at))
        val read = buffer.u32(at + 112) != -1
        ListedItem(ref.public(), metadata) { if (read) files.content(index.toUInt())?.public() else null }
    }
}
