package app.miraclescroll.editor.privacy

private val EMAIL = Regex(
  """[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+"""
)
private val SSN = Regex("""\b\d{3}-\d{2}-\d{4}\b""")
private val MAC = Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")
private val UUID = Regex("""\b[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\b""")
private val CARD_STRUCTURE = Regex("""^\d+(?:[ -]\d+)*$""")
private val CARD_LABEL_PREFIX = Regex(
  """\b(?:card\s*(?:number|no\.?)?|credit\s+card|debit\s+card|pan)\b\s*[:=]?\s*$""",
  RegexOption.IGNORE_CASE
)
private val CARD_LABEL = Regex(
  """\b(?:card\s*(?:number|no\.?)?|credit\s+card(?:\s+number)?|debit\s+card(?:\s+number)?|pan|primary\s+account\s+number)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val EXPIRY_LABEL = Regex(
  """\b(?:exp(?:iry)?(?:\s+date)?|expiration(?:\s+date)?|valid\s+(?:thru|through)|good\s+thru)\b\s*(?:[:=])?\s*(\d{1,2}\s*[/-]\s*\d{2,4})""",
  RegexOption.IGNORE_CASE
)
private val IBAN_UNLABELED = Regex(
  """\b[A-Z]{2}\d{2}(?:[ ]?[A-Z0-9]{4}){2,8}(?:[ ]?[A-Z0-9]{1,4})?\b""",
  RegexOption.IGNORE_CASE
)
private val BANK_LABEL = Regex(
  """\b(?:iban|bank\s+account(?:\s+number)?|account\s+number|acct\s+number|account\s+no\.?|routing\s+(?:transit\s+)?number|sort\s+code|swift\s+code|swift|bic)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val ID_LABEL = Regex(
  """\b(?:passport(?:\s+(?:number|no\.?))?|driver'?s?\s+license(?:\s+(?:number|no\.?))?|driver\s+license|license\s+number|national\s+id(?:\s+number)?|id\s+number|identification\s+number|personal\s+id|tax\s+id|tin|aadhaar(?:\s+number)?|aadhar(?:\s+number)?|social\s+security(?:\s+number)?|ssn|national\s+insurance(?:\s+number)?|nino)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val DEVICE_LABEL = Regex(
  """\b(?:imei|meid|device\s*(?:id|identifier)|serial\s*(?:number|no\.?)?|android\s+id|advertising\s+id|ad\s+id|udid|mac\s+address)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val ORDER_LABEL = Regex(
  """\b(?:(?:order|tracking|shipment|booking|reservation|confirmation|reference|ref|ticket|itinerary)\s*(?:number|no\.?|id|code|ref(?:erence)?)?|pnr)\b\s*(?:#|[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val UPS_TRACKING = Regex("""\b1Z[0-9A-Z]{16}\b""")
private val INTL_TRACKING = Regex("""\b[A-Z]{2}\d{9}[A-Z]{2}\b""")
private val ADDRESS_LABEL = Regex(
  """\b(?:street\s+address|shipping\s+address|billing\s+address|mailing\s+address|home\s+address|work\s+address|delivery\s+address|address)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val STREET_SUFFIX = "street|st\\.?|avenue|ave\\.?|road|rd\\.?|boulevard|blvd\\.?|drive|dr\\.?|lane|ln\\.?|court|ct\\.?|way|place|pl\\.?|terrace|ter\\.?|circle|cir\\.?|highway|hwy\\.?|parkway|pkwy\\.?|square|sq\\.?"
private val STREET = Regex(
  """\b\d{1,6}\s+(?:[A-Za-z0-9.'-]+\s+){1,6}(?:$STREET_SUFFIX)\b""",
  RegexOption.IGNORE_CASE
)
private val STREET_EXTENSION = Regex(
  """^\s*(?:,?\s*(?:apt|apartment|suite|ste|unit|#)\s*[A-Za-z0-9-]{1,8})?(?:\s*,\s*[A-Za-z][A-Za-z .'-]{0,32}(?:\s*,\s*[A-Za-z]{2}\s+\d{5}(?:-\d{4})?)?)?""",
  RegexOption.IGNORE_CASE
)
private val STREET_SUFFIX_PATTERN = Regex("(?i)\\b(?:$STREET_SUFFIX)\\b")
private val NAME_LABEL = Regex(
  """\b(?:full\s+name|first\s+name|last\s+name|middle\s+name|given\s+name|family\s+name|surname|your\s+name|cardholder(?:\s+name)?|account\s+holder|beneficiary(?:\s+name)?|recipient(?:\s+name)?|contact\s+name|name)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val GREETING_NAME = Regex(
  """(?:^|[.!?]\s+)(?:Dear|Hi|Hello|Hey)\s+([A-Z][A-Za-z'’-]+(?:\s+[A-Z][A-Za-z'’-]+){0,2})(?=[\s,!;:]|$)"""
)
private val HEADER_NAME = Regex(
  """^\s*(?:From|To|Cc|Bcc)\s*:\s*([A-Z][A-Za-z.'’-]+(?:\s+[A-Z][A-Za-z.'’-]+){0,3})\s*<"""
)
private val LOGIN_LABEL = Regex(
  """\b(?:username|user\s+name|login|handle|screen\s*name|account\s+name|user\s+id|login\s+id)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val PHONE_LABEL = Regex(
  """\b(?:phone|mobile(?:\s+phone)?|tel|telephone|cell(?:\s+phone)?|whatsapp)\b(?:\s+(?:number|no\.?))?\s*(?:[:=#]+|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val HANDLE = Regex("""@[A-Za-z0-9_]{2,32}""")
private val AMOUNT_LABEL = Regex(
  """\b(?:balance|amount|total|subtotal|price|cost|paid|payment|due|fee|fees|salary|income|available|deposit|withdrawal|credit|debit|charges?|refund|savings|checking|money)\b\s*(?:[:=]|\bis\b)\s*""",
  RegexOption.IGNORE_CASE
)
private val NUMBER_VALUE = Regex("""(?:[-+(]\s*)?(?:[$€£¥₹₽₿]\s?)?\d[\d,]*(?:\.\d{1,2})?""")
private val SYMBOL_AMOUNT = Regex("""(?:[-+]\s*)?[$€£¥₹₽₿]\s?-?\d[\d,]*(?:\.\d{1,2})?""")
private val CURRENCY_CODES = "USD|EUR|GBP|JPY|CAD|AUD|CHF|CNY|INR|RUB|BRL|MXN|SGD|HKD|NZD|SEK|NOK|DKK|PLN|TRY|ZAR|AED|SAR"
private val CODE_AMOUNT = Regex(
  """\b(?:$CURRENCY_CODES)\s?[-+]?\d[\d,]*(?:\.\d{1,2})?\b|\b[-+]?\d[\d,]*(?:\.\d{1,2})?\s?(?:$CURRENCY_CODES)\b""",
  RegexOption.IGNORE_CASE
)
private const val FIELD_LABELS =
  "full\\s+name|first\\s+name|last\\s+name|middle\\s+name|given\\s+name|family\\s+name|surname|" +
    "contact\\s+name|recipient(?:\\s+name)?|cardholder(?:\\s+name)?|account\\s+holder|beneficiary(?:\\s+name)?|" +
    "phone(?:\\s+(?:number|no\\.?))?|mobile(?:\\s+phone)?(?:\\s+(?:number|no\\.?))?|" +
    "telephone(?:\\s+(?:number|no\\.?))?|tel(?:\\s+(?:number|no\\.?))?|cell(?:\\s+phone)?(?:\\s+(?:number|no\\.?))?|" +
    "whatsapp(?:\\s+(?:number|no\\.?))?|fax(?:\\s+(?:number|no\\.?))?|e-?mail(?:\\s+address)?|" +
    "(?:street|shipping|billing|mailing|home|work|delivery)?\\s*address|" +
    "user\\s*name|login\\s*id|user\\s*id|screen\\s*name|account\\s*name|login|handle|password|passcode|pwd|" +
    "pin(?:\\s*code)?|otp|one[- ]time\\s+(?:code|password)|verification\\s+code|authentication\\s+code|auth\\s+code|" +
    "api[\\s_-]*key|access\\s+token|auth\\s+token|refresh\\s+token|bearer\\s+token|secret\\s+key|client\\s+secret|token|" +
    "credit\\s+card(?:\\s+number)?|debit\\s+card(?:\\s+number)?|card\\s*(?:number|no\\.?)?|pan|" +
    "exp(?:iry)?(?:\\s+date)?|expiration(?:\\s+date)?|valid\\s+(?:thru|through)|cvv\\d?|cvc\\d?|" +
    "iban|swift(?:\\s+code)?|bic|bank\\s+account(?:\\s+number)?|account\\s+number|acct\\s+number|" +
    "routing\\s+(?:transit\\s+)?number|sort\\s+code|passport(?:\\s+(?:number|no\\.?))?|" +
    "driver'?s?\\s+license(?:\\s+(?:number|no\\.?))?|license\\s+number|social\\s+security(?:\\s+number)?|" +
    "national\\s+id(?:\\s+number)?|id\\s+number|tax\\s+id|tin|aadhaar(?:\\s+number)?|aadhar(?:\\s+number)?|nino|" +
    "device\\s*(?:id|identifier)|imei|meid|serial\\s*(?:number|no\\.?)?|android\\s+id|advertising\\s+id|mac\\s+address|" +
    "(?:order|tracking|shipment|booking|reservation|confirmation|reference|ref|ticket|itinerary)\\s*" +
    "(?:number|no\\.?|id|code|reference|ref)?|pnr|company|organization|organisation|job\\s+title|" +
    "date\\s+of\\s+birth|dob|age|gender|city|state|zip(?:\\s+code)?|postal\\s+code|country|name|email"

private val NEXT_LABEL = Regex(
  """\s{2,}|[,;/]\s*(?:$FIELD_LABELS)\s*(?:[:=#]|[-–—])|""" +
    """\s+[-–—]\s+(?:$FIELD_LABELS)\s*(?:[:=#]|[-–—])|""" +
    """\s+(?:$FIELD_LABELS)\s*(?:[:=#]|[-–—])|""" +
    """\s+(?:phone|mobile(?:\s+phone)?|telephone|cell(?:\s+phone)?|whatsapp|tel)(?:\s+(?:number|no\.?))?\s+(?=[+(]?\d)|""" +
    """\s+(?:e-?mail)(?:\s+address)?\s+(?=[A-Za-z0-9._%+-]+@)""",
  RegexOption.IGNORE_CASE
)
private val LAT_LABEL = Regex(
  """\b(?:latitude|lat)\b\s*(?:[:=]|\bis\b)?\s*([+-]?\d{1,3}(?:\.\d{1,8})?)""",
  RegexOption.IGNORE_CASE
)
private val LON_LABEL = Regex(
  """\b(?:longitude|lng|lon)\b\s*(?:[:=]|\bis\b)?\s*([+-]?\d{1,3}(?:\.\d{1,8})?)""",
  RegexOption.IGNORE_CASE
)
private val COORD_PREFIX = Regex(
  """\b(?:coordinates?|coords?|geo|location)\b\s*(?:[:=]|\bis\b)?\s*""",
  RegexOption.IGNORE_CASE
)
private val COORD_PAIR = Regex(
  """([+-]?\d{1,3}\.\d{4,8})\s*[,;]\s*([+-]?\d{1,3}\.\d{4,8})"""
)
private val COORD_PAIR_LOOSE = Regex(
  """([+-]?\d{1,3}\.\d{1,8})\s*[,;]\s*([+-]?\d{1,3}\.\d{1,8})"""
)
private val COORD_HEMISPHERE = Regex(
  """(\d{1,3}\.\d{1,8})\s*°?\s*([NS])[,\s]+(\d{1,3}\.\d{1,8})\s*°?\s*([EW])""",
  RegexOption.IGNORE_CASE
)
private val TOKEN_VALUE = Regex("""[A-Za-z0-9][A-Za-z0-9._~+/@:-]{0,63}""")
private val VALUE_TOKEN = Regex("""[A-Za-z0-9][A-Za-z0-9._:@-]{2,47}""")
private val REFERENCE_TOKEN = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{2,32}""")
private val HEX_GROUPS = Regex("""[0-9A-Fa-f:]+""")
private val DIGIT_RUN = Regex("""\d+""")
private val ID_TOKEN = Regex("""[A-Za-z0-9-]{4,32}""")
private val DEVICE_TOKEN = Regex("""[A-Za-z0-9:._-]{4,48}""")

private val NAME_PREFIX_EXCLUSIONS = setOf(
  "file", "device", "network", "wifi", "app", "application", "company", "business", "product",
  "folder", "host", "profile", "display", "user", "account", "location", "place", "project",
  "page", "item", "collection", "category", "store", "brand", "service", "group", "channel"
)
private val NON_NAMES = setOf(
  "settings", "profile", "home", "account", "none", "unknown", "name", "email", "phone",
  "address", "password", "username", "login", "search", "camera", "photos", "files", "general",
  "privacy", "about", "help", "support", "details", "information", "info", "required", "optional"
)
private val NAME_STOP_WORDS = setOf(
  "there", "team", "all", "everyone", "everybody", "friend", "friends", "support", "customer",
  "customers", "user", "admin", "sir", "madam", "folks", "guys", "again", "and", "welcome"
)
private val PLACEHOLDER_VALUES = setOf(
  "required", "optional", "hidden", "show", "hide", "none", "null", "true", "false", "expired",
  "invalid", "settings", "details", "example", "value", "field", "button", "placeholder"
)
private val COUNT_SUFFIXES = setOf(
  "items", "item", "results", "result", "messages", "message", "files", "file", "steps", "step",
  "pages", "page", "left", "remaining", "unread", "new", "of", "more"
)

internal fun detectPersonal(line: String, candidates: MutableList<PrivacyCandidate>) {
  detectEmails(line, candidates)
  detectPhones(line, candidates, allowLoose = false)
  detectCards(line, candidates, allowWithoutLuhn = false)
  detectSsn(line, candidates)
  detectUnlabeledIban(line, candidates)
  detectBankLabels(line, candidates)
  detectIdLabels(line, candidates)
  detectDeviceIds(line, candidates)
  detectOrderReferences(line, candidates)
  detectAddresses(line, candidates)
  detectNames(line, candidates)
  detectLogins(line, candidates)
  detectAmounts(line, candidates)
  detectIps(line, candidates)
  detectCoordinates(line, candidates, allowLoose = false)
}

internal fun detectPersonalContextValue(
  line: String, context: PrivacyContext, candidates: MutableList<PrivacyCandidate>
): Boolean {
  val trimmed = trimmedRange(line) ?: return false
  val value = line.substring(trimmed.first, trimmed.last + 1)
  when (context) {
    PrivacyContext.EMAIL -> return detectEmails(line, candidates) > 0
    PrivacyContext.IP -> return detectIps(line, candidates) > 0
    PrivacyContext.PHONE -> return detectPhones(line, candidates, allowLoose = true) > 0
    PrivacyContext.NAME -> {
      if (!isPlausibleName(value)) return false
      addCandidate(candidates, trimmed.first, trimmed.last + 1,
        PrivacyCategory.PERSONAL, 2, "NAME", 86)
      return true
    }
    PrivacyContext.ADDRESS -> {
      if (!looksLikeAddressValue(line)) return false
      addCandidate(candidates, trimmed.first, trimmed.last + 1,
        PrivacyCategory.PERSONAL, 2, "ADDRESS", 86)
      return true
    }
    PrivacyContext.LOGIN -> {
      val token = TOKEN_VALUE.find(line, trimmed.first) ?: return false
      if (!isPlausibleLogin(token.value)) return false
      addCandidate(candidates, token.range.first, token.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "LOGIN", 86)
      return true
    }
    PrivacyContext.CARD -> {
      if (detectCards(line, candidates, allowWithoutLuhn = true) > 0) return true
      return addValueToken(candidates, line, trimmed, "CARD", 96)
    }
    PrivacyContext.BANK -> {
      if (detectUnlabeledIban(line, candidates) > 0) return true
      return addValueToken(candidates, line, trimmed, "BANK_ACCOUNT", 92)
    }
    PrivacyContext.ID -> return addValueToken(candidates, line, trimmed, "GOVERNMENT_ID", 92)
    PrivacyContext.DEVICE -> {
      if (detectDeviceIds(line, candidates) > 0) return true
      val token = TOKEN_VALUE.find(line, trimmed.first) ?: return false
      if (token.value.count { it.isDigit() } < 3) return false
      addCandidate(candidates, token.range.first, token.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "DEVICE_ID", 90)
      return true
    }
    PrivacyContext.ORDER -> {
      val range = findReferenceValue(line, trimmed.first) ?: return false
      addCandidate(candidates, range.first, range.last + 1,
        PrivacyCategory.PERSONAL, 2, "ORDER_REFERENCE", 94)
      return true
    }
    PrivacyContext.COORDINATES -> return detectCoordinates(line, candidates, allowLoose = true) > 0
    else -> return detectSecretContextValue(line, context, candidates)
  }
}

private fun addValueToken(
  candidates: MutableList<PrivacyCandidate>, line: String, trimmed: IntRange, kind: String, priority: Int
): Boolean {
  val raw = line.substring(trimmed.first, trimmed.last + 1)
  if (raw.length !in 4..80 || raw.lowercase() in PLACEHOLDER_VALUES) return false
  if (raw.count { it.isLetterOrDigit() } < 4) return false
  if (raw.any { !(it.isLetterOrDigit() || it == ' ' || it == '-' || it == ':' || it == '.' || it == '/' || it == '+') }) {
    return false
  }
  if (!raw.any { it.isDigit() }) return false
  val token = trimmed
  addCandidate(candidates, token.first, token.last + 1, PrivacyCategory.PERSONAL, 2, kind, priority)
  return true
}

private fun detectEmails(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in EMAIL.findAll(line)) {
    val start = match.range.first
    val end = match.range.last + 1
    if (start > 0 && line[start - 1].let { it.isLetterOrDigit() || it in "._%+-" }) continue
    if (end < line.length) {
      val next = line[end]
      if (next.isLetterOrDigit() || next == '-' || next == '_' || (next == '.' && end + 1 < line.length && line[end + 1].isLetterOrDigit())) {
        continue
      }
    }
    val value = match.value
    val dot = value.lastIndexOf('.')
    if (dot <= 0 || value.length - dot - 1 < 2) continue
    addCandidate(candidates, start, end, PrivacyCategory.PERSONAL, 2, "EMAIL", 90)
    count++
  }
  return count
}

private fun detectPhones(
  line: String, candidates: MutableList<PrivacyCandidate>, allowLoose: Boolean
): Int {
  var count = 0
  var index = 0
  while (index < line.length) {
    if (!isPhoneStart(line, index)) {
      index++
      continue
    }
    var end = index
    while (end < line.length && isPhoneChar(line[end])) end++
    var start = index
    var trimmedEnd = end
    while (start < trimmedEnd && !(line[start].isDigit() || line[start] == '+' || line[start] == '(')) start++
    while (trimmedEnd > start && !(line[trimmedEnd - 1].isDigit() || line[trimmedEnd - 1] == ')')) trimmedEnd--
    val candidate = line.substring(start, trimmedEnd)
    if (isValidPhone(candidate, allowLoose)) {
      addCandidate(candidates, start, trimmedEnd, PrivacyCategory.PERSONAL, 2, "PHONE", 74)
      count++
    }
    index = maxOf(end, index + 1)
  }
  for (match in PHONE_LABEL.findAll(line)) {
    val start = match.range.last + 1
    if (start >= line.length) continue
    var end = start
    while (end < line.length && isPhoneChar(line[end])) end++
    var trimmedEnd = end
    while (trimmedEnd > start && line[trimmedEnd - 1].isWhitespace()) trimmedEnd--
    val candidate = line.substring(start, trimmedEnd)
    if (isValidPhone(candidate, allowLoose = true)) {
      addCandidate(candidates, start, trimmedEnd, PrivacyCategory.PERSONAL, 2, "PHONE", 88)
      count++
    }
  }
  return count
}

private fun isPhoneStart(line: String, index: Int): Boolean {
  val char = line[index]
  if (!(char.isDigit() || char == '+' || char == '(')) return false
  if (index > 0) {
    val previous = line[index - 1]
    if (previous.isLetter()) return false
    if (char == '+' && previous.isDigit()) return false
  }
  return true
}

private fun isPhoneChar(char: Char): Boolean =
  char.isDigit() || char == '+' || char == '(' || char == ')' || char == '.' || char == '-' || char == ' '

private fun isValidPhone(candidate: String, allowLoose: Boolean): Boolean {
  val text = candidate.trim()
  if (text.length !in 7..28) return false
  val digits = text.count { it.isDigit() }
  if (digits !in 7..15) return false
  if (text.count { it == '+' } > 1 || (text.contains('+') && !text.startsWith('+'))) return false
  val groups = DIGIT_RUN.findAll(text).map { it.value }.toList()
  if (groups.isEmpty()) return false
  if (text.startsWith('+')) return digits in 8..15
  if (allowLoose) return true
  if (groups.size == 3 && groups[0].length == 4) {
    val year = groups[0].toIntOrNull()
    val month = groups[1].toIntOrNull()
    val day = groups[2].toIntOrNull()
    if (year != null && month != null && day != null && year in 1900..2100 && month in 1..12 && day in 1..31) {
      return false
    }
  }
  val separators = text.count { it == '-' || it == '.' || it == ' ' || it == '(' || it == ')' }
  if (digits == 10 && separators >= 2 && groups.size >= 3) return true
  if (digits == 11 && text.startsWith('1') && separators >= 2 && groups.size >= 3) return true
  if (digits == 7 && separators >= 1 && groups.firstOrNull()?.length == 3) return true
  return digits in 8..15 && separators >= 2 && groups.count { it.length >= 3 } >= 2
}

private fun detectCards(
  line: String, candidates: MutableList<PrivacyCandidate>, allowWithoutLuhn: Boolean
): Int {
  var count = 0
  var index = 0
  while (index < line.length) {
    if (!line[index].isDigit() || (index > 0 && (line[index - 1].isLetter() || line[index - 1].isDigit()))) {
      index++
      continue
    }
    var end = index
    while (end < line.length && (line[end].isDigit() || line[end] == ' ' || line[end] == '-')) end++
    while (end > index && !line[end - 1].isDigit()) end--
    val candidate = line.substring(index, end)
    val digits = candidate.filter(Char::isDigit)
    val nextAtEnd = if (end < line.length) line[end] else ' '
    val wordAfter = nextAtEnd.isLetter() || nextAtEnd.isDigit()
    val wordBefore = index > 0 && (line[index - 1].isLetter() || line[index - 1].isDigit())
    if (!wordBefore && !wordAfter && digits.length in 13..19 && CARD_STRUCTURE.matches(candidate)) {
      val prefixStart = maxOf(0, index - 48)
      val prefix = line.substring(prefixStart, index).trimEnd()
      val labelled = CARD_LABEL_PREFIX.containsMatchIn(prefix) ||
        (allowWithoutLuhn && index < 8)
      if (labelled || luhnValid(digits)) {
        addCandidate(candidates, index, end, PrivacyCategory.PERSONAL, 2, "CARD_NUMBER",
          if (labelled) 100 else 90)
        count++
      }
    }
    index = maxOf(end, index + 1)
  }
  return count
}

private fun luhnValid(digits: String): Boolean {
  var sum = 0
  var double = false
  for (index in digits.lastIndex downTo 0) {
    var value = digits[index] - '0'
    if (double) {
      value *= 2
      if (value > 9) value -= 9
    }
    sum += value
    double = !double
  }
  return sum % 10 == 0
}

private fun detectSsn(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in SSN.findAll(line)) {
    addCandidate(candidates, match.range.first, match.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "SSN", 100)
    count++
  }
  return count
}

private fun detectUnlabeledIban(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in IBAN_UNLABELED.findAll(line)) {
    val compact = match.value.replace(" ", "").uppercase()
    if (compact.length !in 15..34 || !compact.first().isLetter()) continue
    if (ibanValid(compact)) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "IBAN", 96)
      count++
    }
  }
  return count
}

private fun ibanValid(value: String): Boolean {
  if (value.length !in 15..34) return false
  val rearranged = value.substring(4) + value.substring(0, 4)
  var remainder = 0
  for (char in rearranged) {
    if (char.isDigit()) {
      remainder = (remainder * 10 + (char - '0')) % 97
    } else {
      val code = char.uppercaseChar() - 'A' + 10
      if (code !in 10..35) return false
      remainder = (remainder * 100 + code) % 97
    }
  }
  return remainder == 1
}

private fun detectBankLabels(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in EXPIRY_LABEL.findAll(line)) {
    val value = match.groups[1] ?: continue
    addCandidate(candidates, value.range.first, value.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "CARD_EXPIRY", 88)
    count++
  }
  for (match in BANK_LABEL.findAll(line)) {
    val range = tailRange(line, match.range.last + 1) ?: continue
    val value = line.substring(range.first, range.last + 1)
    val swift = match.value.lowercase().contains("swift") || match.value.lowercase().contains("bic")
    val swiftCode = swift && value.length in 8..11 && value.all { it.isUpperCase() }
    if (value.length !in 5..64 || value.lowercase() in PLACEHOLDER_VALUES ||
      (value.none { it.isDigit() } && !swiftCode)) continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "BANK_ACCOUNT", 94)
    count++
  }
  return count
}

private fun detectIdLabels(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in ID_LABEL.findAll(line)) {
    val range = tailRange(line, match.range.last + 1) ?: continue
    val value = line.substring(range.first, range.last + 1)
    if (value.length !in 4..36 || value.lowercase() in PLACEHOLDER_VALUES) continue
    val compact = value.replace(" ", "")
    if (!ID_TOKEN.matches(compact)) continue
    if (compact.count { it.isDigit() } < 3 && compact.none { it.isUpperCase() }) continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "GOVERNMENT_ID", 94)
    count++
  }
  return count
}

private fun detectDeviceIds(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in MAC.findAll(line)) {
    addCandidate(candidates, match.range.first, match.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "MAC_ADDRESS", 96)
    count++
  }
  for (match in UUID.findAll(line)) {
    addCandidate(candidates, match.range.first, match.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "DEVICE_ID", 88)
    count++
  }
  for (match in DEVICE_LABEL.findAll(line)) {
    val range = tailRange(line, match.range.last + 1) ?: continue
    val value = line.substring(range.first, range.last + 1)
    if (value.length !in 4..48 || value.lowercase() in PLACEHOLDER_VALUES) continue
    val compact = value.replace(" ", "").replace("-", "")
    if (!DEVICE_TOKEN.matches(compact) || compact.count { it.isDigit() } < 2) continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "DEVICE_ID", 96)
    count++
  }
  for (match in DIGIT_RUN.findAll(line)) {
    if (match.value.length == 15 && luhnValid(match.value) && hasWordBoundaries(line, match.range.first, match.range.last + 1)) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "DEVICE_ID", 88)
      count++
    }
  }
  return count
}

private fun detectOrderReferences(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in ORDER_LABEL.findAll(line)) {
    val range = findReferenceValue(line, match.range.last + 1) ?: continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "ORDER_REFERENCE", 96)
    count++
  }
  for (pattern in listOf(UPS_TRACKING, INTL_TRACKING)) {
    for (match in pattern.findAll(line)) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "TRACKING_NUMBER", 92)
      count++
    }
  }
  return count
}

private fun findReferenceValue(line: String, from: Int): IntRange? {
  var start = from.coerceIn(0, line.length)
  while (start < line.length && (line[start].isWhitespace() || line[start] == ':' || line[start] == '#')) start++
  if (start >= line.length || isLetterOnlyStop(line, start)) return null
  val match = REFERENCE_TOKEN.find(line, start) ?: return null
  if (match.range.first != start) return null
  val value = match.value
  if (value.lowercase() in PLACEHOLDER_VALUES) return null
  val hasDigit = value.any { it.isDigit() }
  val allUpper = value.any { it.isLetter() } && value.filter { it.isLetter() }.all { it.isUpperCase() } && value.length >= 5
  return if (hasDigit || allUpper) match.range else null
}

private fun isLetterOnlyStop(line: String, start: Int): Boolean {
  val token = REFERENCE_TOKEN.find(line, start)?.takeIf { it.range.first == start }?.value ?: return false
  return token.lowercase() in setOf("of", "the", "details", "status", "history", "summary", "information")
}

private fun detectAddresses(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in ADDRESS_LABEL.findAll(line)) {
    val range = tailRange(line, match.range.last + 1) ?: continue
    if (!looksLikeAddressValue(line.substring(range.first, range.last + 1))) continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "ADDRESS", 88)
    count++
  }
  for (match in STREET.findAll(line)) {
    val rest = line.substring(match.range.last + 1)
    val extension = STREET_EXTENSION.find(rest)
    val extensionLength = if (extension != null && extension.range.last >= extension.range.first) {
      extension.range.last - extension.range.first + 1
    } else 0
    val end = (match.range.last + 1 + extensionLength).coerceAtMost(line.length)
    addCandidate(candidates, match.range.first, end,
      PrivacyCategory.PERSONAL, 2, "ADDRESS", 86)
    count++
  }
  return count
}

internal fun looksLikeAddressValue(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.length !in 4..160 || trimmed.lowercase() in PLACEHOLDER_VALUES) return false
  if (trimmed.any { it.isDigit() }) return true
  if (STREET_SUFFIX_PATTERN.containsMatchIn(trimmed)) return true
  return trimmed.contains(',') && trimmed.split(Regex("\\s+")).size >= 2
}

internal fun looksLikeAddressContinuation(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.length !in 3..96) return false
  val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
  if (words.size !in 1..8) return false
  if (trimmed.any { it.isDigit() }) return true
  if (trimmed.contains(',') && words.size >= 2) return true
  if (words.size >= 2 && words.all { it.all { char -> char.isLetter() || char == '.' || char == '\'' || char == '-' } }) return true
  return STREET_SUFFIX_PATTERN.containsMatchIn(trimmed)
}

private fun detectNames(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in NAME_LABEL.findAll(line)) {
    val label = match.value.lowercase().trim().substringBefore(' ').trim(':', '=', ' ')
    if (label == "name" && isExcludedNameLabel(line, match.range.first)) continue
    var endLimit = line.length
    val next = NEXT_LABEL.find(line, match.range.last + 1)
    if (next != null) endLimit = next.range.first
    val range = tailRange(line, match.range.last + 1, endLimit) ?: continue
    val value = line.substring(range.first, range.last + 1)
    if (!isPlausibleName(value)) continue
    addCandidate(candidates, range.first, range.last + 1,
      PrivacyCategory.PERSONAL, 2, "NAME", 88)
    count++
  }
  for (match in GREETING_NAME.findAll(line)) {
    val name = match.groups[1] ?: continue
    val value = name.value
    if (value.lowercase().substringBefore(' ') in NAME_STOP_WORDS) continue
    if (!isPlausibleName(value)) continue
    addCandidate(candidates, name.range.first, name.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "NAME", 84)
    count++
  }
  for (match in HEADER_NAME.findAll(line)) {
    val name = match.groups[1] ?: continue
    if (!isPlausibleName(name.value)) continue
    addCandidate(candidates, name.range.first, name.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "NAME", 90)
    count++
  }
  return count
}

private fun isExcludedNameLabel(line: String, labelStart: Int): Boolean {
  val prefix = line.substring(maxOf(0, labelStart - 24), labelStart).trimEnd().lowercase()
  val previous = prefix.substringAfterLast(' ', "").trim(':', '=', '-', '>', '•').trim()
  return previous in NAME_PREFIX_EXCLUSIONS
}

private fun isPlausibleName(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.length !in 2..80 || trimmed.lowercase() in NON_NAMES) return false
  if (trimmed.any { it.isDigit() || it == '@' || it == '/' || it == '\\' || it == ':' }) return false
  val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
  if (words.size !in 1..6) return false
  val lowerWords = words.map { it.lowercase().trim('.', ',') }
  if (lowerWords.any { it in NON_NAMES } || lowerWords.first() in NAME_STOP_WORDS) return false
  if (lowerWords.any { it in setOf("inc", "llc", "ltd", "corp", "corporation", "company", "bank", "store", "app") }) return false
  if (words.any { word -> word.none { it.isLetter() } || word.any { !(it.isLetter() || it == '\'' || it == '’' || it == '-' || it == '.') } }) return false
  return trimmed.count { it.isLetter() } >= 2
}

private fun detectLogins(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in LOGIN_LABEL.findAll(line)) {
    val range = tailRange(line, match.range.last + 1) ?: continue
    val token = VALUE_TOKEN.find(line, range.first) ?: continue
    if (token.range.first != range.first || !isPlausibleLogin(token.value)) continue
    addCandidate(candidates, token.range.first, token.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "LOGIN", 88)
    count++
  }
  for (match in HANDLE.findAll(line)) {
    val start = match.range.first
    val end = match.range.last + 1
    if (start > 0 && line[start - 1].let { it.isLetterOrDigit() || it in "._%+-" }) continue
    if (end < line.length) {
      val next = line[end]
      if (next.isLetterOrDigit() || next == '_') continue
      if (next == '.' && end + 1 < line.length && line[end + 1].isLetterOrDigit()) continue
    }
    addCandidate(candidates, start, end, PrivacyCategory.PERSONAL, 2, "LOGIN", 84)
    count++
  }
  return count
}

private fun isPlausibleLogin(value: String): Boolean {
  val token = value.trim().trimEnd('.', ',', ';', ')')
  if (token.length !in 2..64 || token.lowercase() in PLACEHOLDER_VALUES) return false
  return token.any { it.isLetterOrDigit() }
}

private fun detectAmounts(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  for (match in SYMBOL_AMOUNT.findAll(line)) {
    if (hasAmountBoundaries(line, match.range.first, match.range.last + 1)) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "AMOUNT", 88)
      count++
    }
  }
  for (match in CODE_AMOUNT.findAll(line)) {
    addCandidate(candidates, match.range.first, match.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "AMOUNT", 86)
    count++
  }
  for (match in AMOUNT_LABEL.findAll(line)) {
    val found = NUMBER_VALUE.find(line, match.range.last + 1) ?: continue
    if (found.range.first > match.range.last + 3) continue
    val raw = found.value
    val formatted = raw.contains('.') || raw.contains(',') || raw.any { it in "$€£¥₹₽₿" }
    if (!formatted) {
      val after = line.substring(found.range.last + 1).trimStart()
      val word = after.takeWhile { it.isLetter() }.lowercase()
      if (word in COUNT_SUFFIXES) continue
    }
    addCandidate(candidates, found.range.first, found.range.last + 1,
      PrivacyCategory.PERSONAL, 2, "AMOUNT", 84)
    count++
  }
  return count
}

private fun hasAmountBoundaries(line: String, start: Int, end: Int): Boolean {
  if (start > 0 && line[start - 1].isLetterOrDigit()) return false
  if (end < line.length && (line[end].isLetterOrDigit() || line[end] == '.')) return false
  return true
}

private fun detectIps(line: String, candidates: MutableList<PrivacyCandidate>): Int {
  var count = 0
  var index = 0
  while (index < line.length) {
    if (!line[index].isDigit()) {
      index++
      continue
    }
    var end = index
    while (end < line.length && (line[end].isDigit() || line[end] == '.')) end++
    val candidate = line.substring(index, end)
    val before = if (index > 0) line[index - 1] else ' '
    val after = if (end < line.length) line[end] else ' '
    if (!before.isLetterOrDigit() && before != '.' && !after.isLetterOrDigit() && after != '.') {
      val parts = candidate.split('.')
      if (parts.size == 4 && parts.all { part ->
          part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && part.toInt() <= 255
        }) {
        addCandidate(candidates, index, end, PrivacyCategory.PERSONAL, 2, "IP_ADDRESS", 80)
        count++
      }
    }
    index = maxOf(end, index + 1)
  }
  for (match in HEX_GROUPS.findAll(line)) {
    val raw = match.value
    if (raw.count { it == ':' } < 2) continue
    if (!hasIpv6Boundaries(line, match.range.first, match.range.last + 1)) continue
    var start = match.range.first
    var end = match.range.last + 1
    while (start < end && line[start] == ':' && !(start + 1 < end && line[start + 1] == ':')) start++
    while (end > start && line[end - 1] == ':' && !(end - 2 >= start && line[end - 2] == ':')) end--
    val value = line.substring(start, end)
    if (isValidIpv6(value)) {
      addCandidate(candidates, start, end, PrivacyCategory.PERSONAL, 2, "IP_ADDRESS", 82)
      count++
    }
  }
  return count
}

private fun hasIpv6Boundaries(line: String, start: Int, end: Int): Boolean {
  if (start > 0 && (line[start - 1].isLetterOrDigit() || line[start - 1] == ':')) return false
  if (end < line.length && (line[end].isLetterOrDigit() || line[end] == ':')) return false
  return true
}

private fun isValidIpv6(value: String): Boolean {
  if (value.length !in 2..39 || !value.contains(':')) return false
  fun validGroup(group: String): Boolean = group.length in 1..4 && group.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
  if (value.contains("::")) {
    if (value.split("::").size != 2) return false
    val halves = value.split("::")
    val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
    val right = if (halves[1].isEmpty()) emptyList() else halves[1].split(':')
    if (left.any { !validGroup(it) } || right.any { !validGroup(it) }) return false
    return left.size + right.size <= 7
  }
  val parts = value.split(':')
  return parts.size == 8 && parts.all(::validGroup)
}

private fun detectCoordinates(
  line: String, candidates: MutableList<PrivacyCandidate>, allowLoose: Boolean
): Int {
  var count = 0
  for (match in LAT_LABEL.findAll(line)) {
    val value = match.groups[1] ?: continue
    val number = value.value.toDoubleOrNull() ?: continue
    if (number in -90.0..90.0) {
      addCandidate(candidates, value.range.first, value.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "COORDINATE", 84)
      count++
    }
  }
  for (match in LON_LABEL.findAll(line)) {
    val value = match.groups[1] ?: continue
    val number = value.value.toDoubleOrNull() ?: continue
    if (number in -180.0..180.0) {
      addCandidate(candidates, value.range.first, value.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "COORDINATE", 84)
      count++
    }
  }
  for (match in COORD_HEMISPHERE.findAll(line)) {
    val lat = match.groups[1]?.value?.toDoubleOrNull()
    val lng = match.groups[3]?.value?.toDoubleOrNull()
    if (lat != null && lng != null && lat in 0.0..90.0 && lng in 0.0..180.0) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "COORDINATE", 86)
      count++
    }
  }
  val coordinateLine = allowLoose || COORD_PREFIX.containsMatchIn(line)
  val pairPattern = if (coordinateLine) COORD_PAIR_LOOSE else COORD_PAIR
  for (match in pairPattern.findAll(line)) {
    val first = match.groups[1]?.value?.toDoubleOrNull() ?: continue
    val second = match.groups[2]?.value?.toDoubleOrNull() ?: continue
    if (match.range.first > 0 && line[match.range.first - 1].let { it.isDigit() || it == '.' }) continue
    if (match.range.last + 1 < line.length && line[match.range.last + 1].let { it.isDigit() || it == '.' }) continue
    val plausible = (first in -90.0..90.0 && second in -180.0..180.0) ||
      (first in -180.0..180.0 && second in -90.0..90.0)
    if (plausible) {
      addCandidate(candidates, match.range.first, match.range.last + 1,
        PrivacyCategory.PERSONAL, 2, "COORDINATE", 82)
      count++
    }
  }
  return count
}

private fun tailRange(line: String, from: Int, limit: Int = line.length): IntRange? {
  var start = from.coerceIn(0, line.length)
  var end = limit.coerceIn(start, line.length)
  while (start < end && line[start].isWhitespace()) start++
  while (start < end && (line[start] == ':' || line[start] == '=' || line[start] == '#')) start++
  while (start < end && line[start].isWhitespace()) start++
  val boundary = NEXT_LABEL.find(line, start)?.range?.first
  if (boundary != null && boundary < end) end = boundary
  while (end > start && line[end - 1].isWhitespace()) end--
  for (index in start until end) {
    if (line[index] == '|' || line[index] == '•' || line[index] == '·') {
      end = index
      break
    }
    if (line[index] == ' ' && index + 1 < end && line[index + 1] == ' ') {
      end = index
      break
    }
  }
  while (end > start && (line[end - 1] == ',' || line[end - 1] == ';' || line[end - 1] == '.')) end--
  if (start < end && line[start] == '"' && line[end - 1] == '"') {
    start++
    end--
  }
  return if (start < end) start until end else null
}
