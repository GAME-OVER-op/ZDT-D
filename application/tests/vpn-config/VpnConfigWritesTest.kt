package com.android.zdtd.service.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
fun main(args: Array<String>) {
  fun scenario(name: String, block: () -> Unit) {
    if (args.isNotEmpty() && name !in args) return
    block()
    println("Passed: $name")
  }

  scenario("rejected") {
    runTest {
      val writes = VpnConfigWrites()
      writes.load("on disk")
      writes.edit("typed draft")
      val sending = CompletableDeferred<Unit>()
      val ack = CompletableDeferred<Boolean>()
      val imported = async {
        writes.importSelected(
          read = { "picked file" },
          send = { selected -> check(selected == "picked file"); sending.complete(Unit); ack.await() },
          readBack = { error("Don't reload a rejected upload") },
        )
      }
      runCurrent()
      check(sending.isCompleted)
      check(writes.state.value.text == "typed draft") { "Selected text replaced the draft before upload acknowledgement" }
      ack.complete(false)
      check(imported.await() == VpnConfigWriteResult.REJECTED)
      check(writes.state.value == VpnConfigDraft("typed draft", "on disk"))
      writes.save("typed draft") { text -> check(text == "typed draft"); true }
      check(writes.state.value.pendingText == null)
    }
  }

  scenario("ordered") {
    runTest {
      val writes = VpnConfigWrites()
      writes.load("on disk")
      writes.edit("typed draft")
      val firstAck = CompletableDeferred<Boolean>()
      val uploadAck = CompletableDeferred<Boolean>()
      val requests = mutableListOf<String>()
      val save = async {
        writes.save("typed draft") { requests += "PUT:$it"; firstAck.await() }
      }
      runCurrent()
      writes.edit("newer draft")
      val imported = async {
        writes.importSelected(
          read = { "picked file" },
          send = { requests += "POST:$it"; uploadAck.await() },
          readBack = { "canonical version" },
        )
      }
      runCurrent()
      check(requests == listOf("PUT:typed draft")) { "Import started before the existing autosave completed: $requests" }
      firstAck.complete(true)
      runCurrent()
      check(save.await() == VpnConfigWriteResult.COMMITTED)
      check(writes.state.value == VpnConfigDraft("newer draft", "typed draft", importing = true))
      check(requests == listOf("PUT:typed draft", "POST:picked file"))
      val queuedSave = async {
        writes.save("newer draft") { error("Superseded autosave sent after import") }
      }
      uploadAck.complete(true)
      check(imported.await() == VpnConfigWriteResult.COMMITTED)
      check(queuedSave.await() == VpnConfigWriteResult.SKIPPED)
      check(writes.state.value == VpnConfigDraft("canonical version", "canonical version"))
      check(writes.state.value.pendingText == null)
    }
  }

  scenario("cancelled-and-retry") {
    runTest {
      val writes = VpnConfigWrites()
      writes.load("on disk")
      writes.edit("typed draft")
      val slowProvider = CompletableDeferred<String?>()
      val importing = async {
        writes.importSelected(read = { slowProvider.await() }, send = { error("Cancelled import tried to send") })
      }
      runCurrent()
      check(writes.state.value.importing)
      check(writes.importSelected(read = { error("Second import read a file") }, send = { true }) == VpnConfigWriteResult.SKIPPED)
      writes.edit("UI event arriving during read")
      importing.cancelAndJoin()
      check(writes.state.value == VpnConfigDraft("typed draft", "on disk"))
      check(writes.importSelected(read = { null }, send = { error("Unreadable file sent") }) == VpnConfigWriteResult.REJECTED)
      check(writes.importSelected(read = { "picked file" }, send = { true }) == VpnConfigWriteResult.COMMITTED)
      check(writes.state.value == VpnConfigDraft("picked file", "picked file"))
    }
  }

  scenario("newer-typing") {
    runTest {
      val writes = VpnConfigWrites()
      writes.load("on disk")
      writes.edit("first draft")
      val ack = CompletableDeferred<Boolean>()
      val saving = async { writes.save("first draft") { ack.await() } }
      runCurrent()
      writes.edit("newer draft")
      ack.complete(true)
      check(saving.await() == VpnConfigWriteResult.COMMITTED)
      check(writes.state.value == VpnConfigDraft("newer draft", "first draft"))
      check(writes.save("first draft") { error("Stale text sent again") } == VpnConfigWriteResult.SKIPPED)
      check(writes.save("newer draft") { false } == VpnConfigWriteResult.REJECTED)
      check(writes.state.value.pendingText == "newer draft")
    }
  }

  scenario("undo-while-saving") {
    runTest {
      val writes = VpnConfigWrites()
      writes.load("original")
      writes.edit("first edit")
      val ack = CompletableDeferred<Boolean>()
      val saving = async { writes.save("first edit") { ack.await() } }
      runCurrent()
      writes.edit("original")
      check(writes.state.value.pendingText == null)
      ack.complete(true)
      saving.await()
      check(writes.state.value.pendingText == "original") { "Undo should be saved after the older edit is acknowledged" }
    }
  }
}
