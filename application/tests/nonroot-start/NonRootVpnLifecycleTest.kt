package com.android.zdtd.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
private class VpnFixture(
  scope: TestScope,
  nativeLock: Mutex = Mutex(),
  connect: suspend (Int) -> Unit = {},
  watch: suspend () -> Nothing = { awaitCancellation() },
  disconnect: suspend () -> Unit = {},
) {
  val events = mutableListOf<String>()
  private var starts = 0
  val lifecycle = NonRootVpnLifecycle(
    scope = scope.backgroundScope,
    worker = StandardTestDispatcher(scope.testScheduler, "native"),
    nativeLock = nativeLock,
    connect = { events += "connect"; connect(++starts) },
    awaitFailure = { watch() },
    disconnect = { events += "cleanup"; disconnect(); events += "clean" },
    onState = { state, error -> events += if (error == null) state.name else "$state: $error" },
    onStopRequested = { events += "stop-requested" },
    finishService = { events += "finish:$it" },
  )
}

@OptIn(ExperimentalCoroutinesApi::class)
fun main(args: Array<String>) {
  val tests = mapOf<String, suspend TestScope.() -> Unit>(
    "stop-before-worker" to {
      val fixture = VpnFixture(this)
      fixture.lifecycle.start(1)
      check(fixture.events == listOf("STARTING")) { "Start must publish STARTING before the worker is scheduled" }
      fixture.lifecycle.stop(2)
      runCurrent()
      check(fixture.events == listOf("STARTING", "STOPPING", "stop-requested", "STOPPED", "finish:2"))
    },
    "restart-after-cleanup" to {
      val finishOldStart = CompletableDeferred<Unit>()
      val finishCleanup = CompletableDeferred<Unit>()
      val fixture = VpnFixture(this, connect = { attempt ->
        if (attempt == 1) withContext(NonCancellable) {
          finishOldStart.await()
          error("late failure of the cancelled start")
        }
      }, disconnect = { finishCleanup.await() })
      fixture.lifecycle.start(1)
      runCurrent()
      fixture.lifecycle.stop(2)
      fixture.lifecycle.start(3)
      runCurrent()
      check("cleanup" !in fixture.events) { "Cleanup ran while the cancelled startup still owned resources" }
      finishOldStart.complete(Unit)
      runCurrent()
      check(fixture.events.count { it == "connect" } == 1 && fixture.events.last() == "cleanup")
      finishCleanup.complete(Unit)
      runCurrent()
      check(fixture.events == listOf("STARTING", "connect", "STOPPING", "stop-requested", "cleanup", "clean", "STARTING", "connect", "RUNNING"))
      fixture.lifecycle.stop(4)
      runCurrent()
      check(fixture.events.takeLast(3) == listOf("clean", "STOPPED", "finish:4"))
    },
    "last-stop-wins" to {
      val finishCleanup = CompletableDeferred<Unit>()
      val fixture = VpnFixture(this, disconnect = { finishCleanup.await() })
      fixture.lifecycle.start(1)
      runCurrent()
      fixture.lifecycle.stop(2)
      runCurrent()
      fixture.lifecycle.start(3)
      fixture.lifecycle.stop(4)
      fixture.lifecycle.stop() // onRevoke does not receive a Service start ID.
      finishCleanup.complete(Unit)
      runCurrent()
      check(fixture.events.count { it == "connect" } == 1)
      check(fixture.events.takeLast(3) == listOf("clean", "STOPPED", "finish:4"))
    },
    "failure-finishes-latest-id" to {
      val failed = CompletableDeferred<Unit>()
      val fixture = VpnFixture(this, watch = { failed.await(); error("tunnel exited") })
      fixture.lifecycle.start(7)
      fixture.lifecycle.start(8)
      runCurrent()
      check(fixture.events.count { it == "connect" } == 1)
      failed.complete(Unit)
      runCurrent()
      check(fixture.events.takeLast(4) == listOf("cleanup", "clean", "ERROR: tunnel exited", "finish:8"))
    },
    "start-during-failed-run-cleanup" to {
      val finishCleanup = CompletableDeferred<Unit>()
      val fixture = VpnFixture(this, connect = { if (it == 1) error("cannot start") }, disconnect = { finishCleanup.await() })
      fixture.lifecycle.start(1)
      runCurrent()
      check(fixture.events.last() == "cleanup")
      fixture.lifecycle.start(2)
      finishCleanup.complete(Unit)
      runCurrent()
      check(fixture.events == listOf("STARTING", "connect", "STOPPING", "cleanup", "clean", "STARTING", "connect", "RUNNING"))
      fixture.lifecycle.stop(3)
      runCurrent()
    },
    "destroy-and-recreate" to {
      val lock = Mutex()
      val finishCleanup = CompletableDeferred<Unit>()
      val old = VpnFixture(this, nativeLock = lock, disconnect = { finishCleanup.await() })
      old.lifecycle.start(1)
      runCurrent()
      val cleanup = checkNotNull(old.lifecycle.destroy())
      val replacement = VpnFixture(this, nativeLock = lock)
      replacement.lifecycle.start(1)
      runCurrent()
      check(replacement.events == listOf("STARTING")) { "A new service must wait for the previous service's native cleanup" }
      finishCleanup.complete(Unit)
      runCurrent()
      check(cleanup.isCompleted)
      check(old.events == listOf("STARTING", "connect", "RUNNING", "cleanup", "clean"))
      check(replacement.events == listOf("STARTING", "connect", "RUNNING"))
      replacement.lifecycle.stop(2)
      runCurrent()
    },
  )
  val selected = if (args.isEmpty()) tests else tests.filterKeys { it in args }
  check(selected.isNotEmpty())
  for ((name, test) in selected) {
    runTest { test() }
    println("PASS $name")
  }
}
