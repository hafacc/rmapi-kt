package cc.hafa.rmapikt.files.page

private const val RAW_LENGTH = 25
private const val UNLISTED_TAG: Byte = 1
private const val UUID_BYTES = 16
private const val COUNTER_AT = 17
private const val BYTE_BITS = 8
private const val BYTE_MASK = 0xff
private const val HEX = "0123456789abcdef"

/** which bytes of a uuid a hyphen follows in its text */
private val HYPHEN_AFTER = setOf(3, 5, 7, 9)

/** the twenty-five bytes of a lasting id, spelled as the core's `Display` spells them */
private fun lastingText(raw: ByteArray): String {
    var counter = 0UL
    for (index in RAW_LENGTH - 1 downTo COUNTER_AT) {
        counter = (counter shl BYTE_BITS) or (raw[index].toInt() and BYTE_MASK).toULong()
    }
    val author = if (raw[0] == UNLISTED_TAG) {
        (raw[1].toInt() and BYTE_MASK).toString()
    } else {
        buildString {
            for (index in 0 until UUID_BYTES) {
                val byte = raw[index + 1].toInt() and BYTE_MASK
                append(HEX[byte ushr 4]).append(HEX[byte and 0xf])
                if (index in HYPHEN_AFTER) append('-')
            }
        }
    }
    return "$author:$counter"
}

/** the install a lasting id's author is, if the page's author table lists it */
private fun lastingInstall(raw: ByteArray): InstallId? =
    if (raw[0] == UNLISTED_TAG) null else InstallId(lastingText(raw).substringBefore(':'))

private fun checked(raw: ByteArray): ByteArray {
    require(raw.size == RAW_LENGTH) { "a lasting id is $RAW_LENGTH bytes, not ${raw.size}" }
    return raw
}

/**
 * The id of a layer, which names the same layer in every copy of a page, across reads,
 * merges and syncs.
 */
public class LayerId internal constructor(internal val raw: ByteArray) {
    /** The id's twenty-five bytes, a new array each call. */
    public fun toBytes(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean = other is LayerId && other.raw.contentEquals(raw)

    override fun hashCode(): Int = raw.contentHashCode()

    /** The making install, or author number, and its counter, as `author:counter`. */
    override fun toString(): String = lastingText(raw)

    /** Making a layer id from bytes, and the page's root. */
    public companion object {
        /** The page's root, which holds its layers and is not one itself. */
        public val ROOT: LayerId = LayerId(
            ByteArray(RAW_LENGTH).also {
                it[0] = UNLISTED_TAG
                it[COUNTER_AT] = 1
            },
        )

        /** The id [bytes] from [toBytes] spell, throwing [IllegalArgumentException] for other than 25 bytes. */
        public fun fromBytes(bytes: ByteArray): LayerId = LayerId(checked(bytes).copyOf())
    }
}

/**
 * The id of a stroke or highlight, which names the same item in every copy of a page,
 * across reads, merges and syncs, where a slot names it only while one page is held.
 */
public class DrawnId internal constructor(internal val raw: ByteArray) {
    /** The install that drew the item, if the page's author table lists it. */
    public val install: InstallId? get() = lastingInstall(raw)

    /** The drawing author's counter for the item. */
    public val counter: ULong get() = lastingText(raw).substringAfter(':').toULong()

    /** The id's twenty-five bytes, a new array each call. */
    public fun toBytes(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean = other is DrawnId && other.raw.contentEquals(raw)

    override fun hashCode(): Int = raw.contentHashCode()

    /** The drawing install, or author number, and its counter, as `author:counter`. */
    override fun toString(): String = lastingText(raw)

    /** Making a drawn id from bytes. */
    public companion object {
        /** The id [bytes] from [toBytes] spell, throwing [IllegalArgumentException] for other than 25 bytes. */
        public fun fromBytes(bytes: ByteArray): DrawnId = DrawnId(checked(bytes).copyOf())
    }
}

/**
 * A page's version, which moves with every change and which only that page understands; a
 * page hands it out, and takes it back in [PageView.changesSince].
 */
public class PageVersion internal constructor(internal val stamp: Int, internal val number: Long) {
    override fun equals(other: Any?): Boolean = other is PageVersion && other.stamp == stamp && other.number == number

    override fun hashCode(): Int = stamp * 31 + number.hashCode()

    override fun toString(): String = "PageVersion(${stamp.toUInt()}, ${number.toULong()})"
}
