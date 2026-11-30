package com.android.zdtd.service

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.healthFixture(
  isHevRunning: () -> Boolean,
  required: List<NonRootVpnBackendProcess>,
  events: MutableList<String>,
): NonRootVpnLifecycle<List<NonRootVpnBackendProcess>> = NonRootVpnLifecycle(
  scope = backgroundScope,
  worker = StandardTestDispatcher(testScheduler, "native"),
  nativeLock = Mutex(),
  connect = { required },
  awaitFailure = { processes -> awaitNonRootVpnFailure(isHevRunning, processes) { name, code -> "$name exited ($code)" } },
  disconnect = { events += "cleanup" },
  onState = { state, error -> events += if (error == null) state.name else "$state: $error" },
  onStopRequested = {},
  finishService = { events += "finish:$it" },
)

private fun startChild(): Process = ProcessBuilder("sh", "-c", "read unused || exit 17").start()

private fun exitChild(process: Process) {
  process.outputStream.close()
  check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 17)
}

@OptIn(ExperimentalCoroutinesApi::class)
fun main() {
  runTest {
    val child = startChild()
    try {
      val events = mutableListOf<String>()
      val vpn = healthFixture({ true }, listOf(NonRootVpnBackendProcess("Direct backend", child)), events)
      vpn.start(1)
      runCurrent()
      check(events.last() == "RUNNING")
      exitChild(child)
      advanceTimeBy(1_000)
      runCurrent()
      check(events == listOf("STARTING", "RUNNING", "STOPPING", "cleanup", "ERROR: Direct backend exited (17)", "finish:1")) {
        "A Direct child exited with HEV still running, but the tunnel did not report failure: $events"
      }
    } finally {
      child.destroyForcibly()
    }
  }
  println("PASS direct backend exit with HEV alive")

  runTest {
    val opera = startChild()
    val byeDpi = startChild()
    try {
      val required = listOf(NonRootVpnBackendProcess("Opera Proxy", opera), NonRootVpnBackendProcess("ByeDPI", byeDpi))
      val events = mutableListOf<String>()
      val vpn = healthFixture({ true }, required, events)
      vpn.start(1)
      runCurrent()
      exitChild(byeDpi)
      advanceTimeBy(1_000)
      runCurrent()
      check(opera.isAlive && events.takeLast(2) == listOf("ERROR: ByeDPI exited (17)", "finish:1"))
    } finally {
      opera.destroyForcibly()
      byeDpi.destroyForcibly()
    }
  }
  println("PASS required ByeDPI exit with Opera still alive")

  runTest {
    var hevRunning = true
    val events = mutableListOf<String>()
    val vpn = healthFixture({ hevRunning }, emptyList(), events)
    vpn.start(1)
    advanceTimeBy(3_000)
    check(events.last() == "RUNNING")
    hevRunning = false
    runCurrent()
    check(events.takeLast(3) == listOf("cleanup", "ERROR: HEV stopped unexpectedly", "finish:1"))
  }
  println("PASS Cascade still watches only HEV")

  runTest {
    val child = startChild()
    try {
      val events = mutableListOf<String>()
      val vpn = healthFixture({ true }, listOf(NonRootVpnBackendProcess("ByeDPI", child)), events)
      vpn.start(1)
      runCurrent()
      vpn.stop(2)
      exitChild(child)
      advanceTimeBy(2_000)
      runCurrent()
      check(events == listOf("STARTING", "RUNNING", "STOPPING", "cleanup", "STOPPED", "finish:2"))
    } finally {
      child.destroyForcibly()
    }
  }
  println("PASS intentional stop does not report a child exit")
}
