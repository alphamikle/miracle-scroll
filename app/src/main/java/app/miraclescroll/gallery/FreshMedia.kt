package app.miraclescroll.gallery

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos

private const val FRESH_MILLIS = 180_000L

/** Apply before clip so the glow can use the existing grid gutter. [added] is epoch millis. */
fun Modifier.freshMedia(added: Long): Modifier = freshMedia(added, Dp.Unspecified)

internal fun Modifier.freshMedia(added: Long, radius: Dp): Modifier {
  if (System.currentTimeMillis() - added !in 0L until FRESH_MILLIS) return this
  return composed {
    var expired by remember(added) { mutableStateOf(false) }
    if (expired) return@composed Modifier
    var visible by remember { mutableStateOf(false) }
    var animate by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (visible) {
      LaunchedEffect(lifecycle, added) {
        val motion = coroutineContext[MotionDurationScale]
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
          val remaining = FRESH_MILLIS - (System.currentTimeMillis() - added)
          if (remaining !in 1L..FRESH_MILLIS) {
            expired = true
            return@repeatOnLifecycle
          }
          val expiry = launch {
            delay(remaining)
            expired = true
          }
          try {
            snapshotFlow { (motion?.scaleFactor ?: 1f) > 0f }.collect { animate = it }
          } finally {
            expiry.cancel()
            animate = false
          }
        }
      }
    }
    val pulse = if (visible && animate) {
      rememberInfiniteTransition(label = "Fresh media").animateFloat(
        0f, 1f, infiniteRepeatable(tween(4200, easing = LinearEasing)), label = "Sparkles"
      )
    } else null
    val dark = MaterialTheme.colorScheme.surface.luminance() < .4f
    val blue = if (dark) Color(0xff81bbff) else Color(0xff1662e1)
    val teal = if (dark) Color(0xff6ff1df) else Color(0xff008e9d)
    val violet = if (dark) Color(0xffbcabff) else Color(0xff7555df)

    Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
      .drawWithCache {
        val corner = when {
          radius != Dp.Unspecified -> radius.toPx()
          size.width < 134.dp.toPx() -> 15.dp.toPx()
          else -> 21.dp.toPx()
        }.coerceAtMost(size.minDimension / 2)
        val edge = Brush.linearGradient(listOf(teal, blue, violet))
        val star = Path().apply {
          val r = 4.dp.toPx()
          moveTo(0f, -r)
          quadraticTo(0f, 0f, r, 0f)
          quadraticTo(0f, 0f, 0f, r)
          quadraticTo(0f, 0f, -r, 0f)
          quadraticTo(0f, 0f, 0f, -r)
          close()
        }
        val haze = Stroke(8.dp.toPx())
        val glow = Stroke(5.dp.toPx())
        val rim = Stroke(1.6.dp.toPx())
        val outline = Stroke(1.35.dp.toPx())
        val corners = CornerRadius(corner)
        onDrawWithContent {
          // Recheck when an offscreen item returns before its lifecycle effect resumes.
          val age = System.currentTimeMillis() - added
          if (age !in 0L until FRESH_MILLIS) {
            drawContent()
            return@onDrawWithContent
          }
          val phase = pulse?.value
          val intensity = if (phase == null) 1f else .87f + .13f * cos(phase * 6.2831855f)
          drawRoundRect(edge, cornerRadius = corners, alpha = .10f * intensity, style = haze)
          drawRoundRect(edge, cornerRadius = corners, alpha = .22f * intensity, style = glow)
          drawContent()
          drawRoundRect(edge, cornerRadius = corners, alpha = .9f * intensity, style = rim)
          fun sparkle(x: Float, y: Float, offset: Float, color: Color) {
            val light = if (phase == null) .85f else {
              val wave = cos((phase + offset) * 6.2831855f)
              (.5f + .5f * wave).let { it * it }
            }
            translate(x, y) {
              drawPath(star, color, alpha = light, style = outline)
              drawPath(star, Color.White, alpha = light)
            }
          }
          sparkle(size.width * .33f, 1.dp.toPx(), .12f, teal)
          sparkle(size.width - 1.dp.toPx(), size.height * .54f, .58f, violet)
        }
      }
  }
}
