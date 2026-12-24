package app.miraclescroll.editor.text

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Recognizes horizontal lines in the supplied crop. The caller owns the bitmap. */
internal object OcrEngine {
  private val lock = Mutex()
  private val environment by lazy {
    OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
  }

  suspend fun recognize(context: Context, bitmap: Bitmap): List<TextRegion> =
    withRecognizer(context) { it.recognize(bitmap) }

  /** Keeps model sessions resident for one bounded scan while serializing native inference. */
  suspend fun <T> withRecognizer(context: Context, block: suspend (OcrRecognizer) -> T): T =
    withContext(Dispatchers.Default) {
      lock.lock()
      try {
        currentCoroutineContext().ensureActive()
        val assets = context.applicationContext.assets
        OrtSession.SessionOptions().use { options ->
          options.setIntraOpNumThreads(2)
          options.setCPUArenaAllocator(false)
          options.setMemoryPatternOptimization(false)
          val detector = session(assets, "PP-OCRv5_mobile_det", options)
          try {
            val recognizer = session(assets, "eslav_PP-OCRv5_mobile_rec", options)
            try {
              block(OcrRecognizer(environment, detector, recognizer, labels(assets)))
            } finally {
              recognizer.close()
            }
          } finally {
            detector.close()
          }
        }
      } finally {
        lock.unlock()
      }
    }

  private fun labels(assets: AssetManager): List<String> {
    val characters = assets.open("ocr/eslav-characters.txt").bufferedReader().use { reader ->
      reader.readLine() // Skip only the notice. A literal "#" is a valid label.
      reader.readLines()
    }
    val labels = listOf("") + characters + " "
    check(labels.size == 519) { "Unexpected PP-OCRv5 recognition dictionary" }
    return labels
  }

  private fun session(assets: AssetManager, name: String, options: OrtSession.SessionOptions): OrtSession {
    val bytes = assets.open("ocr/$name.onnx").use { it.readBytes() }
    return environment.createSession(bytes, options)
  }

}

private suspend fun OrtSession.predict(input: OnnxTensor): FloatArray = input.use {
  currentCoroutineContext().ensureActive()
  OrtSession.RunOptions().use { options ->
    suspendCancellableCoroutine<FloatArray> { continuation ->
      // run() blocks this worker. Cancellation may arrive on another thread,
      // so finish any terminate call before releasing the native options.
      var running = true
      continuation.invokeOnCancellation {
        synchronized(options) {
          if (running) {
            try {
              options.setTerminate(true)
            } catch (_: OrtException) {
              // The worker still closes the result and drops it on cancellation.
            }
          }
        }
      }
      val result = runCatching {
        run(mapOf(inputNames.single() to input), options).use { outputs ->
          val buffer = (outputs[0] as OnnxTensor).floatBuffer
          if (buffer.hasArray() && buffer.arrayOffset() == 0 && buffer.array().size == buffer.remaining()) {
            buffer.array()
          } else {
            FloatArray(buffer.remaining()).also { buffer.get(it) }
          }
        }
      }
      synchronized(options) { running = false }
      continuation.resumeWith(result)
    }
  }
}

internal class OcrRecognizer(
  private val environment: OrtEnvironment,
  private val detector: OrtSession,
  private val recognizer: OrtSession,
  private val labels: List<String>
) {
  suspend fun recognize(bitmap: Bitmap): List<TextRegion> {
    currentCoroutineContext().ensureActive()
    if (bitmap.isRecycled || bitmap.width < 3 || bitmap.height < 3) return emptyList()
    val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
      checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
    } else bitmap
    try {
      return recognizeLines(source)
    } finally {
      if (source !== bitmap) source.recycle()
    }
  }

  private suspend fun recognizeLines(source: Bitmap): List<TextRegion> {
    val input = OcrInput(source)
    val scores = detector.predict(input.detector(environment))
    val lines = detectOcrLines(source, scores, input.detWidth, input.detHeight)
    if (lines.isEmpty()) return emptyList()
    val ink = GlyphInkRefiner(source)
    return lines.mapNotNull { line ->
      currentCoroutineContext().ensureActive()
      val lineInput = input.line(environment, line)
      val probabilities = recognizer.predict(lineInput.tensor)
      decodeOcrLineDetailed(probabilities, labels, line, ink, lineInput.geometry)
    }
  }

}

private data class CtcRun(
  val label: Int,
  val startStep: Int,
  val endStep: Int,
  val firstProbability: Float
)

