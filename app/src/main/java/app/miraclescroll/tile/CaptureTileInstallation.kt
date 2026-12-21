package app.miraclescroll.tile

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Home and TileService receive placement callbacks on the main thread in the same process. */
@MainThread
internal class CaptureTileInstallation private constructor(private val marker: File) {
  private var persisted = marker.isFile
  private val state = MutableStateFlow(persisted)
  val installed = state.asStateFlow()

  var removalGeneration = 0L
    private set

  private var revision = 0L
  private var listRestricted = false
  private var pendingObservation: Boolean? = null

  fun markInstalled() = update(true)

  fun markRemoved() {
    removalGeneration++
    update(false)
  }

  fun confirmRequest(generationAtRequest: Long) {
    // A delayed placement result must not undo a later removal in the system tile editor.
    if (generationAtRequest == removalGeneration) markInstalled()
  }

  /** Supplemental evidence only. Some Android versions restrict this setting and
   * some System UI implementations do not publish a usable tile list at all. */
  suspend fun reconcile(context: Context) {
    if (listRestricted) return
    val before = revision
    val observed = try {
      withContext(Dispatchers.IO) {
        val specs = Settings.Secure.getString(context.contentResolver, "sysui_qs_tiles")
        membership(specs, ComponentName(context, QuickCaptureTileService::class.java))
      }
    } catch (_: SecurityException) {
      listRestricted = true
      null
    } catch (e: RuntimeException) {
      if (e is CancellationException) throw e
      null
    }
    // A binding callback or a placement result during the read takes precedence.
    if (revision != before) return
    if (observed == null || observed == state.value) {
      pendingObservation = null
    } else if (pendingObservation != observed) {
      // System UI can notify before its settings write has settled.
      pendingObservation = observed
    } else if (observed) markInstalled() else markRemoved()
  }

  private fun update(added: Boolean) {
    revision++
    pendingObservation = null
    if (added != persisted) {
      try {
        if (added) marker.createNewFile()
        else if (!marker.delete() && marker.exists()) throw IOException("Could not delete tile marker")
        persisted = added
      } catch (error: IOException) {
        Log.w("CaptureTileInstallation", "Could not persist Quick Settings tile placement", error)
      }
    }
    state.value = added
  }

  companion object {
    private var instance: CaptureTileInstallation? = null

    private val builtIn = Regex("[a-zA-Z0-9_.-]+")
    private fun membership(raw: String?, target: ComponentName): Boolean? {
      if (raw.isNullOrBlank()) return null
      val specs = raw.split(',').map { it.trim() }
      var complete = true
      var hasCustom = false
      for (spec in specs) {
        if (spec.startsWith("custom(") && spec.endsWith(')')) {
          val name = ComponentName.unflattenFromString(spec.substring(7, spec.lastIndex))
          if (name == target) return true
          if (name == null) complete = false else hasCustom = true
        } else if (spec == "default" || spec == "null" || !builtIn.matches(spec)) {
          // Opaque OEM entries cannot prove absence, but keep looking for a positive match.
          complete = false
        }
      }
      return if (complete && (hasCustom || specs.size > 1)) false else null
    }

    fun get(context: Context): CaptureTileInstallation = instance ?: run {
      // Tile placement belongs to this Android user and device. Never restore it from a backup.
      CaptureTileInstallation(File(context.noBackupFilesDir, "quick_capture_tile")).also { instance = it }
    }
  }
}
