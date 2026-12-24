package privacy

import app.miraclescroll.editor.privacy.PrivacyCategory
import app.miraclescroll.editor.privacy.PrivacyClassifier
import app.miraclescroll.editor.privacy.PrivacyStrips
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivacyClassifierTest {
  @Test fun levelsMaskSecretsThenPersonalDataThenOrdinaryEnglish() {
    val lines = listOf("Public notes", "Password: RiverPebble47", "Email: robin@example.com", "Meeting agenda")
    val secret = PrivacyClassifier.classifyLines(lines, 1)
    assertTrue(secret.isNotEmpty())
    assertTrue(secret.all { it.line == 1 && it.category == PrivacyCategory.SECRET })
    assertTrue(secret.any { it.start <= 10 && it.end >= lines[1].length })

    val personal = PrivacyClassifier.classifyLines(lines, 2)
    assertTrue(personal.containsAll(secret))
    assertTrue(personal.any { it.line == 2 && it.category == PrivacyCategory.PERSONAL &&
      it.start <= 7 && it.end >= lines[2].length })
    assertFalse(personal.any { it.line == 0 || it.line == 3 })

    val all = PrivacyClassifier.classifyLines(lines, 3)
    for ((index, text) in lines.withIndex()) {
      val matches = all.filter { it.line == index }
      assertTrue(text.indices.all { offset -> text[offset].isWhitespace() ||
        matches.any { offset in it.start until it.end } })
    }
    assertEquals(emptyList(), PrivacyClassifier.classifyLines(lines, 0))
    assertEquals(all, PrivacyClassifier.classifyLines(lines, 5))
  }

  @Test fun exactOffsetsDistinguishAdjacentPublicAndSensitiveFields() {
    val text = "🔎 Project notes | Email: robin@example.com | Status: Ready"
    val expected = "robin@example.com"
    val start = text.indexOf(expected)
    val matches = PrivacyClassifier.classify(text, 2)
    assertTrue(matches.all { it.start in text.indices && it.end in (it.start + 1)..text.length })
    val email = matches.single { text.substring(it.start, it.end) == expected }
    assertEquals(start, email.start)
    assertEquals(start + expected.length, email.end)
    assertEquals(PrivacyCategory.PERSONAL, email.category)
    assertFalse(matches.any { it.start < text.indexOf("Email:") || it.end > text.indexOf(" | Status") })
  }

  @Test fun adjacentNameAndPhoneLabelsYieldTwoExactPersonalValues() {
    val text = "Name: Jane Doe Phone number: 555-123-4567"
    assertEquals(emptyList(), PrivacyClassifier.classify(text, 1))
    val personal = PrivacyClassifier.classify(text, 2)
    assertEquals(listOf("Jane Doe", "555-123-4567"), personal.map { text.substring(it.start, it.end) })
    assertTrue(personal.all { it.category == PrivacyCategory.PERSONAL && it.level == 2 })
    assertEquals(listOf(text.indexOf("Jane"), text.indexOf("555")), personal.map { it.start })
  }

  @Test fun ordinaryLabelsAndMalformedValuesAreNotSensitive() {
    val lines = listOf("Build 840217", "Version 1.4.2", "Password reset instructions",
      "Email: robin@", "Release date: 2026-12-23", "Card layout settings", "", "   ")
    assertEquals(emptyList(), PrivacyClassifier.classifyLines(lines, 2))
    assertEquals(emptyList(), PrivacyClassifier.classify(" \t ", 3))
  }

  @Test fun labeledOtpIsASecretAndCardRequiresPersonalDataLevelAndValidChecksum() {
    val valid = "4111 1111 1111 1111"
    val invalid = "4111 1111 1111 1112"
    val cases = listOf("OTP: 840217", "Card number: $valid", "Layout sample $invalid")
    val results = PrivacyClassifier.classifyLines(cases, 1)
    assertTrue(results.any { it.line == 0 && it.category == PrivacyCategory.SECRET &&
      cases[0].substring(it.start, it.end).contains("840217") })
    assertFalse(results.any { it.line != 0 })
    val personal = PrivacyClassifier.classifyLines(cases, 2)
    assertTrue(personal.any { it.line == 1 && it.category == PrivacyCategory.PERSONAL &&
      cases[1].substring(it.start, it.end).contains(valid) })
    assertFalse(personal.any { it.line == 2 })
  }

  @Test fun veryTallScannerStripsOverlapButEveryNativeRowHasOnlyOneOwner() {
    val height = 127660
    for (width in listOf(1440, 8192)) {
      val strips = PrivacyStrips.plan(width, height)
      assertTrue(strips.size > 1)
      assertEquals(0, strips.first().top)
      assertEquals(0, strips.first().ownedTop)
      assertEquals(height, strips.last().bottom)
      assertEquals(height, strips.last().ownedBottom)
      for (strip in strips) {
        assertTrue(strip.top <= strip.ownedTop && strip.ownedTop < strip.ownedBottom)
        assertTrue(strip.ownedBottom <= strip.bottom)
        assertTrue(strip.bottom - strip.top <= 1024)
      }
      for ((a, b) in strips.zipWithNext()) {
        assertTrue(a.top < b.top && b.top < a.bottom)
        assertEquals(a.ownedBottom, b.ownedTop)
      }
    }
    assertEquals(emptyList(), PrivacyStrips.plan(0, height))
  }
}
