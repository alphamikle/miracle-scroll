package app.miraclescroll.gallery

import android.content.pm.ApplicationInfo
import android.net.Uri
import android.util.Log
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.editor.EditorActivity
import app.miraclescroll.video.VideoActions
import kotlinx.coroutines.launch

@Composable
internal fun GalleryViewer(
  entries: List<GalleryItem>, initial: Uri, favorites: Set<String>, active: Boolean,
  onChange: (GalleryItem) -> Unit, onBack: () -> Unit, onFavorite: (GalleryItem) -> Unit,
  onInfo: () -> Unit, onDelete: (GalleryItem) -> Unit, onShare: (GalleryItem) -> Unit
) {
  val context = LocalContext.current
  val pager = rememberPagerState(initialPage = entries.indexOfFirst { it.uri == initial }.coerceAtLeast(0)) { entries.size }
  var chrome by rememberSaveable { mutableStateOf(true) }
  val scope = rememberCoroutineScope()
  val page = pager.currentPage.coerceIn(entries.indices)
  val item = entries[page]
  var overview by remember(item.key) { mutableStateOf(false) }
  val starred = item.key in favorites
  LaunchedEffect(pager.settledPage, entries) {
    entries.getOrNull(pager.settledPage)?.let(onChange)
  }
  LaunchedEffect(item.key) {
    if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
      Log.d("BlsGallery", "event=page index=$page video=${item.video}")
    }
    chrome = true
  }

  Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
    .windowInsetsPadding(WindowInsets.safeDrawing)) {
    AnimatedVisibility(chrome, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
      Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
          Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.gallery_back))
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
          Text(if (overview) stringResource(R.string.gallery_whole) else shortDate(context, item.added), style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(if (overview) stringResource(R.string.gallery_jump) else stringResource(R.string.gallery_number, page + 1, entries.size),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!item.video) {
          IconButton(enabled = item.supportsTools, onClick = { context.startActivity(EditorActivity.fromGallery(context, item.uri)) }) {
            Icon(Icons.Outlined.Edit, stringResource(R.string.gallery_edit))
          }
        }
        IconButton(onClick = { onFavorite(item) }) {
          AnimatedContent(starred, label = "Favorite") {
            if (it) Icon(Icons.Filled.Favorite, stringResource(R.string.gallery_remove_star), tint = Color(0xffee658b))
            else Icon(Icons.Outlined.FavoriteBorder, stringResource(R.string.gallery_add_star))
          }
        }
      }
    }

    HorizontalPager(
      state = pager, key = { entries[it].key },
      // Keep Compose's native paging for videos and their player controls.
      // A photo owns the pointer stream even at base zoom.
      userScrollEnabled = entries.getOrNull(pager.settledPage)?.video == true,
      modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds().background(Color.Black), pageSpacing = 10.dp
    ) { index ->
      val file = entries[index]
      if (file.video) {
        if (page == index) {
          GalleryPlayer(file, active && !pager.isScrollInProgress, chrome) { chrome = !chrome }
        }
      } else {
        GalleryPhoto(file, Modifier.fillMaxSize(), page == index && overview, { overview = false },
          page = index,
          onPage = { offset ->
            val target = index + offset
            if (active && index == pager.currentPage && !pager.isScrollInProgress && target in entries.indices) {
              scope.launch { pager.animateScrollToPage(target) }
            }
          },
          onTap = { chrome = !chrome })
      }
    }

    AnimatedVisibility(chrome, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
      Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        if (!item.video) {
          FilledTonalButton(
            enabled = item.supportsTools,
            onClick = { VideoActions.create(context, item.uri) },
            modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
          ) {
            Icon(Icons.Outlined.VideoFile, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.gallery_video), maxLines = 2, overflow = TextOverflow.Ellipsis)
          }
          IconButton(onClick = { overview = !overview }) {
            if (overview) Icon(Icons.Outlined.ZoomIn, stringResource(R.string.gallery_zoom))
            else Icon(Icons.Outlined.FitScreen, stringResource(R.string.gallery_whole))
          }
        }
        IconButton(onClick = { onShare(item) }) {
          Icon(Icons.Outlined.Share, stringResource(R.string.gallery_share))
        }
        IconButton(onClick = onInfo) { Icon(Icons.Outlined.Info, stringResource(R.string.gallery_info)) }
        IconButton(onClick = { onDelete(item) }) {
          Icon(Icons.Outlined.DeleteOutline, stringResource(R.string.gallery_delete), tint = MaterialTheme.colorScheme.error)
        }
      }
    }
  }
}
