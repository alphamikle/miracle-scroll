package app.miraclescroll.importflow

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Screenshot
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val lilac = Color(0xffc6b1ff)
private val shine = Path().apply {
  moveTo(0f, -1f)
  quadraticTo(.09f, -.08f, .78f, 0f)
  quadraticTo(.09f, .08f, 0f, 1f)
  quadraticTo(-.09f, .08f, -.78f, 0f)
  quadraticTo(-.09f, -.08f, 0f, -1f)
  close()
}
private val haze = Brush.radialGradient(listOf(MoonMint.copy(.85f), Color.Transparent), Offset.Zero, 3f)
private val thread = Brush.horizontalGradient(listOf(Color.Transparent, MoonMint, Color.White, MoonMint, Color.Transparent))

private fun DrawScope.glint(at: Offset, radius: Float, strength: Float = 1f) {
  if (radius <= 0f) return
  withTransform({
    translate(at.x, at.y)
    scale(radius, radius, Offset.Zero)
  }) {
    drawCircle(haze, 3f, Offset.Zero, alpha = strength)
    drawPath(shine, Color.White, alpha = strength)
  }
}

private fun DrawScope.seam(y: Float, phase: Float, alpha: Float = 1f) {
  val start = Offset(0f, y)
  val end = Offset(size.width, y)
  drawLine(thread, start, end, 10.dp.toPx(), alpha = .25f * alpha)
  drawLine(thread, start, end, 2.dp.toPx(), alpha = alpha)
  glint(Offset(size.width * phase, y), 14.dp.toPx() * alpha)
}

private fun eased(value: Float): Float {
  val t = value.coerceIn(0f, 1f)
  return t * t * (3f - 2f * t)
}

