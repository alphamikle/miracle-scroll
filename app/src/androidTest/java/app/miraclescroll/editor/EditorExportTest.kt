package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import app.miraclescroll.PngFiles
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import app.miraclescroll.importflow.writeRgbPng
import app.miraclescroll.owned
import app.miraclescroll.raster
import app.miraclescroll.testApp
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorExportTest {
  @Test fun filterIntensityChangesPixelsAndStripEdgesDoNotChangeTheResult() {
    val width = 160
    val height = 238
    val area = Rect(0, 0, width, height)
    val files = PngFiles()
    try {
      val file = raster(width, height) { x, y ->
        if (x in 62..65 || y in 118..121) Color.WHITE else Color.BLACK
      }.owned { File(requireNotNull(files.write(it).path)) }
      val image = requireNotNull(LongScreenshotCropView.Image.openGallery(file) {})
      image.preview.owned {
        EditorPixelSource(image).use { source ->
          for (tool in listOf(EditorTool.BLUR, EditorTool.PIXELATE)) {
            val frame = EditorFrame(30f, 32f, 100f, 166f)
            val low = EditorObject(1, tool, frame, EditorStyle(intensity = if (tool == EditorTool.BLUR) 2 else 8))
            val high = low.copy(style = low.style.copy(intensity = if (tool == EditorTool.BLUR) 6 else 16))
            val plan = EditorRenderPlan(width, height, emptyList(), listOf(high))
            plan.render(source, area) {}.owned { full ->
              assertEquals(Color.BLACK, full.getPixel(29, 90))
              assertEquals(Color.WHITE, full.getPixel(63, 31))
              assertNotEquals(Color.WHITE, full.getPixel(63, 90))
              assertTrue(Color.red(full.getPixel(63, 90)) > 0)
              if (tool == EditorTool.BLUR) {
                assertTrue(Color.red(full.getPixel(63, 90)) > Color.red(full.getPixel(58, 90)))
                assertTrue(Color.red(full.getPixel(58, 90)) > Color.red(full.getPixel(52, 90)))
              } else {
                assertEquals(full.getPixel(62, 90), full.getPixel(70, 90))
                assertNotEquals(full.getPixel(61, 90), full.getPixel(62, 90))
              }
              val whole = pixels(full)
              for (bounds in listOf(Rect(0, 0, width, 120), Rect(0, 120, width, height))) {
                plan.render(source, bounds) {}.owned { strip ->
                  assertArrayEquals(tool.label, whole.copyOfRange(bounds.top * width, bounds.bottom * width), pixels(strip))
                }
              }
              val lowPlan = EditorRenderPlan(width, height, emptyList(), listOf(low))
              lowPlan.render(source, area) {}.owned { lighter ->
                assertTrue(Color.red(lighter.getPixel(63, 90)) > Color.red(full.getPixel(63, 90)))
              }
            }
          }
        }
      }
    } finally {
      files.delete()
    }
  }

  @Test fun pixelsUnderAnOpaqueCoverCannotInfluenceAdjacentBlur() {
    val area = Rect(0, 0, 140, 120)
    val cover = EditorObject(1, EditorTool.COVER, EditorFrame(40f, 32f, 22f, 50f),
      EditorStyle(color = 0x10000000, opacity = 0.1f))
    val blur = EditorObject(2, EditorTool.BLUR, EditorFrame(20f, 24f, 90f, 72f), EditorStyle(intensity = 8))
    val plan = EditorRenderPlan(area.width(), area.height(), emptyList(), listOf(cover, blur))
    val files = PngFiles()
    try {
      val variants = listOf(Color.RED, Color.CYAN).map { secret ->
        val file = raster(area.width(), area.height()) { x, y ->
          if (x in 40 until 62 && y in 32 until 82) secret else Color.WHITE
        }.owned { File(requireNotNull(files.write(it).path)) }
        val image = requireNotNull(LongScreenshotCropView.Image.openGallery(file) {})
        image.preview.owned {
          EditorPixelSource(image).use { source ->
            plan.render(source, area) {}.owned { bitmap ->
              assertEquals(Color.BLACK, bitmap.getPixel(45, 45))
              assertEquals(Color.WHITE, bitmap.getPixel(111, 45))
              pixels(bitmap)
            }
          }
        }
      }
      assertArrayEquals(variants.first(), variants.last())
    } finally {
      files.delete()
    }
  }

  @Test fun outputFlattensPrivatePixelsKeepsRgbAndAlphaNeighborsAndDropsSourceMetadata() {
    val width = 120
    val height = 96
    val original = Color.MAGENTA
    val neighbor = 0x40123456
    val source = File.createTempFile("privacy-source-", ".png", testApp.cacheDir)
    val flattened = File.createTempFile("privacy-flat-", ".png", testApp.cacheDir)
    try {
      val encoded = ByteArrayOutputStream().also { out ->
        writeRgbPng(out, width, height, {}, alpha = true) { emit ->
          val row = IntArray(width) { if (it < 5) neighbor else original }
          repeat(height) { emit(row, 0) }
        }
      }.toByteArray()
      val note = pngTextChunk()
      source.outputStream().use { out ->
        out.write(encoded, 0, 33)
        out.write(note)
        out.write(encoded, 33, encoded.size - 33)
      }
      val before = source.readBytes()
      val image = requireNotNull(LongScreenshotCropView.Image.openGallery(source) {})
      image.preview.owned {
        val cover = EditorObject(1, EditorTool.COVER, EditorFrame(30f, 20f, 16f, 12f),
          EditorStyle(color = 0x22123456, opacity = 0.25f))
        flattened.outputStream().use { writeEditedRows(it, image, listOf(CropRows(0, height)),
          emptyList(), listOf(cover), {}) }
      }

      flattened.inputStream().use { input ->
        val header = PngHeader.read(input)
        assertEquals(4, header.channels)
        assertEquals(width, header.width)
        assertEquals(height, header.height)
        PngRows(input, header, 0).use { png ->
          val row = IntArray(width)
          for (y in 0 until height) {
            png.read(y, 0, 1, row) {}
            for (x in row.indices) {
              if (x < 5) continue
              val expected = if (x in 30 until 46 && y in 20 until 32) 0xff123456.toInt() else original
              assertEquals("Flattened pixel at ($x,$y)", expected, row[x])
            }
          }
        }
      }
      assertArrayEquals(before, source.readBytes())
      assertTrue("The fixture contains source metadata", "tEXt" in chunkTypes(source))
      assertTrue("Output contains only raster chunks", chunkTypes(flattened).all { it in setOf("IHDR", "IDAT", "IEND") })
      flattened.inputStream().use { input ->
        val header = PngHeader.read(input)
        PngRows(input, header, 0).use { png ->
          val row = IntArray(5)
          png.read(24, 0, 1, row) {}
          assertArrayEquals("Unchanged translucent neighbors preserve their native RGBA bytes",
            IntArray(5) { neighbor }, row)
        }
      }
    } finally {
      source.delete()
      flattened.delete()
    }
  }

  @Test fun streams1440By127660WithNativeCropJoinAndOpaqueRegionNearTheTail() {
    val width = 1440
    val height = 127660
    val source = File.createTempFile("tall-edit-source-", ".png", testApp.cacheDir)
    val flattened = File.createTempFile("tall-edit-output-", ".png", testApp.cacheDir)
    val kept = listOf(CropRows(2, 1000), CropRows(1028, height - 3))
    val coverTop = height - 25
    val cover = EditorObject(1, EditorTool.COVER, EditorFrame(1120f, coverTop.toFloat(), 44f, 18f),
      EditorStyle(color = 0x100099dd, opacity = 0.2f))
    try {
      source.outputStream().use { out ->
        writeRgbPng(out, width, height, {}) { emit ->
          val row = IntArray(width)
          for (y in 0 until height) {
            row.fill(rowColor(y))
            emit(row, 0)
          }
        }
      }
      val image = requireNotNull(LongScreenshotCropView.Image.openGallery(source) {})
      image.preview.owned { preview ->
        assertTrue(image.streamed)
        assertTrue(preview.height <= 2048)
        assertEquals(height, image.height)
        flattened.outputStream().use { writeEditedRows(it, image, kept, emptyList(), listOf(cover), {}) }
      }
      flattened.inputStream().use { input ->
        val header = PngHeader.read(input)
        assertEquals(width, header.width)
        assertEquals(height - 33, header.height)
        assertFalse(header.fitsBitmap)
        val outputRows = listOf(0, 997, 998, 999, coverTop - 31, coverTop - 30,
          coverTop - 13, coverTop - 12, header.height - 1)
        PngRows(input, header, 0).use { png ->
          val row = IntArray(width)
          for (target in outputRows) {
            png.read(target, 0, 1, row) {}
            val native = target + if (target < 998) 2 else 30
            assertEquals("Unchanged row at source y=$native", rowColor(native), row[1119])
            assertEquals(rowColor(native), row[1164])
            assertEquals(if (native in coverTop until coverTop + 18) 0xff0099dd.toInt() else rowColor(native), row[1120])
          }
        }
      }
    } finally {
      source.delete()
      flattened.delete()
    }
  }

  private fun rowColor(y: Int) = Color.rgb(y and 255, y shr 8 and 255, y shr 16)

  private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
  }

  private fun chunkTypes(file: File): List<String> = DataInputStream(file.inputStream()).use { input ->
    input.readLong()
    buildList {
      do {
        val size = input.readInt()
        val type = String(ByteArray(4).also { input.readFully(it) }, Charsets.US_ASCII)
        add(type)
        input.skipNBytes(size.toLong() + 4)
      } while (type != "IEND")
    }
  }

  private fun pngTextChunk(): ByteArray {
    val type = "tEXt".toByteArray()
    val payload = "SourceNote\u0000Synthetic private source tag".toByteArray()
    val crc = CRC32().apply {
      update(type)
      update(payload)
    }
    return ByteArrayOutputStream().also { out -> DataOutputStream(out).use { data ->
      data.writeInt(payload.size)
      data.write(type)
      data.write(payload)
      data.writeInt(crc.value.toInt())
    } }.toByteArray()
  }
}
