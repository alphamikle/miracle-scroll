package app.miraclescroll.editor

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorInteractionTest {
  @Test fun eachDrawingToolCreatesAnObjectAtNativeCoordinatesThroughItsGesture() {
    val test = Fixture()
    val tools = listOf(EditorTool.RECTANGLE, EditorTool.ROUNDED_RECTANGLE, EditorTool.CIRCLE, EditorTool.ELLIPSE,
      EditorTool.LINE, EditorTool.ARROW, EditorTool.POLYGON, EditorTool.PENCIL, EditorTool.MARKER,
      EditorTool.HIGHLIGHTER, EditorTool.BADGE, EditorTool.CALLOUT, EditorTool.FRAME, EditorTool.POINTER,
      EditorTool.TEXT, EditorTool.BLUR, EditorTool.PIXELATE, EditorTool.COVER)
    val start = EditorPoint(250f, 125000f)
    val end = EditorPoint(320f, 125055f)
    for (tool in tools) {
      test.document.selectedId = null
      test.interaction.tool = tool
      val count = test.document.items.size
      assertTrue(tool.label, test.interaction.down(start, 0.5f))
      test.interaction.move(end, 0.5f)
      assertEquals("The open gesture stays editable as a draft", count, test.document.items.size)
      assertEquals(count + 1, test.interaction.items.size)
      test.interaction.up(end, 0.5f)
      val item = requireNotNull(test.document.selected)
      assertEquals(tool, item.tool)
      assertEquals(test.styles(tool), item.style)
      assertEquals(start.x, item.frame.left, 0.001f)
      assertEquals(start.y, item.frame.top, 0.001f)
      assertEquals(70f, item.frame.width, 0.001f)
      val expectedHeight = if (tool == EditorTool.CIRCLE || tool == EditorTool.BADGE) 70f else 55f
      assertEquals(expectedHeight, item.frame.height, 0.001f)
      assertEquals(item, test.created.last())
      assertEquals(count + 1, test.document.items.size)
    }
    test.document.selectedId = null
    test.interaction.tool = EditorTool.BADGE
    assertTrue(test.interaction.click(EditorPoint(650f, 125100f), 1f))
    assertEquals(listOf(1, 2), test.document.items.filter { it.tool == EditorTool.BADGE }.map { it.number })
    assertEquals(tools.size + 1, test.created.size)
  }

  @Test fun selectionMovesResizesRotatesAndCancelsDraftsWithoutPollutingHistory() {
    val test = Fixture()
    test.interaction.tool = EditorTool.RECTANGLE
    test.drag(EditorPoint(100f, 200f), EditorPoint(220f, 280f))
    val original = requireNotNull(test.document.selected)
    test.interaction.tool = EditorTool.SELECT
    test.drag(EditorPoint(144f, 246f), EditorPoint(184f, 276f))
    val moved = requireNotNull(test.document.selected)
    assertEquals(EditorFrame(140f, 230f, 120f, 80f), moved.frame)
    test.drag(EditorPoint(260f, 310f), EditorPoint(290f, 330f))
    val resized = requireNotNull(test.document.selected)
    assertEquals(EditorFrame(140f, 230f, 150f, 100f), resized.frame)
    test.drag(EditorPoint(215f, 198f), EditorPoint(297f, 280f))
    val rotated = requireNotNull(test.document.selected)
    assertEquals(90f, rotated.rotation, 0.01f)
    assertEquals(resized.frame, rotated.frame)

    assertTrue(test.interaction.down(EditorPoint(215f, 280f), 1f))
    test.interaction.move(EditorPoint(250f, 340f), 1f)
    assertFalse(test.interaction.items.single() == rotated)
    test.interaction.cancel()
    assertEquals(listOf(rotated), test.interaction.items)
    assertEquals(rotated, test.document.selected)

    test.document.undo()
    assertEquals(resized, test.document.selected)
    test.document.undo()
    assertEquals(moved, test.document.selected)
    test.document.undo()
    assertEquals(original, test.document.selected)
    test.document.redo()
    assertEquals(moved, test.document.selected)

    test.interaction.tool = EditorTool.PAN
    assertFalse(test.interaction.down(EditorPoint(155f, 250f), 1f))
  }

  @Test fun eraserChangesInkButKeepsShapesAndCancelledColorPickDoesNotApply() {
    val test = Fixture()
    test.interaction.tool = EditorTool.RECTANGLE
    test.drag(EditorPoint(30f, 30f), EditorPoint(160f, 140f))
    val shape = requireNotNull(test.document.selected)
    test.document.selectedId = null
    test.interaction.tool = EditorTool.MARKER
    test.drag(EditorPoint(48f, 90f), EditorPoint(144f, 90f))
    val ink = requireNotNull(test.document.selected)

    test.document.selectedId = null
    test.interaction.tool = EditorTool.ERASER
    assertTrue(test.interaction.down(EditorPoint(90f, 70f), 1f))
    test.interaction.move(EditorPoint(90f, 102f), 1f)
    assertEquals(listOf(shape, ink), test.document.items)
    test.interaction.up(EditorPoint(90f, 104f), 1f)
    assertEquals(shape, test.document.items.first())
    val erased = test.document.items.last()
    assertFalse(erased.hit(EditorPoint(90f, 90f), 0f))
    assertTrue(erased.hit(EditorPoint(130f, 90f), 0f))
    test.document.undo()
    assertEquals(ink, test.document.items.last())
    test.document.redo()
    assertEquals(erased, test.document.items.last())

    val picks = mutableListOf<EditorPoint>()
    test.interaction.pickColor = { picks.add(it) }
    val point = EditorPoint(92.5f, 75.25f)
    assertTrue(test.interaction.down(point, 2f))
    test.interaction.up(point, 2f, allowColor = false)
    assertTrue(picks.isEmpty())
    assertTrue(test.interaction.click(point, 2f))
    assertEquals(listOf(point), picks)
    assertNull(test.document.selected)
  }

  private class Fixture {
    val document = EditorObjects()
    val created = mutableListOf<EditorObject>()
    val styles: (EditorTool) -> EditorStyle = { tool ->
      EditorStyle.forTool(tool).copy(color = if (tool == EditorTool.COVER) Color.BLACK else Color.CYAN)
    }
    val interaction = EditorInteraction(document, 1f, 1440, 127660, styles, {}, { created.add(it) })

    fun drag(from: EditorPoint, to: EditorPoint) {
      assertTrue(interaction.down(from, 1f))
      interaction.move(to, 1f)
      interaction.up(to, 1f)
    }
  }
}
