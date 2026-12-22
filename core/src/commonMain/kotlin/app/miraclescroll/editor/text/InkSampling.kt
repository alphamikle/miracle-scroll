package app.miraclescroll.editor.text

import kotlin.math.roundToInt

/** Native pixel bounds with exclusive right and bottom edges. */
data class InkRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  val width get() = right - left
  val height get() = bottom - top

  internal fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
  internal fun intersection(other: InkRect) = InkRect(maxOf(left, other.left), maxOf(top, other.top),
    minOf(right, other.right), minOf(bottom, other.bottom)).takeIf { it.left < it.right && it.top < it.bottom }
  internal fun union(other: InkRect) = InkRect(minOf(left, other.left), minOf(top, other.top),
    maxOf(right, other.right), maxOf(bottom, other.bottom))
  internal fun expanded(pad: Int) = InkRect(left - pad, top - pad, right + pad, bottom + pad)
  internal fun relativeTo(frame: InkRect) =
    InkRect(left - frame.left, top - frame.top, right - frame.left, bottom - frame.top)
}

/** Read just [frame] from the image. Legal bounds and measured lines are local to that frame. */
class InkSampling private constructor(
  val frame: InkRect, val legal: InkRect, private val guides: List<InkRect>,
  private val em: Int, private val knownLines: Boolean, private val tightOcr: Boolean
) {
  companion object {
    fun plan(
      area: InkRect, clip: InkRect, bounds: InkRect, lines: List<InkRect>,
      text: String, textSizePx: Float, captured: Boolean
    ): InkSampling? {
      if (text.isBlank() || bounds.intersection(area) != bounds || bounds.intersection(clip) != bounds) return null
      // Group character boxes by vertical overlap, keeping consecutive lines distinct.
      val guides = mutableListOf<InkRect>()
      for (original in lines.sortedBy { it.top }) {
        val box = original.intersection(area) ?: continue
        val prior = guides.lastOrNull()
        if (prior != null && (prior.bottom - box.top) * 2 >= minOf(prior.height, box.height)) {
          guides[guides.lastIndex] = prior.union(box)
        } else guides.add(box)
      }
      val known = guides.isNotEmpty()
      if (!known) guides.add(bounds)
      val em = textSizePx.takeIf { it.isFinite() && it >= 3f }?.roundToInt()
        ?: (guides.map { it.height }.sorted()[guides.size / 2] /
          if (known) 1 else (1 + text.count { it == '\n' }))
      val frame = guides.fold(bounds, InkRect::union).expanded(em.coerceIn(16, 160))
        .intersection(area)?.intersection(clip) ?: return null
      val local = guides.mapNotNull { it.intersection(frame)?.relativeTo(frame) }
      return InkSampling(frame, bounds.relativeTo(frame), local, em.coerceIn(8, 192), known,
        known && !captured && textSizePx <= 0f)
    }
  }

  /** The measurement borrows the tightly packed, straight ARGB pixels. */
  fun measure(pixels: IntArray, colorHint: Int?): InkMeasurement? = measureChecked(pixels, colorHint) {}

  fun measureChecked(pixels: IntArray, colorHint: Int?, checkActive: () -> Unit): InkMeasurement? {
    require(frame.width.toLong() * frame.height == pixels.size.toLong())
    val scan = InkScan(pixels, frame.width, frame.height, em, checkActive)
    val fields = guides.map { scan.sample(it, knownLines, tightOcr) }
    val color = scan.foreground(colorHint) ?: return null
    val lines = fields.flatMap { scan.measure(it, color, knownLines) }
    if (lines.isEmpty()) return null
    return InkMeasurement(frame.width, frame.height, pixels, scan.alpha, lines, color, scan.contrast)
  }
}

class InkMeasurement internal constructor(
  val width: Int, val height: Int, val pixels: IntArray, val alpha: IntArray,
  val lines: List<InkRect>, val color: Int, val contrast: Int
)

