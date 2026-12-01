package com.android.zdtd.service.io

fun main(args: Array<String>) {
  if (args.isEmpty() || "bomless" in args) {
    val text = "mode = client\r\n# local config\rend\n"
    for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
      val bytes = text.toByteArray(charset)
      check(0.toByte() in bytes && bytes.decodeToString(throwOnInvalidSequence = true).isNotEmpty())
      check(ExternalTextImport.decode(bytes) == "mode = client\n# local config\nend\n")
    }
    println("External text: BOM-less UTF-16 LE and BE passed")
  }

  if (args.isEmpty() || "fallbacks" in args) {
    val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    check(ExternalTextImport.decode("# Тест\r\nmode\r".encodeToByteArray()) == "# Тест\nmode\n")
    check(ExternalTextImport.decode(utf8Bom + "mode\r\n".encodeToByteArray()) == "mode\n")
    check(ExternalTextImport.decode(utf16LeBom + "mode\r\n".toByteArray(Charsets.UTF_16LE)) == "mode\n")
    val cp1251 = byteArrayOf(0x23, 0x20, 0xD2.toByte(), 0xE5.toByte(), 0xF1.toByte(), 0xF2.toByte())
    check(ExternalTextImport.decode(cp1251) == "# Тест")
    check(runCatching { ExternalTextImport.decode("mode=client\u0000end\n".encodeToByteArray()) }.isFailure)
    check(runCatching { ExternalTextImport.decode(utf8Bom + "mode".toByteArray(Charsets.UTF_16LE)) }.isFailure)
    check(runCatching { ExternalTextImport.decode("\u0001ode".toByteArray(Charsets.UTF_16LE)) }.isFailure)
    println("External text: UTF-8, BOM, CP1251, and NUL/control rejection passed")
  }
}
