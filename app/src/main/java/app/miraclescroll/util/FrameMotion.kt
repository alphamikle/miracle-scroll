package app.miraclescroll.util

import android.graphics.Bitmap
import android.graphics.Rect

/** Borrows the bitmap without copying its pixels or changing its lifetime. */
class BitmapPixelBuffer(val bitmap: Bitmap) : PixelBuffer {
  override val width: Int get() = bitmap.width
  override val height: Int get() = bitmap.height

  override fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
    bitmap.getPixels(pixels, offset, stride, x, y, width, height)
  }

  override fun getPixel(x: Int, y: Int): Int = bitmap.getPixel(x, y)
}

fun Bitmap.asPixelBuffer() = BitmapPixelBuffer(this)

fun Rect.toStitchBounds() = StitchBounds(left, top, right, bottom)
