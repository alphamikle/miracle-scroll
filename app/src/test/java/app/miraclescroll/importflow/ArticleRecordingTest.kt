package app.miraclescroll.importflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.random.Random

class ArticleRecordingTest {
  // RecordingSample sees decoded luminance, including for differently colored ink.
  private fun luma(r: Int, g: Int, b: Int) = (299 * r + 587 * g + 114 * b) / 1000

  @Test fun whiteArticleWithColoredHeadingsAndLinksDoesNotSelectWallpaperRendering() {
    val height = 960
    val columns = RECORDING_COLUMNS
    val positions = listOf(0, 177, 376, 541, 736, 920, 1137, 1301)
    val body = IntArray((height + positions.last()) * columns) { -1 }
    val heading = luma(167, 44, 70)
    val link = luma(30, 108, 208)
    val text = luma(34, 40, 52)
    val random = Random(283)
    // Vary word lengths, ascenders and line endings across paragraphs.
    for (line in 0 until body.size / columns / 36) {
      if (line % 9 == 8) continue
      var x = 4
      val end = random.nextInt(columns / 2, columns - 3)
      while (x < end) {
        val color = when {
          line % 9 == 0 -> heading
          random.nextInt(4) == 0 -> link
          else -> text
        }
        val stop = minOf(end, x + random.nextInt(3, 10))
        for (col in x until stop) {
          val baseline = 28 + line * 36
          val size = if (color == heading) 21 else random.nextInt(10, 17)
          for (y in baseline - size until baseline) {
            if (y != baseline - 5 || col % 2 == 0) body[y * columns + col] = color
          }
        }
        x = stop + 2
      }
    }

    // Hold the controls, foreground, offsets and quantization noise constant.
    // Only the smooth screen-space background differs between the two runs.
    fun views(wallpaper: Boolean) = positions.mapIndexed { index, top ->
      val noise = Random(index)
      val pixels = ByteArray(height * columns) { i ->
        val x = i % columns
        val y = i / columns
        val ink = body[i + top * columns]
        val value = when {
          y < 72 -> if (x in 5..22 && y in 32..44) text else 225
          y >= height - 48 -> if (x in 23..40 && y in 936..940) text else 235
          ink >= 0 -> ink
          wallpaper -> (154 + 38 * sin(y * .014 + x * .18) + 27 * sin(y * .022 - x * .11)).toInt()
          else -> luma(255, 255, 255)
        }
        (value + noise.nextInt(-3, 4)).coerceIn(0, 255).toByte()
      }
      RecordingView(RecordingSample(index * 83_333L, 480, height, pixels), top)
    }

    val paper = views(false)
    assertFalse("flat paper is not textured wallpaper", RecordingBands.detect(paper))
    assertTrue("same colored ink over stationary texture", RecordingBands.detect(views(true)))
    val mosaic = RecordingMosaic(paper)
    assertEquals(height + positions.last(), mosaic.height)
    assertTrue(mosaic.plan {}.isNotEmpty())
    assertTrue("normal article must not blend background bands", mosaic.fades.isEmpty())
  }
}
