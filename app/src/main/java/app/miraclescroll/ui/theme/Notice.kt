package app.miraclescroll.ui.theme

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Keep messages scoped to their screen. Repeating the same message restarts its timeout. */
internal class NoticeState {
  class Message(@StringRes val text: Int)
  var current by mutableStateOf<Message?>(null)
    private set

  fun show(@StringRes text: Int) { current = Message(text) }
  fun dismiss(message: Message) {
    if (current === message) current = null
  }
}

internal val LocalNotices = staticCompositionLocalOf<NoticeState> { error("Missing notice host") }

@Composable
internal fun NoticeHost(state: NoticeState, content: @Composable () -> Unit) {
  CompositionLocalProvider(LocalNotices provides state) {
    Box(Modifier.fillMaxSize()) {
      content()
      val message = state.current
      if (message != null) {
        val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
          4000L, containsIcons = true, containsText = true) ?: 4000L
        LaunchedEffect(message, timeout) {
          delay(timeout)
          state.dismiss(message)
        }
        NoticePanel(onDismiss = { state.dismiss(message) }) {
          Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(message.text), style = MaterialTheme.typography.bodyMedium)
          }
        }
      }
    }
  }
}

@Composable
internal fun NoticePanel(onDismiss: () -> Unit, content: @Composable () -> Unit) {
  val dismissNotice by rememberUpdatedState(onDismiss)
  var distance by remember { mutableFloatStateOf(0f) }
  val offset by animateFloatAsState(distance, if (distance == 0f) tween(160) else snap(), label = "Notice drag")
  val scroll = rememberScrollState()
  val overflowing = scroll.maxValue > 0
  Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
    contentAlignment = Alignment.BottomCenter) {
    Surface(
      modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth().riseIn()
        .graphicsLayer { translationY = offset }
        .semantics {
          liveRegion = LiveRegionMode.Polite
          dismiss { dismissNotice(); true }
        }
        .pointerInput(overflowing) {
          if (overflowing) return@pointerInput
          detectVerticalDragGestures(
            onDragCancel = { distance = 0f },
            onDragEnd = {
              if (distance > 32.dp.toPx()) dismissNotice()
              distance = 0f
            }
          ) { _, dy -> distance = (distance + dy).coerceAtLeast(0f) }
        },
      shape = RoundedCornerShape(22.dp),
      color = MaterialTheme.colorScheme.surface,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      shadowElevation = 4.dp
    ) {
      Box(Modifier.verticalScroll(scroll, enabled = overflowing)) { content() }
    }
  }
}
