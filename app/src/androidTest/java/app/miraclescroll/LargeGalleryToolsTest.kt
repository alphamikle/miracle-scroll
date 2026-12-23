package app.miraclescroll

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.text.Layout
import android.text.TextPaint
import app.miraclescroll.editor.CropRows
import app.miraclescroll.editor.LongScreenshotCropView
import app.miraclescroll.editor.text.TextEdit
import app.miraclescroll.editor.text.TextRegion
import app.miraclescroll.editor.text.TextTemplate
import app.miraclescroll.editor.writeGalleryRows
import app.miraclescroll.gallery.GalleryItem
import app.miraclescroll.gallery.PngHeader
import app.miraclescroll.gallery.PngRows
import app.miraclescroll.importflow.writeRgbPng
import app.miraclescroll.video.VideoSource
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LargeGalleryToolsTest {
  private val width = 1440
  private val height = 24060

  @Test fun sizeChoosesTheDecoderWithoutDisablingTheButtons() {
    for (h in listOf(24060, 24452, 150000)) {
      val item = GalleryItem(Uri.EMPTY, 0, "test.png", "", 0, 0, 23968280, width, h, 0, false)
      assertTrue(item.supportsTools)
      assertFalse(item.copy(video = true).supportsTools)
      val header = PngHeader(width, h, item.bytes, 3)
      assertFalse(header.fitsBitmap)
      assertTrue(header.supportsTools)
      assertTrue(header.copy(bytes = 40L shl 20, channels = 4).supportsTools)
      assertFalse(header.copy(channels = 0).supportsTools)
    }
  }

  @Test fun cropCutoutAndTextPatchKeepNativePixelsAcrossTheJoin() {
    val file = File.createTempFile("large-source-", ".png", testApp.cacheDir)
    val result = File.createTempFile("large-output-", ".png", testApp.cacheDir)
    val patch = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
    try {
      file.outputStream().use { output ->
        writeRgbPng(output, width, height, {}, alpha = true) { emit ->
          val row = IntArray(width)
          for (y in 0 until height) {
            row.fill(color(y))
            row[0] = 0x40123456
            emit(row, 0)
          }
        }
      }
      val source = requireNotNull(LongScreenshotCropView.Image.openGallery(file) {})
      source.preview.owned {
        assertTrue(source.streamed)
        assertTrue(it.height <= 2048)
        val bounds = Rect(20, 11960, 60, 12020)
        val template = TextTemplate(TextRegion("old", bounds), bounds, patch, TextPaint(),
          Layout.Alignment.ALIGN_NORMAL, 0, 0, 40, 1, 0f, 1f)
        for (y in 0 until patch.height) patch.setPixel(3, y, Color.rgb(20, y, 200))
        val edits = listOf(TextEdit(template, "new", patch))
        val rows = listOf(CropRows(10, 11980), CropRows(12000, height - 10))
        result.outputStream().use { out -> writeGalleryRows(out, source, rows, edits) {} }
      }
      result.inputStream().use { input ->
        val header = PngHeader.read(input)
        assertEquals(height - 40, header.height)
        assertEquals(width, header.width)
        val row = IntArray(width)
        PngRows(input, header, 0).use { png ->
          for (target in 0 until header.height) {
            png.read(target, 0, 1, row) {}
            val y = target + if (target < 11970) 10 else 30
            assertEquals(0x40123456, row[0])
            assertEquals(color(y), row.last())
            assertEquals(if (y in 11960 until 12020) Color.rgb(20, y - 11960, 200) else color(y), row[23])
          }
        }
      }
      val resolver = testApp.contentResolver
      val video = VideoSource.read(resolver, Uri.fromFile(file))
      video.preview.owned {
        assertTrue(it.height <= 4096)
        video.withDecoder(resolver) { decoder ->
          // Exercise both an overlapping video window and a backward seek.
          for (y in listOf(0, 800, height - 4096, 0)) {
            decoder.decode(Rect(0, y, width, y + 4096), 1) {}.owned { tile ->
              assertEquals(color(y), tile.getPixel(600, 0))
              assertEquals(color(y + 4095), tile.getPixel(600, 4095))
            }
          }
        }
      }
    } finally {
      patch.recycle()
      file.delete()
      result.delete()
    }
  }

  private fun color(y: Int) = Color.rgb(y / 256, y % 256, 40)
}
