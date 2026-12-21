package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable

/**
 * For a rectangular panel, interpolating from nearby 8-bit samples can introduce
 * a one-level error. Reconstruct the continuous ramp and let Android quantize it.
 * Only refine erased pixels when the exposed background verifies the hypothesis.
 */
internal fun gradientPaper(template: TextTemplate, source: Bitmap, area: Rect): Bitmap? {
  val patch = Rect(template.bounds).apply { offset(-area.left, -area.top) }
  val w = source.width
  if (w < 24 || patch.height() < 3 || patch.width() < 12 || template.fidelity < .8f) return null
  val paper = template.background
  val first = paper.getPixel(0, 0)
  if (inkDistance(first, paper.getPixel(paper.width - 1, 0)) < 4 &&
      inkDistance(first, paper.getPixel(0, paper.height - 1)) < 4) return null

  // A horizontal panel boundary changes a majority of columns together. Icons,
  // short strokes and antialiasing are not sufficient evidence for an edge.
  fun boundary(y: Int): Boolean {
    var changed = 0
    for (i in 1..23) {
      val x = i * w / 24
      if (inkDistance(source.getPixel(x, y - 1), source.getPixel(x, y)) > 2) changed++
    }
    return changed >= 16
  }
  var top = patch.top
  var bottom = patch.bottom
  while (top > 0 && !boundary(top)) top--
  while (bottom < source.height && !boundary(bottom)) bottom++
  if (w.toLong() * (bottom - top) > 1_500_000) return null
  val tl = source.getPixel(0, top)
  val tr = source.getPixel(w - 1, top)
  val bl = source.getPixel(0, bottom - 1)
  val br = source.getPixel(w - 1, bottom - 1)
  if (minOf(Color.alpha(tl), Color.alpha(tr), Color.alpha(bl), Color.alpha(br)) < 255) return null
  if (maxOf(inkDistance(tl, br), inkDistance(tr, bl)) < 4) return null
  val direction = when {
    tl == tr && bl == br -> GradientDrawable.Orientation.TOP_BOTTOM
    tl == bl && tr == br -> GradientDrawable.Orientation.LEFT_RIGHT
    inkDistance(tl, br) >= inkDistance(tr, bl) -> GradientDrawable.Orientation.TL_BR
    else -> GradientDrawable.Orientation.TR_BL
  }
  val colors = if (direction == GradientDrawable.Orientation.TR_BL) intArrayOf(tr, bl) else intArrayOf(tl, br)
  val band = deviceBitmap(w, bottom - top) { canvas ->
    GradientDrawable(direction, colors).apply {
      setBounds(0, 0, w, bottom - top)
      draw(canvas)
    }
  } ?: return null
  return try {
    val width = patch.width()
    val height = patch.height()
    val restored = IntArray(width * height)
    paper.getPixels(restored, 0, width, 0, 0, width, height)
    val old = IntArray(width)
    val guess = IntArray(width)
    var matches = 0
    var changed = 0
    for (y in 0 until height) {
      source.getPixels(old, 0, width, patch.left, patch.top + y, width, 1)
      band.getPixels(guess, 0, width, patch.left, patch.top - top + y, width, 1)
      for (x in 0 until width) {
        val i = y * width + x
        if (restored[i] == guess[x]) {
          matches++
        } else if (old[x] != restored[i] && inkDistance(restored[i], guess[x]) <= 6) {
          restored[i] = guess[x]
          changed++
        }
      }
    }
    if (changed == 0 || matches < restored.size * .97f) null
    else Bitmap.createBitmap(restored, width, height, Bitmap.Config.ARGB_8888)
  } finally {
    band.recycle()
  }
}
