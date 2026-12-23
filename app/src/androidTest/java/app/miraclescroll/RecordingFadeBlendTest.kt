package app.miraclescroll

import android.graphics.Color
import app.miraclescroll.importflow.RecordingWindowWriter
import app.miraclescroll.importflow.WindowCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RecordingFadeBlendTest {
  private val width = 96

  // A 161-row gap [32, 193) with the first and last 16 rows clipped.
  // The ownership change at row 112 is also the start of the second strip.
  private fun window() = WindowCodec.decode(ByteBuffer.allocate(34 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
    putLong(0L)
    putInt(48).putInt(177).putInt(width).putInt(224).putInt(2)
    fun page(index: Int, time: Long, position: Int, y: Int) {
      putInt(index).putLong(time).putInt(0).putInt(position).putInt(1)
      putInt(0).putInt(y - position).putInt(y).putInt(width).putInt(112)
    }
    page(9, 20L, 0, 0)
    page(3, 10L, 16, 112)
    putInt(1).putInt(9).putInt(3).putInt(32).putInt(193)
  }.array())

  @Test fun clippedFadeKeepsFullCurveAndProtectsStrokesFromEitherFrame() {
    val plan = window()
    val scratch = File.createTempFile("fade-", ".tmp", testApp.cacheDir)
    val output = File.createTempFile("blended-", ".tmp", testApp.cacheDir)
    try {
      RandomAccessFile(scratch, "rw").use { staging ->
        RandomAccessFile(output, "rw").use { raster ->
          val writer = RecordingWindowWriter(width, 129, 48L, staging, raster) {}
          for (page in plan.plan.pages.sortedBy { it.timeUs }) {
            val before = page.sourceIndex == 9
            writer.draw(plan, page, 208) { _, source, w, rows, buffer ->
              assertTrue(rows in 1..64)
              for (dy in 0 until rows) {
                val y = source + dy + page.position
                val base = Color.rgb(if (before) 32 else 224, y, 0)
                buffer.fill(base, dy * w, (dy + 1) * w)
                buffer[dy * w + (if (before) 14 else 64)] = Color.WHITE
              }
            }
          }
          writer.commit(plan)
          val result = ByteBuffer.allocate(129 * width * 4).order(ByteOrder.nativeOrder())
          raster.seek(0)
          raster.readFully(result.array())
          fun pixel(x: Int, y: Int) = result.getInt(((y - 48) * width + x) * 4)

          // Smoothstep at 1/4, 1/2 and 3/4 of the original gap.
          assertEquals(Color.rgb(62, 72, 0), pixel(0, 72))
          assertEquals(Color.rgb(128, 112, 0), pixel(40, 112))
          assertEquals(Color.rgb(194, 152, 0), pixel(width - 1, 152))
          for (y in 48..176) {
            assertEquals(255, Color.alpha(pixel(40, y)))
            val owner = Color.rgb(if (y < 112) 32 else 224, y, 0)
            assertEquals(if (y < 112) Color.WHITE else owner, pixel(14, y))
            assertEquals(if (y < 112) owner else Color.WHITE, pixel(64, y))
          }
        }
      }
    } finally {
      scratch.delete()
      output.delete()
    }
  }
}
