package com.android.zdtd.service.ui

internal enum class AdaptiveActionFit { Label, Icon, Stacked }

internal fun adaptiveActionFit(
  available: Float,
  body: Float,
  labeledAction: Float,
  iconAction: Float,
  gap: Float,
): AdaptiveActionFit = when {
  available >= body + labeledAction + gap -> AdaptiveActionFit.Label
  available >= body + iconAction + gap -> AdaptiveActionFit.Icon
  else -> AdaptiveActionFit.Stacked
}
