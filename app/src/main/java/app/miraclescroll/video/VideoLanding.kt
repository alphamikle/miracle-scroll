package app.miraclescroll.video

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.ui.theme.GlassPanel

@Composable
internal fun VideoLanding(premium: Boolean, pick: () -> Unit) {
  Column(
    Modifier.widthIn(max = 460.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    ScrollExample()
    Text(stringResource(R.string.video_example_title),
      style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    Text(stringResource(if (premium) R.string.video_example_hint else R.string.video_premium_message),
      style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center)
    Button(onClick = pick, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
      Icon(if (premium) Icons.Outlined.PhotoLibrary else Icons.Outlined.Lock, null)
      Spacer(Modifier.width(10.dp))
      Text(stringResource(if (premium) R.string.video_choose else R.string.video_create))
    }
  }
}

/** A short, illustrative scroll. No user image is loaded before selection. */
@Composable
private fun ScrollExample() {
  val colors = MaterialTheme.colorScheme
  val position = remember { Animatable(0f) }
  LaunchedEffect(position) {
    position.animateTo(1f, tween(4600, delayMillis = 350, easing = LinearEasing))
  }
  Box(Modifier.fillMaxWidth().height(226.dp).clip(RoundedCornerShape(30.dp))
    .background(colors.primaryContainer), contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(112.dp, 198.dp).clip(RoundedCornerShape(18.dp)).background(colors.surface)) {
      val w = size.width
      val p = position.value
      translate(left = .1f * w, top = (.12f - p * 1.95f) * w) {
        repeat(5) { i ->
          translate(top = i * w * .75f) {
            val accent = if (i % 2 == 0) colors.primary else colors.secondary
            drawRoundRect(accent.copy(.15f), size = Size(.8f * w, .36f * w), cornerRadius = CornerRadius(w * .07f))
            drawCircle(accent, w * .09f, Offset((.18f + i * .1f) * w, w * .18f))
            for (line in 0..2) {
              val y = (.45f + line * .08f) * w
              val length = if (line == 2) .45f else .77f
              drawLine(colors.onSurface.copy(if (line == 0) .62f else .22f),
                Offset(.02f * w, y), Offset(length * w, y), .035f * w, StrokeCap.Round)
            }
          }
        }
      }
      drawRoundRect(colors.primary, Offset(w * .94f, (.1f + p * 1.27f) * w),
        Size(.025f * w, .3f * w), CornerRadius(.02f * w))
    }
    Box(Modifier.offset(x = 58.dp, y = 49.dp).size(52.dp)
      .background(colors.primary, androidx.compose.foundation.shape.CircleShape),
      contentAlignment = Alignment.Center) {
      Icon(Icons.Outlined.PlayArrow, null, Modifier.size(32.dp), tint = colors.onPrimary)
    }
  }
}

@Composable
internal fun ShareOptions(
  premium: Boolean, state: VideoExport, cancel: () -> Unit, original: () -> Unit,
  save: (() -> Unit)?, video: () -> Unit
) {
  Column(Modifier.widthIn(max = 520.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally) {
    if (state.busy) {
      EncodingProgress(state, cancel)
    } else {
      if (state == VideoExport.Failed || state == VideoExport.SaveFailed) {
        val message = if (state == VideoExport.SaveFailed) R.string.video_save_image_error else R.string.video_share_error
        Text(stringResource(message), color = MaterialTheme.colorScheme.error)
      }
      GlassPanel {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Button(onClick = original, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Icon(Icons.Outlined.Image, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.video_share_original))
          }
          Text(stringResource(R.string.video_original_hint), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
          Spacer(Modifier.height(8.dp))
          FilledTonalButton(onClick = video, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Icon(if (premium) Icons.Outlined.VideoFile else Icons.Outlined.Lock, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.video_share_as_video))
          }
          Text(stringResource(R.string.video_temporary_hint), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
          if (save != null) {
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            OutlinedButton(onClick = save, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
              Icon(Icons.Outlined.Save, null)
              Spacer(Modifier.width(8.dp))
              Text(stringResource(R.string.video_save_image))
            }
            Text(stringResource(R.string.video_unsaved_hint), style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
    }
  }
}

@Composable
internal fun EncodingProgress(export: VideoExport, cancel: () -> Unit) {
  val running = export as? VideoExport.Running
  if (export == VideoExport.SavingImage) {
    Text(stringResource(R.string.video_saving_image))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
  } else if (running?.original == true) {
    CircularProgressIndicator()
  } else if (running != null) {
    Text(stringResource(R.string.video_encoding, (running.progress * 100).toInt()))
    LinearProgressIndicator(progress = { running.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
  }
  TextButton(onClick = cancel, enabled = export != VideoExport.Cancelling) {
    Text(stringResource(if (export == VideoExport.Cancelling) R.string.video_cancelling else R.string.video_cancel))
  }
}
