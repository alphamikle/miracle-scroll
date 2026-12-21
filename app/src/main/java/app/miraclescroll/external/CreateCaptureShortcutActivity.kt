package app.miraclescroll.external

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.miraclescroll.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Legacy shortcut provider for hosts that use ACTION_CREATE_SHORTCUT
 * (e.g., some shortcut pickers and automation apps).
 * Returns a shortcut that launches ExternalCaptureTriggerActivity.
 */
class CreateCaptureShortcutActivity : ComponentActivity() {
  @Suppress("DEPRECATION")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Log.d(TAG, "CreateCaptureShortcutActivity onCreate action=${intent?.action}")

    val launchIntent = Intent(this, ExternalCaptureTriggerActivity::class.java).apply {
      action = ExternalCaptureTriggerActivity.ACTION_EXTERNAL_CAPTURE
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    val title = getString(R.string.shortcut_capture_short)
    val iconRes = Intent.ShortcutIconResource.fromContext(this, R.mipmap.ic_launcher)
    val info = ShortcutInfo.Builder(this, "capture")
      .setShortLabel(title)
      .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
      .setIntent(launchIntent)
      .build()
    lifecycleScope.launch {
      val pinResult = withContext(Dispatchers.IO) {
        try {
          getSystemService(ShortcutManager::class.java)?.createShortcutResultIntent(info)
        } catch (error: RuntimeException) {
          Log.w(TAG, "Launcher could not create a pin request", error)
          null
        }
      }
      val result = (pinResult ?: Intent()).apply {
        putExtra(Intent.EXTRA_SHORTCUT_INTENT, launchIntent)
        putExtra(Intent.EXTRA_SHORTCUT_NAME, title)
        putExtra(Intent.EXTRA_SHORTCUT_ICON_RESOURCE, iconRes)
      }
      setResult(RESULT_OK, result)
      finish()
    }
  }

  companion object { private const val TAG = "CreateCaptureShortcut" }
}

