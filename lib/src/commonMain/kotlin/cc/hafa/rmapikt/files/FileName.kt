package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.BodyKind
import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.ffi.FfiFileName
import cc.hafa.rmapikt.ffi.fileNameOf
import cc.hafa.rmapikt.ffi.fileNameText
import cc.hafa.rmapikt.public

/** One of the files an item has once. */
public sealed interface FileRole {
    /** `.content`. */
    public data object Content : FileRole

    /** `.metadata`. */
    public data object Metadata : FileRole

    /** `.pagedata`, one template name per page. */
    public data object PageData : FileRole

    /** `.pdf` or `.epub`. */
    public data class Body(public val kind: BodyKind) : FileRole

    /** `.template`, which only a template has. */
    public data object Template : FileRole
}

/** Which of an item's files a name is, as its index names it. */
public sealed interface FileName {
    /** A file the item has once. */
    public data class Role(public val role: FileRole) : FileName

    /** `<id>/<page>.rm`, a page's strokes. */
    public data class Page(public val page: PageId) : FileName

    /** `<id>/<page>-metadata.json`, a page's layer names. */
    public data class PageMetadata(public val page: PageId) : FileName

    /** `<id>.highlights/<page>.json`, a page's highlighted text. */
    public data class Highlights(public val page: PageId) : FileName

    /** A name of no shape above, whole. */
    public data class Other(public val name: String) : FileName

    /** The name as item [item]'s index spells it. */
    public fun spelled(item: ItemId): String = fileNameText(item, ffi())

    /** Reading a file name. */
    public companion object {
        /** The file [text] names in item [item]'s index. */
        public fun parse(item: ItemId, text: String): FileName = fileNameOf(item, text).public()
    }
}

internal fun FileName.ffi(): FfiFileName = when (this) {
    is FileName.Role -> when (val role = role) {
        FileRole.Content -> FfiFileName.Content
        FileRole.Metadata -> FfiFileName.Metadata
        FileRole.PageData -> FfiFileName.PageData
        is FileRole.Body -> FfiFileName.Body(role.kind.ffi())
        FileRole.Template -> FfiFileName.Template
    }
    is FileName.Page -> FfiFileName.Page(page)
    is FileName.PageMetadata -> FfiFileName.PageMetadata(page)
    is FileName.Highlights -> FfiFileName.Highlights(page)
    is FileName.Other -> FfiFileName.Other(name)
}

internal fun FfiFileName.public(): FileName = when (this) {
    FfiFileName.Content -> FileName.Role(FileRole.Content)
    FfiFileName.Metadata -> FileName.Role(FileRole.Metadata)
    FfiFileName.PageData -> FileName.Role(FileRole.PageData)
    is FfiFileName.Body -> FileName.Role(FileRole.Body(kind.public()))
    FfiFileName.Template -> FileName.Role(FileRole.Template)
    is FfiFileName.Page -> FileName.Page(page)
    is FfiFileName.PageMetadata -> FileName.PageMetadata(page)
    is FfiFileName.Highlights -> FileName.Highlights(page)
    is FfiFileName.Other -> FileName.Other(name)
}
