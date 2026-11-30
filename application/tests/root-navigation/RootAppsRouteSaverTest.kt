package com.android.zdtd.service.ui

import androidx.compose.runtime.saveable.SaverScope

// JVM host check; compile with the root UI and the Compose saveable runtime.
fun main() {
  val saverScope = SaverScope { it is String }
  fun save(route: AppsRoute): Any = checkNotNull(with(RootAppsRouteSaver) { saverScope.save(route) })

  val routes = listOf(
    AppsRoute.List,
    AppsRoute.AnalysisTools,
    AppsRoute.OptionalTools,
    AppsRoute.VpsServers,
    AppsRoute.VpsServer("server-id"),
    AppsRoute.VpsService("server-id", "service-id"),
    AppsRoute.VpsProfile("server-id", "service-id", "profile:id"),
    AppsRoute.ConstructionStudio,
    AppsRoute.DpiDetector,
    AppsRoute.NfqwsTester,
    AppsRoute.Subscriptions,
    AppsRoute.Program("program-id"),
    AppsRoute.Profile("program-id", "имя:профиля"),
  )
  for (route in routes) {
    check(RootAppsRouteSaver.restore(save(route)) == route) { "Round trip failed for $route" }
  }

  // The terminal opens a connection as soon as it is composed. Only restore its parent.
  check(RootAppsRouteSaver.restore(save(AppsRoute.VpsTerminal("server-id"))) == AppsRoute.VpsServer("server-id"))
  check(RootAppsRouteSaver.restore(listOf("vps-terminal", "server-id")) == null)

  val malformed = listOf(
    emptyList(),
    listOf("unknown"),
    listOf("list", "extra"),
    listOf("program"),
    listOf("program", "  "),
    listOf("vps-profile", "server-id", "service-id"),
  )
  for (value in malformed) {
    check(RootAppsRouteSaver.restore(value) == null) { "Restored invalid navigation state: $value" }
  }

  println("Root Apps route save/restore checks passed")
}
