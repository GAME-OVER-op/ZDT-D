package com.android.zdtd.service.ui.t2s

fun main() {
  val now = 100_000L
  val start = now - SPEED_CHART_WINDOW_MS
  fun point(time: Long, down: Double = 10.0, up: Double = 5.0) = SpeedSample(time, down, up, 0)

  check(speedChartWindow(listOf(point(now + 1), point(now + 2)), now) == null)
  check(speedChartWindow(listOf(point(start - 2), point(start - 1)), now) == null)
  check(speedChartWindow(listOf(point(start - 1), point(now)), now) == null)

  val visible = listOf(point(start), point(now, up = 30.0))
  val window = checkNotNull(speedChartWindow(listOf(point(start - 1, down = 900.0)) + visible, now))
  check(window.samples == visible && window.maxSpeed == 30.0)
  check(speedChartWindow(listOf(point(start, 0.0, 0.0), point(now, 0.0, 0.0)), now)?.maxSpeed == 1.0)
  println("T2S chart: empty, partial, valid and zero-speed windows passed")
}
