package app.miraclescroll.importflow

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/** Synthetic decoded luma. The wallpaper and controls stay in screen space,
 * while each icon and its label have an independent document coordinate. */
class WallpaperRecordingTest {
  private val width = 512
  private val height = 1088
  private val columns = RECORDING_COLUMNS
  private val bar = 96
  private val pitch = 128
  private val rows = 19
  private val bottom = rows * pitch - (height - 2 * bar)

  private val wallpaper = IntArray(columns * height) { i ->
    val x = i % columns
    val y = i / columns
    (111 + 38 * sin(x * .14 + y * .011) + 31 * sin(y * .021 - x * .09) +
      14 * sin(y * .055 + x * .32)).toInt()
  }

  // Five columns of rounded tiles. Each glyph has different strokes, fill and
  // padding. Labels have variable widths and ascenders, even in the same row.
  private fun icons(seed: Int): IntArray {
    val random = Random(seed)
    val ink = IntArray(columns * rows * pitch) { -1 }
    for (row in 0 until rows) for (cell in 0 until 5) {
      val center = (2 * cell + 1) * width / 10
      val radius = random.nextInt(29, 38)
      val fill = if (random.nextBoolean()) random.nextInt(22, 85) else random.nextInt(154, 225)
      val glyph = if (fill < 110) 231 else 24
      val pattern = IntArray(6) { random.nextInt(1, 32) }
      val labelWidth = random.nextInt(29, 49)
      for (x in 0 until columns) {
        val dx = (2 * x + 1) * width / (2 * columns) - center
        if (abs(dx) > 49) continue
        val top = random.nextInt(91, 99)
        val gap = random.nextInt(97, 105)
        for (y in 0 until pitch) {
          val dy = y - 49
          val index = (row * pitch + y) * columns + x
          val cornerX = max(0, abs(dx) - radius + 17)
          val cornerY = max(0, abs(dy) - radius + 17)
          if (cornerX * cornerX + cornerY * cornerY <= 17 * 17) {
            val stroke = abs(dx) < 20 && dy in -21..20 &&
              pattern[(dy + 21) / 7] and (1 shl ((dx + 20) / 8)) != 0
            ink[index] = if (stroke) glyph else fill
          } else if (abs(dx) <= labelWidth && y in top..108 && y !in gap..gap + 2) {
            ink[index] = 238
          }
        }
      }
    }
    return ink
  }

  private val apps = icons(718)
  private val unrelated = icons(403)

  private data class Frame(val top: Int, val sample: RecordingSample)

  private fun frame(top: Int, timeUs: Long, settled: Boolean = false, ink: IntArray = apps): Frame {
    val noise = Random(timeUs)
    val pixels = ByteArray(columns * height) { i ->
      val x = i % columns
      val y = i / columns
      val j = (y - bar + top) * columns + x
      val background = wallpaper[i]
      fun layer(index: Int) = ink.getOrNull(index)?.takeIf { it >= 0 } ?: background
      val luma = when {
        y < bar -> if (y in 25..69 && x in 5..58) 204 else background
        y >= height - bar -> if (y in 1050..1056 && x in 21..42) 235 else background
        // Different coverage of the same edges when a gesture settles. No change
        // to the scroll position, document scale or underlying wallpaper.
        settled -> (layer(j - columns) + 2 * layer(j) + layer(j + columns)) / 4
        else -> layer(j)
      }
      (luma + noise.nextInt(-3, 4)).toByte()
    }
    return Frame(top, RecordingSample(timeUs, width, height, pixels))
  }

  @Test fun foregroundMotionWinsOverFixedWallpaperAndRepeatedRowSpacing() {
    val a = frame(182, 0).sample
    val b = frame(365, 42_000).sample
    assertEquals(183, a.offset(b))
    assertEquals(-183, b.offset(a))
  }

  @Test fun pauseRepaintsMoreThanAThirdOfEdgesWithoutBreakingTheNextStroke() {
    val moving = frame(427, 120_000).sample
    val held = frame(427, 310_000, settled = true).sample
    var edges = 0
    var repainted = 0
    for (i in bar * columns until (height - bar - 2) * columns) {
      val d = moving.value(i + 2 * columns) - moving.value(i)
      if (abs(d) < 50) continue
      edges++
      val after = held.value(i + 2 * columns) - held.value(i)
      if (abs(d - after) > 20) repainted++
    }
    assertTrue("rerasterized $repainted of $edges strong gradients", edges > 500 && repainted * 3 > edges)
    val frames = listOf(frame(0, 0), frame(157, 37_000), frame(294, 84_000),
      Frame(427, moving), Frame(427, held), frame(427, 700_000, true),
      frame(504, 752_000), frame(698, 813_000), frame(822, 860_000))
    val views = track(frames)
    assertEquals(822, views.last().position)
  }

