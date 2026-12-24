package app.miraclescroll.editor

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.net.Uri
import app.miraclescroll.gallery.GalleryActivity
import app.miraclescroll.gallery.GalleryStore
import app.miraclescroll.gallery.withPng
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import app.miraclescroll.ui.theme.notice
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.ContentLoadingProgressBar
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.miraclescroll.R
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.editor.text.CaptureTextStore
import app.miraclescroll.editor.text.TextDocument
import app.miraclescroll.util.FinalImageExporter
import app.miraclescroll.util.PermissionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class EditorActivity : ComponentActivity() {
  companion object {
    fun fromGallery(context: Context, uri: Uri): Intent =
      Intent(context, EditorActivity::class.java).setData(uri)

    private const val EXTRA_SOURCE_PATH = "source_path"
    private const val EXTRA_APPLY_WATERMARK = "apply_watermark"
    private const val EXTRA_FOCUS_ROW = "focus_row"
    private const val EXTRA_FOCUS_COLUMN = "focus_column"
    private const val STATE_CONFIRM_DISCARD = "confirm_discard"
    private const val STATE_REVIEW_CUTOUTS = "review_cutouts"
    private const val STATE_TEXT_SESSION = "text_edit_session"
    private const val STATE_OBJECT_SESSION = "object_editor_session"
    private const val TEXT_ACCESS_LOST = "premium_unavailable"

    /** [focusRow] and [focusColumn] are zero-based coordinates in the untrimmed source PNG. */
    @JvmOverloads
    fun createIntent(
      context: Context, sourceFile: File, applyWatermark: Boolean, focusRow: Int? = null, focusColumn: Int? = null
    ): Intent = Intent(context, EditorActivity::class.java).apply {
      putExtra(EXTRA_SOURCE_PATH, sourceFile.absolutePath)
      putExtra(EXTRA_APPLY_WATERMARK, applyWatermark)
      if (focusRow != null) putExtra(EXTRA_FOCUS_ROW, focusRow)
      if (focusColumn != null) putExtra(EXTRA_FOCUS_COLUMN, focusColumn)
    }
  }

  private val session by viewModels<CropEditorSession>()
  private val premium get() = session.premium
  private val crop by lazy { findViewById<LongScreenshotCropView>(R.id.cropImageView) }
  private lateinit var premiumNotice: EditorPremiumNotice
  private lateinit var cutoutControls: CutoutControls
  private lateinit var textController: InlineTextController
  private lateinit var objectControls: EditorObjectControls
  private val export by lazy { findViewById<android.widget.ImageButton>(R.id.btnExportEditor) }
  private val dimensions by lazy { findViewById<TextView>(R.id.cropDimensions) }
  private val emptyMessage by lazy { findViewById<TextView>(R.id.cropEmptyMessage) }
  private var restoredCrop: Bundle? = null
  private var boundImage: LongScreenshotCropView.Image? = null
  private var watermark = false
  private var showHint = false
  private var restoreDiscardDialog = false
  private var discardDialog: AlertDialog? = null
  private var reviewDialog: AlertDialog? = null
  private var openFailedDialog: AlertDialog? = null
  private var lostTextChanges = false
  private var lostObjectChanges = false
  private val textReviewRequired get() = lostTextChanges || session.textState.requiresReview
  private val reviewRequired get() = textReviewRequired || session.cutoutReviewRequired || lostObjectChanges

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setTitle(R.string.crop_title)
    val path = intent.getStringExtra(EXTRA_SOURCE_PATH)
    val source = intent.data
    if (path.isNullOrBlank() && source == null) {
      toast(getString(R.string.crop_open_failed))
      finish()
      return
    }
    setContentView(R.layout.activity_editor)
    installEditorGlass(entering = savedInstanceState == null)
    if (Build.VERSION.SDK_INT >= 34) {
      overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, android.R.anim.fade_in, android.R.anim.fade_out)
    }
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.cropRoot)) { root, insets ->
      val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
        WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
      root.setPadding(safe.left, safe.top, safe.right, safe.bottom)
      WindowInsetsCompat.CONSUMED
    }
    // A gallery item already contains the exact signature chosen at publication.
    watermark = source == null && (intent.getBooleanExtra(EXTRA_APPLY_WATERMARK, false) ||
      EditorCaptureSource.fromHandoff(this, File(requireNotNull(path))) != null)
    restoredCrop = savedInstanceState?.getBundle("crop")
    val marker = savedInstanceState?.getString(STATE_OBJECT_SESSION)
    lostObjectChanges = marker != null && marker != session.editor.sessionId
    val textMarker = savedInstanceState?.getString(STATE_TEXT_SESSION)
    if (textMarker == TEXT_ACCESS_LOST) session.textState.requiresReview = true
    else lostTextChanges = textMarker != null && textMarker != session.textSession
    if (savedInstanceState?.getBoolean(STATE_REVIEW_CUTOUTS) == true) session.cutoutReviewRequired = true
    restoreDiscardDialog = !reviewRequired && savedInstanceState?.getBoolean(STATE_CONFIRM_DISCARD) == true
    val preferences = getPreferences(MODE_PRIVATE)
    showHint = savedInstanceState?.getBoolean("hint") ?: !preferences.getBoolean("seen_crop_hint", false)
    findViewById<View>(R.id.cropHint).isVisible = showHint

    premiumNotice = EditorPremiumNotice(this, premium)
    cutoutControls = CutoutControls(this, crop, premium, premiumNotice)
    textController = InlineTextController(this, crop, session, premiumNotice, ::updateControls, ::stepHistory)
    objectControls = EditorObjectControls(this, crop, session, ::updateControls, ::stepHistory)
    bindActions()
    setBusy(true, R.string.crop_loading)
    if (source != null) session.openGallery(source) else session.open(File(requireNotNull(path)))
    lifecycleScope.launch {
      premium.collect {
        syncEditAccess()
        if (watermark) crop.refreshWatermarkHeight()
        updateControls()
        reviewIfNeeded()
      }
    }
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        session.state.collect(::render)
      }
    }
  }

  private fun bindActions() {
    findViewById<View>(R.id.btnCloseEditor).setOnClickListener { requestClose() }
    onBackPressedDispatcher.addCallback(this) {
      val dialog = discardDialog
      if (dialog?.isShowing == true) dialog.cancel()
      else if (!textController.back() && !objectControls.back()) requestClose()
    }
    findViewById<android.widget.ImageButton>(R.id.btnCloseEditor).setColorFilter(getColor(R.color.palette_text))
    export.setColorFilter(getColor(R.color.palette_ink))
    val save = PermissionManager.hasStoragePermission(this)
    export.contentDescription = getString(if (save) R.string.crop_save else R.string.crop_share)
    export.setImageResource(if (save) R.drawable.editor_check else R.drawable.flow_share_24)
    export.setOnClickListener {
      syncEditAccess()
      if (reviewRequired) {
        updateControls()
        reviewIfNeeded()
        return@setOnClickListener
      }
      if (!textController.finishEditing() || !objectControls.finishEditing()) return@setOnClickListener
      crop.getCrop()?.let { session.export(it, watermark) }
    }
    val detailProgress = findViewById<ContentLoadingProgressBar>(R.id.cropDetailProgress)
    val detailRetry = findViewById<Button>(R.id.cropRetryDetail)
    detailRetry.setOnClickListener { crop.retryDetails() }
    crop.onDetailStatus = { status ->
      if (status == CropTileLayer.Status.LOADING) detailProgress.show() else detailProgress.hide()
      detailRetry.isVisible = status == CropTileLayer.Status.ERROR
    }
    // Relayout after the finger lifts. Wrapping a live row count must not move the canvas
    // underneath a held handle. Rendering, native row selection and export state still update.
    crop.onSelectionDragChanged = findViewById<ViewGroup>(R.id.cropRoot)::suppressLayout
    crop.onGeometryCommit = { before, after ->
      session.cropHistory.record(before, after)
      session.history.record(EditorChange.CROP)
      objectControls.historyChanged()
    }
    crop.onCutoutsCleared = { session.cutoutReviewRequired = true }
    crop.onCutoutAccessRevoked = {
      session.cropHistory.clear()
      session.history.forget(EditorChange.CROP)
      objectControls.historyChanged()
    }
    crop.onControlsChanged = {
      if (crop.selection != null) session.hasCutouts = crop.cutouts.isNotEmpty()
      updateControls()
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    if (boundImage != null) syncEditAccess() else session.syncPremiumAccess()
    outState.putBoolean(STATE_REVIEW_CUTOUTS, session.cutoutReviewRequired)
    outState.putBundle("crop", if (boundImage != null) crop.saveCropState() else restoredCrop)
    outState.putBoolean("hint", showHint)
    outState.putBoolean(STATE_CONFIRM_DISCARD, restoreDiscardDialog || discardDialog?.isShowing == true)
    if (lostObjectChanges) outState.putString(STATE_OBJECT_SESSION, "")
    else if (session.editor.objects.items.isNotEmpty()) outState.putString(STATE_OBJECT_SESSION, session.editor.sessionId)
    // Never serialize screenshot text, drafts or patches into Android saved state.
    // A recreated process must not silently export the original wording.
    if (session.textState.requiresReview) outState.putString(STATE_TEXT_SESSION, TEXT_ACCESS_LOST)
    else if (lostTextChanges) outState.putString(STATE_TEXT_SESSION, "")
    else if (session.document.edits.isNotEmpty() || session.textState.hasDraftChanges(session.document)) {
      outState.putString(STATE_TEXT_SESSION, session.textSession)
    }
  }

  override fun onDestroy() {
    if (::objectControls.isInitialized) objectControls.destroy()
    if (::textController.isInitialized) textController.destroy()
    reviewDialog?.dismiss()
    openFailedDialog?.dismiss()
    discardDialog?.dismiss()
    super.onDestroy()
  }

  @Suppress("DEPRECATION")
  override fun finish() {
    super.finish()
    if (Build.VERSION.SDK_INT < 34) overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
  }

  private fun requestClose() {
    if (isFinishing || isDestroyed) return
    val state = session.state.value
    restoreDiscardDialog = false
    if (state.canDiscard) {
      showDiscardDialog()
    } else if (state is CropEditorSession.State.Editing && state.exporting) {
      findViewById<View>(R.id.cropRoot).notice(getString(R.string.crop_exporting)).show()
    }
  }

  private fun showDiscardDialog() {
    if (discardDialog?.isShowing == true) return
    premiumNotice.dismiss()
    val editingCopy = intent.data != null
    discardDialog = MaterialAlertDialogBuilder(this)
      .setTitle(if (editingCopy) R.string.crop_discard_edits else R.string.crop_discard_title)
      .setMessage(if (editingCopy) R.string.crop_original_safe else R.string.crop_discard_message)
      .setNegativeButton(R.string.crop_keep_editing, null)
      .setPositiveButton(R.string.crop_discard) { _, _ ->
        if (session.state.value.canDiscard) {
          session.discard()
          finish()
        }
      }
      .setOnDismissListener {
        if (discardDialog === it) discardDialog = null
        if (session.state.value == CropEditorSession.State.OpenFailed) showOpenFailedDialog()
        else reviewIfNeeded()
      }
      .show()
    discardDialog?.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus()
  }

  private fun syncEditAccess() {
    session.syncPremiumAccess()
    crop.setCutoutsEnabled(PremiumManager.access.canCut && !session.cutoutReviewRequired)
  }

  private fun reviewIfNeeded() {
    if (!reviewRequired || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
    val state = session.state.value as? CropEditorSession.State.Editing ?: return
    if (state.exporting || state.result is FinalImageExporter.Result.Saved ||
      state.result == FinalImageExporter.Result.Shared || reviewDialog?.isShowing == true ||
      discardDialog?.isShowing == true) return
    val reviewingText = textReviewRequired
    val reviewingCutouts = session.cutoutReviewRequired
    val reviewingObjects = lostObjectChanges
    val messages = buildList {
      if (reviewingText) add(getString(if (session.textState.requiresReview)
        R.string.text_premium_access_changed else R.string.text_restore_message))
      if (reviewingCutouts) add(getString(R.string.crop_cutout_access_changed))
      if (reviewingObjects) add("The editor restarted and could not restore its objects or privacy regions. Review the image and restore any redactions before saving.")
    }
    premiumNotice.dismiss()
    reviewDialog = MaterialAlertDialogBuilder(this)
      .setTitle(if (reviewingText) R.string.text_restore_title else R.string.crop_title)
      .setMessage(messages.joinToString("\n\n"))
      .setCancelable(false)
      .setNegativeButton(R.string.crop_close) { _, _ -> showDiscardDialog() }
      .setPositiveButton(R.string.text_restore_review) { _, _ ->
        // Access can change while the dialog is open. Check again before unblocking export.
        if (reviewingText) {
          lostTextChanges = false
          session.textState.requiresReview = false
        }
        if (reviewingCutouts) session.cutoutReviewRequired = false
        if (reviewingObjects) lostObjectChanges = false
        syncEditAccess()
        updateControls()
      }
      .setOnDismissListener {
        if (reviewDialog === it) reviewDialog = null
        if (discardDialog?.isShowing != true) reviewIfNeeded()
      }
      .show()
  }

  private fun showOpenFailedDialog() {
    if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
      openFailedDialog?.isShowing == true || discardDialog?.isShowing == true) return
    openFailedDialog = MaterialAlertDialogBuilder(this)
      .setTitle(R.string.crop_open_failed)
      .setCancelable(false)
      .setNegativeButton(R.string.crop_discard) { _, _ -> showDiscardDialog() }
      .setPositiveButton(R.string.flow_retry) { _, _ -> session.retryOpen() }
      .setOnDismissListener {
        if (openFailedDialog === it) openFailedDialog = null
        if (session.state.value == CropEditorSession.State.OpenFailed) showOpenFailedDialog()
      }
      .show()
  }

  private fun render(state: CropEditorSession.State) {
    if (isFinishing) return
    when (state) {
      CropEditorSession.State.Loading -> setBusy(true, R.string.crop_loading)
      CropEditorSession.State.OpenFailed -> {
        if (session.canRetryLiveSource) {
          setBusy(false, R.string.crop_loading)
          if (!restoreDiscardDialog) showOpenFailedDialog()
        } else {
          toast(getString(R.string.crop_open_failed))
          finish()
        }
      }
      is CropEditorSession.State.Editing -> {
        if (boundImage !== state.image) {
          fun coordinate(key: String) = if (intent.hasExtra(key)) intent.getIntExtra(key, 0) else null
          boundImage = state.image
          // showImage restores the draft using the current entitlement, including after process death.
          syncEditAccess()
          crop.showImage(
            state.image, watermark, focusRow = coordinate(EXTRA_FOCUS_ROW),
            saved = restoredCrop, focusColumn = coordinate(EXTRA_FOCUS_COLUMN)
          )
          textController.bind(state.image)
          objectControls.bind(state.image, showHint)
          restoredCrop = null
          if (showHint) getPreferences(MODE_PRIVATE).edit().putBoolean("seen_crop_hint", true).apply()
        }
        setBusy(state.exporting, R.string.crop_exporting)
        reviewIfNeeded()
        when (val result = state.result) {
          is FinalImageExporter.Result.Saved -> {
            setResult(RESULT_OK, Intent().setData(result.capture.uri))
            if (intent.data != null) startActivity(GalleryActivity.published(this, result.capture.uri))
            else toast(getString(R.string.crop_saved))
            finish()
          }
          FinalImageExporter.Result.Shared -> finish()
          is FinalImageExporter.Result.Error -> {
            findViewById<View>(R.id.cropRoot).notice(result.message).show()
            session.dismissError()
          }
          null -> Unit
        }
      }
    }
    if (state != CropEditorSession.State.OpenFailed) openFailedDialog?.dismiss()
    if (!state.canDiscard) discardDialog?.dismiss()
    if (restoreDiscardDialog && !reviewRequired && state != CropEditorSession.State.Loading) {
      restoreDiscardDialog = false
      if (state.canDiscard) showDiscardDialog()
    }
  }

  private fun setBusy(busy: Boolean, label: Int) {
    crop.isEnabled = !busy
    val overlay = findViewById<View>(R.id.progressOverlay)
    if (busy) {
      findViewById<TextView>(R.id.cropProgressLabel).setText(label)
      overlay.animate().cancel()
      overlay.alpha = 1f
      overlay.isVisible = true
      overlay.isClickable = true
    } else if (overlay.isVisible) {
      // Release input immediately, including while the loading veil is dissolving.
      overlay.isClickable = false
      overlay.animate().alpha(0f).setDuration(150).withEndAction { overlay.isVisible = false }.start()
    }
    updateControls()
  }

  private fun updateControls() {
    val selection = crop.selection
    val enabled = crop.isEnabled && selection != null && !reviewRequired
    val cutouts = crop.cutouts
    cutoutControls.update(enabled, cutouts)
    val empty = selection?.keptHeight == 0
    textController.setEnabled(enabled && !empty)
    if (::objectControls.isInitialized) objectControls.setEnabled(enabled && !empty, crop.onTextTap != null)
    premiumNotice.update()
    emptyMessage.isVisible = empty
    export.isEnabled = enabled && !empty && session.editor.scan.value !is EditorScanStatus.Scanning
    export.alpha = if (export.isEnabled) 1f else .38f
    export.stateDescription = when {
      empty -> emptyMessage.text
      session.editor.scan.value is EditorScanStatus.Scanning -> "Privacy scan in progress"
      else -> null
    }
    if (selection != null) dimensions.text = getString(
      R.string.crop_output_size, selection.width, selection.outputHeight
    )
  }

  private fun stepHistory(undo: Boolean): Boolean {
    if (!crop.isEnabled || reviewRequired || !session.stepHistory(undo, crop::applyGeometry)) return false
    session.editor.reviewAfterHistory()
    crop.invalidate()
    textController.historyChanged()
    objectControls.historyChanged()
    return true
  }

  private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}

