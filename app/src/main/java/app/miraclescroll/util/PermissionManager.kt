package app.miraclescroll.util

import android.app.Activity
import app.miraclescroll.CaptureConsentActivity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import app.miraclescroll.R
import app.miraclescroll.model.AccessibilityServiceState
import app.miraclescroll.service.ScrollAccessibilityService

object PermissionManager {

  const val REQUEST_CODE_NOTIFICATION = 1001
  const val REQUEST_CODE_OVERLAY = 1002
  const val REQUEST_CODE_MEDIA_PROJECTION = 1003

  fun hasNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      androidx.core.content.ContextCompat.checkSelfPermission(
        context,
        android.Manifest.permission.POST_NOTIFICATIONS
      ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } else {
      true // Not required for older versions
    }
  }

  fun requestNotificationPermission(activity: Activity) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      androidx.core.app.ActivityCompat.requestPermissions(
        activity,
        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
        REQUEST_CODE_NOTIFICATION
      )
    }
  }

  fun hasOverlayPermission(context: Context): Boolean {
    return Settings.canDrawOverlays(context)
  }

  fun requestOverlayPermission(context: Context) {
    val intent = Intent(
      Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
      Uri.parse("package:${context.packageName}")
    )
    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
    context.startActivity(intent)
  }

  fun hasStoragePermission(context: Context): Boolean {
    return true
  }

  fun requestStoragePermission(activity: Activity) {
    // MediaStore handles saves without a storage permission.
  }

  fun isAccessibilityServiceEnabled(context: Context): Boolean {
    if (!CaptureConsentActivity.accepted(context)) return false
    val component = ComponentName(context, ScrollAccessibilityService::class.java)
    val enabledServices = Settings.Secure.getString(
      context.contentResolver,
      Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    )
    return enabledServices?.split(':')?.any {
      ComponentName.unflattenFromString(it) == component
    } == true
  }

  fun getAccessibilityServiceState(context: Context): AccessibilityServiceState = when {
    !isAccessibilityServiceEnabled(context) -> AccessibilityServiceState.DISABLED
    ScrollAccessibilityService.currentBinding() == null -> AccessibilityServiceState.ENABLED_DISCONNECTED
    else -> AccessibilityServiceState.CONNECTED
  }

  internal class SettingsScreen(val packageName: String?)

  internal fun openAccessibilitySettings(context: Context, requireKnownHandler: Boolean = false): SettingsScreen? {
    if (!CaptureConsentActivity.accepted(context)) {
      context.startActivity(CaptureConsentActivity.intent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      return SettingsScreen(context.packageName)
    }
    for (action in listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_SETTINGS)) {
      val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        val component = intent.resolveActivity(context.packageManager)
        // A retained capture must be able to exclude the Settings host on return.
        if (requireKnownHandler && component == null) continue
        if (component != null) intent.component = component
        context.startActivity(intent)
        return SettingsScreen(component?.packageName)
      } catch (error: ActivityNotFoundException) {
        Log.w("PermissionManager", "Settings activity unavailable for $action", error)
      } catch (error: SecurityException) {
        Log.w("PermissionManager", "Settings activity denied for $action", error)
      }
    }
    Toast.makeText(context.captureLanguage(), R.string.capture_recovery_settings_unavailable, Toast.LENGTH_LONG).show()
    return null
  }

}
