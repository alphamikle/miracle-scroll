package app.miraclescroll.editor.text

class RestoredInk internal constructor(
  private val sample: InkMeasurement, private val rect: InkRect, val pixels: IntArray,
  private val score: Float, val textured: Boolean
) {
  /** Score the reconstructed original over ink energy, so whitespace cannot inflate fidelity. */
  fun compare(predicted: IntArray, confidence: Float, lineCountMatches: Boolean): InkComparison {
    require(predicted.size == pixels.size)
    val w = rect.width
    val h = rect.height
    var error = 0L
    var energy = 0L
    var different = 0
    for (y in 0 until h) {
      val row = (rect.top + y) * sample.width + rect.left
      for (x in 0 until w) {
        val i = y * w + x
        val original = sample.pixels[row + x]
        val paper = pixels[i]
        val actual = predicted[i]
        if (original == paper && actual == paper) continue
        if (original != actual) different++
        error += inkDistance(original, actual)
        energy += maxOf(inkDistance(original, paper), inkDistance(actual, paper))
      }
    }
    var fidelity = (1f - error.toFloat() / maxOf(1L, energy)).coerceIn(0f, 1f)
    fidelity = minOf(fidelity, score, confidence.coerceIn(0f, 1f))
    if (textured || sample.contrast < 45 || !lineCountMatches) {
      fidelity = minOf(fidelity, .85f)
    }
    val corrections = if (different in 1..65536 && score > .85f) {
      val indices = IntArray(different)
      val colors = IntArray(different)
      var n = 0
      for (i in predicted.indices) {
        val row = rect.top + i / w
        val original = sample.pixels[row * sample.width + rect.left + i % w]
        if (predicted[i] != original) {
          indices[n] = i
          colors[n++] = original
        }
      }
      InkCorrections(columns(predicted, w), indices, colors, predicted.size)
    } else null
    return InkComparison(fidelity, corrections)
  }
}

class InkComparison internal constructor(val fidelity: Float, val corrections: InkCorrections?)

/** Reuse original pixels on unchanged runs, leaving a guard around each changed glyph. */
class InkCorrections internal constructor(
  private val original: IntArray, private val indices: IntArray, private val colors: IntArray,
  private val size: Int
) {
  fun preserve(pixels: IntArray, textSize: Float) {
    require(pixels.size == size)
    val w = original.size
    val current = columns(pixels, w)
    val changed = IntArray(w + 1)
    for (x in 0 until w) changed[x + 1] = changed[x] + if (current[x] == original[x]) 0 else 1
    val guard = maxOf(2, (textSize * .25f).toInt())
    for (k in indices.indices) {
      val i = indices[k]
      val x = i % w
      if (changed[maxOf(0, x - guard)] == changed[minOf(w, x + guard + 1)]) pixels[i] = colors[k]
    }
  }
}

private fun columns(pixels: IntArray, width: Int): IntArray {
  val hash = IntArray(width)
  for (i in pixels.indices) {
    val x = i % width
    hash[x] = hash[x] * 31 + pixels[i]
  }
  return hash
}
