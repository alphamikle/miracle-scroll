package app.miraclescroll.ui.home

import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.miraclescroll.R
import app.miraclescroll.gallery.GalleryActivity
import app.miraclescroll.gallery.GalleryItem
import app.miraclescroll.gallery.GalleryModel
import app.miraclescroll.gallery.GalleryStore
import app.miraclescroll.gallery.clock
import app.miraclescroll.gallery.freshMedia
import app.miraclescroll.importflow.ImportActivity
import app.miraclescroll.video.VideoActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

@Composable
internal fun HomeGallery(model: GalleryModel = viewModel()) {
  val context = LocalContext.current
  val result by model.items.collectAsStateWithLifecycle()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(model, lifecycle) {
    val store = GalleryStore(context.applicationContext)
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      model.reload()
      // A provider may notify while the row is still pending. An unchanged first
      // query is conflated by model.items, so schedule retries from the raw signal.
      // changes() also emits once at registration, covering a missed background event.
      store.changes().flowOn(Dispatchers.IO).collectLatest {
        delay(650)
        model.reload()
        delay(2000)
        model.reload()
      }
    }
  }
  val items = result?.getOrNull().orEmpty()
  val screenshots = remember(items) { items.asSequence().filterNot { it.video }.take(6).toList() }
  val videos = remember(items) { items.asSequence().filter { it.video }.take(3).toList() }
  val palette = MaterialTheme.colorScheme
  val openAll = { context.startActivity(Intent(context, GalleryActivity::class.java)) }

  HomePanel {
    Row(
      Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = openAll)
        .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Icon(Icons.Outlined.PhotoLibrary, null, tint = palette.primary)
      Text(stringResource(R.string.gallery_title), Modifier.weight(1f).semantics { heading() },
        style = MaterialTheme.typography.titleLarge)
      if (LocalDensity.current.fontScale < 1.4f) {
        Text(stringResource(R.string.home_see_all), style = MaterialTheme.typography.labelLarge, color = palette.primary)
      }
      Icon(Icons.Outlined.ChevronRight, null, tint = palette.primary)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)) {
      when {
        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        result?.isFailure == true -> {
          DetailText(stringResource(R.string.gallery_load_error))
          TextButton(onClick = model::reload) { Text(stringResource(R.string.gallery_retry)) }
        }
        items.isEmpty() -> DetailText(stringResource(R.string.gallery_empty_detail), Modifier.padding(horizontal = 4.dp))
        else -> {
          if (screenshots.isNotEmpty()) PreviewStrip(screenshots, video = false)
          if (videos.isNotEmpty()) PreviewStrip(videos, video = true)
        }
      }
    }
  }
}

@Composable
private fun PreviewStrip(items: List<GalleryItem>, video: Boolean) {
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val limit = if (video) 3 else (maxWidth.value / 84).toInt().coerceIn(4, 6)
    val entries = items.take(limit)
    val tileWidth = (maxWidth - 10.dp * (entries.size - 1)) / entries.size
    val showTime = video && tileWidth >= 78.dp * LocalDensity.current.fontScale
    val height = if (video) (maxWidth * .25f).coerceIn(78.dp, 120.dp)
      else (maxWidth / limit * 1.65f).coerceIn(108.dp, 174.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      for (entry in entries) key(entry.key) {
        PreviewTile(entry, showTime, Modifier.weight(1f).height(height))
      }
    }
  }
}

@Composable
private fun PreviewTile(item: GalleryItem, showTime: Boolean, modifier: Modifier) {
  val context = LocalContext.current
  val thumbnail by produceState<Bitmap?>(null, item.uri, item.modified) {
    value = withContext(Dispatchers.IO) { loadPreview(context.contentResolver, item) }
  }
  val shape = RoundedCornerShape(15.dp)
  val type = stringResource(if (item.video) R.string.gallery_movie else R.string.gallery_image)
  val duration = if (item.video) clock(item.duration) else null
  val label = listOfNotNull(type, duration, item.name).joinToString(", ")
  Box(
    modifier.freshMedia(item.added, 15.dp).clip(shape)
      .background(MaterialTheme.colorScheme.surfaceContainerHigh)
      .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(.55f), shape)
      .clickable(role = Role.Button) {
        context.startActivity(Intent(context, GalleryActivity::class.java).setData(item.uri))
      }.semantics { contentDescription = label },
    contentAlignment = Alignment.Center
  ) {
    thumbnail?.let {
      Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
        alignment = if (item.video) Alignment.Center else Alignment.TopCenter)
    } ?: Icon(Icons.Outlined.Photo, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    if (duration != null) {
      Row(Modifier.background(Color.Black.copy(.68f), CircleShape).padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp), tint = Color.White)
        if (showTime && duration.length <= 5) {
          Text(duration, style = MaterialTheme.typography.labelSmall, color = Color.White)
        }
      }
    }
  }
}

// Limit decoding to the first screen of a potentially very tall PNG. The system
// thumbnail can fit the entire document into a strip only a few pixels wide.
@Suppress("DEPRECATION")
private fun loadPreview(resolver: ContentResolver, item: GalleryItem): Bitmap? = try {
  if (item.video) resolver.loadThumbnail(item.uri, Size(384, 384), null)
  else resolver.openInputStream(item.uri)?.use { input ->
    val decoder = BitmapRegionDecoder.newInstance(input, false) ?: return@use null
    try {
      val region = Rect(0, 0, decoder.width, minOf(decoder.height, decoder.width * 2))
      val options = BitmapFactory.Options().apply {
        inSampleSize = 1
        while (region.width() / inSampleSize > 512) inSampleSize *= 2
      }
      decoder.decodeRegion(region, options)
    } finally {
      decoder.recycle()
    }
  }
} catch (cancelled: CancellationException) {
  throw cancelled
} catch (_: Exception) {
  null
} catch (_: OutOfMemoryError) {
  null
}

@Composable
internal fun CreationTools(premium: Boolean) {
  val context = LocalContext.current
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    SectionTitle(stringResource(R.string.home_create))
    HomePanel {
      HomeRow(Icons.Outlined.VideoLibrary, stringResource(R.string.video_create),
        description = stringResource(R.string.home_video_detail),
        action = if (premium) null else stringResource(R.string.home_video_premium)) {
        VideoActions.create(context, null)
      }
      GroupDivider()
      HomeRow(Icons.Outlined.Collections, stringResource(R.string.home_from_images),
        description = stringResource(R.string.home_images_detail), accent = MaterialTheme.colorScheme.secondary) {
        context.startActivity(ImportActivity.images(context))
      }
      GroupDivider()
      HomeRow(Icons.Outlined.Smartphone, stringResource(R.string.home_from_recording),
        description = stringResource(R.string.home_recording_detail), accent = MaterialTheme.colorScheme.secondary) {
        context.startActivity(ImportActivity.recording(context))
      }
    }
  }
}
