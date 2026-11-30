package com.android.zdtd.service.ui

fun main() {
  fun fit(available: Float, body: Float = 156f, action: Float = 125f) =
    adaptiveActionFit(available, body, action, iconAction = 48f, gap = 8f)

  check(fit(289f) == AdaptiveActionFit.Label)
  check(fit(288f) == AdaptiveActionFit.Icon) { "the full label does not fit beside the field" }
  check(fit(212f) == AdaptiveActionFit.Icon)
  check(fit(211f) == AdaptiveActionFit.Stacked) { "the field or touch target would be clipped" }
  check(fit(300f, action = 180f) == AdaptiveActionFit.Icon) // Longer translation.
  check(fit(280f, body = 250f, action = 170f) == AdaptiveActionFit.Stacked) // Large font.
  check(fit(600f, body = 250f, action = 170f) == AdaptiveActionFit.Label)
  println("Adaptive action: labeled, icon-only and stacked layouts passed")
}
