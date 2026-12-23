package app.miraclescroll.gallery

import java.io.Closeable
import java.io.DataInputStream
import java.io.FileInputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlin.math.abs

// Native region readers may retain the entire encoded file, and the editor can
// allocate a full bitmap. Check both budgets independently.
private const val MAX_ENCODED_BYTES = 32L * 1024 * 1024

internal fun fitsBitmapTools(width: Int, height: Int, bytes: Long): Boolean =
  bytes in 1..MAX_ENCODED_BYTES && width in 1..16384 && height in 1..131072 &&
    width.toLong() * height <= 32_000_000L

internal data class PngHeader(val width: Int, val height: Int, val bytes: Long, val channels: Int) {
  val fitsBitmap get() = fitsBitmapTools(width, height, bytes)
  val supportsTools get() = fitsBitmap || channels != 0

  companion object {
    // MediaStore dimensions can be missing, stale or rejected by the platform codec.
    // Read the fixed-size IHDR on the very same file descriptor used for decoding.
    fun read(file: FileInputStream): PngHeader {
      val header = ByteArray(33)
      DataInputStream(file).readFully(header)
      file.channel.position(0)
      val data = DataInputStream(header.inputStream())
      require(data.readLong() == 0x89504e470d0a1a0aUL.toLong()) // PNG signature
      require(data.readInt() == 13 && data.readInt() == 0x49484452) // IHDR
      val width = data.readInt()
      val height = data.readInt()
      require(width in 1..16384 && height > 0)
      val depth = data.readUnsignedByte()
      val color = data.readUnsignedByte()
      require(data.readUnsignedShort() == 0)
      val interlace = data.readUnsignedByte()
      require(data.readInt() == CRC32().apply { update(header, 12, 17) }.value.toInt())
      val channels = if (depth == 8 && interlace == 0) when (color) {
        2 -> 3
        6 -> 4
        else -> 0
      } else 0
      return PngHeader(width, height, file.channel.size(), channels)
    }
  }
}

/**
 * Sequential reader for the app's non-interlaced RGB/RGBA PNGs. Never materialize
 * an IDAT chunk, an entire compressed stream or a height-sized row index. Retain
 * a short ring for overlapping pans. Backward seeks beyond it restart inflation.
 */
internal class PngRows(
  private val file: FileInputStream, private val header: PngHeader, cacheBytes: Int
) : Closeable {
  private val stride = header.width * header.channels + 1
  private val capacity = (cacheBytes / stride).coerceIn(2, 8192)
  private val rows = ByteArray(capacity * stride)
  private val compressed = ByteArray(32768)
  private var input = DataInputStream(file.buffered(32768))
  private val crc = CRC32()
  private val inflater = Inflater()
  private var remaining = 0
  private var inData = false
  private var next = 0

  init {
    require(header.channels == 3 || header.channels == 4)
    file.channel.position(33)
  }

  fun read(y: Int, left: Int, step: Int, pixels: IntArray, checkActive: () -> Unit) {
    if (y < next - capacity) {
      // Discard buffered bytes as well as the zlib state.
      restart()
    }
    while (next <= y) {
      checkActive()
      val offset = next % capacity * stride
      var count = 0
      while (count < stride) {
        if (inflater.needsInput()) {
          try {
            supply(checkActive)
          } catch (failure: Exception) {
            // A superseding viewport can interrupt a partial row or chunk.
            restart()
            throw failure
          }
        }
        val n = inflater.inflate(rows, offset + count, stride - count)
        check(n > 0 || inflater.needsInput() && !inflater.finished() && !inflater.needsDictionary())
        count += n
      }
      // Recording PNGs use Sub, which has no vertical dependency. Leave
      // skipped rows filtered unless a later row actually references one.
      if (byte(offset) >= 2) unfilter(offset)
      next++
    }
    val offset = y % capacity * stride
    undoSub(offset)
    var at = offset + 1 + left * header.channels
    for (i in pixels.indices) {
      val alpha = if (header.channels == 4) rows[at + 3].toInt() else 255
      pixels[i] = (alpha shl 24) or (byte(at) shl 16) or (byte(at + 1) shl 8) or byte(at + 2)
      at += step * header.channels
    }
  }

  private fun restart() {
    file.channel.position(33)
    input = DataInputStream(file.buffered(32768))
    inflater.reset()
    next = 0
    remaining = 0
    inData = false
  }

  private fun supply(checkActive: () -> Unit) {
    while (remaining == 0) {
      checkActive()
      if (inData) check(input.readInt() == crc.value.toInt())
      val length = input.readInt()
      require(length >= 0)
      val type = input.readInt()
      if (type == 0x49444154) { // IDAT
        remaining = length
        inData = true
        crc.reset()
        crc.update(IDAT)
      } else {
        require(!inData && type != 0x49454e44) // IEND before pixels
        var skip = length.toLong() + 4
        while (skip > 0) {
          checkActive()
          val n = input.skip(skip)
          check(n > 0)
          skip -= n
        }
      }
    }
    val count = minOf(remaining, compressed.size)
    input.readFully(compressed, 0, count)
    crc.update(compressed, 0, count)
    remaining -= count
    inflater.setInput(compressed, 0, count)
  }

  private fun byte(index: Int) = rows[index].toInt() and 255

  private fun undoSub(offset: Int) {
    if (byte(offset) != 1) return
    rows[offset] = 0
    val step = header.channels
    for (i in offset + 1 + step until offset + stride) {
      rows[i] = (rows[i] + rows[i - step]).toByte()
    }
  }

  private fun unfilter(offset: Int) {
    val filter = byte(offset)
    require(filter in 2..4)
    val previous = if (offset == 0) rows.size - stride else offset - stride
    if (next > 0) undoSub(previous)
    val channels = header.channels
    for (i in 1 until stride) {
      val a = if (i > channels) byte(offset + i - channels) else 0
      val b = if (next > 0) byte(previous + i) else 0
      val predictor = when (filter) {
        2 -> b
        3 -> (a + b) / 2
        else -> {
          val c = if (next > 0 && i > channels) byte(previous + i - channels) else 0
          val pa = abs(b - c)
          val pb = abs(a - c)
          val pc = abs(a + b - 2 * c)
          if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
        }
      }
      rows[offset + i] = (byte(offset + i) + predictor).toByte()
    }
  }

  override fun close() = inflater.end()

  private companion object {
    val IDAT = "IDAT".toByteArray()
  }
}
