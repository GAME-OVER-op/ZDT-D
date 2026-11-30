package com.android.zdtd.service

private val server = NonRootBackendServer(id = "server", name = "Server", port = 10000)
private val opera = NonRootCascadeProfile(id = "opera", name = "Opera", port = 10001, byedpiPort = 10002)
private val singBox = NonRootCascadeProfile(
  id = "sing-box",
  name = "sing-box",
  toolId = NonRootCascadeProfile.TOOL_SING_BOX,
  port = server.port,
  byedpiPort = 0,
  servers = listOf(server),
)
private val directStart = NonRootCascadeRouteItem(NonRootCascadeRouteItemType.DIRECT_START)
private val directBlock = NonRootCascadeRouteItem(NonRootCascadeRouteItemType.DIRECT_BLOCK)

private fun selectionRules() {
  val direct = NonRootWorkMode.DIRECT
  val cascade = NonRootWorkMode.CASCADE
  val directRequired = NonRootVpnSelectionIssue.DIRECT_PROFILE_REQUIRED
  val cascadeRequired = NonRootVpnSelectionIssue.CASCADE_BACKEND_REQUIRED
  val empty = NonRootCascadeState()
  val directOpera = empty.copy(profiles = listOf(opera.copy(enabled = false)), directSelectedProfileId = opera.id)
  check(empty.vpnSelectionIssue(direct) == directRequired)
  check(directOpera.copy(directSelectedProfileId = "deleted").vpnSelectionIssue(direct) == directRequired)
  check(directOpera.vpnSelectionIssue(direct) == null) // Legacy Direct profile is disabled in Cascade.
  val routed = empty.copy(
    profiles = listOf(singBox),
    directSelectedProfileId = singBox.id,
    route = listOf(NonRootCascadeRouteItem(NonRootCascadeRouteItemType.PROFILE, singBox.id)),
  )
  fun withServers(vararg servers: NonRootBackendServer) = routed.copy(profiles = listOf(singBox.copy(servers = servers.toList())))
  check(withServers().vpnSelectionIssue(direct) == directRequired)
  check(withServers(server, server.copy(id = "other")).vpnSelectionIssue(direct) == directRequired)
  check(withServers(server.copy(enabled = false)).vpnSelectionIssue(direct) == null)

  check(empty.vpnSelectionIssue(cascade) == NonRootVpnSelectionIssue.EMPTY_CASCADE)
  check(routed.vpnSelectionIssue(cascade) == null)
  check(routed.copy(route = emptyList()).vpnSelectionIssue(cascade) == cascadeRequired)
  check(routed.copy(profiles = listOf(singBox.copy(enabled = false))).vpnSelectionIssue(cascade) == cascadeRequired)
  check(withServers().vpnSelectionIssue(cascade) == cascadeRequired)
  check(withServers(server.copy(enabled = false)).vpnSelectionIssue(cascade) == cascadeRequired)
  val routedOpera = empty.copy(
    profiles = listOf(opera),
    route = listOf(NonRootCascadeRouteItem(NonRootCascadeRouteItemType.PROFILE, opera.id)),
  )
  check(routedOpera.vpnSelectionIssue(cascade) == null)
  val mixed = empty.copy(
    profiles = listOf(opera, singBox),
    route = routed.route + NonRootCascadeRouteItem(NonRootCascadeRouteItemType.GROUP) + routedOpera.route,
  )
  check(mixed.orderedCascadeStartProfiles() == listOf(singBox, opera))

  val priority = empty.copy(backendMode = NonRootCascadeBackendMode.PRIORITY)
  check(priority.copy(route = listOf(directStart)).vpnSelectionIssue(cascade) == null)
  check(priority.copy(route = listOf(directBlock)).vpnSelectionIssue(cascade) == NonRootVpnSelectionIssue.EMPTY_CASCADE)
  check(priority.copy(route = routed.route + directStart).vpnSelectionIssue(cascade) == NonRootVpnSelectionIssue.EMPTY_CASCADE)
  check(empty.copy(route = listOf(directStart)).vpnSelectionIssue(cascade) == NonRootVpnSelectionIssue.EMPTY_CASCADE)
}

