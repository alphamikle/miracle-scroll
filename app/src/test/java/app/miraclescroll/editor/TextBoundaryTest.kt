package app.miraclescroll.editor

import app.miraclescroll.editor.text.InkRect
import org.junit.Assert.*
import org.junit.Test

class TextBoundaryTest {
  private val kept = listOf(CropRows(20, 100), CropRows(145, 240))
  private val move = TextBoundary.Grip(0, 0)

  @Test fun fallbackIsInsideOneKeptStripEvenAtTheImageCorners() {
    assertNull(TextBoundary.at(780, kept, 10, 100))
    assertNull(TextBoundary.at(780, kept, 780, 145))
    assertNull(TextBoundary.at(780, kept, -1, 239))
    val top = requireNotNull(TextBoundary.at(780, kept, 0, 20))
    assertEquals(0, top.box.left)
    assertEquals(20, top.box.top)
    val bottom = requireNotNull(TextBoundary.at(780, kept, 779, 239))
    assertEquals(780, bottom.box.right)
    assertEquals(240, bottom.box.bottom)
    val moved = bottom.drag(move, -10000, -10000, 0)
    assertEquals(145, moved.box.top)
    assertEquals(0, moved.box.left)
    assertEquals(bottom.box.width, moved.box.width)
    assertEquals(bottom.box.height, moved.box.height)
  }

  @Test fun marginsAreClippedBeforeConfirmation() {
    val target = requireNotNull(TextBoundary.at(780, kept, 60, 90))
    val proposal = target.propose(InkRect(-5, 62, 155, 132))
    assertEquals(InkRect(0, 62, 155, 100), proposal.box)
    assertFalse(proposal.box.encloses(InkRect(0, 62, 155, 101)))
    assertEquals(target, target.propose(InkRect(0, 130, 155, 161)))
  }

  @Test fun gripsCannotCrossOrBridgeACutoutEvenOnOneRow() {
    for (rows in listOf(kept, listOf(CropRows(60, 61)))) {
      val target = requireNotNull(TextBoundary.at(780, rows, 55, 60))
      for (i in -1..1) for (j in -1..1) for (dx in listOf(-900, 900)) for (dy in listOf(-500, 500)) {
        val box = target.drag(TextBoundary.Grip(i, j), dx, dy, 0).box
        assertTrue(box.left >= 0 && box.right <= 780)
        assertTrue(box.top >= rows.first().top && box.bottom <= rows.first().bottom)
        assertTrue(box.width >= 8 && box.height >= minOf(rows.first().height, 8))
      }
    }
  }

  @Test fun cornerResizeAndSnapBackPreserveTheOriginalProposal() {
    val target = requireNotNull(TextBoundary.at(780, kept, 390, 60))
      .propose(InkRect(340, 38, 440, 82))
    val grip = TextBoundary.Grip(1, -1)
    val adjusted = target.drag(grip, 29, -10, 3)
    assertEquals(InkRect(340, 28, 469, 82), adjusted.box)
    assertFalse(adjusted.unchanged)
    assertEquals(target, adjusted.drag(grip, -27, 9, 3))
    assertTrue(target.unchanged)
    assertFalse(target.drag(grip, 1, 0, 3).unchanged)
  }
}
