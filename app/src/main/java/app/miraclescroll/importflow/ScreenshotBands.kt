package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.ColorUtils
import app.miraclescroll.util.StitchRows
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

/** A boundary is expressed in local rows of the two source images. */
internal data class ScreenshotCut(val before: Int, val after: Int, val fade: Int)

internal class ScreenshotBands(
  private val width: Int,
  private val rows: List<LongArray>,
  private val cuts: List<ScreenshotCut>,
  private val track: ScreenshotTrack?
) {
  private val height = rows.first().size

  suspend fun render(context: Context, order: ScreenshotOrder, progress: (Float) -> Unit): Bitmap {
    val job = currentCoroutineContext()
    val check = { job.ensureActive() }
    val total = height + cuts.sumOf { it.before.toLong() - it.after }
    if (total !in 1..minOf(192L shl 20, Runtime.getRuntime().maxMemory() / 2) / (width * 4L))
      throw ImportFailure()
    val output = Bitmap.createBitmap(width, total.toInt(), Bitmap.Config.ARGB_8888)
    try {
      val pixels = IntArray(width * 16)
      val previous = IntArray(width)
      val margin = track?.let { Margin(it, width, height) }
      var dest = 0
      for ((index, uri) in order.pages.withIndex()) {
        check()
        val bitmap = ImportEngine.decode(context, uri)
        try {
          if (bitmap.width != width || bitmap.height != height ||
            !StitchRows.read(bitmap, 0, width, 1, check).whole.contentEquals(rows[index])) throw ImportFailure(index)
          margin?.collect(index, bitmap)
          val cut = cuts.getOrNull(index - 1)
          val start = cut?.after ?: 0
          val fade = cut?.fade ?: 0
          val end = cuts.getOrNull(index)?.let { it.before + it.fade } ?: height
          dest -= fade
          if (start + fade >= end || dest < 0) throw ImportFailure(index)
          for (y in start until end step 16) {
            check()
            val count = minOf(16, end - y)
            bitmap.getPixels(pixels, 0, width, 0, y, width, count)
            for (k in 0 until minOf(count, start + fade - y)) {
              output.getPixels(previous, 0, width, 0, dest + k, width, 1)
              val t = (y + k - start + 1f) / (fade + 1)
              val weight = t * t * (3 - 2 * t)
              for (x in previous.indices) {
                val i = k * width + x
                // Preserve thin strokes between sampled columns.
                val r = minOf(width - 1, x + 2)
                if (close(previous[x], previous[r], 18) && close(pixels[i], pixels[k * width + r], 18)) {
                  pixels[i] = ColorUtils.blendARGB(previous[x], pixels[i], weight)
                } else if (weight < .5f) pixels[i] = previous[x]
              }
            }
            output.setPixels(pixels, 0, width, 0, dest, width, count)
            dest += count
          }
        } finally { bitmap.recycle() }
        progress((index + 1f) / order.pages.size)
      }
      if (dest != output.height) throw ImportFailure()
      margin?.clean(output, order.positions, cuts, check)
      if (order.gap != null) {
        val at = order.gap
        val y = order.positions[at] + cuts[at - 1].after
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val canvas = android.graphics.Canvas(output)
        val radius = maxOf(1f, width / 180f)
        paint.color = 0xFF30343C.toInt()
        canvas.drawRect(0f, y - 3 * radius, width.toFloat(), y + 3 * radius, paint)
        paint.color = android.graphics.Color.WHITE
        for (x in -1..1) canvas.drawCircle(width / 2f + x * 4 * radius, y.toFloat(), radius, paint)
      }
      return output
    } catch (error: Throwable) {
      output.recycle()
      throw error
    }
  }

  // Use only pixels observed at the same screen coordinate in other
  // frames. A narrow strip with no stable background is left unchanged.
  private class Margin(val track: ScreenshotTrack, width: Int, height: Int) {
    val size = maxOf(1, width / 40)
    val x = if (track.right) width - size else 0
    val samples = List(5) { it * track.thumbs.lastIndex / 4 }.associateWith { IntArray(size * height) }
    fun collect(index: Int, bitmap: Bitmap) {
      val buffer = samples[index] ?: return
      bitmap.getPixels(buffer, 0, size, x, 0, size, bitmap.height)
    }

    fun clean(output: Bitmap, positions: List<Int>, cuts: List<ScreenshotCut>, check: () -> Unit) {
      val row = IntArray(size)
      val arrays = samples.values.toList()
      val inside = if (track.right) 0 else size - 1
      for ((index, thumb) in track.thumbs.withIndex()) {
        val top = cuts.getOrNull(index - 1)?.let { it.after + it.fade } ?: 0
        val end = cuts.getOrNull(index)?.before ?: output.height - positions[index]
        val visible = maxOf(top, thumb.first - 2)..minOf(end - 1, thumb.last + 2)
        val length = visible.count()
        if (length < thumb.count() / 2) continue
        // Only replace columns that differ from a consensus reference
        // through most of the thumb, starting at the outermost edge.
        val support = IntArray(size)
        for (y in visible) {
          check()
          output.getPixels(row, 0, size, x, positions[index] + y, size, 1)
          for (k in row.indices) {
            if (arrays.count { !close(row[k], it[y * size + k], 14) } >= 3) support[k]++
          }
        }
        val columns = (if (track.right) row.indices.reversed() else row.indices)
          .takeWhile { support[it] * 4 >= length * 3 }
        if (columns.isEmpty() || columns.size == size) continue
        for (y in visible) {
          check()
          val target = positions[index] + y
          output.getPixels(row, 0, size, x, target, size, 1)
          val start = y * size
          if (arrays.count { close(row[inside], it[start + inside], 12) } < 3) continue
          for (k in columns) {
            val i = start + k
            for (frame in arrays) {
              if (arrays.count { close(frame[i], it[i], 9) } < 3) continue
              if (!close(row[k], frame[i], 8)) row[k] = frame[i]
              break
            }
          }
          output.setPixels(row, 0, size, x, target, size, 1)
        }
      }
    }
  }

  companion object {
    private fun close(a: Int, b: Int, tolerance: Int) =
      abs((a shr 16 and 255) - (b shr 16 and 255)) <= tolerance &&
      abs((a shr 8 and 255) - (b shr 8 and 255)) <= tolerance &&
      abs((a and 255) - (b and 255)) <= tolerance

    // Change sources only inside shared whitespace. Keep all foreground
    // pixels at their original resolution, including compressed text.
    fun quiet(a: RecordingSample, y: Int): Boolean {
      val stride = RECORDING_COLUMNS
      for (x in 2 until stride - 2) {
        val i = y * stride + x
        if (abs(a.value(i) - a.value(i + 2 * stride)) > 14 ||
            abs(a.value(i) - a.value(i - 2 * stride)) > 14 ||
            abs(a.value(i) - a.value(i - 1)) > 28) return false
      }
      return true
    }

    // A marked break is only available by explicit request. The clean
    // margins remove partial rows behind the fixed header and footer.
    fun breakBetween(a: RecordingSample, b: RecordingSample): ScreenshotCut? {
      val h = a.height
      fun space(frame: RecordingSample, range: IntRange, last: Boolean): Int? {
        var start = range.first
        var best: Int? = null
        for (y in range) {
          if (y != range.last && quiet(frame, y)) continue
          if (y - start >= maxOf(6, h / 100)) {
            best = (start + y) / 2
            if (!last) break
          }
          start = y + 1
        }
        return best
      }
      return ScreenshotCut(space(a, h * 4 / 5..h * 91 / 100, true) ?: return null,
        space(b, h * 4 / 25..h / 4, false) ?: return null, 0)
    }

    fun cut(a: RecordingSample, b: RecordingSample, shift: Int): ScreenshotCut? {
      val h = a.height
      val first = h * 4 / 25
      val end = h - h / 10 - shift
      var start = first
      var best: ScreenshotCut? = null
      for (y in first..end) {
        if (y < end && quiet(a, y + shift) && quiet(b, y)) continue
        val pad = maxOf(1, h / 600)
        val length = y - start - 2 * pad
        if (length >= maxOf(4, h / 240) && length > (best?.fade ?: 0)) {
          best = ScreenshotCut(start + shift + pad, start + pad, length)
        }
        start = y + 1
      }
      return best
    }
  }
}
