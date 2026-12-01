package com.android.zdtd.service.io

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private class Fixture(private val root: File) {
  // Include a space and an apostrophe to exercise the actual quoting of paths.
  val dir = File(root, "user's backups")
  val name = "ZDT-D_backup_2026-12-01_09-00-00_import.zdtb"
  val target = File(dir, name)
  val source = File(root, "validated source.zdtb")
  val payload = byteArrayOf(31, -117, 8, 0, -1, 4)
  private val fakeBin = File(root, "bin").apply { check(mkdir()) }

  init { source.writeBytes(payload) }

  fun fake(name: String, script: String) {
    File(fakeBin, name).apply {
      writeText("#!/bin/sh\n$script\n")
      check(setExecutable(true))
    }
  }

  fun publish(): Pair<Int, String> {
    val command = publishImportedBackupCommand(source.absolutePath, dir.absolutePath, name)
    val cmd = ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true)
    cmd.environment()["PATH"] = "${fakeBin.absolutePath}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
    cmd.environment()["EXPECTED_TARGET"] = target.absolutePath
    val process = cmd.start()
    if (!process.waitFor(10, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      error("Backup publish script did not exit")
    }
    return process.exitValue() to process.inputStream.bufferedReader().use { it.readText() }
  }

  fun expectSuccess() {
    val (status, output) = publish()
    check(status == 0) { "Backup publication failed: $output" }
    check(target.isFile && target.readBytes().contentEquals(payload))
    check(dir.list().orEmpty().toSet() == setOf(name)) { "Staging path was not removed" }
    check(source.readBytes().contentEquals(payload))
  }

  fun expectFailure(message: String) {
    val (status, _) = publish()
    check(status != 0) { message }
  }
}

fun main(args: Array<String>) {
  fun scenario(name: String, block: Fixture.() -> Unit) {
    if (args.isNotEmpty() && name !in args) return
    val root = Files.createTempDirectory("backup-publish-test").toFile()
    try {
      Fixture(root).block()
      println("Passed: $name")
    } finally {
      root.deleteRecursively()
    }
  }

  scenario("copy-failure") {
    fake("cp", "for last do :; done; printf 'partial copy' > \"\$last\"; exit 1")
    fake("cat", "printf 'partial fallback'; exit 1")
    expectFailure("Both copy attempts failed, but the archive was reported as imported")
    check(dir.list().orEmpty().isEmpty()) { "A failed copy left a visible archive or staging path" }
    check(source.readBytes().contentEquals(payload))
  }
  scenario("collision") {
    check(dir.mkdir())
    target.writeText("previous backup")
    expectFailure("An existing backup with the same name was treated as a successful import")
    check(target.readText() == "previous backup")
    check(dir.list().orEmpty().toSet() == setOf(name))
  }
  scenario("success") { expectSuccess() }
  scenario("copy-is-not-visible") {
    fake("cp", """
      [ ! -e "${'$'}EXPECTED_TARGET" ] || exit 1
      printf 'first bytes' > "${'$'}2"
      [ ! -e "${'$'}EXPECTED_TARGET" ] || exit 1
      /bin/cat "${'$'}1" > "${'$'}2"
    """.trimIndent())
    fake("cat", "exit 1")
    expectSuccess()
  }
  scenario("cat-fallback") {
    fake("cp", "exit 1")
    expectSuccess()
  }
  scenario("best-effort-chmod") {
    fake("chmod", "exit 1")
    expectSuccess()
  }
  scenario("rename-failure") {
    fake("mv", "exit 1")
    expectFailure("A failed rename was reported as successful")
    check(dir.list().orEmpty().isEmpty())
  }
  scenario("rename-skipped") {
    fake("mv", "exit 0") // Some -n implementations return success without moving anything.
    expectFailure("A skipped rename was reported as successful")
    check(dir.list().orEmpty().isEmpty())
  }
  scenario("target-is-directory") {
    check(target.mkdirs())
    expectFailure("An existing directory was treated as a published backup")
    check(target.list().orEmpty().isEmpty())
    check(dir.list().orEmpty().toSet() == setOf(name))
  }
  scenario("staging-owned-by-another-import") {
    val staging = File(dir, ".$name.partial")
    check(staging.mkdirs())
    val partial = File(staging, "archive").apply { writeText("other import") }
    expectFailure("Another import already owns this staging directory")
    check(partial.readText() == "other import" && !target.exists())
  }
}
