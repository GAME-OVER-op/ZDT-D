package com.android.zdtd.service.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

fun main() {
  checkStudioPolling()
  checkRefreshPolling()
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun checkStudioPolling() = runTest {
  Dispatchers.setMain(StandardTestDispatcher(testScheduler))
  try {
    val owner = object : LifecycleOwner {
      override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    fun emit(event: Lifecycle.Event) {
      owner.lifecycle.handleLifecycleEvent(event)
      runCurrent()
    }
    var reports = 0
    var portPolls = 0
    var portResults = 0
    val reportLoop = launch { owner.lifecycle.pollWhileStarted(5_000L) { reports++ } }
    val portLoop = launch {
      owner.lifecycle.pollWhileStarted(1_500L) {
        portPolls++
        delay(100)
        portResults++
      }
    }

    emit(Lifecycle.Event.ON_CREATE)
    advanceTimeBy(5_000)
    check(reports == 0 && portPolls == 0) { "Construction polls before the screen's lifecycle is STARTED" }
    emit(Lifecycle.Event.ON_START)
    check(reports == 1 && portPolls == 1)
    advanceTimeBy(50)
    emit(Lifecycle.Event.ON_STOP)
    advanceTimeBy(10_000)
    check(reports == 1 && portPolls == 1 && portResults == 0) { "Stopped polling or an in-flight suspending result leaked past STOP" }

    emit(Lifecycle.Event.ON_START)
    check(reports == 2 && portPolls == 2)
    advanceTimeBy(1_650)
    check(reports == 2 && portPolls == 3 && portResults == 1)
    emit(Lifecycle.Event.ON_STOP)
    emit(Lifecycle.Event.ON_DESTROY)
    reportLoop.join()
    portLoop.join()
    println("Construction polling: start, independent cadences, cancellation, resume and destroy passed")
  } finally {
    Dispatchers.resetMain()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun checkRefreshPolling() = runTest {
  Dispatchers.setMain(StandardTestDispatcher(testScheduler))
  try {
    val owner = object : LifecycleOwner {
      override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    var reads = 0
    val refresh = launch {
      owner.lifecycle.pollUntilCompleteWhileStarted(1_000L) { ++reads < 2 }
    }
    runCurrent()
    advanceTimeBy(2_500)
    check(reads == 0) { "Subscription status was read before STARTED" }
    owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
    runCurrent()
    advanceTimeBy(1_100)
    check(reads == 1)
    owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    runCurrent()
    advanceTimeBy(4_000)
    check(reads == 1) { "Status observation should pause without cancelling the daemon refresh" }
    owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
    runCurrent()
    advanceTimeBy(4_000)
    check(reads == 2) { "Refreshing should resume and stop when the last subscription finishes" }
    owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    refresh.join()
    println("Subscription status polling: pause, resume and completion passed")
  } finally {
    Dispatchers.resetMain()
  }
}
