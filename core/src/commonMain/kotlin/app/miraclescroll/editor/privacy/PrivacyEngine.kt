package app.miraclescroll.editor.privacy

internal data class PrivacyCandidate(
  val start: Int,
  val end: Int,
  val category: PrivacyCategory,
  val level: Int,
  val kind: String,
  val priority: Int
)

internal enum class PrivacyContext {
  PASSWORD, PIN, OTP, TOKEN, RECOVERY, CVV,
  NAME, EMAIL, PHONE, ADDRESS, LOGIN, CARD, BANK, ID, IP, DEVICE, ORDER, COORDINATES
}

internal object PrivacyEngine {
  fun classify(text: String, level: Int): List<PrivacyMatch> {
    if (level <= 0 || text.isBlank()) return emptyList()
    if (level >= 3) {
      val range = trimmedRange(text) ?: return emptyList()
      return listOf(PrivacyMatch(range.first, range.last + 1, PrivacyCategory.TEXT, 3, "ALL_TEXT"))
    }
    val lines = text.split('\n')
    val matches = classifyLinesInternal(lines, level)
    val offsets = IntArray(lines.size)
    var offset = 0
    for (index in lines.indices) {
      offsets[index] = offset
      offset += lines[index].length + 1
    }
    return matches.map {
      PrivacyMatch(offsets[it.line] + it.start, offsets[it.line] + it.end, it.category, it.level, it.kind)
    }
  }

  fun classifyLines(lines: List<String>, level: Int): List<PrivacyLineMatch> {
    if (level <= 0 || lines.isEmpty()) return emptyList()
    if (level >= 3) {
      return lines.mapIndexedNotNull { index, line ->
        val range = trimmedRange(line) ?: return@mapIndexedNotNull null
        PrivacyLineMatch(index, range.first, range.last + 1, PrivacyCategory.TEXT, 3, "ALL_TEXT")
      }
    }
    return classifyLinesInternal(lines, level)
  }

  private fun classifyLinesInternal(lines: List<String>, level: Int): List<PrivacyLineMatch> {
    val normalized = lines.map(::normalizePrivacyText)
    val output = ArrayList<PrivacyLineMatch>()
    var privateKeyBlock = false
    var recoveryRemaining = 0
    var previousAddress = false

    for (index in normalized.indices) {
      val line = normalized[index]
      if (line.isBlank()) {
        previousAddress = false
        continue
      }

      val upper = line.uppercase()
      val keyBegin = upper.contains("-----BEGIN") && upper.contains("PRIVATE KEY")
      val keyEnd = upper.contains("-----END") && upper.contains("PRIVATE KEY")
      if (privateKeyBlock || keyBegin) {
        val range = trimmedRange(line)
        if (range != null) {
          output.add(PrivacyLineMatch(index, range.first, range.last + 1,
            PrivacyCategory.SECRET, 1, "PRIVATE_KEY"))
        }
        if (keyEnd) privateKeyBlock = false else if (keyBegin) privateKeyBlock = true
        recoveryRemaining = 0
        previousAddress = false
        continue
      }
      if (keyEnd) privateKeyBlock = false

      val candidates = ArrayList<PrivacyCandidate>()
      val previousContext = if (index > 0) lineContext(normalized[index - 1]) else null
      val currentContext = lineContext(line)

      if (recoveryRemaining > 0) {
        if (looksLikeRecoveryCodeLine(line)) {
          val range = trimmedRange(line)
          if (range != null) {
            addCandidate(candidates, range.first, range.last + 1, PrivacyCategory.SECRET, 1,
              "RECOVERY_CODE", 98)
          }
          recoveryRemaining--
        } else {
          recoveryRemaining = 0
        }
      }
      if (currentContext == PrivacyContext.RECOVERY) recoveryRemaining = 6

      detectSecrets(line, candidates)
      if (previousContext != null && previousContext != currentContext && currentContext == null) {
        detectContextValue(line, previousContext, candidates, level)
      }

      if (level >= 2 && previousAddress && looksLikeAddressContinuation(line)) {
        val range = trimmedRange(line)
        if (range != null) {
          addCandidate(candidates, range.first, range.last + 1, PrivacyCategory.PERSONAL, 2,
            "ADDRESS", 82)
        }
      }
      if (level >= 2) detectPersonal(line, candidates)

      val selected = resolveCandidates(candidates, line.length)
      for (candidate in selected) {
        output.add(PrivacyLineMatch(index, candidate.start, candidate.end,
          candidate.category, candidate.level, candidate.kind))
      }

      val addressHere = currentContext == PrivacyContext.ADDRESS ||
        (previousContext == PrivacyContext.ADDRESS && looksLikeAddressValue(line)) ||
        (previousAddress && looksLikeAddressContinuation(line))
      previousAddress = addressHere
    }
    return output
  }

