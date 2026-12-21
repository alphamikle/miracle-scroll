package app.miraclescroll.ui.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.miraclescroll.R
import app.miraclescroll.util.CaptureWatermark
import app.miraclescroll.util.WatermarkProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AppIcon() {
  val context = LocalContext.current
  val image = remember(context) {
    requireNotNull(context.getDrawable(R.mipmap.ic_launcher)).toBitmap(128, 128).asImageBitmap()
  }
  Image(image, null, Modifier.size(32.dp))
}

@Composable
internal fun WatermarkPreview(profile: WatermarkProfile) {
  val context = LocalContext.current.applicationContext
  val preview by produceState<Bitmap?>(null, profile) {
    value = withContext(Dispatchers.Default) { sample(context, profile) }
  }
  Box(Modifier.fillMaxWidth().padding(bottom = 12.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
    preview?.let {
      Image(it.asImageBitmap(), stringResource(R.string.wm_preview),
        Modifier.widthIn(max = 420.dp).fillMaxWidth().aspectRatio(it.width.toFloat() / it.height)
          .clip(RoundedCornerShape(18.dp)))
    }
  }
}

/** An illustrative document with a light header and dark footer exercises both contrast paths. */
private fun sample(context: Context, profile: WatermarkProfile): Bitmap {
  val w = 1080
  val plan = CaptureWatermark.plan(w, profile)
  // Keep the controls stationary as either band changes its height.
  val h = (648 - plan.extra).coerceAtLeast(180)
  val stretch = h / 350f
  val paper = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
  try {
    val canvas = Canvas(paper)
    val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    canvas.drawColor(0xFFE3EFFF.toInt())
    brush.color = 0xFFFFBD63.toInt()
    canvas.drawCircle(830f, 120f * stretch, 59f, brush)
    canvas.save()
    canvas.scale(1f, stretch)
    fun ridge(color: Long, path: Path.() -> Unit) {
      brush.color = color.toInt()
      canvas.drawPath(Path().apply {
        path()
        lineTo(w.toFloat(), 350f)
        lineTo(0f, 350f)
        close()
      }, brush)
    }
    ridge(0xFF98B9E8) {
      moveTo(0f, 164f)
      cubicTo(205f, 176f, 390f, 0f, 644f, 129f)
      cubicTo(846f, 217f, 932f, 99f, 1080f, 111f)
    }
    ridge(0xFF487DC2) {
      moveTo(0f, 197f)
      cubicTo(245f, 91f, 448f, 288f, 690f, 191f)
      cubicTo(869f, 123f, 944f, 208f, 1080f, 156f)
    }
    ridge(0xFF152846) {
      moveTo(0f, 199f)
      cubicTo(443f, 317f, 642f, 133f, 1080f, 231f)
    }
    canvas.restore()
    canvas.translate(0f, h - 350f)
    brush.color = Color.WHITE
    canvas.drawRoundRect(42f, 250f, 454f, 270f, 10f, 10f, brush)
    brush.alpha = 110
    canvas.drawRoundRect(42f, 292f, 678f, 304f, 6f, 6f, brush)
    val out = Bitmap.createBitmap(w, h + plan.extra, Bitmap.Config.ARGB_8888)
    val result = Canvas(out)
    result.drawBitmap(paper, 0f, plan.above.toFloat(), null)
    plan.draw(context, result, h, paper, paper)
    return out
  } finally {
    paper.recycle()
  }
}
