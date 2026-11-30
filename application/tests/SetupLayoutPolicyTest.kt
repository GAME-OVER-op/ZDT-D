package com.android.zdtd.service.ui

fun main() {
  check(!useTwoPaneSetupLayout(960f, 360f, 1f)) { "wide but short landscape should scroll in one pane" }
  check(!useTwoPaneSetupLayout(599f, 800f, 1f)) { "narrow windows should use one pane" }
  check(!useTwoPaneSetupLayout(800f, 559f, 1f)) { "use height remaining below the top bar and insets" }
  check(!useTwoPaneSetupLayout(840f, 700f, 1.3f)) { "large text should use one pane" }
  check(!useTwoPaneSetupLayout(1200f, 1000f, 2f)) { "large text still needs room on tablets" }
  check(useTwoPaneSetupLayout(600f, 560f, 1f)) { "a tablet with sufficient space keeps the dashboard" }
  check(useTwoPaneSetupLayout(840f, 700f, 1.29f))
  println("Setup layout policy: 7 window and font-scale cases passed")
}
