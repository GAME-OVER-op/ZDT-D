package com.android.zdtd.service.ui

fun main() {
  val inlineRules = "\"rules\": [\"MATCH,DIRECT\"]"
  val inline = MihomoYamlListDraft(readMihomoRuleBuilderItems(inlineRules))
  check(!inline.canSubmit(inline.items)) { "Opening a reformatted builder submitted YAML without an edit" }
  val initial = readMihomoRuleBuilderItems("rules:\n  - MATCH,DIRECT\n")
  check(initial == listOf("MATCH,DIRECT"))

  // The client has already submitted the first edit. A new edit is waiting on debounce.
  val first = listOf("MATCH,Proxy")
  val second = listOf("MATCH,REJECT")
  var draft = MihomoYamlListDraft(initial).copy(items = first)
  check(draft.canSubmit(first))
  draft = draft.afterSubmit(first).copy(items = second).observe(first)
  check(draft.items == second && draft.canSubmit(second)) { "An earlier acknowledgement dropped a newer builder edit" }
  check(!draft.canSubmit(first)) { "An older debounce snapshot may not submit over a newer one" }
  draft = draft.afterSubmit(second).observe(second)
  check(!draft.canSubmit(second))
  draft = draft.observe(initial)
  check(draft.items == initial && !draft.canSubmit(initial)) { "A clean builder must follow the saved configuration" }

  val pendingFirst = MihomoYamlListDraft(initial).copy(items = first).afterSubmit(first)
    .copy(items = second).afterSubmit(second)
  check(pendingFirst.observe(first).items == second) { "An earlier acknowledgement reverted a queued edit" }
  val undone = MihomoYamlListDraft(initial).copy(items = first).copy(items = initial)
  check(!undone.canSubmit(first) && !undone.canSubmit(initial)) { "Reverting before debounce must not save" }

  val proxyProviders = MihomoYamlListDraft(listOf("proxy one")).copy(items = listOf("proxy two"))
  val ruleProviders = MihomoYamlListDraft(listOf("rule one"))
  check(proxyProviders.canSubmit(proxyProviders.items) && !ruleProviders.canSubmit(ruleProviders.items))
  println("PASS builder open, delayed acknowledgement, superseded debounce and independent provider edits")
}
