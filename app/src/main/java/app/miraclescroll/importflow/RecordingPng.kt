package app.miraclescroll.importflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.ImageSaver
import app.miraclescroll.util.WatermarkStore
import java.io.DataOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

internal object RecordingPng {
  fun publish(
    context: Context, raster: RandomAccessFile, width: Int, height: Int,
    beginCommit: () -> Unit, checkActive: () -> Unit, progress: (Float) -> Unit
  ): Uri {
    if (raster.length() != width.toLong() * height * 4) throw ImportFailure()
    val plan = CaptureWatermark.plan(width, WatermarkStore.current(context))
    val total = Math.addExact(height, plan.extra)
    val saved = ImageSaver.publishPng(context, width, total, beginCommit, checkActive) { output ->
      writeRgbPng(output, width, total, checkActive, importPng = true) { emit ->
        val pixels = IntArray(width * STRIP_ROWS)
        val bytes = ByteArray(pixels.size * 4)
        val packed = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer()
        fun read(rows: Int) {
          raster.readFully(bytes, 0, rows * width * 4)
          packed.rewind()
          packed.get(pixels, 0, rows * width)
        }

        // Draw the normal watermark layout in clipped strips. Even a very
        // wide frame needs only one short canvas, independent of body height.
        fun band(band: CaptureWatermark.Band, edge: Int) {
          checkActive()
          raster.seek(edge.toLong() * width * 4)
          read(1)
          val h = band.height(width)
          val strip = Bitmap.createBitmap(width, minOf(h, STRIP_ROWS), Bitmap.Config.ARGB_8888)
          try {
            strip.setPixels(pixels, 0, width, 0, 0, width, 1)
            val background = CaptureWatermark.edgeColor(strip, 0)
            val canvas = Canvas(strip)
            for (y in 0 until h step STRIP_ROWS) {
              checkActive()
              val rows = minOf(STRIP_ROWS, h - y)
              CaptureWatermark.drawBand(context, canvas, band, width, -y, background)
              strip.getPixels(pixels, 0, width, 0, 0, width, rows)
              repeat(rows) { emit(pixels, it * width) }
            }
          } finally {
            strip.recycle()
          }
        }

        plan.top?.let { band(it, 0) }
        raster.seek(0)
        var y = 0
        while (y < height) {
          checkActive()
          val rows = minOf(STRIP_ROWS, height - y)
          read(rows)
          repeat(rows) { emit(pixels, it * width) }
          y += rows
          progress(y.toFloat() / height)
        }
        plan.bottom?.let { band(it, height - 1) }
      }
      // Release the scratch space and surface any close failure before commit.
      raster.close()
      true
    }
    return saved?.uri ?: throw ImportFailure()
  }
}

/** Non-interlaced RGB8 or RGBA8. All IDAT chunks together form a single zlib stream.
 * The producer supplies exactly [height] ARGB rows and may reuse its buffer. */
internal fun writeRgbPng(
  output: OutputStream, width: Int, height: Int, checkActive: () -> Unit,
  alpha: Boolean = false, importPng: Boolean = false,
  produce: (emit: (pixels: IntArray, offset: Int) -> Unit) -> Unit
) {
  require(width in 1..16384 && height > 0)
  checkActive()
  val out = DataOutputStream(if (importPng) output.buffered(64 * 1024) else output)
  val crc = CRC32()
  val idat = "IDAT".toByteArray(Charsets.US_ASCII)
  fun chunk(type: ByteArray, bytes: ByteArray, count: Int = bytes.size) {
    checkActive()
    out.writeInt(count)
    out.write(type)
    out.write(bytes, 0, count)
    crc.reset()
    crc.update(type)
    crc.update(bytes, 0, count)
    out.writeInt(crc.value.toInt())
  }

  out.write(byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10))
  val header = ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(if (alpha) 6 else 2).array()
  chunk("IHDR".toByteArray(Charsets.US_ASCII), header)
  if (importPng && !alpha && canParallelizePng(width, height)) {
    writeImportBlocks(width, height, checkActive, { data, size -> chunk(idat, data, size) }, produce)
    chunk("IEND".toByteArray(Charsets.US_ASCII), ByteArray(0))
    out.flush()
    return
  }
  val line = ByteArray(1 + width * (if (alpha) 4 else 3))
  val buffer = ByteArray(64 * 1024)
  var used = 0
  var rows = 0
  val zlib = Deflater(Deflater.BEST_SPEED)
  try {
    fun drain() {
      val n = zlib.deflate(buffer, used, buffer.size - used)
      used += n
      if (used == buffer.size) {
        chunk(idat, buffer)
        used = 0
      }
    }

    produce { pixels, offset ->
      if (rows >= height) throw ImportFailure()
      if (rows % STRIP_ROWS == 0) checkActive()
      packSubRow(pixels, offset, width, line, 0, alpha)
      zlib.setInput(line)
      while (!zlib.needsInput()) drain()
      rows++
    }
    if (rows != height) throw ImportFailure()
    zlib.finish()
    while (!zlib.finished()) drain()
    if (used > 0) chunk(idat, buffer, used)
    chunk("IEND".toByteArray(Charsets.US_ASCII), ByteArray(0))
    out.flush()
  } finally {
    zlib.end()
  }
}

internal fun packSubRow(
  pixels: IntArray, offset: Int, width: Int, line: ByteArray, start: Int, alpha: Boolean
) {
  line[start] = 1 // PNG Sub filter: encode each channel relative to the pixel on its left.
  var previous = 0
  var at = start + 1
  for (x in 0 until width) {
    val color = pixels[offset + x]
    // Missing patches and unwritten sparse rows must never become black content.
    if (!alpha && color ushr 24 != 255) throw ImportFailure()
    line[at++] = ((color ushr 16) - (previous ushr 16)).toByte()
    line[at++] = ((color ushr 8) - (previous ushr 8)).toByte()
    line[at++] = (color - previous).toByte()
    if (alpha) line[at++] = ((color ushr 24) - (previous ushr 24)).toByte()
    previous = color
  }
}
