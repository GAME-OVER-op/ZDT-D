package com.android.zdtd.service.io

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class VpnConfigFile(val fileName: String) {
  OPENVPN("client.ovpn"),
  AMNEZIAWG("client.conf"),
}

internal suspend fun readVpnConfigDocument(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
  ExternalTextImport.readText(context, uri).getOrElse { failure ->
    if (failure is CancellationException) throw failure
    null
  }
}

internal suspend fun uploadVpnConfigDocument(
  text: String,
  stage: (String) -> File,
  send: (File) -> Boolean,
  io: CoroutineDispatcher = Dispatchers.IO,
): Boolean = withContext(io) {
  try {
    val file = stage(text)
    try {
      ensureActive()
      send(file)
    } finally {
      // The transfer is blocking: cancelling the UI must not unlink its input mid-send.
      runCatching { file.delete() }
    }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    false
  }
}
