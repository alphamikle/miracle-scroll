package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlin.math.min

internal class CropSnapIndex private constructor(private val rows: SnapRows?) {
  fun nearest(row: Int, radius: Double, first: Int, last: Int): Int? =
    rows?.nearest(row, radius, first, last)

  companion object {
    private const val STRIP_PIXELS = 3 * 1024 * 1024
    private val empty = CropSnapIndex(null)

    fun build(image: LongScreenshotCropView.Image, check: () -> Unit): CropSnapIndex {
      // Snapping is optional. A missing source or a decoder allocation
      // failure should not disable the existing preview and trim controls.
      if (image.width > STRIP_PIXELS || image.height > 1_000_000) return empty
      return try {
        val scan = SnapRows.Scan(image.width, image.height)
        val pixels = IntArray(image.width * min(32, STRIP_PIXELS / image.width))
        if (image.previewSample == 1) {
          scan.consume(image.preview, pixels, check)
        } else if (image.streamed) {
          image.withRows { source, _ ->
            val row = IntArray(image.width)
            for (y in 0 until image.height) {
              check()
              source.read(y, 0, 1, row, check)
              scan.consume(row, 1)
            }
          }
        } else {
          withRegionDecoder(image) { decoder ->
            val count = STRIP_PIXELS / image.width
            for (top in 0 until image.height step count) {
              check()
              val region = Rect(0, top, image.width, min(image.height, top + count))
              val strip = decoder.decodeRegion(region, null) ?: return@withRegionDecoder null
              try {
                scan.consume(strip, pixels, check)
              } finally {
                strip.recycle()
              }
            }
            true
          } ?: return empty
        }
        CropSnapIndex(scan.finish())
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        empty
      } catch (_: OutOfMemoryError) {
        empty
      }
    }

    private fun SnapRows.Scan.consume(bitmap: Bitmap, pixels: IntArray, check: () -> Unit) {
      val width = bitmap.width
      val batch = pixels.size / width
      for (start in 0 until bitmap.height step batch) {
        check()
        val count = min(batch, bitmap.height - start)
        bitmap.getPixels(pixels, 0, width, 0, start, width, count)
        consume(pixels, count)
      }
    }
  }
}
