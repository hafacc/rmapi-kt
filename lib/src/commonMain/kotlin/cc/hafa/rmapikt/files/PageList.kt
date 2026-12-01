@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.PageId
import cc.hafa.rmapikt.ffi.pageListOrder
import cc.hafa.rmapikt.files.page.InstallId
import cc.hafa.rmapikt.rust
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** When a value of a document's page list was written: the writer's author number and its count of writes. */
public data class CrdtStamp(
    /** The number the document's author table gives the writer. */
    public val author: Long,
    /** The writer's count of its writes to the document. */
    public val counter: Long,
) {
    override fun toString(): String = "$author:$counter"

    internal companion object {
        fun of(text: String): CrdtStamp {
            val (author, counter) = text.split(':', limit = 2).map { it.toLongOrNull() ?: 0 } + listOf(0L, 0L)
            return CrdtStamp(author, counter)
        }
    }
}

/** A value of a document's page list and when it was written. */
public data class Timestamped<out T>(
    /** When the value was written. */
    public val timestamp: CrdtStamp,
    /** The value. */
    public val value: T,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** One page of a [PageList]. */
public data class PageEntry(
    /** The page's id. */
    public val id: PageId,
    /** The key pages are ordered by, such as `"ba"`. */
    public val idx: Timestamped<String>,
    /** The page of the document's file this page shows, from 0, if written. */
    public val redir: Timestamped<JsonNumber>?,
    /** The page's template name, if written. */
    public val template: Timestamped<String>?,
    /** When the page was last scrolled, as an ISO timestamp, if written. */
    public val scrollTime: Timestamped<String>?,
    /**
     * The bottom of the view when the page was last left, the screen height if never scrolled;
     * not the page height, which a page's `contentBounds` gives.
     */
    public val verticalScroll: Timestamped<JsonNumber>?,
    /** Set on a page the device treats as deleted. */
    public val deleted: Timestamped<JsonNumber>?,
    /** When the page last changed, as the text of a number of epoch milliseconds, if written. */
    public val modified: String?,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** The uuid of an author of a document's pages, as its author table writes it. */
public sealed interface AuthorUuid {
    /** A lower-case uuid. */
    public data class Id(public val id: InstallId) : AuthorUuid

    /** Any other text, as the file has it. */
    public data class Other(public val text: String) : AuthorUuid
}

/** A row of a [PageList]'s author table. */
public data class AuthorEntry(
    /** The author's uuid. */
    public val uuid: AuthorUuid,
    /** The author's number on the document's pages. */
    public val author: Long,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** A document's page list, `cPages`, as current firmware writes it. */
public data class PageList(
    /** The id of the page last opened. */
    public val lastOpened: Timestamped<String>,
    /** A number the device writes, -1 in every file seen. */
    public val original: Timestamped<JsonNumber>,
    /** The pages, in order. */
    public val pages: List<PageEntry>,
    /** The uuid and number of each author, if written. */
    public val authors: List<AuthorEntry>?,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
) {
    /** The pages that are not deleted, in the order the tablet shows them. */
    public fun ordered(): List<PageEntry> = rust { pageListOrder(json()) }.map { pages[it.toInt()] }
}

/** A view's 3x3 transform matrix, each cell if written. */
@Suppress("UndocumentedPublicProperty")
public data class Transform(
    public val m11: JsonNumber?,
    public val m12: JsonNumber?,
    public val m13: JsonNumber?,
    public val m21: JsonNumber?,
    public val m22: JsonNumber?,
    public val m23: JsonNumber?,
    public val m31: JsonNumber?,
    public val m32: JsonNumber?,
    public val m33: JsonNumber?,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** What the tablet records about typing. */
public data class KeyboardMetadata(
    /** The count the device recorded. */
    public val count: Long,
    /** The time the device recorded. */
    public val timestamp: JsonNumber,
    /** Every key this version does not read into a field. */
    public val extra: JsonObject = JsonObject(emptyMap()),
)

private val ZERO = JsonNumber.of(0L)

private val TRANSFORM_CELLS = setOf("m11", "m12", "m13", "m21", "m22", "m23", "m31", "m32", "m33")

private fun <T> timestampedOf(element: JsonElement?, read: (JsonElement?) -> T): Timestamped<T>? {
    val register = element as? JsonObject ?: return null
    val stamp = (register["timestamp"] as? JsonPrimitive)?.content.orEmpty()
    return Timestamped(CrdtStamp.of(stamp), read(register["value"]), register.without("timestamp", "value"))
}

private fun textOf(element: JsonElement?): String = (element as? JsonPrimitive)?.content.orEmpty()

private fun numberOf(element: JsonElement?): JsonNumber =
    (element as? JsonPrimitive)?.takeIf { !it.isString }?.let { JsonNumber(it.content) } ?: ZERO

private fun pageEntryOf(entry: JsonObject): PageEntry = PageEntry(
    PageId(entry.text("id").orEmpty()),
    timestampedOf(entry["idx"], ::textOf) ?: Timestamped(CrdtStamp(0, 0), ""),
    timestampedOf(entry["redir"], ::numberOf),
    timestampedOf(entry["template"], ::textOf),
    timestampedOf(entry["scrollTime"], ::textOf),
    timestampedOf(entry["verticalScroll"], ::numberOf),
    timestampedOf(entry["deleted"], ::numberOf),
    entry.text("modifed"),
    entry.without("id", "idx", "redir", "template", "scrollTime", "verticalScroll", "deleted", "modifed"),
)

internal fun authorUuidOf(text: String): AuthorUuid {
    val lower = text.takeIf { it == it.lowercase() }?.let { runCatching { InstallId.parse(it) }.getOrNull() }
    return if (lower != null) AuthorUuid.Id(lower) else AuthorUuid.Other(text)
}

internal fun pageListOf(text: String): PageList {
    val list = objectOf(text)
    val authors = (list["uuids"] as? JsonArray)?.map { element ->
        val row = element as JsonObject
        AuthorEntry(authorUuidOf(row.text("first").orEmpty()), row.long("second") ?: 0, row.without("first", "second"))
    }
    return PageList(
        timestampedOf(list["lastOpened"], ::textOf) ?: Timestamped(CrdtStamp(0, 0), ""),
        timestampedOf(list["original"], ::numberOf) ?: Timestamped(CrdtStamp(0, 0), ZERO),
        (list["pages"] as? JsonArray).orEmpty().map { pageEntryOf(it as JsonObject) },
        authors,
        list.without("lastOpened", "original", "pages", "uuids"),
    )
}

internal fun transformOf(text: String): Transform {
    val matrix = objectOf(text)
    return Transform(
        matrix.number("m11"),
        matrix.number("m12"),
        matrix.number("m13"),
        matrix.number("m21"),
        matrix.number("m22"),
        matrix.number("m23"),
        matrix.number("m31"),
        matrix.number("m32"),
        matrix.number("m33"),
        JsonObject(matrix.filterKeys { it !in TRANSFORM_CELLS }),
    )
}

internal fun keyboardMetadataOf(text: String): KeyboardMetadata {
    val record = objectOf(text)
    return KeyboardMetadata(
        record.long("count") ?: 0,
        record.number("timestamp") ?: ZERO,
        record.without("count", "timestamp"),
    )
}

private fun <T> Timestamped<T>.json(value: (T) -> JsonElement): JsonObject =
    objectOf(extra, "timestamp" to JsonPrimitive(timestamp.toString()), "value" to value(this.value))

private fun PageEntry.json(): JsonObject = objectOf(
    extra,
    "id" to JsonPrimitive(id.value),
    "idx" to idx.json(::JsonPrimitive),
    "redir" to redir?.json { it.json() },
    "template" to template?.json(::JsonPrimitive),
    "scrollTime" to scrollTime?.json(::JsonPrimitive),
    "verticalScroll" to verticalScroll?.json { it.json() },
    "deleted" to deleted?.json { it.json() },
    "modifed" to modified?.let(::JsonPrimitive),
)

private fun AuthorUuid.text(): String = when (this) {
    is AuthorUuid.Id -> id.value
    is AuthorUuid.Other -> text
}

private fun AuthorEntry.json(): JsonObject =
    objectOf(extra, "first" to JsonPrimitive(uuid.text()), "second" to JsonPrimitive(author))

/** the JSON text the file holds for this page list */
internal fun PageList.json(): String = objectOf(
    extra,
    "lastOpened" to lastOpened.json(::JsonPrimitive),
    "original" to original.json { it.json() },
    "pages" to JsonArray(pages.map { it.json() }),
    "uuids" to authors?.let { rows -> JsonArray(rows.map { it.json() }) },
).toString()

/** the JSON text the file holds for this transform */
internal fun Transform.json(): String = objectOf(
    extra,
    "m11" to m11?.json(),
    "m12" to m12?.json(),
    "m13" to m13?.json(),
    "m21" to m21?.json(),
    "m22" to m22?.json(),
    "m23" to m23?.json(),
    "m31" to m31?.json(),
    "m32" to m32?.json(),
    "m33" to m33?.json(),
).toString()

/** the JSON text the file holds for this record */
internal fun KeyboardMetadata.json(): String =
    objectOf(extra, "count" to JsonPrimitive(count), "timestamp" to timestamp.json()).toString()
