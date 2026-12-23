package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.ColorUtils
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

  suspend fun render(context: Context, order: ScreenshotOrder, access: ImportAccess, progress: (Float) -> Unit): Bitmap =
    renderPages(context, order, access, null, progress)

  suspend fun renderPages(
    context: Context, order: ScreenshotOrder, access: ImportAccess, cache: ScreenshotCache?, progress: (Float) -> Unit
  ): Bitmap {
    val job = currentCoroutineContext()
    val check = { job.ensureActive() }
    check()
    val total = height + cuts.sumOf { it.before.toLong() - it.after }
    if (total !in 1..minOf(192L shl 20, Runtime.getRuntime().maxMemory() / 2) / (width * 4L))
      throw ImportFailure()
    val output = Bitmap.createBitmap(width, total.toInt(), Bitmap.Config.ARGB_8888)
    try {
      val reader = ScreenshotRows(width, height)
      val previous = IntArray(width)
      val margin = track?.let { Margin(it, width, height) }
      var dest = 0
      for ((index, uri) in order.pages.withIndex()) {
        check()
        val bitmap = cache?.read(context, uri, access, check) ?: ImportEngine.decode(context, uri, access)
        try {
          val cut = cuts.getOrNull(index - 1)
          val start = cut?.after ?: 0
          val fade = cut?.fade ?: 0
          val end = cuts.getOrNull(index)?.let { it.before + it.fade } ?: height
          dest -= fade
          if (start + fade >= end || dest < 0) throw ImportFailure(index)
          // Validate even discarded rows. Only this private output can see a
          // partially checked page, and it is recycled on any later mismatch.
          reader.verify(bitmap, rows[index], index, check) { pixels, top, length ->
            val y = maxOf(start, top)
            val count = minOf(end, top + length) - y
            if (count <= 0) return@verify
            val offset = (y - top) * width
            for (k in 0 until minOf(count, start + fade - y)) {
              output.getPixels(previous, 0, width, 0, dest + k, width, 1)
              val t = (y + k - start + 1f) / (fade + 1)
              val weight = t * t * (3 - 2 * t)
              for (x in previous.indices) {
                val i = offset + k * width + x
                // Preserve thin strokes between sampled columns.
                val r = minOf(width - 1, x + 2)
                if (close(previous[x], previous[r], 18) && close(pixels[i], pixels[offset + k * width + r], 18)) {
                  pixels[i] = ColorUtils.blendARGB(previous[x], pixels[i], weight)
                } else if (weight < .5f) pixels[i] = previous[x]
              }
            }
            output.setPixels(pixels, offset, width, 0, dest, width, count)
            dest += count
          }
          margin?.collect(index, bitmap)
        } finally { cache?.release(bitmap) ?: bitmap.recycle() }
        progress((index + 1f) / order.pages.size)
      }
      cache?.discardSpare()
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
      check()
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
  }
}
