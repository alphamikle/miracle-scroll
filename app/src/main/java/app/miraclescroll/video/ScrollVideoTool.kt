package app.miraclescroll.video

import android.app.Activity
import android.content.Context
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.miraclescroll.R
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.gallery.GalleryActivity
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.ui.theme.GlassPanel
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScrollVideoActivity : ComponentActivity() {
  private val model by viewModels<ScrollVideoModel>()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val sharing = intent.action == VideoActions.SHARE
    if (sharing && intent.data == null) return finish()
    enableEdgeToEdge()
    setContent {
      MiracleScrollTheme(dynamicColor = false) {
        VideoScreen(this, model, intent.data, sharing)
      }
    }
    // Deliver once, even if the activity rotated or was in the background during encoding.
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        model.export.collect { result ->
          when (result) {
            is VideoExport.Saved -> if (model.consume(result)) {
              startActivity(GalleryActivity.published(this@ScrollVideoActivity, result.uri))
              finish()
            }
            is VideoExport.Share -> if (model.consume(result)) {
              val file = result.movie
              if (file != null && !PremiumManager.access.canExportVideo) {
                file.delete()
                VideoActions.allowVideo(this@ScrollVideoActivity, userTap = false)
              } else {
                try {
                  startActivity(VideoActions.chooser(result.uri, if (file == null) "image/png" else "video/mp4"))
                  if (file != null) VideoActions.expire(file)
                  val source = intent.data
                  if (source != null && VideoActions.isPrivateCapture(this@ScrollVideoActivity, source)) {
                    // Chooser cancellation is indistinguishable from some successful sends.
                    // Preserve the only copy and let the user save or close explicitly.
                    if (file == null) VideoActions.extendCaptureAccess(this@ScrollVideoActivity, source)
                  } else finish()
                } catch (_: RuntimeException) {
                  file?.delete()
                  model.shareFailed()
                }
              }
            }
            VideoExport.Locked -> if (model.consume(result) && sharing) {
              VideoActions.allowVideo(this@ScrollVideoActivity, userTap = false)
            }
            else -> Unit
          }
        }
      }
    }
  }
}

private fun Context.screenFrame(): FrameSize {
  val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
  return FrameSize(bounds.width(), bounds.height())
}

@Composable
private fun VideoScreen(
  host: ScrollVideoActivity, model: ScrollVideoModel, initial: Uri?, sharing: Boolean
) {
  var uri by rememberSaveable { mutableStateOf(initial) }
  val entitled by model.premium.collectAsStateWithLifecycle()
  val premium = AccessPolicy(entitled).canExportVideo
  val picker = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
    if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let { chosen ->
      if (VideoActions.allowVideo(host, userTap = false)) {
        model.reset()
        uri = chosen
      }
    }
  }
  val pick = {
    if (VideoActions.allowVideo(host)) picker.launch(GalleryActivity.pickScreenshot(host))
  }
  val state by model.export.collectAsStateWithLifecycle()
  val busy = state.busy
  val capture = initial?.takeIf { sharing && VideoActions.isPrivateCapture(host, it) }
  var confirmClose by rememberSaveable { mutableStateOf(false) }
  val close = {
    if (model.export.value.busy) model.cancel()
    else if (capture != null) confirmClose = true
    else host.finish()
  }
  BackHandler(enabled = busy || capture != null, onBack = close)
  if (capture != null) {
    DisposableEffect(capture) {
      val release = VideoActions.retainCapture(capture)
      onDispose { release() }
    }
    if (confirmClose && !busy) {
      AlertDialog(
        onDismissRequest = { confirmClose = false },
        title = { Text(stringResource(R.string.video_unsaved_title)) },
        text = { Text(stringResource(R.string.video_unsaved_hint)) },
        confirmButton = {
          TextButton(onClick = { confirmClose = false; model.saveImage(capture) }) {
            Text(stringResource(R.string.video_save_image))
          }
        },
        dismissButton = {
          TextButton(onClick = host::finish) { Text(stringResource(R.string.video_discard)) }
        }
      )
    }
  }
  LaunchedEffect(premium) {
    if (!premium && !sharing) VideoActions.allowVideo(host, userTap = false)
  }
  val view = LocalView.current
  DisposableEffect(view, busy) {
    val old = view.keepScreenOn
    view.keepScreenOn = busy
    onDispose { view.keepScreenOn = old }
  }
  GlassBackdrop {
    Column(
      Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = close, enabled = !busy) {
          Icon(Icons.Outlined.Close, stringResource(R.string.video_close))
        }
        Text(stringResource(if (sharing) R.string.video_share_title else R.string.video_create),
          style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        if (!sharing && uri != null && premium) {
          IconButton(onClick = pick, enabled = !busy) {
            Icon(Icons.Outlined.AddPhotoAlternate, stringResource(R.string.video_pick))
          }
        }
      }
      when {
        sharing -> ShareOptions(
          premium, state, model::cancel,
          original = { model.shareOriginal(requireNotNull(initial)) },
          save = capture?.let { source -> { model.saveImage(source) } },
          video = {
            if (VideoActions.allowVideo(host)) model.shareVideo(requireNotNull(initial), host.screenFrame())
          }
        )
        !premium || uri == null -> VideoLanding(premium, pick)
        else -> VideoSettings(requireNotNull(uri), state, model, pick, host)
      }
    }
  }
}

