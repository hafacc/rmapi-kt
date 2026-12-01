package cc.hafa.rmapikt.library

import cc.hafa.rmapikt.ContentEditException
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.ffi.FfiDocumentPage
import cc.hafa.rmapikt.ffi.FfiHighlightSource
import cc.hafa.rmapikt.ffi.FfiPage
import cc.hafa.rmapikt.ffi.FfiPageAt
import cc.hafa.rmapikt.ffi.FfiPageHighlight
import cc.hafa.rmapikt.ffi.FfiPageOf
import cc.hafa.rmapikt.ffi.FfiPagePosition
import cc.hafa.rmapikt.files.FileName
import cc.hafa.rmapikt.files.PagePosition
import cc.hafa.rmapikt.files.PageTemplate
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.Page
import cc.hafa.rmapikt.files.page.PageEditor
import cc.hafa.rmapikt.files.page.PageView
import cc.hafa.rmapikt.files.page.Rectangle
import cc.hafa.rmapikt.files.page.ffi
import cc.hafa.rmapikt.files.public
import cc.hafa.rmapikt.rust
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The file a [PageHighlight] is from. */
public enum class HighlightSource {
    /** The page's `.rm` file, its rectangles placed as the page's points are. */
    PAGE,

    /**
     * The `.highlights` file older firmware wrote, its rectangles placed as
     * [cc.hafa.rmapikt.files.HighlightRect] says.
     */
    HIGHLIGHTS,
}

/** A highlighted passage of a page, from [DocumentPage.highlights]. */
public data class PageHighlight(
    /** The highlighted text. */
    val text: String,
    /** The color. */
    val color: Color,
    /** The character offset into the page's text, if known. */
    val start: Int?,
    /** The number of characters highlighted, if known. */
    val length: Int?,
    /** The rectangles it covers. */
    val rectangles: List<Rectangle>,
    /** The file it is from. */
    val source: HighlightSource,
)

private fun FfiPageHighlight.public(): PageHighlight = PageHighlight(
    text,
    Color(color.toInt()),
    start?.toInt(),
    length?.toInt(),
    rectangles.map { Rectangle(it.x, it.y, it.width, it.height) },
    when (source) {
        FfiHighlightSource.PAGE -> HighlightSource.PAGE
        FfiHighlightSource.HIGHLIGHTS -> HighlightSource.HIGHLIGHTS
    },
)

/**
 * A page of a document, which a page edit shows in the library at once and the next sync sends.
 *
 * A PDF or EPUB the tablet never laid out lists no page ids: its pages have no [id], each shows
 * the page of its file at its [index], nothing is drawn on them, and an edit of one throws
 * [ContentException.Edit] with [ContentEditException.NoPageList] until [Document.setPages] or
 * [Document.setPageCount] gives the document ids.
 *
 * A call throws its family's `PageNotFound` once the document no longer lists the page, as after
 * [delete], except [delete] itself, which succeeds again; the calls on the `.content` throw
 * [ContentException] and work offline.
 */
