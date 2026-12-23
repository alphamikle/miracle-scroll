package app.miraclescroll.importflow

import android.graphics.Bitmap
import android.os.Build
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.ForkJoinTask
import java.util.zip.Adler32
import java.util.zip.Deflater

/** False means the platform encoder should handle this bitmap. Never fall back after writing. */
internal fun writeOpaqueImportPng(bitmap: Bitmap, output: OutputStream, checkActive: () -> Unit): Boolean {
  val width = bitmap.width
  val height = bitmap.height
  if (width !in 1..16384 || bitmap.config != Bitmap.Config.ARGB_8888 ||
    bitmap.colorSpace?.isSrgb != true || (Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap())) return false

  val strip = minOf(STRIP_ROWS, 32768 / width, height)
  val pixels = IntArray(strip * width)
  // Canvas results normally have an alpha channel even when every page was opaque.
  // Check before IHDR so a single translucent pixel keeps the platform's exact conversion.
  if (bitmap.hasAlpha()) {
    for (y in 0 until height step strip) {
      checkActive()
      val rows = minOf(strip, height - y)
      bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
      var mask = -1
      for (i in 0 until rows * width) mask = mask and pixels[i]
      if (mask ushr 24 != 255) return false
    }
  }
  writeRgbPng(output, width, height, checkActive, importPng = true) { emit ->
    for (y in 0 until height step strip) {
      checkActive()
      val rows = minOf(strip, height - y)
      bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
      repeat(rows) { emit(pixels, it * width) }
    }
  }
  return true
}

private const val BLOCK_BYTES = 64 * 1024

internal fun canParallelizePng(width: Int, height: Int): Boolean {
  val runtime = Runtime.getRuntime()
  return width.toLong() * height >= 1_000_000 && runtime.availableProcessors() >= 3 &&
    runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory() >= (8L shl 20)
}

/** Workers own only copied pixels and raw DEFLATE state. The caller keeps all access
 * checks, source reads, Adler-32 updates and output writes in document order. */
internal fun writeImportBlocks(
  width: Int, height: Int, checkActive: () -> Unit, idat: (ByteArray, Int) -> Unit,
  produce: (emit: (pixels: IntArray, offset: Int) -> Unit) -> Unit
) {
  val stride = 1 + width * 3
  val capacity = BLOCK_BYTES / stride
  val adler = Adler32()
  val slots = ArrayList<ImportBlock>(3)
  var next = 0
  var rows = 0
  fun drain(block: ImportBlock) {
    val task = block.task ?: return
    task.join()
    block.task = null
    adler.update(block.filtered, 0, block.rows * stride)
    idat(block.compressed, block.size)
    block.rows = 0
  }

  try {
    repeat(3) { slots.add(ImportBlock(width, capacity, stride)) }
    idat(byteArrayOf(0x78, 0x01), 2) // One zlib header, 32 KiB window, fastest level.
    produce { pixels, offset ->
      if (rows >= height) throw ImportFailure()
      if (rows % STRIP_ROWS == 0) checkActive()
      val block = slots[next]
      if (block.task != null) drain(block)
      pixels.copyInto(block.pixels, block.rows * width, offset, offset + width)
      block.rows++
      rows++
      if (block.rows == capacity || rows == height) {
        val last = rows == height
        block.task = ForkJoinPool.commonPool().submit(Runnable { block.encode(last) })
        next = (next + 1) % slots.size
      }
    }
    if (rows != height) throw ImportFailure()
    for (i in slots.indices) drain(slots[(next + i) % slots.size])
    idat(ByteBuffer.allocate(4).putInt(adler.value.toInt()).array(), 4)
  } finally {
    // Never end a native compressor while its task is still running, even on cancellation.
    for (block in slots) {
      block.task?.quietlyJoin()
      block.zlib.end()
    }
  }
}

private class ImportBlock(private val width: Int, capacity: Int, private val stride: Int) {
  val pixels = IntArray(width * capacity)
  val filtered = ByteArray(stride * capacity)
  // Leave space for stored-block overhead and the flush marker on incompressible data.
  val compressed = ByteArray(filtered.size + 1024)
  var rows = 0
  var size = 0
  var task: ForkJoinTask<*>? = null
  val zlib = Deflater(Deflater.BEST_SPEED, true)

  fun encode(last: Boolean) {
    for (row in 0 until rows) {
      packSubRow(pixels, row * width, width, filtered, row * stride, alpha = false)
    }
    // Independent dictionaries. SYNC_FLUSH ends on a byte boundary without setting
    // BFINAL, so only the final block terminates the PNG's single DEFLATE stream.
    zlib.reset()
    zlib.setInput(filtered, 0, rows * stride)
    if (last) zlib.finish()
    size = zlib.deflate(compressed, 0, compressed.size, if (last) Deflater.NO_FLUSH else Deflater.SYNC_FLUSH)
    check(size in 1 until compressed.size && zlib.needsInput() && (!last || zlib.finished()))
  }
}
