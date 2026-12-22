package app.miraclescroll.importflow

import android.content.Intent
import android.net.Uri
import app.miraclescroll.billing.CommunityActivity
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import app.miraclescroll.R
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.ui.theme.GlassPanel
import app.miraclescroll.ui.theme.riseIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun ImportScreen(model: ImportModel, pick: () -> Unit, close: () -> Unit) {
  val state = model.state.collectAsStateWithLifecycle().value
  val view = LocalView.current
  val exit = {
    if (model.requestClose()) close()
  }
  BackHandler(onBack = exit)
  DisposableEffect(view, state.busy) {
    val old = view.keepScreenOn
    if (state.busy) view.keepScreenOn = true
    onDispose { view.keepScreenOn = old }
  }
  GlassBackdrop {
    BoxWithConstraints(
      Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
      contentAlignment = Alignment.TopCenter
    ) {
      val compact = maxHeight < 360.dp * LocalDensity.current.fontScale
      Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
        val grid = rememberLazyGridState()
        if (!compact) Header(state.recording, exit)
        if (state.busy) {
          Progress(state, model::cancel, compact, exit)
        } else {
          val selected = state.sources.isNotEmpty()
          LazyVerticalGrid(
            columns = GridCells.Adaptive(142.dp),
            state = grid,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp,
              if (selected) Alignment.Top else Alignment.CenterVertically)
          ) {
            if (compact) item(span = { GridItemSpan(maxLineSpan) }) { Header(state.recording, exit) }
            if (!selected) {
              item(span = { GridItemSpan(maxLineSpan) }) { EmptyTool(state.recording, pick) }
            } else if (state.recording) {
              item(span = { GridItemSpan(maxLineSpan) }) {
                key(state.sources.single().uri) { Recording(state.sources.single(), pick) }
              }
            } else {
              item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                  Text(stringResource(R.string.import_count, state.sources.size),
                    style = MaterialTheme.typography.titleMedium)
                  val gap = state.order?.gap
                  if (gap != null) {
                    Text(stringResource(R.string.import_gap, gap, gap + 1),
                      color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                  } else Hint(stringResource(when {
                    state.sources.size < 2 -> R.string.import_more
                    state.manual -> R.string.import_manual_order
                    state.order == null -> R.string.import_uncertain_order
                    else -> R.string.import_order
                  }))
                  OutlinedButton(onClick = pick, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Icon(Icons.Outlined.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.import_add))
                  }
                }
              }
              itemsIndexed(state.sources, key = { _, source -> source.uri.toString() }) { index, source ->
                FrameTile(source.uri, index, state.sources.lastIndex, model::change)
              }
            }
            if (compact && selected) item(span = { GridItemSpan(maxLineSpan) }) {
              CreateButton(state.canCreate, state.order?.gap != null, model::create)
            }
          }
          if (!compact && selected) Box(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            CreateButton(state.canCreate, state.order?.gap != null, model::create)
          }
        }
      }
    }
  }
  state.error?.let { error ->
    val dismiss = { model.error(null) }
    val context = LocalContext.current
    AlertDialog(
      onDismissRequest = dismiss,
      title = { Text(stringResource(if (error.premium) R.string.limit_title else R.string.import_error_title)) },
      text = {
        val pair = error.pair
        Text(when {
          error.maxHeight != null -> stringResource(error.message, error.maxHeight)
          pair != null -> stringResource(error.message, pair, pair + 1)
          else -> stringResource(error.message)
        })
      },
      dismissButton = {
        if (error.premium) TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
      },
      confirmButton = {
        TextButton(onClick = {
          dismiss()
          if (error.premium) context.startActivity(Intent(context, CommunityActivity::class.java))
        }) { Text(stringResource(if (error.premium) R.string.limit_premium else android.R.string.ok)) }
      }
    )
  }
}

@Composable
private fun Header(recording: Boolean, close: () -> Unit) {
  Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClick = close) {
      Icon(Icons.Outlined.Close, stringResource(R.string.import_close))
    }
    Text(stringResource(if (recording) R.string.import_recording else R.string.import_images),
      style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
  }
}

@Composable
private fun EmptyTool(recording: Boolean, pick: () -> Unit) {
  GlassPanel(Modifier.riseIn()) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 26.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(16.dp)) {
      ImportExample(recording)
      Text(stringResource(if (recording) R.string.import_recording_heading else R.string.import_images_heading),
        style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
      Text(stringResource(if (recording) R.string.import_recording_hint else R.string.import_images_hint),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center)
      Button(onClick = pick, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Icon(if (recording) Icons.Outlined.VideoLibrary else Icons.Outlined.PhotoLibrary, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(if (recording) R.string.import_pick_video else R.string.import_pick_images))
      }
    }
  }
}

