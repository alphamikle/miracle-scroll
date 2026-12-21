package app.miraclescroll.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.miraclescroll.R

/** A single, short reveal. The trail stays behind the content, even at large font scales. */
@Composable
internal fun Moonrise(
  modifier: Modifier = Modifier,
  centered: Boolean = false,
  content: @Composable BoxScope.() -> Unit
) {
  val travel = remember { Animatable(0f) }
  LaunchedEffect(Unit) { travel.animateTo(1f, tween(1350, easing = LinearOutSlowInEasing)) }
  val ink = Color(0xff05092b)
  val star = remember {
    Path().apply {
      moveTo(0f,-1f)
      quadraticTo(.09f,-.08f,.78f,0f)
      quadraticTo(.09f,.08f,0f,1f)
      quadraticTo(-.09f,.08f,-.78f,0f)
      quadraticTo(-.09f,-.08f,0f,-1f)
      close()
    }
  }
  Box(modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(ink)) {
    Image(painterResource(R.drawable.miracle_moonrise), null, Modifier.matchParentSize(),
      alignment = if (centered) Alignment.CenterEnd else Alignment.BottomEnd, contentScale = ContentScale.Crop)
    Box(Modifier.matchParentSize().background(
      if (centered) Brush.verticalGradient(listOf(ink.copy(.04f), ink.copy(.3f), ink.copy(.92f)))
      else Brush.horizontalGradient(listOf(ink.copy(.88f), ink.copy(.55f), ink.copy(.08f)))
    ))
    Canvas(Modifier.matchParentSize()) {
      val w = size.width
      val h = size.height
      val arc = Path().apply {
        if (centered) {
          // Follow the emblem, independent of the height of the text below it.
          val unit = 1.dp.toPx()
          moveTo(0f, unit * 78f)
          cubicTo(w * .45f, unit * 84f, w * .71f, unit * 54f, w, unit * 20f)
        } else {
          moveTo(w * .12f, h * .96f)
          cubicTo(w * .55f, h * .96f, w * .60f, h * .57f, w * 1.04f, h * .44f)
        }
      }
      val measure = PathMeasure().apply { setPath(arc, false) }
      val t = travel.value
      val trail = Path()
      measure.getSegment(0f, measure.length * t, trail)
      val light = Color(0xffbffff6)
      drawPath(trail, Brush.horizontalGradient(listOf(Color.Transparent, light.copy(.7f), Color.White.copy(.15f))), style = Stroke(.8.dp.toPx()))
      fun glint(p: Offset, radius: Float) {
        drawCircle(Brush.radialGradient(listOf(light.copy(.46f), Color.Transparent), p, radius*2), radius*2, p)
        translate(p.x, p.y) {
          withTransform({ scale(radius, radius, Offset.Zero) }) {
            drawPath(star, Color.White)
          }
        }
      }
      for (u in (if (centered) listOf(.21f, .29f, .72f, .79f) else listOf(.32f, .49f, .56f, .86f))) {
        if (t >= u) glint(measure.getPosition(measure.length * u), (if (u == .56f || u == .72f) 7 else 3).dp.toPx())
      }
      if (t < 1f) glint(measure.getPosition(measure.length * t), 8.dp.toPx())
    }
    content()
  }
}
