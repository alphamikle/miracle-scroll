package app.miraclescroll.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.miraclescroll.R
import app.miraclescroll.ui.theme.NoticePanel

@Composable
internal fun PublicationNotice(
  item: GalleryItem?,
  onDismiss: () -> Unit,
  onShare: (GalleryItem) -> Unit,
  onOpen: (GalleryItem) -> Unit,
  onRetry: () -> Unit
) {
  val colors = MaterialTheme.colorScheme
  val title = when {
    item == null -> R.string.gallery_publication_missing
    item.video -> R.string.gallery_video_saved
    else -> R.string.gallery_image_saved
  }
  val detail = when {
    item == null -> null
    item.video && item.duration > 0 -> "MP4 · ${clock(item.duration)}"
    item.video -> "MP4"
    item.width > 0 && item.height > 0 -> "${item.width} × ${item.height} px"
    else -> null
  }
  NoticePanel(onDismiss) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
      val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
      val inline = item != null && maxWidth >= 304.dp * scale
      @Composable fun RowScope.summary() {
        Box(Modifier.size(40.dp).background(
          if (item == null) colors.primaryContainer else colors.secondaryContainer, CircleShape),
          contentAlignment = Alignment.Center) {
          Icon(if (item == null) Icons.Outlined.Schedule else Icons.Outlined.Check, null,
            tint = if (item == null) colors.primary else colors.secondary)
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
          Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
          if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
      }
      @Composable fun actions() {
        if (item != null && inline) {
          IconButton(onClick = { onShare(item) }) {
            Icon(Icons.Outlined.Share, stringResource(R.string.gallery_share), tint = colors.primary,
              modifier = Modifier.size(21.dp))
          }
        } else {
          TextButton(onClick = { if (item == null) onDismiss() else onShare(item) }) {
            Text(stringResource(if (item == null) R.string.gallery_close else R.string.gallery_share))
          }
        }
        Spacer(Modifier.width(4.dp))
        Button(onClick = { if (item == null) onRetry() else onOpen(item) },
          contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
          Text(stringResource(if (item == null) R.string.gallery_retry else R.string.gallery_open))
        }
      }
      Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          summary()
          if (inline) actions()
        }
        if (!inline) {
          Spacer(Modifier.height(8.dp))
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically) { actions() }
        }
      }
    }
  }
}
