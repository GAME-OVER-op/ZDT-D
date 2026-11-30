package com.android.zdtd.service

import android.app.Activity
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Transparent one-shot activity used only when Android still needs VPN consent.
 * It never shows the ZDT-D UI; it starts the non-root VPN only after consent
 * and a fresh selection check, then finishes.
 */
class NonRootVpnPermissionActivity : AppCompatActivity() {
  private val vpnStart: NonRootVpnActivityStart by lazy {
    NonRootVpnActivityStart(
      this,
      launchConsent = { vpnPermissionLauncher.launch(it) },
      onFinished = ::finishWithoutTransition,
    )
  }
  private val vpnPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) { result ->
    vpnStart.onConsentResult(result.resultCode == Activity.RESULT_OK)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    if (vpnStart.restore(savedInstanceState)) return
    val handoff = if (savedInstanceState == null) intent.getStringExtra(NON_ROOT_VPN_TILE_HANDOFF) else null
    if (handoff != null) vpnStart.request(handoff) else finishWithoutTransition()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    vpnStart.save(outState)
    super.onSaveInstanceState(outState)
  }

  override fun onDestroy() {
    vpnStart.onDestroy()
    super.onDestroy()
  }

  private fun finishWithoutTransition() {
    finish()
    @Suppress("DEPRECATION")
    overridePendingTransition(0, 0)
  }
}