/** A rotation reconnects to the same preview and the same pending gallery write. */
internal class CropEditorSession(application: Application) : AndroidViewModel(application) {
  sealed interface State {
    val canDiscard: Boolean get() = when (this) {
      Loading, OpenFailed -> true
      is Editing -> !exporting && (result == null || result is FinalImageExporter.Result.Error)
    }

    data object Loading : State
    data object OpenFailed : State
    data class Editing(
      val image: LongScreenshotCropView.Image,
      val exporting: Boolean = false,
      val result: FinalImageExporter.Result? = null
    ) : State
  }

  private val mutableState = MutableStateFlow<State>(State.Loading)
  val state = mutableState.asStateFlow()
  val premium = PremiumManager.isPremium
  val history = EditorHistory()
  val cropHistory = EditorCropHistory()
  val document = TextDocument().apply { onCommit = { history.record(EditorChange.TEXT, it) } }
  val editor = EditorToolState(EditorObjects().apply { onCommit = { history.record(EditorChange.OBJECT) } })
  fun textEditsAllowed(): Boolean = PremiumManager.access.canEditText
  fun scan(image: LongScreenshotCropView.Image) {
    val current = mutableState.value as? State.Editing ?: return
    if (current.image !== image || current.exporting) return
    val text = if (textEditsAllowed()) document.edits else emptyList()
    // Read the composed document beneath the privacy layer so an existing mask cannot hide a match.
    val visible = editor.objects.items.filterNot { it.tool.isRegion }
    val plan = if (text.isEmpty() && visible.isEmpty()) null else EditorRenderPlan(image.width, image.height, text, visible)
    editor.scan(getApplication<Application>(), image, viewModelScope, plan)
  }
  val textState = InlineTextState()
  val textSession = java.util.UUID.randomUUID().toString()
  private var opened = false
  private var galleryCopy: File? = null
  private var opening: Job? = null
  private var liveSource: EditorCaptureSource? = null
  val canRetryLiveSource get() = liveSource != null
  var hasCutouts = false
  var cutoutReviewRequired = false
  private var indexing: Job? = null
  private val revocations = AtomicLong()
  private var lastGrant = PremiumManager.access.canEditText

