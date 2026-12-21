package app.miraclescroll.ui.home

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.miraclescroll.R
import app.miraclescroll.tile.CaptureTileInstallation
import app.miraclescroll.tile.QuickCaptureTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LaunchGroup { All, Quick, Shortcut }

private enum class LaunchHelp { Tile, PinShortcut, UseShortcut }

@Composable
internal fun LaunchMethods(
  notifications: Boolean,
  shortcutPinned: Boolean,
  onNotifications: () -> Unit,
  onRefresh: () -> Unit,
  group: LaunchGroup = LaunchGroup.All,
  tileInstalled: Boolean = CaptureTileInstallation.get(LocalContext.current).installed.collectAsStateWithLifecycle().value
) {
  val context = LocalContext.current
  val dark = MaterialTheme.colorScheme.surface.luminance() < .4f
  val scope = rememberCoroutineScope()
  val placement = CaptureTileInstallation.get(context)
  var help by rememberSaveable { mutableStateOf<LaunchHelp?>(null) }
  var tileDeclined by remember(tileInstalled) { mutableStateOf(false) }
  var tileRequested by remember { mutableStateOf(false) }
  var pinRequested by remember { mutableStateOf(false) }

  val pinConfirmed = context.packageName + ".PIN_CAPTURE_CONFIRMED"
  val refreshNow by rememberUpdatedState(onRefresh)
  if (group != LaunchGroup.Quick) DisposableEffect(context) {
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) { refreshNow() }
    }
    ContextCompat.registerReceiver(context, receiver, IntentFilter(pinConfirmed), ContextCompat.RECEIVER_NOT_EXPORTED)
    onDispose { context.unregisterReceiver(receiver) }
  }
  val pinShortcut: () -> Unit = {
    if (!pinRequested) {
      pinRequested = true
      scope.launch {
        val submitted = submitPinRequest(context, pinConfirmed)
        pinRequested = false
        if (!submitted) help = LaunchHelp.PinShortcut
      }
    }
  }

  val requestTile: () -> Unit = {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      help = LaunchHelp.Tile
    } else if (!tileRequested) {
      val manager = context.getSystemService(StatusBarManager::class.java)
      if (manager == null) {
        help = LaunchHelp.Tile
      } else {
        tileRequested = true
        tileDeclined = false
        val removalAtRequest = placement.removalGeneration
        try {
          manager.requestAddTileService(
            ComponentName(context, QuickCaptureTileService::class.java),
            context.getString(R.string.qs_tile_label),
            Icon.createWithResource(context, R.drawable.ic_qs_arrow_downward),
            context.mainExecutor
          ) { result ->
            tileRequested = false
            when (result) {
              StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
              StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> placement.confirmRequest(removalAtRequest)
              StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> tileDeclined = true
              else -> help = LaunchHelp.Tile
            }
          }
        } catch (_: RuntimeException) {
          tileRequested = false
          help = LaunchHelp.Tile
        }
      }
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (group != LaunchGroup.Quick) SectionTitle(stringResource(R.string.home_launch_methods))
    HomePanel {
      if (group == LaunchGroup.Quick) {
        SetupIntro(R.string.home_choose_launch, 2, stringResource(R.string.home_choose_launch_detail))
        GroupDivider()
      }
      if (group != LaunchGroup.Shortcut) {
        HomeRow(
          Icons.Outlined.NotificationsNone, stringResource(R.string.home_notification),
          description = stringResource(if (notifications) R.string.home_notification_on else R.string.home_notification_off),
          action = stringResource(if (notifications) R.string.home_manage_notification else R.string.home_enable_notification),
          onClick = onNotifications
        )
        GroupDivider()
        HomeRow(
          Icons.Outlined.GridView, stringResource(R.string.home_tile),
          accent = if (dark) Color(0xFFBFB6FF) else Color(0xFF6351C5),
          description = stringResource(if (tileInstalled) R.string.home_tile_added else R.string.home_tile_detail),
          action = stringResource(when {
            tileInstalled -> R.string.home_tile_how
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> R.string.home_add_tile
            else -> R.string.home_show_tile_steps
          }),
          onClick = {
            if (tileInstalled) help = LaunchHelp.Tile else requestTile()
          }
        )
        Disclosure(tileDeclined && !tileInstalled) {
          Column(Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp)) {
            DetailText(stringResource(R.string.home_tile_not_added), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            TextButton(onClick = { help = LaunchHelp.Tile }) { Text(stringResource(R.string.home_show_tile_steps)) }
          }
        }
      }
      if (group == LaunchGroup.All) GroupDivider()
      if (group != LaunchGroup.Quick) {
        HomeRow(
          Icons.Outlined.Home, stringResource(R.string.home_shortcut),
          accent = MaterialTheme.colorScheme.secondary,
          description = stringResource(if (shortcutPinned) R.string.home_shortcut_pinned else R.string.home_shortcut_detail),
          action = stringResource(if (shortcutPinned) R.string.home_shortcut_how else R.string.home_pin_shortcut),
          onClick = {
            if (shortcutPinned) {
              help = LaunchHelp.UseShortcut
            } else pinShortcut()
          }
        )
      }
    }
  }

  help?.let { kind ->
    val message = when (kind) {
      LaunchHelp.Tile -> if (tileInstalled) {
        stringResource(R.string.home_open_page) + "\n\n" + stringResource(R.string.home_use_tile, stringResource(R.string.qs_tile_label))
      } else {
        stringResource(R.string.home_manual_tile, stringResource(R.string.qs_tile_label))
      }
      LaunchHelp.PinShortcut -> stringResource(R.string.home_manual_shortcut,
        stringResource(R.string.app_name), stringResource(R.string.shortcut_capture_short))
      LaunchHelp.UseShortcut -> stringResource(R.string.home_use_shortcut, stringResource(R.string.shortcut_capture_short))
    }
    AlertDialog(
      onDismissRequest = { help = null },
      title = { Text(stringResource(if (kind == LaunchHelp.Tile) R.string.home_tile else R.string.home_shortcut)) },
      text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
      dismissButton = {
        if (kind == LaunchHelp.Tile && tileInstalled) {
          TextButton(onClick = {
            // The user reports a missed removal. Only a new system confirmation
            // can restore readiness, even if the add dialog is cancelled.
            help = null
            placement.markRemoved()
            requestTile()
          }) { Text(stringResource(R.string.home_tile_missing)) }
        } else if (kind == LaunchHelp.UseShortcut) {
          // Android reports pins across launchers. Allow pinning again after a change of launcher.
          TextButton(onClick = {
            help = null
            pinShortcut()
          }) { Text(stringResource(R.string.home_pin_to_launcher)) }
        }
      },
      confirmButton = { TextButton(onClick = { help = null }) { Text(stringResource(R.string.home_close)) } }
    )
  }
}

private suspend fun submitPinRequest(context: Context, confirmation: String): Boolean = withContext(Dispatchers.IO) {
  try {
    val manager = context.getSystemService(ShortcutManager::class.java)
    if (manager == null || !manager.isRequestPinShortcutSupported) return@withContext false
    val callback = PendingIntent.getBroadcast(
      context, 0, Intent(confirmation).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE
    )
    // Android takes the label, icon and target from the published static shortcut.
    manager.requestPinShortcut(ShortcutInfo.Builder(context, CAPTURE_SHORTCUT_ID).build(), callback.intentSender)
  } catch (_: RuntimeException) {
    false
  }
}
