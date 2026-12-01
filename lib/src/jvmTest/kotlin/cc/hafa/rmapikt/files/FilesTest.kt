package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.ContentEditException
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.passMillisecond
import cc.hafa.rmapikt.files.page.Color
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PAGE_A = "aaaaaaaa-0000-4000-8000-000000000000"
private const val PAGE_B = "bbbbbbbb-0000-4000-8000-000000000000"
private const val PAGE_C = "cccccccc-0000-4000-8000-000000000000"
private const val PAGE_D = "dddddddd-0000-4000-8000-000000000000"

/** a pdf's or epub's `.content` with the old format's `pages` list of [pages] and no `cPages` */
private fun legacyContent(fileType: String, pages: List<String>): ByteArray {
    val ids = pages.joinToString(",") { "\"$it\"" }
    val map = pages.indices.joinToString(",")
    return (
        """{"coverPageNumber":-1,"documentMetadata":{},"extraMetadata":{},""" +
            """"fileType":"$fileType","fontName":"","formatVersion":1,"lineHeight":-1,""" +
            """"orientation":"portrait","originalPageCount":${pages.size},"pageCount":${pages.size},""" +
            """"pages":[$ids],"redirectionPageMap":[$map],"textAlignment":"justify","textScale":1}"""
        ).toByteArray()
}

private fun page(text: String): PageId = PageId.parse(text)

class FilesTest {
    private val notebook = (
        """{"coverPageNumber":0,"documentMetadata":{},"extraMetadata":{},""" +
            """"fileType":"notebook","fontName":"","formatVersion":2,"lineHeight":-1,""" +
            """"orientation":"portrait","pageCount":0,"textAlignment":"justify","textScale":1,""" +
            """"cPages":{"lastOpened":{"timestamp":"1:1","value":""},""" +
            """"original":{"timestamp":"0:0","value":-1},"pages":[],""" +
            """"uuids":[{"first":"11111111-2222-4333-8444-555555555555","second":1}]},"customField":7}"""
        ).toByteArray()

    @Test
    fun metadataKeepsWhatItDoesNotReadAndChainsItsSetters() {
        val metadata = Metadata.newItem("notes", Parent.Root, ItemKind.DOCUMENT)
        assertFalse(metadata.hasEdits)
        val edited = metadata.setName("renamed").setStarred(true).setExtra("mine", JsonPrimitive(3))
        assertTrue(edited.hasEdits)
        val read = Metadata.parse(edited.toBytes())
        assertEquals("renamed", read.name)
        assertTrue(read.starred)
        assertEquals(JsonPrimitive(3), read.extra["mine"])
        assertEquals(Parent.Root, read.parent)
        assertEquals(ItemKind.DOCUMENT, read.kind)
        assertFailsWith<IllegalArgumentException> { Metadata.parse("{".toByteArray()) }
    }

    @Test
    fun aMergeKeepsTheNewerEditOfEachField() {
        val base = Metadata.newItem("notes", Parent.Root, ItemKind.DOCUMENT)
        val older = base.copy().setName("older")
        passMillisecond()
        val newer = base.copy().setStarred(true)
        assertEquals(emptyList(), older.merge(newer))
        assertEquals("older", older.name)
        assertTrue(older.starred)
        assertEquals("notes", newer.name)
    }

    @Test
    fun aMergeHoldsTheMergedFileAndNamesTheFieldsBothChanged() {
        val base = Metadata.newItem("notes", Parent.Root, ItemKind.DOCUMENT)
        val theirs = base.copy().setName("theirs")
        passMillisecond()
        val ours = base.copy().setName("ours").setStarred(true)
        assertEquals(listOf("visibleName"), ours.merge(theirs))
        assertEquals("ours" to true, ours.name to ours.starred)
        assertEquals("theirs", theirs.name)
    }

