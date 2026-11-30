package com.android.zdtd.service.ui

internal data class MihomoYamlDraft(
  val text: String = "",
  val savedText: String = text,
  val revision: Long = 0L,
) {
  val hasChanges: Boolean get() = text != savedText

  fun edit(text: String): MihomoYamlDraft = copy(text = text, revision = revision + 1)

  fun afterSave(submittedRevision: Long, normalizedText: String, ok: Boolean): MihomoYamlDraft {
    if (!ok) return this
    // A raw edit can return to the submitted text while the write is in flight.
    return copy(
      text = if (revision == submittedRevision) normalizedText else text,
      savedText = normalizedText,
    )
  }
}
