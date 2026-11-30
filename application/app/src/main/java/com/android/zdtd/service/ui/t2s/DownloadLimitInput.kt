package com.android.zdtd.service.ui.t2s

internal fun parseDownloadLimit(raw: String): Double? {
  var hasSeparator = false
  var hasNonZeroDigit = false
  val normalized = buildString {
    for (ch in raw.trim()) {
      if (ch == '.' || ch == ',' || ch == '\u066B') {
        if (hasSeparator) return null
        hasSeparator = true
        append('.')
      } else {
        val digit = ch.digitToIntOrNull() ?: return null
        hasNonZeroDigit = hasNonZeroDigit || digit != 0
        append(digit)
      }
    }
  }
  // Underflow must not silently disable an existing limit, either.
  return normalized.toDoubleOrNull()?.takeIf { it.isFinite() && (it != 0.0 || !hasNonZeroDigit) }
}
