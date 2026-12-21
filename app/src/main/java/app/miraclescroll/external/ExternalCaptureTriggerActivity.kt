package app.miraclescroll.external

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import app.miraclescroll.R
import app.miraclescroll.service.ScreenshotForegroundService
import app.miraclescroll.util.CaptureDiagnostics
import app.miraclescroll.util.PermissionManager

/** Exported launcher shortcuts and external requests always require a visible tap. */
class ExternalCaptureTriggerActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (intent.action != ACTION_EXTERNAL_CAPTURE) {
      finish()
      return
    }
    val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
      .setTitle("Start a long screenshot?")
      .setMessage("Miracle Scroll will capture the visible page and scroll it for you. Switch to the page you want during the countdown.")
      .setNegativeButton("Cancel") { _, _ -> finish() }
      .setOnCancelListener { finish() }
      .setPositiveButton("Start capture") { _, _ ->
        startActivity(Intent(this, TrustedCaptureActivity::class.java))
        finish()
      }.show()
    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
  }

  companion object {
    const val ACTION_EXTERNAL_CAPTURE = "app.miraclescroll.EXTERNAL_CAPTURE"
  }
}

/** Only the app, its immutable notification action and its tile can enter directly. */
class TrustedCaptureActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // The capture service handles a temporarily disconnected Accessibility service.
    if (!PermissionManager.isAccessibilityServiceEnabled(this)) {
      CaptureDiagnostics.recordError(this, "accessibility_disabled")
      Toast.makeText(this, R.string.capture_enable_accessibility, Toast.LENGTH_SHORT).show()
      PermissionManager.openAccessibilitySettings(this)
      finish()
      return
    }

    if (!PermissionManager.hasOverlayPermission(this)) {
      CaptureDiagnostics.recordError(this, "overlay_permission")
      Toast.makeText(this, R.string.capture_grant_overlay, Toast.LENGTH_SHORT).show()
      PermissionManager.requestOverlayPermission(this)
      finish()
      return
    }

    try {
      val serviceIntent = Intent(this, ScreenshotForegroundService::class.java).apply {
        action = ScreenshotForegroundService.ACTION_CAPTURE
        display?.displayId?.let { putExtra(ScreenshotForegroundService.EXTRA_DISPLAY_ID, it) }
      }
      ContextCompat.startForegroundService(this, serviceIntent)
    } catch (e: RuntimeException) {
      Log.e(TAG, "Failed to start capture service", e)
      CaptureDiagnostics.recordError(this, "start_capture_service")
      Toast.makeText(this, R.string.capture_start_failed, Toast.LENGTH_SHORT).show()
    }
    finish()
  }

  companion object {
    private const val TAG = "TrustedCapture"
  }
}
