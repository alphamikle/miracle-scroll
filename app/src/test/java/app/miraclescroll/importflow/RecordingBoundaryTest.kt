package app.miraclescroll.importflow

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class RecordingBoundaryTest {
  private val width = 512
  private val height = 960
  private val footerTop = 880
  private val columns = RECORDING_COLUMNS
  private val stops = listOf(0, 147, 318, 466, 641, 827, 982)
  private val peak = stops.last()
  private var time = 0L

  // Dark, opaque strokes on pale cards. Store document pixels independently
  // of the screen-space backdrop so each output row has a known source.
  private fun cards(): IntArray {
    val random = Random(907)
    val pixels = IntArray((height + peak) * columns) { i ->
      if (i / columns % 156 < 142 && i % columns in 2..61) 240 else 223
    }
    for (top in 0..height + peak - 156 step 156) {
      for (line in 0..4) {
        val y = top + 12 + 26 * line
        val end = random.nextInt(39, 60)
        var x = 5
        while (x < end) {
          val right = minOf(end, x + random.nextInt(3, 9))
          for (col in x until right) {
            val size = random.nextInt(8, 16)
            for (row in y until y + size) pixels[row * columns + col] = 35 + line * 9
          }
          x = right + 2
        }
      }
    }
    return pixels
  }

  private fun sample(value: (Int, Int) -> Int): RecordingSample {
    time += 50_000L
    val noise = Random(time)
    val data = ByteArray(columns * height) { i ->
      (value(i % columns, i / columns) + noise.nextInt(-1, 2)).toByte()
    }
    return RecordingSample(time, width, height, data)
  }

  private fun page(doc: IntArray, top: Int, translucent: Boolean = false) = sample { x, y ->
    val color = doc[(top + y) * columns + x]
    when {
      y < 80 || y >= footerTop -> 110
      translucent && color > 200 -> (2 * color + 30 + 190 * y / height) / 3
      else -> color
    }
  }

  private fun track(frames: List<RecordingSample>): List<RecordingView> {
    val tracker = RecordingTrack(8_000_000L)
    frames.forEach(tracker::observe)
    return tracker.finish {}
  }

  @Test fun returningToTheOpeningScreenCannotEraseAnotherHeldPageAfterScrolling() {
    fun still(seed: Int): List<RecordingSample> {
      val random = Random(seed)
      val texture = IntArray(columns * height) { random.nextInt(24, 231) }
      return List(5) { sample { x, y -> texture[y * columns + x] } }
    }
    val opening = still(174)
    val doc = cards()
    val scroll = stops.map { page(doc, it) }
    val gap = still(396)
    val closing = still(174)
    assertEquals(0, opening.first().offset(closing.last()))
    assertEquals(0, gap.first().offset(gap.last()))
    assertNull(gap.first().offset(closing.first()))
    assertNull(scroll.last().offset(gap.first()))
    // Control: the same opening and closing frames are harmless without the gap.
    assertEquals(stops, track(opening + scroll + closing).map { it.position }.distinct())
    assertThrows(ImportFailure::class.java) { track(opening + scroll + gap + closing) }
  }

  @Test fun shortReversalAndPausePreserveTheNewlyExposedLastTextLine() {
    val doc = cards()
    val lineHeight = 36
    val end = peak + footerTop
    doc.fill(240, (end - 2 * lineHeight - 4) * columns, end * columns)
    // Consecutive rows repeat a label. At the two endpoints its strokes line up
    // on screen, but the last occurrence is visible only at the farthest scroll.
    for (baseline in listOf(end - lineHeight, end)) {
      for (x in listOf(7, 8, 11, 12, 13, 17, 18, 22, 23)) {
        for (y in baseline - 26 until baseline - 11) doc[y * columns + x] = 34
      }
    }
    val scroll = stops.map { page(doc, it) }
    val held = List(6) { page(doc, peak - lineHeight) }
    val views = track(scroll + held)
    assertEquals(peak, views.last().position)
    val mosaic = RecordingMosaic(views)
    assertEquals(height + peak, mosaic.height)
    val x = (2 * 11 + 1) * width / (2 * columns)
    val y = end - 20
    val owners = mosaic.plan {}.filterValues { patches ->
      patches.any { x in it.x until it.x + it.width && y in it.y until it.y + it.height }
    }
    assertEquals(setOf(scroll.last().timeUs), owners.keys)
  }

  @Test fun translucentCardsUseAlignedStrokesAndChangeSourcesOnlyBetweenLines() {
    val doc = cards()
    val holds = stops.map { top -> List(5) { page(doc, top, translucent = true) } }
    for (i in 1 until stops.size) {
      val dy = stops[i] - stops[i - 1]
      var fill = 0
      var changed = 0
      var strokes = 0
      for (y in 80 until footerTop - dy) for (x in 0 until columns) {
        val a = holds[i - 1].last().value((y + dy) * columns + x)
        val b = holds[i].last().value(y * columns + x)
        if (doc[(stops[i] + y) * columns + x] > 200) {
          fill++
          if (abs(a - b) > 5) changed++
        } else {
          strokes++
          if (abs(a - b) > 2) fail("unaligned ink at stop $i, column $x, row $y")
        }
      }
      assertTrue(strokes > 0 && changed * 2 > fill)
    }
    val views = track(holds.flatten())
    assertEquals(stops, views.map { it.position }.distinct())
    assertFalse("the opaque wallpaper heuristic must not explain this case", RecordingBands.detect(views))
    assertTrue("expected translucent layer mode", views.all { it.translucent })
    val mosaic = RecordingMosaic(views)
    val plan = mosaic.plan {}
    assertEquals(width * (height + peak), plan.values.flatten().sumOf { it.width * it.height })
    assertTrue(mosaic.fades.isNotEmpty())
    for (gap in mosaic.fades) {
      for (row in gap.start until gap.end) for (x in 0 until columns) {
        if (doc[row * columns + x] <= 200) fail("blended text at row $row, column $x")
      }
    }
  }

  @Test fun floatingControlOnTranslucentCardsMustUseUnobscuredSources() {
    val doc = cards()
    val controlX = 50..55
    val controlY = 456..503
    val originals = mutableMapOf<Long, Int>()
    val frames = stops.flatMap { top ->
      List(5) {
        val clean = page(doc, top, translucent = true)
        val pixels = clean.luma.copyOf()
        // A fixed dark square with a light plus. Some of the underlying
        // card shows through, but its vertical edges stay at the same x.
        for (y in controlY) for (x in controlX) {
          val i = y * columns + x
          val plus = x in 52..53 && y in 464..495 || x in 51..54 && y in 476..483
          val overlay = if (plus) 248 else 12
          pixels[i] = ((15 * overlay + clean.value(i)) / 16).toByte()
        }
        originals[clean.timeUs] = top
        RecordingSample(clean.timeUs, width, height, pixels)
      }
    }
    val views = track(frames)
    assertEquals(stops, views.map { it.position }.distinct())
    assertTrue(views.all { it.translucent })
    val mosaic = RecordingMosaic(views)
    val plan = mosaic.plan {}
    assertTrue("a persistent control requires local recovery", mosaic.fades.isEmpty())
    assertEquals(width * (height + peak), plan.values.flatten().sumOf { it.width * it.height })

    // Check every point covered in any source. The selected timestamp must
    // expose it in a different viewport, including otherwise hidden text.
    var ink = 0
    for (top in stops) for (y in controlY) for (x in controlX) {
      val row = top + y
      val pixel = (2 * x + 1) * width / (2 * columns)
      val owner = plan.entries.single { (_, patches) ->
        patches.any { pixel in it.x until it.x + it.width && row in it.y until it.y + it.height }
      }
      val local = row - originals.getValue(owner.key)
      if (local !in 80 until footerTop || local in controlY) {
        fail("covered source at document row $row, column $x, source row $local")
      }
      if (doc[row * columns + x] <= 200) ink++
    }
    assertTrue("fixture must cover real strokes", ink > 0)
  }
}
