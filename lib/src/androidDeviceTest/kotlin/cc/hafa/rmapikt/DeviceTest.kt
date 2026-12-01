package cc.hafa.rmapikt

import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.hafa.rmapikt.bench.blankPage
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.DeviceModel
import cc.hafa.rmapikt.files.page.NewStroke
import cc.hafa.rmapikt.files.page.POINT_FIELDS
import cc.hafa.rmapikt.files.page.PageChange
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.library.Document
import cc.hafa.rmapikt.library.Library
import cc.hafa.rmapikt.platform.MemoryBlobStore
import cc.hafa.rmapikt.platform.MemoryStateStore
import cc.hafa.rmapikt.platform.StateStore
import cc.hafa.rmapikt.testing.FakeCloud
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The AAR on a device: its library loads through JNA for the device's ABI, and the offline
 * library works end to end against a [FakeCloud], which the same library carries.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val cloud = FakeCloud()

    @AfterTest
    fun shutdown() {
        cloud.close()
    }

    private suspend fun open(blobs: MemoryBlobStore, state: StateStore): Library =
        Library.load(Client.fromSession(cloud.newSession(), cloud.platform(blobs, state), cloud.options()))

    private fun line(x: Float): NewStroke {
        val points = FloatArray(3 * POINT_FIELDS) { index -> if (index % POINT_FIELDS == 0) x + index else 1f }
        return NewStroke(Pen.FINELINER_2, Color.BLACK, points)
    }

    private suspend fun Library.notebook(): Document = entries().filterIsInstance<Document>().single()

    private suspend fun Library.strokes(): List<List<Float>> =
        notebook().pages().single().open(DeviceModel.RM110) { page ->
            page.changesSince().strokes.filterNotNull().map { it.storedPoints().toList() }
        }

    @Test
    fun offlineEditsAreSavedReopenedAndSynced(): Unit = runBlocking {
        cloud.seed { notebook("notebook", listOf(blankPage())) }
        // what the app keeps between launches: the bodies and the saved state
        val blobs = MemoryBlobStore()
        val state = MemoryStateStore()
        val first = open(blobs, state)
        first.sync()

        val before = cloud.traffic().requests
        first.notebook().rename("renamed on a phone")
        val drawn = line(10f)
        first.notebook().pages().single().open(DeviceModel.RM110) { page ->
            val seen = page.version
            val slots = page.edit().addLayer("Layer 1").addStrokes(listOf(drawn, drawn))
            val changes = page.changesSince(seen)
            assertEquals(slots.toList(), changes.strokes.filterNotNull().map { it.slot })
            assertEquals(2, changes.steps.count { it is PageChange.StrokeAdd })
        }
        first.save()
        assertEquals(before, cloud.traffic().requests, "edits are offline")

        val reopened = open(blobs, state)
        assertEquals("renamed on a phone", reopened.notebook().name)
        assertEquals(listOf(drawn.points.toList(), drawn.points.toList()), reopened.strokes())
        reopened.sync()
        assertTrue(cloud.items().any { it.name == "renamed on a phone" })

        val fresh = open(MemoryBlobStore(), MemoryStateStore())
        fresh.sync()
        assertEquals("renamed on a phone", fresh.notebook().name)
        assertEquals(2, fresh.strokes().size)
    }
}
