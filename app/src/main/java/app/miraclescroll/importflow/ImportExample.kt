package app.miraclescroll.importflow

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp

/** Repeated colored blocks show how two overlapping views become a single page. */
@Composable
internal fun ImportExample(recording: Boolean) {
  val colors = MaterialTheme.colorScheme
  Canvas(Modifier.widthIn(max = 264.dp).fillMaxWidth().height(154.dp)) {
    val scale = minOf(size.width / 264, size.height / 154)
    withTransform({
      translate((size.width - scale * 264) / 2, (size.height - scale * 154) / 2)
      scale(scale, scale, Offset.Zero)
    }) {
      fun page(x: Float, y: Float, first: Int, count: Int) {
        val height = 16f + count * 31
        drawRoundRect(colors.primaryContainer, Offset(x - 3, y - 3), Size(90f, height + 6), CornerRadius(13f))
        drawRoundRect(colors.surface, Offset(x, y), Size(84f, height), CornerRadius(10f))
        repeat(count) { index ->
          val lineY = y + 13 + index * 31
          val line = first + index
          val ink = if (line % 2 == 0) colors.primary else colors.secondary
          drawRoundRect(ink.copy(alpha = if (line < 2) .8f else .45f),
            Offset(x + 8, lineY), Size(20f, 20f), CornerRadius(6f))
          drawRoundRect(colors.onSurfaceVariant, Offset(x + 34, lineY + 2), Size(40f, 5f), CornerRadius(3f))
          drawRoundRect(colors.outlineVariant, Offset(x + 34, lineY + 12), Size(34f - line * 4, 5f), CornerRadius(3f))
        }
      }
      if (recording) {
        page(16f, 22f, 0, 3)
        drawCircle(colors.primary, 21f, Offset(58f, 77f))
        drawPath(Path().apply {
          moveTo(53f, 67f)
          lineTo(68f, 77f)
          lineTo(53f, 87f)
          close()
        }, colors.onPrimary)
      } else {
        page(5f, 6f, 0, 3)
        page(27f, 38f, 1, 3)
      }
      drawLine(colors.primary, Offset(125f, 77f), Offset(154f, 77f), 4f)
      drawLine(colors.primary, Offset(143f, 65f), Offset(155f, 78f), 4f)
      drawLine(colors.primary, Offset(143f, 89f), Offset(155f, 76f), 4f)
      page(175f, 7f, 0, 4)
    }
  }
}
