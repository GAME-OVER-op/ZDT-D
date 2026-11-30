package com.android.zdtd.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Commands, state and Android callbacks belong to the scope's serial (Main) dispatcher. */
internal class NonRootVpnLifecycle<Runtime>(
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher,
  private val nativeLock: Mutex,
  private val connect: suspend () -> Runtime,
  private val awaitFailure: suspend (Runtime) -> Nothing,
  private val disconnect: suspend (reportProgress: Boolean) -> Unit,
  private val onState: (NonRootVpnState, String?) -> Unit,
  private val onStopRequested: () -> Unit,
  private val finishService: (startId: Int) -> Unit,
) {
  private var phase = NonRootVpnState.STOPPED
  private var cycle: Job? = null
  private var activeWork: Job? = null
  private var desiredRunning = false
  private var latestStartId: Int? = null
  private var failure: String? = null
  private var destroyed = false

  fun start(startId: Int) {
    if (destroyed) return
    latestStartId = startId
    desiredRunning = true
    if (cycle == null) startCycle()
  }

  fun stop(startId: Int? = null) {
    if (destroyed) return
    if (startId != null) latestStartId = startId
    desiredRunning = false
    failure = null
    if (cycle == null) {
      if (phase == NonRootVpnState.ERROR) publish(NonRootVpnState.STOPPED)
      latestStartId?.let(finishService)
      return
    }
    if (phase != NonRootVpnState.STOPPING) {
      publish(NonRootVpnState.STOPPING)
      onStopRequested()
    }
    activeWork?.cancel()
  }

  /** Cancels startup/monitoring, but leaves the native cleanup owner alive. */
  fun destroy(): Job? {
    destroyed = true
    activeWork?.cancel()
    return cycle
  }

  private fun startCycle() {
    val next = scope.launch(start = CoroutineStart.LAZY) { runCycle() }
    cycle = next
    failure = null
    publish(NonRootVpnState.STARTING)
    next.start()
  }

  private suspend fun runCycle() {
    // Also fences a new Service instance against native cleanup after onDestroy.
    nativeLock.withLock {
      if (destroyed || phase != NonRootVpnState.STARTING) return@withLock
      try {
        supervisorScope {
          val work = async<Nothing>(start = CoroutineStart.LAZY) {
            val runtime = withContext(worker) { connect() }
            currentCoroutineContext().ensureActive()
            publish(NonRootVpnState.RUNNING)
            withContext(worker) { awaitFailure(runtime) }
          }
          activeWork = work
          try {
            work.await()
          } catch (t: Throwable) {
            // Cancellation can finish with a native/IO exception instead of a
            // CancellationException. It still belongs to the retired start.
            if (!destroyed && phase != NonRootVpnState.STOPPING) fail(t)
          } finally {
            activeWork = null
          }
        }
      } finally {
        val reportProgress = !destroyed && failure == null
        try {
          withContext(NonCancellable + worker) { disconnect(reportProgress) }
        } catch (t: Throwable) {
          if (!destroyed) fail(t)
        }
      }
    }
    cycle = null
    if (destroyed) return
    if (desiredRunning) {
      startCycle()
    } else {
      val message = failure
      publish(if (message == null) NonRootVpnState.STOPPED else NonRootVpnState.ERROR, message)
      latestStartId?.let(finishService)
    }
  }

  private fun fail(t: Throwable) {
    failure = failure ?: t.message ?: t.javaClass.simpleName
    desiredRunning = false
    if (phase != NonRootVpnState.STOPPING) publish(NonRootVpnState.STOPPING)
  }

  private fun publish(state: NonRootVpnState, error: String? = null) {
    phase = state
    onState(state, error)
  }
}
