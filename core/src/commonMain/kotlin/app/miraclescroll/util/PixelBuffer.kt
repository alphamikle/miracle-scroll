package app.miraclescroll.util

/** Read-only image in straight-alpha 0xAARRGGBB format, with the origin at the top left. */
interface PixelBuffer {
  val width: Int
  val height: Int

  /** Copy a rectangle into [pixels]. Row i starts at offset + i * stride, measured in pixels. */
  fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int)

  fun getPixel(x: Int, y: Int): Int {
    val pixel = IntArray(1)
    getPixels(pixel, 0, 1, x, y, 1, 1)
    return pixel[0]
  }
}

/** Frame coordinates with exclusive right and bottom edges. */
data class StitchBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  val width: Int get() = right - left
  val height: Int get() = bottom - top

  fun intersect(other: StitchBounds): StitchBounds? = StitchBounds(
    maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom)
  ).takeIf { it.left < it.right && it.top < it.bottom }
}
