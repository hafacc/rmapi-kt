@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.ffi.FfiContent
import cc.hafa.rmapikt.ffi.FfiContentField
import cc.hafa.rmapikt.ffi.FfiCoverPage
import cc.hafa.rmapikt.ffi.FfiCustomZoom
import cc.hafa.rmapikt.ffi.FfiDocumentContent
import cc.hafa.rmapikt.ffi.FfiDocumentKind
import cc.hafa.rmapikt.ffi.FfiFolderContent
import cc.hafa.rmapikt.ffi.FfiPagePosition
import cc.hafa.rmapikt.ffi.FfiTemplateContent
import cc.hafa.rmapikt.ffi.FfiZoom
import cc.hafa.rmapikt.rust
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** What a document holds. */
public enum class DocumentKind {
    /** An epub. */
    EPUB,

    /** A pdf. */
    PDF,

    /** A notebook of handwritten pages. */
    NOTEBOOK,
    ;

    /** The extension a document of this kind is stored under. */
    public val extension: String
        get() = when (this) {
            EPUB -> "epub"
            PDF -> "pdf"
            NOTEBOOK -> "notebook"
        }
}

internal fun FfiDocumentKind.public(): DocumentKind = when (this) {
    FfiDocumentKind.EPUB -> DocumentKind.EPUB
    FfiDocumentKind.PDF -> DocumentKind.PDF
    FfiDocumentKind.NOTEBOOK -> DocumentKind.NOTEBOOK
}

internal fun DocumentKind.ffi(): FfiDocumentKind = when (this) {
    DocumentKind.EPUB -> FfiDocumentKind.EPUB
    DocumentKind.PDF -> FfiDocumentKind.PDF
    DocumentKind.NOTEBOOK -> FfiDocumentKind.NOTEBOOK
}

