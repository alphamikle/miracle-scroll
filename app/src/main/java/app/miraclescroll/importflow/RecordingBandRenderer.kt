package app.miraclescroll.importflow

import android.graphics.Bitmap
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The document rows have a single owner. Keep just the opposite halves of
 * the empty gaps until both frames have been decoded, in either time order.
 */
internal class RecordingBandRenderer(
  private val output: Bitmap,
  private val fades: List<RecordingFade>
) {
  private val width = output.width
  private val alternate = mutableMapOf<RecordingFade, IntArray>()
  private val owners = fades.asReversed().flatMap { listOf(it.before, it.after) }.distinctBy { it.sample.timeUs }
  private val height = owners.first().sample.height
  private val margins = listOfNotNull(margin(false), margin(true))

  init {
    val extraBytes = fades.sumOf { (it.end - it.start) * width.toLong() * 4L }
    if (extraBytes > min(32L shl 20, Runtime.getRuntime().maxMemory() / 10)) throw ImportFailure()
  }

  fun observe(view: RecordingView, decoder: RecordingDecoder) {
    margins.forEach { it.read(view, decoder) }
    for (gap in fades) {
      if (gap.before !== view && gap.after !== view) continue
      val middle = (gap.start + gap.end) / 2
      val top = if (view === gap.after) gap.start else middle
      val bottom = if (view === gap.after) middle else gap.end
      val pixels = alternate.getOrPut(gap) { IntArray(width * (gap.end - gap.start)) }
      decoder.pixels(0, top - view.position, width, bottom - top, pixels, (top - gap.start) * width)
    }
  }

  fun finish(check: () -> Unit) {
    margins.forEach { it.clean(check) }
    for (gap in fades) {
      val second = alternate.remove(gap) ?: throw ImportFailure()
      val first = IntArray(second.size)
      val length = gap.end - gap.start
      val middle = gap.start + length / 2
      output.getPixels(first, 0, width, 0, gap.start, width, length)
      for (y in 0 until length) {
        val view = if (y + gap.start < middle) gap.after else gap.before
        for (side in margins) side.repairRow(second, y * width, view, y + gap.start - view.position)
      }
      val blender = RecordingFadeBlender(width)
      for (y in 0 until length) {
        check()
        blender.blend(first, y * width, second, y * width, y, length)
      }
      output.setPixels(first, 0, width, 0, gap.start, width, length)
    }
  }

  // A scrollbar moves in screen space. Only substitute a narrow edge when
  // that same edge has an independently observed stable background across
  // most of the viewport. Never extend this rule into the document body.
  private fun margin(right: Boolean): Margin? {
    if (owners.size < 5) return null
    val column = if (right) RECORDING_COLUMNS - 1 else 0
    val values = IntArray(owners.size)
    val background = IntArray(height) { -1 }
    var supported = 0
    var disputed = 0
    for (y in height / 9 until height - height / 10) {
      val i = y * RECORDING_COLUMNS + column
      for (k in owners.indices) values[k] = owners[k].sample.value(i)
      values.sort()
      val median = values[values.size / 2]
      if (values.count { abs(it - median) <= 7 } * 4 < 3 * values.size) continue
      supported++
      background[y] = median
      if (values.last() - values.first() < 15) continue
      disputed++
    }
    if (supported < height * 2 / 3 || disputed < height / 16) return null
    // A foreground annotation moves UP the screen as its document position
    // increases. Require the opposite motion and consistent size of a thumb
    // over several independent viewports before touching any margin pixels.
    val tracks = owners.map { view ->
      var start = 0
      var best = IntRange.EMPTY
      for (y in background.indices) {
        if (background[y] >= 0 && abs(view.sample.value(y * RECORDING_COLUMNS + column) - background[y]) > 14)
          continue
        if (y - start > best.last - best.first + 1) best = start until y
        start = y + 1
      }
      best
    }
    val length = tracks.map { it.last - it.first + 1 }.sorted()[tracks.size / 2]
    if (length !in height / 64..height / 4) return null
    val reliable = tracks.indices.filter { abs(tracks[it].last - tracks[it].first + 1 - length) < length / 5 }
    if (reliable.size < 4 || reliable.size * 2 < owners.size) return null
    val lo = reliable.first()
    val hi = reliable.last()
    val travel = tracks[hi].first - tracks[lo].first
    if (travel < height / 4) return null
    val slope = travel.toDouble() / (owners[hi].position - owners[lo].position)
    fun predicted(view: RecordingView) = tracks[lo].first + ((view.position - owners[lo].position) * slope).toInt()
    if (reliable.any { abs(tracks[it].first - predicted(owners[it])) > length / 5 }) return null
    val intervals = owners.associateWith {
      val y = predicted(it)
      y - length / 10..y + length + length / 10
    }
    return Margin(right, intervals)
  }

  private inner class Margin(right: Boolean, val intervals: Map<RecordingView, IntRange>) {
    val size = max(1, width / 48)
    val left = if (right) width - size else 0
    private val samples = List(5) { owners[it * owners.lastIndex / 4] }
      .associateWith { IntArray(size * height) }
    private val reference = IntArray(size * height)

    fun read(view: RecordingView, decoder: RecordingDecoder) {
      val pixels = samples[view] ?: return
      decoder.pixels(left, 0, size, height, pixels)
    }

    private fun resolve() {
      val arrays = samples.values.toList()
      for (i in size * (height / 9) until size * (height - height / 10)) {
        // Luma alone misses chromatic overlays with the same brightness
        // as the wallpaper. Select a real RGB sample with majority support.
        for (a in arrays) {
          val color = a[i]
          if (arrays.count { close(color, it[i], 9) } >= 3) {
            reference[i] = color
            break
          }
        }
      }
      samples.values.forEach { it.fill(0) }
    }

    fun repairRow(pixels: IntArray, at: Int, view: RecordingView, y: Int) {
      if (y !in intervals.getValue(view)) return
      val base = y * size
      val dest = at + left
      val inner = if (left == 0) size - 1 else 0
      if (reference[base + inner] == 0 || !close(pixels[dest + inner], reference[base + inner], 12)) return
      for (x in 0 until size) {
        val observed = reference[base + x]
        if (observed != 0 && !close(pixels[dest + x], observed, 9)) pixels[dest + x] = observed
      }
    }

    fun clean(check: () -> Unit) {
      resolve()
      val row = IntArray(width)
      for ((index, view) in owners.withIndex()) {
        val start = if (index == 0) 0 else fades[fades.size - index].middle
        val end = if (index == owners.lastIndex) output.height else fades[fades.lastIndex - index].middle
        for (y in start until end) {
          if (y % 64 == 0) check()
          val local = y - view.position
          if (local < height / 9 || local >= height - height / 10) continue
          output.getPixels(row, left, width, left, y, size, 1)
          repairRow(row, 0, view, local)
          output.setPixels(row, left, width, left, y, size, 1)
        }
      }
    }
  }

  private val RecordingFade.middle get() = (start + end) / 2
}