  init {
    viewModelScope.launch {
      premium.collect { syncPremiumAccess() }
    }
  }

  fun stepHistory(undo: Boolean, applyCrop: (EditorCropSnapshot) -> Boolean): Boolean =
    history.step(undo) { change ->
      when (change) {
        EditorChange.CROP -> cropHistory.step(undo, applyCrop)
        EditorChange.OBJECT -> {
          val objects = editor.objects
          val available = if (undo) objects.canUndo else objects.canRedo
          if (available) {
            if (undo) objects.undo() else objects.redo()
          }
          available
        }
        EditorChange.TEXT -> {
          val available = textEditsAllowed() && if (undo) document.canUndo else document.canRedo
          if (available) {
            if (undo) document.undo() else document.redo()
          }
          available
        }
      }
    }

  fun syncPremiumAccess() {
    val access = PremiumManager.access
    if (!access.canCut && hasCutouts) cutoutReviewRequired = true
    val granted = access.canEditText
    val previousGrant = lastGrant
    lastGrant = granted
    if (granted) return
    if (previousGrant) revocations.incrementAndGet()
    if (!previousGrant && !textState.active && document.edits.isEmpty() && !document.canRedo) return
    if (textState.hasDraftChanges(document) || document.edits.isNotEmpty()) textState.requiresReview = true
    textState.active = false
    textState.draft = null
    textState.target = null
    document.clear()
    history.forget(EditorChange.TEXT)
  }

