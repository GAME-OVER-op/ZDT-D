package com.android.zdtd.service.ui

fun main() {
  val firstA = StrategicTextEditorState("a.txt", tooLarge = false)
  val firstB = StrategicTextEditorState("b.txt", tooLarge = false)
  val loadedB = firstB.afterLoad(firstB, "text B", "load error")
  check(loadedB.afterLoad(firstA, "text A", "load error") === loadedB)
  check(loadedB.afterLoad(firstA, null, "load error") === loadedB)
  check(firstB.afterLoad(firstB, null, "load error").error == "load error")

  val reopenedA = StrategicTextEditorState("a.txt", tooLarge = false)
  check(reopenedA.afterLoad(firstA, "obsolete text", "load error") === reopenedA) {
    "a late response from the first opening must not reach a reopened editor"
  }
  val loadedA = reopenedA.afterLoad(reopenedA, "original", "load error")
  check(!loadedA.loading && loadedA.savedText == "original")
  val sent = loadedA.copy(text = "sent")
  val current = sent.copy(text = "new draft")
  val saved = current.afterSave(sent)
  check(saved.savedText == "sent" && saved.text == "new draft")
  check(loadedB.afterSave(sent) === loadedB)
  check(StrategicTextEditorState("a.txt", tooLarge = false).let { it.afterSave(sent) === it })
  println("Strategic editor: load order, reopen, and save snapshots passed")
}
