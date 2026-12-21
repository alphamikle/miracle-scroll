package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.min

/** Native row y denotes the boundary between source rows y-1 and y.
 * Only distinct transitions with a quiet side make useful drag targets. */
internal class CropSnapIndex private constructor(private val rows: IntArray) {
  fun nearest(row: Int, radius: Double, first: Int, last: Int): Int? {
    val index = rows.binarySearch(row)
    if (index >= 0) return row
    val right = -index - 1
    val above = rows.getOrNull(right - 1)?.takeIf { it >= first && row - it <= radius }
    val below = rows.getOrNull(right)?.takeIf { it <= last && it - row <= radius }
    return when {
      above == null -> below
      below == null -> above
      row - above <= below - row -> above
      else -> below
    }
  }

  companion object {
    private const val STRIP_PIXELS = 3 * 1024 * 1024
    private val empty = CropSnapIndex(IntArray(0))

    fun build(image: LongScreenshotCropView.Image, check: () -> Unit): CropSnapIndex {
      // Snapping is optional. A missing source or a decoder allocation
      // failure should not disable the existing preview and trim controls.
      if (image.width > STRIP_PIXELS || image.height > 1_000_000) return empty
      return try {
        val scan = Scan(image.width, image.height)
        if (image.previewSample == 1) {
          scan.consume(image.preview, check)
        } else {
          withRegionDecoder(image) { decoder ->
            val count = STRIP_PIXELS / image.width
            for (top in 0 until image.height step count) {
              check()
              val region = Rect(0, top, image.width, min(image.height, top + count))
              val strip = decoder.decodeRegion(region, null) ?: return@withRegionDecoder null
              try {
                scan.consume(strip, check)
              } finally {
                strip.recycle()
              }
            }
            true
          } ?: return empty
        }
        scan.finish()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        empty
      } catch (_: OutOfMemoryError) {
        empty
      }
    }
  }

  private class Scan(width: Int, private val height: Int) {
    private val columns = min(width, 128)
    private val xs = IntArray(columns) { (it * 2 + 1) * width / (columns * 2) }
    private val previous = IntArray(columns)
    private val pixels = IntArray(width * min(32, STRIP_PIXELS / width))
    private val support = IntArray(height)
    private var y = 0

    fun consume(bitmap: Bitmap, check: () -> Unit) {
      val width = bitmap.width
      val batch = pixels.size / width
      for (start in 0 until bitmap.height step batch) {
        check()
        val count = min(batch, bitmap.height - start)
        bitmap.getPixels(pixels, 0, width, 0, start, width, count)
        for (line in 0 until count) {
          var changed = 0
          for (i in xs.indices) {
            val c = pixels[line * width + xs[i]]
            val old = previous[i]
            previous[i] = c
            // RGB contrast also catches boundaries between equally bright colors.
            val delta = maxOf(abs((c shr 16 and 255) - (old shr 16 and 255)),
              abs((c shr 8 and 255) - (old shr 8 and 255)), abs((c and 255) - (old and 255)))
            if (delta >= 40) changed++
          }
          if (y > 0) support[y] = changed
          y++
        }
      }
    }

    fun finish(): CropSnapIndex {
      val candidates = ArrayList<Int>()
      val quiet = columns / 16
      for (i in 1 until height) {
        val strength = support[i]
        if (strength * 5 < columns) continue
        // Reject busy textures and the interiors of glyphs. Permit thin
        // separators and the first/last row of a card or block of text.
        val before = i >= 4 && (i - 3 until i).all { support[it] <= quiet }
        val after = i + 3 < height && (i + 1..i + 3).all { support[it] <= quiet }
        if (before || after) candidates.add(i)
      }
      return CropSnapIndex(candidates.toIntArray())
    }
  }
}
