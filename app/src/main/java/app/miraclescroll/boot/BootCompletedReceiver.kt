package app.miraclescroll.boot

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import app.miraclescroll.service.ScreenshotForegroundService

class BootCompletedReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
        intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
        intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    restoreCaptureNotification(context)
  }
}

/** Restore the ongoing entry point after Android recreates the process. Never starts a capture. */
internal fun restoreCaptureNotification(context: Context) {
  try {
    val notifications = context.getSystemService(NotificationManager::class.java)
    val channel = ScreenshotForegroundService.CHANNEL_ID
    if (!notifications.areNotificationsEnabled() ||
      notifications.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE ||
      notifications.activeNotifications.any {
        it.notification.channelId == channel && it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
      }
    ) return
    ContextCompat.startForegroundService(context, Intent(context, ScreenshotForegroundService::class.java))
  } catch (error: RuntimeException) {
    Log.w("CaptureNotification", "Android deferred the foreground service until the next user launch", error)
  }
}

