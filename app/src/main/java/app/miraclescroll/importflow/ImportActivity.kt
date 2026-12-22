package app.miraclescroll.importflow

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.miraclescroll.R
import app.miraclescroll.gallery.GalleryActivity
import app.miraclescroll.ui.theme.MiracleScrollTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ImportActivity : ComponentActivity() {
  companion object {
    private const val IMAGES = "app.miraclescroll.IMPORT_IMAGES"
    private const val RECORDING = "app.miraclescroll.IMPORT_RECORDING"

    @JvmStatic fun images(context: Context) = Intent(context, ImportActivity::class.java).setAction(IMAGES)
    @JvmStatic fun recording(context: Context) = Intent(context, ImportActivity::class.java).setAction(RECORDING)
  }

  private val model by viewModels<ImportModel>()
  private var picking = false
  private val imagesPicker = registerForActivityResult(PickMultipleVisualMedia()) { uris ->
    if (picking) model.picked(uris, false)
    picking = false
  }
  private val videoPicker = registerForActivityResult(PickVisualMedia()) { uri ->
    if (picking && uri != null) model.picked(listOf(uri), true)
    picking = false
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    model.displayId = display?.displayId
    enableEdgeToEdge()
    picking = savedInstanceState?.getBoolean("picking") == true
    if (!model.initialized) {
      if (savedInstanceState != null) {
        val recording = savedInstanceState.getBoolean("recording")
        val uris = savedInstanceState.getStringArrayList("selection").orEmpty().map(android.net.Uri::parse)
        model.receive(ImportRequest(recording, uris), recording)
      } else receive(intent)
    }
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        val result = model.state.first { it.published != null }
        startActivity(GalleryActivity.published(this@ImportActivity, requireNotNull(result.published)))
        finish()
      }
    }
    setContent {
      MiracleScrollTheme(dynamicColor = false) {
        ImportScreen(model, ::pick, ::finish)
      }
    }
  }

  override fun onResume() {
    super.onResume()
    model.displayId = display?.displayId
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    model.displayId = display?.displayId
  }

  override fun onSaveInstanceState(outState: Bundle) {
    val request = model.snapshot
    outState.putBoolean("recording", request.recording)
    outState.putStringArrayList("selection", ArrayList(request.uris.map { it.toString() }))
    outState.putBoolean("picking", picking)
    super.onSaveInstanceState(outState)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    receive(intent)
  }

  private fun receive(incoming: Intent) {
    val request = try {
      when (incoming.action) {
        IMAGES -> ImportRequest(false)
        RECORDING -> ImportRequest(true)
        else -> incoming.importRequest()
      }
    } catch (_: Exception) {
      null
    }
    if (model.receive(request, incoming.action == Intent.ACTION_SEND)) {
      picking = false
      setIntent(incoming)
    } else {
      Toast.makeText(this, R.string.import_busy, Toast.LENGTH_SHORT).show()
    }
  }

  private fun pick() {
    if (picking || model.state.value.busy) return
    picking = true
    try {
      if (model.state.value.recording) videoPicker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly))
      else imagesPicker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
    } catch (_: RuntimeException) {
      picking = false
      model.error(R.string.import_picker_failed)
    }
  }
}
