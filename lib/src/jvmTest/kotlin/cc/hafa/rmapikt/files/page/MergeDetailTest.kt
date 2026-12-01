package cc.hafa.rmapikt.files.page

import cc.hafa.rmapikt.AuthorException
import cc.hafa.rmapikt.library.ConflictReason
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** What a refused merge of each pair under `testdata/rm` names, as `testdata/README.md` describes it. */
class MergeDetailTest {
    private val rm = File(checkNotNull(System.getProperty("rmapi.testdata.rm")))

    private fun refused(case: String): MergeException {
        val ours = Page.read(rm.resolve("merge-$case-ours.rm").readBytes())
        val theirs = Page.read(rm.resolve("merge-$case-theirs.rm").readBytes())
        return assertFailsWith<MergeException> { ours.merge(theirs) }
    }

    @Test
    fun aRefusedMergeNamesTheItemPartOrAuthorItStoppedAt() {
        val values = assertIs<MergeException.Values>(refused("live-values"))
        assertEquals(CrdtId(1, 14u), values.item)
        assertEquals(values, refused("live-values"))
        assertEquals(ConflictReason.Page(values), ConflictReason.Page(refused("live-values")))
        assertNotEquals<MergeException>(values, refused("neighbors"))
        assertIs<ItemSequence.Node>(values.sequence)
        assertEquals(CrdtId(1, 15u), assertIs<MergeException.Neighbors>(refused("neighbors")).item)
        assertEquals(MergePart.Unknown, assertIs<MergeException.Differs>(refused("unknown-block")).part)
        assertEquals(MergePart.SceneInfo, assertIs<MergeException.Differs>(refused("scene-info-tail")).part)
        val authors = assertIs<MergeException.Authors>(refused("moved-author"))
        assertIs<AuthorException.Moved>(authors.error)
        assertEquals(authors.error, authors.cause)
    }
}
