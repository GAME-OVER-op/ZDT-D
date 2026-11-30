package com.android.zdtd.service.ui

fun main() {
  check(!useSideControlLayout(320f, 640f, 1f, false))
  check(!useSideControlLayout(639f, 440f, 1f, false))
  check(!useSideControlLayout(640f, 320f, 1f, false)) { "The navigation rail cannot fit in the short window" }
  check(!useSideControlLayout(840f, 419f, 1f, false))
  check(useSideControlLayout(840f, 420f, 1f, false))
  check(!useSideControlLayout(840f, 440f, 2f, false)) { "A large font needs the scrollable layout" }
  check(useSideControlLayout(960f, 540f, 2f, true))
  check(!useSideControlLayout(960f, 320f, 1f, true))
  check(rootLandscapeQuickActionsWidth(remote = false) == 164) {
    "Three named 48 dp actions, their spacing, and card padding must fit without entering the page title"
  }
  check(rootLandscapeQuickActionsWidth(remote = true) == 214)
  println("Navigation: portrait, short landscape, large font and TV policy passed")
}