@Composable
internal fun ConversionStage(
  modifier: Modifier, panels: List<Bitmap>, preview: PublishedPreview?, progress: Float,
  reduced: Boolean, elapsed: LongState, age: LongState
) {
  val result = preview?.image
  fun join() = eased(age.longValue.toFloat() / if (reduced) FADE_MS else JOIN_MS)
  BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
    val width = minOf(maxWidth * .46f, maxHeight * .44f, 280.dp)
    val height = minOf(width * 1.4f, maxHeight * .53f)
    val panelShape = RoundedCornerShape(14.dp)
    Box(Modifier.matchParentSize().background(Brush.radialGradient(
      listOf(MoonMint.copy(.24f), Color.Transparent))))
    val count = panels.size.coerceIn(1, 3)
    val front = (count - 1) / 2
    // Draw the center panel last so that the advancing seam stays visible.
    for (i in (0 until count).sortedByDescending { kotlin.math.abs(it - front) }) {
      val index = i - (count - 1) * .5f
      val panel = panels.getOrNull(i)
      Box(contentAlignment = Alignment.Center,
        modifier = Modifier.size(width, height).graphicsLayer {
          val seconds = elapsed.longValue * .001f
          val entrance = if (reduced) 1f else eased(seconds / .38f)
          val wave = if (reduced) 0f else sin(seconds * 2.4f)
          val align = if (reduced) 0f else join()
          val spread = (1f - progress * .55f) * (1f - align)
          alpha = if (result == null) 1f else 1f - (join() * if (reduced) 1f else 2.4f).coerceAtMost(1f)
          rotationZ = if (reduced) 0f else index * (10f + wave) * spread
          translationX = if (reduced) 0f else index * size.width * .35f * spread
          translationY = index * size.height * (.32f + align * .14f) * entrance + wave * 4.dp.toPx()
          scaleX = .84f + .16f * entrance
          scaleY = scaleX
          shadowElevation = 12.dp.toPx()
          shape = panelShape
          clip = true
        }.border(1.5.dp, Color.White.copy(.8f), panelShape).drawWithContent {
          drawContent()
          if (!reduced && i == front && progress < 1f) {
            val sweep = .5f - .44f * cos(elapsed.longValue * .003f)
            seam(size.height * (.06f + .88f * progress), sweep)
          }
        }) {
        if (panel != null) {
          Image(remember(panel) { panel.asImageBitmap() }, null, Modifier.matchParentSize(),
            contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
        } else {
          // A manual selection may have removed every sampled page.
          Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(lilac.copy(.4f), MoonInk))))
          Icon(Icons.Outlined.Screenshot, null, Modifier.size(48.dp), tint = MoonMint)
        }
      }
    }
    if (result != null) {
      val image = remember(result) { result.asImageBitmap() }
      val fit = minOf(maxWidth * .70f / preview.width, maxHeight * .83f / preview.height)
      val w = maxOf(1.dp, fit * preview.width)
      val h = maxOf(1.dp, fit * preview.height)
      val outline = RoundedCornerShape(minOf(10.dp, w * .08f))
      // Clip three views of one sampled bitmap. No full document or sliced copies.
      Box(Modifier.size(w, h).testTag("conversion_result")) {
        val slices = if (reduced) 1 else 3
        repeat(slices) { i ->
          Image(image, null, contentScale = ContentScale.FillBounds,
            modifier = Modifier.matchParentSize().graphicsLayer {
              val gap = if (reduced) 0f else (i - 1f) * (1f - join())
              translationX = size.width * gap * .45f
              translationY = size.height * gap * .12f
              alpha = (join() * if (reduced) 1f else 3f).coerceAtMost(1f)
              shape = outline
              clip = true
            }.drawWithContent {
              val band = size.height / slices
              clipRect(top = i * band, bottom = (i + 1) * band + 1f) { this@drawWithContent.drawContent() }
            })
        }
        if (!reduced) Canvas(Modifier.matchParentSize()) {
          val phase = (age.longValue - 340L) / 610f
          if (phase in 0f..1f) {
            val pulse = sin(PI.toFloat() * phase).coerceAtLeast(0f)
            seam(size.height / 3f, phase, pulse)
            seam(size.height * 2f / 3f, 1f - phase, pulse)
          }
        }
      }
    }
    if (!reduced) Canvas(Modifier.matchParentSize()) {
      val radius = size.minDimension * .425f
      val align = join()
      if (align < 1f) {
        val turn = elapsed.longValue * .00265f + progress * 1.4f
        for (direction in listOf(-1f, 1f)) {
          fun point(angle: Float): Offset {
            val x = cos(angle)
            val y = .30f * sin(angle) - .21f * x + .34f * sin(elapsed.longValue * .00165f)
            return center + Offset(x * (1f - align) + .37f * align, y * (1f - align)) * (radius * direction)
          }
          var tip = point(turn - 2.35f)
          for (step in 1..24) {
            val t = step / 24f
            val angle = turn - (1f - t) * 2.35f
            val next = point(angle)
            val opacity = (.12f + .88f * (direction * sin(angle)).coerceAtLeast(0f)) * t
            drawLine(if (direction > 0) MoonMint else lilac, tip, next, 2.dp.toPx() * t,
              cap = StrokeCap.Round, alpha = opacity)
            if (step % 5 == 0) glint(next, 3.dp.toPx() * t, opacity)
            tip = next
          }
          glint(tip, 9.dp.toPx())
        }
      }
      val burst = (age.longValue - 360L) / 950f
      if (burst > 0f && burst < 1f) {
        val pulse = sin(PI.toFloat() * burst)
        val travel = 1f - (1f - burst) * (1f - burst) * (1f - burst)
        repeat(36) { i ->
          val angle = i * 2.39996f
          val distance = (.5f + (i * .32472f % 1f) * .5f) * travel
          val point = Offset(cos(angle) * (.26f + distance), sin(angle) * (.44f + distance))
          glint(center + point * radius, (if (i % 4 == 0) 8 else 3).dp.toPx() * pulse, pulse)
        }
      }
    }
  }
}
