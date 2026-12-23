package app.miraclescroll.gallery

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.miraclescroll.MainActivity
import app.miraclescroll.R
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.ui.theme.GlassBackdrop
import app.miraclescroll.video.VideoActions
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

class GalleryActivity : ComponentActivity() {
  private val gallery by viewModels<GalleryModel>()
  private var request by mutableStateOf(0)

  companion object {
    private const val PICK = "bls.gallery.PICK_SCREENSHOT"
    private const val PUBLISHED = "bls.gallery.PUBLISHED"

    fun pickScreenshot(context: Context): Intent =
      Intent(context, GalleryActivity::class.java).setAction(PICK)

    fun published(context: Context, uri: Uri): Intent =
      Intent(context, GalleryActivity::class.java).setAction(PUBLISHED).setData(uri)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    request = savedInstanceState?.getInt("request") ?: 0
    if (savedInstanceState != null && savedInstanceState.containsKey("route")) {
      setIntent(Intent(this, GalleryActivity::class.java)
        .setAction(savedInstanceState.getString("route"))
        .setData(savedInstanceState.getString("uri")?.let(Uri::parse)))
    }
    enableEdgeToEdge()
    setContent {
      MiracleScrollTheme(dynamicColor = false) {
        GlassBackdrop {
          // A CLEAR_TOP result may replace a deep-linked viewer or a
          // filtered/selected grid in this very activity.
          key(request) {
            val picking = intent.action == PICK
            val published = intent.action == PUBLISHED
            GalleryScreen(gallery,
              initial = intent.data.takeUnless { published || picking },
              publication = intent.data.takeIf { published },
              pick = if (!picking) null else { uri ->
                setResult(RESULT_OK, Intent().setData(uri))
                finish()
              },
              finish = ::finish)
          }
        }
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    outState.putInt("request", request)
    outState.putString("route", intent.action)
    outState.putString("uri", intent.dataString)
    super.onSaveInstanceState(outState)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (intent.action == PUBLISHED && this.intent.action == PUBLISHED && this.intent.data == intent.data) return
    setIntent(intent)
    request++
    gallery.reload()
  }

  override fun onResume() {
    super.onResume()
    gallery.reload()
  }
}

internal enum class GalleryFilter(val label: Int) {
  All(R.string.gallery_all), Images(R.string.gallery_images), Videos(R.string.gallery_videos),
  Favorites(R.string.gallery_stars)
}

@Composable
private fun GalleryScreen(
  model: GalleryModel, initial: Uri?, publication: Uri?, pick: ((Uri) -> Unit)?, finish: () -> Unit
) {
  val context = LocalContext.current
  val result by model.items.collectAsStateWithLifecycle()
  val favorites by model.favorites.collectAsStateWithLifecycle()
  val busy by model.busy.collectAsStateWithLifecycle()
  val rows = result?.getOrNull().orEmpty()
  // Only a live result may temporarily override GalleryStore's generation/ID
  // order. A consumed route must not promote an older row on a same-second save.
  var consumed by rememberSaveable { mutableStateOf(false) }
  var shownKey by rememberSaveable { mutableStateOf<String?>(null) }
  var shownAt by rememberSaveable { mutableLongStateOf(0L) }
  val published = remember(rows, publication, consumed, shownKey) {
    if (consumed || publication == null) null
    else rows.firstOrNull { it.uri == publication && (shownKey == null || shownKey == it.key) }
  }
  val library = remember(rows, published) {
    if (published == null || rows.firstOrNull() == published) rows
    else listOf(published) + rows.filterNot { it.uri == published.uri }
  }

  // The provider can notify before the published row is queryable. Retry in
  // the background without replacing the grid or restarting on rotation.
  var retryStart by rememberSaveable { mutableLongStateOf(SystemClock.elapsedRealtime()) }
  var timedOut by rememberSaveable { mutableStateOf(false) }
  val waiting = publication != null && !consumed && published == null && shownKey == null
  LaunchedEffect(waiting, retryStart) {
    if (!waiting || timedOut) return@LaunchedEffect
    var elapsed = (SystemClock.elapsedRealtime() - retryStart).coerceAtLeast(0L)
    for (offset in listOf(150L, 450L, 1050L, 2250L, 4650L, 8650L)) {
      if (offset <= elapsed) continue
      delay(offset - elapsed)
      elapsed = offset
      model.reload()
    }
    delay(9650L - elapsed)
    timedOut = true
  }
  fun retry() {
    retryStart = SystemClock.elapsedRealtime()
    timedOut = false
    model.reload()
  }
  // A deleted/replaced result must not re-arm the notice or the retry loop.
  val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
    6500L, containsText = true, containsControls = true) ?: 6500L
  LaunchedEffect(published?.key, result?.isSuccess, timeout) {
    if (published != null) {
      if (shownKey == null) {
        shownKey = published.key
        shownAt = SystemClock.elapsedRealtime()
      }
      delay(timeout - (SystemClock.elapsedRealtime() - shownAt))
      consumed = true
    } else if (shownKey != null && result?.isSuccess == true) {
      consumed = true
    }
  }
  val counts = remember(library, favorites) {
    val videos = library.count { it.video }
    mapOf(GalleryFilter.All to library.size, GalleryFilter.Images to library.size - videos,
      GalleryFilter.Videos to videos, GalleryFilter.Favorites to library.count { it.key in favorites })
  }
  var filter by rememberSaveable { mutableStateOf(if (pick == null) GalleryFilter.All else GalleryFilter.Images) }
  val entries = remember(library, filter, favorites) {
    when (filter) {
      GalleryFilter.All -> library
      GalleryFilter.Images -> library.filterNot { it.video }
      GalleryFilter.Videos -> library.filter { it.video }
      GalleryFilter.Favorites -> library.filter { it.key in favorites }
    }
  }
  var selectionMode by rememberSaveable { mutableStateOf(false) }
  var selection by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
  val chosen = remember(selection) { selection.toSet() }
  val selected = remember(chosen, entries) { entries.filter { it.key in chosen } }
  var current by rememberSaveable { mutableStateOf(initial) }
  var info by rememberSaveable { mutableStateOf(false) }
  var pending by remember { mutableStateOf(emptyList<GalleryItem>()) }
  var deletingCurrent by rememberSaveable { mutableStateOf(false) }

  fun clear() {
    selectionMode = false
    selection = arrayListOf()
  }
  fun closeViewer() {
    info = false
    current = null
    if (initial != null) finish()
  }
  val active = current?.let { uri -> entries.firstOrNull { it.uri == uri } }
  LaunchedEffect(result, current, active) {
    if (result?.isSuccess == true && current != null && active == null) {
      if (initial != null && !deletingCurrent) Toast.makeText(context, R.string.gallery_unavailable, Toast.LENGTH_SHORT).show()
      deletingCurrent = false
      closeViewer()
    }
  }
  BackHandler(enabled = waiting) { consumed = true }
  BackHandler(enabled = selectionMode || current != null || busy) {
    if (!busy) {
      if (current != null) closeViewer() else clear()
    }
  }

  if (initial == null || result?.isFailure == true) {
    val loading = result == null || (waiting && !timedOut && rows.isEmpty() && result?.isSuccess == true)
    GalleryGrid(
      entries, favorites, filter, loading, result?.isFailure == true,
      selectionMode, selected.mapTo(mutableSetOf()) { it.key },
      onBack = { if (selectionMode) clear() else if (waiting) consumed = true else finish() },
      onFilter = { consumed = true; filter = it }, onStar = model::favorite,
      onSelect = { consumed = true; selectionMode = true },
      onItem = { item, held ->
        consumed = true
        if (pick != null) {
          if (item.supportsTools) pick(item.uri)
          else Toast.makeText(context, R.string.video_image_error, Toast.LENGTH_SHORT).show()
        } else if (selectionMode || held) {
          selectionMode = true
          selection = ArrayList(if (item.key in chosen) chosen - item.key else chosen + item.key)
        } else current = item.uri
      },
      onShare = { share(context, selected) },
      onDelete = { pending = selected },
      onRetry = ::retry,
      counts = counts, showFresh = active == null,
      firstPublication = published?.key,
      onCreateFirst = if (pick == null) null else ({
        context.startActivity(Intent(context, MainActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
      })
    )
  }
  if (waiting && timedOut && result?.isSuccess == true) {
    PublicationNotice(R.string.gallery_publication_missing,
      R.string.gallery_close, { consumed = true }, R.string.gallery_retry, ::retry)
  } else if (published != null) {
    PublicationNotice(if (published.video) R.string.gallery_video_saved else R.string.gallery_image_saved,
      R.string.gallery_share, { consumed = true; share(context, listOf(published)) },
      R.string.gallery_open, { consumed = true; current = published.uri })
  }
  // Retain the last viewer snapshot while its exit animation finishes.
  var lastViewer by remember { mutableStateOf<Pair<List<GalleryItem>, Uri>?>(null) }
  SideEffect { if (active != null) lastViewer = entries to active.uri }
  AnimatedVisibility(
    visible = active != null,
    enter = fadeIn(tween(170)) + scaleIn(initialScale = .94f, animationSpec = tween(240)),
    exit = fadeOut(tween(150)) + scaleOut(targetScale = .96f, animationSpec = tween(170))
  ) {
    val snapshot = if (active != null) entries to active.uri else lastViewer
    if (snapshot != null) {
      GalleryViewer(
        snapshot.first, snapshot.second, favorites, active != null && pending.isEmpty() && !info,
        onChange = { if (active != null) current = it.uri },
        onBack = ::closeViewer,
        onFavorite = { item ->
          if (filter == GalleryFilter.Favorites) closeViewer()
          model.favorite(item)
        },
        onInfo = { info = true },
        onDelete = { pending = listOf(it) },
        onShare = { share(context, listOf(it)) }
      )
    }
  }

  if (info && active != null) FileInfo(active) { info = false }
  if (pending.isNotEmpty()) {
    AlertDialog(
      onDismissRequest = { pending = emptyList() },
      title = { Text(if (pending.size == 1) stringResource(R.string.gallery_delete_one)
        else stringResource(R.string.gallery_delete_title, pending.size)) },
      text = { Text(stringResource(R.string.gallery_delete_detail)) },
      confirmButton = {
        TextButton(onClick = {
          val files = pending
          pending = emptyList()
          clear()
          // For a direct launch the activity owns the deletion job. Stay
          // alive until the observer confirms removal of the requested row.
          if (current != null && initial == null) closeViewer()
          else if (current != null) deletingCurrent = true
          model.delete(files)
        }, enabled = !busy) { Text(stringResource(R.string.gallery_delete), color = MaterialTheme.colorScheme.error) }
      },
      dismissButton = {
        TextButton(onClick = { pending = emptyList() }) { Text(stringResource(R.string.gallery_cancel)) }
      }
    )
  }
}

@Composable
private fun PublicationNotice(
  message: Int, firstLabel: Int, firstAction: () -> Unit, secondLabel: Int, secondAction: () -> Unit
) {
  Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
    contentAlignment = Alignment.BottomCenter) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.inverseSurface,
      contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 6.dp,
      modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
      Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(message), style = MaterialTheme.typography.titleMedium)
        val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          TextButton(onClick = firstAction, colors = colors, modifier = Modifier.weight(1f, fill = false)) {
            Text(stringResource(firstLabel))
          }
          TextButton(onClick = secondAction, colors = colors, modifier = Modifier.weight(1f, fill = false)) {
            Text(stringResource(secondLabel))
          }
        }
      }
    }
  }
}

