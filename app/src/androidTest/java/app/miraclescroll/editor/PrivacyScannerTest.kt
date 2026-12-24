package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import app.miraclescroll.PngFiles
import app.miraclescroll.owned
import app.miraclescroll.testApp
import java.io.File
import java.util.Collections
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyScannerTest {
  private data class Line(val text: String, val baseline: Int, val requiredLevel: Int)
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.BLACK
    textSize = 42f
    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
  }
  private val width = 800
  private val textLeft = 58

  @Test fun localOcrLevelsAreCumulativeAndDoNotSelectBlankOrOrdinaryTextEarly() = runBlocking {
    val lines = listOf(
      Line("Password: !RiverPebble47!", 96, 1),
      Line("Email: robin+notes@example.com", 176, 2),
      Line("Welcome to the notes page", 256, 3)
    )
    withSource(360, lines) { image ->
      for (level in 1..3) {
        val (regions, _) = scan(image, level)
        for (line in lines) {
          val hits = regions.filter { Rect.intersects(it, ink(line)) }
          if (level < line.requiredLevel) {
            assertTrue("Level $level masked an unrelated line at row ${line.baseline}", hits.isEmpty())
          } else {
            assertLocalized(line, hits)
            if (level < 3) {
              val labelPoint = textLeft + paint.measureText(line.text.substringBefore(':')) / 2
              assertFalse("Privacy mask covers a nonsensitive label at row ${line.baseline}: $hits",
                hits.any { it.contains(labelPoint.toInt(), ink(line).centerY()) })
              assertValueEdges(line, hits)
            }
          }
        }
        assertTrue("Every detection must belong to a source line eligible at its level",
          regions.all { region -> lines.any { it.requiredLevel <= level && Rect.intersects(region, ink(it)) } })
        if (level == 1) assertFlattened(image, regions)
      }
    }
  }

  @Test fun localOcrSeparatesAdjacentNamesAndPhonesWithoutMaskingEitherLabel() = runBlocking {
    val line = Line("Name: Jane Doe Phone number: 555-123-4567", 110, 2)
    withSource(240, listOf(line), sourceWidth = 1100) { image ->
      assertTrue(scan(image, 1).first.isEmpty())
      val (masks, _) = scan(image, 2)
      assertEquals("The two personal values need separate localized masks", 2, masks.size)
      for ((label, value) in listOf("Name" to "Jane Doe", "Phone number" to "555-123-4567")) {
        val start = line.text.indexOf(value)
        val end = start + value.length - 1
        val first = glyph(line, start)
        val last = glyph(line, end)
        assertEquals("One mask covers both visible ends of $label's value", 1, masks.count {
          it.contains(first.centerX(), first.centerY()) && it.contains(last.centerX(), last.centerY())
        })
        val labelStart = line.text.indexOf(label)
        val labelGlyphs = (labelStart..labelStart + label.length)
          .filterNot { line.text[it].isWhitespace() }.map { glyph(line, it) }
        assertFalse("The $label label remains visible", masks.any { mask ->
          labelGlyphs.any { mask.contains(it.centerX(), it.centerY()) }
        })
      }
    }
  }

  @Test fun nativeCoordinatesReachTheTailBeyondThePreviewAndProgressCompletes() = runBlocking {
    val lines = listOf(
      Line("Opening notes", 104, 3),
      Line("Meeting agenda", 2068, 3),
      Line("End of report", 5192, 3)
    )
    withSource(5220, lines) { image ->
      assertTrue(image.previewSample > 1)
      val (regions, progress) = scan(image, 3)
      assertTrue("A multi-strip scan reports intermediate progress", progress.any { it > 0f && it < 1f })
      for (line in lines) {
        val hits = regions.filter { Rect.intersects(it, ink(line)) }
        assertLocalized(line, hits)
        val point = anchor(line)
        assertEquals("A source point should have a single OCR region even in overlapping strips",
          1, hits.count { it.contains(point, ink(line).centerY()) })
      }
      assertFalse(regions.any { it.contains(700, 5000) })
    }
  }

  @Test fun cancellingAfterTheFirstStripDoesNotReturnPartialDetections() = runBlocking {
    val lines = listOf(Line("Opening notes", 104, 3), Line("End of report", 5192, 3))
    withSource(5220, lines) { image ->
      var reportedPartway = false
      var returned = false
      val job = launch {
        val scanJob = coroutineContext.job
        PrivacyScanner.scan(testApp, image, 3) {
          if (it > 0f && it < 1f) {
            reportedPartway = true
            scanJob.cancel()
          }
        }
        returned = true
      }
      withTimeout(120_000) { job.join() }
      assertTrue("The scan reached an intermediate strip", reportedPartway)
      assertTrue(job.isCancelled)
      assertFalse("A cancelled scan cannot return a partial detection batch", returned)
    }
  }

  private fun assertFlattened(image: LongScreenshotCropView.Image, regions: List<Rect>) {
    val masks = regions.mapIndexed { index, bounds ->
      val detected = EditorFrame(bounds.left.toFloat(), bounds.top.toFloat(),
        bounds.width().toFloat(), bounds.height().toFloat())
      EditorObject(index.toLong(), EditorTool.COVER, EditorFrame.padded(detected, 4, image.width, image.height),
        detection = detected, padding = 4)
    }
    val output = File.createTempFile("ocr-privacy-output-", ".png", testApp.cacheDir)
    try {
      output.outputStream().use { writeEditedRows(it, image, listOf(CropRows(0, image.height)),
        emptyList(), masks, {}) }
      requireNotNull(BitmapFactory.decodeFile(output.path)).owned { flat ->
        assertEquals(image.width, flat.width)
        assertEquals(image.height, flat.height)
        val covered = masks.map { it.bounds() }
        val expected = IntArray(image.width)
        val actual = IntArray(image.width)
        for (y in 0 until image.height) {
          image.preview.getPixels(expected, 0, image.width, 0, y, image.width, 1)
          for (x in expected.indices) if (covered.any { it.contains(x, y) }) expected[x] = Color.BLACK
          flat.getPixels(actual, 0, image.width, 0, y, image.width, 1)
          assertArrayEquals("Native row $y", expected, actual)
        }
      }
    } finally {
      output.delete()
    }
  }

  private suspend fun scan(
    image: LongScreenshotCropView.Image, level: Int
  ): Pair<List<Rect>, List<Float>> {
    val updates = Collections.synchronizedList(mutableListOf<Float>())
    val regions = withTimeout(120_000) { PrivacyScanner.scan(testApp, image, level) { updates.add(it) } }
    val progress = synchronized(updates) { updates.toList() }
    assertTrue(progress.isNotEmpty())
    assertEquals(1f, progress.last(), 0.001f)
    assertTrue(progress.all { it in 0f..1f })
    assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
    for (region in regions) {
      assertFalse("Expected nonempty half-open source pixel bounds", region.isEmpty)
      assertTrue(region.left >= 0 && region.right <= image.width)
      assertTrue(region.top >= 0 && region.bottom <= image.height)
    }
    return regions to progress
  }

  private suspend fun withSource(
    height: Int, lines: List<Line>, sourceWidth: Int = width, test: suspend (LongScreenshotCropView.Image) -> Unit
  ) {
    val files = PngFiles()
    try {
      val file = Bitmap.createBitmap(sourceWidth, height, Bitmap.Config.ARGB_8888).owned { bitmap ->
        bitmap.eraseColor(Color.WHITE)
        val canvas = Canvas(bitmap)
        for (line in lines) canvas.drawText(line.text, textLeft.toFloat(), line.baseline.toFloat(), paint)
        File(requireNotNull(files.write(bitmap).path))
      }
      val image = requireNotNull(LongScreenshotCropView.Image.openGallery(file) {})
      image.preview.owned { test(image) }
    } finally {
      files.delete()
    }
  }

  private fun ink(line: Line): Rect = Rect().apply {
    paint.getTextBounds(line.text, 0, line.text.length, this)
    offset(textLeft, line.baseline)
  }

  private fun assertLocalized(line: Line, hits: List<Rect>) {
    val expected = ink(line)
    val enclosure = Rect(expected).apply { inset(-12, -12) }
    val tokenCenter = anchor(line)
    assertTrue("Expected OCR coverage at source row ${line.baseline}",
      hits.any { it.contains(tokenCenter, expected.centerY()) })
    assertTrue("Expected tight OCR bounds at row ${line.baseline}; allowed=$enclosure, actual=$hits",
      hits.all { enclosure.contains(it) })
  }

  private fun assertValueEdges(line: Line, masks: List<Rect>) {
    val start = line.text.indexOf(": ") + 2
    for (index in intArrayOf(start, line.text.lastIndex)) {
      val glyph = glyph(line, index)
      assertTrue("Expected visible value edge at row ${line.baseline}; glyph=$glyph, masks=$masks",
        masks.any { it.contains(glyph.centerX(), glyph.centerY()) })
    }
  }

  private fun glyph(line: Line, index: Int) = Rect().also { bounds ->
    paint.getTextBounds(line.text, index, index + 1, bounds)
    bounds.offset((textLeft + paint.measureText(line.text, 0, index)).toInt(), line.baseline)
  }

  private fun anchor(line: Line): Int {
    val split = line.text.indexOf(": ")
    val (prefix, token) = if (split >= 0) {
      line.text.substring(0, split + 2) to line.text.substring(split + 2)
    } else {
      "" to line.text.substringBefore(' ')
    }
    return (textLeft + paint.measureText(prefix) + paint.measureText(token) / 2).toInt()
  }
}
