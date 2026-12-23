package app.miraclescroll

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.miraclescroll.importflow.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ConversionPreviewTest {
  @get:Rule val ui = createComposeRule()

  @Test fun panelsSkipMissingPostersRespectSelectionOrderAndResetForRecording() {
    val posters = List(5) { Bitmap.createBitmap(4, 8, Bitmap.Config.ARGB_8888) }
    try {
      fun source(id: Int, poster: Bitmap?) = ImportSource(Uri.parse("content://test/$id"), poster = poster)
      val pages = listOf(source(0, null), source(1, posters[2]), source(2, posters[0]),
        source(3, null), source(4, posters[1]), source(5, posters[3]))
      var state by mutableStateOf(ImportState(sources = pages))
      var panels = emptyList<Bitmap>()
      ui.setContent {
        val current = rememberConversionPanels(state)
        SideEffect { panels = current }
      }
      ui.runOnIdle {
        assertEquals(listOf(posters[2], posters[0], posters[1]), panels)
        state = state.copy(phase = ImportPhase.Creating)
      }
      ui.runOnIdle {
        assertEquals(listOf(posters[2], posters[0], posters[1]), panels)
        state = ImportState(recording = true, sources = listOf(source(6, posters[4])), phase = ImportPhase.Creating)
      }
      ui.runOnIdle { assertEquals(listOf(posters[4]), panels) }
    } finally {
      posters.forEach { it.recycle() }
    }
  }

  @Volatile private var preview: PublishedPreview? = null

  @Test fun publicationKeepsOriginalDimensionsAndBothEndsWithinThumbnailBudget() {
    val files = PngFiles()
    try {
      var uri by mutableStateOf<Uri?>(null)
      ui.setContent {
        val current = rememberPublishedPreview(uri)
        SideEffect { preview = current }
      }
      fun checkPreview(width: Int, height: Int) {
        val next = raster(width, height) { _, y -> if (y < height / 2) Color.RED else Color.BLUE }
          .owned(files::write)
        ui.runOnIdle { uri = next }
        // The PNG header can arrive a frame before the sampled bitmap.
        ui.waitUntil(5000) { preview?.let { it.width == width && it.height == height && it.image != null } == true }
        val result = checkNotNull(preview)
        assertEquals(width, result.width)
        assertEquals(height, result.height)
        checkNotNull(result.image).owned { image ->
          assertTrue(image.width in 1..540)
          assertTrue(image.height in 1..1200)
          assertEquals(Color.RED, image.getPixel(0, 0))
          assertEquals(Color.BLUE, image.getPixel(0, image.height - 1))
        }
      }
      checkPreview(1200, 240)
      checkPreview(240, 2700)
      ui.runOnIdle { uri = null }
      ui.runOnIdle { assertNull(preview) }
    } finally {
      files.delete()
    }
  }
}
