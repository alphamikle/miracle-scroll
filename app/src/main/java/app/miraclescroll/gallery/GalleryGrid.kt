package app.miraclescroll.gallery

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.text.format.DateUtils
import android.util.LruCache
import android.util.Size
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.ui.theme.riseIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Tabular numerals and a permanent slot keep the surrounding layout fixed
// while the old and new counts cross-fade. The actual value remains accessible.
@Composable
private fun Count(count: Int?, style: TextStyle, digits: Int = 3) {
  val tabular = style.copy(fontFeatureSettings = "tnum")
  Box(contentAlignment = Alignment.Center) {
    Text("8".repeat(digits), Modifier.clearAndSetSemantics {}, style = tabular,
      color = Color.Transparent, maxLines = 1)
    Crossfade(count, modifier = Modifier.matchParentSize(), label = "Count") { value ->
      if (value != null) {
        val text = value.toString()
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Text(text, style = tabular, maxLines = 1, softWrap = false,
            fontSize = tabular.fontSize * (digits.toFloat() / text.length).coerceAtMost(1f))
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GalleryGrid(
  entries: List<GalleryItem>, favorites: Set<String>, filter: GalleryFilter, loading: Boolean, failed: Boolean,
  selecting: Boolean, selected: Set<String>, onBack: () -> Unit, onFilter: (GalleryFilter) -> Unit,
  onStar: (GalleryItem) -> Unit, onSelect: () -> Unit, onItem: (GalleryItem, Boolean) -> Unit,
  onShare: () -> Unit, onDelete: () -> Unit, onRetry: () -> Unit,
  counts: Map<GalleryFilter, Int> = emptyMap(), onCreateFirst: (() -> Unit)? = null,
  firstPublication: String? = null, showFresh: Boolean = true
) {
  val palette = MaterialTheme.colorScheme
  var dense by rememberSaveable { mutableStateOf(false) }
  val grid = rememberLazyStaggeredGridState()
  val cache = remember { PreviewCache() }
  val picking = onCreateFirst != null
  LaunchedEffect(firstPublication) {
    if (firstPublication != null) grid.scrollToItem(0)
  }
  Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically) {
      IconButton(onClick = onBack) {
        if (selecting) Icon(Icons.Outlined.Close, stringResource(R.string.gallery_clear))
        else Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.gallery_back))
      }
      if (selecting) {
        val style = MaterialTheme.typography.titleLarge
        FlowRow(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
          Text(stringResource(R.string.gallery_selected_label), style = style)
          Count(selected.size, style, digits = 4)
        }
      } else {
        Text(stringResource(if (picking) R.string.gallery_pick else R.string.gallery_title),
          style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f).semantics { heading() })
      }
      if (selecting) {
        IconButton(onClick = onShare, enabled = selected.isNotEmpty()) {
          Icon(Icons.Outlined.Share, stringResource(R.string.gallery_share))
        }
        IconButton(onClick = onDelete, enabled = selected.isNotEmpty()) {
          Icon(Icons.Outlined.DeleteOutline, stringResource(R.string.gallery_delete))
        }
      } else {
        IconButton(onClick = { dense = !dense }) {
          if (dense) Icon(Icons.Outlined.GridView, stringResource(R.string.gallery_large))
          else Icon(Icons.Outlined.GridOn, stringResource(R.string.gallery_dense))
        }
        if (!picking) IconButton(onClick = onSelect, enabled = entries.isNotEmpty()) {
          Icon(Icons.Outlined.Checklist, stringResource(R.string.gallery_select))
        }
      }
    }
    if (!picking) Row(
      Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      for (option in GalleryFilter.entries) {
        val current = option == filter
        val bg by animateColorAsState(if (current) palette.primary else palette.surface, label = "Gallery filter")
        Surface(
          selected = current, onClick = { onFilter(option) }, enabled = !selecting && !loading,
          color = bg, shape = CircleShape,
          contentColor = if (current) palette.onPrimary else palette.onSurfaceVariant
        ) {
          Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 7.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (option == GalleryFilter.Favorites) {
              Icon(Icons.Filled.Favorite, stringResource(option.label), Modifier.size(19.dp))
            } else Text(stringResource(option.label), style = MaterialTheme.typography.labelLarge)
            val count = if (current) entries.size else counts[option]
            Count(if (loading || failed) null else count, MaterialTheme.typography.labelMedium)
          }
        }
      }
    }
    Spacer(Modifier.height(10.dp))
    if (entries.isEmpty()) {
      Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(30.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (loading) CircularProgressIndicator()
        else if (failed) {
          Text(stringResource(R.string.gallery_load_error))
          Button(onClick = onRetry) { Text(stringResource(R.string.gallery_retry)) }
        } else {
          Icon(when (filter) {
            GalleryFilter.Favorites -> Icons.Outlined.FavoriteBorder
            GalleryFilter.Videos -> Icons.Outlined.VideoLibrary
            else -> Icons.Outlined.PhotoLibrary
          }, null, Modifier.size(60.dp), tint = palette.primary)
          Text(stringResource(if (picking) R.string.gallery_no_screenshots
            else if (filter == GalleryFilter.All) R.string.gallery_empty else R.string.gallery_empty_filter),
            style = MaterialTheme.typography.titleLarge)
          if (onCreateFirst != null) {
            Button(onClick = onCreateFirst) { Text(stringResource(R.string.gallery_create_first)) }
          } else Text(stringResource(if (filter == GalleryFilter.Favorites) R.string.gallery_empty_stars
            else R.string.gallery_empty_detail), color = palette.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
      }
    } else {
      BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = ((maxWidth.value / if (dense) 120 else 178).toInt()).coerceIn(if (dense) 3 else 2, 7)
        LazyVerticalStaggeredGrid(
          columns = StaggeredGridCells.Fixed(columns), state = grid,
          verticalItemSpacing = 10.dp, horizontalArrangement = Arrangement.spacedBy(10.dp),
          contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 24.dp)
        ) {
          items(entries, key = { it.key }) { item ->
            GalleryTile(item, cache, item.key in favorites, selecting, item.key in selected, dense, picking, showFresh,
              { onStar(item) }, { onItem(item, false) }, { onItem(item, true) }, Modifier.animateItem())
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryTile(
  item: GalleryItem, cache: PreviewCache, starred: Boolean, selecting: Boolean, selected: Boolean,
  dense: Boolean, picking: Boolean, showFresh: Boolean, star: () -> Unit, open: () -> Unit, hold: () -> Unit, modifier: Modifier
) {
  val context = LocalContext.current
  val shape = RoundedCornerShape(if (dense) 15.dp else 21.dp)
  val accent = MaterialTheme.colorScheme.primary
  val scale by animateFloatAsState(if (selected) .94f else 1f, label = "Select file")
  val image by produceState<Bitmap?>(null, item) {
    value = withContext(Dispatchers.IO) { cache.load(context.contentResolver, item) }
  }
  val ratio = item.height.toFloat() / item.width.coerceAtLeast(1)
  val h = if (item.video) ratio.coerceIn(.86f, 1.55f)
    else (0.87f + kotlin.math.ln(1f + ratio) * .49f).coerceIn(1f, 2.5f)
  val date = remember(item, context) {
    if (DateUtils.isToday(item.added)) DateUtils.formatDateTime(context, item.added, DateUtils.FORMAT_SHOW_TIME)
    else shortDate(context, item.added)
  }
  val label = stringResource(if (item.video) R.string.gallery_movie else R.string.gallery_image)
  Box(
    modifier.fillMaxWidth().aspectRatio(1f / h).scale(scale)
      .then(if (showFresh) Modifier.freshMedia(item.added) else Modifier).clip(shape)
      .background(MaterialTheme.colorScheme.surfaceContainerHigh)
      .then(if (selected) Modifier.border(3.dp, accent, shape) else Modifier)
      .then(if (picking) Modifier.clickable(onClick = open)
        else Modifier.combinedClickable(onClick = open, onLongClick = hold, onLongClickLabel = stringResource(R.string.gallery_select)))
      .semantics {
        contentDescription = "$label, $date, ${item.name}"
        if (selecting) this.selected = selected
      }
  ) {
    if (image == null) {
      Icon(Icons.Outlined.Photo, null, Modifier.align(Alignment.Center).size(36.dp))
    } else {
      Image(requireNotNull(image).asImageBitmap(), null, Modifier.fillMaxSize().riseIn(),
        contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
    }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
      0f to Color.Black.copy(.24f), .25f to Color.Transparent,
      .62f to Color.Transparent, 1f to Color.Black.copy(.82f)
    )))
    if (item.video) {
      Icon(Icons.Outlined.PlayArrow, null, Modifier.align(Alignment.Center)
        .size(44.dp).background(Color.Black.copy(.55f), CircleShape).padding(9.dp), tint = Color.White)
    }
    if (selecting) {
      Icon(if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
        Modifier.align(Alignment.TopEnd).padding(10.dp).background(Color.Black.copy(.56f), CircleShape).padding(4.dp),
        tint = if (selected) accent else Color.White)
    } else if (!picking) {
      IconButton(onClick = star, modifier = Modifier.align(Alignment.TopEnd)) {
        val size by animateFloatAsState(if (starred) 1.08f else 1f, label = "Favorite")
        Icon(if (starred) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
          stringResource(if (starred) R.string.gallery_remove_star else R.string.gallery_add_star),
          Modifier.size(31.dp).scale(size).background(Color.Black.copy(.51f), CircleShape).padding(6.dp),
          tint = if (starred) Color(0xffff839e) else Color.White)
      }
    }
    Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = if (dense) 9.dp else 13.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      if (!dense || !item.video) {
        Text(date, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.labelMedium,
          maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      if (item.video) Text(clock(item.duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
  }
}

private class PreviewCache : LruCache<String, Bitmap>(16 * 1024 * 1024) {
  override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount

  @Suppress("DEPRECATION")
  fun load(resolver: ContentResolver, item: GalleryItem): Bitmap? {
    val key = "${item.key}:${item.modified}"
    get(key)?.let { return it }
    return try {
      val image = if (item.video) {
        resolver.loadThumbnail(item.uri, Size(480, 800), null)
      } else resolver.openInputStream(item.uri)?.use { stream ->
        val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: return@use null
        try {
          val region = Rect(0, 0, decoder.width, minOf(decoder.height, decoder.width * 5 / 2))
          val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (region.width() / inSampleSize > 640) inSampleSize *= 2
          }
          decoder.decodeRegion(region, options)
        } finally { decoder.recycle() }
      }
      image?.also { put(key, it) }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
    catch (_: OutOfMemoryError) { null }
  }
}
