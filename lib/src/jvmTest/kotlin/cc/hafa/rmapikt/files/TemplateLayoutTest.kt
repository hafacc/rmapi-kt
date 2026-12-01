package cc.hafa.rmapikt.files

import cc.hafa.rmapikt.ItemId
import cc.hafa.rmapikt.LayoutException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BLACK = 0xff000000.toInt()

class TemplateLayoutTest {
    @Test
    fun aPageTemplateNameReadsAsAPaperOrAnAccountTemplate() {
        assertEquals(PageTemplate.BuiltIn(Paper.LinesSmall), PageTemplate.parse("P Lines small"))
        assertEquals(PageTemplate.BuiltIn(Paper.DotsSmallTop), PageTemplate.parse("P Dots S top"))
        assertEquals(PageTemplate.BuiltIn(Paper.LandscapeLinesSmall), PageTemplate.parse("LS Lines small"))
        assertEquals(PageTemplate.BuiltIn(Paper.LandscapeDayPlanner), PageTemplate.parse("ls dayplanner"))
        assertEquals(PageTemplate.OnTablet("LS Grid small"), PageTemplate.parse("LS Grid small"))
        assertEquals(PageTemplate.OnTablet("P Grid"), PageTemplate.parse(" P Grid "))
        assertEquals("P Grid", PageTemplate.OnTablet("P Grid").toString())
        assertFailsWith<IllegalArgumentException> { PageTemplate.OnTablet("P Lines small") }
        assertNull(PageTemplate.parse(""))
        assertNull(PageTemplate.parse("x:p"))
        assertEquals(
            PageTemplate.Account(ItemId("3f2504e0-4f89-41d3-9a0c-0305e82c3301"), true),
            PageTemplate.parse("3f2504e0-4f89-41d3-9a0c-0305e82c3301:l"),
        )
        assertEquals("P Lines small", PageTemplate.BuiltIn(Paper.LinesSmall).toString())
        assertEquals(
            "3f2504e0-4f89-41d3-9a0c-0305e82c3301:l",
            PageTemplate.Account(ItemId("3f2504e0-4f89-41d3-9a0c-0305e82c3301"), true).toString(),
        )
        assertEquals("P Dots S", Paper.DotsSmall.pageName())
        assertEquals("P Grid margin med", Paper.GridMarginMedium.pageName())
        assertEquals("P Week 2", Paper.Week2.pageName())
        assertEquals("LS One storyboard 2", Paper.LandscapeOneStoryboard2.pageName())
        assertEquals(73, Paper.entries.size)
        for (paper in Paper.entries) {
            assertEquals(PageTemplate.BuiltIn(paper), PageTemplate.parse(paper.pageName()))
            val drawing = Template.builtIn(paper).layout(PageSize(2160f, 1620f))
            assertEquals(paper == Paper.Blank, drawing.marks.isEmpty(), paper.name)
        }
    }

    @Test
    fun aPaperLaysOutAsShapesInThePagesPixels() {
        // a reMarkable 2 page scrolled below its screen
        val drawing = Template.builtIn(Paper.DotsSmall).layout(PageSize(1404f, 1872f).scrolled(2169f))
        assertEquals(1404f, drawing.width)
        assertEquals(2169f, drawing.height)
        assertEquals(1768, drawing.marks.size)
        assertEquals(
            TemplateMark.Shape(
                listOf(
                    PathStep.MoveTo(0f, 0f),
                    PathStep.LineTo(1f, 0f),
                    PathStep.LineTo(1f, 1f),
                    PathStep.LineTo(0f, 1f),
                    PathStep.LineTo(0f, 0f),
                    PathStep.Close,
                ),
                emptyList(),
                1f,
                BLACK,
                BLACK,
            ),
            drawing.marks.first(),
        )
    }

    @Test
    fun aLandscapePageHasTheSameDrawingMovedToItsMiddle() {
        val upright = Template.builtIn(Paper.CalligraphyMedium).layout(PageSize(1404f, 1872f))
        val landscape = Template.builtIn(Paper.CalligraphyMedium).layout(PageSize(1872f, 1404f))
        assertEquals(1872f, landscape.width)
        assertEquals(1404f, landscape.height)
        val dashed = upright.marks.first()
        assertIs<TemplateMark.Shape>(dashed)
        assertEquals(listOf(6.5f, 8.5f), dashed.dash)
        assertEquals(listOf(PathStep.MoveTo(-234f, 99f), PathStep.LineTo(1638f, 99f)), dashed.steps)
        val moved = landscape.marks.first()
        assertIs<TemplateMark.Shape>(moved)
        assertEquals(listOf(PathStep.MoveTo(0f, 99f), PathStep.LineTo(1872f, 99f)), moved.steps)
        val solid = upright.marks[3]
        assertIs<TemplateMark.Shape>(solid)
        assertEquals(emptyList(), solid.dash)
    }

    @Test
    fun textComesBackAtItsBaseline() {
        val text = buildJsonObject {
            put("type", "text")
            put("text", "Notes")
            put("fontSize", 30)
            put("bold", true)
            put(
                "position",
                buildJsonObject {
                    put("x", "templateWidth - textWidth")
                    put("y", 40)
                },
            )
        }
        val mark = Template.create("Text").setItems(listOf(text)).layout(PageSize(1404f, 1872f)).marks.single()
        assertIs<TemplateMark.Text>(mark)
        assertEquals("Notes", mark.text)
        assertTrue(mark.bold)
        assertEquals(BLACK, mark.color)
        assertTrue(mark.x > 1300f && mark.x < 1404f)
        assertEquals(40f, mark.y)
    }

    @Test
    fun aTemplateThatCannotBeLaidOutThrowsWhy() {
        val path = buildJsonObject {
            put("type", "path")
            put(
                "data",
                buildJsonArray {
                    add(JsonPrimitive("M"))
                    add(JsonPrimitive("nothing"))
                    add(JsonPrimitive(0))
                },
            )
        }
        assertFailsWith<LayoutException.Undefined> {
            Template.create("Bad").setItems(listOf(path)).layout(PageSize(1404f, 1872f))
        }
    }

    @Test
    fun aPageSizeNoPageCouldHaveIsRefused() {
        for ((width, height) in listOf(0f to 10f, 10f to -1f, Float.NaN to 10f, 10f to Float.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { PageSize(width, height) }
        }
        val screen = PageSize(300f, 400f)
        assertEquals(400f, screen.pageHeight)
        for (pageHeight in listOf(399f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFailsWith<IllegalArgumentException> { screen.scrolled(pageHeight) }
        }
        val scrolled = screen.scrolled(650f)
        assertEquals(listOf(300f, 400f, 650f), listOf(scrolled.width, scrolled.height, scrolled.pageHeight))
        assertEquals(screen, scrolled.scrolled(400f))
    }
}
