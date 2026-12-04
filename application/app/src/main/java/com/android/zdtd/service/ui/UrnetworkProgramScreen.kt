package com.android.zdtd.service.ui

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.zdtd.service.R
import com.android.zdtd.service.T2sPanelActivity
import com.android.zdtd.service.ZdtdActions
import com.android.zdtd.service.api.ApiModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class UrnetworkState(
  val enabled: Boolean = false,
  val authorized: Boolean = false,
  val country: String = "",
  val region: String = "",
  val city: String = "",
  val providerId: String = "",
  val shareEnabled: Boolean = false,
  val proxyPort: Int = 19090,
  val providerPort: Int = 19091,
  val providerStatusEnabled: Boolean = false,
  val t2sPort: Int = 19092,
  val ifaceMobile: String = "auto",
  val ifaceWifi: String = "auto",
)

@Composable
fun UrnetworkSection(
  program: ApiModels.Program,
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val compact = rememberIsCompactWidth()

  fun showSnack(msg: String) {
    scope.launch { snackHost.showSnackbar(msg) }
  }

  var loading by remember { mutableStateOf(true) }
  var enabled by remember(program.enabled) { mutableStateOf(program.enabled) }

  var state by remember { mutableStateOf(UrnetworkState()) }

  fun loadState() {
    loading = true
    actions.loadJsonData("/api/programs/urnetwork/setting") { sObj ->
      actions.loadJsonData("/api/programs/urnetwork/ports") { pObj ->
        val s = sObj ?: JSONObject()
        val p = pObj ?: JSONObject()
        state = UrnetworkState(
          enabled = enabled,
          authorized = s.optBoolean("authorized", false),
          country = s.optString("country", ""),
          region = s.optString("region", ""),
          city = s.optString("city", ""),
          providerId = s.optString("provider_id", ""),
          shareEnabled = s.optBoolean("share_enabled", false),
          proxyPort = p.optInt("proxy_port", 19090),
          providerPort = p.optInt("provider_port", 19091),
          providerStatusEnabled = p.optBoolean("provider_status_enabled", false),
          t2sPort = p.optInt("t2s_port", 19092),
          ifaceMobile = p.optString("iface_mobile", "auto"),
          ifaceWifi = p.optString("iface_wifi", "auto"),
        )
        loading = false
      }
    }
  }

  LaunchedEffect(Unit) { loadState() }

  var tab by rememberSaveable { mutableStateOf(0) }
  val labels = listOf(
    stringResource(R.string.urnetwork_tab_login),
    stringResource(R.string.urnetwork_tab_settings),
    stringResource(R.string.tab_apps),
    stringResource(R.string.tab_logs),
  )

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    EnabledCard(
      title = stringResource(R.string.enabled_card_program_title),
      checked = enabled,
      onCheckedChange = { next ->
        actions.setProgramEnabled("urnetwork", next) { ok ->
          if (ok) {
            enabled = next
            if (next && !state.authorized) showSnack(context.getString(R.string.urnetwork_login_required))
          } else {
            showSnack(context.getString(R.string.toggle_failed))
          }
        }
      },
    )

    // Tab selector
    Card(
      shape = RoundedCornerShape(12.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        labels.forEachIndexed { idx, label ->
          FilterChip(
            selected = tab == idx,
            onClick = { tab = idx },
            label = { Text(label) },
            modifier = Modifier.weight(1f),
          )
        }
      }
    }

    when (tab) {
      0 -> UrnetworkLoginTab(state = state, actions = actions, snackHost = snackHost, onStateUpdated = { state = it })
      1 -> UrnetworkSettingsTab(state = state, actions = actions, snackHost = snackHost, onStateUpdated = { state = it })
      2 -> UrnetworkAppsTab(program = program, programs = programs, actions = actions, snackHost = snackHost)
      3 -> UrnetworkLogsTab(actions = actions)
    }
  }
}

