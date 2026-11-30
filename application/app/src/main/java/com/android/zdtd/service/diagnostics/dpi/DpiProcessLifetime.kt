package com.android.zdtd.service.diagnostics.dpi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun withDpiProcess(
    start: () -> Process,
    heartbeat: suspend () -> Unit,
    read: suspend (Process) -> Unit,
) = withContext<Unit>(Dispatchers.IO) {
    val process = start()
    try {
        val pulse = launch { heartbeat() }
        val reader = launch { read(process) }
        try {
            reader.join()
        } finally {
            pulse.cancel()
            reader.cancel()
        }
    } finally {
        if (process.isAlive) process.destroy()
    }
}
