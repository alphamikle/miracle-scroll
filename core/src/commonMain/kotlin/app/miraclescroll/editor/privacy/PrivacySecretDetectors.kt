package app.miraclescroll.editor.privacy

private val PASSWORD_LABEL = Regex(
  """\b(?:password|passcode|password|pwd|pass)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val PIN_LABEL = Regex(
  """\b(?:pin(?:\s*code)?|security\s+pin|card\s+pin|sim\s+pin)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val OTP_LABEL = Regex(
  """\b(?:otp|one[- ]time\s+(?:password|passcode|code)|verification\s+code|verify\s+code|authentication\s+code|auth\s+code|2fa(?:\s+code)?|mfa(?:\s+code)?|totp(?:\s+code)?|login\s+code)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val CVV_LABEL = Regex(
  """\b(?:cvv\d?|cvc\d?|cid|card\s+verification\s+(?:code|value)|card\s+security\s+code)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val TOKEN_LABEL = Regex(
  """\b(?:api[\s_-]*(?:key|token|secret)|apikey|auth(?:entication)?[\s_-]*token|access[\s_-]*token|refresh[\s_-]*token|bearer[\s_-]*token|secret[\s_-]*key|client[\s_-]*secret|private[\s_-]*key|access[\s_-]*key|authorization[\s_-]*token|session[\s_-]*token|token)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val AUTH_HEADER = Regex(
  """\b(?:authorization|auth)\s*[:=]\s*(?:bearer|basic|token)\s+([A-Za-z0-9._~+/=-]{6,512})""",
  RegexOption.IGNORE_CASE
)
private val TOKEN_VALUE = Regex("""(?:bearer\s+|basic\s+)?([A-Za-z0-9._~+/=-]{6,512})""", RegexOption.IGNORE_CASE)
private val RECOVERY_LABEL = Regex(
  """\b(?:recovery\s+codes?|backup\s+codes?|recovery\s+keys?|seed\s+phrase|recovery\s+phrase|mnemonic(?:\s+phrase)?|secret\s+phrase|two[\s-]factor\s+recovery\s+codes?)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val PIN_VALUE = Regex("""(?:\d(?:[ -]?\d){3,7})(?!\d)""")
private val OTP_VALUE = Regex("""\b(?:[A-Za-z0-9]{3,4}[- ][A-Za-z0-9]{3,4}|[A-Za-z0-9]{4,10})\b""")
private val DIGIT_CODE = Regex("""\b(\d{3,4})\b""")

private val KNOWN_TOKENS = listOf(
  Regex("""\beyJ[A-Za-z0-9_-]{6,512}\.[A-Za-z0-9_-]{6,512}\.[A-Za-z0-9_-]{6,512}"""),
  Regex("""\b(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{8,128}"""),
  Regex("""\bgh[pousr]_[A-Za-z0-9]{16,128}"""),
  Regex("""\bgithub_pat_[A-Za-z0-9_]{16,128}"""),
  Regex("""\bAKIA[0-9A-Z]{16}"""),
  Regex("""\bxox[baprs]-[A-Za-z0-9-]{8,128}"""),
  Regex("""\bAIza[0-9A-Za-z_-]{20,128}"""),
  Regex("""\bya29\.[A-Za-z0-9_-]{10,256}""")
)
private val BEARER_TOKEN = Regex("""\bBearer\s+([A-Za-z0-9._~+/=-]{8,512})""")
private val BASIC_TOKEN = Regex("""\bBasic\s+([A-Za-z0-9+/=]{8,512})""")

private val NON_VALUES = setOf(
  "required", "optional", "hidden", "show", "hide", "forgot", "reset", "enter", "none",
  "null", "true", "false", "expired", "invalid", "strong", "weak", "enabled", "disabled",
  "change", "create", "confirm", "verify", "manage", "save", "settings", "help", "text",
  "value", "field", "button", "placeholder", "example"
)

internal fun detectSecrets(line: String, candidates: MutableList<PrivacyCandidate>) {
  for (match in PASSWORD_LABEL.findAll(line)) {
    val range = valueRange(line, match.range.last + 1, line.length) ?: continue
    val value = line.substring(range.first, range.last + 1)
    if (value.length < 3 || value.length > 256 || !isUsableSecretValue(value)) continue
    addCandidate(candidates, range.first, range.last + 1, PrivacyCategory.SECRET, 1,
      "PASSWORD", 106)
  }

  for (match in PIN_LABEL.findAll(line)) {
    val start = match.range.last + 1
    if (start >= line.length) continue
    val found = PIN_VALUE.find(line, start) ?: continue
    if (found.range.first > start + 4) continue
    if (found.range.first > 0 && line[found.range.first - 1].isDigit()) continue
    if (found.range.last + 1 < line.length && line[found.range.last + 1].isDigit()) continue
    val digits = found.value.count { it.isDigit() }
    if (digits in 4..8) {
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "PIN", 100)
    }
  }

  for (match in OTP_LABEL.findAll(line)) {
    val start = match.range.last + 1
    val windowEnd = minOf(line.length, start + 24)
    if (start >= windowEnd) continue
    val found = OTP_VALUE.find(line, start) ?: continue
    if (found.range.first >= windowEnd) continue
    val value = found.value
    val digits = value.count { it.isDigit() }
    if (digits in 4..8 && value.length <= 12 && !isNonValue(value)) {
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "OTP", 102)
    }
  }

  for (match in CVV_LABEL.findAll(line)) {
    val start = match.range.last + 1
    val found = DIGIT_CODE.find(line, start) ?: continue
    if (found.range.first <= start + 4) {
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "CVV", 106)
    }
  }

  for (match in TOKEN_LABEL.findAll(line)) {
    val text = line.substring(match.range.last + 1)
    val found = TOKEN_VALUE.find(text) ?: continue
    if (!isUsableSecretValue(found.groupValues[1])) continue
    val token = found.groups[1] ?: continue
    addCandidate(candidates, match.range.last + 1 + token.range.first,
      match.range.last + 1 + token.range.last + 1, PrivacyCategory.SECRET, 1,
      "API_TOKEN", 102)
  }

  for (match in AUTH_HEADER.findAll(line)) {
    val token = match.groups[1] ?: continue
    addCandidate(candidates, token.range.first, token.range.last + 1,
      PrivacyCategory.SECRET, 1, "AUTH_TOKEN", 108)
  }
  for (pattern in KNOWN_TOKENS) {
    for (match in pattern.findAll(line)) {
      if (hasWordBoundaries(line, match.range.first, match.range.last + 1)) {
        addCandidate(candidates, match.range.first, match.range.last + 1,
          PrivacyCategory.SECRET, 1, "API_TOKEN", 110)
      }
    }
  }
  for (match in BEARER_TOKEN.findAll(line)) {
    val token = match.groups[1] ?: continue
    addCandidate(candidates, token.range.first, token.range.last + 1,
      PrivacyCategory.SECRET, 1, "AUTH_TOKEN", 108)
  }
  for (match in BASIC_TOKEN.findAll(line)) {
    val token = match.groups[1] ?: continue
    addCandidate(candidates, token.range.first, token.range.last + 1,
      PrivacyCategory.SECRET, 1, "AUTH_TOKEN", 108)
  }

  for (match in RECOVERY_LABEL.findAll(line)) {
    val restStart = match.range.last + 1
    val range = valueRange(line, restStart, line.length)
    val rest = if (range == null) "" else line.substring(range.first, range.last + 1)
    val explicit = match.value.trimEnd().endsWith(":") || match.value.trimEnd().endsWith("=")
    if (range != null && explicit && looksLikeRecoveryValue(rest)) {
      addCandidate(candidates, range.first, range.last + 1, PrivacyCategory.SECRET, 1,
        "RECOVERY_CODE", 112)
    } else if (range != null && rest.isNotEmpty() && looksLikeRecoveryCodeLine(rest)) {
      addCandidate(candidates, range.first, range.last + 1, PrivacyCategory.SECRET, 1,
        "RECOVERY_CODE", 112)
    }
  }

  val trimmed = trimmedRange(line)
  if (trimmed != null) {
    val value = line.substring(trimmed.first, trimmed.last + 1)
    if (looksLikeMnemonic(value)) {
      addCandidate(candidates, trimmed.first, trimmed.last + 1, PrivacyCategory.SECRET, 1,
        "SEED_PHRASE", 104)
    }
  }
}

