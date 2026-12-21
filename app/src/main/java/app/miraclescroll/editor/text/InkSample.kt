package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal fun inkDistance(a: Int, b: Int): Int =
  abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
    abs(Color.blue(a) - Color.blue(b))

/** Project a sample onto the local background-to-foreground color segment. */
internal fun coverage(pixel: Int, paper: Int, color: Int): Int {
  val r = Color.red(color) - Color.red(paper)
  val g = Color.green(color) - Color.green(paper)
  val b = Color.blue(color) - Color.blue(paper)
  val norm = r * r + g * g + b * b
  if (norm < 36) return 0
  val dot = (Color.red(pixel) - Color.red(paper)) * r +
    (Color.green(pixel) - Color.green(paper)) * g + (Color.blue(pixel) - Color.blue(paper)) * b
  return ((dot * 255 + norm / 2) / norm).coerceIn(0, 255)
}

internal fun mixInk(a: Int, b: Int, weight: Int, total: Int): Int {
  fun channel(x: Int, y: Int) = (x * (total - weight) + y * weight + total / 2) / total
  return Color.argb(channel(Color.alpha(a), Color.alpha(b)), channel(Color.red(a), Color.red(b)),
    channel(Color.green(a), Color.green(b)), channel(Color.blue(a), Color.blue(b)))
}

/** Coordinates here and in the type search are local to [frame]. Only [frame] is absolute. */
internal class InkSample private constructor(
  val frame: Rect,
  val legal: Rect,
  val pixels: IntArray,
  val alpha: IntArray,
  val lines: List<Rect>,
  val color: Int,
  val contrast: Int
) {
  val width = frame.width()
  val height = frame.height()

  companion object {
    fun read(
      bitmap: Bitmap, area: Rect, region: TextRegion, context: CoroutineContext, clip: Rect = area
    ): InkSample? {
      if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE ||
        bitmap.width != area.width() || bitmap.height != area.height() ||
        region.bounds.isEmpty || !area.contains(region.bounds) || region.text.isBlank()) return null

      val guides = groupLines(region.lines, area)
      val knownLines = guides.isNotEmpty()
      if (!knownLines) guides.add(Rect(region.bounds))
      val frame = Rect(region.bounds)
      for (rect in guides) frame.union(rect)
      val em = region.textSizePx.takeIf { it.isFinite() && it >= 3f }?.roundToInt()
        ?: (guides.map { it.height() }.sorted()[guides.size / 2] /
          if (knownLines) 1 else (1 + region.text.count { it == '\n' }))
      val margin = em.coerceIn(16, 160)
      frame.inset(-margin, -margin)
      if (!clip.contains(region.bounds) || !frame.intersect(area) || !frame.intersect(clip)) return null
      val w = frame.width()
      val h = frame.height()
      val pixels = IntArray(w * h)
      bitmap.getPixels(pixels, 0, w, frame.left - area.left, frame.top - area.top, w, h)
      val legal = Rect(region.bounds).apply { offset(-frame.left, -frame.top) }
      val scan = InkScan(pixels, w, h, em.coerceIn(8, 192), context)
      val tightOcr = knownLines && !region.captured && region.textSizePx <= 0f
      val fields = guides.map { guide ->
        guide.offset(-frame.left, -frame.top)
        scan.sample(guide, knownLines, tightOcr)
      }
      val color = scan.foreground(region.color) ?: return null
      val lines = mutableListOf<Rect>()
      for (field in fields) lines.addAll(scan.measure(field, color, knownLines))
      if (lines.isEmpty()) return null
      return InkSample(frame, legal, pixels, scan.alpha, lines, color, scan.contrast)
    }

    // Accessibility can supply many character boxes. Keep line guides separate even
    // when the horizontal ranges of consecutive lines happen to be identical.
    private fun groupLines(source: List<Rect>, area: Rect): MutableList<Rect> {
      val result = mutableListOf<Rect>()
      for (original in source.sortedBy { it.top }) {
        val box = Rect(original)
        if (box.isEmpty || !box.intersect(area)) continue
        val prior = result.lastOrNull()
        if (prior != null && (prior.bottom - box.top) * 2 >= minOf(prior.height(), box.height())) {
          prior.union(box)
        } else result.add(box)
      }
      return result
    }
  }
}

