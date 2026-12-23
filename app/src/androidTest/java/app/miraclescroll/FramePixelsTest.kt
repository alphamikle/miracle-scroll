package app.miraclescroll

import app.miraclescroll.importflow.FramePixels
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class FramePixelsTest {
  @Test fun planarAndInterleavedFramesMatchIntegerConversionAtOddCrops() {
    val random = Random(113)
    fun plane(row: Int, rows: Int, trim: Int = 0): ByteBuffer {
      val data = random.nextBytes(row * rows - trim)
      return ByteBuffer.allocateDirect(data.size).apply { put(data); rewind() }
    }
    val y = plane(108, 48)
    for (step in 1..2) {
      val pitch = 51 * step
      val u = plane(pitch, 24, step - 1)
      val v = plane(pitch, 24, step - 1)
      for (full in listOf(false, true)) for (hd in listOf(false, true)) {
        val pixels = IntArray(101 * 47 + 6) { 0x12345678 }
        assertTrue(FramePixels.convert(y, 108, u, pitch, step, v, pitch, step,
          1, 1, 101, 47, full, hd, pixels, 3))
        assertEquals(0x12345678, pixels[2])
        assertEquals(0x12345678, pixels[pixels.size - 3])
        for (row in 1..47) for (x in 1..101) {
          val l = ((y[row * 108 + x].toInt() and 255) - if (full) 0 else 16) * (if (full) 256 else 298) + 128
          val idx = row / 2 * pitch + x / 2 * step
          val cb = (u[idx].toInt() and 255) - 128
          val cr = (v[idx].toInt() and 255) - 128
          val red = if (hd) (if (full) 403 else 459) else (if (full) 359 else 409)
          val gu = if (hd) (if (full) 48 else 55) else (if (full) 88 else 100)
          val gv = if (hd) (if (full) 120 else 136) else (if (full) 183 else 208)
          val blue = if (hd) (if (full) 475 else 541) else (if (full) 454 else 516)
          fun channel(delta: Int) = ((l + delta) shr 8).coerceIn(0, 255)
          val expected = android.graphics.Color.rgb(channel(red * cr), channel(-gu * cb - gv * cr), channel(blue * cb))
          assertEquals(expected, pixels[3 + (row - 1) * 101 + x - 1])
        }
      }
    }
  }

  @Test fun samplingUsesTheOriginalGridAndRejectsTruncatedPlanes() {
    val y = ByteBuffer.allocateDirect(180 * 96)
    for (i in 0 until y.capacity()) y.put(i, i.toByte())
    val bytes = ByteArray(96 * 64)
    assertTrue(FramePixels.sample(y, 180, 3, 0, 174, 96, bytes))
    for (row in 0 until 96) for (x in 0 until 64) {
      assertEquals(y[180 * row + 3 + (2 * x + 1) * 174 / 128], bytes[row * 64 + x])
    }
    assertFalse(FramePixels.sample(y, 180, 3, 1, 174, 96, bytes))
    assertFalse(FramePixels.sample(y, 180, 3, 0, 174, 96, ByteArray(32)))
    assertFalse(FramePixels.convert(y, 180, y, 96, 1, y, 96, 1, 0, 0, 174, 96, false, false, IntArray(1), 0))
  }
}
