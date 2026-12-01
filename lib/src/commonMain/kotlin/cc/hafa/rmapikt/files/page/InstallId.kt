package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.ffi.mintInstallId
import cc.hafa.rmapikt.ffi.parseInstallId
import cc.hafa.rmapikt.rust

/** One install of an app that edits pages, as a lower-case hyphenated uuid; a page names its authors by it. */
@JvmInline
public value class InstallId internal constructor(public val value: String) {
    override fun toString(): String = value

    /** Parsing an install id. */
    public companion object {
        /** Parses a lower-case hyphenated uuid, throwing [IllegalArgumentException] for other text. */
        public fun parse(text: String): InstallId = rust { parseInstallId(text) }

        /** A new install id, drawn at random, for a program to keep and edit pages as. */
        public fun mint(): InstallId = mintInstallId()
    }
}