  fun premiumAccess(): () -> Boolean = accessGuard { it.canEditText }

  private fun accessGuard(allowed: (AccessPolicy) -> Boolean): () -> Boolean {
    val grantAtStart = allowed(PremiumManager.access)
    val revision = revocations.get()
    return { grantAtStart && allowed(PremiumManager.access) && revocations.get() == revision }
  }

  fun openGallery(uri: Uri) {
    if (opened) return
    opened = true
    document.attach(uri)
    val app = getApplication<Application>()
    val file = File(app.cacheDir, "editor/gallery-${java.util.UUID.randomUUID()}.png")
    galleryCopy = file
    viewModelScope.launch {
      val job = coroutineContext
      val image = readBitmap("open gallery screenshot") {
        val item = GalleryStore(app).load().firstOrNull { !it.video && it.uri == uri }
          ?: return@readBitmap null
        file.parentFile?.mkdirs()
        if (!item.supportsTools) return@readBitmap null
        try {
          app.contentResolver.withPng(uri) { input, header ->
            if (!header.supportsTools || file.parentFile!!.usableSpace <= header.bytes) return@readBitmap null
            file.outputStream().use { output ->
              val buffer = ByteArray(65536)
              var remaining = header.bytes
              while (remaining > 0) {
                job.ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                check(count > 0)
                remaining -= count
                output.write(buffer, 0, count)
              }
            }
          }
          job.ensureActive()
          LongScreenshotCropView.Image.openGallery(file) { job.ensureActive() }
        } finally {
          if (!job[kotlinx.coroutines.Job]!!.isActive) file.delete()
        }
      }
      display(image)
    }
  }