internal fun shareIntent(items: List<GalleryItem>): Intent {
  val first = items.first()
  val intent = if (items.size == 1) {
    Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first.uri)
  } else {
    Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items.map { it.uri }))
  }
  intent.type = if (items.all { it.mime == first.mime }) first.mime else "*/*"
  intent.clipData = ClipData.newRawUri(first.name, first.uri).apply {
    for (item in items.drop(1)) addItem(ClipData.Item(item.uri))
  }
  return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

private fun share(context: Context, items: List<GalleryItem>) {
  if (items.isEmpty()) return
  try {
    val image = items.singleOrNull()?.takeUnless { it.video }
    if (image?.supportsTools == true) VideoActions.share(context, image.uri)
    else context.startActivity(Intent.createChooser(shareIntent(items), null))
  } catch (_: RuntimeException) {
    Toast.makeText(context, R.string.gallery_share_error, Toast.LENGTH_SHORT).show()
  }
}

internal fun clock(ms: Long) = DateUtils.formatElapsedTime((ms / 1000).coerceAtLeast(0))

internal fun shortDate(context: Context, time: Long): String {
  val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
  val day = Calendar.getInstance().apply { timeInMillis = time }
  return when {
    DateUtils.isToday(time) -> context.getString(R.string.gallery_today)
    day.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
      day.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR) -> context.getString(R.string.gallery_yesterday)
    else -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileInfo(item: GalleryItem, close: () -> Unit) {
  val context = LocalContext.current
  val unknown = stringResource(R.string.gallery_unknown)
  val locale = java.util.Locale.US
  ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
      Text(stringResource(R.string.gallery_info), style = MaterialTheme.typography.headlineSmall)
      Spacer(Modifier.height(20.dp))
      SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
          @Composable fun field(label: Int, value: String) {
            Column {
              Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
              Text(value, style = MaterialTheme.typography.bodyLarge)
            }
          }
          field(R.string.gallery_name, item.name)
          field(R.string.gallery_date, DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT, locale).format(Date(item.added)))
          field(R.string.gallery_dimensions, if (item.width > 0 && item.height > 0) "${item.width} × ${item.height} px" else unknown)
          field(R.string.gallery_size, Formatter.formatFileSize(context, item.bytes))
          if (item.video) field(R.string.gallery_length, clock(item.duration))
          field(R.string.gallery_type, if (item.video) "MP4" else "PNG")
          field(R.string.gallery_folder, item.path.ifBlank { unknown })
        }
      }
    }
  }
}
