package com.android.zdtd.service.ui

import androidx.compose.runtime.saveable.SaverScope
import com.android.zdtd.service.vps.VpsServiceKind

fun main() {
  val scope = SaverScope { it is String }
  fun roundTrip(page: NonRootPage): NonRootPage? =
    NonRootPageSaver.restore(checkNotNull(with(NonRootPageSaver) { scope.save(page) }))

  val stablePages = Tab.entries.map(NonRootPage::Main) + listOf(
    NonRootPage.Profile("профиль:1"),
    NonRootPage.T2s,
    NonRootPage.TgWs,
    NonRootPage.Vps,
    NonRootPage.VpsServer("server-id"),
    NonRootPage.VpsService("server-id", VpsServiceKind.XRAY),
    NonRootPage.VpsProfile("server-id", VpsServiceKind.XRAY, "profile:id"),
  )
  check(stablePages.all { roundTrip(it) == it })
  val terminal = NonRootPage.VpsTerminal("server-id")
  check(roundTrip(terminal) == terminal.parent()) { "Recreation must not reopen the SSH terminal" }
  check(NonRootPageSaver.restore(arrayListOf("vps-service", "server-id", "unknown")) == null)
  check(NonRootPageSaver.restore(arrayListOf("profile", "")) == null)
  check(NonRootPageSaver.restore(arrayListOf("vps-terminal", "server-id")) != terminal)
  check(stablePages.map { it.stateKey() }.toSet().size == stablePages.size)
  println("Non-root page: tabs, tools, VPS, invalid state and safe terminal restoration passed")
}
