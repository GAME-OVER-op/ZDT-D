package com.android.zdtd.service.io

import java.util.concurrent.CancellationException

private data class SourceEdit(
  val path: String,
  val before: String,
  val after: String,
  val removed: Set<String>,
)

/** The daemon validates each PUT separately. Recover only from snapshots we can verify. */
internal fun moveAppListAssignments(
  targetPath: String,
  targetContent: String,
  removalsByPath: Map<String, Set<String>>,
  readSnapshot: (String) -> String?,
  writeSnapshot: (String, String) -> Boolean,
  log: (String, String) -> Unit,
): Boolean {
  fun read(path: String): String? = try {
    readSnapshot(path).also { if (it == null) log("ERR", "$path: app list read not confirmed") }
  } catch (e: Exception) {
    if (e is CancellationException) throw e
    log("ERR", "$path: app list read failed (${e.javaClass.simpleName})")
    null
  }

  fun write(path: String, text: String, operation: String): Boolean = try {
    writeSnapshot(path, text).also { if (!it) log("ERR", "$path: $operation not confirmed") }
  } catch (e: Exception) {
    if (e is CancellationException) throw e
    log("ERR", "$path: $operation not confirmed (${e.javaClass.simpleName})")
    false
  }

  fun restore(attempted: List<SourceEdit>, inTarget: Set<String> = emptySet()) {
    for (edit in attempted.asReversed()) {
      val keepRemoved = edit.removed.intersect(inTarget)
      val restoreText = withoutPackages(edit.before, keepRemoved)
      if (restoreText == edit.after) continue
      val current = read(edit.path) ?: continue
      if (current == restoreText) continue
      if (current != edit.after) {
        log("WARN", "${edit.path}: skipped restore; source changed after the attempted removal")
        continue
      }
      // The API does not provide a conditional PUT; another writer can still race this check.
      if (write(edit.path, restoreText, "restore source assignments")) {
        log("OK", "${edit.path}: restored apps not assigned to the target")
      }
    }
  }

  val selected = appListPackages(targetContent)
  val edits = mutableListOf<SourceEdit>()
  var lastReadPath: String? = null
  for ((path, packages) in removalsByPath) {
    if (path.isBlank() || path == targetPath) continue
    val requested = packages.map { it.trim() }.filter { it in selected }.toSet()
    if (requested.isEmpty()) continue
    val before = read(path) ?: return false
    lastReadPath = path
    val removed = appListPackages(before).intersect(requested)
    if (removed.isNotEmpty()) edits += SourceEdit(path, before, withoutPackages(before, removed), removed)
  }

  for ((index, edit) in edits.withIndex()) {
    // Other reads or writes since preflight may have made this snapshot stale.
    if ((index != 0 || edit.path != lastReadPath) && read(edit.path) != edit.before) {
      log("WARN", "${edit.path}: source no longer matches the move snapshot")
      restore(edits.subList(0, index))
      return false
    }
    if (!write(edit.path, edit.after, "remove conflicting assignments")) {
      // Include the last attempt, but only restore it if the read actually shows our write.
      restore(edits.subList(0, index + 1))
      return false
    }
    log("OK", "${edit.path}: removed moved app(s)")
  }

  if (write(targetPath, targetContent, "save destination list")) return true
  val currentTarget = read(targetPath)
  if (currentTarget == null) {
    if (edits.isNotEmpty()) log("ERR", "$targetPath: target state unknown; source lists not restored")
    return false
  }
  if (currentTarget == targetContent) {
    log("OK", "$targetPath: destination content verified after missing acknowledgement")
    return true
  }
  restore(edits, appListPackages(currentTarget))
  return false
}

private fun packageOnLine(line: String): String =
  line.substringBefore('#').trim().takeUnless { it.startsWith("//") }.orEmpty()

private fun appListPackages(text: String): Set<String> =
  text.splitToSequence('\n').map(::packageOnLine).filter { it.isNotEmpty() }.toSet()

private fun withoutPackages(text: String, packages: Set<String>): String {
  if (packages.isEmpty()) return text
  return buildString(text.length) {
    var start = 0
    while (start < text.length) {
      val newline = text.indexOf('\n', start)
      val end = if (newline < 0) text.length else newline + 1
      if (packageOnLine(text.substring(start, end)) !in packages) append(text, start, end)
      start = end
    }
  }
}
