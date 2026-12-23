package app.miraclescroll.importflow

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import app.miraclescroll.ui.theme.NoticeHost
import app.miraclescroll.ui.theme.NoticeState
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import app.miraclescroll.R
import app.miraclescroll.gallery.GalleryActivity
import app.miraclescroll.ui.theme.MiracleScrollTheme

class ImportActivity : ComponentActivity() {
  private val notices = NoticeState()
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
        val published = savedInstanceState.getString("published")?.let(android.net.Uri::parse)
        model.restore(ImportRequest(recording, uris), published)
      } else receive(intent)
    }
    setContent {
      MiracleScrollTheme(dynamicColor = false) {
        NoticeHost(notices) { ImportScreen(model, ::pick, ::finish, ::openGallery) }
      }
    }
  }

  private fun openGallery() {
    if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
    val uri = model.state.value.published ?: return
    startActivity(GalleryActivity.published(this, uri))
    finish()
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
    outState.putString("published", model.state.value.published?.toString())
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
      notices.show(R.string.import_busy)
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
