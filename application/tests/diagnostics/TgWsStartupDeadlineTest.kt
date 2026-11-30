package com.android.zdtd.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

fun main() = runBlocking {
  val ready = CompletableDeferred("running")
  check(ready.awaitTgWsStartup(5000, "no start callback") == "running")

  val pending = CompletableDeferred<String>()
  val expired = runCatching { pending.awaitTgWsStartup(30, "no start callback") }.exceptionOrNull()
  check(expired is IllegalStateException && expired.message == "no start callback") {
    "Local timeout must be an error the service handles, not cancellation: $expired"
  }
  val cancelled = runCatching {
    withTimeout(30) { pending.awaitTgWsStartup(5000, "no start callback") }
  }.exceptionOrNull()
  check(cancelled is TimeoutCancellationException) { "Parent cancellation must propagate unchanged: $cancelled" }

  val bindingError = IllegalStateException("binder unavailable")
  val failed = CompletableDeferred<String>().apply { completeExceptionally(bindingError) }
  check(runCatching { failed.awaitTgWsStartup(5000, "no connection") }.exceptionOrNull() === bindingError)
  println("TGWS startup: success, local failure, parent cancellation and binder error passed")
}
