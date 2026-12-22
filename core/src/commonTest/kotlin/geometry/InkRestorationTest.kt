package geometry

import app.miraclescroll.editor.text.InkMeasurement
import app.miraclescroll.editor.text.InkOffset
import app.miraclescroll.editor.text.InkRect
import app.miraclescroll.editor.text.InkRegistration
import app.miraclescroll.editor.text.InkRestoration
import app.miraclescroll.editor.text.InkSampling
import app.miraclescroll.editor.text.coverage
import app.miraclescroll.editor.text.inkDistance
import app.miraclescroll.editor.text.mixInk
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InkRestorationTest {
  private val black = 0xff000000.toInt()
  private val white = -1
  private val area = InkRect(100, 200, 132, 216)
  private val field = InkRect(103, 202, 129, 214)
  private val plan = assertNotNull(InkSampling.plan(area, area, field, emptyList(), "II", 8f, false))

  private fun original() = IntArray(32 * 16) {
    if (it / 32 in 5..10 && (it % 32 == 7 || it % 32 == 20)) black else white
  }

  @Test fun projectsColorAndInterpolatesAllChannels() {
    assertEquals(765, inkDistance(black, white))
    assertEquals(128, coverage(0xff7f7f7f.toInt(), white, black))
    assertEquals(0, coverage(black, white, 0xfffefefe.toInt()))
    assertEquals(0x80808080.toInt(), mixInk(0, white, 1, 2))
  }

  @Test fun rejectsFlatImagesAndClippedFields() {
    assertNull(plan.measure(IntArray(512) { white }, black))
    assertNull(InkSampling.plan(area, InkRect(104, 200, 132, 216), field, emptyList(), "II", 8f, false))
    assertFailsWith<IllegalArgumentException> { plan.measure(IntArray(12), null) }
  }

  @Test fun measuresLocalInkAndRemovesOnlyTheReconstructedStroke() {
    val source = original()
    val sample = assertNotNull(plan.measure(source, null))
    assertEquals(area, plan.frame)
    assertEquals(InkRect(3, 2, 29, 14), plan.legal)
    assertEquals(listOf(InkRect(7, 5, 21, 11)), sample.lines)
    assertEquals(black, sample.color)
    assertEquals(765, sample.contrast)
    val patch = InkRect(5, 3, 23, 13)
    val raster = IntArray(patch.width * patch.height)
    for (y in 2..7) raster[y * patch.width + 2] = black
    val paper = InkRestoration.restore(sample, patch, raster, 8, 1f)
    assertFalse(paper.textured)
    for (i in paper.pixels.indices) {
      val neighbor = i / patch.width in 2..7 && i % patch.width == 15
      assertEquals(if (neighbor) black else white, paper.pixels[i])
    }
    assertContentEquals(original(), source)
  }

  @Test fun alignsShiftedRasterAndBreaksTiesAtZero() {
    val sample = assertNotNull(plan.measure(original(), null))
    val raster = IntArray(36 * 20)
    val rect = InkRect(0, 0, 32, 16)
    assertEquals(InkOffset(0, 0), InkRegistration.align(sample, rect, raster))
    for (y in 5..10) {
      for (x in listOf(7, 20)) raster[(y + 2 - 1) * 36 + x + 2 + 2] = black
    }
    assertEquals(InkOffset(-2, 1), InkRegistration.align(sample, rect, raster))
  }

  @Test fun interpolatesGradientsButDoesNotBlendHardEdges() {
    fun restore(right: Int) = InkRestoration.restore(
      InkMeasurement(3, 1, intArrayOf(black, white, right), intArrayOf(0, 255, 0),
        emptyList(), white, 765),
      InkRect(1, 0, 2, 1), intArrayOf(black), 8, 1f
    )
    val ramp = restore(0xff080402.toInt())
    assertEquals(0xff040201.toInt(), ramp.pixels.single())
    assertFalse(ramp.textured)
    val edge = restore(0xffff0000.toInt())
    assertEquals(black, edge.pixels.single())
    assertTrue(edge.textured)
  }

  @Test fun boundsFidelityAndGuardsEditsFromSparseCorrections() {
    val source = original()
    val sample = assertNotNull(plan.measure(source, null))
    val raster = IntArray(source.size) { if (source[it] == black) black else 0 }
    val paper = InkRestoration.restore(sample, InkRect(0, 0, 32, 16), raster, 8, 1f)
    assertEquals(.85f, paper.compare(source, 1f, false).fidelity)
    assertEquals(.6f, paper.compare(source, .6f, true).fidelity)
    assertEquals(0f, paper.compare(paper.pixels, 1f, true).fidelity)
    val predicted = source.copyOf()
    val left = 6 * 32 + 7
    val right = 6 * 32 + 20
    val gray = 0xff040404.toInt()
    predicted[left] = gray
    predicted[right] = gray
    val comparison = paper.compare(predicted, 1f, true)
    assertEquals(1f - 24f / (12 * 765), comparison.fidelity)
    predicted[left + 2] = black
    assertNotNull(comparison.corrections).preserve(predicted, 8f)
    assertEquals(gray, predicted[left])
    assertEquals(black, predicted[left + 2])
    assertEquals(black, predicted[right])
  }
}
