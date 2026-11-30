package com.android.zdtd.service.ui

import java.nio.file.Files

fun main() {
  val file = Files.createTempFile("zdtd-log-tail", ".log").toFile()
  try {
    file.writeText("first\r\nsecond\nтретий\n")
    check(readLocalLogTail(file, 2, 128) == "second\nтретий")
    check(readLocalLogTail(file, 8, 15) == "третий") { "A line cut by the byte limit must not be shown as complete" }
    file.writeText("ж".repeat(500_000) + "\n")
    val excerpt = readLocalLogTail(file, 20, 33)
    check(excerpt.startsWith("…") && excerpt.length <= 18 && '\uFFFD' !in excerpt) { "An oversized UTF-8 line needs a bounded, marked excerpt" }
    file.writeText("replacement\n")
    check(readLocalLogTail(file, 20, 64) == "replacement")
    file.writeText("")
    check(readLocalLogTail(file, 20, 64).isEmpty())
  } finally {
    check(file.delete())
  }
  println("Local log tail: line limit, byte limit, UTF-8, truncation and empty file passed")
}
