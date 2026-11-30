package com.android.zdtd.service.ui

internal fun useTwoPaneSetupLayout(
  availableWidthDp: Float,
  availableHeightDp: Float,
  fontScale: Float,
): Boolean = availableWidthDp >= 600f && availableHeightDp >= 560f && fontScale < 1.3f