private class InkScan(
  private val pixels: IntArray, private val width: Int, private val height: Int, private val em: Int,
  private val checkActive: () -> Unit
) {
  val alpha = IntArray(pixels.size)
  var contrast = 0
    private set
  class Field(val guide: InkRect, val box: InkRect, val step: Int) {
    val columns = (box.width + step - 1) / step
    val paper = IntArray(columns * ((box.height + step - 1) / step))
  }
  private val votes = LongArray(1 shl 15)
  private val colors = IntArray(votes.size)
  private val peaks = IntArray(votes.size)
  private val red = IntArray(81)
  private val green = IntArray(81)
  private val blue = IntArray(81)

  private fun bin(c: Int) = ((c shr 9) and 0x7c00) or ((c shr 6) and 0x3e0) or ((c shr 3) and 31)

  private fun median(x: Int, y: Int, field: InkRect): Int {
    var n = 0
    for (dy in -4..4) {
      val offset = (y + dy * em / 6).coerceIn(field.top, field.bottom - 1) * width
      for (dx in -4..4) {
        val pixel = pixels[offset + (x + dx * em / 6).coerceIn(field.left, field.right - 1)]
        red[n] = Argb.red(pixel)
        green[n] = Argb.green(pixel)
        blue[n++] = Argb.blue(pixel)
      }
    }
    red.sort()
    green.sort()
    blue.sort()
    return Argb.rgb(red[40], green[40], blue[40])
  }

  private fun search(guide: InkRect, known: Boolean): InkRect {
    // OCR can miss the tips of ascenders and descenders. A field without line
    // metadata, on the other hand, may have other controls just outside it.
    if (!known) return guide
    val pad = (em / 8).coerceIn(2, 8)
    return guide.expanded(pad).intersection(InkRect(0, 0, width, height)) ?: guide
  }

  fun sample(guide: InkRect, known: Boolean, tightOcr: Boolean): Field {
    val box = search(guide, known)
    val step = maxOf(4, em / 2)
    val field = Field(guide, box, step)
    // OCR crops end on the outermost strokes. Clamping the median to those
    // edges repeats the strokes of capitals and can hide entire glyphs.
    val surface = when {
      guide.width <= em * 2 || guide.height < em -> InkRect(0, 0, width, height)
      tightOcr -> box
      else -> guide
    }
    var tile = 0
    for (y in box.top until box.bottom step step) {
      checkActive()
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
    if (hint != null && Argb.alpha(hint) == 255 &&
      (inkDistance(hint, colors[key]) < 12 || votes[bin(hint)] > votes[key] / 4)) return hint
    return colors[key] or 0xff000000.toInt()
  }

  fun measure(field: Field, color: Int, known: Boolean): List<InkRect> {
    val guide = field.guide
    val box = field.box
    val rows = IntArray(box.height)
    val columns = IntArray(box.width)
    for (y in box.top until box.bottom) {
      val start = y * width + box.left
      val tile = (y - box.top) / field.step * field.columns
      var count = 0
      for (i in start until start + box.width) {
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
      if (box.width > em * 3 && count * 10 >= box.width * 9) {
        alpha.fill(0, start, start + box.width)
      } else rows[y - box.top] = count
    }

    // Allow a glyph to extend through a guide edge, but don't let a separate
    // control across an empty column enlarge the measured text.
    var left = guide.left
    var right = guide.right
    while (left > box.left && columns[left - 1 - box.left] != 0) left--
    while (right < box.right && columns[right - box.left] != 0) right++

    val lines = mutableListOf<InkRect>()
    var last = -1
    var top = -1
    for (row in 0..rows.size) {
      if (row < rows.size && rows[row] > 0) {
        if (top == -1) top = row
        last = row
      } else if (top >= 0 && (row == rows.size || row - last > maxOf(2, em / 5))) {
        var x0 = right
        var x1 = left
        var y0 = box.bottom
        var y1 = box.top
        for (y in top..last) {
          val offset = (y + box.top) * width
          for (x in left until right) {
            if (alpha[offset + x] < 32) continue
            x0 = minOf(x0, x)
            x1 = maxOf(x1, x + 1)
            y0 = minOf(y0, y + box.top)
            y1 = maxOf(y1, y + box.top + 1)
          }
        }
        val rect = InkRect(x0, y0, x1, y1)
        if (rect.intersection(guide) != null) {
          if (known && lines.isNotEmpty()) lines[lines.lastIndex] = lines.last().union(rect)
          else lines.add(rect)
        }
        top = -1
      }
    }
    return lines
  }
}
