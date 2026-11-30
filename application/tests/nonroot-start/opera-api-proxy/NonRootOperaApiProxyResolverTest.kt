package com.android.zdtd.service

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val FILE_ONE = "/lists/first.txt"
private const val FILE_TWO = "/lists/second.txt"
private const val URL_ONE = "https://lists.invalid/first.txt"
private const val URL_TWO = "https://lists.invalid/second.txt"
private const val FIRST = "http://first.invalid:1234"
private const val SECOND = "socks5h://second.invalid:1234"
private const val THIRD = "https://third.invalid:1234"

private class ResolverFixture(dir: File) {
  val calls = mutableListOf<String>()
  val cache = File(dir, "cache.txt")
  private val log = File(dir, "log.txt")

  suspend fun resolve(
    raw: String,
    readListFile: (File) -> String = { error("Unexpected file load") },
    downloadList: (String) -> String = { error("Unexpected URL load") },
    probe: (String) -> Boolean = { error("Unexpected candidate check") },
  ): String? = NonRootOperaApiProxyResolver.resolve(
    raw,
    cache,
    log,
    readListFile = { calls += "file:${it.path}"; readListFile(it) },
    downloadList = { calls += "url:$it"; downloadList(it) },
    probe = { calls += "probe:$it"; probe(it) },
  )

  suspend fun cancelDuring(vararg expected: String, block: suspend (Job) -> Unit) = coroutineScope {
    var returned = false
    val attempt = launch {
      // The fake blocking operation requests cancellation but still returns or fails normally.
      block(checkNotNull(coroutineContext[Job]))
      returned = true
    }
    attempt.join()
    check(calls == expected.toList()) { "Expected only ${expected.toList()}, saw $calls" }
    check(attempt.isCancelled && !returned) { "Resolver returned a result after cancellation" }
  }
}

fun main(args: Array<String>) = runBlocking {
  val tests = mapOf<String, suspend ResolverFixture.() -> Unit>(
    "cancel-during-file-load" to {
      cache.writeText("previous cache")
      cancelDuring("file:$FILE_ONE") { job ->
        resolve("$FILE_ONE,$FILE_TWO", readListFile = {
          job.cancel()
          FIRST
        })
      }
      check(cache.readText() == "previous cache")
    },
    "cancel-during-url-load" to {
      cancelDuring("url:$URL_ONE") { job ->
        resolve("$URL_ONE,$URL_TWO", downloadList = {
          job.cancel()
          throw IOException("Fake download failure")
        })
      }
      check(!cache.exists())
    },
    "cancel-during-candidate-check" to {
      cancelDuring("probe:$FIRST") { job ->
        resolve("$FIRST,$SECOND", probe = {
          job.cancel()
          false
        })
      }
    },
    "cancel-on-final-load" to {
      cache.writeText("previous cache")
      cancelDuring("url:$URL_ONE") { job ->
        resolve(URL_ONE, downloadList = {
          job.cancel()
          FIRST
        })
      }
      check(cache.readText() == "previous cache")
    },
    "cancel-on-successful-check" to {
      cancelDuring("probe:$FIRST") { job ->
        resolve(FIRST, probe = {
          job.cancel()
          true
        })
      }
    },
    "file-precedence-and-first-success" to {
      val firstText = "$FIRST, $FIRST # comment\n$URL_ONE\ninvalid"
      val secondText = "$SECOND $THIRD"
      val selected = resolve(
        "$URL_TWO,$FILE_ONE,$THIRD,$FILE_TWO",
        readListFile = { if (it.path == FILE_ONE) firstText else secondText },
        probe = { if (it == FIRST) throw IOException("Fake probe failure") else true },
      )
      check(selected == SECOND)
      check(calls == listOf("file:$FILE_ONE", "file:$FILE_TWO", "probe:$FIRST", "probe:$SECOND")) { "$calls" }
      check(cache.readText() == "$firstText\n$secondText")
    },
    "url-precedence-and-no-working-candidate" to {
      val text = "$FIRST\n$SECOND\n"
      val selected = resolve(
        "$URL_ONE,$THIRD,$URL_TWO",
        downloadList = { if (it == URL_ONE) throw IOException("Fake download failure") else text },
        probe = { false },
      )
      check(selected == null)
      check(calls == listOf("url:$URL_ONE", "url:$URL_TWO", "probe:$FIRST", "probe:$SECOND")) { "$calls" }
      check(cache.readText() == text)
    },
  )
  val selected = if (args.isEmpty()) tests else tests.filterKeys { it in args }
  check(selected.isNotEmpty())
  for ((name, test) in selected) {
    val dir = createTempDirectory("opera-api-proxy-").toFile()
    try {
      ResolverFixture(dir).test()
      println("PASS $name")
    } finally {
      dir.deleteRecursively()
    }
  }
}