private fun decodeRuns(probabilities: FloatArray, labelCount: Int): List<CtcRun> {
  check(probabilities.size % labelCount == 0)
  val steps = probabilities.size / labelCount
  val runs = ArrayList<CtcRun>()
  var previous = 0
  var runLabel = 0
  var runStart = 0
  var runEnd = 0
  var runProbability = 0f
  fun flush() {
    if (runLabel != 0) runs.add(CtcRun(runLabel, runStart, runEnd, runProbability))
  }
  for (step in 0 until steps) {
    val offset = step * labelCount
    var best = 0
    var probability = probabilities[offset]
    for (index in 1 until labelCount) {
      val value = probabilities[offset + index]
      if (value > probability) {
        best = index
        probability = value
      }
    }
    if (best == previous) {
      if (best != 0) runEnd = step
    } else {
      flush()
      previous = best
      if (best != 0) {
        runLabel = best
        runStart = step
        runEnd = step
        runProbability = probability
      } else {
        runLabel = 0
      }
    }
  }
  flush()
  return runs
}

/** The graph already ends in Softmax. Match Paddle's greedy CTC decoder and
 * average the emitted probabilities, excluding blanks and collapsed repeats.
 */
internal fun decodeOcrLine(probabilities: FloatArray, labels: List<String>, ink: Rect): TextRegion? {
  val runs = decodeRuns(probabilities, labels.size)
  if (runs.isEmpty()) return null
  val raw = buildString { for (run in runs) append(labels[run.label]) }
  var start = 0
  var end = raw.length
  while (start < end && raw[start].isWhitespace()) start++
  while (end > start && raw[end - 1].isWhitespace()) end--
  val value = raw.substring(start, end)
  if (value.isEmpty()) return null
  val confidence = runs.sumOf { it.firstProbability.toDouble() }.toFloat() / runs.size
  if (confidence < 0.5f || !confidence.isFinite()) return null
  return TextRegion(value, ink, confidence = confidence, lines = listOf(Rect(ink)))
}

private fun decodeOcrLineDetailed(
  probabilities: FloatArray,
  labels: List<String>,
  ink: Rect,
  refiner: GlyphInkRefiner,
  geometry: OcrLineGeometry
): TextRegion? {
  val runs = decodeRuns(probabilities, labels.size)
  if (runs.isEmpty()) return null
  val raw = buildString { for (run in runs) append(labels[run.label]) }
  var trimStart = 0
  var trimEnd = raw.length
  while (trimStart < trimEnd && raw[trimStart].isWhitespace()) trimStart++
  while (trimEnd > trimStart && raw[trimEnd - 1].isWhitespace()) trimEnd--
  val value = raw.substring(trimStart, trimEnd)
  if (value.isEmpty()) return null
  val confidence = runs.sumOf { it.firstProbability.toDouble() }.toFloat() / runs.size
  if (confidence < 0.5f || !confidence.isFinite()) return null

  val steps = probabilities.size / labels.size
  val centers = FloatArray(runs.size) { (runs[it].startStep + runs[it].endStep) / 2f }
  val glyphs = ArrayList<TextGlyph>(value.length)
  var rawOffset = 0
  for ((runIndex, run) in runs.withIndex()) {
    val label = labels[run.label]
    val runStart = rawOffset
    rawOffset += label.length
    if (rawOffset <= trimStart || runStart >= trimEnd) continue
    val visibleStart = maxOf(runStart, trimStart)
    val visibleEnd = minOf(rawOffset, trimEnd)
    if (visibleStart >= visibleEnd) continue
    val leftStep = if (runIndex == 0) 0f else (centers[runIndex] + centers[runIndex - 1]) * 0.5f
    val rightStep = if (runIndex == runs.lastIndex) steps.toFloat()
      else (centers[runIndex] + centers[runIndex + 1]) * 0.5f
    val box = glyphBounds(leftStep, rightStep, steps, geometry, ink, refiner) ?: continue
    for (position in visibleStart until visibleEnd) {
      val char = raw[position]
      if (!char.isWhitespace()) {
        glyphs.add(TextGlyph(position - trimStart, position - trimStart + 1, Rect(box)))
      }
    }
  }
  return TextRegion(value, ink, confidence = confidence, lines = listOf(Rect(ink)), glyphs = glyphs)
}

