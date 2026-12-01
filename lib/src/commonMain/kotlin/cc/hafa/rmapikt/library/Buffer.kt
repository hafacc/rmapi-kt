package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.FileHash
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.ffi.ITEM_ID
import cc.hafa.rmapikt.ffi.ViewBuffer
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.FileRole

private const val KIND = 3
private const val HEADER = 32
private const val ITEM = 112
private const val TEXT = 8
private const val FILE = 64

private val ROLES = listOf(
    FileRole.Content,
    FileRole.Metadata,
    FileRole.PageData,
    FileRole.Body(BodyKind.PDF),
    FileRole.Body(BodyKind.EPUB),
    FileRole.Template,
)

/** a buffer of kind 3 from `rmapi::views`, read by offset */
internal class ItemsBuffer(bytes: ByteArray) : ViewBuffer(bytes, KIND, HEADER) {
    val number: Long get() = u64(8)
    val stamp: Int get() = u32(16)
    val whole: Boolean get() = u8(20) == 1
    val count: Int get() = u32(24)
    val removedCount: Int get() = u32(28)

    fun item(index: Int): Int = HEADER + index * ITEM

    fun removed(index: Int): ItemId = itemId(HEADER + count * ITEM + index * ITEM_ID)
}

/** one item record of a buffer, read when asked */
@Suppress("MagicNumber")
internal class ItemRecord(private val buffer: ItemsBuffer, private val at: Int) {
    val id: ItemId = buffer.itemId(at)
    val name: String by lazy { buffer.text(at + 80).orEmpty() }
    private val flags: Int get() = buffer.u8(at + 100)
    val isFolder: Boolean get() = flags and 1 != 0
    val isTemplate: Boolean get() = flags and 64 != 0
    val starred: Boolean get() = flags and 2 != 0
    val unreadable: Boolean get() = flags and 128 != 0
    val hash: FileHash? get() = if (flags and 4 != 0) buffer.hash(at + 32) else null
    val accountSizeBytes: Long get() = buffer.u64(at + 64)
    val modifiedAt: Long get() = buffer.u64(at + 72)
    val fileType: Int get() = buffer.u8(at + 101)
    val parentKind: Int get() = buffer.u8(at + 102)
    val parentId: ItemId get() = buffer.itemId(at + 16)
    val top: Int get() = buffer.u8(at + 103)
    val lastOpenedIndex: Int? get() = if (flags and 32 != 0) buffer.u32(at + 104) else null
    val tags: List<String> by lazy { buffer.list(at + 88, TEXT).map { buffer.text(it).orEmpty() } }

    /** each file with its name, hash and size */
    val files: List<Triple<FileName, FileHash, Long>> by lazy {
        buffer.list(at + 92, FILE).map { file ->
            val name = when (buffer.u8(file)) {
                0 -> FileName.Role(ROLES[buffer.u8(file + 1)])
                1 -> FileName.Page(buffer.pageId(file + 8))
                2 -> FileName.PageMetadata(buffer.pageId(file + 8))
                3 -> FileName.Highlights(buffer.pageId(file + 8))
                else -> FileName.Other(buffer.text(file + 8).orEmpty())
            }
            Triple(name, buffer.hash(file + 24), buffer.u64(file + 56))
        }
    }
}
