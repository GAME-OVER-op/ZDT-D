package com.android.zdtd.service.ui

internal fun useSideControlLayout(width: Float, height: Float, fontScale: Float, television: Boolean): Boolean =
  // At 420 dp the 70%-height rail has room for four 58 dp items and its padding.
  // Handheld windows with large text use the single-column layout sooner.
  width >= 640f && width > height && height >= 420f && (television || fontScale <= 1.3f)

internal const val ROOT_QUICK_ACTION_SIZE_DP = 48
internal const val ROOT_QUICK_ACTION_SPACING_DP = 2
internal const val ROOT_QUICK_ACTION_PADDING_DP = 8

internal fun rootLandscapeQuickActionsWidth(chatFallback: Boolean, remote: Boolean): Int {
  val actions = 3 + (if (chatFallback) 1 else 0) + (if (remote) 1 else 0)
  return actions * ROOT_QUICK_ACTION_SIZE_DP + (actions - 1) * ROOT_QUICK_ACTION_SPACING_DP +
    2 * ROOT_QUICK_ACTION_PADDING_DP
}
