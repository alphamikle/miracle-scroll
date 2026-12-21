package app.miraclescroll.ui.home

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment

/** Keep the trigger stationary while the contents unfold from its lower edge. */
@Composable
internal fun Disclosure(visible: Boolean, content: @Composable () -> Unit) {
  AnimatedVisibility(
    visible,
    enter = expandVertically(tween(220), expandFrom = Alignment.Top) +
      fadeIn(tween(160, delayMillis = 45)) + slideInVertically(tween(220)) { -it / 18 },
    exit = shrinkVertically(tween(170), shrinkTowards = Alignment.Top) +
      fadeOut(tween(120)) + slideOutVertically(tween(170)) { -it / 18 }
  ) { content() }
}
