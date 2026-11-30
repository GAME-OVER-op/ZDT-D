package com.android.zdtd.service

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val nonRootVpnStartGate = NonRootVpnStartGate({ UUID.randomUUID().toString() }, SystemClock::elapsedRealtime)
internal const val NON_ROOT_VPN_TILE_HANDOFF = "nonroot.vpn.tile_handoff"

/** Owns the current attempt until service dispatch, rejection, or Activity destruction. */
internal class NonRootVpnActivityStart(
  private val activity: ComponentActivity,
  private val launchConsent: (Intent) -> Unit,
  private val onFinished: () -> Unit = {},
) {
  private var token: String? = null
  private var awaitingConsent = false
  private var savedConsentToken: String? = null

  fun request(tileHandoff: String? = null) {
    if (token != null) return
    val attempt = if (tileHandoff == null) nonRootVpnStartGate.acquire()
      else tileHandoff.takeIf(nonRootVpnStartGate::acceptTileHandoff)
    if (attempt == null) {
      onFinished()
      return
    }
    token = attempt
    activity.lifecycleScope.launch {
      try {
        awaitingConsent = activity.requestNonRootVpnStartFromUi(launchConsent)
      } finally {
        if (!awaitingConsent) {
          release(attempt)
          if (isActive) onFinished()
        }
      }
    }
  }

  fun onConsentResult(granted: Boolean) {
    val attempt = token?.takeIf { awaitingConsent } ?: return
    awaitingConsent = false
    activity.lifecycleScope.launch {
      try {
        activity.completeNonRootVpnConsentFromUi(granted)
      } finally {
        release(attempt)
        if (isActive) onFinished()
      }
    }
  }

  fun save(outState: Bundle) {
    savedConsentToken = token.takeIf { awaitingConsent }
    outState.putString(STATE_CONSENT_TOKEN, savedConsentToken)
  }

  fun restore(savedInstanceState: Bundle?): Boolean {
    val saved = savedInstanceState?.getString(STATE_CONSENT_TOKEN) ?: return false
    if (!nonRootVpnStartGate.restoreConsent(saved)) return false
    token = saved
    awaitingConsent = true
    return true
  }

  fun onDestroy() {
    val attempt = token ?: return
    if (!awaitingConsent || !activity.isChangingConfigurations || attempt != savedConsentToken) release(attempt)
  }

  private fun release(attempt: String) {
    nonRootVpnStartGate.release(attempt)
    token = null
  }

  private companion object {
    const val STATE_CONSENT_TOKEN = "nonroot.vpn.consent_token"
  }
}

/** Returns true if the caller is now waiting for a system consent result. */
internal suspend fun Context.requestNonRootVpnStartFromUi(
  launchConsent: (Intent) -> Unit,
  startVpn: () -> Unit = { startNonRootVpnFromUi() },
): Boolean = runCatching {
  requestNonRootVpnStart(
    checkSelection = { checkNonRootVpnSelection() },
    prepareConsent = { VpnService.prepare(this) },
    launchConsent = launchConsent,
    startVpn = startVpn,
  )
}.getOrElse {
  if (it is CancellationException) throw it
  showVpnStartMessage(R.string.tile_start_failed)
  false
}

private suspend fun Context.completeNonRootVpnConsentFromUi(granted: Boolean) {
  completeNonRootVpnConsent(
    granted = granted,
    checkSelection = { checkNonRootVpnSelection() },
    showNotGranted = { showVpnStartMessage(R.string.non_root_vpn_permission_not_granted) },
    startVpn = { startNonRootVpnFromUi() },
  )
}

internal fun Context.startNonRootVpnFromUi(): Boolean = runCatching {
  ContextCompat.startForegroundService(this, NonRootVpnService.startIntent(this))
}.onFailure { showVpnStartMessage(R.string.tile_start_failed) }.isSuccess

private suspend fun Context.checkNonRootVpnSelection(): Boolean {
  val context = applicationContext
  val issue = runCatching {
    withContext(Dispatchers.IO) {
      val mode = NonRootSettingsStore(context).getWorkMode()
      NonRootCascadeStore(context).loadForVpnSelection().vpnSelectionIssue(mode)
    }
  }.getOrElse {
    if (it is CancellationException) throw it
    showVpnStartMessage(R.string.tile_start_failed)
    return false
  }
  val message = when (issue) {
    NonRootVpnSelectionIssue.DIRECT_PROFILE_REQUIRED -> R.string.non_root_vpn_select_direct_profile
    NonRootVpnSelectionIssue.EMPTY_CASCADE -> R.string.non_root_t2s_route_empty
    NonRootVpnSelectionIssue.CASCADE_BACKEND_REQUIRED -> R.string.non_root_vpn_enable_cascade_backend
    null -> return true
  }
  showVpnStartMessage(message)
  return false
}

private fun Context.showVpnStartMessage(message: Int) {
  val text = AppLanguageSupport.localizedAppContext(this).getString(message)
  Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
