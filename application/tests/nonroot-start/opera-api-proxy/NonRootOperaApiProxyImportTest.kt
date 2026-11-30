package com.android.zdtd.service

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val MAX_BYTES = 1024 * 1024

fun main() = runBlocking {
  withImportDirectory { dir ->
    val previous = File(dir, "api_proxy_previous.txt").apply { writeText("previous list") }
    val accepted = importNonRootOperaApiProxyList(dir, openSource = { "new list".byteInputStream() }, publish = { false })
    check(!accepted)
    check(previous.isFile && previous.readText() == "previous list") { "Rejected replacement removed the previous list" }
    check(dir.listFiles()?.toList() == listOf(previous)) { "Rejected replacement left a new copy behind" }
  }

  withImportDirectory { dir ->
    val caller = Thread.currentThread()
    Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
      var reader: Thread? = null
      var closed = false
      val previous = File(dir, "api_proxy_previous.txt").apply { writeText("previous list") }
      val bytes = ByteArray(MAX_BYTES) { (it % 251).toByte() }
      val accepted = importNonRootOperaApiProxyList(
        dir,
        openSource = {
          reader = Thread.currentThread()
          object : ByteArrayInputStream(bytes) {
            override fun close() { closed = true }
          }
        },
        publish = { path ->
          check(Thread.currentThread() === caller) { "Config updated from the IO worker" }
          check(closed && File(path).readBytes().contentEquals(bytes)) { "Published an incomplete or oversized copy" }
          check(path != previous.absolutePath && previous.isFile) { "Replaced a path that may still be referenced" }
          true
        },
        ioDispatcher = io,
      )
      check(reader != null && reader !== caller) { "Opened the document on the caller thread" }
      check(accepted && dir.listFiles()?.size == 2)
    }
  }

  withImportDirectory { dir ->
    var closed = false
    val sources: List<() -> InputStream?> = listOf(
      { null },
      { byteArrayOf().inputStream() },
      { ByteArray(MAX_BYTES + 1).inputStream() },
      { throw SecurityException("Provider access denied") },
      {
        object : InputStream() {
          private var reads = 0
          override fun read(): Int = error("Use buffered read")
          override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (reads++ > 0) throw IOException("Provider stopped after first chunk")
            b[off] = 1
            return 1
          }
          override fun close() { closed = true }
        }
      },
    )
    var published = false
    for (source in sources) {
      check(!importNonRootOperaApiProxyList(dir, openSource = source, publish = { published = true; true }))
      check(dir.listFiles()?.isEmpty() == true) { "Failed read left a copy behind" }
    }
    check(closed && !published) { "Failed input was not closed or was published" }
  }

  withImportDirectory { dir ->
    for (cancelOnClose in listOf(false, true)) {
      var reads = 0
      var closed = false
      var published = false
      val job = launch(start = CoroutineStart.LAZY) {
        val importer = coroutineContext[kotlinx.coroutines.Job]!!
        importNonRootOperaApiProxyList(
          dir,
          openSource = {
            object : ByteArrayInputStream("list".toByteArray()) {
              override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (!cancelOnClose) importer.cancel()
                return super.read(b, off, len)
              }
              override fun close() {
                closed = true
                if (cancelOnClose) importer.cancel()
              }
            }
          },
          publish = { published = true; true },
        )
      }
      job.start()
      job.join()
      check(job.isCancelled && closed && !published && reads == if (cancelOnClose) 2 else 1)
      check(dir.listFiles()?.isEmpty() == true) { "Cancelled read left a copy behind" }
    }
  }

  println("Opera proxy list import: rejected, complete, invalid and cancelled cases passed")
}

private suspend fun withImportDirectory(checkImport: suspend (File) -> Unit) {
  val dir = Files.createTempDirectory("zdtd-opera-import-").toFile()
  try {
    checkImport(dir)
  } finally {
    dir.deleteRecursively()
  }
}