    @Test
    fun aPagesSidecarsAreEditedAndMergedLikeTheOtherFiles() {
        val data = PageData(listOf("Blank"))
        assertFailsWith<IllegalArgumentException> { data.setTemplate(2, "Grid") }
        data.setTemplate(1, "Grid")
        assertEquals(listOf("Blank", "Grid"), data.templates)
        assertEquals(data.templates, PageData.parse(data.toBytes()).templates)
        assertFailsWith<IllegalArgumentException> { data.setTemplate(0, "two\nlines") }
        assertEquals(listOf("Blank", "Grid"), data.templates)

        val read = PageMetadata.parse(PageMetadata(listOf(PageLayer("Layer 1"))).toBytes())
        assertFalse(read.hasEdits)
        val renamed = read.copy().setLayer(0, PageLayer("Ink"))
        val added = read.copy().setLayer(1, PageLayer("Notes"))
        assertEquals(emptyList(), renamed.merge(added))
        assertEquals(listOf("Ink", "Notes"), renamed.layers.map { it.name })
        assertTrue(renamed.hasEdits)

        val line = HighlightFragment("a line", Color.YELLOW, 10, 6, listOf(HighlightRect(1.5, 2.0, 30.0, 4.0)))
        val word = HighlightFragment("word", Color.YELLOW, 20, 4, listOf(HighlightRect(1.5, 9.0, 8.0, 4.0)))
        val base = PageHighlights.parse(PageHighlights().addHighlight(listOf(line)).toBytes())
        val mine = base.copy().addHighlight(listOf(word))
        val theirs = base.copy().removeHighlight(listOf(line))
        mine.merge(theirs)
        assertEquals(listOf(listOf(word)), mine.highlights)
        assertEquals(emptyList(), theirs.highlights)
    }

    @Test
    fun aContentIsReadAsTheKindOfItsItem() {
        assertIs<DocumentContent>(Content.parse(notebook, ItemKind.DOCUMENT))
        assertIs<FolderContent>(Content.parse("{}".toByteArray(), ItemKind.FOLDER))
        assertIs<TemplateContent>(Content.parse("{}".toByteArray(), ItemKind.TEMPLATE, readAt = 0))
    }

    @Test
    fun aTemplateKeepsAScreenItHasNoNameFor() {
        val screens = listOf(SupportedScreen.Rm2, SupportedScreen.RmPaperPro, SupportedScreen.Other("rm3"))
        val read = Template.parse(Template.create("Grid").setSupportedScreens(screens).toBytes())
        assertEquals(screens, read.supportedScreens)
    }

    @Test
    fun aNotebooksPagesAreAddedMovedAndDeleted() {
        val content = DocumentContent.parse(notebook)
        assertEquals(DocumentKind.NOTEBOOK, content.fileType)
        assertEquals(Orientation.Portrait, content.orientation)
        val first = content.addPage(PagePosition.END)
        val second = content.addPageAfter(first)
        val third = content.addPage(PagePosition.START)
        assertEquals(listOf(third, first, second), content.pageOrder)
        content.movePageAfter(third, second).deletePage(first)
        assertEquals(listOf(second, third), content.pageOrder)
        content.addPageTag(second, "star")
        assertEquals(listOf("star" to second), content.pageTags?.map { it.name to it.page })

        val missing = PageId.parse("cccccccc-dddd-4eee-8fff-999999999999")
        val failed = assertFailsWith<ContentEditException.PageNotFound> { content.deletePage(missing) }
        assertEquals(missing, failed.page)

        val read = DocumentContent.parse(content.toBytes())
        assertEquals(listOf(second, third), read.pageOrder)
        assertEquals(JsonPrimitive(7), read.extra["customField"])
    }

    @Test
    fun anEmptyDocumentsContentIsMadeOfAKind() {
        val content = DocumentContent.create(DocumentKind.PDF)
        assertEquals(DocumentKind.PDF, content.fileType)
        assertEquals(emptyList(), content.pageOrder)
        assertFalse(content.hasEdits)
        val page = content.addPage(PagePosition.END)
        assertEquals(listOf(page), DocumentContent.parse(content.toBytes()).pageOrder)
    }

    @Test
    fun aFileReadLaterThanAnEditOverwritesIt() {
        val older = DocumentContent.parse(notebook).setField(ContentField.FontName("older"))
        val written = DocumentContent.parse(notebook).setField(ContentField.FontName("newer")).toBytes()
        val readBefore = DocumentContent.parse(written, readAt = 0)
        assertEquals("older", older.copy().also { it.merge(readBefore) }.fontName)
        val readAfter = DocumentContent.parse(written, readAt = Long.MAX_VALUE)
        older.merge(readAfter)
        assertEquals("newer", older.fontName)
        val folder = FolderContent.parse("{}".toByteArray(), readAt = 0)
        assertEquals(null, folder.tags)
        val template = TemplateContent.parse("{}".toByteArray(), readAt = 0)
        assertFalse(template.hasEdits)
        assertEquals("Grid", Template.parse(Template.create("Grid").toBytes(), readAt = 0).name)
    }

