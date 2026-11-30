package com.android.zdtd.service.ui.t2s

import kotlin.math.max

internal const val SPEED_CHART_WINDOW_MS = 45_000L

internal data class SpeedSample(val timeMs: Long, val downBps: Double, val upBps: Double, val active: Int)

internal data class SpeedChartWindow(val samples: List<SpeedSample>, val maxSpeed: Double)

internal fun speedChartWindow(samples: List<SpeedSample>, nowMs: Long): SpeedChartWindow? {
  val visible = samples.filter { it.timeMs in (nowMs - SPEED_CHART_WINDOW_MS)..nowMs }
  if (visible.size < 2) return null
  return SpeedChartWindow(visible, max(1.0, visible.maxOf { max(it.downBps, it.upBps) }))
}
