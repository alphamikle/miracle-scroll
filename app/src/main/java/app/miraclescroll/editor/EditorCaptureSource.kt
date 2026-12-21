package app.miraclescroll.editor

import android.content.Context
import android.content.Intent
import android.system.ErrnoException
import android.system.Os
import android.util.AtomicFile
import app.miraclescroll.editor.text.CaptureTextStore
import java.io.File
import java.io.IOException

/** Retain a live capture across cache eviction and editor process recreation. */
internal class EditorCaptureSource private constructor(val handoff: File, val retained: File) {
  companion object {
    fun fromHandoff(context: Context, file: File): EditorCaptureSource? {
      val dir = File(context.cacheDir, "editor")
      if (file.parentFile != dir || !isHandoffName(file)) return null
      return EditorCaptureSource(file, File(directory(context), file.name))
    }

    fun latestRetained(context: Context): EditorCaptureSource? {
      val file = directory(context).listFiles()
        ?.filter { isHandoffName(it) && it.isFile && it.length() > 0 }
        ?.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
        ?: return null
      return EditorCaptureSource(File(context.cacheDir, "editor/${file.name}"), file)
    }

    private fun isHandoffName(file: File) = file.name.startsWith("editable_") && file.extension == "png"

    fun directory(context: Context): File = File(context.noBackupFilesDir, "editor")
  }

  fun prepareEditorIntent(context: Context, focusRow: Int?, focusColumn: Int?): Intent =
    EditorActivity.createIntent(context, handoff, applyWatermark = true, focusRow = focusRow, focusColumn = focusColumn)
      .also { retain() }

  fun recoveryIntent(context: Context): Intent = EditorActivity.createIntent(context, handoff, applyWatermark = true)

  fun retain(): File {
    if (retained.isFile && retained.length() > 0) return retained
    val size = handoff.length()
    if (size <= 0) throw IOException("Editable capture is empty or missing")
    retained.parentFile?.mkdirs()
    try {
      // Both paths belong to the app. Linking keeps one set of pixels on disk.
      Os.link(handoff.path, retained.path)
    } catch (_: ErrnoException) {
      if (!retained.isFile || retained.length() != size) {
        val copy = AtomicFile(retained)
        handoff.inputStream().use { input ->
          val output = copy.startWrite()
          try {
            input.copyTo(output)
            copy.finishWrite(output)
          } catch (failure: Throwable) {
            copy.failWrite(output)
            throw failure
          }
        }
      }
    }
    if (!retained.isFile || retained.length() != size) throw IOException("Editable capture was not retained")
    return retained
  }

  fun remove() {
    CaptureTextStore.remove(handoff)
    handoff.delete()
    AtomicFile(retained).delete()
  }
}
