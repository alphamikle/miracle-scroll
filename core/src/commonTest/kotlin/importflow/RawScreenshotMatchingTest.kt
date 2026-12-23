package app.miraclescroll.importflow

import app.miraclescroll.util.PanelOverlap
import app.miraclescroll.util.PixelBuffer
import app.miraclescroll.util.StitchBody
import app.miraclescroll.util.StitchRows
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawScreenshotMatchingTest {
  private val width = 384
  private val height = 641
  private val body = StitchBody(0, height)

  // The only distinguishing pixel is to the right of the last luma sample.
  // Resolving these pages requires the complete raw row, including the last column.
  private fun sketch(index: Int, rowId: (Int) -> Int): ScreenshotSketch {
    val image = object : PixelBuffer {
      override val width = this@RawScreenshotMatchingTest.width
      override val height = this@RawScreenshotMatchingTest.height
      override fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        for (row in 0 until height) {
          val start = offset + row * stride
          pixels.fill(0xff000000.toInt(), start, start + width)
          if (x + width == this.width) pixels[start + width - 1] = 0xff000000.toInt() or rowId(y + row)
        }
      }
    }
    val rows = StitchRows.read(image, 0, width, 1) {}.whole
    return ScreenshotSketch(index, rows, RecordingSample(0, width, height, ByteArray(height * RECORDING_COLUMNS)))
  }

  @Test fun twentyShuffledRawPagesRecoverEverySignedOverlapAcrossTheAnchor() {
    val tops = List(20) { i -> i * 401 + (i % 4) * 23 }
    val shuffled = tops.shuffled(Random(87))
    val pages = shuffled.mapIndexed { index, top ->
      sketch(index) { y ->
        if (y < 40 || y >= height - 32) 10000 + y else top + y
      }
    }
    val layout = ScreenshotGraph.resolve(pages, false, {}, {})
    assertEquals(tops.map { shuffled.indexOf(it) }, layout.pages.map { it.sourceIndex })
    assertEquals(tops.map { it - shuffled.first() }, layout.positions)
    assertTrue(layout.positions.first() < 0 && layout.positions.last() > 0)
    assertTrue(layout.cuts.isEmpty())
    assertNull(layout.gap)
  }

  @Test fun equallySupportedRawDisplacementsCannotEstablishOrder() {
    val first = sketch(0) { it }
    val second = sketch(1) { y ->
      when (y) {
        in 50..109 -> y + 123
        in 160..219 -> y + 291
        else -> y + 1000
      }
    }
    assertNull(PanelOverlap.displacement(first.rows, second.rows, body) {})
    for (pages in listOf(listOf(first, second), listOf(second, first))) {
      assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(pages, false, {}, {}) }
    }
  }

  @Test fun repeatedRowsCannotVoteForAnArbitraryCopyOfATile() {
    val first = sketch(0) { it % 64 }
    val duplicate = sketch(1) { it % 64 }
    val shifted = sketch(2) { (it + 17) % 64 }
    assertEquals(0, PanelOverlap.displacement(first.rows, duplicate.rows, body) {})
    assertNull(PanelOverlap.displacement(first.rows, shifted.rows, body) {})
    assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(listOf(first, shifted), false, {}, {}) }
  }

  @Test fun automaticOrderKeepsTheFirstDuplicateAndFallsBackWhenRawRowsAreRepainted() {
    val columns = RECORDING_COLUMNS
    val document = Random(241).nextBytes((height + 760) * columns)
    val tops = listOf(380, 760, 380, 0)
    val samples = tops.mapIndexed { index, top ->
      val pixels = ByteArray(height * columns) { i ->
        val value = document[top * columns + i].toInt() and 255
        (value / 2 + top / 190).toByte()
      }
      RecordingSample(index.toLong(), width, height, pixels)
    }
    val plan = ImportPlanner.screenshots(samples)
    assertEquals(listOf(3, 0, 1), plan.pages.map { it.sourceIndex })
    assertEquals(listOf(0, 380, 760), plan.pages.map { it.position })
    assertEquals(height + 760, plan.height)
    val manual = listOf(samples[3], samples[0], samples[2], samples[1])
    val failure = assertFailsWith<ImportFailure> { ImportPlanner.orderedScreenshots(manual, true) }
    assertEquals(2, failure.pair)
  }

  @Test fun aLongerCyclicMatchMustNotHideTheOppositeDirection() {
    // The fourth page exercises the parallel batch as well as the sequential path.
    for (count in 3..4) {
      val offsets = listOf(0, 110, 120, 140).take(count)
      val cyclic = offsets.mapIndexed { i, top -> sketch(i) { (it + top) % height } }
      assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(cyclic, false, {}, {}) }
    }
  }

  @Test fun repaintingOneEdgeCannotHideAContradictoryCycle() {
    val columns = RECORDING_COLUMNS
    val period = 1200
    val texture = Random(923).nextBytes(period * columns)
    // A -> B and B -> C share exact rows. C -> A wraps around with a
    // small brightness change, so it can only be detected from luma.
    val pages = listOf(0, 400, 800).mapIndexed { index, top ->
      val rows = LongArray(height) { (top + it).toLong() }
      val pixels = ByteArray(height * columns) { i ->
        val raw = i + top * columns
        val value = texture[raw % texture.size].toInt() and 255
        (if (raw >= texture.size) minOf(255, value + 2) else value).toByte()
      }
      ScreenshotSketch(index, rows, RecordingSample(index.toLong(), width, height, pixels))
    }
    assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(pages, false, {}, {}) }
  }

  @Test fun repeatedWitnessesInOneDirectionCannotHideAConflictingCycle() {
    val first = sketch(0) { y ->
      when (y) {
        in 0..11 -> 1200 + y
        in 50..61 -> 1200 + y - 50
        else -> y
      }
    }
    val pages = listOf(first, sketch(1) { 400 + it }, sketch(2) { 800 + it }, sketch(3) { 1050 + it })
    for (count in 3..4) {
      assertFailsWith<ImportFailure> { ScreenshotGraph.resolve(pages.take(count), false, {}, {}) }
    }
  }
}