  private fun track(frames: List<Frame>): List<RecordingView> {
    val tracker = RecordingTrack(8_000_000L)
    frames.forEach { tracker.observe(it.sample) }
    val views = tracker.finish {}
    val byTime = frames.associateBy { it.sample.timeUs }
    for (view in views) {
      val original = byTime.getValue(view.sample.timeUs)
      assertEquals("position at ${view.sample.timeUs} us", original.top, view.position)
      assertArrayEquals(original.sample.luma, view.sample.luma)
    }
    assertEquals(0, views.first().position)
    return views
  }

  @Test fun shortStepsIsolateBottomBounceFromChangesInRasterization() {
    val offsets = (0..bottom step 48).toList() +
      listOf(bottom + 28, bottom + 11, bottom, bottom, bottom, bottom)
    val views = track(offsets.mapIndexed { i, top -> frame(top, i * 48_000L) })
    assertEquals("retain the settled endpoint, not the farthest transient", bottom, views.last().position)
  }

  @Test fun repeatedStrokesAndPausesProduceOneCompleteDocumentAfterBounce() {
    val offsets = listOf(0, 84, 235, 386, 489, 489, 489, 551, 735, 867, 970, 970, 970,
      1077, 1261, 1404, 1508, bottom + 28, bottom + 11, bottom, bottom, bottom, bottom)
    val frames = offsets.mapIndexed { i, top ->
      frame(top, i * 48_000L, settled = i > 0 && offsets[i - 1] == top)
    }
    val views = track(frames)
    assertEquals("transient bounce must not extend the document", bottom, views.last().position)
    assertMosaic(views)
  }

  @Test fun wallpaperDoesNotBecomeAnOcclusionWhenPlanningFromKnownPositions() {
    // Isolate planning from motion estimation so a tracking failure cannot mask a mosaic defect.
    val views = listOf(0, 97, 264, 389, 501, 648, 779, 935, 1096, 1198, 1320, 1464, bottom)
      .mapIndexed { i, top -> RecordingView(frame(top, i * 43_000L).sample, top) }
    assertMosaic(views)
  }

  private fun assertMosaic(views: List<RecordingView>) {
    val mosaic = RecordingMosaic(views)
    assertEquals(width, mosaic.width)
    assertEquals(rows * pitch + 2 * bar, mosaic.height)
    val sources = views.associateBy { it.sample.timeUs }
    val covered = BooleanArray(width * mosaic.height)
    var area = 0
    for ((time, patches) in mosaic.plan {}) {
      val top = sources.getValue(time).position
      for (patch in patches) {
        val local = patch.y - top
        assertTrue(patch.width > 0 && patch.height > 0)
        assertTrue(patch.x >= 0 && patch.x + patch.width <= width)
        assertTrue("repeated header at ${patch.y}", local >= if (top == 0) 0 else bar)
        assertTrue("repeated footer at ${patch.y}", local + patch.height <= if (top == bottom) height else height - bar)
        area += patch.width * patch.height
        for (y in patch.y until patch.y + patch.height) {
          val start = y * width + patch.x
          covered.fill(true, start, start + patch.width)
        }
      }
    }
    assertEquals("each output pixel has one source", covered.size, area)
    assertTrue("uncovered pixels", covered.all { it })
  }

  @Test fun identicalWallpaperAndControlsCannotConnectUnrelatedIconSets() {
    val a = frame(147, 0).sample
    val b = frame(308, 50_000, ink = unrelated).sample
    assertNull(a.offset(b))
    assertNull(a.offset(b, revisit = true))
    assertNull(a.offset(frame(147, 50_000, ink = unrelated).sample))

    // Both runs are individually trackable. At the switch the grid advances by
    // the same 24 pixels as before, but none of its objects are the same.
    val first = (0..6).map { i -> frame(i * 24, i * 50_000L) }
    val second = (7..13).map { i -> frame(i * 24, i * 50_000L, ink = unrelated) }
    for (run in listOf(first, second)) {
      val standalone = RecordingTrack(8_000_000L)
      run.forEach { standalone.observe(it.sample) }
      assertEquals(144, standalone.finish {}.last().position)
    }
    assertNull(first.last().sample.offset(second.first().sample))
    assertThrows(ImportFailure::class.java) {
      val tracker = RecordingTrack(8_000_000L)
      (first + second).forEach { tracker.observe(it.sample) }
      tracker.finish {}
    }
  }
}
