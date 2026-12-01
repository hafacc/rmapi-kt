@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.AuthorException
import cc.hafa.rmapikt.RmapiException
import cc.hafa.rmapikt.publicOrNull
import cc.hafa.rmapikt.ffi.FfiBlocksException
import cc.hafa.rmapikt.ffi.FfiMergeException
import cc.hafa.rmapikt.ffi.FfiMergeSide
import cc.hafa.rmapikt.ffi.FfiPageEditException
import cc.hafa.rmapikt.ffi.FfiReadException
import cc.hafa.rmapikt.ffi.FfiResolveException

/** Why bytes could not be read as a `.rm` page, the core's `ReadError`. */
public sealed class ReadException(message: String, private val fields: List<Any?> = emptyList()) :
    RmapiException(message) {
    /** Shorter than a `.rm` header, or a version 3 or 5 page that ends inside a stroke. */
    public class TooShort internal constructor(message: String) : ReadException(message)

    /** The bytes where a header would be, [header], are not a `.rm` header. */
    public class NotRm internal constructor(public val header: ByteArray, message: String) :
        ReadException(message, header.toList())

    /** The header is not a version 6 header. */
    public class NotVersion6 internal constructor(message: String) : ReadException(message)

    /** The page holds more blocks than a page may. */
    public class TooManyBlocks internal constructor(message: String) : ReadException(message)

    /** A `.rm` header of [version], which the core does not read. */
    public class UnsupportedVersion internal constructor(public val version: String, message: String) :
        ReadException(message, listOf(version))

    /** A version 3 or 5 page counts [count] where only [remaining] bytes are left. */
    public class CountTooLarge internal constructor(
        public val count: Long,
        public val remaining: Long,
        message: String,
    ) : ReadException(message, listOf(count, remaining))

    /** Whether [other] is the same failure: of the same kind, with the same message and details. */
    override fun equals(other: Any?): Boolean =
        other is ReadException && other::class == this::class && other.message == message && other.fields == fields

    override fun hashCode(): Int = 31 * (31 * this::class.hashCode() + message.hashCode()) + fields.hashCode()
}

/** A side of a merge. */
public enum class MergeSide {
    /** The page merged into. */
    OURS,

    /** The page merged in. */
    THEIRS,
}

/** Why two pages could not be merged without guessing, the core's `MergeError`; keep both. */
public sealed class MergeException(
    message: String,
    cause: Throwable? = null,
    private val fields: List<Any?> = emptyList(),
) : RmapiException(message, cause) {
    /** [side] is not a version 6 page, for the [error] its read gives. */
    public class Unreadable internal constructor(
        public val side: MergeSide,
        public val error: ReadException,
        message: String,
    ) : MergeException(message, error, listOf(side, error))

    /** [side] holds something the merge cannot write back as it was. */
    public class Unrepresentable internal constructor(public val side: MergeSide, message: String) :
        MergeException(message, fields = listOf(side))

    /** The author tables cannot be combined, as [error] says. */
    public class Authors internal constructor(public val error: AuthorException, message: String) :
        MergeException(message, error, listOf(error))

    /** [item] in [sequence] has a different live value on each side. */
    public class Values internal constructor(
        public val sequence: ItemSequence,
        public val item: CrdtId,
        message: String,
    ) : MergeException(message, fields = listOf(sequence, item))

    /** [item] in [sequence] was inserted between different neighbors on each side. */
    public class Neighbors internal constructor(
        public val sequence: ItemSequence,
        public val item: CrdtId,
        message: String,
    ) : MergeException(message, fields = listOf(sequence, item))

    /** [part], which must be the same on both sides, differs. */
    public class Differs internal constructor(public val part: MergePart, message: String) :
        MergeException(message, fields = listOf(part))

    /** The merged page does not resolve, as [error] says. */
    public class Unresolved internal constructor(public val error: ResolveException, message: String) :
        MergeException(message, error, listOf(error))

    /** Whether [other] is the same failure: of the same kind, with the same message and details. */
    override fun equals(other: Any?): Boolean =
        other is MergeException && other::class == this::class && other.message == message && other.fields == fields

    override fun hashCode(): Int = 31 * (31 * this::class.hashCode() + message.hashCode()) + fields.hashCode()
}

/** Why an edit of a page could not start, the core's `EditError`. */
public sealed class EditException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The page can only be read: a version 3 or 5 page, or a damaged one. */
    public class ReadOnly internal constructor(message: String) : EditException(message)

    /** The page's author table takes no further author, as [error] says. */
    public class Authors internal constructor(public val error: AuthorException, message: String) :
        EditException(message, error)

    /** The page has no room for another author. */
    public class TooLarge internal constructor(message: String) : EditException(message)
}

/** Why an edit of a layer failed, the core's `LayerError`; the page is as it was. */
public sealed class LayerException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The page already uses the highest id. */
    public class CountersUsedUp internal constructor(message: String) : LayerException(message)

    /** The edit is more than a page may hold. */
    public class TooLarge internal constructor(message: String) : LayerException(message)

    /** [slot] names no item of the layer. */
    public class SlotNotFound internal constructor(public val slot: Long, message: String) : LayerException(message)

    /** The page is damaged, with why its items give no order as [error] if that is the damage. */
    public class Damaged internal constructor(public val error: ResolveException?, message: String) :
        LayerException(message, error)
}

