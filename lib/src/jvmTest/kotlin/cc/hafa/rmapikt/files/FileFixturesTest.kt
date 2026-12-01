package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.files.page.InstallId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The files under `testdata/files`, each read and written back, must give the bytes the core
 * writes for them (the `.written.json` beside each, made by the ffi crate's tests).
 */
class FileFixturesTest {
    private val directory = File(checkNotNull(System.getProperty("rmapi.testdata.files")))

    private fun read(name: String): ByteArray = directory.resolve(name).readBytes()

    private fun assertWrittenAsTheCore(name: String, written: ByteArray) {
        assertEquals(read(name.replace(".json", ".written.json")).decodeToString(), written.decodeToString(), name)
    }

    @Test
    fun eachFileIsWrittenBackAsTheCoreWritesIt() {
        assertWrittenAsTheCore("metadata.json", Metadata.parse(read("metadata.json")).toBytes())
        assertWrittenAsTheCore("content.json", DocumentContent.parse(read("content.json")).toBytes())
        assertWrittenAsTheCore("template.json", Template.parse(read("template.json")).toBytes())
        assertWrittenAsTheCore("highlights.json", PageHighlights.parse(read("highlights.json")).toBytes())
        assertWrittenAsTheCore("pagemetadata.json", PageMetadata.parse(read("pagemetadata.json")).toBytes())
    }

    @Test
    fun aHighlightKeepsWholeAndFractionalNumbersApart() {
        val highlights = PageHighlights.parse(read("highlights.json"))
        val (first, second) = highlights.highlights.single()
        val rect = first.rects.single()
        val texts = listOf(rect.x, rect.y, rect.width, rect.height).map { it.text }
        assertEquals(listOf("72", "1.0", "120.5", "15"), texts)
        assertEquals("72.0", second.rects.single().x.text)
        val moved = first.copy(rects = listOf(rect.copy(x = JsonNumber.of(73L))))
        val rebuilt = PageHighlights().addHighlight(listOf(moved))
        assertEquals(
            """{"highlights":[[{"text":"a quoted line,","color":3,"start":1024,"length":14,""" +
                """"rects":[{"x":73,"y":1.0,"width":120.5,"height":15}]}]]}""",
            rebuilt.toBytes().decodeToString(),
        )
    }

    @Test
    fun aDocumentsNestedValuesReadAsTypes() {
        val content = DocumentContent.parse(read("content.json"))
        val pageList = assertNotNull(content.pageList)
        assertEquals(CrdtStamp(1, 12), pageList.lastOpened.timestamp)
        assertEquals("-1", pageList.original.value.text)
        val (first, second) = pageList.pages
        assertEquals(PageId.parse("0f0a7c9e-4a77-4c0e-9a0c-6a8b0b1d2e3f"), first.id)
        assertEquals(Timestamped(CrdtStamp(1, 2), "ba"), first.idx)
        assertEquals("0", first.redir?.value?.text)
        assertEquals("120.5", first.verticalScroll?.value?.text)
        assertEquals(CrdtStamp(1, 4), second.idx.timestamp)
        assertEquals("1700000300000", second.modified)
        assertEquals("P Lines small", second.template?.value)
        val author = pageList.authors.orEmpty().single()
        assertEquals(AuthorUuid.Id(InstallId.parse("4f6c1d2e-3a4b-4c5d-8e9f-0a1b2c3d4e5f")), author.uuid)
        assertEquals(1, author.author)
        val transform = assertNotNull(content.transform)
        assertEquals(listOf("1", "1.5", "1"), listOf(transform.m11, transform.m22, transform.m33).map { it?.text })
        val keyboard = assertNotNull(content.keyboardMetadata)
        assertEquals(1, keyboard.count)
        assertEquals("1700000000.5", keyboard.timestamp.text)
        assertEquals("1700000500000", content.tags.orEmpty().single().timestamp?.text)
        assertEquals("1700000400000", content.pageTags.orEmpty().single().timestamp.text)
    }

    @Test
    fun aTemplatesItemsAndConstantsReadAsWritten() {
        val template = Template.parse(read("template.json"))
        assertEquals(2, template.constants.orEmpty().size)
        assertEquals("120.5", template.constants.orEmpty()[1]["margin"].toString())
        assertEquals(1, template.items.size)
    }
}
