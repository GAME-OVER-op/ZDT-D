package com.android.zdtd.service.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal suspend fun Lifecycle.pollWhileStarted(intervalMs: Long, poll: suspend () -> Unit) {
  repeatOnLifecycle(Lifecycle.State.STARTED) {
    while (isActive) {
      poll()
      delay(intervalMs)
    }
  }
}

/** Return false after a final or failed read to stop the current observation. */
internal suspend fun Lifecycle.pollUntilCompleteWhileStarted(intervalMs: Long, read: suspend () -> Boolean) {
  repeatOnLifecycle(Lifecycle.State.STARTED) {
    do { delay(intervalMs) } while (read())
  }
}