    @Test
    fun aPageListOrdersItsPagesAsTheTabletDoes() {
        val content = (
            """{"coverPageNumber":0,"documentMetadata":{},"extraMetadata":{},""" +
                """"fileType":"notebook","fontName":"","formatVersion":2,"lineHeight":-1,""" +
                """"orientation":"portrait","pageCount":0,"textAlignment":"justify","textScale":1,""" +
                """"cPages":{"lastOpened":{"timestamp":"1:1","value":""},""" +
                """"original":{"timestamp":"0:0","value":-1},"pages":[""" +
                """{"id":"$PAGE_D","idx":{"timestamp":"1:4","value":"bb"}},""" +
                """{"id":"$PAGE_C","idx":{"timestamp":"2:3","value":"ba"}},""" +
                """{"id":"$PAGE_B","idx":{"timestamp":"1:2","value":"ba"}},""" +
                """{"id":"$PAGE_A","idx":{"timestamp":"1:1","value":"ba"},"deleted":{"timestamp":"1:5","value":1}}""" +
                """],"uuids":[{"first":"BBBBBBBB-2222-4333-8444-555555555555","second":1},""" +
                """{"first":"aaaaaaaa-2222-4333-8444-555555555555","second":2}]}}"""
            ).toByteArray()
        val pageList = assertNotNull(DocumentContent.parse(content).pageList)
        assertEquals(listOf(PAGE_C, PAGE_B, PAGE_D), pageList.ordered().map { it.id.value })
    }

    @Test
    fun aDocumentsFieldsAreSetOneAtATime() {
        val content = DocumentContent.parse(notebook)
            .setField(ContentField.Orientation(Orientation.Landscape))
            .setField(ContentField.TextAlignment(TextAlignment.Justify))
            .setField(ContentField.Zoom(Zoom.FitToWidth))
            .setField(ContentField.BackgroundFilter(BackgroundFilter.Other("sepia")))
            .addTag("read")
        assertEquals(Orientation.Landscape, content.orientation)
        assertEquals(TextAlignment.Justify, content.textAlignment)
        assertEquals(Zoom.FitToWidth, content.zoom)
        assertEquals(CoverPage.Page(0), content.cover)
        assertEquals(CoverPage.LastVisited, content.setField(ContentField.Cover(CoverPage.LastVisited)).cover)
        assertEquals(BackgroundFilter.Other("sepia"), content.backgroundFilter)
        assertEquals(listOf("read"), content.tags?.map { it.name })
        assertEquals(listOf("read"), content.removeTag("absent").tags?.map { it.name })
    }

    @Test
    fun aTemplateIsMadeEditedAndRead() {
        val items = JsonArray(listOf(JsonPrimitive("a line")))
        val template = Template.create("Grid", Orientation.Landscape).setAuthor("me").setItems(items)
        val read = Template.parse(template.toBytes())
        assertEquals("Grid", read.name)
        assertEquals("me", read.author)
        assertEquals(Orientation.Landscape, read.orientation)
        assertEquals(items, read.items)
        assertNull(read.constants)
    }

    @Test
    fun pageDataListsATemplatePerPage() {
        val data = PageData(listOf("Blank", "Lined"))
        assertEquals("Blank\nLined\n", data.toBytes().decodeToString())
        assertEquals(data.templates, PageData.parse(data.toBytes()).templates)
        assertFailsWith<IllegalArgumentException> { PageData(listOf("two\nlines")) }
    }

    @Test
    fun aFolderAndATemplatesContentRoundTrip() {
        val folder = FolderContent.parse("{}".toByteArray()).addTag("work")
        assertEquals(listOf("work"), FolderContent.parse(folder.toBytes()).tags?.map { it.name })
        val template = TemplateContent.parse("""{"a":1}""".toByteArray())
        assertContentEquals(template.toBytes(), TemplateContent.parse(template.toBytes()).toBytes())
    }

