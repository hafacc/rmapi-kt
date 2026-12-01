package cc.hafa.rmapikt.testing

import cc.hafa.rmapikt.AccountException
import cc.hafa.rmapikt.library.UntilSentException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FailuresTest {
    @Test
    fun builtFailuresAnswerAsTheCoresDo() {
        assertTrue(Failures.transport("no route").isOffline)
        val store = Failures.store("no space left")
        assertFalse(store.isOffline)
        assertFalse(store.isTransient)
        assertEquals(503, Failures.status(503).status)
        assertTrue(Failures.status(503).isTransient)
        assertTrue(Failures.status(401).isUnauthorized)

        val sync = Failures.sync(Failures.status(401))
        assertIs<AccountException.Status>(sync.error)
        assertSame(sync.error, sync.cause)
        assertTrue(sync.isUnauthorized)
    }

    @Test
    fun aBuiltStoreFailureGivesBackWhatTheStoreThrew() {
        val thrown = IOException("no space left")
        for (failure in listOf(Failures.store(thrown), Failures.store("full", thrown))) {
            assertSame(thrown, failure.storeError())
            assertSame(thrown, failure.cause)
        }
        assertEquals("no space left", Failures.store(thrown).reason)
        assertEquals(IOException().toString(), Failures.store(IOException()).reason)
        assertSame(thrown, Failures.sync(Failures.store(thrown)).storeError())
        assertSame(thrown, Failures.syncStore(thrown).storeError())
        assertSame(thrown, Failures.syncStore("full", thrown).cause)
        assertNull(Failures.store("full").storeError())
    }

    @Test
    fun aSyncThatRanOutOfTimeIsTransientWhateverFailedLast() {
        assertTrue(UntilSentException.TimedOut(null, "out of time").isTransient)
        assertTrue(UntilSentException.TimedOut(Failures.store("full"), "out of time").isTransient)
    }
}
