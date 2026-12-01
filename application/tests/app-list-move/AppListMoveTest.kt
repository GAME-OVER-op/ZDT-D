package com.android.zdtd.service.io

import java.io.IOException
import java.net.SocketTimeoutException

private const val First = "/first"
private const val Second = "/second"
private const val Target = "/target"
private const val Empty = "/empty"
private const val Mail = "com.example.mail"
private const val News = "com.example.news"
private const val TargetText = "com.example.current\n$Mail\n$News\n"
private val originals = linkedMapOf(
  First to "# Mail\n$Mail\ncom.example.stay\n",
  Second to "$News\ncom.example.other\n",
  Target to "com.example.current\n",
)
private val removals = linkedMapOf(First to setOf(Mail), Second to setOf(News))

private class FakeLists(initial: Map<String, String> = originals) {
  val contents = initial.toMutableMap()
  val calls = mutableListOf<String>()
  val logs = mutableListOf<String>()
  var read: (String) -> String? = { contents[it] }
  var interceptWrite: (String, String) -> Boolean? = { _, _ -> null }

  fun move(request: Map<String, Set<String>> = removals): Boolean = moveAppListAssignments(
    Target,
    TargetText,
    request,
    readSnapshot = { path ->
      calls += "GET $path"
      read(path)
    },
    writeSnapshot = { path, text ->
      calls += "PUT $path"
      interceptWrite(path, text) ?: run {
        contents[path] = text
        true
      }
    },
    log = { level, message -> logs += "$level $message" },
  )

  fun writes(): List<String> = calls.filter { it.startsWith("PUT ") }.map { it.removePrefix("PUT ") }
}

private fun rejectedSecondSourceCanBeRetried() {
  val api = FakeLists()
  api.interceptWrite = { path, _ -> if (path == Second) false else null }
  check(!api.move())
  check(api.contents == originals) { "Rejection by the second source lost an assignment in the first source" }
  check(api.writes() == listOf(First, Second, First)) { "Only the changed source should be restored" }

  api.interceptWrite = { _, _ -> null }
  check(api.move())
  check(api.contents[Target] == TargetText && Mail !in api.contents.getValue(First) && News !in api.contents.getValue(Second))
}

private fun unavailableSnapshotPreventsAllWrites() {
  for (exception in listOf(false, true)) {
    val api = FakeLists()
    api.read = { path ->
      when {
        path != Second -> api.contents[path]
        exception -> throw IOException("Second source read failed")
        else -> null
      }
    }
    check(!api.move()) { "An unverified source snapshot was accepted as an empty app list" }
    check(api.writes().isEmpty() && api.contents == originals) { "A failed source read must not change any list" }
  }
}

private fun sourceCommittedWithoutAck() {
  val api = FakeLists()
  api.interceptWrite = { path, text ->
    if (path == Second && text != originals[Second]) {
      api.contents[path] = text
      throw SocketTimeoutException("Second source committed before timeout")
    }
    null
  }
  check(!api.move())
  check(api.contents == originals) { "Exact readback of the unacknowledged removal should allow restoration" }
  check(api.writes() == listOf(First, Second, Second, First))
}

private fun targetRejected() {
  for (exception in listOf(false, true)) {
    val api = FakeLists()
    api.interceptWrite = { path, _ ->
      when {
        path != Target -> null
        exception -> throw SocketTimeoutException("Target write did not commit")
        else -> false
      }
    }
    check(!api.move())
    check(api.contents == originals) { "Source assignments were lost when the target did not commit" }
    check(api.writes() == listOf(First, Second, Target, Second, First))
  }
}

private fun targetCommittedWithoutAck() {
  for (exception in listOf(false, true)) {
    val api = FakeLists()
    api.interceptWrite = { path, text ->
      if (path == Target) {
        api.contents[path] = text
        if (exception) throw SocketTimeoutException("Missing target acknowledgement")
        false
      } else null
    }
    check(api.move()) { "The exact requested target content was saved despite the missing acknowledgement" }
    check(api.contents[Target] == TargetText)
    check(api.writes() == listOf(First, Second, Target)) { "Restoring sources here would duplicate the moved packages" }
  }
}

