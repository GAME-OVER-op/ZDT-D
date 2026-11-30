package com.android.zdtd.service.ui

private val mihomoSectionHeader = Regex("""^([A-Za-z0-9_-]+|"(?:[^"\\]|\\.)*"|'(?:[^']|'')*')[ \t]*:(?:[ \t]|$)""")

private fun mihomoSectionKey(line: String): String? =
  mihomoSectionHeader.find(line)?.groupValues?.get(1)?.removeSurrounding("\"")?.removeSurrounding("'")

private fun findMihomoYamlSection(lines: List<String>, section: String): IntRange? {
  val start = lines.indexOfFirst { mihomoSectionKey(it) == section }
  if (start < 0) return null
  var end = (start + 1 until lines.size).firstOrNull { mihomoSectionHeader.containsMatchIn(lines[it]) } ?: lines.size
  // Leave comments between blocks with the surrounding document, not the edited section.
  while (end > start + 1 && (lines[end - 1].isBlank() || lines[end - 1].startsWith('#'))) end--
  return start until end
}

internal fun extractMihomoYamlSectionOrNull(yaml: String, section: String): String? {
  val lines = yaml.replace("\r\n", "\n").split("\n")
  val range = findMihomoYamlSection(lines, section) ?: return null
  return lines.slice(range).joinToString("\n").trimEnd() + "\n"
}

internal fun extractTopLevelYamlSection(yaml: String, section: String): String =
  extractMihomoYamlSectionOrNull(yaml, section) ?: "$section:\n"

internal fun replaceTopLevelYamlSection(yaml: String, section: String, newSection: String): String {
  val normalizedYaml = yaml.replace("\r\n", "\n")
  val cleanedSection = newSection.trimEnd()
  val lines = normalizedYaml.split("\n")
  val range = findMihomoYamlSection(lines, section)
  if (range == null) {
    if (cleanedSection.isBlank()) return normalizedYaml.trimEnd() + "\n"
    return normalizedYaml.trimEnd() + "\n\n" + cleanedSection + "\n"
  }
  val before = lines.subList(0, range.first).joinToString("\n").trimEnd()
  val after = lines.subList(range.last + 1, lines.size).joinToString("\n").trimStart('\n')
  return buildString {
    if (before.isNotBlank()) append(before).append("\n\n")
    if (cleanedSection.isNotBlank()) append(cleanedSection).append("\n")
    if (after.isNotBlank()) {
      if (isNotEmpty() && !endsWith("\n\n")) append("\n")
      append(after.trimEnd()).append("\n")
    }
  }.ifBlank { "\n" }
}

/** Rebase only acknowledged sections the raw editor has not independently touched. */
internal fun MihomoYamlDraft.afterSectionSave(saved: String, sections: Set<String>): MihomoYamlDraft {
  if (!hasChanges) return copy(text = saved, savedText = saved)
  var rebased = text
  for (section in sections) {
    val previous = extractMihomoYamlSectionOrNull(savedText, section)
    val accepted = extractMihomoYamlSectionOrNull(saved, section)
    if (previous != accepted && extractMihomoYamlSectionOrNull(text, section) == previous) {
      rebased = replaceTopLevelYamlSection(rebased, section, accepted.orEmpty())
    }
  }
  return copy(text = rebased, savedText = saved)
}
