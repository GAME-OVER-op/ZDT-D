package com.android.zdtd.service.ui

internal fun useSideControlLayout(width: Float, height: Float, fontScale: Float, television: Boolean): Boolean =
  // At 420 dp the 70%-height rail has room for four 58 dp items and its padding.
  // Handheld windows with large text use the single-column layout sooner.
  width >= 640f && width > height && height >= 420f && (television || fontScale <= 1.3f)