/** A tag on an item, and when it was added in milliseconds since the epoch, if the file says. */
public data class Tag(
    /** The tag's name. */
    public val name: String,
    /** When it was added, in milliseconds since the epoch, or null in a file that lists bare names. */
    public val timestamp: JsonNumber?,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** A tag on one page of a document. */
public data class PageTag(
    /** The tag's name. */
    public val name: String,
    /** The page it is on. */
    public val page: PageId,
    /** When it was added, in milliseconds since the epoch. */
    public val timestamp: JsonNumber,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** What an epub or pdf says about itself. */
public data class BookInfo(
    /** Its authors. */
    public val authors: List<String>?,
    /** Its title. */
    public val title: String?,
    /** When it was published. */
    public val publicationDate: String?,
    /** Its publisher. */
    public val publisher: String?,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject,
)

/** A view of a page placed by hand. */
public data class CustomZoom(
    /** The screen's height over the view's. */
    public val scale: Double,
    /** The view's horizontal offset from the page's center. */
    public val centerX: Double,
    /** The view's distance down from the top of the page. */
    public val centerY: Double,
    /** The rendered page's width. */
    public val pageWidth: Double,
    /** The rendered page's height. */
    public val pageHeight: Double,
    /** The orientation the view was set in. */
    public val orientation: Orientation,
) {
    internal fun ffi(): FfiCustomZoom =
        FfiCustomZoom(scale, centerX, centerY, pageWidth, pageHeight, orientation.wire)
}

internal fun FfiCustomZoom.public(): CustomZoom =
    CustomZoom(scale, centerX, centerY, pageWidth, pageHeight, Orientation.of(orientation))

/** How a document is scaled to the screen. */
public sealed interface Zoom {
    /** The whole page on screen. */
    public data object BestFit : Zoom

    /** The page's height fills the screen. */
    public data object FitToHeight : Zoom

    /** The page's width fills the screen. */
    public data object FitToWidth : Zoom

    /** A view placed by hand. */
    public data class Custom(public val zoom: CustomZoom) : Zoom
}

internal fun Zoom.ffi(): FfiZoom = when (this) {
    Zoom.BestFit -> FfiZoom.BestFit
    Zoom.FitToHeight -> FfiZoom.FitToHeight
    Zoom.FitToWidth -> FfiZoom.FitToWidth
    is Zoom.Custom -> FfiZoom.Custom(zoom.ffi())
}

internal fun FfiZoom.public(): Zoom = when (this) {
    FfiZoom.BestFit -> Zoom.BestFit
    FfiZoom.FitToHeight -> Zoom.FitToHeight
    FfiZoom.FitToWidth -> Zoom.FitToWidth
    is FfiZoom.Custom -> Zoom.Custom(zoom.public())
}

/** The page a document's thumbnail comes from. */
public sealed interface CoverPage {
    /** The page at [index], from 0; an [IllegalArgumentException] if negative. */
    public data class Page(public val index: Int) : CoverPage {
        init {
            require(index >= 0) { "a page index is not negative: $index" }
        }
    }

    /** The page last open. */
    public data object LastVisited : CoverPage
}

internal fun CoverPage.ffi(): FfiCoverPage = when (this) {
    is CoverPage.Page -> FfiCoverPage.Page(index.toUInt())
    CoverPage.LastVisited -> FfiCoverPage.LastVisited
}

internal fun FfiCoverPage.public(): CoverPage = when (this) {
    is FfiCoverPage.Page -> CoverPage.Page(index.toInt())
    FfiCoverPage.LastVisited -> CoverPage.LastVisited
}

/** A field of a document's `.content` and the value to give it, for [DocumentContent.setField]. */
public sealed interface ContentField {
    /** The page the thumbnail comes from. */
    public data class Cover(public val cover: CoverPage) : ContentField

    /** The font, or empty for the device's own. */
    public data class FontName(public val name: String) : ContentField

    /** The line height, or null for the device's own; an [IllegalArgumentException] if negative. */
    public data class LineHeight(public val height: Int?) : ContentField {
        init {
            require(height == null || height >= 0) { "a line height is not negative: $height" }
        }
    }

    /** The margin in pixels; an [IllegalArgumentException] if negative. */
    public data class Margins(public val margins: Int) : ContentField {
        init {
            require(margins >= 0) { "a margin is not negative: $margins" }
        }
    }

    /** How the page is laid out. */
    public data class Orientation(public val orientation: cc.hafa.rmapikt.files.Orientation) : ContentField

    /** How text is aligned. */
    public data class TextAlignment(public val alignment: cc.hafa.rmapikt.files.TextAlignment) : ContentField

    /** The font size. */
    public data class TextScale(public val scale: Double) : ContentField

    /** How the document is scaled to the screen. */
    public data class Zoom(public val zoom: cc.hafa.rmapikt.files.Zoom) : ContentField

    /** The filter over the background. */
    public data class BackgroundFilter(public val filter: cc.hafa.rmapikt.files.BackgroundFilter) : ContentField
}

internal fun ContentField.ffi(): FfiContentField = when (this) {
    is ContentField.Cover -> FfiContentField.Cover(cover.ffi())
    is ContentField.FontName -> FfiContentField.FontName(name)
    is ContentField.LineHeight -> FfiContentField.LineHeight(height?.toUInt())
    is ContentField.Margins -> FfiContentField.Margins(margins.toUInt())
    is ContentField.Orientation -> FfiContentField.Orientation(orientation.wire)
    is ContentField.TextAlignment -> FfiContentField.TextAlignment(alignment.wire)
    is ContentField.TextScale -> FfiContentField.TextScale(scale)
    is ContentField.Zoom -> FfiContentField.Zoom(zoom.ffi())
    is ContentField.BackgroundFilter -> FfiContentField.BackgroundFilter(filter.wire)
}

/** Where in a document a page goes. */
public enum class PagePosition {
    /** Before every page. */
    START,

    /** After every page. */
    END,
}

private fun PagePosition.ffi(): FfiPagePosition = when (this) {
    PagePosition.START -> FfiPagePosition.START
    PagePosition.END -> FfiPagePosition.END
}

private fun tagsOf(text: String): List<Tag> = arrayOf(text).map { tag ->
    when (tag) {
        is JsonPrimitive -> Tag(tag.content, null)
        is JsonObject -> Tag(tag.text("name").orEmpty(), tag.number("timestamp"), tag.without("name", "timestamp"))
        else -> Tag(tag.toString(), null)
    }
}

private fun pageTagsOf(text: String): List<PageTag> = arrayOf(text).map { element ->
    val tag = element as JsonObject
    PageTag(
        tag.text("name").orEmpty(),
        PageId(tag.text("pageId").orEmpty()),
        tag.number("timestamp") ?: JsonNumber.of(0L),
        tag.without("name", "pageId", "timestamp"),
    )
}

private fun bookInfoOf(text: String): BookInfo {
    val info = objectOf(text)
    return BookInfo(
        info["authors"]?.jsonArray?.map { it.jsonPrimitive.content },
        info.text("title"),
        info.text("publicationDate"),
        info.text("publisher"),
        info.without("authors", "title", "publicationDate", "publisher"),
    )
}

/** the JSON text the file holds for [tags]: bare names when none has a timestamp or other keys */
private fun tagsJson(tags: List<Tag>): String {
    val bare = tags.all { it.timestamp == null && it.extra.isEmpty() }
    return JsonArray(
        tags.map { tag ->
            if (bare) {
                JsonPrimitive(tag.name)
            } else {
                objectOf(tag.extra, "name" to JsonPrimitive(tag.name), "timestamp" to tag.timestamp?.json())
            }
        },
    ).toString()
}

private fun pageTagsJson(tags: List<PageTag>): String = JsonArray(
    tags.map { tag ->
        objectOf(
            tag.extra,
            "name" to JsonPrimitive(tag.name),
            "pageId" to JsonPrimitive(tag.page.value),
            "timestamp" to tag.timestamp.json(),
        )
    },
).toString()

private fun BookInfo.json(): String = objectOf(
    extra,
    "authors" to authors?.let { names -> JsonArray(names.map(::JsonPrimitive)) },
    "title" to title?.let(::JsonPrimitive),
    "publicationDate" to publicationDate?.let(::JsonPrimitive),
    "publisher" to publisher?.let(::JsonPrimitive),
).toString()

/** An item's `.content`, of one of the three kinds. */
public sealed interface Content : AutoCloseable {
    /** Every key this version does not read into a field. */
    public val extra: JsonObject

    /** Whether an edit changed this copy since it was read. */
    public val hasEdits: Boolean

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray

    /** Reading a `.content` of any kind. */
    public companion object {
        /**
         * Reads the `.content` of an item of [kind] as of [readAt], the item's `.metadata` date
         * in epoch milliseconds, or now; throws [IllegalArgumentException] for bytes that are
         * not one.
         */
        public fun parse(bytes: ByteArray, kind: ItemKind, readAt: Long? = null): Content = when (kind) {
            ItemKind.DOCUMENT -> DocumentContent.parse(bytes, readAt)
            ItemKind.FOLDER -> FolderContent.parse(bytes, readAt)
            ItemKind.TEMPLATE -> TemplateContent.parse(bytes, readAt)
        }
    }
}

internal fun FfiContent.public(): Content = when (this) {
    is FfiContent.Document -> DocumentContent(content)
    is FfiContent.Folder -> FolderContent(content)
    is FfiContent.Template -> TemplateContent(content)
}

/**
 * A document's `.content`: its kind, pages, tags and how it is shown.
 *
 * An edit changes this copy, records when, and returns it, so edits chain. [merge] uses those
 * times to keep the newer of two edits of a field.
 */
@Suppress("TooManyFunctions")
public open class DocumentContent internal constructor(internal open val handle: FfiDocumentContent) : Content {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** What the document holds. */
    public val fileType: DocumentKind get() = handle.fileType().public()

    /** The page the thumbnail comes from, or null for a number that names no page. */
    public val cover: CoverPage? get() = handle.cover()?.public()

    /** What an epub or pdf says about itself. */
    public val bookInfo: BookInfo get() = bookInfoOf(handle.bookInfo())

    /** The keys of `extraMetadata`, which the tablet writes for its pens and tools. */
    public val extraMetadata: JsonObject get() = objectOf(handle.extraMetadata())

    /** The font, or empty for the device's own. */
    public val fontName: String get() = handle.fontName()

    /** The line height, or null for the device's own. */
    public val lineHeight: Int? get() = handle.lineHeight()?.toInt()

    /** How the page is laid out. */
    public val orientation: Orientation get() = Orientation.of(handle.orientation())

    /** The number of pages. */
    public val pageCount: Long get() = handle.pageCount()

    /** How text is aligned. */
    public val textAlignment: TextAlignment get() = TextAlignment.of(handle.textAlignment())

    /** The font size. */
    public val textScale: Double get() = handle.textScale()

    /** The margin in pixels, or null if not written or not a margin. */
    public val margins: Int? get() = handle.margins()?.toInt()

    /** The document's tags, if written. */
    public val tags: List<Tag>? get() = handle.tags()?.let(::tagsOf)

    /** The tags on its pages, if written. */
    public val pageTags: List<PageTag>? get() = handle.pageTags()?.let(::pageTagsOf)

    /** The version of the file's format, if written. */
    public val formatVersion: Long? get() = handle.formatVersion()

    /** The page last open, from 0, if written. */
    public val lastOpenedPage: Int? get() = handle.lastOpenedPage()?.toInt()

    /** The number of pages of the pdf or epub before any were added, if written. */
    public val originalPageCount: Long? get() = handle.originalPageCount()

    /**
     * The pages in order, as a file of the old format lists them, or null if not written or
     * written as null.
     *
     * The tablet keeps this list for a PDF or EPUB it has never laid out, beside the
     * `.metadata`'s last opened page, but no `cPages`. [setPages] writes ids as the reMarkable Mac
     * app does. The page edits, such as [addPage], edit [pageList] when the document has one,
     * and else this list, when it lists ids; a document with neither refuses them until ids are
     * set.
     */
    public val pages: List<PageId>? get() = handle.pages()

    /** For each page of [pages], the page of the PDF or EPUB it shows, or null for a page added, if written. */
    public val redirectionPageMap: List<Int?>? get() = handle.redirectionPageMap()?.map { it?.toInt() }

    /** The size of the document in bytes, as text, if written. */
    public val sizeInBytes: String? get() = handle.sizeInBytes()

    /** The tablet's flag that the document is a placeholder, if written. */
    public val dummyDocument: Boolean? get() = handle.dummyDocument()

    /** How pages are fitted to the screen, or null if not written or written in a way this version does not read. */
    public val zoom: Zoom? get() = handle.zoom()?.public()

    /** The filter over the background, if written. */
    public val backgroundFilter: BackgroundFilter? get() = handle.backgroundFilter()?.let(BackgroundFilter::of)

    /** The view's transform, if written. */
    public val transform: Transform? get() = handle.transform()?.let(::transformOf)

    /** What the tablet records about typing, if written. */
    public val keyboardMetadata: KeyboardMetadata? get() = handle.keyboardMetadata()?.let(::keyboardMetadataOf)

    /** The page list of a file of the new format, `cPages`, if written. */
    public val pageList: PageList? get() = handle.pageList()?.let(::pageListOf)

    /** Every page in order, from either format. */
    public val pageOrder: List<PageId> get() = handle.pageOrder()

    /**
     * Whether it is an EPUB the tablet never laid out, which lists no page ids, for a document whose
     * bodies are [bodies], such as a library [cc.hafa.rmapikt.library.Document.bodies].
     */
    public fun needsPageIds(bodies: List<BodyKind>): Boolean = handle.needsPageIds(bodies.map { it.ffi() })

    override val extra: JsonObject get() = objectOf(handle.extra())

    override val hasEdits: Boolean get() = handle.hasEdits()

    override fun toBytes(): ByteArray = handle.toBytes()

    /** Sets [field]. */
    public fun setField(field: ContentField): DocumentContent = apply { edited(handle.setField(field.ffi())) }

    /** Tags the document [name]. */
    public fun addTag(name: String): DocumentContent = apply { edited(handle.addTag(name)) }

    /** Takes the tag [name] off the document. */
    public fun removeTag(name: String): DocumentContent = apply { edited(handle.removeTag(name)) }

    /** Tags [page] [name], throwing [cc.hafa.rmapikt.ContentEditException] for a page it lacks. */
    public fun addPageTag(page: PageId, name: String): DocumentContent =
        apply { edited(rust { handle.addPageTag(page, name) }) }

    /** Takes the tag [name] off [page], throwing [cc.hafa.rmapikt.ContentEditException] for a page it lacks. */
    public fun removePageTag(page: PageId, name: String): DocumentContent =
        apply { edited(rust { handle.removePageTag(page, name) }) }

    /**
     * Adds a blank page at [position] and gives its id, throwing [cc.hafa.rmapikt.ContentEditException].
     *
     * It edits [pageList] when the document has one, and else [pages], where the page shows no
     * page of the file and maps to -1 in [redirectionPageMap]; a document with neither throws
     * [cc.hafa.rmapikt.ContentEditException.NoPageList] until [setPages] gives it ids.
     */
    public fun addPage(position: PagePosition): PageId = edited(rust { handle.addPage(position.ffi()) })

    /**
     * Adds a blank page after [after] and gives its id, throwing [cc.hafa.rmapikt.ContentEditException],
     * on [pageList] or [pages] as [addPage] does.
     */
    public fun addPageAfter(after: PageId): PageId = edited(rust { handle.addPageAfter(after) })

    /**
     * Moves [page] to [position], throwing [cc.hafa.rmapikt.ContentEditException]; on [pages] its
     * [redirectionPageMap] entry moves with it.
     */
    public fun movePage(page: PageId, position: PagePosition): DocumentContent =
        apply { edited(rust { handle.movePage(page, position.ffi()) }) }

    /**
     * Moves [page] to after [after], throwing [cc.hafa.rmapikt.ContentEditException]; on [pages]
     * its [redirectionPageMap] entry moves with it.
     */
    public fun movePageAfter(page: PageId, after: PageId): DocumentContent =
        apply { edited(rust { handle.movePageAfter(page, after) }) }

    /**
     * Deletes [page], throwing [cc.hafa.rmapikt.ContentEditException]; on [pages] its
     * [redirectionPageMap] entry goes with it and [pageCount] keeps counting the ids.
     */
    public fun deletePage(page: PageId): DocumentContent = apply { edited(rust { handle.deletePage(page) }) }

    /**
     * Sets the page ids of a document without [pageList], as the reMarkable Mac app does on
     * opening a document the tablet never laid out.
     *
     * It sets [pages] to [pages], [redirectionPageMap] to `0..n`, and [pageCount] and
     * [originalPageCount] to `n`, the number of ids, so that each page shows the page of the
     * file at its place. The page edits, such as [addPage], can then be made. Throws
     * [cc.hafa.rmapikt.ContentEditException.HasPageList] if the document has [pageList], and
     * [cc.hafa.rmapikt.ContentEditException.DuplicatePage] if [pages] lists an id twice.
     */
    public fun setPages(pages: List<PageId>): DocumentContent = apply { edited(rust { handle.setPages(pages) }) }

    /**
     * Sets what the document holds.
     *
     * **Warning:** the kind must match the document's PDF or EPUB, or its lack of one; another
     * leaves the device reading the document as what it is not. Prefer
     * [cc.hafa.rmapikt.Client.createDocument], which writes the kind of the body it is given.
     */
    public fun setFileType(fileType: DocumentKind): DocumentContent =
        apply { edited(handle.setFileType(fileType.ffi())) }

    /** Sets what an epub or pdf says about itself. */
    public fun setBookInfo(bookInfo: BookInfo): DocumentContent =
        apply { edited(rust { handle.setBookInfo(bookInfo.json()) }) }

    /** Sets the keys of `extraMetadata`, which the tablet writes for its pens and tools. */
    public fun setExtraMetadata(extraMetadata: JsonObject): DocumentContent =
        apply { edited(rust { handle.setExtraMetadata(extraMetadata.toString()) }) }

    /**
     * Sets the document's tags, timestamps and all, or clears them; a list where no tag has a
     * timestamp is written as bare names, and one where only some do throws
     * [IllegalArgumentException].
     *
     * **Warning:** a merge orders tags by their timestamps, so a tag stamped earlier than a copy
     * elsewhere removed it stays removed. Prefer [addTag] and [removeTag], which stamp the edit now.
     */
    public fun setTags(tags: List<Tag>?): DocumentContent =
        apply { edited(rust { handle.setTags(tags?.let(::tagsJson)) }) }

    /**
     * Sets the tags on the document's pages, timestamps and all, or clears them.
     *
     * **Warning:** a tag on a page the document does not list is kept but shows nowhere, and
     * timestamps order a merge as for [setTags]. Prefer [addPageTag] and [removePageTag], which
     * check the page.
     */
    public fun setPageTags(pageTags: List<PageTag>?): DocumentContent =
        apply { edited(rust { handle.setPageTags(pageTags?.let(::pageTagsJson)) }) }

    /** Sets the version of the file's format, or clears it. */
    public fun setFormatVersion(formatVersion: Long?): DocumentContent =
        apply { edited(handle.setFormatVersion(formatVersion)) }

    /**
     * Sets the page last open, from 0, or clears it, throwing [IllegalArgumentException] if
     * [page] is negative.
     *
     * **Warning:** a page past the last one listed is kept, and the device opens the document at
     * its end. Prefer the index of a page [pageOrder] lists.
     */
    public fun setLastOpenedPage(page: Int?): DocumentContent {
        require(page == null || page >= 0) { "a page index is not negative: $page" }
        return apply { edited(handle.setLastOpenedPage(page?.toUInt())) }
    }

    /**
     * Sets [pageCount] alone.
     *
     * **Warning:** a count that does not count the pages [pageList] or [pages] lists leaves the
     * file at odds with itself. The page edits, such as [addPage], keep the count matching, and
     * [setPages] sets it with the ids.
     */
    public fun setRawPageCount(count: Long): DocumentContent = apply { edited(handle.setRawPageCount(count)) }

    /**
     * Sets [originalPageCount], the number of pages of the file the document was made from, or
     * clears it.
     *
     * **Warning:** a count the PDF or EPUB does not have leaves the file at odds with itself.
     * Prefer [setPages], which sets it with the ids.
     */
    public fun setOriginalPageCount(count: Long?): DocumentContent =
        apply { edited(handle.setOriginalPageCount(count)) }

    /**
     * Sets [pages] alone, or removes the key for null; [setRawPagesNull] writes it as null.
     *
     * **Warning:** this writes no [redirectionPageMap], [pageCount] or [originalPageCount], so it
     * can leave counts that do not match the ids, a map that points past them, the same id twice,
     * or ids beside a [pageList] that the device reads instead. Prefer [setPages], which writes
     * them together and refuses those.
     */
    public fun setRawPages(pages: List<PageId>?): DocumentContent = apply { edited(handle.setRawPages(pages)) }

    /**
     * Writes [pages] as null, as some files hold it.
     *
     * **Warning:** as for [setRawPages]; prefer [setPages].
     */
    public fun setRawPagesNull(): DocumentContent = apply { edited(handle.setRawPagesNull()) }

    /**
     * Sets [redirectionPageMap] alone, or clears it: for each page of [pages], the page of the
     * PDF or EPUB it shows, or -1 for a page added.
     *
     * **Warning:** a map of another length than [pages], or one that points past the file's
     * pages, leaves the file at odds with itself. Prefer [setPages] and the page edits, such as
     * [addPage], which keep it matching.
     */
    public fun setRedirectionPageMap(map: List<Long>?): DocumentContent =
        apply { edited(handle.setRedirectionPageMap(map)) }

    /** Sets the size of the document in bytes, as text, or clears it. */
    public fun setSizeInBytes(size: String?): DocumentContent = apply { edited(handle.setSizeInBytes(size)) }

    /** Sets the tablet's flag that the document is a placeholder, or clears it. */
    public fun setDummyDocument(dummy: Boolean?): DocumentContent = apply { edited(handle.setDummyDocument(dummy)) }

    /** Sets the view's transform, or clears it. */
    public fun setTransform(transform: Transform?): DocumentContent =
        apply { edited(rust { handle.setTransform(transform?.json()) }) }

    /** Sets what the tablet records about typing, or clears it. */
    public fun setKeyboardMetadata(keyboard: KeyboardMetadata?): DocumentContent =
        apply { edited(rust { handle.setKeyboardMetadata(keyboard?.json()) }) }

    /**
     * Sets the whole page list, `cPages`, its pages and author table as given, or clears it.
     *
     * **Warning:** the list is written as given, unsigned: timestamps that do not order after the
     * ones another copy holds lose a merge to them, an author table that lacks the author of a
     * timestamp cannot be merged, and a list beside [pages] hides it from the device. A
     * [pageCount] that no longer counts the pages leaves the file at odds with itself. Prefer the
     * page edits, such as [addPage], which stamp each change.
     */
    public fun setPageList(pageList: PageList?): DocumentContent =
        apply { edited(rust { handle.setPageList(pageList?.json()) }) }

    /**
     * Sets the key [key] to [value]: a key a field reads sets that field, and any other is kept
     * in [extra].
     *
     * **Warning:** a key a field reads is written as given, past the rules its own setter keeps,
     * so it can leave the file at odds with itself, such as a `pageCount` that does not count the
     * pages listed. Prefer the field's own setter, such as [setPages] or [setField].
     *
     * @throws IllegalArgumentException if [value] is not a value of the field [key] names; the
     *   file is left as it was
     */
    public fun setExtra(key: String, value: JsonElement): DocumentContent =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /**
     * Removes the key [key]: a key a field reads clears that field.
     *
     * **Warning:** as for [setExtra]; prefer the field's own setter.
     *
     * @throws IllegalArgumentException if [key] names a field the file must have; the file is
     *   left as it was
     */
    public fun removeExtra(key: String): DocumentContent = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same document read later, keeping the
     * newer edit of each field. This file then holds the merge, its
     * edits included, and the call returns the names of the fields where an edit of its own
     * replaced a value [newer] set.
     *
     * @throws cc.hafa.rmapikt.ContentMergeException when they cannot be combined; the file is
     *   left as it was
     */
    public fun merge(newer: DocumentContent): List<String> = edited(rust { handle.merge(newer.handle) })

    /** A copy to edit apart from this one. */
    public fun copy(): DocumentContent = DocumentContent(handle.copy())

    /** Reading and making a document's `.content`. */
    public companion object {
        /**
         * Reads a document's `.content` as of [readAt], the item's `.metadata` date in epoch
         * milliseconds, or now; throws [IllegalArgumentException] for bytes that are not one.
         */
        public fun parse(bytes: ByteArray, readAt: Long? = null): DocumentContent =
            rust { DocumentContent(FfiDocumentContent.parse(bytes, readAt?.toULong())) }

        /** The `.content` of an empty document of [kind], with the device's defaults and no pages. */
        public fun create(kind: DocumentKind): DocumentContent = DocumentContent(FfiDocumentContent.create(kind.ffi()))
    }
}

/** A folder's `.content`: its tags. */
public open class FolderContent internal constructor(internal open val handle: FfiFolderContent) : Content {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The folder's tags, if written. */
    public val tags: List<Tag>? get() = handle.tags()?.let(::tagsOf)

    override val extra: JsonObject get() = objectOf(handle.extra())

    override val hasEdits: Boolean get() = handle.hasEdits()

    override fun toBytes(): ByteArray = handle.toBytes()

    /** Tags the folder [name]. */
    public fun addTag(name: String): FolderContent = apply { edited(handle.addTag(name)) }

    /** Takes the tag [name] off the folder. */
    public fun removeTag(name: String): FolderContent = apply { edited(handle.removeTag(name)) }

    /**
     * Sets the folder's tags, timestamps and all, or clears them, as [DocumentContent.setTags] writes them.
     *
     * **Warning:** a merge orders tags by their timestamps, so a tag stamped earlier than a copy
     * elsewhere removed it stays removed. Prefer [addTag] and [removeTag], which stamp the edit now.
     */
    public fun setTags(tags: List<Tag>?): FolderContent =
        apply { edited(rust { handle.setTags(tags?.let(::tagsJson)) }) }

    /**
     * Sets the key [key] to [value]: a key a field reads sets that field, and any other is kept
     * in [extra].
     *
     * **Warning:** a key a field reads is written as given, past the rules its own setter keeps,
     * so it can leave the file at odds with itself. Prefer the field's own setter, such as [addTag].
     *
     * @throws IllegalArgumentException if [value] is not a value of the field [key] names; the
     *   file is left as it was
     */
    public fun setExtra(key: String, value: JsonElement): FolderContent =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /**
     * Removes the key [key]: a key a field reads clears that field.
     *
     * **Warning:** as for [setExtra]; prefer the field's own setter.
     *
     * @throws IllegalArgumentException if [key] names a field the file must have; the file is
     *   left as it was
     */
    public fun removeExtra(key: String): FolderContent = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy read later, as [DocumentContent.merge] does.
     *
     * @throws cc.hafa.rmapikt.ContentMergeException when they cannot be combined
     */
    public fun merge(newer: FolderContent): List<String> = edited(rust { handle.merge(newer.handle) })

    /** A copy to edit apart from this one. */
    public fun copy(): FolderContent = FolderContent(handle.copy())

    /** Reading a folder's `.content`. */
    public companion object {
        /**
         * Reads a folder's `.content` as of [readAt], the item's `.metadata` date in epoch
         * milliseconds, or now; throws [IllegalArgumentException] for bytes that are not one.
         */
        public fun parse(bytes: ByteArray, readAt: Long? = null): FolderContent =
            rust { FolderContent(FfiFolderContent.parse(bytes, readAt?.toULong())) }
    }
}

/** A template's `.content`, whose fields this version does not read. */
public open class TemplateContent internal constructor(internal open val handle: FfiTemplateContent) : Content {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    override val extra: JsonObject get() = objectOf(handle.extra())

    override val hasEdits: Boolean get() = handle.hasEdits()

    override fun toBytes(): ByteArray = handle.toBytes()

    /** Sets [key] to [value]. */
    public fun setExtra(key: String, value: JsonElement): TemplateContent =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /** Removes [key]. */
    public fun removeExtra(key: String): TemplateContent = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy read later, as [DocumentContent.merge] does.
     *
     * @throws cc.hafa.rmapikt.ContentMergeException when they cannot be combined
     */
    public fun merge(newer: TemplateContent): List<String> = edited(rust { handle.merge(newer.handle) })

    /** A copy to edit apart from this one. */
    public fun copy(): TemplateContent = TemplateContent(handle.copy())

    /** Reading a template's `.content`. */
    public companion object {
        /**
         * Reads a template's `.content` as of [readAt], the item's `.metadata` date in epoch
         * milliseconds, or now; throws [IllegalArgumentException] for bytes that are not one.
         */
        public fun parse(bytes: ByteArray, readAt: Long? = null): TemplateContent =
            rust { TemplateContent(FfiTemplateContent.parse(bytes, readAt?.toULong())) }
    }
}
