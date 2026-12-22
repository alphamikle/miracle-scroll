package app.miraclescroll.editor.text

import kotlin.math.abs

/** Non-premultiplied 8-bit ARGB, packed as 0xAARRGGBB. */
internal object Argb {
  fun alpha(pixel: Int) = pixel ushr 24
  fun red(pixel: Int) = pixel ushr 16 and 255
  fun green(pixel: Int) = pixel ushr 8 and 255
  fun blue(pixel: Int) = pixel and 255
  fun rgb(r: Int, g: Int, b: Int) = argb(255, r, g, b)
  fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
}

fun inkDistance(a: Int, b: Int): Int =
  abs(Argb.red(a) - Argb.red(b)) + abs(Argb.green(a) - Argb.green(b)) +
    abs(Argb.blue(a) - Argb.blue(b))

/** Project a sample onto the local background-to-foreground color segment. */
fun coverage(pixel: Int, paper: Int, color: Int): Int {
  val r = Argb.red(color) - Argb.red(paper)
  val g = Argb.green(color) - Argb.green(paper)
  val b = Argb.blue(color) - Argb.blue(paper)
  val norm = r * r + g * g + b * b
  if (norm < 36) return 0
  val dot = (Argb.red(pixel) - Argb.red(paper)) * r +
    (Argb.green(pixel) - Argb.green(paper)) * g + (Argb.blue(pixel) - Argb.blue(paper)) * b
  return ((dot * 255 + norm / 2) / norm).coerceIn(0, 255)
}

fun mixInk(a: Int, b: Int, weight: Int, total: Int): Int {
  fun channel(x: Int, y: Int) = (x * (total - weight) + y * weight + total / 2) / total
  return Argb.argb(channel(Argb.alpha(a), Argb.alpha(b)), channel(Argb.red(a), Argb.red(b)),
    channel(Argb.green(a), Argb.green(b)), channel(Argb.blue(a), Argb.blue(b)))
}