  override fun onCleared() {
    galleryCopy?.let { file ->
      CaptureTextStore.remove(file)
      file.delete()
    }
    super.onCleared()
  }

  fun open(file: File) {
    if (opened) return
    opened = true
    liveSource = EditorCaptureSource.fromHandoff(getApplication<Application>(), file)
    openFile(file)
  }

  fun retryOpen() {
    val source = liveSource ?: return
    if (state.value == State.OpenFailed) openFile(source.handoff)
  }

  private fun openFile(file: File) {
    mutableState.value = State.Loading
    val source = liveSource
    opening = viewModelScope.launch {
      val preview = readBitmap("open crop source") {
        LongScreenshotCropView.Image.decode(source?.retain() ?: file)
      }
      display(preview)
    }
  }

  fun discard() {
    editor.cancelScan()
    val source = liveSource ?: return
    val pending = opening
    // Wait for a pending retention operation so it cannot recreate a discarded source.
    if (pending == null) source.remove()
    else {
      pending.invokeOnCompletion { source.remove() }
      pending.cancel()
    }
  }

  private fun display(image: LongScreenshotCropView.Image?) {
    mutableState.value = if (image == null) State.OpenFailed else State.Editing(image)
    if (image != null && image.snapIndex == null) {
      indexing = viewModelScope.launch(Dispatchers.IO) {
        image.prepareSnapping { ensureActive() }
      }
    }
  }

