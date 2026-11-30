package com.android.zdtd.service.ui

/** Compare parsed items, not differences introduced by rendering YAML. */
internal data class MihomoYamlListDraft(
  val items: List<String>,
  private val observed: List<String> = items,
  private val submitted: List<String> = items,
) {
  fun observe(itemsInYaml: List<String>): MihomoYamlListDraft = when {
    observed == itemsInYaml -> this
    items == submitted && items == observed -> MihomoYamlListDraft(itemsInYaml)
    // An earlier acknowledgement must not reset either unsent or queued edits.
    else -> copy(observed = itemsInYaml)
  }

  fun canSubmit(candidate: List<String>): Boolean = candidate == items && candidate != submitted

  fun afterSubmit(sent: List<String>): MihomoYamlListDraft = copy(submitted = sent)
}

internal fun readMihomoRuleBuilderItems(sectionText: String): List<String> = sectionText.lines().drop(1)
  .map { it.trim() }
  .filter { it.startsWith("- ") }
  .map { it.removePrefix("- ").trim() }
