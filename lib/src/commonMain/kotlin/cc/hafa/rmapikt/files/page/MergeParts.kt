package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.RmapiException
import cc.hafa.rmapikt.ffi.FfiCrdtId
import cc.hafa.rmapikt.ffi.FfiMergePart
import cc.hafa.rmapikt.ffi.FfiResolveException
import cc.hafa.rmapikt.ffi.FfiSequence

/**
 * The id of a node or item in one page's blocks: an author number and that author's counter.
 *
 * An `IllegalArgumentException` for an [author] outside 0 to 255, the numbers a file can name.
 */
public data class CrdtId(
    /** The author's number in the page's author table. */
    public val author: Int,
    /** The author's counter. */
    public val counter: ULong,
) {
    init {
        requireByte(author, "an author number")
    }

    /** The id as `author:counter`. */
    override fun toString(): String = "$author:$counter"
}

internal fun FfiCrdtId.public(): CrdtId = CrdtId(author.toInt(), counter)

/** require [value] to fit in a byte, as the file stores [what] */
internal fun requireByte(value: Int, what: String) {
    require(value in 0..UByte.MAX_VALUE.toInt()) { "$what is $value, outside 0 to ${UByte.MAX_VALUE}" }
}

/** require [value], if given, to fit in four unsigned bytes, as the file stores [what] */
internal fun requireU32(value: Long?, what: String) {
    require(value == null || value in 0..UInt.MAX_VALUE.toLong()) {
        "$what is $value, outside 0 to ${UInt.MAX_VALUE}"
    }
}

/** require [value] to fit in two bytes, as the file stores [what] */
internal fun requireShort(value: Int, what: String) {
    require(value in 0..UShort.MAX_VALUE.toInt()) { "$what is $value, outside 0 to ${UShort.MAX_VALUE}" }
}

/** The sequence of a page a merge or resolve failure is in, the core's `Sequence`. */
public sealed interface ItemSequence {
    /** The items of scene tree node [id]. */
    public data class Node(public val id: CrdtId) : ItemSequence

    /** The characters of the typed text. */
    public data object Text : ItemSequence
}

internal fun FfiSequence.public(): ItemSequence = when (this) {
    is FfiSequence.Node -> ItemSequence.Node(id.public())
    is FfiSequence.Text -> ItemSequence.Text
}

/** A part of a page that must be the same on both sides of a merge, the core's `MergePart`. */
public sealed interface MergePart {
    /** The file header. */
    public data object Header : MergePart

    /** The bytes after the last block. */
    public data object Trailing : MergePart

    /** The author table block's header or unread bytes. */
    public data object AuthorIds : MergePart

    /** The migration info block. */
    public data object MigrationInfo : MergePart

    /** The page info block's header or unread bytes. */
    public data object PageInfo : MergePart

    /** The scene info block's header or unread bytes. */
    public data object SceneInfo : MergePart

    /** The scene tree entry for [node]. */
    public data class SceneTree(public val node: CrdtId) : MergePart

    /** The tree node block for [node]. */
    public data class TreeNode(public val node: CrdtId) : MergePart

    /** The typed text block's id or header. */
    public data object Text : MergePart

    /** The block of erased [item] in [sequence]. */
    public data class Item(public val sequence: ItemSequence, public val item: CrdtId) : MergePart

    /** The blocks the core cannot read. */
    public data object Unknown : MergePart
}

internal fun FfiMergePart.public(): MergePart = when (this) {
    is FfiMergePart.Header -> MergePart.Header
    is FfiMergePart.Trailing -> MergePart.Trailing
    is FfiMergePart.AuthorIds -> MergePart.AuthorIds
    is FfiMergePart.MigrationInfo -> MergePart.MigrationInfo
    is FfiMergePart.PageInfo -> MergePart.PageInfo
    is FfiMergePart.SceneInfo -> MergePart.SceneInfo
    is FfiMergePart.SceneTree -> MergePart.SceneTree(node.public())
    is FfiMergePart.TreeNode -> MergePart.TreeNode(node.public())
    is FfiMergePart.Text -> MergePart.Text
    is FfiMergePart.Item -> MergePart.Item(sequence.public(), item.public())
    is FfiMergePart.Unknown -> MergePart.Unknown
}

/** Why a page could not be resolved, the core's `ResolveError`. */
public sealed class ResolveException(message: String, private val fields: List<Any?> = emptyList()) :
    RmapiException(message) {
    /** [item] in [sequence] names [neighbor], which is not in the sequence. */
    public class MissingNeighbor internal constructor(
        public val sequence: ItemSequence,
        public val item: CrdtId,
        public val neighbor: CrdtId,
        message: String,
    ) : ResolveException(message, listOf(sequence, item, neighbor))

    /** Two items in [sequence] have the id [item]. */
    public class DuplicateItem internal constructor(
        public val sequence: ItemSequence,
        public val item: CrdtId,
        message: String,
    ) : ResolveException(message, listOf(sequence, item))

    /** The neighbors of the items of [sequence] contradict each other. */
    public class Cycle internal constructor(public val sequence: ItemSequence, message: String) :
        ResolveException(message, listOf(sequence))

    /** [node] contains itself. */
    public class NestedCycle internal constructor(public val node: CrdtId, message: String) :
        ResolveException(message, listOf(node))

    /** Two shown items place [node]. */
    public class NodePlacedTwice internal constructor(public val node: CrdtId, message: String) :
        ResolveException(message, listOf(node))

    /** [node] is nested deeper than a page may nest. */
    public class NestedTooDeep internal constructor(public val node: CrdtId, message: String) :
        ResolveException(message, listOf(node))

    /** The typed text shows more characters than a page may. */
    public class TextTooLong internal constructor(message: String) : ResolveException(message)

    /** Whether [other] is the same failure: of the same kind, with the same message and details. */
    override fun equals(other: Any?): Boolean =
        other is ResolveException && other::class == this::class && other.message == message && other.fields == fields

    override fun hashCode(): Int = 31 * (31 * this::class.hashCode() + message.hashCode()) + fields.hashCode()
}

/** the public exception, or null for a failure a newer core added */
internal fun FfiResolveException.publicOrNull(): ResolveException? = when (this) {
    is FfiResolveException.MissingNeighbor ->
        ResolveException.MissingNeighbor(sequence.public(), item.public(), neighbor.public(), description)
    is FfiResolveException.DuplicateItem ->
        ResolveException.DuplicateItem(sequence.public(), item.public(), description)
    is FfiResolveException.Cycle -> ResolveException.Cycle(sequence.public(), description)
    is FfiResolveException.NestedCycle -> ResolveException.NestedCycle(node.public(), description)
    is FfiResolveException.NodePlacedTwice -> ResolveException.NodePlacedTwice(node.public(), description)
    is FfiResolveException.NestedTooDeep -> ResolveException.NestedTooDeep(node.public(), description)
    is FfiResolveException.TextTooLong -> ResolveException.TextTooLong(description)
    is FfiResolveException.Other -> null
}
