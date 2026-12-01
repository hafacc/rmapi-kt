package cc.hafa.rmapikt.library

import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The library buffer read as testdata/views/library-*.txt says the Rust reader reads it. */
class ItemsBufferTest {
    private val views = File(checkNotNull(System.getProperty("rmapi.testdata.views")))

    @Test
    fun wholeLibraryReadsAsItsFixture() {
        check("library-whole")
    }

    @Test
    fun changesReadAsTheirFixture() {
        check("library-changes")
    }

    private fun check(name: String) {
        val hex = views.resolve("$name.hex").readText().filterNot(Char::isWhitespace)
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(views.resolve("$name.txt").readText(), text(ItemsBuffer(bytes)))
    }

    @Suppress("MagicNumber")
    private fun text(buffer: ItemsBuffer): String = buildString {
        val whole = if (buffer.whole) "whole" else "changes"
        appendLine("library ${buffer.stamp.toUInt()} ${buffer.number.toULong()} $whole")
        for (index in 0 until buffer.count) {
            val record = ItemRecord(buffer, buffer.item(index))
            val kind = if (record.isFolder) "folder" else listOf("pdf", "epub", "notebook")[record.fileType]
            val parent = when (record.parentKind) {
                0 -> "root"
                1 -> "trash"
                2 -> "folder ${record.parentId}"
                else -> "missing ${record.parentId}"
            }
            val top = listOf("root", "trash", "stray")[record.top]
            val flags = buffer.u8(buffer.item(index) + 100)
            val tags = record.tags.joinToString(" ") { JsonPrimitive(it).toString() }
            appendLine(
                "item ${record.id} $kind parent $parent top $top hash ${record.hash ?: "-"} " +
                    "size ${record.accountSizeBytes.toULong()} modified ${record.modifiedAt} " +
                    "starred ${record.starred} pdf ${flags and 8 != 0} epub ${flags and 16 != 0} " +
                    "opened ${record.lastOpenedIndex ?: "-"} " +
                    "name ${JsonPrimitive(record.name)} tags [$tags]",
            )
            for ((file, hash, size) in record.files) {
                appendLine("file ${file.spelled(record.id)} $hash $size")
            }
        }
        for (index in 0 until buffer.removedCount) {
            appendLine("removed ${buffer.removed(index)}")
        }
    }
}