  private fun resolveCandidates(candidates: List<PrivacyCandidate>, length: Int): List<PrivacyCandidate> {
    val ordered = candidates.filter { it.start >= 0 && it.end <= length && it.start < it.end }
      .sortedWith(compareByDescending<PrivacyCandidate> { it.priority }
        .thenByDescending { it.end - it.start }
        .thenBy { it.start })
    val selected = ArrayList<PrivacyCandidate>()
    for (candidate in ordered) {
      if (selected.none { it.start < candidate.end && candidate.start < it.end }) {
        selected.add(candidate)
      }
    }
    return selected.sortedWith(compareBy<PrivacyCandidate> { it.start }.thenBy { it.end })
  }

  internal fun lineContext(line: String): PrivacyContext? {
    val cleaned = line.trim().trim(':', '=', '-', '>', '*', '•', '#').trim()
      .replace(WHITESPACE, " ").lowercase()
    if (cleaned.isEmpty() || cleaned.length > 48) return null
    return when (cleaned) {
      "password", "passcode", "pass word", "pwd", "pass", "new password", "current password",
      "confirm password", "password field", "protected password" -> PrivacyContext.PASSWORD
      "pin", "pin code", "security pin", "card pin", "passcode pin", "sim pin" -> PrivacyContext.PIN
      "otp", "one time code", "one-time code", "one time password", "one-time password",
      "verification code", "verify code", "authentication code", "auth code", "2fa", "2fa code",
      "mfa code", "totp", "totp code", "confirmation code" -> PrivacyContext.OTP
      "api key", "apikey", "api token", "access token", "auth token", "authentication token",
      "bearer token", "secret key", "client secret", "access key", "private key", "api secret",
      "authorization token", "session token", "token" -> PrivacyContext.TOKEN
      "recovery code", "recovery codes", "backup code", "backup codes", "recovery key",
      "recovery keys", "seed phrase", "recovery phrase", "mnemonic", "mnemonic phrase",
      "secret phrase", "two factor recovery codes" -> PrivacyContext.RECOVERY
      "cvv", "cvc", "cvv2", "cvc2", "cid", "card verification code", "card security code",
      "security code" -> PrivacyContext.CVV
      "name", "full name", "first name", "last name", "middle name", "given name",
      "family name", "surname", "your name", "recipient", "recipient name", "cardholder",
      "cardholder name", "account holder", "beneficiary", "beneficiary name", "contact name" -> PrivacyContext.NAME
      "email", "email address", "e-mail", "e-mail address" -> PrivacyContext.EMAIL
      "phone", "phone number", "mobile", "mobile number", "tel", "telephone", "cell",
      "cell phone", "whatsapp", "whatsapp number" -> PrivacyContext.PHONE
      "address", "street address", "shipping address", "billing address", "mailing address",
      "home address", "work address", "delivery address" -> PrivacyContext.ADDRESS
      "username", "user name", "login", "handle", "screen name", "account name", "user id",
      "login id" -> PrivacyContext.LOGIN
      "card number", "credit card", "credit card number", "debit card", "debit card number",
      "card no", "card no.", "pan", "primary account number" -> PrivacyContext.CARD
      "account number", "acct number", "account no", "account no.", "routing number",
      "routing transit number", "sort code", "iban", "bank account", "bank account number",
      "swift", "swift code", "bic", "bank details" -> PrivacyContext.BANK
      "id", "id number", "identification number", "national id", "national id number",
      "passport", "passport number", "driver's license", "drivers license", "driver license",
      "license number", "ssn", "social security", "social security number", "tax id", "tin",
      "aadhaar", "aadhar", "national insurance", "nino" -> PrivacyContext.ID
      "ip", "ip address", "ipv4", "ipv6" -> PrivacyContext.IP
      "device id", "device identifier", "imei", "meid", "serial", "serial number", "serial no",
      "android id", "advertising id", "ad id", "udid", "mac address" -> PrivacyContext.DEVICE
      "order", "order number", "order no", "order no.", "order id", "order #", "tracking",
      "tracking number", "tracking no", "tracking id", "shipment id", "booking", "booking id",
      "booking no", "booking reference", "booking ref", "reservation", "reservation id",
      "reservation code", "reservation number", "confirmation number", "confirmation id",
      "reference number", "reference no", "ref no", "ticket number", "pnr", "itinerary number" -> PrivacyContext.ORDER
      "coordinates", "coords", "location", "lat", "latitude", "lng", "lon", "longitude" -> PrivacyContext.COORDINATES
      else -> null
    }
  }

