package app.miraclescroll.editor

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorObjectsTest {
  @Test fun annotationStyleAndTransformSurviveDuplicationReorderingAndHistory() {
    val document = EditorObjects()
    val shape = EditorObject(document.newId(), EditorTool.ROUNDED_RECTANGLE,
      EditorFrame(30f, 50f, 80f, 40f), EditorStyle(fill = Color.CYAN, stroke = 9f))
    val label = EditorObject(document.newId(), EditorTool.TEXT, EditorFrame(56f, 62f, 180f, 100f),
      text = "First line\nSecond line")
    document.commit(listOf(shape, label), label.id)

    val styled = label.copy(frame = EditorFrame(80f, 95f, 220f, 130f), rotation = 35f,
      style = EditorStyle(color = Color.BLUE, opacity = 0.65f, font = EditorFont.SERIF,
        fontSize = 32f, bold = true, italic = true, underline = true, strike = true,
        alignment = EditorAlignment.RIGHT, lineSpacing = 1.4f, background = Color.YELLOW,
        outline = Color.WHITE, shadow = Color.BLACK))
    document.replace(styled)
    assertEquals(styled, document.selected)
    document.undo()
    assertEquals(label, document.selected)
    document.redo()
    assertEquals(styled, document.selected)

    document.duplicate(12f, 18f)
    val duplicate = requireNotNull(document.selected)
    assertNotEquals(styled.id, duplicate.id)
    assertEquals(styled.copy(id = duplicate.id, frame = styled.frame.moved(12f, 18f)), duplicate)
    document.reorder(forward = false)
    assertEquals(listOf(shape, duplicate, styled), document.items)
    document.delete()
    assertNull(document.selected)
    assertEquals(listOf(shape, styled), document.items)

    document.undo()
    assertEquals(duplicate, document.selected)
    document.undo()
    assertEquals(listOf(shape, styled, duplicate), document.items)
    document.redo()
    assertEquals(listOf(shape, duplicate, styled), document.items)

    document.replace(duplicate.copy(text = "Revised\nSecond line"))
    assertFalse(document.canRedo)
    assertEquals(styled, document.items.last())
  }

  @Test fun transformedInkAndEraserStayInTheSameLocalCoordinates() {
    val document = EditorObjects()
    val ink = EditorObject(document.newId(), EditorTool.PENCIL, EditorFrame(100f, 200f, 80f, 60f),
      EditorStyle(stroke = 4f), rotation = 90f, localWidth = 40f, localHeight = 20f,
      points = listOf(EditorPoint(0f, 10f), EditorPoint(40f, 10f)))
    val erasedSource = EditorPoint(140f, 210f)
    val keptSource = EditorPoint(140f, 250f)
    document.commit(listOf(ink), ink.id)

    val roundTrip = ink.source(EditorPoint(10f, 10f))
    assertEquals(erasedSource.x, roundTrip.x, 0.001f)
    assertEquals(erasedSource.y, roundTrip.y, 0.001f)
    assertTrue(ink.hit(erasedSource, 0f))
    assertTrue(ink.hit(keptSource, 0f))
    assertFalse(ink.hit(EditorPoint(160f, 250f), 0f))

    val erased = ink.copy(erasures = listOf(EditorErasure(
      listOf(EditorPoint(10f, 6f), EditorPoint(10f, 14f)), 8f)))
    document.replace(erased)
    assertFalse(requireNotNull(document.selected).hit(erasedSource, 0f))
    assertTrue(requireNotNull(document.selected).hit(keptSource, 0f))
    document.undo()
    assertTrue(requireNotNull(document.selected).hit(erasedSource, 0f))
    document.redo()
    assertFalse(requireNotNull(document.selected).hit(erasedSource, 0f))
  }

  @Test fun privacyBatchUndoesTogetherAndReviewChangesUndoIndividually() {
    val document = EditorObjects()
    val manual = EditorObject(document.newId(), EditorTool.BLUR, EditorFrame(40f, 600f, 100f, 24f))
    document.commit(listOf(manual), manual.id)
    val nearTop = EditorFrame(2f, 4f, 20f, 10f)
    val nearBottom = EditorFrame(1420f, 127633f, 18f, 25f)
    val first = EditorObject(document.newId(), EditorTool.PIXELATE,
      EditorFrame.padded(nearTop, 6, 1440, 127660), detection = nearTop, padding = 6)
    val second = EditorObject(document.newId(), EditorTool.COVER,
      EditorFrame.padded(nearBottom, 6, 1440, 127660), detection = nearBottom, padding = 6)
    assertEquals(EditorFrame(0f, 0f, 28f, 20f), first.frame)
    assertEquals(EditorFrame(1414f, 127627f, 26f, 33f), second.frame)
    document.commit(listOf(manual, first, second), first.id)

    document.undo()
    assertEquals(listOf(manual), document.items)
    assertEquals(manual, document.selected)
    document.redo()
    assertEquals(listOf(manual, first, second), document.items)

    val adjusted = first.copy(frame = first.frame.moved(8f, 5f), style = first.style.copy(intensity = 23))
    document.replace(adjusted)
    val adjustedWithProvenance = adjusted.copy(manuallyAdjustedDetection = nearTop)
    document.selectedId = second.id
    document.delete()
    assertEquals(listOf(manual, adjustedWithProvenance), document.items)
    document.undo()
    assertEquals(listOf(manual, adjustedWithProvenance, second), document.items)
    document.undo()
    assertEquals(listOf(manual, first, second), document.items)
    document.undo()
    assertEquals(listOf(manual), document.items)
  }
}