internal fun detectSecretContextValue(
  line: String, context: PrivacyContext, candidates: MutableList<PrivacyCandidate>
): Boolean {
  val trimmed = trimmedRange(line) ?: return false
  val value = line.substring(trimmed.first, trimmed.last + 1)
  when (context) {
    PrivacyContext.PASSWORD -> {
      if (value.length !in 3..256 || !isUsableSecretValue(value) || countWords(value) > 6) return false
      addCandidate(candidates, trimmed.first, trimmed.last + 1, PrivacyCategory.SECRET, 1,
        "PASSWORD", 105)
      return true
    }
    PrivacyContext.PIN -> {
      val found = PIN_VALUE.find(line) ?: return false
      if (found.value.count { it.isDigit() } !in 4..8) return false
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "PIN", 100)
      return true
    }
    PrivacyContext.OTP -> {
      val found = OTP_VALUE.find(line) ?: return false
      val digits = found.value.count { it.isDigit() }
      if (digits !in 4..8 || isNonValue(found.value)) return false
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "OTP", 102)
      return true
    }
    PrivacyContext.TOKEN -> {
      val found = TOKEN_VALUE.find(line) ?: return false
      if (!isUsableSecretValue(found.groupValues[1])) return false
      val token = found.groups[1] ?: return false
      addCandidate(candidates, token.range.first, token.range.last + 1,
        PrivacyCategory.SECRET, 1, "API_TOKEN", 102)
      return true
    }
    PrivacyContext.RECOVERY -> {
      if (!looksLikeRecoveryValue(value) && !looksLikeRecoveryCodeLine(value)) return false
      addCandidate(candidates, trimmed.first, trimmed.last + 1, PrivacyCategory.SECRET, 1,
        "RECOVERY_CODE", 108)
      return true
    }
    PrivacyContext.CVV -> {
      val found = DIGIT_CODE.find(line) ?: return false
      addCandidate(candidates, found.range.first, found.range.last + 1,
        PrivacyCategory.SECRET, 1, "CVV", 106)
      return true
    }
    else -> return false
  }
}

