package com.android.zdtd.service.ui

import java.io.File
import java.io.RandomAccessFile
import java.util.ArrayDeque

internal fun readLocalLogTail(file: File, lines: Int, maxBytes: Int = 256 * 1024): String {
  require(lines > 0 && maxBytes > 0)
  return RandomAccessFile(file, "r").use { input ->
    val length = input.length()
    val size = minOf(length, maxBytes.toLong()).toInt()
    val offset = length - size
    input.seek(if (offset > 0) offset - 1 else 0)
    val previous = if (offset > 0) input.read() else -1
    val bytes = ByteArray(size)
    var count = 0
    while (count < size) {
      val read = input.read(bytes, count, size - count)
      if (read <= 0) break // The writer can truncate the file between length and read.
      count += read
    }
    if (count == 0) return@use ""

    var start = 0
    var excerpt = false
    if (previous == '\r'.code && bytes[0] == '\n'.code.toByte()) {
      start = 1 // Do not add a blank line when the boundary splits CRLF.
    } else if (offset > 0 && previous != '\r'.code && previous != '\n'.code) {
      while (start < count && bytes[start] != '\r'.code.toByte() && bytes[start] != '\n'.code.toByte()) start++
      if (start < count && bytes[start] == '\r'.code.toByte()) start++
      if (start < count && bytes[start] == '\n'.code.toByte()) start++
      if (start == count) {
        // The last line alone can exceed the byte limit. Show a marked excerpt
        // instead of dropping the entire line or decoding a split UTF-8 character.
        excerpt = true
        start = 0
        while (start < count && (bytes[start].toInt() and 0xC0) == 0x80) start++
      }
    }
    val tail = ArrayDeque<String>(lines)
    String(bytes, start, count - start, Charsets.UTF_8).reader().forEachLine { line ->
      if (tail.size == lines) tail.removeFirst()
      tail.addLast(line)
    }
    (if (excerpt && tail.isNotEmpty()) "…" else "") + tail.joinToString("\n")
  }
}
