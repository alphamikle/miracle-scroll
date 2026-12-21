package app.miraclescroll.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.miraclescroll.R

@Composable
internal fun CaptureArtwork(modifier: Modifier) {
  val entry = remember { Animatable(0f) }
  LaunchedEffect(Unit) { entry.animateTo(1f, tween(480, 60, FastOutSlowInEasing)) }
  Box(modifier, contentAlignment = Alignment.Center) {
    Image(painterResource(R.drawable.miracle_mark), null,
      Modifier.fillMaxSize(.76f).graphicsLayer {
        rotationZ = -8f + 16f * entry.value
        scaleX = .82f + .18f * entry.value
        scaleY = scaleX
      }.shadow(7.dp, RoundedCornerShape(24), clip = true))
  }
}