private fun isUsableSecretValue(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.isEmpty()) return false
  if (isNonValue(trimmed)) return false
  if (trimmed.any { it.isLetterOrDigit() }) return true
  return trimmed.length >= 4 && trimmed.all { it == '*' || it == '•' || it == '·' }
}

private fun isNonValue(value: String): Boolean = value.trim().lowercase() in NON_VALUES

internal fun valueRange(line: String, from: Int, to: Int): IntRange? {
  var start = from.coerceIn(0, line.length)
  var end = to.coerceIn(start, line.length)
  while (start < end && line[start].isWhitespace()) start++
  while (end > start && line[end - 1].isWhitespace()) end--
  if (start < end && line[start] == '"' && line[end - 1] == '"') {
    start++
    end--
    while (start < end && line[start].isWhitespace()) start++
    while (end > start && line[end - 1].isWhitespace()) end--
  }
  while (end > start && (line[end - 1] == '.' || line[end - 1] == ',' || line[end - 1] == ';')) end--
  return if (start < end) start until end else null
}

private fun countWords(value: String): Int = value.split(Regex("\\s+")).count { it.isNotEmpty() }

internal fun looksLikeRecoveryValue(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.length < 6 || trimmed.length > 512 || isNonValue(trimmed)) return false
  return trimmed.any { it.isLetterOrDigit() }
}

internal fun looksLikeRecoveryCodeLine(line: String): Boolean {
  val words = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
  if (words.isEmpty() || words.size > 24) return false
  if (words.size >= 12 && words.all { it.matches(Regex("[a-z]{3,10}")) }) return true
  if (words.size > 16) return false
  var digits = 0
  for (word in words) {
    if (!word.matches(Regex("[A-Za-z0-9-]{3,32}"))) return false
    if (word.any { it.isDigit() }) digits++
  }
  return digits > 0 && digits * 2 >= words.size
}

private fun looksLikeMnemonic(line: String): Boolean {
  val trimmed = line.trim()
  if (trimmed.isEmpty() || trimmed.any { !(it.isLetter() || it == ' ') }) return false
  val words = trimmed.lowercase().split(' ').filter { it.isNotEmpty() }
  if (words.size !in listOf(12, 15, 18, 21, 24)) return false
  return words.all { it.length in 3..10 && it.all(Char::isLetter) }
}
