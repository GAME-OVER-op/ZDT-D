package com.android.zdtd.service

internal enum class NonRootVpnSelectionIssue {
  DIRECT_PROFILE_REQUIRED,
  EMPTY_CASCADE,
  CASCADE_BACKEND_REQUIRED,
}

internal fun NonRootCascadeState.findDirectStartProfile(): NonRootCascadeProfile? =
  profiles.firstOrNull { it.id == directSelectedProfileId }

internal fun NonRootCascadeState.orderedCascadeStartProfiles(): List<NonRootCascadeProfile> {
  val enabled = profiles.filter { it.enabled }.associateBy { it.id }
  return route.mapNotNull { item ->
    if (item.type == NonRootCascadeRouteItemType.PROFILE) enabled[item.profileId] else null
  }
}

internal fun NonRootCascadeState.hasCascadeDirectFallback(): Boolean =
  backendMode == NonRootCascadeBackendMode.PRIORITY &&
    route.firstOrNull()?.type == NonRootCascadeRouteItemType.DIRECT_START

internal fun NonRootCascadeProfile.hasEnabledCascadeBackend(): Boolean =
  toolId == NonRootCascadeProfile.TOOL_OPERA_PROXY ||
    (toolId in NonRootCascadeProfile.SUPPORTED_TOOLS && servers.any { it.enabled })

internal fun NonRootCascadeState.vpnSelectionIssue(mode: NonRootWorkMode): NonRootVpnSelectionIssue? =
  when (mode) {
    NonRootWorkMode.DIRECT -> {
      // Direct selection is separate from the Cascade enable switches.
      val profile = findDirectStartProfile()
      if (profile?.directEligible == true && profile.toolId in NonRootCascadeProfile.SUPPORTED_TOOLS) null
      else NonRootVpnSelectionIssue.DIRECT_PROFILE_REQUIRED
    }
    NonRootWorkMode.CASCADE -> when {
      hasCascadeDirectFallback() || orderedCascadeStartProfiles().any { it.hasEnabledCascadeBackend() } -> null
      profiles.isEmpty() -> NonRootVpnSelectionIssue.EMPTY_CASCADE
      else -> NonRootVpnSelectionIssue.CASCADE_BACKEND_REQUIRED
    }
  }

/** Returns true only when a system consent request has been launched. */
internal inline fun <T : Any> requestNonRootVpnStart(
  checkSelection: () -> Boolean,
  prepareConsent: () -> T?,
  launchConsent: (T) -> Unit,
  startVpn: () -> Unit,
): Boolean {
  if (!checkSelection()) return false
  val consent = prepareConsent()
  if (consent != null) {
    launchConsent(consent)
    return true
  }
  startVpn()
  return false
}

internal inline fun completeNonRootVpnConsent(
  granted: Boolean,
  checkSelection: () -> Boolean,
  showNotGranted: () -> Unit,
  startVpn: () -> Unit,
) {
  if (!granted) {
    showNotGranted()
    return
  }
  if (checkSelection()) startVpn()
}

/** Main-thread gate shared by both UI entry points. A tile handoff can be accepted once. */
internal class NonRootVpnStartGate(
  private val newToken: () -> String,
  private val now: () -> Long,
) {
  private var active: String? = null
  private var tileHandoffAt: Long? = null

  fun acquire(): String? {
    expireTileHandoff()
    if (active != null) return null
    return newToken().also { active = it }
  }

  fun handOffFromTile(token: String) {
    check(active == token && tileHandoffAt == null)
    tileHandoffAt = now()
  }

  fun acceptTileHandoff(token: String): Boolean {
    expireTileHandoff()
    if (active != token || tileHandoffAt == null) return false
    tileHandoffAt = null
    return true
  }

  fun restoreConsent(token: String): Boolean {
    expireTileHandoff()
    return when (active) {
      null -> {
        active = token
        true
      }
      token -> tileHandoffAt == null
      else -> false
    }
  }

  fun release(token: String) {
    if (active != token) return
    active = null
    tileHandoffAt = null
  }

  private fun expireTileHandoff() {
    // startActivityAndCollapse has no failure callback if Android drops delivery.
    val started = tileHandoffAt ?: return
    if (now() - started >= 10_000L) active?.let(::release)
  }
}
