package app.miraclescroll.editor.privacy

internal fun detectContextValue(
  line: String, context: PrivacyContext, candidates: MutableList<PrivacyCandidate>, level: Int
) {
  when (context) {
    PrivacyContext.PASSWORD, PrivacyContext.PIN, PrivacyContext.OTP,
    PrivacyContext.TOKEN, PrivacyContext.RECOVERY, PrivacyContext.CVV ->
      detectSecretContextValue(line, context, candidates)
    else -> if (level >= 2) detectPersonalContextValue(line, context, candidates)
  }
}