  private class ExportAccessChanged(val messageId: Int) : CancellationException()

  fun export(crop: LongScreenshotCropView.Crop, watermark: Boolean) {
    val current = mutableState.value as? State.Editing ?: return
    syncPremiumAccess()
    if (current.exporting || current.result != null || textState.requiresReview || cutoutReviewRequired ||
      editor.scan.value is EditorScanStatus.Scanning) return
    val edits = document.edits
    val objects = editor.objects.items
    val stillGranted = premiumAccess()
    val canCut = accessGuard { it.canCut }
    mutableState.value = current.copy(exporting = true)
    viewModelScope.launch {
      // Release the native scan strip before allocating the export bitmap.
      indexing?.cancel()
      indexing?.join()
      indexing = null
      val context = getApplication<Application>()
      val exportContext = coroutineContext
      val checkActive: () -> Unit = {
        exportContext.ensureActive()
        if (edits.isNotEmpty() && !stillGranted()) throw ExportAccessChanged(R.string.text_premium_export_blocked)
        if (crop.usesCutouts && !canCut()) {
          throw ExportAccessChanged(R.string.crop_cutout_access_changed)
        }
      }
      val result = try {
        readBitmap("export crop") {
          checkActive()
          val saved = if (objects.isNotEmpty()) {
            crop.exportObjects(context, edits, objects, watermark || liveSource != null, checkActive)
          } else if (current.image.streamed) {
            // Gallery inputs already contain their watermark.
            check(!watermark && liveSource == null)
            crop.exportRows(context, edits, checkActive)
          } else crop.withBitmap(checkActive, edits) { bitmap ->
            FinalImageExporter.export(context, bitmap, watermark || liveSource != null, checkActive = checkActive)
          }
          saved?.also { result ->
            if (result is FinalImageExporter.Result.Saved) {
              if (objects.isEmpty() && stillGranted()) {
                document.saveMetadata(context, current.image, crop.rows, edits, result, stillGranted)
              }
              liveSource?.remove()
            }
          }
        }
      } catch (changed: ExportAccessChanged) {
        FinalImageExporter.Result.Error(context.getString(changed.messageId))
      } ?: FinalImageExporter.Result.Error(context.getString(R.string.crop_export_failed))
      mutableState.value = current.copy(result = result)
    }
  }

  fun dismissError() {
    val current = mutableState.value as? State.Editing ?: return
    if (current.result is FinalImageExporter.Result.Error) display(current.image)
  }

  private suspend fun <T> readBitmap(operation: String, block: () -> T?): T? = try {
    withContext(Dispatchers.IO) { block() }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (e: Exception) {
    Log.e("EditorActivity", "Could not $operation", e)
    null
  } catch (e: OutOfMemoryError) {
    Log.e("EditorActivity", "Could not allocate memory to $operation", e)
    null
  }
}