@Composable
private fun Hint(text: String) {
  Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun FrameTile(uri: Uri, index: Int, last: Int, change: (Uri, Int) -> Unit) {
  val context = LocalContext.current
  val number = index + 1
  val request = remember(uri, context) {
    ImageRequest.Builder(context).data(uri).size(480)
      .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
  }
  var failed by remember(uri) { mutableStateOf(false) }
  GlassPanel {
    Box(Modifier.fillMaxWidth().aspectRatio(.8f).background(MaterialTheme.colorScheme.surfaceVariant)) {
      AsyncImage(request, stringResource(R.string.import_frame, number), Modifier.fillMaxSize(),
        contentScale = ContentScale.Crop, alignment = Alignment.TopCenter,
        onError = { failed = true }, onSuccess = { failed = false })
      if (failed) Icon(Icons.Outlined.BrokenImage, stringResource(R.string.import_invalid),
        Modifier.align(Alignment.Center))
      Text(number.toString(), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onPrimary, textAlign = TextAlign.Center,
        modifier = Modifier.padding(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
          .widthIn(min = 32.dp).padding(horizontal = 6.dp, vertical = 5.dp))
      FilledTonalIconButton(onClick = { change(uri, 0) }, modifier = Modifier.align(Alignment.TopEnd)) {
        Icon(Icons.Outlined.Close, stringResource(R.string.import_remove, number))
      }
    }
    Row(Modifier.fillMaxWidth()) {
      IconButton(onClick = { change(uri, -1) }, enabled = index > 0, modifier = Modifier.weight(1f)) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.import_earlier, number))
      }
      IconButton(onClick = { change(uri, 1) }, enabled = index < last, modifier = Modifier.weight(1f)) {
        Icon(Icons.AutoMirrored.Outlined.ArrowForward, stringResource(R.string.import_later, number))
      }
    }
  }
}

@Composable
private fun Recording(source: ImportSource, pick: () -> Unit) {
  val context = LocalContext.current.applicationContext
  var position by rememberSaveable(source.uri) { mutableFloatStateOf(0f) }
  var frame by remember(source) { mutableStateOf(source.poster) }
  var loading by remember(source) { mutableStateOf(false) }
  LaunchedEffect(source) {
    // Scrub while dragging. Decode one frame at a time, skipping intermediate positions
    // if the pointer is moving more quickly than the decoder can keep up.
    snapshotFlow { (source.durationMs * position).toLong().coerceAtMost(source.durationMs - 1) }
      .conflate().collect { seekMs ->
        loading = true
        frame = if (seekMs == 0L) source.poster else try {
          withTimeoutOrNull(5_000L) { context.previewFrame(source.uri, seekMs) }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        } catch (_: OutOfMemoryError) {
          null
        }
        loading = false
      }
  }
  GlassPanel {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      @OptIn(ExperimentalLayoutApi::class)
      FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(stringResource(R.string.import_duration, DateUtils.formatElapsedTime(source.durationMs / 1000)),
          style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 12.dp))
        TextButton(onClick = pick) { Text(stringResource(R.string.import_replace)) }
      }
      Box(Modifier.fillMaxWidth().height(292.dp).clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
        val image = frame
        if (image != null) Image(image.asImageBitmap(), stringResource(R.string.import_preview),
          modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Hint(stringResource(R.string.import_invalid))
        if (loading) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
      }
      val label = stringResource(R.string.import_seek)
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(DateUtils.formatElapsedTime((source.durationMs * position).toLong() / 1000),
          style = MaterialTheme.typography.labelLarge)
        Slider(value = position, onValueChange = { position = it },
          modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { contentDescription = label })
      }
      Hint(stringResource(R.string.import_preview_hint))
    }
  }
}

@Composable
private fun CreateButton(enabled: Boolean, separated: Boolean, create: () -> Unit) {
  Button(onClick = create, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
    Icon(Icons.Outlined.Screenshot, null)
    Spacer(Modifier.width(8.dp))
    Text(stringResource(if (separated) R.string.import_sections else R.string.import_create))
  }
}

@Composable
private fun Progress(state: ImportState, cancel: () -> Unit, compact: Boolean, close: () -> Unit) {
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically)) {
    if (compact) IconButton(onClick = close, modifier = Modifier.align(Alignment.Start)) {
      Icon(Icons.Outlined.Close, stringResource(R.string.import_close))
    }
    if (state.phase == ImportPhase.Creating) {
      CircularProgressIndicator(progress = { state.progress }, modifier = Modifier.size(72.dp))
      Text(stringResource(R.string.import_progress, (state.progress * 100).toInt()),
        style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    } else {
      CircularProgressIndicator()
      Text(stringResource(when (state.phase) {
        ImportPhase.Checking -> R.string.import_checking
        else -> R.string.import_opening
      }))
    }
    if (state.phase == ImportPhase.Checking || state.phase == ImportPhase.Creating) {
      OutlinedButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(android.R.string.cancel))
      }
    }
  }
}
