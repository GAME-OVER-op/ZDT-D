package com.android.zdtd.service.ui

import kotlinx.coroutines.CompletableDeferred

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

/** A profile's next editor may load only after the previous editor closes and drains. Main only. */
internal class MihomoYamlWriteSessions {
  private val owners = mutableMapOf<String, CompletableDeferred<Unit>>()

  suspend fun acquire(path: String): () -> Unit {
    while (true) {
      val previous = owners[path] ?: break
      previous.await()
    }
    val finished = CompletableDeferred<Unit>()
    owners[path] = finished
    return {
      if (owners[path] === finished) {
        owners.remove(path)
        finished.complete(Unit)
      }
    }
  }
}

/** Submissions, acknowledgements and closure all run on Main. */
internal class MihomoYamlWrites(
  initialText: String,
  private val normalize: (String) -> String,
  private val write: (String, (Boolean) -> Unit) -> Unit,
  onBusy: (Boolean) -> Unit,
  private val release: () -> Unit = {},
) {
  private data class Request(
    val edits: List<MihomoYamlEdit>,
    val afterSuccess: (() -> Unit)?,
    var complete: ((MihomoYamlWriteResult) -> Unit)?,
  )

  private val pending = ArrayDeque<Request>()
  private var savedText = initialText
  private var onBusy: ((Boolean) -> Unit)? = onBusy
  private var inFlight: Request? = null
  private var busy = false

  fun enqueue(
    edits: List<MihomoYamlEdit>,
    afterSuccess: (() -> Unit)? = null,
    complete: (MihomoYamlWriteResult) -> Unit,
  ) {
    val setBusy = onBusy ?: return
    pending.addLast(Request(edits, afterSuccess, complete))
    if (!busy) {
      busy = true
      setBusy(true)
      startNext()
    }
  }

  fun close() {
    if (onBusy == null) return
    onBusy = null
    inFlight?.complete = null
    pending.forEach { it.complete = null }
    if (!busy) release()
  }

  private fun startNext() {
    while (true) {
      val next = pending.removeFirstOrNull() ?: break
      val base = savedText
      val source = applyMihomoYamlEdits(base, next.edits)
      if (source == null) {
        next.complete?.invoke(MihomoYamlWriteResult.Conflict)
        continue
      }
      val yaml = normalize(source)
      inFlight = next
      write(yaml) { ok ->
        try {
          if (ok) {
            savedText = yaml
            next.afterSuccess?.invoke()
          }
          next.complete?.invoke(MihomoYamlWriteResult.Attempt(base, yaml, ok))
        } finally {
          inFlight = null
          startNext()
        }
      }
      return
    }
    busy = false
    onBusy?.invoke(false) ?: release()
  }
}
