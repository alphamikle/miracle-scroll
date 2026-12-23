package app.miraclescroll

import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import app.miraclescroll.importflow.*
import app.miraclescroll.ui.theme.MiracleScrollTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ConversionSceneTest {
  @get:Rule val ui = createComposeRule()

  private val selection = ImportState(sources = List(3) { ImportSource(Uri.parse("content://test/page/$it")) })
  private val state = MutableStateFlow(selection)
  private val attempt = ImportAttempt(state)
  private val cancel = testApp.getString(android.R.string.cancel)
  private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
  private var opened = 0

  // Keep the result available for explicit interaction even on slow devices.
  private val accessibility = object : AccessibilityManager {
    override fun calculateRecommendedTimeoutMillis(
      originalTimeoutMillis: Long, containsIcons: Boolean, containsText: Boolean, containsControls: Boolean
    ) = if (containsControls) 60_000L else originalTimeoutMillis
  }

  private fun start(input: ImportState) {
    state.value = input.copy(phase = ImportPhase.Creating, progress = .40f, attempt = attempt)
    ui.setContent {
      MiracleScrollTheme(dynamicColor = false) {
        CompositionLocalProvider(LocalAccessibilityManager provides accessibility) {
          val current = state.collectAsState().value
          if (current.busy) ConversionScene(current, cancel = { attempt.cancel() }, open = { opened++ })
        }
      }
    }
  }

  @Test fun screenshotCancelRestoresSelectionAndRejectsLateSuccess() {
    start(selection)
    ui.onNodeWithText("Screenshots · 3").assertIsDisplayed()
    ui.onNodeWithText("Matching edges").assert(polite)
    ui.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(.40f, 0f..1f))).assertExists()
    ui.onNodeWithText("Open").assertDoesNotExist()
    ui.onNodeWithText(cancel).assertIsEnabled().performClick()
    ui.runOnIdle {
      attempt.finish(selection.copy(phase = ImportPhase.Saved, published = Uri.parse("content://test/late")))
      assertEquals(selection, state.value)
      assertEquals(0, opened)
    }
    ui.onNodeWithTag("conversion_scene").assertDoesNotExist()
    ui.onNodeWithText("Saved to gallery").assertDoesNotExist()
  }

  @Test fun aMissingThumbnailDoesNotBlockOpeningAPublishedScreenshot() {
    val files = PngFiles()
    val result = try {
      raster(32, 64, ::texture).owned(files::write)
    } finally {
      files.delete()
    }
    start(selection)
    ui.onNodeWithTag("conversion_scene").assertIsDisplayed()
    ui.runOnIdle {
      attempt.beginCommit()
      attempt.finish(selection.copy(phase = ImportPhase.Saved, published = result))
    }
    ui.onNodeWithText("Saved to gallery").assert(polite)
    ui.onNodeWithTag("conversion_result").assertDoesNotExist()
    ui.onNodeWithText("Open").assertIsEnabled()
    ui.onNodeWithTag("conversion_scene").performTouchInput { click(center) }
    ui.runOnIdle { assertEquals(1, opened) }
  }

  @Test fun recordingCommitDisablesCancellationAndOnlyPublicationAllowsOpening() {
    val recording = ImportState(recording = true,
      sources = listOf(ImportSource(Uri.parse("content://test/video"), durationMs = 3000)))
    val files = PngFiles()
    try {
      val result = raster(120, 420, ::texture).owned(files::write)
      start(recording)
      ui.onNodeWithText("Screen recording").assertIsDisplayed()
      ui.onNodeWithText("Following the scroll").assert(polite)
      ui.onNodeWithText(cancel).assertIsEnabled()
      ui.runOnIdle { attempt.beginCommit() }
      ui.onNodeWithText("Finishing touches").assert(polite)
      ui.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(.99f, 0f..1f))).assertExists()
      ui.onNodeWithText(cancel).assertDoesNotExist()
      ui.onNodeWithText("Open").assertDoesNotExist()
      ui.onNodeWithText("Saved to gallery").assertDoesNotExist()
      ui.runOnIdle {
        assertFalse(attempt.cancel())
        attempt.finish(recording.copy(phase = ImportPhase.Saved, published = result))
      }
      ui.onNodeWithText("Saved to gallery").assert(polite)
      ui.onNodeWithText(cancel).assertDoesNotExist()
      ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
      ui.waitUntil(5000) { ui.onAllNodesWithTag("conversion_result").fetchSemanticsNodes().isNotEmpty() }
      ui.onNodeWithText("120 × 420 px").assertExists()
      ui.runOnIdle { assertEquals(0, opened) }
      ui.onNodeWithText("Open").assertIsEnabled().performClick()
      ui.onNodeWithTag("conversion_scene").performTouchInput { click(center) }
      ui.runOnIdle { assertEquals(1, opened) }
    } finally {
      files.delete()
    }
  }
}
