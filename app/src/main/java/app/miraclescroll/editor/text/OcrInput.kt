package app.miraclescroll.editor.text

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val LINE_HEIGHT = 48
private const val MAX_LINE_WIDTH = 3200

private fun channel(mean: Float, std: Float) = FloatArray(256) { (it / 255f - mean) / std }

// The published transforms use BGR, including the order of the detector means.
private val detectorChannels = arrayOf(
  channel(0.485f, 0.229f), channel(0.456f, 0.224f), channel(0.406f, 0.225f)
)
private val lineChannels = Array(3) { channel(0.5f, 0.5f) }

/** Maps recognizer columns back to the crop that produced the line tensor. */
internal data class OcrLineGeometry(
  val crop: Rect,
  val resizedWidth: Int,
  val stride: Int,
  val height: Int
)

internal data class OcrLineTensor(val tensor: OnnxTensor, val geometry: OcrLineGeometry)

/** A single crop owns one direct input buffer. Each tensor is consumed and
 * closed before the next line can overwrite it.
 */
internal class OcrInput(private val source: Bitmap) {
  private val scale = minOf(2f, 960f / maxOf(source.width, source.height))
  private fun aligned(size: Int) = (size * scale / 32).roundToInt().coerceAtLeast(1) * 32
  val detWidth = aligned(source.width)
  val detHeight = aligned(source.height)
  private val capacity = maxOf(detWidth * detHeight, LINE_HEIGHT * MAX_LINE_WIDTH)
  private val buffer = ByteBuffer.allocateDirect(capacity * 3 * Float.SIZE_BYTES)
    .order(ByteOrder.nativeOrder()).asFloatBuffer()
  private val filter = Paint(Paint.FILTER_BITMAP_FLAG)

  fun detector(environment: OrtEnvironment): OnnxTensor = tensor(
    environment, Rect(0, 0, source.width, source.height),
    detWidth, detHeight, detWidth, detectorChannels
  )

  fun line(environment: OrtEnvironment, ink: Rect): OcrLineTensor {
    // Only the recognizer sees a margin. The editor gets native ink bounds.
    val margin = maxOf(1, (ink.height() * 0.16f).roundToInt())
    val crop = Rect(
      maxOf(0, ink.left - margin), maxOf(0, ink.top - margin),
      minOf(source.width, ink.right + margin), minOf(source.height, ink.bottom + margin)
    )
    val width = ceil(LINE_HEIGHT.toDouble() * crop.width() / crop.height()).toInt()
      .coerceIn(1, MAX_LINE_WIDTH)
    val stride = maxOf(320, width)
    return OcrLineTensor(
      tensor(environment, crop, width, LINE_HEIGHT, stride, lineChannels),
      OcrLineGeometry(crop, width, stride, LINE_HEIGHT)
    )
  }

  private fun tensor(
    environment: OrtEnvironment, crop: Rect, width: Int, height: Int, stride: Int,
    channels: Array<FloatArray>
  ): OnnxTensor {
    val plane = stride * height
    buffer.clear()
    buffer.limit(plane * 3)
    val resized = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
      Canvas(resized).drawBitmap(source, crop, Rect(0, 0, width, height), filter)
      val pixels = IntArray(width)
      // Right padding stays at zero in normalized space.
      val row = FloatArray(stride)
      for (y in 0 until height) {
        resized.getPixels(pixels, 0, width, 0, y, width, 1)
        for (c in 0..2) {
          val normalize = channels[c]
          val shift = c * 8
          for (x in pixels.indices) row[x] = normalize[(pixels[x] ushr shift) and 255]
          buffer.position(c * plane + y * stride)
          buffer.put(row)
        }
      }
    } finally {
      resized.recycle()
    }
    buffer.rewind()
    val shape = longArrayOf(1, 3, height.toLong(), stride.toLong())
    return OnnxTensor.createTensor(environment, buffer, shape)
  }
}