@Composable
private fun VideoSettings(uri: Uri, export: VideoExport, model: ScrollVideoModel, pick: () -> Unit, host: ScrollVideoActivity) {
  val context = LocalContext.current
  val resolver = context.applicationContext.contentResolver
  val phone = remember(context) { context.screenFrame().portrait() }
  val ratios = remember(phone) {
    listOf(phone, FrameSize(9, 16), FrameSize(9, 20), FrameSize(4, 5), FrameSize(1, 1)).distinctBy { it.ratio }
  }
  var ratioIndex by rememberSaveable { mutableIntStateOf(0) }
  val ratio = ratios.getOrElse(ratioIndex) { phone }
  var pace by rememberSaveable { mutableIntStateOf(4) }
  val busy = export is VideoExport.Running || export == VideoExport.Cancelling
  val source = key(uri) {
    produceState<Result<VideoSource>?>(null) {
      value = withContext(Dispatchers.IO) {
        load {
          VideoActions.checkSource(context.applicationContext, uri, sharing = false)
          VideoSource.read(resolver, uri)
        }
      }
    }.value
  }
  val encoder = key(ratio) {
    produceState<Result<VideoEncoder>?>(null) {
      value = withContext(Dispatchers.IO) { load { ScrollVideoExporter.encoderFor(ratio) } }
    }.value
  }
  val image = source?.getOrNull()
  val codec = encoder?.getOrNull()
  val plan = remember(image, codec, pace) {
    if (image == null || codec == null) null else ScrollPlan(image.size, codec.size, pace)
  }
  Column(
    Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 18.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
      val previewHeight = (maxHeight * .55f).coerceIn(190.dp, 460.dp)
      Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        when {
          source == null || encoder == null -> CircularProgressIndicator()
          image == null -> {
            Text(stringResource(R.string.video_image_error))
            OutlinedButton(onClick = pick, enabled = !busy) { Text(stringResource(R.string.video_pick)) }
          }
          plan == null -> Text(stringResource(R.string.video_format_error))
          else -> {
            VideoPreview(image, plan, previewHeight, export)
            if (plan.distance == 0.0) Text(stringResource(R.string.video_short), style = MaterialTheme.typography.bodyMedium)
          }
        }
        GlassPanel {
          Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.video_ratio), style = MaterialTheme.typography.titleSmall)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              ratios.forEachIndexed { index, item ->
                FilterChip(
                  selected = ratio == item, onClick = { ratioIndex = index; model.reset() }, enabled = !busy,
                  label = { Text(if (index == 0) stringResource(R.string.video_device, item.ratio) else item.ratio) }
                )
              }
            }
            if (plan != null && plan.distance > 0.0) {
              Spacer(Modifier.height(8.dp))
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.video_speed), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.video_pace, pace), color = MaterialTheme.colorScheme.primary,
                  style = MaterialTheme.typography.labelLarge)
              }
              val speed = stringResource(R.string.video_speed)
              Slider(
                value = 10f - pace, onValueChange = { pace = 10 - it.roundToInt() },
                modifier = Modifier.semantics { contentDescription = speed },
                valueRange = 0f..9f, steps = 8, enabled = !busy
              )
            }
          }
        }
        if (export == VideoExport.Failed) {
          Text(stringResource(R.string.video_error), color = MaterialTheme.colorScheme.error)
        }
      }
    }
    if (busy) {
      EncodingProgress(export, model::cancel)
    } else {
      Button(onClick = {
        if (image != null && codec != null && VideoActions.allowVideo(host)) model.create(image, codec, pace)
      }, enabled = plan != null, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).heightIn(min = 52.dp)) {
        Icon(Icons.Outlined.VideoFile, null)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.video_save))
      }
    }
  }
}

