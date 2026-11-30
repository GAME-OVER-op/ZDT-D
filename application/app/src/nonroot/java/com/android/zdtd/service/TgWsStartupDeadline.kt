package com.android.zdtd.service

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

// Local expiry is a start failure. Stop/Restart cancels the parent and still propagates.
internal suspend fun <T : Any> Deferred<T>.awaitTgWsStartup(timeoutMillis: Long, timeoutMessage: String): T =
  withTimeoutOrNull(timeoutMillis) { await() } ?: error(timeoutMessage)
