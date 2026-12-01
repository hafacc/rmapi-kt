package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiArchiveOptions
import cc.hafa.rmapikt.ffi.FfiDocumentOptions
import cc.hafa.rmapikt.ffi.FfiManyResult
import cc.hafa.rmapikt.ffi.FfiStoredBody
import cc.hafa.rmapikt.ffi.FfiUnreadable
import cc.hafa.rmapikt.ffi.defaultArchiveMaxBytes
import cc.hafa.rmapikt.ffi.defaultDocumentOptions
import cc.hafa.rmapikt.files.BackgroundFilter
import cc.hafa.rmapikt.files.Content
import cc.hafa.rmapikt.files.CoverPage
import cc.hafa.rmapikt.files.Metadata
import cc.hafa.rmapikt.files.Orientation
import cc.hafa.rmapikt.files.TextAlignment
import cc.hafa.rmapikt.files.Zoom
import cc.hafa.rmapikt.files.ffi
import cc.hafa.rmapikt.files.objectOf
import cc.hafa.rmapikt.files.public
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.platform.Body
import kotlinx.serialization.json.JsonObject

/**
 * How [Client.createDocument] fills in a new document's files; an [IllegalArgumentException] for a
 * negative [lineHeight] or [margins].
 */
public data class DocumentOptions(
    /** Whether to star it. */
    public val starred: Boolean = DEFAULTS.starred,
    /** The page its thumbnail comes from. */
    public val cover: CoverPage = DEFAULTS.cover.public(),
    /** Its authors. */
    public val authors: List<String>? = DEFAULTS.authors,
    /** Its title. */
    public val title: String? = DEFAULTS.title,
    /** When it was published. */
    public val publicationDate: String? = DEFAULTS.publicationDate,
    /** Its publisher. */
    public val publisher: String? = DEFAULTS.publisher,
    /** The keys of `extraMetadata`, which the tablet writes for its pens and tools. */
    public val extraMetadata: JsonObject? = DEFAULTS.extraMetadata?.let(::objectOf),
    /** The font, or empty for the device's own. */
    public val fontName: String = DEFAULTS.fontName,
    /** The line height, or null for the device's own. */
    public val lineHeight: Int? = DEFAULTS.lineHeight?.toInt(),
    /** The margin in pixels. */
    public val margins: Int = DEFAULTS.margins.toInt(),
    /** How its pages are laid out. */
    public val orientation: Orientation = Orientation.of(DEFAULTS.orientation),
    /** Its tags. */
    public val tags: List<String> = DEFAULTS.tags,
    /** How its text is aligned. */
    public val textAlignment: TextAlignment = TextAlignment.of(DEFAULTS.textAlignment),
    /** Its font size. */
    public val textScale: Double = DEFAULTS.textScale,
    /** How it is scaled to the screen. */
    public val zoom: Zoom = DEFAULTS.zoom.public(),
    /** The filter over its background, or null for none written. */
    public val backgroundFilter: BackgroundFilter? = DEFAULTS.backgroundFilter?.let(BackgroundFilter::of),
) {
    init {
        require(lineHeight == null || lineHeight >= 0) { "a line height is not negative: $lineHeight" }
        require(margins >= 0) { "a margin is not negative: $margins" }
    }

    internal fun ffi(): FfiDocumentOptions = FfiDocumentOptions(
        starred,
        cover.ffi(),
        authors,
        title,
        publicationDate,
        publisher,
        extraMetadata?.toString(),
        fontName,
        lineHeight?.toUInt(),
        margins.toUInt(),
        orientation.wire,
        tags,
        textAlignment.wire,
        textScale,
        zoom.ffi(),
        backgroundFilter?.wire,
    )

    private companion object {
        val DEFAULTS: FfiDocumentOptions = defaultDocumentOptions()
    }
}

/**
 * How [Client.createDocumentFromArchive] places a document from an archive; an
 * [IllegalArgumentException] for a negative [maxBytes].
 */
public data class ArchiveOptions(
    /** Where it goes, or null for where it was archived from. */
    public val destination: Destination? = null,
    /** Its name, or null for the archived one. */
    public val name: String? = null,
    /** The most bytes the archive's files may unpack to. */
    public val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxBytes >= 0) { "a byte count is not negative: $maxBytes" }
    }

    internal fun ffi(): FfiArchiveOptions = FfiArchiveOptions(destination?.ffi(), name, maxBytes.toULong())

    /** The defaults. */
    public companion object {
        /** The most bytes an archive's files may unpack to by default, 1 GiB. */
        public val DEFAULT_MAX_BYTES: Long = defaultArchiveMaxBytes().toLong()
    }
}

/**
 * A document's pdf or epub that the platform's store holds, from [Client.storeBody], to give
 * a new document with [DocumentBody.Stored] or read from the store.
 */
public class StoredDocumentBody internal constructor(internal val handle: FfiStoredBody) : AutoCloseable {
    /** Frees the native memory now, not when collected; later calls throw [IllegalStateException]. */
    override fun close(): Unit = handle.destroy()

    /** The SHA-256 the store holds it under. */
    public val sha256: FileHash get() = handle.sha256()

    /** Whether it is a pdf or an epub. */
    public val kind: BodyKind get() = handle.kind().public()

    /** Its length in bytes. */
    public val size: Long get() = handle.size().toLong()

    override fun toString(): String = "StoredDocumentBody($kind $sha256, $size bytes)"
}

/** The pdf or epub of a new document. */
public sealed interface DocumentBody {
    /** One the platform's store holds already. */
    public data class Stored(public val body: StoredDocumentBody) : DocumentBody

    /** [body], a [kind]. */
    public data class Given(public val body: Body, public val kind: BodyKind) : DocumentBody
}

/** One item of a listing: its reference, its metadata, and its content when asked for. */
public class ListedItem internal constructor(
    /** The item at the state it was read at. */
    public val item: ItemRef<Kind>,
    /** Its `.metadata`. */
    public val metadata: Metadata,
    content: () -> Content?,
) {
    /** Its `.content`, when the listing read it. */
    public val content: Content? by lazy(content)

    override fun toString(): String = "ListedItem($item)"
}

/** An item a listing could not read, and why. */
public data class UnreadableItem(
    /** The item at the state it was listed at. */
    public val item: ItemRef<Kind>,
    /** Why it could not be read. */
    public val error: AccountException,
)

internal fun FfiUnreadable.public(): UnreadableItem = UnreadableItem(item.public(), error.public())

/** Every item of the account, and the ones that could not be read. */
public data class Listing(
    /** The items read. */
    public val items: List<ListedItem>,
    /** The items that could not be read. */
    public val unreadable: List<UnreadableItem>,
)

/** What an edit of many items did. */
public data class ManyResult<out K : Kind>(
    /** The items edited, at their new states. */
    public val done: List<ItemRef<K>>,
    /** The items that changed since they were read, at their current states. */
    public val changed: List<ItemRef<K>>,
    /** The items the account no longer lists. */
    public val notFound: List<ItemRef<K>>,
)

internal fun <K : Kind> FfiManyResult.public(): ManyResult<K> =
    ManyResult(done.map { it.typed() }, changed.map { it.typed() }, notFound.map { it.typed() })
