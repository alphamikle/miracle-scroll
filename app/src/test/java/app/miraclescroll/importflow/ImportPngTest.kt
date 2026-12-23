package app.miraclescroll.importflow

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.Inflater
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPngTest {
  @Test fun importChunksHaveValidCrcAndOneCompleteStream() {
    val output = ByteArrayOutputStream()
    val width = 1080
    val height = 1003
    writeRgbPng(output, width, height, {}, importPng = true) { emit ->
      val row = IntArray(width)
      repeat(height) { y ->
        row.fill(0xff113355.toInt() + y)
        emit(row, 0)
      }
    }
    val input = DataInputStream(output.toByteArray().inputStream())
    assertEquals(0x89504e470d0a1a0aUL.toLong(), input.readLong())
    val compressed = ByteArrayOutputStream()
    while (true) {
      val count = input.readInt()
      val type = ByteArray(4).also { input.readFully(it) }
      val data = ByteArray(count).also { input.readFully(it) }
      val crc = CRC32().apply { update(type); update(data) }
      assertEquals(crc.value.toInt(), input.readInt())
      when (String(type, Charsets.US_ASCII)) {
        "IHDR" -> assertEquals(2, data[9].toInt())
        "IDAT" -> compressed.write(data)
        "IEND" -> break
      }
    }
    assertEquals(-1, input.read())
    val stride = 1 + 3 * width
    val expected = ByteArray(height * stride)
    repeat(height) { y ->
      expected[y * stride] = 1
      val color = 0x113355 + y
      for (c in 0..2) expected[y * stride + 1 + c] = (color ushr (16 - 8 * c)).toByte()
    }
    verifyStream(compressed, expected)
  }

  @Test fun parallelBlocksKeepIncompressibleChannelsAndReusedRowsInOrder() {
    val width = 1080
    val height = 143
    val random = Random(42)
    val compressed = ByteArrayOutputStream()
    val expected = ByteArrayOutputStream()
    writeImportBlocks(width, height, {}, { bytes, size -> compressed.write(bytes, 0, size) }) { emit ->
      val row = IntArray(width + 1)
      repeat(height) {
        expected.write(1)
        var previous = 0
        for (x in 1..width) {
          val rgb = random.nextInt() or 0xff000000.toInt()
          row[x] = rgb
          for (shift in 16 downTo 0 step 8) {
            expected.write(((rgb ushr shift) and 255) - ((previous ushr shift) and 255))
          }
          previous = rgb
        }
        emit(row, 1)
      }
    }
    verifyStream(compressed, expected.toByteArray())
  }

  private fun verifyStream(compressed: ByteArrayOutputStream, expected: ByteArray) {
    val inflater = Inflater()
    try {
      inflater.setInput(compressed.toByteArray())
      val actual = ByteArray(expected.size + 1)
      var count = 0
      while (!inflater.finished()) {
        val n = inflater.inflate(actual, count, actual.size - count)
        assertTrue(n > 0 || inflater.finished())
        count += n
      }
      assertEquals(0, inflater.remaining)
      assertArrayEquals(expected, actual.copyOf(count))
    } finally {
      inflater.end()
    }
  }

  @Test fun parallelBlocksRejectMissingExtraAndSparseRowsAndPropagateCancellation() {
    fun encode(rows: Int, hole: Boolean = false, cancel: Boolean = false) {
      var sent = 0
      writeImportBlocks(1080, 100, {
        if (cancel && sent >= 64) throw CancellationException()
      }, { _, _ -> }) { emit ->
        val row = IntArray(1080) { -1 }
        repeat(rows) {
          if (hole && it == 99) row[1079] = 0
          emit(row, 0)
          sent++
        }
      }
    }
    assertThrows(ImportFailure::class.java) { encode(99) }
    assertThrows(ImportFailure::class.java) { encode(101) }
    assertThrows(ImportFailure::class.java) { encode(100, hole = true) }
    assertThrows(CancellationException::class.java) { encode(100, cancel = true) }
  }
}