    @Test
    fun theRawSettersWriteTheirKeys() {
        val pageA = page(PAGE_A)
        val tags = listOf(Tag("read", JsonNumber.of(5L)))
        val pageTags = listOf(PageTag("star", pageA, JsonNumber.of(6L)))
        val book = BookInfo(listOf("an author"), "a title", null, null, JsonObject(mapOf("isbn" to JsonPrimitive("1"))))
        val transform = Transform(JsonNumber.of(1L), null, null, null, JsonNumber.of(1.5), null, null, null, null)
        val keyboard = KeyboardMetadata(2, JsonNumber.of(9L))
        val content = DocumentContent.create(DocumentKind.NOTEBOOK)
            .setFileType(DocumentKind.PDF)
            .setBookInfo(book)
            .setExtraMetadata(JsonObject(mapOf("LastPen" to JsonPrimitive("Finelinerv2"))))
            .setTags(tags)
            .setPageTags(pageTags)
            .setFormatVersion(3)
            .setLastOpenedPage(1)
            .setRawPageCount(4)
            .setOriginalPageCount(2)
            .setRawPages(listOf(pageA))
            .setRedirectionPageMap(listOf(0L))
            .setSizeInBytes("12")
            .setDummyDocument(false)
            .setTransform(transform)
            .setKeyboardMetadata(keyboard)
        val read = DocumentContent.parse(content.toBytes())
        assertEquals(DocumentKind.PDF, read.fileType)
        assertEquals(book, read.bookInfo)
        assertEquals(JsonPrimitive("Finelinerv2"), read.extraMetadata["LastPen"])
        assertEquals(tags, read.tags)
        assertEquals(pageTags, read.pageTags)
        assertEquals(3L, read.formatVersion)
        assertEquals(1, read.lastOpenedPage)
        assertEquals(4L, read.pageCount)
        assertEquals(2L, read.originalPageCount)
        assertEquals(listOf(pageA), read.pages)
        assertEquals(listOf(0), read.redirectionPageMap)
        assertEquals("12", read.sizeInBytes)
        assertEquals(false, read.dummyDocument)
        assertEquals(transform, read.transform)
        assertEquals(keyboard, read.keyboardMetadata)

    }

    @Test
    fun theRawSettersClearTheirKeysAndWriteNull() {
        val read = DocumentContent.create(DocumentKind.NOTEBOOK)
            .setTransform(Transform(JsonNumber.of(1L), null, null, null, null, null, null, null, null))
        val bare = read.setTags(listOf(Tag("old", null))).setRawPagesNull()
        assertTrue(bare.toBytes().decodeToString().contains(""""tags":["old"]"""))
        assertTrue(bare.toBytes().decodeToString().contains(""""pages":null"""))
        val cleared = bare.setTags(null).setRawPages(null).setTransform(null).setLastOpenedPage(null)
        assertNull(cleared.tags)
        assertFalse(cleared.toBytes().decodeToString().contains(""""pages":null"""))
        assertNull(cleared.pages)
        assertNull(cleared.transform)
        assertFailsWith<IllegalArgumentException> { cleared.setLastOpenedPage(-1) }
        assertFailsWith<IllegalArgumentException> {
            cleared.setTags(listOf(Tag("stamped", JsonNumber.of(1L)), Tag("bare", null)))
        }

    }

    @Test
    fun theRawSettersOfAPageListFolderAndTemplateWriteTheirKeys() {
        val pageA = page(PAGE_A)
        val tags = listOf(Tag("read", JsonNumber.of(5L)))
        val listed = DocumentContent.parse(notebook)
        val pageList = assertNotNull(listed.pageList)
        val entry = PageEntry(
            pageA,
            Timestamped(CrdtStamp(1, 2), "ba"),
            null,
            Timestamped(CrdtStamp(1, 3), "Blank"),
            null,
            null,
            null,
            null,
        )
        val written = listed.setPageList(pageList.copy(pages = listOf(entry))).setRawPageCount(1)
        assertEquals(listOf(pageA), DocumentContent.parse(written.toBytes()).pageOrder)
        assertEquals(pageList.authors, DocumentContent.parse(written.toBytes()).pageList?.authors)

        val folder = FolderContent.parse("{}".toByteArray()).setTags(tags)
        assertEquals(tags, FolderContent.parse(folder.toBytes()).tags)
        assertEquals(4L, Template.parse(Template.create("Grid").setFormatVersion(4).toBytes()).formatVersion)
    }

