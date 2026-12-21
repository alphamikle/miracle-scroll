package app.miraclescroll.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

@Composable
internal fun GlassBackdrop(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
  val palette = MaterialTheme.colorScheme
  CompositionLocalProvider(LocalContentColor provides palette.onBackground) {
    Box(modifier.fillMaxSize().background(palette.background), content = content)
  }
}

@Composable
internal fun GlassPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  val palette = MaterialTheme.colorScheme
  CompositionLocalProvider(LocalContentColor provides palette.onSurface) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(palette.surface), content = content)
  }
}

@Composable
internal fun Modifier.riseIn(delay: Int = 0): Modifier {
  val fraction = remember { Animatable(0f) }
  LaunchedEffect(Unit) {
    fraction.animateTo(1f, tween(350, delayMillis = delay, easing = FastOutSlowInEasing))
  }
  return graphicsLayer {
    alpha = fraction.value
    translationY = 14.dp.toPx() * (1f - fraction.value)
  }
}
