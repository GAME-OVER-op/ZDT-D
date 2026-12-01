package com.android.zdtd.service.io

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

fun main(args: Array<String>) = runBlocking {
  Executors.newSingleThreadExecutor { Thread(it, "strategic-upload-io") }.asCoroutineDispatcher().use { io ->
    val cache = Files.createTempDirectory("strategic-upload-test").toFile()
    val caller = Thread.currentThread()
    suspend fun test(name: String, block: suspend () -> Unit) {
      if (args.isNotEmpty() && name !in args) return
      block()
      check(cache.list().orEmpty().isEmpty()) { "Temporary copy leaked after $name" }
      println("Passed: $name")
    }
    suspend fun upload(
      readName: () -> String? = { null },
      readText: (() -> String?)? = null,
      openBinary: () -> InputStream? = { error("Unexpected binary read") },
      uploadText: (String, ByteArray) -> Boolean = { _, _ -> throw AssertionError("Unexpected text upload") },
      uploadBinary: (String, File) -> Boolean = { _, _ -> throw AssertionError("Unexpected binary upload") },
    ) = uploadPickedStrategicFile({ cache }, readName, readText, openBinary, uploadText, uploadBinary, io, binaryLimitBytes = 8)

    try {
      test("text") {
        var nameThread: Thread? = null
        var readThread: Thread? = null
        var uploadThread: Thread? = null
        val result = upload(
          readName = { nameThread = Thread.currentThread(); "list.txt" },
          readText = { readThread = Thread.currentThread(); "список\n" },
          uploadText = { name, bytes ->
            uploadThread = Thread.currentThread()
            check(name == "list.txt" && bytes.decodeToString() == "список\n")
            true
          },
        )
        check(result == StrategicUploadResult.UPLOADED)
        check(nameThread !== caller && readThread !== caller && uploadThread !== caller) {
          "The picker queried, read, or uploaded on the caller thread"
        }
      }
      test("exact-limit") {
        var closed = false
        val payload = byteArrayOf(0, 1, 2, 3, 4, 5, 6, -1)
        val result = upload(
          readName = { throw IOException("Provider metadata is unavailable") },
          openBinary = { object : ByteArrayInputStream(payload) { override fun close() { closed = true } } },
          uploadBinary = { name, file ->
            check(closed && name == "file.bin" && file.readBytes().contentEquals(payload))
            true
          },
        )
        check(result == StrategicUploadResult.UPLOADED)
      }
      test("oversize") {
        var readBytes = 0
        val result = upload(
          openBinary = {
            object : ByteArrayInputStream(ByteArray(24)) {
              override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) readBytes += it }
            }
          },
          uploadBinary = { _, _ -> true },
        )
        check(result == StrategicUploadResult.CANT_READ && readBytes == 9) {
          "Oversized selection was not rejected at the first byte over the limit ($result, read $readBytes)"
        }
      }
      test("errors-and-retry") {
        check(upload(readText = { null }) == StrategicUploadResult.CANT_READ)
        check(upload(openBinary = { null }) == StrategicUploadResult.CANT_READ)
        val source = { ByteArrayInputStream(byteArrayOf(1)) }
        val broken = { object : ByteArrayInputStream(byteArrayOf(1)) { override fun close() = throw IOException("Read failed") } }
        check(upload(openBinary = broken) == StrategicUploadResult.CANT_READ)
        check(upload(openBinary = source, uploadBinary = { _, _ -> false }) == StrategicUploadResult.FAILED)
        check(upload(openBinary = source, uploadBinary = { _, _ -> throw IOException("Upload failed") }) == StrategicUploadResult.FAILED)
        check(upload(openBinary = source, uploadBinary = { _, _ -> true }) == StrategicUploadResult.UPLOADED)
      }
      test("cancel-copy") {
        val reading = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        var closed = false
        val job = launch {
          upload(openBinary = {
            object : InputStream() {
              override fun read(): Int = throw AssertionError("Expected a buffered read")
              override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(reading.complete(Unit)) { "Read continued after cancellation" }
                check(unblock.await(5, TimeUnit.SECONDS))
                b[off] = 1
                return 1
              }
              override fun close() { closed = true }
            }
          })
        }
        try {
          withTimeout(5_000) { reading.await() }
          job.cancel()
        } finally {
          unblock.countDown()
          job.cancelAndJoin()
        }
        check(closed)
      }
      test("cancel-in-flight") {
        val uploading = CompletableDeferred<File>()
        val unblock = CountDownLatch(1)
        val finishedReading = CompletableDeferred<Unit>()
        val job = launch {
          upload(openBinary = { ByteArrayInputStream(byteArrayOf(42)) }, uploadBinary = { _, file ->
            uploading.complete(file)
            check(unblock.await(5, TimeUnit.SECONDS))
            check(file.readBytes().contentEquals(byteArrayOf(42))) { "Upload lost its file while still using it" }
            finishedReading.complete(Unit)
            true
          })
        }
        try {
          val file = withTimeout(5_000) { uploading.await() }
          job.cancel()
          check(file.isFile)
        } finally {
          unblock.countDown()
          job.cancelAndJoin()
        }
        check(finishedReading.isCompleted)
      }
    } finally {
      cache.deleteRecursively()
    }
  }
}
