package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.TextPaint
import app.miraclescroll.PngFiles
import app.miraclescroll.editor.text.CaptureTextStore
import app.miraclescroll.editor.text.TextDocument
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.editor.text.TextTemplate
import app.miraclescroll.editor.text.closestRegion
import app.miraclescroll.editor.text.exportedRegions
import app.miraclescroll.editor.text.replacementRegion
import app.miraclescroll.owned
import app.miraclescroll.testApp
import java.io.File
import java.util.BitSet
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TextHistoryTest {
  private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = 26f
    color = Color.BLACK
  }
  private val left = TextRegion("Cards", Rect(20, 10, 146, 70), lines = listOf(Rect(28, 20, 101, 56)), captured = true)
  private val right = TextRegion("Files", Rect(136, 10, 264, 70), lines = listOf(Rect(150, 20, 215, 56)), captured = true)
  private val labels = listOf(left, right)
  private val document = TextDocument()

  private fun template(region: TextRegion): TextTemplate {
    val bounds = region.bounds
    val paper = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
    paper.eraseColor(Color.WHITE)
    val mask = BitSet(paper.width * paper.height)
    for (line in region.lines) for (y in line.top until line.bottom) {
      val offset = (y - bounds.top) * paper.width - bounds.left
      mask.set(offset + line.left, offset + line.right)
    }
    return TextTemplate(region, bounds, paper, paint, Layout.Alignment.ALIGN_NORMAL,
      8, 10, paper.width - 16, 1, 0f, 1f, clearedPixels = mask)
  }

  private fun exported() = exportedRegions(labels, document.edits, listOf(CropRows(0, 88)), 0)
    .sortedBy { it.bounds.left }.map { it.text }

  @Test fun resizedReplacementAndErasureInvalidateEarlierStringsInPaintOrder() {
    val first = template(left)
    val resized = template(TextRegion("Mail", Rect(24, 12, 132, 68), lines = listOf(Rect(28, 20, 96, 56))))
    assertTrue(document.commit(first, "Mail"))
    assertTrue(document.commit(template(right), "Maps"))
    assertEquals(listOf("Mail", "Maps"), exported())
    assertTrue(document.commit(resized, "42"))
    assertEquals(listOf("42", "Maps"), exported())
    val tighter = template(TextRegion("42", Rect(26, 14, 115, 66), lines = listOf(Rect(32, 22, 76, 57))))
    assertTrue(document.commit(tighter, ""))
    assertEquals(listOf("Maps"), exported())
    document.undo()
    assertEquals(listOf("42", "Maps"), exported())
    document.undo()
    assertEquals(listOf("Mail", "Maps"), exported())
    document.redo()
    document.redo()
    assertEquals(listOf("Maps"), exported())
    document.undo()
    assertTrue(document.commit(resized, "Mail"))
    assertEquals(listOf("Mail", "Maps"), exported())
    assertFalse(document.canRedo)
  }

  @Test fun tapBeyondCapturedPatchReturnsLatestVisibleEditAndRespectsAdjacentLabel() = withCapturedLabels { image ->
    val first = template(left)
    val neighbor = template(right)
    assertTrue(document.commit(first, "Mail"))
    assertTrue(document.commit(neighbor, "Maps"))
    assertSame(first, document.select(testApp, image, 19, 38))
    assertSame(neighbor, document.select(testApp, image, 150, 38))
    val resized = template(TextRegion("Mail", Rect(24, 12, 132, 68), lines = listOf(Rect(28, 20, 96, 56))))
    assertTrue(document.commit(resized, "42"))
    assertSame(resized, document.select(testApp, image, 19, 38))
    assertSame(resized, document.select(testApp, image, 21, 38))
    assertSame(neighbor, document.select(testApp, image, 151, 38))
    document.undo()
    assertSame(first, document.select(testApp, image, 19, 38))
  }

  @Test fun directReplacementHitWinsWithinNeighborReachAndKeepsColumnsDistinct() = withCapturedLabels { image ->
    val moved = template(left).copy(alignment = Layout.Alignment.ALIGN_OPPOSITE)
    val neighbor = template(right)
    assertTrue(document.commit(moved, "Mail"))
    assertTrue(document.commit(neighbor, "Maps"))
    // The new end-aligned word reaches the left margin of the second column.
    val x = 136
    val y = 38
    assertSame(right, closestRegion(labels, x, y))
    assertFalse(right.lines.single().contains(x, y))
    val line = requireNotNull(document.edits.first().replacementRegion()).lines.single()
    assertTrue(line.contains(x, y))
    assertSame(moved, document.select(testApp, image, x, y))
    assertSame(neighbor, document.select(testApp, image, 151, y))
    assertSame(neighbor, document.select(testApp, image, 142, y))
  }

  private fun withCapturedLabels(test: suspend (LongScreenshotCropView.Image) -> Unit) = runBlocking {
    val files = PngFiles()
    try {
      val file = Bitmap.createBitmap(280, 88, Bitmap.Config.ARGB_8888).owned { source ->
        source.eraseColor(Color.WHITE)
        val canvas = Canvas(source)
        labels.forEach { canvas.drawText(it.text, it.lines.single().left.toFloat(), 47f, paint) }
        File(requireNotNull(files.write(source).path))
      }
      try {
        CaptureTextStore.save(testApp, file, 280, 88, labels)
        assertEquals(labels, CaptureTextStore.read(testApp, file, null, 280, 88))
        val image = requireNotNull(LongScreenshotCropView.Image.decode(file))
        image.preview.owned {
          test(image)
        }
      } finally {
        CaptureTextStore.remove(file)
      }
    } finally {
      files.delete()
    }
  }

  @Test fun directHitWinsAtAnExclusiveEdgeEvenIfTheNeighborHasACloserBaseline() {
    val first = TextRegion("One", Rect(30, 30, 80, 50))
    val second = TextRegion("Two", Rect(80, 20, 180, 80))
    assertSame(second, closestRegion(listOf(first, second), 80, 40))
    assertSame(first, closestRegion(listOf(first, second), 79, 40))
  }
}
