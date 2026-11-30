package com.android.zdtd.service.ui

internal sealed interface MihomoYamlEdit {
  data class Sections(
    val keys: Set<String>,
    val expected: Map<String, String?> = emptyMap(),
    val apply: (String) -> String,
  ) : MihomoYamlEdit
  data class Document(val text: String, val basedOn: String) : MihomoYamlEdit
}

internal fun mihomoYamlSection(section: String, text: String): MihomoYamlEdit.Sections =
  MihomoYamlEdit.Sections(setOf(section)) { replaceTopLevelYamlSection(it, section, text) }

internal fun MihomoYamlEdit.retryAgainst(base: String): MihomoYamlEdit = when (this) {
  is MihomoYamlEdit.Document -> this
  is MihomoYamlEdit.Sections -> copy(expected = keys.associateWith { extractMihomoYamlSectionOrNull(base, it) })
}

private fun applyMihomoYamlEdits(base: String, edits: List<MihomoYamlEdit>): String? {
  val documents = edits.filterIsInstance<MihomoYamlEdit.Document>()
  if (documents.size > 1 || documents.any { it.basedOn != base }) return null
  val sections = edits.filterIsInstance<MihomoYamlEdit.Sections>()
  val startingText = documents.singleOrNull()?.text ?: base
  if (sections.any { edit -> edit.expected.any { (key, previous) -> extractMihomoYamlSectionOrNull(startingText, key) != previous } }) return null
  return sections.fold(startingText) { text, edit -> edit.apply(text) }
}

internal sealed interface MihomoYamlWriteResult {
  data class Attempt(val basedOn: String, val yaml: String, val ok: Boolean) : MihomoYamlWriteResult
  data object Conflict : MihomoYamlWriteResult
}

/** The screen submits on Main; its save callback also completes on Main. */
internal class MihomoYamlWrites(
  private val savedText: () -> String,
  private val normalize: (String) -> String,
  private val write: (String, (Boolean) -> Unit) -> Unit,
  private val onBusy: (Boolean) -> Unit,
) {
  private data class Request(val edits: List<MihomoYamlEdit>, val complete: (MihomoYamlWriteResult) -> Unit)

  private val pending = ArrayDeque<Request>()
  private var busy = false

  fun enqueue(edits: List<MihomoYamlEdit>, complete: (MihomoYamlWriteResult) -> Unit) {
    pending.addLast(Request(edits, complete))
    if (!busy) {
      busy = true
      onBusy(true)
      startNext()
    }
  }

  private fun startNext() {
    while (true) {
      val next = pending.removeFirstOrNull() ?: break
      val base = savedText()
      val source = applyMihomoYamlEdits(base, next.edits)
      if (source == null) {
        next.complete(MihomoYamlWriteResult.Conflict)
        continue
      }
      val yaml = normalize(source)
      write(yaml) { ok ->
        // Apply the acknowledgement before rendering the next write.
        next.complete(MihomoYamlWriteResult.Attempt(base, yaml, ok))
        startNext()
      }
      return
    }
    busy = false
    onBusy(false)
  }
}