    @Test
    fun setExtraSetsAKeyAFieldReadsAndRefusesAValueOfAnotherType() {
        val content = DocumentContent.parse(notebook).setExtra("fontName", JsonPrimitive("Maledives"))
        assertEquals("Maledives", content.fontName)
        assertFalse(content.extra.containsKey("fontName"))
        content.setExtra("mine", JsonPrimitive(1))
        assertEquals(JsonPrimitive(1), content.extra["mine"])
        val before = content.toBytes()
        assertFailsWith<IllegalArgumentException> { content.setExtra("pageCount", JsonPrimitive("many")) }
        assertContentEquals(before, content.toBytes())
        assertNull(content.setExtra("lineHeight", JsonPrimitive(150)).removeExtra("lineHeight").lineHeight)
        assertNull(content.removeExtra("formatVersion").formatVersion)

        val metadata = Metadata.newItem("notes", Parent.Root, ItemKind.DOCUMENT).setExtra("pinned", JsonPrimitive(true))
        assertTrue(metadata.starred)
        assertFailsWith<IllegalArgumentException> { metadata.setExtra("pinned", JsonPrimitive("yes")) }
        assertFailsWith<IllegalArgumentException> { metadata.removeExtra("visibleName") }
        val template = Template.create("Grid").setExtra("name", JsonPrimitive("Lines"))
        assertEquals("Lines", template.name)
        val folder = FolderContent.parse("{}".toByteArray()).setExtra("tags", JsonArray(listOf(JsonPrimitive("a"))))
        assertEquals(listOf("a"), folder.tags?.map { it.name })
        assertFailsWith<IllegalArgumentException> { folder.setExtra("tags", JsonPrimitive(3)) }
    }

    @Test
    fun setPagesWritesTheIdsWithTheirMapAndCounts() {
        val content = DocumentContent.parse(legacyContent("pdf", emptyList()))
        val pages = listOf(page(PAGE_A), page(PAGE_B), page(PAGE_C))
        content.setPages(pages)
        assertEquals(pages, content.pages)
        assertEquals(listOf(0, 1, 2), content.redirectionPageMap)
        assertEquals(3L, content.pageCount)
        assertEquals(3L, content.originalPageCount)
        assertEquals(pages, content.pageOrder)

        val duplicate = assertFailsWith<ContentEditException.DuplicatePage> {
            content.setPages(listOf(page(PAGE_D), page(PAGE_D)))
        }
        assertEquals(page(PAGE_D), duplicate.page)
        assertEquals(pages, content.pages)
        assertFailsWith<ContentEditException.HasPageList> { DocumentContent.parse(notebook).setPages(pages) }
    }

    @Test
    fun thePageEditsWorkOnThePagesListOfAPdfAndAnEpub() {
        for (fileType in listOf("pdf", "epub")) {
            val content = DocumentContent.parse(legacyContent(fileType, listOf(PAGE_A, PAGE_B)))
            val added = content.addPageAfter(page(PAGE_A))
            assertEquals(listOf(page(PAGE_A), added, page(PAGE_B)), content.pages)
            assertEquals(listOf(0, null, 1), content.redirectionPageMap)
            assertEquals(3L, content.pageCount)
            content.movePage(page(PAGE_A), PagePosition.END)
            assertEquals(listOf(added, page(PAGE_B), page(PAGE_A)), content.pages)
            assertEquals(listOf(null, 1, 0), content.redirectionPageMap)
            content.movePageAfter(added, page(PAGE_B)).deletePage(page(PAGE_A))
            assertEquals(listOf(page(PAGE_B), added), content.pages)
            assertEquals(listOf(1, null), content.redirectionPageMap)
            assertEquals(2L, content.pageCount)
            val start = content.addPage(PagePosition.START)
            assertEquals(listOf(start, page(PAGE_B), added), DocumentContent.parse(content.toBytes()).pageOrder)
            assertNull(content.pageList)
        }
        val empty = DocumentContent.parse(legacyContent("pdf", emptyList()))
        assertFailsWith<ContentEditException.NoPageList> { empty.addPage(PagePosition.END) }
    }
}
