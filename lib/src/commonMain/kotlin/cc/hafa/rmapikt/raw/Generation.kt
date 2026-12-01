package cc.hafa.rmapikt.raw

/** The account's counter of root writes, which a root write names to win only over the one it read. */
@JvmInline
public value class Generation(public val value: Long) {
    override fun toString(): String = value.toULong().toString()
}
