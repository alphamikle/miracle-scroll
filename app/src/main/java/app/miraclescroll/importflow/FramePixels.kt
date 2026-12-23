package app.miraclescroll.importflow

import androidx.annotation.Keep
import java.nio.ByteBuffer

/** Borrow direct image plane slices only while the decoder owns the frame. */
@Keep
internal object FramePixels {
  init { System.loadLibrary("miracle_pixels") }

  external fun sample(y: ByteBuffer, row: Int, left: Int, top: Int, width: Int, height: Int, output: ByteArray): Boolean

  external fun convert(
    y: ByteBuffer, yRow: Int, u: ByteBuffer, uRow: Int, uStep: Int, v: ByteBuffer, vRow: Int, vStep: Int,
    x: Int, top: Int, width: Int, height: Int, full: Boolean, hd: Boolean, output: IntArray, offset: Int
  ): Boolean
}
