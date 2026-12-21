package app.miraclescroll.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import app.miraclescroll.R
import app.miraclescroll.external.ExternalCaptureTriggerActivity
import app.miraclescroll.util.CaptureDiagnostics
import app.miraclescroll.util.PermissionManager
import app.miraclescroll.util.captureLanguage

/**
 * Quick Settings tile to trigger long screenshot capture without requiring
 * notification permission, through the same capture action used by the shortcut.
 */
class QuickCaptureTileService : TileService() {

  override fun onTileAdded() {
    super.onTileAdded()
    CaptureTileInstallation.get(this).markInstalled()
  }

  override fun onTileRemoved() {
    super.onTileRemoved()
    CaptureTileInstallation.get(this).markRemoved()
  }

  override fun onStartListening() {
    super.onStartListening()
    val tile = qsTile ?: return
    // Android does not replay onTileAdded for a tile carried over from an older app version.
    CaptureTileInstallation.get(this).markInstalled()
    tile.label = captureLanguage().getString(R.string.qs_tile_label)
    tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_arrow_downward)
    tile.state = Tile.STATE_ACTIVE
    tile.updateTile()
  }

  override fun onClick() {
    super.onClick()
    CaptureTileInstallation.get(this).markInstalled()
    Log.d(TAG, "QS tile clicked")

    // The capture service handles a temporarily disconnected Accessibility service.
    if (!PermissionManager.isAccessibilityServiceEnabled(this)) {
      CaptureDiagnostics.recordError(this, "accessibility_disabled")
      toast(R.string.capture_enable_accessibility)
      launchAndCollapse(app.miraclescroll.CaptureConsentActivity.intent(this))
      return
    }

    if (!PermissionManager.hasOverlayPermission(this)) {
      CaptureDiagnostics.recordError(this, "overlay_permission")
      toast(R.string.capture_grant_overlay)
      launchAndCollapse(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
      return
    }

    val trigger = Intent(this, app.miraclescroll.external.TrustedCaptureActivity::class.java).apply {
      action = ExternalCaptureTriggerActivity.ACTION_EXTERNAL_CAPTURE
    }
    launchAndCollapse(trigger)
  }

  @Suppress("DEPRECATION")
  private fun launchAndCollapse(intent: Intent) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val locked = isLocked
    val launch = Runnable {
      try {
        when {
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            val activity = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(activity)
          }
          locked -> startActivity(intent)
          else -> startActivityAndCollapse(intent)
        }
      } catch (e: RuntimeException) {
        Log.e(TAG, "Failed to launch activity from Quick Settings", e)
        CaptureDiagnostics.recordError(this, "quick_settings_launch")
        toast(R.string.capture_start_failed)
      }
    }
    if (locked) unlockAndRun(launch) else launch.run()
  }

  private fun toast(@StringRes message: Int) {
    Toast.makeText(this, captureLanguage().getText(message), Toast.LENGTH_SHORT).show()
  }

  companion object {
    private const val TAG = "QuickCaptureTile"
  }
}

