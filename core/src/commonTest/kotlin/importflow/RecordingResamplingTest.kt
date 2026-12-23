package app.miraclescroll.importflow

import kotlin.random.Random
import kotlin.test.*

class RecordingResamplingTest {
  private val width = 432
  private val height = 960
  private val columns = RECORDING_COLUMNS
  private val tops = listOf(0, 307, 596, 886, 1190, 1499, 1780)
  private val rows = tops.last() + height

  // High contrast letters on paper. Each glyph has five sampled columns,
  // seven double-height strokes and one column of spacing.
  private fun text(seed: Int): IntArray {
    val letters = listOf(
      intArrayOf(14, 17, 17, 31, 17, 17, 17), // A
      intArrayOf(30, 17, 17, 30, 17, 17, 30), // B
      intArrayOf(31, 16, 16, 30, 16, 16, 31), // E
      intArrayOf(17, 17, 17, 31, 17, 17, 17), // H
      intArrayOf(14, 17, 17, 17, 17, 17, 14), // O
      intArrayOf(30, 17, 17, 30, 20, 18, 17)  // R
    )
    val random = Random(seed)
    val paper = IntArray(rows * columns) { 244 }
    for (line in 2..rows - 14 step 19) for (left in 2..columns - 5 step 6) {
      val glyph = letters.random(random)
      for (y in 0 until 14) for (x in 0 until 5) {
        if (glyph[y / 2] and (16 shr x) != 0) paper[(line + y) * columns + left + x] = 16
      }
    }
    return paper
  }

  private val original = text(41)

  // Provide known positions to isolate pixel selection from motion estimation.
  // A 3:1 box filter shifted one source row mixes 1/3 of an adjacent row.
  private fun views(fractional: Boolean, overlay: Boolean = false) = tops.mapIndexed { index, top ->
    val phase = if (fractional) intArrayOf(0, 1, -1)[index % 3] else 0
    val other = if (overlay) text(600 + index) else null
    val pixels = ByteArray(height * columns) { i ->
      val row = top + i / columns
      val address = top * columns + i
      val page = if (other != null && row in 700..779) other else original
      val neighbor = (row + phase).coerceIn(0, rows - 1) * columns + i % columns
      ((2 * page[address] + page[neighbor]) / 3).toByte()
    }
    RecordingView(RecordingSample(index * 33_333L, width, height, pixels), top, sourceIndex = index)
  }

  @Test fun fractionalRowResamplingKeepsEveryLetterAndGap() {
    val views = views(fractional = true)
    val mosaic = RecordingMosaic(views)
    assertEquals(rows, mosaic.height)
    val covered = BooleanArray(rows * columns)
    for ((time, patches) in mosaic.plan {}) {
      val source = views.single { it.sample.timeUs == time }
      for (patch in patches) for (row in patch.y until patch.y + patch.height) {
        val local = row - source.position
        assertTrue(local in 0 until height)
        for (x in 0 until columns) {
          val pixel = (2 * x + 1) * width / (2 * columns)
          if (pixel !in patch.x until patch.x + patch.width) continue
          val address = row * columns + x
          if (covered[address]) fail("duplicated pixel at ($pixel, $row)")
          covered[address] = true
          val ink = source.sample.value(local * columns + x) < 128
          if (ink != (original[address] < 128)) fail("altered letter at ($pixel, $row)")
        }
      }
    }
    assertTrue(covered.all { it }, "missing text or whitespace")
  }

  @Test fun unrelatedTextAcrossTheSameStripCannotBeExplainedByResampling() {
    // Surround the obstruction with exact matches so only the disputed
    // strip can trigger rejection. Every observation has different text.
    val clean = RecordingMosaic(views(fractional = false))
    assertTrue(clean.plan {}.isNotEmpty())
    val mosaic = RecordingMosaic(views(fractional = false, overlay = true))
    assertFailsWith<ImportFailure> { mosaic.plan {} }
  }
}
