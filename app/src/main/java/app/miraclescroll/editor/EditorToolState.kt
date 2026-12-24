package app.miraclescroll.editor

import android.content.Context
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class EditorGroup(val label: String, val tools: List<EditorTool>) {
  CROP("Crop", emptyList()),
  SELECT("Select", listOf(EditorTool.SELECT, EditorTool.PAN)),
  SHAPES("Shapes", listOf(EditorTool.RECTANGLE, EditorTool.ROUNDED_RECTANGLE, EditorTool.CIRCLE, EditorTool.ELLIPSE,
    EditorTool.LINE, EditorTool.ARROW, EditorTool.POLYGON)),
  DRAW("Draw", listOf(EditorTool.PENCIL, EditorTool.MARKER, EditorTool.HIGHLIGHTER, EditorTool.ERASER)),
  ANNOTATE("Annotate", listOf(EditorTool.BADGE, EditorTool.CALLOUT, EditorTool.FRAME, EditorTool.POINTER, EditorTool.TEXT)),
  REDACT("Redact", listOf(EditorTool.BLUR, EditorTool.PIXELATE, EditorTool.COVER))
}

internal data class EditorScanOptions(
  val level: Int = 1,
  val padding: Int = 4,
  val pixelSize: Int = 24,
  val opaque: Boolean = false
)

internal sealed interface EditorScanStatus {
  data object Idle : EditorScanStatus
  data class Scanning(val progress: Float) : EditorScanStatus
  data class Review(
    val added: Int, val updated: Int, val keptCovers: Int, val firstId: Long?, val objectRevision: Long? = null
  ) : EditorScanStatus {
    val message: String get() = buildList {
      if (added == 0 && updated == 0) add("No regions changed.")
      if (added > 0) add(if (added == 1) "1 region added." else "$added regions added.")
      if (updated > 0) add(if (updated == 1) "1 region updated." else "$updated regions updated.")
      if (keptCovers > 0) add("Existing opaque covers were kept. Change their effect individually to pixelate them.")
      add("Review the image for missed details.")
    }.joinToString(" ")
  }
  data object Failed : EditorScanStatus
}

internal class EditorToolState(val objects: EditorObjects) {
  val sessionId = java.util.UUID.randomUUID().toString()
  var group = EditorGroup.CROP
  private val lastTools = mutableMapOf<EditorGroup, EditorTool>()
  val tool get() = lastTools[group] ?: group.tools.firstOrNull()
  var options = EditorScanOptions()
  var privacyOpen = false
  var annotationDraft: Pair<Long, String>? = null
  var recentColors = emptyList<Int>()
    private set
  private val styles = mutableMapOf<EditorTool, EditorStyle>()
  private val mutableScan = MutableStateFlow<EditorScanStatus>(EditorScanStatus.Idle)
  val scan = mutableScan.asStateFlow()
  private var scanJob: Job? = null

  fun style(tool: EditorTool) = styles[tool] ?: EditorStyle.forTool(tool)

  fun choose(tool: EditorTool) {
    val category = EditorGroup.entries.firstOrNull { tool in it.tools } ?: return
    group = category
    lastTools[category] = tool
  }

  fun setStyle(tool: EditorTool, style: EditorStyle) {
    styles[tool] = style
  }

  fun remember(color: Int) {
    recentColors = (listOf(color) + recentColors.filterNot { it == color }).take(10)
  }

  fun scan(context: Context, image: LongScreenshotCropView.Image, scope: CoroutineScope, plan: EditorRenderPlan? = null) {
    if (scanJob?.isActive == true) return
    val chosen = options
    val type = if (chosen.opaque) EditorTool.COVER else EditorTool.PIXELATE
    val style = style(type)
    mutableScan.value = EditorScanStatus.Scanning(0f)
    scanJob = scope.launch {
      try {
        val boxes = withContext(Dispatchers.Default) {
          PrivacyScanner.scan(context.applicationContext, image, chosen.level, plan) {
            mutableScan.value = EditorScanStatus.Scanning(it.coerceIn(0f, 1f))
          }
        }
        ensureActive()
        mutableScan.value = applyScanResults(boxes, image.width, image.height, chosen, style)
      } catch (cancelled: CancellationException) {
        mutableScan.value = EditorScanStatus.Idle
        throw cancelled
      } catch (_: Exception) {
        mutableScan.value = EditorScanStatus.Failed
      } catch (_: OutOfMemoryError) {
        mutableScan.value = EditorScanStatus.Failed
      }
    }
  }

  /** Merges a finished scan against the current document in one history action. */
  fun applyScanResults(
    matches: List<Rect>, width: Int, height: Int, chosen: EditorScanOptions,
    scanStyle: EditorStyle = style(if (chosen.opaque) EditorTool.COVER else EditorTool.PIXELATE)
  ): EditorScanStatus.Review {
    val tool = if (chosen.opaque) EditorTool.COVER else EditorTool.PIXELATE
    val existing = objects.items.toMutableList()
    val byDetection = HashMap<EditorFrame, Int>()
    existing.forEachIndexed { index, item ->
      (item.manuallyAdjustedDetection ?: item.detection)?.let { byDetection.putIfAbsent(it, index) }
    }
    val boxes = matches.mapNotNull { raw ->
      val rect = Rect(raw)
      if (!rect.intersect(0, 0, width, height)) null else
        EditorFrame(rect.left.toFloat(), rect.top.toFloat(), rect.width().toFloat(), rect.height().toFloat())
    }.distinct().sortedWith(compareBy({ it.top }, { it.left }))

    var added = 0
    var updated = 0
    var keptCovers = 0
    var firstId: Long? = null
    for (raw in boxes) {
      val index = byDetection[raw]
      val frame = EditorFrame.padded(raw, chosen.padding, width, height)
      if (index == null) {
        val style = if (tool == EditorTool.PIXELATE) scanStyle.copy(intensity = chosen.pixelSize) else scanStyle
        val item = EditorObject(objects.newId(), tool, frame, style, detection = raw, padding = chosen.padding)
        existing.add(item)
        added++
        if (firstId == null) firstId = item.id
        continue
      }
      val original = existing[index]
      if (original.tool == EditorTool.COVER && !chosen.opaque) {
        keptCovers++
        continue
      }
      if (original.manuallyAdjustedDetection != null) continue
      val style = when {
        tool == EditorTool.PIXELATE -> original.style.copy(intensity = chosen.pixelSize)
        original.tool != tool -> scanStyle
        else -> original.style
      }
      val next = original.copy(tool = tool, frame = frame, style = style, padding = chosen.padding)
      if (next != original) {
        existing[index] = next
        updated++
        if (firstId == null) firstId = next.id
      }
    }
    if (firstId != null) objects.commit(existing, firstId)
    return EditorScanStatus.Review(added, updated, keptCovers, firstId, objects.revision)
  }

  fun reviewAfterHistory() {
    val review = mutableScan.value as? EditorScanStatus.Review ?: return
    if (review.objectRevision != null) mutableScan.value = review.copy(firstId = null, objectRevision = null)
  }

  fun cancelScan() {
    scanJob?.cancel()
  }
}
