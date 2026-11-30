package com.android.zdtd.service

import kotlinx.coroutines.delay

internal data class NonRootVpnBackendProcess(val name: String, val process: Process)

/** Check required local processes without probing the network or the proxy listener. */
internal suspend fun awaitNonRootVpnFailure(
  isHevRunning: () -> Boolean,
  required: List<NonRootVpnBackendProcess>,
  describeExit: (String, Int) -> String,
): Nothing {
  while (true) {
    for ((name, process) in required) {
      if (!process.isAlive) error(describeExit(name, process.exitValue()))
    }
    check(isHevRunning()) { "HEV stopped unexpectedly" }
    delay(1_000L)
  }
}
