package app.miraclescroll.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import java.io.Closeable
import kotlin.math.ceil
import kotlin.math.floor

/** Feed software encoders directly. Their Surface conversion can corrupt valid EGL frames. */
internal class SoftwareVideoRenderer(private val plan: ScrollPlan) : Closeable {
  private val width = plan.frame.width
  private val height = plan.frame.height
  private val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
  private val canvas = Canvas(frame)
  private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val target = RectF()
  private val scale = width.toDouble() / plan.image.width
  private val options = BitmapFactory.Options().apply {
    inPreferredConfig = Bitmap.Config.ARGB_8888
    inSampleSize = 1
    while (plan.image.width / inSampleSize >= width * 2) inSampleSize *= 2
  }
  private var tile: Bitmap? = null
  private var origin = 0
  private var end = 0
  private val pixels = IntArray(width * 2)
  private val luma = ByteArray(width * 2)
  private val blue = ByteArray(width / 2)
  private val red = ByteArray(width / 2)

  fun draw(decoder: BitmapRegionDecoder, index: Int, image: Image, checkActive: () -> Unit) {
    val offset = plan.offset(index)
    val top = offset / scale
    val sample = options.inSampleSize
    val bottom = top + height / scale
    if (end < plan.image.height && bottom + sample > end) {
      // Keep a filtering margin on both sides and reuse the strip across successive frames.
      origin = (floor(top / sample).toInt() - 1).coerceAtLeast(0) * sample
      end = minOf(plan.image.height, (ceil(bottom / sample).toInt() + 512) * sample)
      tile?.recycle()
      tile = checkNotNull(decoder.decodeRegion(Rect(0, origin, plan.image.width, end), options))
    }
    val y = (height - plan.scaledHeight).coerceAtLeast(0.0) / 2 - offset
    target.set(0f, (origin * scale + y).toFloat(), width.toFloat(), (end * scale + y).toFloat())
    canvas.drawColor(Color.BLACK)
    canvas.drawBitmap(checkNotNull(tile), null, target, paint)
    writeYuv(image, checkActive)
  }

  // ITU-R BT.601 limited range. Average each 2x2 block before chroma subsampling.
  private fun writeYuv(image: Image, checkActive: () -> Unit) {
    val planes = image.planes
    val yPlane = RowWriter(planes[0])
    val uPlane = RowWriter(planes[1])
    val vPlane = RowWriter(planes[2])
    for (y in 0 until height step 2) {
      if (y % 64 == 0) checkActive()
      frame.getPixels(pixels, 0, width, 0, y, width, 2)
      for (i in pixels.indices) {
        val rgb = pixels[i]
        val r = (rgb shr 16) and 255
        val g = (rgb shr 8) and 255
        val b = rgb and 255
        luma[i] = (16 + ((66 * r + 129 * g + 25 * b + 128) shr 8)).toByte()
      }
      for (x in 0 until width step 2) {
        val a = pixels[x]
        val b = pixels[x + 1]
        val c = pixels[x + width]
        val d = pixels[x + width + 1]
        val rs = channelSum(a, b, c, d, 16)
        val gs = channelSum(a, b, c, d, 8)
        val bs = channelSum(a, b, c, d, 0)
        blue[x / 2] = (128 + ((-38 * rs - 74 * gs + 112 * bs + 512) shr 10)).toByte()
        red[x / 2] = (128 + ((112 * rs - 94 * gs - 18 * bs + 512) shr 10)).toByte()
      }
      yPlane.write(y, luma, 0, width)
      yPlane.write(y + 1, luma, width, width)
      uPlane.write(y / 2, blue)
      vPlane.write(y / 2, red)
    }
  }

  private fun channelSum(a: Int, b: Int, c: Int, d: Int, shift: Int): Int =
    ((a shr shift) and 255) + ((b shr shift) and 255) +
      ((c shr shift) and 255) + ((d shr shift) and 255)

  // Flexible YUV may use padded planar rows or two interleaved chroma views.
  private class RowWriter(plane: Image.Plane) {
    private val buffer = plane.buffer.duplicate()
    private val base = buffer.position()
    private val rowStride = plane.rowStride
    private val stride = plane.pixelStride

    fun write(row: Int, data: ByteArray, offset: Int = 0, count: Int = data.size) {
      val start = base + row * rowStride
      if (stride == 1) {
        buffer.position(start)
        buffer.put(data, offset, count)
      } else {
        for (x in 0 until count) buffer.put(start + x * stride, data[offset + x])
      }
    }
  }

  override fun close() {
    tile?.recycle()
    frame.recycle()
  }
}
