package app.miraclescroll

import android.Manifest
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.billing.CommunityActivity
import app.miraclescroll.external.ExternalCaptureTriggerActivity
import app.miraclescroll.service.ScreenshotForegroundService
import app.miraclescroll.service.ScrollAccessibilityService
import app.miraclescroll.tile.CaptureTileInstallation
import app.miraclescroll.ui.home.HomeAccess
import app.miraclescroll.ui.home.HomeScreen
import app.miraclescroll.ui.theme.MiracleScrollTheme
import app.miraclescroll.util.CaptureDiagnostics
import app.miraclescroll.util.PermissionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
  private var refresh by mutableIntStateOf(0)
  private var previouslyAllowedNotifications: Boolean? = null

  private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    refresh++
    if (granted) ensureCaptureNotification(justGranted = true)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    installSplashScreen()
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      MiracleScrollTheme(dynamicColor = false) { CaptureHome() }
    }
  }

  override fun onResume() {
    super.onResume()

    refresh++
    ensureCaptureNotification()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) {
      refresh++
      // Inline system controls can change notification access without pausing the activity.
      if (previouslyAllowedNotifications != canUseCaptureNotification()) ensureCaptureNotification()
    }
  }

  @Composable
  private fun CaptureHome() {
    DisposableEffect(Unit) {
      val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { refresh++ }
      }
      contentResolver.registerContentObserver(
        Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer
      )
      onDispose { contentResolver.unregisterContentObserver(observer) }
    }

    val connection by ScrollAccessibilityService.connection.collectAsStateWithLifecycle()
    val placement = remember { CaptureTileInstallation.get(this) }
    val tileInstalled by placement.installed.collectAsStateWithLifecycle()
    val accessibility = remember(refresh, connection) { PermissionManager.getAccessibilityServiceState(this) }
    val paths by produceState(remember { readLaunchPaths() }, refresh) {
      // Notification publication can lag the service start. Android also allows dismissal
      // from the shade without an activity transition or an app-visible callback.
      lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        var interval = 250L
        while (true) {
          value = withContext(Dispatchers.IO) { readLaunchPaths() }
          placement.reconcile(applicationContext)
          delay(interval)
          interval = (interval * 2).coerceAtMost(3000L)
        }
      }
    }
    val premiumService = remember { PremiumManager }
    val premium by premiumService.isPremium.collectAsStateWithLifecycle()
    val diagnostics by produceState<CaptureDiagnostics.Snapshot?>(null, refresh, connection) {
      value = withContext(Dispatchers.IO) { CaptureDiagnostics.read(applicationContext) }
    }
    val hasCaptureError = diagnostics?.let { (it.lastError?.timestamp ?: 0L) > (it.lastSuccess ?: 0L) } == true
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }

    HomeScreen(
      access = HomeAccess(paths.overlay, accessibility, paths.notifications, tileInstalled),
      premium = premium,
      refresh = refresh,
      hasCaptureError = hasCaptureError,
      onRefresh = { refresh++ },
      onNotifications = ::configureNotification,
      onPremium = { startActivity(Intent(this, CommunityActivity::class.java)) },
      onDiagnostics = { showDiagnostics = true }
    )
    if (showDiagnostics) CaptureDiagnosticsDialog(diagnostics) { showDiagnostics = false }
  }

  private data class LaunchPaths(val overlay: Boolean, val notifications: Boolean)

  private fun readLaunchPaths(): LaunchPaths {
    val manager = getSystemService(NotificationManager::class.java)
    return LaunchPaths(
      overlay = PermissionManager.hasOverlayPermission(this),
      notifications = canUseCaptureNotification(manager, requireChannel = true) && hasCaptureAction(manager)
    )
  }

  private fun canUseCaptureNotification(
    manager: NotificationManager = getSystemService(NotificationManager::class.java),
    requireChannel: Boolean = false
  ): Boolean {
    if (!PermissionManager.hasNotificationPermission(this) || !manager.areNotificationsEnabled()) return false
    // The service creates the channel when started for the first time.
    val channel = manager.getNotificationChannel(CAPTURE_CHANNEL) ?: return !requireChannel
    return channel.importance != NotificationManager.IMPORTANCE_NONE &&
      channel.group?.let { manager.getNotificationChannelGroup(it)?.isBlocked } != true
  }

  private fun hasCaptureAction(manager: NotificationManager): Boolean {
    // Match the exact activity action published by ScreenshotForegroundService.notification().
    // FLAG_NO_CREATE keeps this check read-only and independent of the notification language.
    val action = PendingIntent.getActivity(
      this, 1, Intent(this, app.miraclescroll.external.TrustedCaptureActivity::class.java)
        .setAction(ExternalCaptureTriggerActivity.ACTION_EXTERNAL_CAPTURE),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
    ) ?: return false
    return manager.activeNotifications.any { entry ->
      val notification = entry.notification
      entry.isOngoing && notification.channelId == CAPTURE_CHANNEL &&
        (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 &&
        notification.actions.orEmpty().any { it.actionIntent == action }
    }
  }

  private fun configureNotification() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !PermissionManager.hasNotificationPermission(this)) {
      val prefs = getPreferences(MODE_PRIVATE)
      if (!prefs.getBoolean(ASKED_NOTIFICATIONS, false) ||
        shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
        prefs.edit().putBoolean(ASKED_NOTIFICATIONS, true).apply()
        requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        return
      }
    }

    val manager = getSystemService(NotificationManager::class.java)
    if (canUseCaptureNotification(manager) && !hasCaptureAction(manager)) {
      ensureCaptureNotification()
      refresh++
      return
    }
    val channelExists = manager.getNotificationChannel(CAPTURE_CHANNEL) != null
    val settings = if (manager.areNotificationsEnabled() && channelExists) {
      Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, CAPTURE_CHANNEL)
    } else {
      Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }
    try {
      startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    } catch (e: RuntimeException) {
      if (e !is ActivityNotFoundException && e !is SecurityException) throw e
      Toast.makeText(this, R.string.home_settings_unavailable, Toast.LENGTH_LONG).show()
    }
  }

  @Composable
  private fun CaptureDiagnosticsDialog(snapshot: CaptureDiagnostics.Snapshot?, onDismiss: () -> Unit) {
    AlertDialog(
      onDismissRequest = onDismiss,
      shape = RoundedCornerShape(30.dp),
      containerColor = MaterialTheme.colorScheme.surface,
      title = { Text(stringResource(R.string.home_diagnostics)) },
      text = {
        if (snapshot == null) Text(stringResource(R.string.home_diagnostics_loading))
        else CaptureDiagnosticsDetails(snapshot)
      },
      confirmButton = {
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.home_close)) }
      }
    )
  }

  @Composable
  private fun CaptureDiagnosticsDetails(snapshot: CaptureDiagnostics.Snapshot) {
    val dateFormat = remember {
      DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, Locale.ENGLISH)
    }
    val noneRecorded = stringResource(R.string.home_diagnostics_none)
    Column(
      modifier = Modifier.verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      DiagnosticsSection(R.string.home_diagnostics_last_success) {
        Text(snapshot.lastSuccess?.let { dateFormat.format(Date(it)) } ?: noneRecorded)
      }
      DiagnosticsSection(R.string.home_diagnostics_last_error) {
        val error = snapshot.lastError
        if (error == null) {
          Text(noneRecorded)
        } else {
          Text(error.stage)
          Text(dateFormat.format(Date(error.timestamp)))
          error.systemCode?.let { Text(stringResource(R.string.home_diagnostics_system_code, it)) }
        }
      }
      DiagnosticsSection(R.string.home_diagnostics_last_cancel) {
        val cancel = snapshot.lastCancel
        if (cancel == null) {
          Text(noneRecorded)
        } else {
          Text(
            stringResource(R.string.home_diagnostics_time_and_pid, dateFormat.format(Date(cancel.timestamp)), cancel.pid)
          )
        }
      }
      DiagnosticsSection(R.string.home_diagnostics_connections) {
        if (snapshot.connections.isEmpty()) Text(noneRecorded)
        snapshot.connections.forEach { event ->
          val status = if (event.connected) {
            R.string.home_accessibility_connected
          } else {
            R.string.home_diagnostics_disconnected
          }
          Column(modifier = Modifier.padding(top = 4.dp)) {
            Text(stringResource(status))
            Text(
              stringResource(R.string.home_diagnostics_time_and_pid, dateFormat.format(Date(event.timestamp)), event.pid)
            )
          }
        }
      }
      DiagnosticsSection(R.string.home_diagnostics_exits) {
        val exits = snapshot.exits
        when {
          exits == null -> Text(stringResource(R.string.home_diagnostics_exits_unavailable))
          exits.isEmpty() -> Text(noneRecorded)
          else -> exits.forEach { exit ->
            val info = exit.info
            Column(modifier = Modifier.padding(top = 8.dp)) {
              Text(exitReasonLabel(info), style = MaterialTheme.typography.labelLarge)
              Text(stringResource(R.string.home_diagnostics_time_and_pid, dateFormat.format(Date(info.timestamp)), info.pid))
              Text(stringResource(R.string.home_exit_importance, exitImportanceLabel(info.importance)))
              val cancelDelay = exit.millisAfterCancel
              if (cancelDelay != null) {
                Text(stringResource(R.string.home_diagnostics_after_cancel, cancelDelay))
              } else {
                val windowSeconds = CaptureDiagnostics.CANCEL_WINDOW_MILLIS / 1_000
                Text(stringResource(R.string.home_diagnostics_no_recent_cancel, windowSeconds))
              }
            }
          }
        }
      }
    }
  }

  @Composable
  private fun DiagnosticsSection(@StringRes label: Int, content: @Composable ColumnScope.() -> Unit) {
    Column {
      Text(stringResource(label), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
      content()
    }
  }

  private fun exitReasonLabel(info: ApplicationExitInfo): String = when (info.reason) {
    ApplicationExitInfo.REASON_CRASH -> getString(R.string.home_exit_crash)
    ApplicationExitInfo.REASON_CRASH_NATIVE -> getString(R.string.home_exit_native_crash)
    ApplicationExitInfo.REASON_ANR -> getString(R.string.home_exit_anr)
    ApplicationExitInfo.REASON_SIGNALED -> if (info.status == OsConstants.SIGKILL) {
      getString(R.string.home_exit_sigkill)
    } else {
      getString(R.string.home_exit_signal, info.status)
    }
    ApplicationExitInfo.REASON_LOW_MEMORY -> getString(R.string.home_exit_low_memory)
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> getString(R.string.home_exit_resource_usage)
    ApplicationExitInfo.REASON_FREEZER -> getString(R.string.home_exit_freezer)
    ApplicationExitInfo.REASON_USER_REQUESTED -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      getString(R.string.home_exit_user_request)
    } else {
      getString(R.string.home_exit_user_request_legacy)
    }
    ApplicationExitInfo.REASON_USER_STOPPED -> getString(R.string.home_exit_user_stopped)
    ApplicationExitInfo.REASON_EXIT_SELF -> getString(R.string.home_exit_self, info.status)
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> getString(R.string.home_exit_initialization_failure)
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> getString(R.string.home_exit_permission_change)
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> getString(R.string.home_exit_dependency_died)
    ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> getString(R.string.home_exit_package_state_change)
    ApplicationExitInfo.REASON_PACKAGE_UPDATED -> getString(R.string.home_exit_package_updated)
    ApplicationExitInfo.REASON_OTHER -> getString(R.string.home_exit_other)
    else -> getString(R.string.home_exit_unknown, info.reason)
  }

  private fun exitImportanceLabel(importance: Int): String = when (importance) {
    RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> getString(R.string.home_exit_foreground)
    RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> getString(R.string.home_exit_foreground_service)
    RunningAppProcessInfo.IMPORTANCE_VISIBLE -> getString(R.string.home_exit_visible)
    RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> getString(R.string.home_exit_perceptible)
    RunningAppProcessInfo.IMPORTANCE_SERVICE -> getString(R.string.home_exit_service)
    RunningAppProcessInfo.IMPORTANCE_CACHED -> getString(R.string.home_exit_cached)
    else -> getString(R.string.home_exit_importance_other, importance)
  }

  private fun ensureCaptureNotification(justGranted: Boolean = false) {
    val manager = getSystemService(NotificationManager::class.java)
    val allowed = canUseCaptureNotification(manager)
    val enabledInSettings = previouslyAllowedNotifications == false && allowed
    previouslyAllowedNotifications = allowed
    if (!allowed) return

    if (justGranted || enabledInSettings || !hasCaptureAction(manager)) {
      // The actionless start publishes the current session's notification, including its Cancel action.
      try {
        ContextCompat.startForegroundService(this, Intent(this, ScreenshotForegroundService::class.java))
      } catch (e: RuntimeException) {
        Log.w("MainActivity", "Capture notification unavailable", e)
        Toast.makeText(this, R.string.home_notification_failed, Toast.LENGTH_LONG).show()
      }
    }
  }

  private companion object {
    // The persistent Capture action belongs to this ScreenshotForegroundService channel.
    const val CAPTURE_CHANNEL = ScreenshotForegroundService.CHANNEL_ID
    const val ASKED_NOTIFICATIONS = "asked_for_capture_notifications"
  }
}
