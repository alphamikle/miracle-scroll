package app.miraclescroll.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Process
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

object CaptureDiagnostics {
  private const val TAG = "CaptureDiagnostics"
  private const val MAX_EVENTS = 12
  private const val MAX_EXITS = 6
  internal const val CANCEL_WINDOW_MILLIS = 5_000L

  internal data class Connection(val timestamp: Long, val pid: Int, val connected: Boolean)
  internal data class Cancel(val timestamp: Long, val pid: Int)
  internal data class Error(val timestamp: Long, val stage: String, val systemCode: Int?)
  internal data class Exit(val info: ApplicationExitInfo, val millisAfterCancel: Long?)

  internal data class Snapshot(
    val lastSuccess: Long?,
    val lastError: Error?,
    val connections: List<Connection>,
    val lastCancel: Cancel?,
    val exits: List<Exit>?
  )

  fun recordConnection(context: Context, connected: Boolean) {
    update(context) {
      it.appendEvent("connections", event().put("connected", connected))
    }
  }

  fun recordSuccess(context: Context) {
    update(context) { it.put("lastSuccess", System.currentTimeMillis()) }
  }

  fun recordError(context: Context, stage: String, systemCode: Int? = null) {
    update(context) {
      it.put("lastError", event().put("stage", stage.take(120)).put("systemCode", systemCode))
    }
  }

  fun recordCancel(context: Context) {
    // Finish the write before capture cleanup so the marker survives a process exit.
    update(context) { it.appendEvent("cancels", event()) }
  }

  internal fun read(context: Context): Snapshot {
    val data = readLocal(context)
    val connections = data.events("connections").asReversed().map {
      Connection(it.optLong("timestamp"), it.optInt("pid"), it.optBoolean("connected"))
    }
    val cancels = data.events("cancels").map {
      Cancel(it.optLong("timestamp"), it.optInt("pid"))
    }
    return Snapshot(
      lastSuccess = data.optLong("lastSuccess").takeIf { it > 0 },
      lastError = data.optJSONObject("lastError")?.let {
        Error(it.optLong("timestamp"), it.optString("stage"), it.opt("systemCode") as? Int)
      },
      connections = connections,
      lastCancel = cancels.lastOrNull(),
      exits = readExits(context, cancels)
    )
  }

  private fun readExits(context: Context, cancels: List<Cancel>): List<Exit>? {
    val manager = context.getSystemService(ActivityManager::class.java) ?: return null
    val history = try {
      manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not read Android process exit history", e)
      return null
    }

    val previousExitByPid = mutableMapOf<Int, Long>()
    return history.asReversed().map { info ->
      // A subsequent process with a reused PID must not inherit a prior process's Cancel.
      val previousExit = previousExitByPid.put(info.pid, info.timestamp)
      val millisAfterCancel = cancels.asSequence()
        .filter { it.pid == info.pid && (previousExit == null || it.timestamp > previousExit) }
        .map { info.timestamp - it.timestamp }
        .filter { it in 0..CANCEL_WINDOW_MILLIS }
        .minOrNull()
      Exit(info, millisAfterCancel)
    }.asReversed()
  }

  private fun event() = JSONObject()
    .put("timestamp", System.currentTimeMillis())
    .put("pid", Process.myPid())

  private fun JSONObject.events(key: String): List<JSONObject> {
    val list = optJSONArray(key) ?: return emptyList()
    return (maxOf(0, list.length() - MAX_EVENTS) until list.length())
      .mapNotNull { list.optJSONObject(it) }
  }

  private fun JSONObject.appendEvent(key: String, event: JSONObject) {
    put(key, JSONArray(events(key).takeLast(MAX_EVENTS - 1) + event))
  }

  private fun localFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "capture_diagnostics.json"))

  @Synchronized
  private fun readLocal(context: Context): JSONObject {
    return try {
      readLocal(localFile(context))
    } catch (e: IOException) {
      Log.w(TAG, "Could not read capture diagnostics", e)
      JSONObject()
    }
  }

  private fun readLocal(file: AtomicFile): JSONObject {
    return try {
      JSONObject(file.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
      JSONObject()
    } catch (_: JSONException) {
      Log.w(TAG, "Ignoring malformed capture diagnostics")
      JSONObject()
    }
  }

  @Synchronized
  private fun update(context: Context, change: (JSONObject) -> Unit) {
    try {
      val file = localFile(context)
      val data = readLocal(file)
      change(data)
      val bytes = data.toString().toByteArray(Charsets.UTF_8)
      val stream = file.startWrite()
      var finished = false
      try {
        stream.write(bytes)
        file.finishWrite(stream)
        finished = true
      } finally {
        if (!finished) file.failWrite(stream)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Could not write capture diagnostics", e)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not update capture diagnostics", e)
    } catch (e: OutOfMemoryError) {
      Log.w(TAG, "Not enough memory to update capture diagnostics", e)
    }
  }
}
