package app.miraclescroll.editor.text

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Recognizes horizontal lines in the supplied crop. The caller owns the bitmap. */
internal object OcrEngine {
  private val lock = Mutex()
  private val environment by lazy {
    OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
  }

  suspend fun recognize(context: Context, bitmap: Bitmap): List<TextRegion> =
    withContext(Dispatchers.Default) {
      lock.withLock {
        ensureActive()
        if (bitmap.isRecycled || bitmap.width < 3 || bitmap.height < 3) return@withLock emptyList()
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
          checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
        } else bitmap
        try {
          recognizeLines(context.assets, source)
        } finally {
          if (source !== bitmap) source.recycle()
        }
      }
    }

  private suspend fun recognizeLines(assets: AssetManager, source: Bitmap): List<TextRegion> {
    val input = OcrInput(source)
    // Keep just one session resident. The detector's activation buffers can be
    // much larger than its weights, especially beside a long screenshot.
    OrtSession.SessionOptions().use { options ->
      options.setIntraOpNumThreads(2)
      options.setCPUArenaAllocator(false)
      options.setMemoryPatternOptimization(false)
      val scores = session(assets, "PP-OCRv5_mobile_det", options).use { detector ->
        currentCoroutineContext().ensureActive()
        detector.predict(input.detector(environment))
      }
      val lines = detectOcrLines(source, scores, input.detWidth, input.detHeight)
      if (lines.isEmpty()) return emptyList()

      val characters = assets.open("ocr/eslav-characters.txt").bufferedReader().use { reader ->
        reader.readLine() // Skip only the notice. A literal "#" is a valid label.
        reader.readLines()
      }
      val labels = listOf("") + characters + " "
      check(labels.size == 519) { "Unexpected PP-OCRv5 recognition dictionary" }
      currentCoroutineContext().ensureActive()
      return session(assets, "eslav_PP-OCRv5_mobile_rec", options).use { recognizer ->
        lines.mapNotNull { ink ->
          currentCoroutineContext().ensureActive()
          val probabilities = recognizer.predict(input.line(environment, ink))
          decodeOcrLine(probabilities, labels, ink)
        }
      }
    }
  }

  private fun session(
    assets: AssetManager, name: String, options: OrtSession.SessionOptions
  ): OrtSession {
    val bytes = assets.open("ocr/$name.onnx").use { it.readBytes() }
    return environment.createSession(bytes, options)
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
            // getFloatBuffer makes a JVM-owned copy independent of the result.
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
}

/** The graph already ends in Softmax. Match Paddle's greedy CTC decoder and
 * average the emitted probabilities, excluding blanks and collapsed repeats.
 */
internal fun decodeOcrLine(probabilities: FloatArray, labels: List<String>, ink: Rect): TextRegion? {
  check(probabilities.size % labels.size == 0)
  val text = StringBuilder()
  var previous = 0
  var count = 0
  var total = 0f
  for (offset in probabilities.indices step labels.size) {
    var best = 0
    for (i in 1 until labels.size) {
      if (probabilities[offset + i] > probabilities[offset + best]) best = i
    }
    if (best != 0 && best != previous) {
      text.append(labels[best])
      total += probabilities[offset + best]
      count++
    }
    previous = best
  }
  val value = text.toString().trim()
  if (value.isEmpty()) return null
  val confidence = total / count
  if (confidence < 0.5f || !confidence.isFinite()) return null
  return TextRegion(value, ink, confidence = confidence, lines = listOf(Rect(ink)))
}