private fun requestChecksBeforeConsent() {
  val actions = mutableListOf<String>()
  fun request(valid: Boolean, consent: String?) = requestNonRootVpnStart(
    checkSelection = { actions += "selection"; valid },
    prepareConsent = { actions += "prepare"; consent },
    launchConsent = { actions += it },
    startVpn = { actions += "start" },
  )
  check(!request(valid = false, consent = "prompt") && actions == listOf("selection")) {
    "Missing selection must not prepare, prompt, or start: $actions"
  }
  actions.clear()
  check(!request(valid = false, consent = null) && actions == listOf("selection"))
  actions.clear()
  check(request(valid = true, consent = "prompt") && actions == listOf("selection", "prepare", "prompt"))
  actions.clear()
  check(!request(valid = true, consent = null) && actions == listOf("selection", "prepare", "start"))
}

private fun denialIsVisibleAndNeverStarts() {
  val actions = mutableListOf<String>()
  completeNonRootVpnConsent(
    granted = false,
    checkSelection = { actions += "selection"; true },
    showNotGranted = { actions += "denied" },
    startVpn = { actions += "start" },
  )
  check(actions == listOf("denied")) { "Cancel/deny must only show feedback: $actions" }
}

private fun grantChecksCurrentSelection() {
  val actions = mutableListOf<String>()
  fun grant(valid: Boolean) = completeNonRootVpnConsent(
    granted = true,
    checkSelection = { actions += "selection"; valid },
    showNotGranted = { actions += "denied" },
    startVpn = { actions += "start" },
  )
  grant(valid = false)
  check(actions == listOf("selection")) { "Grant cannot start an unusable selection: $actions" }
  actions.clear()
  grant(valid = true)
  check(actions == listOf("selection", "start"))
}

private fun onlyOnePendingLaunch() {
  var time = 100L
  var attemptCount = 0
  val gate = NonRootVpnStartGate(newToken = { "attempt-${++attemptCount}" }, now = { time })
  val fromApp = checkNotNull(gate.acquire())
  check(gate.acquire() == null) { "A pending preflight must exclude another launch" }
  check(!gate.restoreConsent("other"))
  check(gate.restoreConsent(fromApp)) // Recreated Activity keeps the consent slot.
  check(gate.acquire() == null) { "Recreation must not reopen the launch slot" }
  gate.release(fromApp)

  val fromTile = checkNotNull(gate.acquire())
  gate.handOffFromTile(fromTile)
  check(!gate.acceptTileHandoff("other"))
  check(gate.acquire() == null) { "The launch slot must stay busy during tile delivery" }
  check(gate.acceptTileHandoff(fromTile))
  check(!gate.acceptTileHandoff(fromTile))
  time += 20_000L
  check(gate.acquire() == null) { "Only an unaccepted tile handoff may expire" }
  gate.release(fromTile)

  val lostTileDelivery = checkNotNull(gate.acquire())
  gate.handOffFromTile(lostTileDelivery)
  time += 20_000L
  checkNotNull(gate.acquire())
  check(!gate.acceptTileHandoff(lostTileDelivery))
  gate.release(lostTileDelivery)
  check(gate.acquire() == null) { "A stale handoff must not release the current attempt" }

  val afterProcessRecreation = NonRootVpnStartGate(newToken = { "new" }, now = { time })
  check(afterProcessRecreation.restoreConsent(fromApp))
  check(afterProcessRecreation.acquire() == null)
  afterProcessRecreation.release(fromApp)
  check(afterProcessRecreation.acquire() == "new")
}

fun main(args: Array<String>) {
  val cases = mapOf(
    "selection" to ::selectionRules,
    "before-consent" to ::requestChecksBeforeConsent,
    "denied" to ::denialIsVisibleAndNeverStarts,
    "granted" to ::grantChecksCurrentSelection,
    "launch-gate" to ::onlyOnePendingLaunch,
  )
  for ((name, test) in cases) {
    if (args.isEmpty() || name in args) {
      test()
      println("PASS $name")
    }
  }
}
