package app.miraclescroll.editor.privacy

enum class PrivacyCategory {
  SECRET,
  PERSONAL,
  TEXT
}

data class PrivacyMatch(
  val start: Int,
  val end: Int,
  val category: PrivacyCategory,
  val level: Int,
  val kind: String
)

data class PrivacyLineMatch(
  val line: Int,
  val start: Int,
  val end: Int,
  val category: PrivacyCategory,
  val level: Int,
  val kind: String
)

data class PrivacyStrip(
  val top: Int,
  val bottom: Int,
  val ownedTop: Int,
  val ownedBottom: Int
)

/** Shared source-pixel strip layout for native OCR and Vision scanners. */
object PrivacyStrips {
  private const val MAX_STRIP_HEIGHT = 1024
  private const val MIN_STRIP_HEIGHT = 256
  private const val MAX_STRIP_PIXELS = 2_000_000

  fun plan(width: Int, height: Int): List<PrivacyStrip> {
    if (width <= 0 || height <= 0) return emptyList()
    val stripHeight = minOf(MAX_STRIP_HEIGHT, maxOf(MIN_STRIP_HEIGHT, MAX_STRIP_PIXELS / width))
    val overlap = minOf(256, maxOf(64, stripHeight / 3))
    val step = maxOf(1, stripHeight - overlap)
    val tops = ArrayList<Int>()
    var top = 0
    while (true) {
      tops.add(top)
      if (top + stripHeight >= height) break
      var next = top + step
      if (next + stripHeight >= height) next = maxOf(top + 1, height - stripHeight)
      if (next <= top || next >= height) break
      top = next
    }

    val bounds = tops.map { minOf(height, it + stripHeight) }
    return tops.mapIndexed { index, start ->
      val end = bounds[index]
      val ownedTop = if (index == 0) 0 else (bounds[index - 1] + start) / 2
      val ownedBottom = if (index == tops.lastIndex) height else (end + tops[index + 1]) / 2
      PrivacyStrip(start, end, ownedTop.coerceIn(0, height), ownedBottom.coerceIn(ownedTop.coerceIn(0, height), height))
    }
  }
}

/** Exact UTF-16 substring offsets in the supplied text. */
object PrivacyClassifier {
  fun classify(text: String, level: Int): List<PrivacyMatch> = PrivacyEngine.classify(text, level)

  fun classifyLines(lines: List<String>, level: Int): List<PrivacyLineMatch> =
    PrivacyEngine.classifyLines(lines, level)
}
