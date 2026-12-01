package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.ItemKind
import cc.hafa.rmapikt.ListedMetadata
import cc.hafa.rmapikt.Parent
import cc.hafa.rmapikt.ffi
import cc.hafa.rmapikt.ffi.FfiMetadata
import cc.hafa.rmapikt.public
import cc.hafa.rmapikt.rust
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/**
 * An item's `.metadata`: its name, parent, kind and flags.
 *
 * A setter changes this copy, records when, and returns it, so setters chain. [merge] uses
 * those times to keep the newer of two edits of a field.
 */
@Suppress("TooManyFunctions")
public open class Metadata internal constructor(open: () -> FfiMetadata, listed: ListedMetadata?) :
    AutoCloseable {
    internal constructor(handle: FfiMetadata) : this({ handle }, null)

    // a listing's copy reads its fields from the listing's buffer until something needs the handle
    @Volatile
    private var listed: ListedMetadata? = listed

    @Volatile
    private var closed = false

    private val opened = lazy {
        check(!closed) { "the metadata is closed" }
        open().also { this.listed = null }
    }

    internal open val handle: FfiMetadata by opened

    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close() {
        closed = true
        listed = null
        if (opened.isInitialized()) opened.value.destroy()
    }

    private inline fun <T> read(fromListing: (ListedMetadata) -> T, fromHandle: (FfiMetadata) -> T): T {
        val fields = listed
        return if (fields != null) fromListing(fields) else fromHandle(handle)
    }

    /** The name shown on the tablet. */
    public val name: String get() = read({ it.name }) { it.name() }

    /** Where the item lives. */
    public val parent: Parent get() = read({ it.parent }) { it.parent().public() }

    /** Whether the item is starred. */
    public val starred: Boolean get() = read({ it.starred }) { it.starred() }

    /** The item's kind. */
    public val kind: ItemKind get() = read({ it.kind }) { it.kind().public() }

    /** When the item last changed, in milliseconds since the epoch. */
    public val lastModified: Long get() = read({ it.lastModified }) { it.lastModified().toLong() }

    /** When the item was made, in milliseconds since the epoch, if written. */
    public val createdTime: Long? get() = read({ it.createdTime }) { it.createdTime()?.toLong() }

    /** When the item was last opened, in milliseconds since the epoch, if written. */
    public val lastOpened: Long? get() = read({ it.lastOpened }) { it.lastOpened()?.toLong() }

    /** The page a document was last opened at, if written. */
    public val lastOpenedPage: Int? get() = read({ it.lastOpenedPage }) { it.lastOpenedPage()?.toInt() }

    /** The tablet's flag that the item is deleted, if written. */
    public val deleted: Boolean? get() = read({ it.deleted }) { it.deleted() }

    /** The tablet's flag that the metadata changed, if written. */
    public val metadataModified: Boolean? get() = read({ it.metadataModified }) { it.metadataModified() }

    /** The tablet's flag that the item changed, if written. */
    public val modified: Boolean? get() = read({ it.modified }) { it.modified() }

    /** The tablet's flag that the item is synced, if written. */
    public val synced: Boolean? get() = read({ it.synced }) { it.synced() }

    /** The flag that the item is new, if written. */
    public val isNew: Boolean? get() = read({ it.isNew }) { it.isNew() }

    /** Where the item came from, if written. */
    public val source: String? get() = read({ it.source }) { it.source() }

    /** The tablet's version counter, if written. */
    public val version: Long? get() = read({ it.version }) { it.version() }

    /** Every key this version does not read into a field. */
    public val extra: JsonObject get() = objectOf(read({ it.extra ?: "{}" }) { it.extra() })

    /** Whether a setter changed this copy since it was read. */
    public val hasEdits: Boolean get() = read({ false }) { it.hasEdits() }

    /** Sets the name. */
    public fun setName(name: String): Metadata = apply { edited(handle.setName(name)) }

    /** Stars or unstars the item. */
    public fun setStarred(starred: Boolean): Metadata = apply { edited(handle.setStarred(starred)) }

    /** Sets when the item last changed, in milliseconds since the epoch; an [IllegalArgumentException] if negative. */
    public fun setLastModified(millis: Long): Metadata = apply {
        require(millis >= 0) { "a time is not negative: $millis" }
        edited(handle.setLastModified(millis.toULong()))
    }

    /**
     * Sets when the item was last opened, in milliseconds since the epoch, or clears it; an
     * [IllegalArgumentException] if negative.
     */
    public fun setLastOpened(millis: Long?): Metadata = apply {
        require(millis == null || millis >= 0) { "a time is not negative: $millis" }
        edited(handle.setLastOpened(millis?.toULong()))
    }

    /** Sets the page a document was last opened at, or clears it; an [IllegalArgumentException] if negative. */
    public fun setLastOpenedPage(page: Int?): Metadata = apply {
        require(page == null || page >= 0) { "a page index is not negative: $page" }
        edited(handle.setLastOpenedPage(page?.toUInt()))
    }

    /**
     * Sets the key [key] to [value]: a key a field reads sets that field, and any other is kept
     * in [extra].
     *
     * **Warning:** a key a field reads is written as given, past the rules its own setter keeps,
     * so it can leave the file at odds with itself, such as a `lastOpenedPage` the document does
     * not have. Prefer the field's own setter, such as [setLastOpenedPage].
     *
     * @throws IllegalArgumentException if [value] is not a value of the field [key] names; the
     *   file is left as it was
     */
    public fun setExtra(key: String, value: JsonElement): Metadata =
        apply { edited(rust { handle.setExtra(key, value.toString()) }) }

    /**
     * Removes the key [key]: a key a field reads clears that field.
     *
     * **Warning:** as for [setExtra]; prefer the field's own setter.
     *
     * @throws IllegalArgumentException if [key] names a field the file must have; the file is
     *   left as it was
     */
    public fun removeExtra(key: String): Metadata = apply { edited(rust { handle.removeExtra(key) }) }

    /**
     * Puts this file's edits on [newer], a copy of the same item read later, keeping the newer
     * edit of each field. This file then holds the merge, its
     * edits included, and the call returns the names of the fields where an edit of its own
     * replaced a value [newer] set.
     */
    public fun merge(newer: Metadata): List<String> = edited(handle.merge(newer.handle))

    /** A copy to edit apart from this one. */
    public fun copy(): Metadata = Metadata(handle.copy())

    /** The file's bytes, as the account holds them. */
    public fun toBytes(): ByteArray = handle.toBytes()

    /** Reading and making metadata. */
    public companion object {
        /** Reads a `.metadata`, throwing [IllegalArgumentException] for bytes that are not one. */
        public fun parse(bytes: ByteArray): Metadata = rust { Metadata(FfiMetadata.parse(bytes)) }

        /** The metadata of a new item named [name] in [parent]. */
        public fun newItem(name: String, parent: Parent, kind: ItemKind): Metadata =
            Metadata(FfiMetadata.newItem(name, parent.ffi(), kind.ffi()))
    }
}
