package com.android.zdtd.service.diagnostics.dpi

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

fun main() = runBlocking {
    for (code in listOf(0, 7)) {
        val heartbeatStarted = CompletableDeferred<Unit>()
        val heartbeatStopped = CompletableDeferred<Unit>()
        val trace = mutableListOf<String>()
        withTimeout(3000) {
            withDpiProcess(
                start = { ProcessBuilder("sh", "-c", "printf 'event\\n'; exit $code").start() },
                heartbeat = {
                    try {
                        heartbeatStarted.complete(Unit)
                        awaitCancellation()
                    } finally {
                        heartbeatStopped.complete(Unit)
                    }
                },
                read = { process ->
                    heartbeatStarted.await()
                    trace += process.inputStream.bufferedReader().use { it.readText().trimEnd() }
                    trace += "exit:${process.waitFor()}"
                },
            )
        }
        check(trace == listOf("event", "exit:$code"))
        check(heartbeatStopped.isCompleted)
    }

    val reading = CompletableDeferred<Process>()
    val job = launch {
        withDpiProcess(
            start = { ProcessBuilder("cat").start() },
            heartbeat = { awaitCancellation() },
            read = { process ->
                reading.complete(process)
                process.inputStream.bufferedReader().use { it.readLine() }
            },
        )
    }
    val process = withTimeout(3000) { reading.await() }
    try {
        withTimeout(3000) { job.cancelAndJoin() }
        check(!process.isAlive)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
    println("DPI process: EOF, nonzero exit, heartbeat stop and blocked-read cancellation passed")
}