private inline fun <T> load(block: () -> T): Result<T> = try {
  Result.success(block())
} catch (e: CancellationException) {
  throw e
} catch (e: Exception) {
  Result.failure(e)
} catch (e: OutOfMemoryError) {
  Result.failure(e)
}

@Composable
private fun VideoPreview(
  image: VideoSource, plan: ScrollPlan, height: androidx.compose.ui.unit.Dp, export: VideoExport
) {
  var playing by remember(image, plan) { mutableStateOf(false) }
  var progress by remember(image, plan.frame) { mutableFloatStateOf(0f) }
  val running = (export as? VideoExport.Running)?.progress
  val busy = running != null || export == VideoExport.Cancelling
  LaunchedEffect(playing, busy) {
    if (busy) playing = false
    if (playing) {
      val start = withFrameNanos { it }
      val initial = progress
      val duration = plan.timestampNs(plan.frameCount - 1)
      while (progress < 1f) {
        progress = withFrameNanos { now -> (initial + (now - start).toFloat() / duration).coerceAtMost(1f) }
      }
      playing = false
    }
  }
  val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
  val rect = remember { RectF() }
  Canvas(
    Modifier.height(height).aspectRatio(plan.frame.width.toFloat() / plan.frame.height)
      .clip(RoundedCornerShape(12.dp)).background(Color.Black)
  ) {
    val scale = size.width / plan.frame.width
    val drawn = plan.scaledHeight.toFloat() * scale
    val y = if (plan.distance == 0.0) (size.height - drawn) / 2
      else -plan.distance.toFloat() * scale * (running ?: progress)
    rect.set(0f, y, size.width, y + drawn)
    drawContext.canvas.nativeCanvas.drawBitmap(image.preview, null, rect, paint)
  }
  val duration = (plan.durationMs / 1000.0).roundToInt()
  val time = String.format(Locale.ROOT, "%d:%02d", duration / 60, duration % 60)
  Text(stringResource(R.string.video_format, plan.frame.width, plan.frame.height, time),
    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
  if (plan.distance > 0.0) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      FilledTonalIconButton(
        onClick = {
          if (progress >= 1f) progress = 0f
          playing = !playing
        }, enabled = !busy
      ) {
        if (playing) Icon(Icons.Outlined.Pause, stringResource(R.string.video_pause))
        else Icon(Icons.Outlined.PlayArrow, stringResource(R.string.video_play))
      }
      Spacer(Modifier.width(10.dp))
      val seek = stringResource(R.string.video_seek)
      Slider(
        value = running ?: progress, onValueChange = { playing = false; progress = it },
        modifier = Modifier.weight(1f).semantics { contentDescription = seek }, enabled = !busy
      )
    }
  }
}