private fun glyphBounds(
  leftStep: Float,
  rightStep: Float,
  steps: Int,
  geometry: OcrLineGeometry,
  ink: Rect,
  refiner: GlyphInkRefiner
): Rect? {
  if (steps <= 0 || geometry.resizedWidth <= 0) return null
  val crop = geometry.crop
  val leftTensor = leftStep.coerceIn(0f, steps.toFloat()) / steps * geometry.stride
  val rightTensor = rightStep.coerceIn(leftStep, steps.toFloat()) / steps * geometry.stride
  val leftRatio = leftTensor.coerceIn(0f, geometry.resizedWidth.toFloat()) / geometry.resizedWidth
  val rightRatio = rightTensor.coerceIn(0f, geometry.resizedWidth.toFloat()) / geometry.resizedWidth
  var left = floor(crop.left + leftRatio * crop.width()).toInt().coerceIn(ink.left, ink.right)
  var right = ceil(crop.left + rightRatio * crop.width()).toInt().coerceIn(ink.left, ink.right)
  if (right <= left) {
    left = ((crop.left + (leftRatio + rightRatio) * 0.5f * crop.width()).toInt())
      .coerceIn(ink.left, max(ink.left, ink.right - 1))
    right = min(ink.right, left + 1)
  }
  return refiner.refine(ink, left, right) ?: Rect(left, ink.top, right, ink.bottom)
}

/** Refines coarse CTC columns against the background color and source ink. */
private class GlyphInkRefiner(private val bitmap: Bitmap) {
  private class InkMap(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val background: Int,
    val pixels: IntArray,
    val columns: IntArray
  )

  private var cachedRect: Rect? = null
  private var cachedMap: InkMap? = null

  fun refine(ink: Rect, initialLeft: Int, initialRight: Int): Rect? {
    val map = mapFor(ink) ?: return null
    if (map.width <= 0 || map.height <= 0) return null
    val cellLeft = (initialLeft - ink.left).coerceIn(0, map.width)
    val cellRight = (initialRight - ink.left).coerceIn(cellLeft, map.width)
    if (cellRight <= cellLeft) return null
    val cellWidth = cellRight - cellLeft
    val searchLeft = max(0, cellLeft - max(1, cellWidth / 2))
    val searchRight = min(map.width, cellRight + max(1, cellWidth / 2))

    var bestStart = -1
    var bestEnd = -1
    var bestDistance = Int.MAX_VALUE
    var bestOverlap = -1
    val cellCenter = cellLeft + cellRight
    var x = searchLeft
    while (x < searchRight) {
      if (map.columns[x] == 0) {
        x++
        continue
      }
      var end = x + 1
      while (end < searchRight && map.columns[end] > 0) end++
      val overlap = max(0, min(end, cellRight) - max(x, cellLeft))
      val distance = abs((x + end) - cellCenter)
      if (distance < bestDistance || (distance == bestDistance && overlap > bestOverlap)) {
        bestDistance = distance
        bestOverlap = overlap
        bestStart = x
        bestEnd = end
      }
      x = end
    }
    if (bestStart < 0 || bestEnd <= bestStart) return null

    var top = map.height
    var bottom = 0
    for (y in 0 until map.height) {
      var found = false
      for (col in bestStart until bestEnd) {
        if (isInk(map.pixels[y * map.width + col], map.background)) {
          found = true
          break
        }
      }
      if (found) {
        top = min(top, y)
        bottom = max(bottom, y + 1)
      }
    }
    if (bottom <= top) return null
    return Rect(ink.left + bestStart, ink.top + top, ink.left + bestEnd, ink.top + bottom)
  }

  private fun mapFor(ink: Rect): InkMap? {
    cachedRect?.let { if (it == ink) return cachedMap }
    val width = ink.width()
    val height = ink.height()
    if (width <= 0 || height <= 0 || width.toLong() * height > 2_000_000L) return null
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, ink.left, ink.top, width, height)
    val histogram = IntArray(4096)
    var background = 0
    var peak = 0
    for (color in pixels) {
      val bin = ((color shr 12) and 0xf00) or ((color shr 8) and 0xf0) or ((color shr 4) and 15)
      if (++histogram[bin] > peak) {
        peak = histogram[bin]
        background = color
      }
    }
    if (peak * 3 < pixels.size) return null
    val columns = IntArray(width)
    for (y in 0 until height) {
      val row = y * width
      for (x in 0 until width) {
        if (isInk(pixels[row + x], background)) columns[x]++
      }
    }
    return InkMap(ink.left, ink.top, width, height, background, pixels, columns).also {
      cachedRect = Rect(ink)
      cachedMap = it
    }
  }

  private fun isInk(color: Int, background: Int): Boolean {
    val delta = maxOf(
      abs(Color.red(color) - Color.red(background)),
      abs(Color.green(color) - Color.green(background)),
      abs(Color.blue(color) - Color.blue(background))
    )
    return delta >= 18
  }
}
