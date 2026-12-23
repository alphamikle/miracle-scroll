package app.miraclescroll

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.miraclescroll.gallery.GalleryItem
import app.miraclescroll.gallery.PublicationNotice
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.ui.theme.NoticeHost
import app.miraclescroll.ui.theme.NoticeState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoticeTest {
  @get:Rule val ui = createComposeRule()

  private val image = GalleryItem(Uri.parse("content://test/results/1"), 1, "result.png", "",
    0, 0, 42, 1440, 108376, 0, false)

  @Test fun openAndShareTargetCurrentPublication() {
    var item by mutableStateOf(image)
    val video = image.copy(uri = Uri.parse("content://test/results/2"), video = true, duration = 65000)
    var shared: GalleryItem? = null
    var opened: GalleryItem? = null
    ui.setContent {
      MiracleScrollTheme {
        PublicationNotice(item, {}, { shared = it }, { opened = it }, {})
      }
    }
    ui.onNodeWithText("1440 × 108376 px").assertIsDisplayed()
    ui.onNode(hasContentDescription("Share") or hasText("Share")).performClick()
    ui.runOnIdle { item = video }
    ui.onNodeWithText("MP4 · 01:05").assertIsDisplayed()
    ui.onNodeWithText("Open").performClick()
    ui.runOnIdle {
      assertEquals(image, shared)
      assertEquals(video, opened)
    }
  }

  @Test fun narrowLargeTextKeepsBothActionsAndAllowsSwipeDismissal() {
    var visible by mutableStateOf(true)
    ui.setContent {
      MiracleScrollTheme {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
          Box(Modifier.width(300.dp)) {
            if (visible) PublicationNotice(image, { visible = false }, {}, {}, {})
          }
        }
      }
    }
    ui.onNodeWithText("Share").assertIsDisplayed().assertHasClickAction()
    ui.onNodeWithText("Open").assertIsDisplayed().assertHasClickAction()
    ui.onNodeWithText("Screenshot saved").performTouchInput {
      swipe(center, center.copy(y = center.y + 84.dp.toPx()))
    }
    ui.onNodeWithText("Screenshot saved").assertDoesNotExist()
  }

  @Test fun missingFileOffersRetryAndClose() {
    var retried = false
    var closed = false
    ui.setContent {
      MiracleScrollTheme {
        PublicationNotice(null, { closed = true }, { error("Unexpected share") },
          { error("Unexpected open") }, { retried = true })
      }
    }
    ui.onNodeWithText("Try again").performClick()
    ui.onNodeWithText("Close").performClick()
    ui.runOnIdle { check(retried && closed) }
  }

  @Test fun repeatedErrorOutlivesOriginalTimeout() {
    val state = NoticeState()
    ui.mainClock.autoAdvance = false
    ui.setContent {
      CompositionLocalProvider(LocalAccessibilityManager provides null) {
        MiracleScrollTheme { NoticeHost(state) {} }
      }
    }
    ui.runOnIdle { state.show(R.string.gallery_share_error) }
    ui.mainClock.advanceTimeBy(3000)
    ui.runOnIdle { state.show(R.string.gallery_share_error) }
    ui.mainClock.advanceTimeBy(2000)
    ui.onNodeWithText("Could not share the selection.").assertIsDisplayed()
    ui.mainClock.advanceTimeBy(3000)
    ui.onNodeWithText("Could not share the selection.").assertDoesNotExist()
  }
}
