package app.miraclescroll.util

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object EditorSessionStore {

  private const val EDITOR_DIR = "editor"

  fun writeEditableSource(context: Context, bitmap: Bitmap): File {
    val directory = File(context.cacheDir, EDITOR_DIR).apply { mkdirs() }
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
    val file = File.createTempFile("editable_${timestamp}_", ".png", directory)
    var written = false
    try {
      if (!file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }) {
        throw IOException("Unable to encode editable screenshot")
      }
      written = true
      return file
    } finally {
      if (!written) file.delete()
    }
  }
}
