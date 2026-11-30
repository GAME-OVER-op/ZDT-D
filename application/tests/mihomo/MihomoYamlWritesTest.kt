package com.android.zdtd.service.ui

private val sample = """
mode: rule
ntp:
  enable: false
sniffer:
  enable: false
rules:
  - MATCH,DIRECT
""".trimIndent() + "\n"

private val enableNtp = mihomoYamlSection("ntp", "ntp:\n  enable: true")
private val enableSniffer = mihomoYamlSection("sniffer", "sniffer:\n  enable: true")

private class FakeYamlDaemon {
  private data class Put(val text: String, val done: (Boolean) -> Unit)

  private val waiting = ArrayDeque<Put>()
  var disk = sample
    private set
  val submitted = mutableListOf<String>()
  val busy = mutableListOf<Boolean>()
  var draft = MihomoYamlDraft(text = sample)
    private set

  private val writes = MihomoYamlWrites(
    savedText = { draft.savedText },
    normalize = { it.trimEnd() + "\n" },
    write = { text, done -> submitted += text; waiting.addLast(Put(text, done)) },
    onBusy = { busy += it },
  )

  fun editRaw(text: String) { draft = draft.edit(text) }

  fun enqueue(vararg edits: MihomoYamlEdit): MutableList<MihomoYamlWriteResult> {
    val results = mutableListOf<MihomoYamlWriteResult>()
    val revision = draft.revision
    writes.enqueue(edits.toList()) { result ->
      if (result is MihomoYamlWriteResult.Attempt && result.ok) {
        draft = if (edits.any { it is MihomoYamlEdit.Document }) draft.afterSave(revision, result.yaml, true)
        else draft.afterSectionSave(result.yaml, edits.filterIsInstance<MihomoYamlEdit.Sections>().flatMap { it.keys }.toSet())
      }
      results += result
    }
    return results
  }

  fun done(ok: Boolean = true) {
    val put = waiting.removeFirst()
    if (ok) disk = put.text
    put.done(ok)
  }
}

private fun isEnabled(yaml: String, section: String): Boolean =
  extractTopLevelYamlSection(yaml, section).contains("enable: true")

fun main() {
  val ordering = FakeYamlDaemon()
  ordering.enqueue(enableNtp)
  ordering.enqueue(enableSniffer)
  ordering.done()
  ordering.done()
  check(isEnabled(ordering.disk, "ntp") && isEnabled(ordering.disk, "sniffer")) {
    "The second section write overwrote the acknowledged first section"
  }
  check(ordering.busy == listOf(true, false)) { "The save indicator must stay active until both writes complete" }
  check(ordering.draft.savedText == ordering.disk && !ordering.draft.hasChanges)
  check("- MATCH,DIRECT" in ordering.disk)
  println("PASS independent sections")

  val failure = FakeYamlDaemon()
  val first = failure.enqueue(enableNtp)
  failure.enqueue(enableSniffer)
  check(failure.submitted.size == 1) { "Only one PUT may be in flight" }
  failure.done(ok = false)
  check((first.single() as MihomoYamlWriteResult.Attempt).ok.not())
  check(failure.draft.savedText == sample && failure.disk == sample)
  failure.done()
  check(!isEnabled(failure.disk, "ntp") && isEnabled(failure.disk, "sniffer"))
  val retryNtp = enableNtp.retryAgainst((first.single() as MihomoYamlWriteResult.Attempt).basedOn)
  failure.enqueue(retryNtp) // Retrying the operation, not the original full document.
  failure.done()
  check(isEnabled(failure.disk, "ntp") && isEnabled(failure.disk, "sniffer"))
  check(failure.enqueue(retryNtp).single() == MihomoYamlWriteResult.Conflict)
  check(failure.submitted.size == 3) { "Retry must not replace a newer value of the same section" }
  println("PASS failed write and retry")

  val byHand = FakeYamlDaemon()
  byHand.enqueue(enableNtp)
  byHand.editRaw(sample.replace("mode: rule", "mode: global"))
  byHand.done()
  check(byHand.draft.hasChanges && "mode: global" in byHand.draft.text && isEnabled(byHand.draft.text, "ntp"))
  byHand.enqueue(enableSniffer)
  byHand.editRaw(byHand.draft.text.replace("sniffer:\n  enable: false", "sniffer:\n  enable: false\n  force-dns-mapping: true"))
  byHand.done()
  check("force-dns-mapping: true" in byHand.draft.text && !isEnabled(byHand.draft.text, "sniffer"))
  check(isEnabled(byHand.draft.savedText, "sniffer") && "mode: rule" in byHand.disk)
  println("PASS raw edits alongside section acknowledgements")

  val stale = FakeYamlDaemon()
  stale.enqueue(enableNtp)
  val conflict = stale.enqueue(MihomoYamlEdit.Document(sample.replace("mode: rule", "mode: global"), sample))
  stale.done()
  check(conflict.single() == MihomoYamlWriteResult.Conflict && stale.submitted.size == 1)
  val combined = stale.enqueue(MihomoYamlEdit.Document(stale.disk.replace("mode: rule", "mode: global"), stale.disk), enableSniffer)
  stale.done()
  check((combined.single() as MihomoYamlWriteResult.Attempt).ok)
  check("mode: global" in stale.disk && isEnabled(stale.disk, "ntp") && isEnabled(stale.disk, "sniffer"))
  println("PASS retry rejects a stale full document and can combine a current one with a section")

  val nested = "dns:\n  profile:\n    example: true\nprofile:\n  store-selected: false\nrules:\n  - MATCH,DIRECT\n"
  val removed = replaceTopLevelYamlSection(nested, "profile", "")
  check("dns:\n  profile:\n    example: true" in removed && "store-selected" !in removed && "rules:" in removed)
  val quoted = "'profile':\n  store-selected: false\n# Keep the following rules\n\"rules\":\n  - MATCH,DIRECT\n"
  check(replaceTopLevelYamlSection(quoted, "profile", "") == "# Keep the following rules\n\"rules\":\n  - MATCH,DIRECT\n") {
    "Replacing a section must not leave its quoted key or remove the next section's comment"
  }
  println("PASS section targeting and deletion")
}
