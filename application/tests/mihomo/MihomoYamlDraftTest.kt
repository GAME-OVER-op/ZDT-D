package com.android.zdtd.service.ui

private const val existingYaml = "mode: rule\n"
private const val typedYaml = "mode: direct  "
private const val normalizedYaml = "mode: direct\n"
private const val laterYaml = "mode: global\n"

private class DelayedSave {
  private var callback: ((Boolean) -> Unit)? = null
  var submittedText: String? = null
    private set

  fun saveText(text: String, onDone: (Boolean) -> Unit) {
    check(callback == null)
    submittedText = text
    callback = onDone
  }

  fun finish(ok: Boolean) {
    val onDone = checkNotNull(callback)
    callback = null
    onDone(ok)
  }
}

private data class SaveCase(
  val name: String,
  val edits: List<String>,
  val ok: Boolean,
  val expectedDraft: String,
)

private fun checkDelayedSave(case: SaveCase) {
  val save = DelayedSave()
  var draft = MihomoYamlDraft(text = existingYaml).edit(typedYaml)
  val revisionAtSubmit = draft.revision
  val normalized = draft.text.trimEnd() + "\n"
  save.saveText(normalized) { ok -> draft = draft.afterSave(revisionAtSubmit, normalized, ok) }
  check(save.submittedText == normalizedYaml && draft.savedText == existingYaml)

  case.edits.forEach { draft = draft.edit(it) }
  save.finish(case.ok)

  val expectedSaved = if (case.ok) normalizedYaml else existingYaml
  check(draft.savedText == expectedSaved) { "Saved baseline must track the successful normalized write only" }
  check(draft.text == case.expectedDraft) { "Unexpected draft after the save callback" }
  check(draft.hasChanges == (case.expectedDraft != expectedSaved))
}

fun main() {
  val cases = listOf(
    SaveCase("success with no intervening edit", emptyList(), true, normalizedYaml),
    SaveCase("failure with no intervening edit", emptyList(), false, typedYaml),
    SaveCase("failure after a newer edit", listOf(laterYaml), false, laterYaml),
    SaveCase("success after a newer edit", listOf(laterYaml), true, laterYaml),
    SaveCase("success after editing away and back", listOf(laterYaml, typedYaml), true, typedYaml),
  )
  val failures = cases.mapNotNull { case ->
    val failure = runCatching { checkDelayedSave(case) }.exceptionOrNull()
    if (failure == null) {
      println("PASS ${case.name}")
      null
    } else {
      "FAIL ${case.name}: ${failure.message}"
    }
  }
  check(failures.isEmpty()) { failures.joinToString("\n", prefix = "\n") }
}