  private val WHITESPACE = Regex("\\s+")
}

internal fun trimmedRange(text: String): IntRange? {
  var start = 0
  var end = text.length
  while (start < end && text[start].isWhitespace()) start++
  while (end > start && text[end - 1].isWhitespace()) end--
  return if (start < end) start until end else null
}

internal fun addCandidate(
  candidates: MutableList<PrivacyCandidate>, start: Int, end: Int,
  category: PrivacyCategory, level: Int, kind: String, priority: Int
) {
  if (start >= 0 && start < end) {
    candidates.add(PrivacyCandidate(start, end, category, level, kind, priority))
  }
}

internal fun Char.isPrivacyWord(): Boolean = isLetterOrDigit() || this == '_'

internal fun hasWordBoundaries(text: String, start: Int, end: Int): Boolean =
  (start == 0 || !text[start - 1].isPrivacyWord()) &&
    (end == text.length || !text[end].isPrivacyWord())

internal fun normalizePrivacyText(text: String): String {
  if (text.isEmpty()) return text
  var changed = false
  val chars = CharArray(text.length)
  for (index in text.indices) {
    val original = text[index]
    val mapped = when (original) {
      '\u00A0', '\u2007', '\u202F' -> ' '
      '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> '-'
      '\u2018', '\u2019', '\u02BC' -> '\''
      '\u201C', '\u201D', '\u201E' -> '"'
      '\uFF0D' -> '-'
      '\uFF0E' -> '.'
      '\uFF0F' -> '/'
      '\uFF1A' -> ':'
      '\uFF20' -> '@'
      '\uFF3F' -> '_'
      else -> when {
        original in '\uFF10'..'\uFF19' -> (original.code - 0xFEE0).toChar()
        original in '\uFF21'..'\uFF3A' -> (original.code - 0xFEE0).toChar()
        original in '\uFF41'..'\uFF5A' -> (original.code - 0xFEE0).toChar()
        else -> CYRILLIC_LOOKALIKES[original] ?: original
      }
    }
    chars[index] = mapped
    if (mapped != original) changed = true
  }
  return if (changed) chars.concatToString() else text
}

private val CYRILLIC_LOOKALIKES: Map<Char, Char> = mapOf(
  'А' to 'A', 'В' to 'B', 'Е' to 'E', 'К' to 'K', 'М' to 'M', 'Н' to 'H', 'О' to 'O',
  'Р' to 'P', 'С' to 'C', 'Т' to 'T', 'У' to 'Y', 'Х' to 'X', 'І' to 'I', 'Ј' to 'J',
  'Ѕ' to 'S', 'Ԍ' to 'G', 'Ԛ' to 'Q', 'Ԝ' to 'W',
  'а' to 'a', 'е' to 'e', 'к' to 'k', 'м' to 'm', 'н' to 'h', 'о' to 'o', 'р' to 'p',
  'с' to 'c', 'у' to 'y', 'х' to 'x', 'і' to 'i', 'ј' to 'j', 'ѕ' to 's', 'ԁ' to 'd',
  'ԛ' to 'q', 'ԝ' to 'w', 'т' to 't'
)
