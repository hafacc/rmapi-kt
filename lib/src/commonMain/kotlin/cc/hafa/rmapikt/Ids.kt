package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiDestination
import cc.hafa.rmapikt.ffi.FfiItemKind
import cc.hafa.rmapikt.ffi.FfiParent
import cc.hafa.rmapikt.ffi.FfiRef
import cc.hafa.rmapikt.ffi.accountStorageName
import cc.hafa.rmapikt.ffi.fileHashOf
import cc.hafa.rmapikt.ffi.mintItemId
import cc.hafa.rmapikt.ffi.mintPageId
import cc.hafa.rmapikt.ffi.parseFileHash
import cc.hafa.rmapikt.ffi.parseItemId
import cc.hafa.rmapikt.ffi.parsePageId
import cc.hafa.rmapikt.kind.AnyKind
import cc.hafa.rmapikt.kind.Document
import cc.hafa.rmapikt.kind.Folder
import cc.hafa.rmapikt.kind.Kind
import cc.hafa.rmapikt.kind.OneKind
import cc.hafa.rmapikt.kind.Template
import kotlinx.serialization.Serializable

/** An item's id: a lower-case hyphenated uuid, which never changes. */
@JvmInline
public value class ItemId internal constructor(public val value: String) {
    override fun toString(): String = value

    /** Parsing an item id. */
    public companion object {
        /** Parses a lower-case hyphenated uuid, throwing [ParseIdException] for other text. */
        public fun parse(text: String): ItemId = rust { parseItemId(text) }

        /** A new item id, drawn at random. */
        public fun mint(): ItemId = mintItemId()
    }
}

/** A page's id: a lower-case hyphenated uuid, which never changes. */
@Serializable
@JvmInline
public value class PageId internal constructor(public val value: String) {
    override fun toString(): String = value

    /** Parsing a page id. */
    public companion object {
        /** Parses a lower-case hyphenated uuid, throwing [ParseIdException] for other text. */
        public fun parse(text: String): PageId = rust { parsePageId(text) }

        /** A new page id, drawn at random. */
        public fun mint(): PageId = mintPageId()
    }
}

/** The SHA-256 of a blob's contents, as 64 lower-case hex digits, which is its address in the cloud. */
@JvmInline
public value class FileHash internal constructor(public val value: String) {
    override fun toString(): String = value

    /** Parsing and computing a file hash. */
    public companion object {
        /** Parses 64 lower-case hex digits, throwing [ParseHashException] for other text. */
        public fun parse(text: String): FileHash = rust { parseFileHash(text) }

        /** The SHA-256 of [bytes]. */
        public fun of(bytes: ByteArray): FileHash = fileHashOf(bytes)
    }
}

/** A device's id, as a tablet's serial or a client's registered uuid. */
@Serializable
@JvmInline
public value class DeviceId(public val value: String) {
    override fun toString(): String = value
}

/** The account a device is registered to, as its device token's `auth0-userid` claim names it. */
@JvmInline
public value class AccountId(public val value: String) {
    /** The id as a file or database name: the hex SHA-256 of the id. */
    public val storageName: String get() = accountStorageName(this)

    override fun toString(): String = value
}

/** What kind an item is. */
public enum class ItemKind {
    /** A pdf, an epub or a notebook. */
    DOCUMENT,

    /** A folder. */
    FOLDER,

    /** A template. */
    TEMPLATE,
}

internal fun FfiItemKind.public(): ItemKind = when (this) {
    FfiItemKind.DOCUMENT -> ItemKind.DOCUMENT
    FfiItemKind.FOLDER -> ItemKind.FOLDER
    FfiItemKind.TEMPLATE -> ItemKind.TEMPLATE
}

internal fun ItemKind.ffi(): FfiItemKind = when (this) {
    ItemKind.DOCUMENT -> FfiItemKind.DOCUMENT
    ItemKind.FOLDER -> FfiItemKind.FOLDER
    ItemKind.TEMPLATE -> FfiItemKind.TEMPLATE
}

/**
 * An item named at one state: its [id], and the [hash] of the state it was read at.
 *
 * An edit takes a reference and fails if the item changed since; an edit that keeps the item
 * returns its new reference. [K] is the item's kind ([cc.hafa.rmapikt.kind]): a reference the
 * core read or checked has its kind, so a call that takes only a [DocumentRef] takes no
 * other. One made with [of] from an id and a hash is an `ItemRef<AnyKind>`, whose kind
 * [Client.checkDocument], [Client.checkFolder] or [Client.checkTemplate] checks.
 */
public class ItemRef<out K : Kind> private constructor(
    /** The item's stable id. */
    public val id: ItemId,
    /** The hash of the item's state. */
    public val hash: FileHash,
    /** The item's kind, or null for a reference whose kind is not known. */
    public val kind: ItemKind?,
) {
    /** The reference, with its kind no longer known. */
    public fun untyped(): ItemRef<AnyKind> = of(id, hash)

    internal fun ffi(): FfiRef = FfiRef(id, hash, kind?.ffi())

    /** Whether [other] names the same item at the same state. */
    override fun equals(other: Any?): Boolean = other is ItemRef<*> && other.id == id && other.hash == hash

    override fun hashCode(): Int = id.hashCode() * 31 + hash.hashCode()

    override fun toString(): String = "ItemRef(${kind ?: "any"} $id $hash)"

    /** Making a reference. */
    public companion object {
        /** A reference to [id] at [hash], whose kind is not known. */
        public fun of(id: ItemId, hash: FileHash): ItemRef<AnyKind> = ItemRef(id, hash, null)

        internal fun <K : Kind> of(ref: FfiRef): ItemRef<K> = ItemRef(ref.id, ref.hash, ref.kind?.public())
    }
}

/** A reference to a document. */
public typealias DocumentRef = ItemRef<Document>

/** A reference to a folder. */
public typealias FolderRef = ItemRef<Folder>

/** A reference to a template. */
public typealias TemplateRef = ItemRef<Template>

/** A reference whose kind the core checked, of one of the three kinds. */
public typealias TypedRef = ItemRef<OneKind>

/** the reference, of the kind the core says it is */
internal fun FfiRef.public(): ItemRef<Kind> = ItemRef.of(this)

/** the reference, of kind [K], which the call it came from names */
internal fun <K : Kind> FfiRef.typed(): ItemRef<K> = ItemRef.of(this)

/** Where an item lives: the root, the trash, or a folder by its id. */
public sealed interface Parent {
    /** The top level of the account. */
    public data object Root : Parent

    /** The trash. */
    public data object Trash : Parent

    /** The folder with id [id]. */
    public data class Folder(public val id: ItemId) : Parent
}

/** Where a new or moved item goes: the root, the trash, or a folder. */
public sealed interface Destination {
    /** The top level of the account. */
    public data object Root : Destination

    /** The trash. */
    public data object Trash : Destination

    /** The folder [folder]. */
    public data class Folder(public val folder: FolderRef) : Destination
}

internal fun Parent.ffi(): FfiParent = when (this) {
    Parent.Root -> FfiParent.Root
    Parent.Trash -> FfiParent.Trash
    is Parent.Folder -> FfiParent.Folder(id)
}

internal fun FfiParent.public(): Parent = when (this) {
    FfiParent.Root -> Parent.Root
    FfiParent.Trash -> Parent.Trash
    is FfiParent.Folder -> Parent.Folder(id)
}

internal fun Destination.ffi(): FfiDestination = when (this) {
    Destination.Root -> FfiDestination.Root
    Destination.Trash -> FfiDestination.Trash
    is Destination.Folder -> FfiDestination.Folder(folder.ffi())
}
