package com.android.zdtd.service.ui.t2s

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
fun main() = runTest {
  Dispatchers.setMain(StandardTestDispatcher(testScheduler))
  try {
    val owner = object : LifecycleOwner {
      override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    fun emit(event: Lifecycle.Event) { owner.lifecycle.handleLifecycleEvent(event); runCurrent() }
    var samples = 0
    var polls = 0
    val lifetime = launch {
      owner.lifecycle.runT2sPanelWhileStarted(
        sampleChart = { while (isActive) { samples++; delay(16) } },
        pollStats = { while (isActive) { polls++; delay(100) } },
      )
    }
    emit(Lifecycle.Event.ON_CREATE)
    advanceTimeBy(200)
    check(samples == 0 && polls == 0) { "Neither T2S loop should run before STARTED" }
    emit(Lifecycle.Event.ON_START)
    advanceTimeBy(200)
    check(samples > 1 && polls > 1)
    emit(Lifecycle.Event.ON_STOP)
    val paused = samples to polls
    advanceTimeBy(1_000)
    check(paused == (samples to polls)) { "T2S sampling or polling continued while stopped" }
    emit(Lifecycle.Event.ON_START)
    check(samples == paused.first + 1 && polls == paused.second + 1)
    emit(Lifecycle.Event.ON_STOP)
    emit(Lifecycle.Event.ON_DESTROY)
    lifetime.join()
    println("T2S lifetime: both loops start, pause, resume and finish with the lifecycle")
  } finally {
    Dispatchers.resetMain()
  }
}
