package cc.hafa.rmapikt.kind

/**
 * The kind of item an [cc.hafa.rmapikt.ItemRef] names, as a type: a call that takes only a
 * document's reference takes an `ItemRef<Document>`, so a folder's does not compile.
 *
 * These types have no values; they only mark references.
 */
public sealed interface Kind

/** A kind that is one kind of item, as opposed to [AnyKind]. */
public sealed interface OneKind : Kind

/** The kind of a document. */
public abstract class Document private constructor() : OneKind

/** The kind of a folder. */
public abstract class Folder private constructor() : OneKind

/** The kind of a template. */
public abstract class Template private constructor() : OneKind

/** No kind known: the kind of a reference made from an id and a hash. */
public abstract class AnyKind private constructor() : Kind