// Use the full gap's coordinates even when only part of it survives a window cut.
// Always test both unmodified rows so interpolation cannot hide a nearby stroke.
internal class RecordingFadeBlender(private val width: Int) {
  private val original = IntArray(width)

  fun blend(first: IntArray, at: Int, second: IntArray, other: Int, y: Int, length: Int) {
    if (length < 2) return
    val t = y.toFloat() / (length - 1)
    val weight = t * t * (3 - 2 * t)
    val mix = if (y < length / 2) weight else 1 - weight
    first.copyInto(original, 0, at, at + width)
    for (x in 0 until width) {
      if (smooth(original, x, x) && smooth(second, other + x, x)) {
        // Both video samples are opaque. Float truncation in blendARGB can
        // otherwise yield alpha 254, which the RGB encoder treats as a hole.
        val rgb = ColorUtils.blendARGB(original[x], second[other + x], mix) and 0x00ffffff
        first[at + x] = rgb or (original[x] and -0x1000000)
      }
    }
  }

  private fun smooth(row: IntArray, i: Int, x: Int): Boolean =
    close(row[i], row[i - min(3, x)], 18) && close(row[i], row[i + min(3, width - x - 1)], 18)
}

private fun close(a: Int, b: Int, tolerance: Int) =
    abs((a shr 16 and 255) - (b shr 16 and 255)) <= tolerance &&
      abs((a shr 8 and 255) - (b shr 8 and 255)) <= tolerance &&
      abs((a and 255) - (b and 255)) <= tolerance
