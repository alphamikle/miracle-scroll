package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import androidx.core.graphics.withSave
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native redaction tiles live only while they intersect the requested viewport. */
internal class EditorRasterPreview(
  private val source: LongScreenshotCropView.Image,
  private val refresh: () -> Unit,
  private val statusChanged: (Status) -> Unit
) {
  enum class Status { READY, RENDERING, ZOOM_IN, FAILED }

  private data class Request(
    val plan: EditorRenderPlan?, val areas: Set<Rect>, val limited: Boolean, val attempt: Int = 0
  )
  private data class Tile(val pixels: Bitmap, val sampleArea: Rect)
  private val requests = MutableStateFlow(Request(null, emptySet(), false))
  private val scope = CoroutineScope(Dispatchers.Main.immediate)
  private val tiles = LinkedHashMap<Rect, Tile>()
  private var status = Status.READY
  private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.SRC }

  init {
    scope.launch {
      val reader = EditorPixelSource(source)
      try {
        requests.collectLatest { request ->
          val plan = request.plan ?: return@collectLatest
          try {
            if (request.areas.any { it !in tiles }) setStatus(Status.RENDERING)
            for (tile in request.areas) {
              if (tile in tiles) continue
              var unpublished: Bitmap? = null
              // Include adjacent source pixels so filtering across a fractional tile edge is consistent.
              val area = Rect(tile).apply { inset(-1, -1); intersect(0, 0, source.width, source.height) }
              try {
                withContext(Dispatchers.Default) {
                  unpublished = plan.render(reader, area) { ensureActive() }
                }
                ensureActive()
                tiles[tile] = Tile(checkNotNull(unpublished), area)
                unpublished = null
                refresh()
              } finally {
                unpublished?.recycle()
              }
            }
            setStatus(if (request.limited) Status.ZOOM_IN else Status.READY)
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (_: Exception) {
            setStatus(Status.FAILED)
          } catch (_: OutOfMemoryError) {
            setStatus(Status.FAILED)
          }
        }
      } finally {
        withContext(NonCancellable + Dispatchers.IO) { reader.close() }
      }
    }
  }

  fun update(visible: Rect, plan: EditorRenderPlan?) {
    val previous = requests.value
    val requestsForView = linkedSetOf<Rect>()
    var limited = false
    if (!visible.isEmpty && plan != null) {
      val step = 384
      for (region in plan.rasterRegions) {
        val hit = region.bounds()
        if (!hit.intersect(visible)) continue
        for (y in (hit.top / step) * step until hit.bottom step step) {
          for (x in (hit.left / step) * step until hit.right step step) {
            requestsForView.add(Rect(x, y, minOf(x + step, source.width), minOf(y + step, source.height)))
            if (requestsForView.size > 36) {
              limited = true
              break
            }
          }
          if (limited) break
        }
        if (limited) break
      }
    }
    val areas = if (limited) emptySet() else requestsForView.sortedWith(compareBy({ it.top }, { it.left })).toSet()
    val request = Request(plan, areas, limited, previous.attempt)
    if (previous == request) return
    if (previous.plan !== plan) tiles.clear() else tiles.keys.retainAll(areas)
    requests.value = request
    if (plan == null) setStatus(Status.READY)
  }

  val hasTiles get() = tiles.isNotEmpty()

  fun draw(canvas: Canvas, visible: Rect, objects: List<EditorObject>, filtered: Boolean, stable: Boolean) {
    val paths = Path()
    var hasFilters = false
    for (region in objects) {
      if (!region.tool.isRegion || region.tool == EditorTool.COVER || !Rect.intersects(visible, region.bounds())) continue
      canvas.drawEditorCover(region, Color.rgb(36, 43, 56))
      paths.addPath(region.regionPath())
      hasFilters = true
    }
    if (stable && hasFilters && tiles.isNotEmpty()) canvas.withSave {
      clipPath(paths)
      paint.isFilterBitmap = filtered
      for ((bounds, tile) in tiles) withSave {
        clipRect(bounds)
        drawBitmap(tile.pixels, null, tile.sampleArea, paint)
      }
    }
    for (item in objects) {
      if (item.tool == EditorTool.COVER && Rect.intersects(visible, item.bounds())) canvas.drawEditorCover(item)
    }
  }

  fun retry() {
    val previous = requests.value
    if (previous.plan == null) return
    requests.value = previous.copy(attempt = previous.attempt + 1)
  }

  fun close() {
    scope.cancel()
    tiles.clear()
  }

  private fun setStatus(next: Status) {
    if (next == status) return
    status = next
    statusChanged(next)
  }
}
