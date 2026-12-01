package com.android.zdtd.service.io

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class StrategicUploadResult { UPLOADED, CANT_READ, FAILED }

// The daemon limits the entire HTTP body to 512 MiB, including multipart overhead.
private const val MAX_BINARY_BYTES = 512L * 1024 * 1024

internal suspend fun uploadPickedStrategicFile(
  cacheDir: () -> File,
  readName: () -> String?,
  readText: (() -> String?)?,
  openBinary: () -> InputStream?,
  uploadText: (String, ByteArray) -> Boolean,
  uploadBinary: (String, File) -> Boolean,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  binaryLimitBytes: Long = MAX_BINARY_BYTES,
): StrategicUploadResult = withContext(ioDispatcher) {
  val jobContext = currentCoroutineContext()
  val name = attempt { readName() } ?: if (readText == null) "file.bin" else "file.txt"
  jobContext.ensureActive()

  if (readText != null) {
    val bytes = attempt { readText()?.toByteArray(Charsets.UTF_8) }
      ?: return@withContext StrategicUploadResult.CANT_READ
    jobContext.ensureActive()
    return@withContext uploadResult { uploadText(name, bytes) }
  }

  val file = attempt { File.createTempFile("strategic_upload_", ".bin", cacheDir()) }
    ?: return@withContext StrategicUploadResult.CANT_READ
  try {
    val copied = attempt {
      val source = openBinary() ?: throw IOException("Cannot open selected file")
      source.use { input ->
        file.outputStream().use { output ->
          val buffer = ByteArray(32 * 1024)
          var remaining = binaryLimitBytes
          while (true) {
            jobContext.ensureActive()
            val requested = if (remaining < buffer.size) (remaining + 1).toInt() else buffer.size
            val n = input.read(buffer, 0, requested)
            if (n < 0) break
            if (n == 0 || n > remaining) throw IOException("Invalid or oversized file")
            output.write(buffer, 0, n)
            remaining -= n
          }
        }
      }
    }
    if (copied == null) return@withContext StrategicUploadResult.CANT_READ
    jobContext.ensureActive()
    uploadResult { uploadBinary(name, file) }
  } finally {
    // Keep the copy until the blocking upload returns, even if the UI has gone away.
    attempt { file.delete() }
  }
}

private inline fun uploadResult(send: () -> Boolean): StrategicUploadResult =
  if (attempt(send) == true) StrategicUploadResult.UPLOADED else StrategicUploadResult.FAILED

private inline fun <T> attempt(block: () -> T): T? = try {
  block()
} catch (cancelled: CancellationException) {
  throw cancelled
} catch (_: Exception) {
  null
}
