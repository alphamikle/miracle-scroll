package app.miraclescroll.video

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import app.miraclescroll.R
import app.miraclescroll.licensing.AccessPolicy
import app.miraclescroll.billing.PremiumManager
import app.miraclescroll.gallery.GalleryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

internal object VideoActions {
  internal const val SHARE = "app.miraclescroll.SHARE_SCREENSHOT"

  fun create(context: Context, uri: Uri?) {
    val host = context.activity()
    if (host is ComponentActivity && !allowVideo(host)) return
    open(context, Intent(context, ScrollVideoActivity::class.java).setData(uri))
  }

  fun share(context: Context, uri: Uri) {
    open(context, Intent(context, ScrollVideoActivity::class.java).setAction(SHARE).setData(uri))
  }

  private fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
  }

  private fun open(context: Context, intent: Intent) {
    if (context.activity() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
  }

  // Anchor to the caller so the original action remains available for a second tap.
  private val noticeTag = Any()

  internal fun allowVideo(host: ComponentActivity, userTap: Boolean = true): Boolean {
    if (PremiumManager.access.canExportVideo) return true
    val parent = host.findViewById<View>(android.R.id.content)
    val visible = parent.findViewWithTag<View>(noticeTag)
    if (visible?.isShown == true) {
      if (userTap) visible.performClick()
      return false
    }
    val bar = Snackbar.make(parent, R.string.video_premium_message, 3500).setTextMaxLines(4)
    val observer = object : DefaultLifecycleObserver {
      override fun onPause(owner: LifecycleOwner) = bar.dismiss()
    }
    host.lifecycle.addObserver(observer)
    val restored = host.lifecycleScope.launch {
      PremiumManager.isPremium.first { AccessPolicy(it).canExportVideo }
      bar.dismiss()
    }
    bar.addCallback(object : Snackbar.Callback() {
      override fun onDismissed(snackbar: Snackbar, event: Int) {
        host.lifecycle.removeObserver(observer)
        restored.cancel()
      }
    })
    var opening = false
    val buy = View.OnClickListener {
      bar.dismiss()
      if (!opening && !PremiumManager.access.canExportVideo && !host.isFinishing) {
        opening = true
        PremiumManager.open(host)
      }
    }
    bar.setAction(R.string.video_premium_action, buy)
    bar.view.tag = noticeTag
    bar.view.setOnClickListener(buy)
    bar.show()
    return false
  }

  // Match the internal cache root from file_paths.xml, never the external cache or a gallery URI.
  internal fun isPrivateCapture(context: Context, uri: Uri): Boolean {
    val path = uri.pathSegments
    return uri.scheme == "content" && uri.authority == "${context.packageName}.fileprovider" &&
      path.size == 2 && path.first() == "shared_images" && '/' !in path.last() &&
      path.last().endsWith(".png", ignoreCase = true) && uri.query == null && uri.fragment == null
  }

  /** Only the capture share path may supply a private PNG instead of a published screenshot. */
  internal fun checkSource(context: Context, uri: Uri, sharing: Boolean) {
    if (sharing && isPrivateCapture(context, uri)) {
      val file = File(context.cacheDir, "shared/${uri.lastPathSegment}")
      require(file.isFile && contentUri(context, file) == uri)
    } else {
      require(GalleryStore(context).load().any { !it.video && it.uri == uri })
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")).use {
      BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, bounds)
    }
    require(bounds.outMimeType == "image/png" && bounds.outWidth > 0 && bounds.outHeight > 0)
  }

  internal fun contentUri(context: Context, file: File): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

  internal fun chooser(uri: Uri, mime: String): Intent {
    val send = Intent(Intent.ACTION_SEND).apply {
      type = mime
      putExtra(Intent.EXTRA_STREAM, uri)
      clipData = ClipData.newRawUri(null, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, null)
  }

  private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private const val LIFETIME_MS = 60 * 60 * 1000L
  private const val PREFIX = "miracle_scroll_"
  private val activeCaptures = mutableMapOf<String, Int>()

  // The private PNG can be the user's only copy while a purchase or chooser is in front.
  internal fun retainCapture(uri: Uri): () -> Unit {
    val name = requireNotNull(uri.lastPathSegment)
    synchronized(activeCaptures) { activeCaptures[name] = (activeCaptures[name] ?: 0) + 1 }
    return {
      synchronized(activeCaptures) {
        val count = (activeCaptures[name] ?: 1) - 1
        if (count > 0) activeCaptures[name] = count else activeCaptures.remove(name)
      }
    }
  }

  internal fun extendCaptureAccess(context: Context, uri: Uri) {
    require(isPrivateCapture(context, uri))
    val app = context.applicationContext
    io.launch {
      val file = File(app.cacheDir, "shared/${uri.lastPathSegment}")
      if (contentUri(app, file) == uri) file.setLastModified(System.currentTimeMillis())
    }
  }

  internal fun temporaryFile(context: Context): File {
    val directory = File(context.cacheDir, "shared")
    check(directory.mkdirs() || directory.isDirectory)
    return File.createTempFile(PREFIX, ".mp4", directory)
  }

  // A recipient can open the stream after the chooser and even our activity have closed.
  internal fun expire(file: File) {
    io.launch {
      file.setLastModified(System.currentTimeMillis())
      deleteWhenExpired(file)
    }
  }

  private suspend fun deleteWhenExpired(file: File) {
    while (file.isFile) {
      val age = (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
      if (age >= LIFETIME_MS) {
        val retained = synchronized(activeCaptures) { file.name in activeCaptures }
        if (!retained) {
          file.delete()
          return
        }
        delay(60_000L)
      } else {
        delay(LIFETIME_MS - age)
      }
    }
  }

  fun cleanup(context: Context) {
    val app = context.applicationContext
    io.launch {
      File(app.cacheDir, "shared").listFiles()?.forEach { file ->
        val movie = file.name.startsWith(PREFIX) && file.name.endsWith(".mp4")
        val capture = file.name.startsWith("miracle_scroll_") && file.name.endsWith(".png")
        if (movie || capture) launch { deleteWhenExpired(file) }
      }
    }
  }
}