@Suppress("TooManyFunctions")
public class DocumentPage internal constructor(
    /** The document the page is of, as the last call on the page left it. */
    public val document: Document,
    /** The id, which finds the page again with [Document.page], or null in a document that lists no ids. */
    public val id: PageId?,
    /** The place in the document's page order, counting from zero. */
    public val index: Int,
    /** The page of the document's PDF or EPUB it shows, counting from zero, or null for a page of its own. */
    public val sourcePage: Int?,
) {
    internal constructor(document: Document, page: FfiDocumentPage) :
        this(document, page.id, page.index.toInt(), page.sourcePage?.toInt())

    private val library: Library get() = document.library

    internal val at: FfiPageAt get() = id?.let { FfiPageAt.Id(it) } ?: FfiPageAt.Index(index.toUInt())

    private fun refreshed(page: FfiPageOf): DocumentPage =
        DocumentPage(document.refreshed(page.document.bytes) as Document, page.page)

    /** The page's `.rm` file as the account lists it, if it has one. */
    public val inkFile: EntryFile? get() = id?.let { document.file(FileName.Page(it)) }

    /** Its tags as the library has them now, with the edits not yet sent, throwing [ContentException]. */
    public suspend fun tags(): List<String> = rust { library.ffi.pageTags(document.id, at) }

    /**
     * The page with the edits not yet sent and not held open, or null if nothing is drawn,
     * throwing [PageException].
     */
    public suspend fun read(): Page? = rust { library.ffi.readPage(document.id, at) }?.let(::Page)

    /**
     * The page's highlights: those its `.rm` file holds with the edits not yet sent, then those of
     * the `.highlights` file older firmware wrote for it, throwing [PageException]; a
     * `.highlights` file that does not read adds none.
     */
    public suspend fun highlights(): List<PageHighlight> =
        rust { library.ffi.pageHighlights(document.id, at) }.map { it.public() }

    /**
     * The template the page is drawn over: the one the page list names, or else the one the
     * document's `.pagedata` gives the page's place, or null if neither names one rmapi knows;
     * throws [FileException] if the `.pagedata` could not be fetched.
     */
    public suspend fun template(): PageTemplate? = rust { library.ffi.pageTemplate(document.id, at) }?.public()

    /**
     * Moves the page to [position] in its document, throwing [ContentException]; in a `pages` list,
     * its `redirectionPageMap` entry moves with it.
     */
    public suspend fun moveTo(position: PagePosition): DocumentPage =
        refreshed(rust { library.ffi.movePage(document.id, at, position.ffi(), null) })

    /**
     * Moves the page right after [page], another page of its document, throwing [ContentException];
     * a later page at the same place moves too.
     */
    public suspend fun moveAfter(page: DocumentPage): DocumentPage {
        if (page.document.id != document.id) {
            val after = page.id ?: throw ContentException.Edit(
                ContentEditException.NoPageList("the document has no page list yet"),
                "the page list could not be edited",
            )
            throw ContentException.OtherDocument(after, "page $after is of another document")
        }
        return refreshed(rust { library.ffi.movePage(document.id, at, FfiPagePosition.END, page.at) })
    }

    /**
     * Deletes the page from its document and returns the document, throwing [ContentException]; in
     * a `pages` list, its `redirectionPageMap` entry goes with it.
     */
    public suspend fun delete(): Document =
        document.refreshed(rust { library.ffi.deletePage(document.id, at) }.bytes) as Document

    /** Adds the tag [name] to the page, unless it has it, throwing [ContentException]. */
    public suspend fun addTag(name: String): DocumentPage =
        refreshed(rust { library.ffi.tagPage(document.id, at, name, true) })

    /** Removes the tag [name] from the page, throwing [ContentException]. */
    public suspend fun removeTag(name: String): DocumentPage =
        refreshed(rust { library.ffi.tagPage(document.id, at, name, false) })

    /** Sets the page as the one the reader was last on, throwing [ContentException]. */
    public suspend fun setLastOpened(): DocumentPage = refreshed(rust { library.ffi.setLastOpened(document.id, at) })

    /** Adds a blank page right after this one and returns it, throwing [ContentException]. */
    public suspend fun addPageAfter(): DocumentPage =
        refreshed(rust { library.ffi.addPage(document.id, FfiPagePosition.END, at) })

    /**
     * Opens the page for writing, runs [block] with it, and merges it into the library when
     * [block] ends, also when it throws or is canceled.
     *
     * An undrawn page starts as a tablet of [model] writes it. Throws [OpenPageException], with
     * [OpenPageException.NoPageIds] for a page with no [id], [OpenPageException.AlreadyOpen]
     * while the page is open here or through the library's client, and [FetchException] if the
     * merge could not fetch the account's copy.
     */
    public suspend fun <T> open(model: DeviceModel, block: suspend (OpenPage) -> T): T {
        val handle = rust { library.ffi.openPage(document.id, at, model.ffi()) }
        val result = try {
            block(OpenPage(handle, this))
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            try {
                close(handle)
            } catch (@Suppress("TooGenericExceptionCaught") closing: Throwable) {
                failure.addSuppressed(closing)
            }
            throw failure
        }
        close(handle)
        return result
    }

    private suspend fun close(handle: FfiPage) = withContext(NonCancellable) {
        try {
            rust { library.ffi.closePage(handle) }
        } finally {
            handle.destroy()
        }
    }

    override fun equals(other: Any?): Boolean =
        other is DocumentPage && other.document.id == document.id && other.id == id &&
            (id != null || other.index == index)

    override fun hashCode(): Int = document.id.hashCode() * 31 + (id?.hashCode() ?: index)

    override fun toString(): String = "DocumentPage(${document.id}, ${id ?: "#$index"})"
}

/** A page open for writing in a library, a copy that [DocumentPage.open] merges in when its block ends. */
public class OpenPage internal constructor(
    handle: FfiPage,
    /** The page of the document this is a copy of. */
    public val page: DocumentPage,
) : PageView(handle) {
    /** The calls that draw and type on the copy, as the library. */
    public fun edit(): PageEditor = PageEditor(handle, null)
}
