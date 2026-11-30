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
