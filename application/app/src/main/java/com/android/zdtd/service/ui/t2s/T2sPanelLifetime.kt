package com.android.zdtd.service.ui.t2s

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal suspend fun Lifecycle.runT2sPanelWhileStarted(
  sampleChart: suspend CoroutineScope.() -> Unit,
  pollStats: suspend CoroutineScope.() -> Unit,
) {
  repeatOnLifecycle(Lifecycle.State.STARTED) {
    launch(block = sampleChart)
    launch(block = pollStats)
  }
}
