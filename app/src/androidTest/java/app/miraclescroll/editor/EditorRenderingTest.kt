package app.miraclescroll.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import app.miraclescroll.owned
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorRenderingTest {
  private val viewport = Rect(0, 0, 240, 180)

  @Test fun shapeRastersRespectFillAndDistinguishRoundedAndStraightEdges() {
    val tools = listOf(EditorTool.RECTANGLE, EditorTool.ROUNDED_RECTANGLE, EditorTool.CIRCLE,
      EditorTool.ELLIPSE, EditorTool.POLYGON)
    for (tool in tools) {
      val height = if (tool == EditorTool.CIRCLE) 80f else 64f
      val shape = EditorObject(1, tool, EditorFrame(50f, 30f, 80f, height),
        EditorStyle(color = Color.BLUE, stroke = 4f, fill = Color.CYAN, sides = 3))
      render(listOf(shape)) { raster ->
        assertEquals(tool.label, Color.CYAN, raster.getPixel(90, 62))
        assertEquals(tool.label, Color.WHITE, raster.getPixel(48 - 3, 29))
        val corner = raster.getPixel(51, 31)
        if (tool == EditorTool.RECTANGLE) assertEquals(tool.label, Color.BLUE, corner)
        else assertEquals(tool.label, Color.WHITE, corner)
      }
    }
  }

  @Test fun arrowsAndPointersHaveDirectionalMarksBesidesTheirShafts() {
    val frame = EditorFrame(40f, 70f, 130f, 20f)
    val points = listOf(EditorPoint(0f, 10f), EditorPoint(130f, 10f))
    val style = EditorStyle(color = Color.BLUE, stroke = 6f)
    val line = EditorObject(1, EditorTool.LINE, frame, style, points = points)
    val arrow = line.copy(tool = EditorTool.ARROW)
    val pointer = line.copy(tool = EditorTool.POINTER)
    for (item in listOf(line, arrow, pointer)) {
      render(listOf(item)) { raster ->
        assertEquals(item.tool.label, Color.BLUE, raster.getPixel(105, 80))
        assertEquals(item.tool.label, Color.WHITE, raster.getPixel(105, 72))
        assertEquals(item.tool.label, if (item.tool == EditorTool.LINE) Color.WHITE else Color.BLUE,
          raster.getPixel(154, 72))
        assertEquals(item.tool.label, if (item.tool == EditorTool.POINTER) Color.BLUE else Color.WHITE,
          raster.getPixel(40, 74))
      }
    }
  }

  @Test fun erasingInkRevealsEarlierObjectsAndHighlighterIsTranslucent() {
    val shape = EditorObject(1, EditorTool.RECTANGLE, EditorFrame(30f, 30f, 140f, 100f),
      EditorStyle(color = Color.GREEN, fill = Color.GREEN))
    val pencil = stroke(2, EditorTool.PENCIL, y = 65f, EditorStyle(color = Color.BLUE, stroke = 6f))
    val marker = stroke(3, EditorTool.MARKER, y = 91f, EditorStyle(color = Color.RED, stroke = 14f))
    val highlighter = stroke(4, EditorTool.HIGHLIGHTER, y = 150f,
      EditorStyle(color = Color.YELLOW, opacity = 0.5f, stroke = 18f))
    val erasedMarker = marker.copy(erasures = listOf(EditorErasure(
      listOf(EditorPoint(60f, 0f), EditorPoint(60f, 20f)), 18f)))
    render(listOf(shape, pencil, erasedMarker, highlighter)) { raster ->
      assertEquals(Color.BLUE, raster.getPixel(106, 65))
      assertEquals(Color.RED, raster.getPixel(130, 91))
      assertEquals(Color.GREEN, raster.getPixel(100, 91))
      assertEquals(Color.GREEN, raster.getPixel(149, 65 + 6))
      assertEquals(Color.rgb(255, 255, 127), raster.getPixel(100, 150))
      assertEquals(Color.WHITE, raster.getPixel(100, 161))
    }
  }

  @Test fun multilineTextStylesAffectRenderedPixelsAndAlignment() {
    val box = EditorFrame(12f, 10f, 210f, 150f)
    val style = EditorStyle(color = Color.BLUE, background = Color.YELLOW, font = EditorFont.SERIF,
      fontSize = 30f, bold = true, italic = true, underline = true, strike = true,
      alignment = EditorAlignment.RIGHT, lineSpacing = 1.5f, outline = Color.RED, shadow = Color.BLACK)
    val label = EditorObject(1, EditorTool.TEXT, box, style, text = "Alpha\nBeta")
    render(listOf(label)) { raster ->
      assertEquals(Color.YELLOW, raster.getPixel(40, 100))
      assertEquals(Color.WHITE, raster.getPixel(232, 90))
      val inkRows = (15 until 150).filter { y -> (105 until 212).any { x -> raster.getPixel(x, y) == Color.BLUE } }
      assertTrue("Both lines render, with a visible gap", inkRows.zipWithNext().any { (a, b) -> b - a > 10 })
      assertTrue("First line is rendered", inkRows.any { it < 65 })
      assertTrue("Second line is rendered", inkRows.any { it >= 65 })
      assertFalse("Right-aligned short lines leave the left half empty",
        (25 until 105).any { x -> inkRows.any { y -> raster.getPixel(x, y) == Color.BLUE } })
      assertTrue("Outline contributes colored pixels",
        inkRows.any { y -> (105 until 212).any { x -> Color.red(raster.getPixel(x, y)) > 180 &&
          Color.green(raster.getPixel(x, y)) < 80 } })
    }
  }

  @Test fun annotationBackgroundsAndBadgeNumberAreVisible() {
    val style = EditorStyle(color = Color.WHITE, background = Color.BLUE, stroke = 4f, fontSize = 20f,
      alignment = EditorAlignment.CENTER)
    val badge = EditorObject(1, EditorTool.BADGE, EditorFrame(20f, 25f, 50f, 50f), style, number = 8)
    val callout = EditorObject(2, EditorTool.CALLOUT, EditorFrame(84f, 25f, 118f, 85f), style, text = "Note")
    val frame = EditorObject(3, EditorTool.FRAME, EditorFrame(20f, 120f, 180f, 45f), style, text = "Title")
    render(listOf(badge, callout, frame), background = Color.BLACK) { raster ->
      assertEquals(Color.BLUE, raster.getPixel(45, 35))
      assertTrue((31 until 59).any { x -> (38 until 62).any { y -> raster.getPixel(x, y) == Color.WHITE } })
      assertTrue("The callout tail extends below the body",
        (105 until 140).any { x -> raster.getPixel(x, 104) == Color.BLUE })
      assertEquals(Color.BLACK, raster.getPixel(177, 105))
      assertEquals(Color.BLUE, raster.getPixel(35, 130))
      assertEquals(Color.BLACK, raster.getPixel(110, 161))
    }
  }

  @Test fun rotatedCoverUsesOpaquePixelsEvenWithATranslucentStyle() {
    val item = EditorObject(1, EditorTool.COVER, EditorFrame(65f, 40f, 100f, 60f),
      EditorStyle(color = 0x34244668, opacity = 0.13f), rotation = 31f)
    Bitmap.createBitmap(viewport.width(), viewport.height(), Bitmap.Config.ARGB_8888).owned { raster ->
      raster.eraseColor(Color.MAGENTA)
      Canvas(raster).drawEditorCover(item)
      val cover = 0xff244668.toInt()
      assertEquals(cover, raster.getPixel(115, 70))
      assertEquals(Color.MAGENTA, raster.getPixel(12, 14))
      for (y in 0 until raster.height) {
        for (x in 0 until raster.width) {
          val pixel = raster.getPixel(x, y)
          assertTrue("Cover edge should be binary at ($x,$y)", pixel == cover || pixel == Color.MAGENTA)
        }
      }
    }
  }

  private fun stroke(id: Long, tool: EditorTool, y: Float, style: EditorStyle) =
    EditorObject(id, tool, EditorFrame(40f, y - 10f, 100f, 20f), style,
      points = listOf(EditorPoint(0f, 10f), EditorPoint(100f, 10f)))

  private fun render(
    items: List<EditorObject>, background: Int = Color.WHITE, verify: (Bitmap) -> Unit
  ) = Bitmap.createBitmap(viewport.width(), viewport.height(), Bitmap.Config.ARGB_8888).owned { bitmap ->
    bitmap.eraseColor(background)
    Canvas(bitmap).drawEditorObjects(items, viewport)
    verify(bitmap)
  }
}