/** Why an edit of the typed text failed, the core's `TextError`; the page is as it was. */
public sealed class TextException(message: String, cause: Throwable? = null) : RmapiException(message, cause) {
    /** The page already uses the highest id. */
    public class CountersUsedUp internal constructor(message: String) : TextException(message)

    /** The edit is more than a page may hold. */
    public class TooLarge internal constructor(message: String) : TextException(message)

    /** [start] to [end] is backward, or past [endOfText]. */
    public class BadTextRange internal constructor(
        public val start: Int,
        public val end: Int,
        public val endOfText: Int,
        message: String,
    ) : TextException(message)

    /** [offset] splits a character. */
    public class NotOnCharBoundary internal constructor(public val offset: Int, message: String) :
        TextException(message)

    /** The page is damaged, with why its items give no order as [error] if that is the damage. */
    public class Damaged internal constructor(public val error: ResolveException?, message: String) :
        TextException(message, error)
}

private fun FfiMergeSide.public(): MergeSide = when (this) {
    FfiMergeSide.OURS -> MergeSide.OURS
    FfiMergeSide.THEIRS -> MergeSide.THEIRS
}

private fun FfiReadException.public(): Throwable = when (this) {
    is FfiReadException.TooShort -> ReadException.TooShort(description)
    is FfiReadException.NotRm -> ReadException.NotRm(header, description)
    is FfiReadException.NotVersion6 -> ReadException.NotVersion6(description)
    is FfiReadException.TooManyBlocks -> ReadException.TooManyBlocks(description)
    is FfiReadException.UnsupportedVersion -> ReadException.UnsupportedVersion(version, description)
    is FfiReadException.CountTooLarge -> ReadException.CountTooLarge(count.toLong(), remaining.toLong(), description)
    is FfiReadException.Other -> IllegalStateException(description)
}

@Suppress("CyclomaticComplexMethod")
internal fun FfiMergeException.public(): Throwable = when (this) {
    is FfiMergeException.Unreadable -> when (val read = error.public()) {
        is ReadException -> MergeException.Unreadable(side.public(), read, description)
        else -> IllegalStateException(description, read)
    }
    is FfiMergeException.Unrepresentable -> MergeException.Unrepresentable(side.public(), description)
    is FfiMergeException.Authors ->
        error.publicOrNull()?.let { MergeException.Authors(it, description) } ?: IllegalStateException(description)
    is FfiMergeException.Values -> MergeException.Values(sequence.public(), item.public(), description)
    is FfiMergeException.Neighbors -> MergeException.Neighbors(sequence.public(), item.public(), description)
    is FfiMergeException.Differs -> MergeException.Differs(part.public(), description)
    is FfiMergeException.Unresolved ->
        error.publicOrNull()?.let { MergeException.Unresolved(it, description) } ?: IllegalStateException(description)
    is FfiMergeException.Other -> IllegalStateException(description)
}

@Suppress("CyclomaticComplexMethod")
private fun FfiPageEditException.public(): Throwable = when (this) {
    is FfiPageEditException.EditReadOnly -> EditException.ReadOnly(description)
    is FfiPageEditException.EditAuthors ->
        error.publicOrNull()?.let { EditException.Authors(it, description) } ?: IllegalStateException(description)
    is FfiPageEditException.EditTooLarge -> EditException.TooLarge(description)
    is FfiPageEditException.LayerCountersUsedUp -> LayerException.CountersUsedUp(description)
    is FfiPageEditException.LayerTooLarge -> LayerException.TooLarge(description)
    is FfiPageEditException.LayerSlotNotFound -> LayerException.SlotNotFound(slot.toLong(), description)
    is FfiPageEditException.LayerDamaged -> LayerException.Damaged(error?.publicOrNull(), description)
    is FfiPageEditException.TextCountersUsedUp -> TextException.CountersUsedUp(description)
    is FfiPageEditException.TextTooLarge -> TextException.TooLarge(description)
    is FfiPageEditException.TextBadTextRange ->
        TextException.BadTextRange(start.toInt(), end.toInt(), endOfText.toInt(), description)
    is FfiPageEditException.TextNotOnCharBoundary -> TextException.NotOnCharBoundary(offset.toInt(), description)
    is FfiPageEditException.TextDamaged -> TextException.Damaged(error?.publicOrNull(), description)
    is FfiPageEditException.NoLayer -> NoSuchElementException(description)
    is FfiPageEditException.BadStrokes -> IllegalArgumentException(description)
    is FfiPageEditException.NoText -> IllegalStateException(description)
    is FfiPageEditException.NoInstall -> IllegalStateException(description)
    is FfiPageEditException.Released -> IllegalStateException(description)
    is FfiPageEditException.Other -> IllegalStateException(description)
}

private fun FfiBlocksException.public(): Throwable = when (this) {
    is FfiBlocksException.Read -> error.public()
    is FfiBlocksException.Resolve -> error.publicOrNull() ?: IllegalStateException(description)
    is FfiBlocksException.Invalid -> IllegalArgumentException(description)
}

/** the public exception of one of this package's families, or null for another */
internal val pagePublic: (Throwable) -> Throwable? = { thrown ->
    when (thrown) {
        is FfiBlocksException -> thrown.public()
        is FfiReadException -> thrown.public()
        is FfiMergeException -> thrown.public()
        is FfiPageEditException -> thrown.public()
        is FfiResolveException -> thrown.publicOrNull() ?: IllegalStateException(thrown.message)
        else -> null
    }
}
