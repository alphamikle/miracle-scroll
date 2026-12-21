package app.miraclescroll.importflow

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.MediaStore.Images.ImageColumns.DATE_TAKEN
import android.provider.OpenableColumns.DISPLAY_NAME
import java.time.LocalDateTime
import java.time.ZoneId

/** Creation time is a search hint. Copied files can have new modification
 * dates and shared files need not expose metadata at all. */
internal object ScreenshotDates {
  private val stamp = Regex("""(?<!\d)(20\d\d)[-_]?(\d\d)[-_]?(\d\d)[ T_-](\d\d)[-_:]?(\d\d)[-_:]?(\d\d)(?:[._-](\d{3}))?(?!\d)""")

  fun fromName(name: String): Long? {
    val parts = stamp.find(name)?.groupValues ?: return null
    return runCatching {
      LocalDateTime.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt(),
        parts[4].toInt(), parts[5].toInt(), parts[6].toInt(), (parts[7].toIntOrNull() ?: 0) * 1_000_000)
        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
  }

  fun read(context: Context, uri: Uri, signal: CancellationSignal): Long? {
    fun query(column: String): String? = try {
      context.contentResolver.query(uri, arrayOf(column), null, null, null, signal)?.use {
        val i = it.getColumnIndex(column)
        if (i >= 0 && it.moveToFirst() && !it.isNull(i)) it.getString(i) else null
      }
    } catch (_: Exception) {
      signal.throwIfCanceled()
      null
    }
    return query(DATE_TAKEN)?.toLongOrNull()?.takeIf { it > 0 }
      ?: query(DISPLAY_NAME)?.let(::fromName)
  }

  fun suggested(sources: List<ImportSource>): List<ImportSource> {
    if (sources.any { it.taken == null } || sources.distinctBy { it.taken }.size != sources.size) return sources
    return sources.sortedBy { it.taken }
  }
}