private fun unreadableTargetDoesNotTriggerBlindRestores() {
  val api = FakeLists()
  api.interceptWrite = { path, text ->
    if (path == Target) {
      api.contents[path] = text
      throw SocketTimeoutException("Target commit outcome unknown")
    }
    null
  }
  api.read = { path -> api.contents[path].takeIf { path != Target } }
  check(!api.move())
  check(api.writes() == listOf(First, Second, Target)) { "An unreadable target must not trigger a blind restore" }
  check(api.logs.any { it.startsWith("ERR") && it.contains(Target) })
}

private fun changedSourceIsNotOverwritten() {
  val api = FakeLists()
  val laterEdit = "# New comment\ncom.example.new\n"
  api.interceptWrite = { path, _ ->
    if (path == Target) {
      api.contents[First] = laterEdit
      false
    } else null
  }
  check(!api.move())
  check(api.contents[First] == laterEdit) { "Restoration overwrote a more recent source edit" }
  check(api.contents[Second] == originals[Second]) { "An unrelated source should still be restored" }
  check(api.writes() == listOf(First, Second, Target, Second))
}

private fun staleSnapshotIsNotUsedForRemoval() {
  val api = FakeLists()
  val laterEdit = originals.getValue(Second) + "com.example.new\n"
  api.interceptWrite = { path, text ->
    if (path == First && text != originals[First]) api.contents[Second] = laterEdit
    null
  }
  check(!api.move()) { "A move must not overwrite a source changed since the preflight reads" }
  check(api.contents == originals + (Second to laterEdit))
  check(api.writes() == listOf(First, First)) { "Only the first removal and its restore may be written" }
}

private fun restoreOnlyPackagesNotInTarget() {
  val api = FakeLists(originals + (First to "$Mail\n$News\ncom.example.stay\n"))
  val laterTarget = "$Mail # Already assigned\ncom.example.new\n"
  api.interceptWrite = { path, _ ->
    if (path == Target) {
      api.contents[Target] = laterTarget
      false
    } else null
  }
  check(!api.move(mapOf(First to setOf(Mail, News))))
  check(api.contents[Target] == laterTarget)
  check(api.contents[First] == "$News\ncom.example.stay\n") { "Only the unassigned moved package may return to the source" }
}

private fun rejectedRestoreDoesNotSkipOtherSources() {
  val api = FakeLists()
  api.interceptWrite = { path, text ->
    if (path == Target || (path == Second && text == originals[Second])) false else null
  }
  check(!api.move())
  check(api.contents[First] == originals[First])
  check(api.contents[Second] != originals[Second])
  check(api.logs.any { it.startsWith("ERR") && it.contains(Second) })
}

private fun successLeavesUnrelatedTextUntouched() {
  val untouched = "// Keep this\r\n\r\ncom.example.stay\r\ncom.example.last"
  val api = FakeLists(originals + mapOf(
    First to "// Keep this\r\n  $Mail # mail\r\n\r\ncom.example.stay\r\ncom.example.last",
    Empty to "",
  ))
  check(api.move(removals + (Empty to setOf(Mail))))
  check(api.contents[First] == untouched) { "A move should remove the named line without reformatting the others" }
  check(api.contents[Second] == "com.example.other\n")
  check(api.contents[Target] == TargetText)
  check(api.calls.take(3) == listOf("GET $First", "GET $Second", "GET $Empty"))
  check(api.writes() == listOf(First, Second, Target))
}

fun main(args: Array<String>) {
  val scenarios = linkedMapOf(
    "second-rejects" to ::rejectedSecondSourceCanBeRetried,
    "missing-snapshot" to ::unavailableSnapshotPreventsAllWrites,
    "source-commits-without-ack" to ::sourceCommittedWithoutAck,
    "target-rejects" to ::targetRejected,
    "target-commits-without-ack" to ::targetCommittedWithoutAck,
    "unreadable-target" to ::unreadableTargetDoesNotTriggerBlindRestores,
    "changed-source" to ::changedSourceIsNotOverwritten,
    "stale-snapshot" to ::staleSnapshotIsNotUsedForRemoval,
    "partial-target" to ::restoreOnlyPackagesNotInTarget,
    "rejected-restore" to ::rejectedRestoreDoesNotSkipOtherSources,
    "success" to ::successLeavesUnrelatedTextUntouched,
  )
  (if (args.isEmpty()) scenarios.keys.toList() else args.toList()).forEach { name ->
    scenarios.getValue(name).invoke()
    println("Passed: $name")
  }
}