private class InkScan(
  private val pixels: IntArray, private val width: Int, private val height: Int, private val em: Int,
  private val context: CoroutineContext
) {
  val alpha = IntArray(pixels.size)
  var contrast = 0
    private set
  class Field(val guide: Rect, val box: Rect, val step: Int) {
    val columns = (box.width() + step - 1) / step
    val paper = IntArray(columns * ((box.height() + step - 1) / step))
  }
  private val votes = LongArray(1 shl 15)
  private val colors = IntArray(votes.size)
  private val peaks = IntArray(votes.size)
  private val red = IntArray(81)
  private val green = IntArray(81)
  private val blue = IntArray(81)

  private fun bin(c: Int) = ((c shr 9) and 0x7c00) or ((c shr 6) and 0x3e0) or ((c shr 3) and 31)

  private fun median(x: Int, y: Int, field: Rect): Int {
    var n = 0
    for (dy in -4..4) {
      val offset = (y + dy * em / 6).coerceIn(field.top, field.bottom - 1) * width
      for (dx in -4..4) {
        val pixel = pixels[offset + (x + dx * em / 6).coerceIn(field.left, field.right - 1)]
        red[n] = Color.red(pixel)
        green[n] = Color.green(pixel)
        blue[n++] = Color.blue(pixel)
      }
    }
    red.sort()
    green.sort()
    blue.sort()
    return Color.rgb(red[40], green[40], blue[40])
  }

  private fun search(guide: Rect, known: Boolean) = Rect(guide).apply {
    // OCR can miss the tips of ascenders and descenders. A field without line
    // metadata, on the other hand, may have other controls just outside it.
    if (known) {
      val pad = (em / 8).coerceIn(2, 8)
      inset(-pad, -pad)
      if (!intersect(0, 0, width, height)) set(guide)
    }
  }

  fun sample(guide: Rect, known: Boolean, tightOcr: Boolean): Field {
    val box = search(guide, known)
    val step = maxOf(4, em / 2)
    val field = Field(guide, box, step)
    // OCR crops end on the outermost strokes. Clamping the median to those
    // edges repeats the strokes of capitals and can hide entire glyphs.
    val surface = when {
      guide.width() <= em * 2 || guide.height() < em -> Rect(0, 0, width, height)
      tightOcr -> box
      else -> guide
    }
    var tile = 0
    for (y in box.top until box.bottom step step) {
      context.ensureActive()
      for (x in box.left until box.right step step) {
        val right = minOf(box.right, x + step)
        val bottom = minOf(box.bottom, y + step)
        val base = median((x + right) / 2, (y + bottom) / 2, surface)
        field.paper[tile++] = base
        for (row in y until bottom) {
          for (col in x until right) {
            val i = row * width + col
            if (!guide.contains(col, row)) continue
            val pixel = pixels[i]
            val distance = inkDistance(base, pixel)
            if (distance < 15) continue
            val key = bin(pixel)
            // Common, strongly contrasting endpoints beat the more numerous
            // partially covered pixels and the small variations in a gradient.
            votes[key] += distance.toLong() * distance
            if (distance > peaks[key]) {
              peaks[key] = distance
              colors[key] = pixel
            }
          }
        }
      }
    }
    return field
  }

  fun foreground(hint: Int?): Int? {
    val key = votes.indices.maxByOrNull { votes[it] } ?: return null
    if (votes[key] == 0L) return null
    contrast = peaks[key]
    if (hint != null && Color.alpha(hint) == 255 &&
      (inkDistance(hint, colors[key]) < 12 || votes[bin(hint)] > votes[key] / 4)) return hint
    return colors[key] or Color.BLACK
  }

  fun measure(field: Field, color: Int, known: Boolean): List<Rect> {
    val guide = field.guide
    val box = field.box
    val rows = IntArray(box.height())
    val columns = IntArray(box.width())
    for (y in box.top until box.bottom) {
      val start = y * width + box.left
      val tile = (y - box.top) / field.step * field.columns
      var count = 0
      for (i in start until start + box.width()) {
        val pixel = pixels[i]
        val base = field.paper[tile + (i - start) / field.step]
        if (base == pixel) continue
        val value = coverage(pixel, base, color)
        if (value == 0) continue
        val residual = inkDistance(pixel, mixInk(base, color, value, 255))
        if (residual > 18 + inkDistance(base, color) / 7) continue
        alpha[i] = value
        if (value >= 64) {
          count++
          columns[i - start]++
        }
      }
      // Exclude full-width dividers or field underlines.
      if (box.width() > em * 3 && count * 10 >= box.width() * 9) {
        alpha.fill(0, start, start + box.width())
      } else rows[y - box.top] = count
    }

    // Allow a glyph to extend through a guide edge, but don't let a separate
    // control across an empty column enlarge the measured text.
    var left = guide.left
    var right = guide.right
    while (left > box.left && columns[left - 1 - box.left] != 0) left--
    while (right < box.right && columns[right - box.left] != 0) right++

    val lines = mutableListOf<Rect>()
    var last = -1
    var top = -1
    for (row in 0..rows.size) {
      if (row < rows.size && rows[row] > 0) {
        if (top == -1) top = row
        last = row
      } else if (top >= 0 && (row == rows.size || row - last > maxOf(2, em / 5))) {
        val rect = Rect()
        for (y in top..last) {
          val offset = (y + box.top) * width
          for (x in left until right) {
            if (alpha[offset + x] >= 32) rect.union(x, y + box.top, x + 1, y + box.top + 1)
          }
        }
        if (Rect.intersects(rect, guide)) {
          if (known && lines.isNotEmpty()) lines.last().union(rect) else lines.add(rect)
        }
        top = -1
      }
    }
    return lines
  }
}
