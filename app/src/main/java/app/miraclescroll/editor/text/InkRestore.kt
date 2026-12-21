package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal class InkRestore(private val sample: InkSample, private val plan: FontLayout) {
  private val rect = plan.rect
  private val width = rect.width()
  private val height = rect.height()
  private val em = plan.layout.paint.textSize.roundToInt()
  private val erased = BooleanArray(sample.pixels.size)
  private val radius = (em + 4).coerceIn(8, 96)
  private val dx = intArrayOf(1, 0, 1, 1)
  private val dy = intArrayOf(0, 1, 1, -1)
  private var ambiguous = 0
  private var filled = 0
  val textured get() = ambiguous * 8 > filled
  val pixels = IntArray(width * height)

  fun restore(context: CoroutineContext): Bitmap {
    val patch = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(patch)
    canvas.translate(plan.x.toFloat(), plan.y.toFloat())
    plan.layout.draw(canvas)
    patch.getPixels(pixels, 0, width, 0, 0, width, height)
    markStrokes()
    for (y in 0 until height) {
      if (y % 16 == 0) context.ensureActive()
      val row = (rect.top + y) * sample.width + rect.left
      for (x in 0 until width) {
        val i = row + x
        pixels[y * width + x] = if (erased[i]) fill(i, rect.left + x, rect.top + y)
          else sample.pixels[i]
      }
    }
    patch.setPixels(pixels, 0, width, 0, 0, width, height)
    return patch
  }

  /** Intersect the measured ink with a neighborhood of the reconstructed strokes.
   * Empty parts of the field can contain another label, a caret or a border. */
  private fun markStrokes() {
    val stride = width + 1
    val sum = IntArray(stride * (height + 1))
    for (y in 0 until height) {
      var count = 0
      for (x in 0 until width) {
        if (pixels[y * width + x] ushr 24 > 0) count++
        sum[(y + 1) * stride + x + 1] = sum[y * stride + x + 1] + count
      }
    }
    val reach = when {
      plan.score >= .98f -> 1
      plan.score >= .88f -> maxOf(2, em / 12)
      plan.score >= .7f -> maxOf(3, em / 5)
      else -> maxOf(5, em / 2)
    }
    for (y in 0 until height) {
      val top = maxOf(0, y - reach) * stride
      val bottom = minOf(height, y + reach + 1) * stride
      val row = (rect.top + y) * sample.width + rect.left
      for (x in 0 until width) {
        val i = row + x
        val raster = pixels[y * width + x] ushr 24
        if (sample.alpha[i] == 0 && (raster == 0 || plan.score < .9f)) continue
        val start = maxOf(0, x - reach)
        val end = minOf(width, x + reach + 1)
        erased[i] = sum[bottom + end] - sum[bottom + start] > sum[top + end] - sum[top + start]
      }
    }
  }

  private fun neighbor(i: Int, x: Int, y: Int, sx: Int, sy: Int): Int {
    val step = sx + sy * sample.width
    for (k in 1..radius) {
      if (x + k * sx !in 0 until sample.width || y + k * sy !in 0 until sample.height) break
      if (!erased[i + step * k]) return k
    }
    return 0
  }

  /** Continue local edges through a stroke. Favor short spans with consistent
   * colors on both sides, interpolating the endpoints for smooth gradients. */
  private fun fill(i: Int, x: Int, y: Int): Int {
    val pixels = sample.pixels
    var best = Int.MAX_VALUE
    var result = pixels[i]
    var uncertainty = 765
    for (axis in dx.indices) {
      val sx = dx[axis]
      val sy = dy[axis]
      val step = sx + sy * sample.width
      val before = neighbor(i, x, y, -sx, -sy)
      val after = neighbor(i, x, y, sx, sy)
      if (before == 0 || after == 0) {
        if (before + after > 0 && best == Int.MAX_VALUE) result = pixels[i + (after - before) * step]
        continue
      }
      val a = pixels[i - before * step]
      val b = pixels[i + after * step]
      val difference = inkDistance(a, b)
      val length = before + after
      val cost = difference * 2 + length * (if (axis < 2) 3 else 4)
      if (cost < best) {
        best = cost
        uncertainty = difference
        // Avoid introducing a broad blended stripe across a hard image edge.
        result = if (difference > 100) {
          if (before <= after) a else b
        } else mixInk(a, b, before, length)
        if (cost == 6) break
      }
    }
    if (uncertainty > 18) ambiguous++
    filled++
    return result
  }
}
