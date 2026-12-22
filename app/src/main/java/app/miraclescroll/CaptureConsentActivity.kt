package app.miraclescroll

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Explicit agreement is independent of the system setting. */
class CaptureConsentActivity : ComponentActivity() {
  companion object {
    private const val KEY = "screen_capture_disclosure_v1"
    private fun preferences(context: Context) =
      context.getSharedPreferences("capture_consent", Context.MODE_PRIVATE)

    fun accepted(context: Context) = preferences(context).getBoolean(KEY, false)

    fun intent(context: Context): Intent = if (accepted(context))
      Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    else Intent(context, CaptureConsentActivity::class.java)
  }

  private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
    setResult(Activity.RESULT_OK)
    finish()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    launched = savedInstanceState?.getBoolean("launched") == true
    if (launched) return
    MaterialAlertDialogBuilder(this)
      .setTitle("Allow screen capture and scrolling?")
      .setMessage("Miracle Scroll uses Android’s Accessibility Service to take screenshots and scroll for you. While enabled, it uses recent taps, focus and scrolling to locate the right area. It captures the screen only when you request it. Your screen may contain private information.\n\nWhen text editing is unlocked, Miracle Scroll also saves visible text and its position privately on this device for editing. Screen content is processed on your device and isn’t sent to us. Saved images go to your gallery. You choose what to share.\n\nYou can turn the service off in Accessibility settings. Importing images and recordings works without it.")
      .setNegativeButton("Not now") { _, _ -> finish() }
      .setOnCancelListener { finish() }
      .setPositiveButton("Agree and continue") { _, _ ->
        preferences(this).edit().putBoolean(KEY, true).apply()
        launched = true
        try {
          settings.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: android.content.ActivityNotFoundException) {
          unavailable()
        } catch (_: SecurityException) {
          unavailable()
        }
      }.show()
  }

  private var launched = false
  private fun unavailable() {
    Toast.makeText(this, R.string.capture_recovery_settings_unavailable, Toast.LENGTH_LONG).show()
    finish()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    outState.putBoolean("launched", launched)
    super.onSaveInstanceState(outState)
  }
}