@Composable
private fun UrnetworkLoginTab(
  state: UrnetworkState,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
  onStateUpdated: (UrnetworkState) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var emailText by remember { mutableStateOf("") }
  var codeText by remember { mutableStateOf("") }
  var sendingCode by remember { mutableStateOf(false) }
  var verifyingCode by remember { mutableStateOf(false) }
  var codeSent by remember { mutableStateOf(false) }

  fun showSnack(msg: String) {
    scope.launch { snackHost.showSnackbar(msg) }
  }

  Card(
    shape = RoundedCornerShape(12.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = stringResource(R.string.urnetwork_login_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = stringResource(R.string.urnetwork_login_desc),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      if (state.authorized) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = stringResource(R.string.urnetwork_logged_in),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
              )
              Text(
                text = stringResource(R.string.urnetwork_jwt_set),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        OutlinedTextField(
          value = emailText,
          onValueChange = { emailText = it },
          label = { Text(stringResource(R.string.urnetwork_email_label)) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
          modifier = Modifier.fillMaxWidth(),
        )

        Button(
          onClick = {
            sendingCode = true
            val payload = JSONObject().put("email", emailText.trim())
            actions.postJsonData("/api/programs/urnetwork/auth/send-code", payload) { ok ->
              sendingCode = false
              if (ok) {
                codeSent = true
                showSnack(context.getString(R.string.urnetwork_code_sent))
              } else {
                showSnack(context.getString(R.string.urnetwork_send_code_failed))
              }
            }
          },
          enabled = !sendingCode && emailText.trim().isNotEmpty(),
          modifier = Modifier.fillMaxWidth(),
        ) {
          if (sendingCode) {
            CircularProgressIndicator(
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
          } else {
            Text(stringResource(R.string.urnetwork_send_code_button))
          }
        }

        if (codeSent) {
          OutlinedTextField(
            value = codeText,
            onValueChange = { codeText = it },
            label = { Text(stringResource(R.string.urnetwork_code_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
          )

          Button(
            onClick = {
              verifyingCode = true
              val payload = JSONObject().put("email", emailText.trim()).put("code", codeText.trim())
              actions.postJsonData("/api/programs/urnetwork/auth/verify-code", payload) { ok ->
                verifyingCode = false
                if (ok) {
                  onStateUpdated(state.copy(authorized = true))
                  emailText = ""
                  codeText = ""
                  codeSent = false
                  showSnack(context.getString(R.string.urnetwork_login_success))
                } else {
                  showSnack(context.getString(R.string.urnetwork_verify_failed))
                }
              }
            },
            enabled = !verifyingCode && codeText.trim().isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
          ) {
            if (verifyingCode) {
              CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
            } else {
              Text(stringResource(R.string.urnetwork_verify_button))
            }
          }
        }
      }
    }
  }
}

@Composable
private fun UrnetworkSettingsTab(
  state: UrnetworkState,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
  onStateUpdated: (UrnetworkState) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var countryText by rememberSaveable(state.country) { mutableStateOf(state.country) }
  var regionText by rememberSaveable(state.region) { mutableStateOf(state.region) }
  var cityText by rememberSaveable(state.city) { mutableStateOf(state.city) }
  var providerIdText by rememberSaveable(state.providerId) { mutableStateOf(state.providerId) }
  var shareEnabled by rememberSaveable(state.shareEnabled) { mutableStateOf(state.shareEnabled) }

  var proxyPortText by rememberSaveable(state.proxyPort) { mutableStateOf(state.proxyPort.toString()) }
  var providerPortText by rememberSaveable(state.providerPort) { mutableStateOf(state.providerPort.toString()) }
  var providerStatusEnabled by rememberSaveable(state.providerStatusEnabled) { mutableStateOf(state.providerStatusEnabled) }
  var t2sPortText by rememberSaveable(state.t2sPort) { mutableStateOf(state.t2sPort.toString()) }
  var ifaceMobileText by rememberSaveable(state.ifaceMobile) { mutableStateOf(state.ifaceMobile) }
  var ifaceWifiText by rememberSaveable(state.ifaceWifi) { mutableStateOf(state.ifaceWifi) }

  fun showSnack(msg: String) {
    scope.launch { snackHost.showSnackbar(msg) }
  }

  fun saveSetting() {
    val payload = JSONObject()
      .put("country", countryText.trim())
      .put("region", regionText.trim())
      .put("city", cityText.trim())
      .put("provider_id", providerIdText.trim())
      .put("share_enabled", shareEnabled)
    actions.saveJsonData("/api/programs/urnetwork/setting", payload) { ok ->
      if (ok) {
        onStateUpdated(
          state.copy(
            country = countryText.trim(),
            region = regionText.trim(),
            city = cityText.trim(),
            providerId = providerIdText.trim(),
            shareEnabled = shareEnabled,
          )
        )
        showSnack(context.getString(R.string.saved))
      } else {
        showSnack(context.getString(R.string.save_failed))
      }
    }
  }

  fun savePorts() {
    val parsedProxy = proxyPortText.trim().toIntOrNull()
    val parsedT2s = t2sPortText.trim().toIntOrNull()
    val parsedStatus = if (providerStatusEnabled) providerPortText.trim().toIntOrNull() else state.providerPort
    if (parsedProxy == null || parsedProxy !in 1..65535 || parsedT2s == null || parsedT2s !in 1..65535 ||
      parsedStatus == null || (providerStatusEnabled && (parsedStatus !in 1024..65535 || parsedStatus == parsedProxy || parsedStatus == parsedT2s))
    ) {
      showSnack(context.getString(R.string.invalid_port))
      return
    }
    val payload = JSONObject()
      .put("proxy_port", parsedProxy)
      .put("provider_port", parsedStatus)
      .put("provider_status_enabled", providerStatusEnabled)
      .put("t2s_port", parsedT2s)
      .put("iface_mobile", ifaceMobileText.trim())
      .put("iface_wifi", ifaceWifiText.trim())
    actions.saveJsonData("/api/programs/urnetwork/ports", payload) { ok ->
      if (ok) {
        onStateUpdated(
          state.copy(
            proxyPort = parsedProxy,
            providerPort = parsedStatus,
            providerStatusEnabled = providerStatusEnabled,
            t2sPort = parsedT2s,
            ifaceMobile = ifaceMobileText.trim(),
            ifaceWifi = ifaceWifiText.trim(),
          )
        )
        showSnack(context.getString(R.string.saved))
      } else {
        showSnack(context.getString(R.string.save_failed))
      }
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Card(
      shape = RoundedCornerShape(12.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.urnetwork_location_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
          value = countryText,
          onValueChange = { countryText = it },
          label = { Text(stringResource(R.string.urnetwork_country_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = regionText,
          onValueChange = { regionText = it },
          label = { Text(stringResource(R.string.urnetwork_region_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = cityText,
          onValueChange = { cityText = it },
          label = { Text(stringResource(R.string.urnetwork_city_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = providerIdText,
          onValueChange = { providerIdText = it },
          label = { Text(stringResource(R.string.urnetwork_provider_id_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Button(
          onClick = { saveSetting() },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(stringResource(R.string.common_save))
        }
      }
    }

    Card(
      shape = RoundedCornerShape(12.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.urnetwork_share_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(stringResource(R.string.urnetwork_share_enabled_label))
          Switch(checked = shareEnabled, onCheckedChange = { shareEnabled = it })
        }
        Button(
          onClick = { saveSetting() },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(stringResource(R.string.common_save))
        }
      }
    }

    Card(
      shape = RoundedCornerShape(12.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.urnetwork_ports_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
          value = proxyPortText,
          onValueChange = { proxyPortText = it },
          label = { Text(stringResource(R.string.urnetwork_proxy_port_label)) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = t2sPortText,
          onValueChange = { t2sPortText = it },
          label = { Text(stringResource(R.string.urnetwork_t2s_port_label)) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          modifier = Modifier.fillMaxWidth(),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(stringResource(R.string.urnetwork_provider_status_enabled))
          Switch(checked = providerStatusEnabled, onCheckedChange = { providerStatusEnabled = it })
        }
        if (providerStatusEnabled) {
          OutlinedTextField(
            value = providerPortText,
            onValueChange = { providerPortText = it },
            label = { Text(stringResource(R.string.urnetwork_provider_status_port)) },
            supportingText = { Text(stringResource(R.string.urnetwork_provider_status_hint)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
          )
        }
        OutlinedTextField(
          value = ifaceMobileText,
          onValueChange = { ifaceMobileText = it },
          label = { Text(stringResource(R.string.urnetwork_iface_mobile_label)) },
          placeholder = { Text("auto") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = ifaceWifiText,
          onValueChange = { ifaceWifiText = it },
          label = { Text(stringResource(R.string.urnetwork_iface_wifi_label)) },
          placeholder = { Text("auto") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Button(
          onClick = { savePorts() },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(stringResource(R.string.common_save))
        }
      }
    }
  }
}

@Composable
private fun UrnetworkAppsTab(
  program: ApiModels.Program,
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
) {
  val context = LocalContext.current
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    // t2s panel button
    Card(
      shape = RoundedCornerShape(12.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.app_picker_t2s_panel_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = stringResource(R.string.app_picker_t2s_panel_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        FilledTonalButton(
          onClick = {
            context.startActivity(
              Intent(context, T2sPanelActivity::class.java)
                .putExtra(T2sPanelActivity.EXTRA_SCOPE, "program/urnetwork")
                .putExtra(T2sPanelActivity.EXTRA_TITLE, "urnetwork")
            )
          },
        ) {
          Text(stringResource(R.string.action_open))
        }
      }
    }

    NfqwsAppListsSection(
      pfx = "/api/programs/urnetwork",
      actions = actions,
      snackHost = snackHost,
      programs = programs,
    )
  }
}

@Composable
private fun UrnetworkLogsTab(actions: ZdtdActions) {
  Card(
    shape = RoundedCornerShape(12.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = stringResource(R.string.tab_logs),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text("/data/adb/modules/ZDT-D/working_folder/urnetwork/log/proxy-socks.log", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.70f))
      Text("/data/adb/modules/ZDT-D/working_folder/urnetwork/log/provider.log", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.70f))
      Text("/data/adb/modules/ZDT-D/working_folder/urnetwork/log/t2s.log", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.70f))
    }
  }
}
