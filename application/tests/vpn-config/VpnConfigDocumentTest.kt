package com.android.zdtd.service.io

import java.io.File
import java.io.IOException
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

fun main() = runBlocking {
  val cache = Files.createTempDirectory("vpn-config-document-test").toFile()
  try {
    Executors.newSingleThreadExecutor { Thread(it, "vpn-config-test-io") }.asCoroutineDispatcher().use { io ->
      fun stage(text: String): File = File.createTempFile("config_", ".conf", cache).apply { writeText(text) }
      val origin = Thread.currentThread()
      check(uploadVpnConfigDocument("example", {
        check(Thread.currentThread() !== origin)
        stage(it)
      }, { file ->
        check(Thread.currentThread() !== origin && file.readText() == "example")
        true
      }, io))
      check(cache.list().orEmpty().isEmpty())
      check(!uploadVpnConfigDocument("example", ::stage, { false }, io))
      check(cache.list().orEmpty().isEmpty())
      check(!uploadVpnConfigDocument("example", ::stage, { throw IOException("Mock transport error") }, io))
      check(cache.list().orEmpty().isEmpty())
      check(!uploadVpnConfigDocument("example", { throw IOException("Mock staging error") }, { error("No staged file") }, io))
      println("VPN document: off-thread staging and send, errors and cleanup passed")

      val staged = CompletableDeferred<File>()
      val stageUnblock = CountDownLatch(1)
      val duringStage = launch {
        uploadVpnConfigDocument("example", {
          stage(it).also { file ->
            staged.complete(file)
            check(stageUnblock.await(5, TimeUnit.SECONDS))
          }
        }, { throw AssertionError("An upload started after staging was cancelled") }, io)
      }
      try {
        val file = withTimeout(5_000) { staged.await() }
        check(file.isFile)
        duringStage.cancel()
      } finally {
        stageUnblock.countDown()
        duringStage.cancelAndJoin()
      }
      check(cache.list().orEmpty().isEmpty())
      println("VPN document: cancelling during staging does not send")

      val sending = CompletableDeferred<File>()
      val sendUnblock = CountDownLatch(1)
      val consumed = CompletableDeferred<Unit>()
      val duringSend = launch {
        uploadVpnConfigDocument("example", ::stage, { file ->
          sending.complete(file)
          check(sendUnblock.await(5, TimeUnit.SECONDS))
          check(file.readText() == "example")
          consumed.complete(Unit)
          true
        }, io)
      }
      try {
        val file = withTimeout(5_000) { sending.await() }
        duringSend.cancel()
        check(file.isFile)
      } finally {
        sendUnblock.countDown()
        duringSend.cancelAndJoin()
      }
      check(consumed.isCompleted && cache.list().orEmpty().isEmpty())
      println("VPN document: in-flight transfer keeps its file until completion")
    }
  } finally {
    cache.deleteRecursively()
  }
}
