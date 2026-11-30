package com.android.zdtd.service.ui.t2s

fun main() {
  for (input in listOf("", " ", "1..2", "1,2.3", "-1", "+1", "1e3", "NaN", "Infinity", ".", "٩".repeat(400), "0." + "0".repeat(400) + "1")) {
    check(parseDownloadLimit(input) == null) { "Invalid input must not set a limit: ${input.take(20)}" }
  }
  for ((input, limit) in listOf("0" to 0.0, "0,00" to 0.0, "1.5" to 1.5, " 1,5 " to 1.5, ".5" to 0.5, "١٫٥" to 1.5)) {
    check(parseDownloadLimit(input) == limit) { "Expected $limit for $input" }
  }
  println("T2S limit: invalid input, explicit zero and localized decimals passed")
}
