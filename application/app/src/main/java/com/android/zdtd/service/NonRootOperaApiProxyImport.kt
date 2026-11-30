package com.android.zdtd.service

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MAX_LIST_BYTES = 1024 * 1024

/** Copy on IO, then hand the complete file to the caller's profile update. */
internal suspend fun importNonRootOperaApiProxyList(
  importDir: File,
  openSource: () -> InputStream?,
  publish: (String) -> Boolean,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean {
  var unpublished: File? = null
  return try {
    val file = withContext(ioDispatcher) {
      val context = currentCoroutineContext()
      importDir.mkdirs()
      File.createTempFile("api_proxy_", ".txt", importDir).also { target ->
        unpublished = target
        val source = openSource() ?: throw IOException("Cannot open selected API proxy list")
        source.use { input ->
          target.outputStream().use { output ->
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
              context.ensureActive()
              val read = input.read(buffer)
              if (read < 0) break
              if (read == 0 || total + read > MAX_LIST_BYTES) throw IOException("Invalid API proxy list read")
              output.write(buffer, 0, read)
              total += read
            }
            if (total == 0) throw IOException("API proxy list is empty")
          }
        }
      }
    }
    currentCoroutineContext().ensureActive()
    // The previous path may still be referenced, including by settings not yet flushed to disk.
    publish(file.absolutePath).also { if (it) unpublished = null }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: Exception) {
    false
  } finally {
    // A cancelled withContext may not deliver its result even after the copy completed.
    unpublished?.let { file -> withContext(NonCancellable + ioDispatcher) { runCatching { file.delete() } } }
  }
}
