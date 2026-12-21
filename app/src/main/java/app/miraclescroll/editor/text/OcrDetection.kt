package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** DB predicts shrunken text areas. For horizontal screenshot text we can
 * expand axis-aligned components, then find the ink at native resolution.
 * Consumes the score map in place.
 */
internal suspend fun detectOcrLines(
  bitmap: Bitmap, scores: FloatArray, width: Int, height: Int
): List<Rect> {
  check(scores.size == width * height)
  val context = currentCoroutineContext()
  val scaleX = bitmap.width.toFloat() / width
  val scaleY = bitmap.height.toFloat() / height
  val queue = IntArray(scores.size)
  val candidates = ArrayList<Rect>()
  for (start in scores.indices) {
    if (start % 16384 == 0) context.ensureActive()
    if (scores[start] <= 0.3f) continue
    var head = 0
    var tail = 0
    var sum = scores[start]
    scores[start] = 0f
    queue[tail++] = start
    var left = width
    var right = 0
    var top = height
    var bottom = 0
    while (head < tail) {
      if (head % 16384 == 0 && head != 0) context.ensureActive()
      val index = queue[head++]
      val x = index % width
      val y = index / width
      left = minOf(left, x)
      right = maxOf(right, x + 1)
      top = minOf(top, y)
      bottom = maxOf(bottom, y + 1)
      for (row in maxOf(0, y - 1)..minOf(height - 1, y + 1)) {
        for (col in maxOf(0, x - 1)..minOf(width - 1, x + 1)) {
          val next = row * width + col
          val value = scores[next]
          if (value > 0.3f) {
            scores[next] = 0f
            sum += value
            queue[tail++] = next
          }
        }
      }
    }
    val w = right - left
    val h = bottom - top
    if (minOf(w, h) < 3 || sum < w * h * 0.6f) continue
    context.ensureActive()
    val pad = 1.5f * w * h / (2 * (w + h))
    val box = Rect(
      maxOf(0, floor((left - pad) * scaleX).toInt()),
      maxOf(0, floor((top - pad) * scaleY).toInt()),
      minOf(bitmap.width, ceil((right + pad) * scaleX).toInt()),
      minOf(bitmap.height, ceil((bottom + pad) * scaleY).toInt())
    )
    val center = ((top + bottom) * 0.5f * scaleY).toInt() - box.top
    trimOcrInk(bitmap, box, center)?.let { candidates.add(it) }
    if (candidates.size == 1000) break
  }
  return joinOcrWords(candidates)
}

/** A nearby control can share a baseline. Join only word-sized gaps between
 * fragments of similar height, before recognizing the complete line.
 */
private fun joinOcrWords(candidates: List<Rect>): List<Rect> {
  val lines = ArrayList<Rect>()
  for (word in candidates.sortedBy { it.left }) {
    val previous = lines.lastOrNull { line ->
      val height = maxOf(line.height(), word.height())
      val sharedBaseline = abs(line.bottom - word.bottom) <= height * .12f
      val gap = if (sharedBaseline && minOf(line.width(), word.width()) >= 2 * height) height.toFloat() else height * .65f
      word.left - line.right <= gap &&
        minOf(line.height(), word.height()) >= height * 0.6f &&
        abs(word.exactCenterY() - line.exactCenterY()) <= height * 0.25f
    }
    if (previous == null) lines.add(word) else previous.union(word)
  }
  return lines.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left })
}

private fun trimOcrInk(bitmap: Bitmap, box: Rect, center: Int): Rect? {
  val w = box.width()
  val h = box.height()
  val pixels = IntArray(w * h)
  bitmap.getPixels(pixels, 0, w, box.left, box.top, w, h)

  // Estimate the background from the most frequent color group. Unlike a corner
  // sample, this also works when a letter touches the edge of the crop.
  val histogram = IntArray(4096)
  var background = 0
  var peak = 0
  for (color in pixels) {
    val bin = ((color shr 12) and 0xf00) or ((color shr 8) and 0xf0) or ((color shr 4) and 15)
    if (++histogram[bin] > peak) {
      peak = histogram[bin]
      background = color
    }
  }
  // On a textured background the detector is more reliable than color trimming.
  if (peak * 3 < pixels.size) return box

  val rows = IntArray(h)
  val columns = IntArray(w)
  for (i in pixels.indices) {
    val color = pixels[i]
    val delta = maxOf(
      abs(Color.red(color) - Color.red(background)),
      abs(Color.green(color) - Color.green(background)),
      abs(Color.blue(color) - Color.blue(background))
    )
    if (delta >= 16) {
      rows[i / w]++
      columns[i % w]++
    } else {
      pixels[i] = background
    }
  }

  // Remove dividers from both projections. A vertical bar at the edge would
  // otherwise connect every row, including any neighboring line in the margin.
  if (w > 2 * h) {
    val edge = maxOf(1, h / 8)
    var bars = 0
    for (x in columns.indices) {
      if (columns[x] == h && (x < edge || x >= w - edge)) {
        columns[x] = 0
        bars++
      }
    }
    for (y in rows.indices) {
      rows[y] = if (rows[y] * 10 >= w * 9) 0 else rows[y] - bars
    }
  }
  // Keep detached accents with their base letters around the detector center.
  val anchor = rows.indices.filter { rows[it] > 0 }.minByOrNull { abs(it - center) } ?: return null
  val gap = maxOf(2, h / 10)
  var top = anchor
  var bottom = anchor
  for (y in anchor - 1 downTo 0) {
    if (y < top - gap - 1) break
    if (rows[y] > 0) top = y
  }
  for (y in anchor + 1 until h) {
    if (y > bottom + gap + 1) break
    if (rows[y] > 0) bottom = y
  }
  var left = w
  var right = 0
  for (y in top..bottom) {
    if (rows[y] == 0) continue
    for (x in 0 until w) {
      if (columns[x] == 0 || pixels[y * w + x] == background) continue
      left = minOf(left, x)
      right = maxOf(right, x + 1)
    }
  }
  if (right <= left) return null
  return Rect(box.left + left, box.top + top, box.left + right, box.top + bottom + 1)
}
