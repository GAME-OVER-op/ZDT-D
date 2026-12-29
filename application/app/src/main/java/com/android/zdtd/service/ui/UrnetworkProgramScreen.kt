package com.android.zdtd.service.ui

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.android.zdtd.service.R
import com.android.zdtd.service.T2sPanelActivity
import com.android.zdtd.service.ZdtdActions
import com.android.zdtd.service.api.ApiModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private const val URNETWORK_API = "/api/programs/urnetwork"
private const val URNETWORK_AUTOSAVE_DELAY_MS = 1500L

private val UrBlue = Color(0xFF2A60FF)
private val UrGreen = Color(0xFF31D70B)

private suspend fun isUrWebPanelPortOpen(port: Int): Boolean = withContext(Dispatchers.IO) {
  runCatching {
    Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", port), 850) }
    true
  }.getOrDefault(false)
}

private enum class UrTab { CONNECT, APPS, SETTINGS }

private data class UrSettings(
  val authorized: Boolean,
  val country: String,
  val region: String,
  val city: String,
  val providerId: String,
  val shareEnabled: Boolean,
  val maxMemory: String,
  val allowRegistration: Boolean,
  val noPortMapping: Boolean,
  val routeMode: String,
  val tun: String,
  val dns: List<String>,
  val apiProxy: String,
  private val providerAddr: String,
) {
  constructor(json: JSONObject) : this(
    authorized = json.optBoolean("authorized"),
    country = json.optString("country"),
    region = json.optString("region"),
    city = json.optString("city"),
    providerId = json.optString("provider_id"),
    shareEnabled = json.optBoolean("share_enabled"),
    maxMemory = json.optString("max_memory", "512mib").ifBlank { "512mib" },
    allowRegistration = if (json.has("allow_client_registration")) {
      json.optBoolean("allow_client_registration")
    } else {
      true
    },
    noPortMapping = json.optBoolean("no_port_mapping"),
    routeMode = json.optString("route_mode", "t2s").ifBlank { "t2s" },
    tun = json.optString("tun", "urtun0").ifBlank { "urtun0" },
    dns = parseUrDns(json),
    apiProxy = json.optString("api_proxy"),
    providerAddr = json.optString("provider_addr"),
  )

  fun payload(): JSONObject = JSONObject()
    .put("country", country)
    .put("region", region)
    .put("city", city)
    .put("provider_id", providerId)
    .put("share_enabled", shareEnabled)
    .put("max_memory", maxMemory.trim().ifBlank { "512mib" })
    .put("allow_client_registration", allowRegistration)
    .put("no_port_mapping", noPortMapping)
    .put("route_mode", if (routeMode == "tun2socks") "tun2socks" else "t2s")
    .put("tun", tun.trim().ifBlank { "urtun0" })
    .put("dns", JSONArray(dns))
    .put("api_proxy", apiProxy.trim())
    .put("provider_addr", providerAddr)
}

private data class UrDevice(
  val clientId: String,
  val description: String,
  val deviceSpec: String,
  val authTime: String,
  val active: Boolean,
)

private fun parseUrDevices(array: org.json.JSONArray?): List<UrDevice> {
  if (array == null) return emptyList()
  return (0 until array.length()).mapNotNull { index ->
    val row = array.optJSONObject(index) ?: return@mapNotNull null
    val id = row.optString("client_id").trim()
    if (id.isBlank()) {
      null
    } else {
      UrDevice(
        clientId = id,
        description = row.optString("description").trim(),
        deviceSpec = row.optString("device_spec").trim(),
        authTime = row.optString("auth_time").trim(),
        active = row.optBoolean("active", false),
      )
    }
  }
}

private data class UrLocation(
  val id: String,
  val name: String,
  val countryCode: String,
  val providerCount: Int,
  val type: String,
)

private data class UrProvider(
  val id: String,
  val speed: Int = 0,
  val tier: Int = 0,
  val country: String = "",
)

private fun parseUrProviders(array: org.json.JSONArray?): List<UrProvider> {
  if (array == null) return emptyList()
  return (0 until array.length()).mapNotNull { index ->
    val row = array.optJSONObject(index) ?: return@mapNotNull null
    val id = row.optString("id").trim().ifBlank { row.optString("client_id").trim() }
    if (id.isBlank()) {
      null
    } else {
      UrProvider(
        id = id,
        speed = row.optInt("speed", 0),
        tier = row.optInt("tier", 0),
        country = row.optString("country").trim(),
      )
    }
  }.distinctBy { it.id }
}

private fun parseUrDns(json: JSONObject): List<String> {
  val out = mutableListOf<String>()
  json.optJSONArray("dns")?.let { array ->
    for (i in 0 until array.length()) {
      array.optString(i).trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
    }
  }
  if (out.isEmpty()) {
    json.optString("dns").trim().takeIf { it.isNotEmpty() }?.let { value ->
      out.addAll(value.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() })
    }
  }
  return out.ifEmpty { listOf("8.8.8.8") }
}

private class UrSignInForm {
  var email by mutableStateOf("")
  var sentTo by mutableStateOf<String?>(null)
  var code by mutableStateOf("")
  var busy by mutableStateOf(false)
}

@Composable
internal fun UrnetworkSection(
  program: ApiModels.Program,
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var tab by rememberSaveable { mutableStateOf(UrTab.CONNECT.ordinal) }
  var enabled by remember(program.enabled) { mutableStateOf(program.enabled) }
  var toggling by remember { mutableStateOf(false) }
  var settings by remember { mutableStateOf<UrSettings?>(null) }
  var ports by remember { mutableStateOf<JSONObject?>(null) }
  var statusCount by remember { mutableStateOf(0) }
  var account by remember { mutableStateOf<JSONObject?>(null) }
  var loadingSettings by remember { mutableStateOf(true) }
  var loadingPorts by remember { mutableStateOf(true) }
  var savingSettings by remember { mutableStateOf(false) }
  var savingPorts by remember { mutableStateOf(false) }
  var webPanelChecking by remember { mutableStateOf(false) }
  var locations by remember { mutableStateOf(emptyList<UrLocation>()) }
  var locationSeq by remember { mutableStateOf(0) }
  var locationsLoading by remember { mutableStateOf(false) }
  var locationsError by remember { mutableStateOf<String?>(null) }
  var providers by remember { mutableStateOf(emptyList<UrProvider>()) }
  var providersError by remember { mutableStateOf<String?>(null) }
  var providerSeq by remember { mutableStateOf(0) }
  var expandedLocation by rememberSaveable { mutableStateOf<String?>(null) }
  var exitPickerShown by rememberSaveable { mutableStateOf(false) }
  var clientLimit by remember { mutableStateOf(false) }
  var devices by remember { mutableStateOf<List<UrDevice>?>(null) }
  var devicesLoading by remember { mutableStateOf(false) }
  var failedPolls by remember { mutableStateOf(0) }
  val signIn = remember { UrSignInForm() }

  fun notify(messageRes: Int) {
    scope.launch { snackHost.showSnackbar(context.getString(messageRes)) }
  }

  fun loadSettings() {
    loadingSettings = true
    actions.loadJsonData("$URNETWORK_API/setting") { obj ->
      settings = obj?.takeIf { it.optBoolean("ok") }?.let(::UrSettings)
      loadingSettings = false
    }
  }

  fun loadPorts() {
    loadingPorts = true
    actions.loadJsonData("$URNETWORK_API/ports") { obj ->
      ports = obj?.takeIf { it.optBoolean("ok") }
      loadingPorts = false
    }
  }

  fun loadStatus() {
    actions.loadJsonData("/api/status") { obj ->
      val report = obj
      val proxyCount = report?.optInt("urnetwork_proxy_count", 0) ?: 0
      statusCount = report?.optJSONObject("urnetwork")?.optInt("count", 0) ?: 0
      clientLimit = report?.optBoolean("urnetwork_client_limit", false) ?: false
      val expectingConnection = enabled && settings?.authorized == true
      failedPolls = if (expectingConnection && proxyCount == 0) (failedPolls + 1).coerceAtMost(30) else 0
    }
  }

  fun notifyText(message: String) {
    scope.launch { snackHost.showSnackbar(message) }
  }

  fun loadDevices() {
    devicesLoading = true
    actions.loadJsonData("$URNETWORK_API/devices") { obj ->
      devices = parseUrDevices(obj?.optJSONArray("devices"))
      devicesLoading = false
    }
  }

  fun removeDevice(device: UrDevice) {
    actions.postJsonResult(
      "$URNETWORK_API/devices/remove",
      JSONObject().put("client_id", device.clientId),
    ) { obj ->
      if (obj?.optBoolean("ok") == true) {
        devices = devices?.filter { it.clientId != device.clientId }
        notifyText(context.getString(R.string.urnetwork_devices_removed))
      } else {
        notifyText(obj?.optString("error").orEmpty().ifBlank { context.getString(R.string.save_failed) })
      }
    }
  }

  fun loadAccount() {
    actions.loadJsonData("$URNETWORK_API/account") { obj ->
      account = obj?.takeIf { it.optBoolean("ok") }
    }
  }

  fun loadLocations(search: String? = null) {
    val seq = ++locationSeq
    locationsLoading = true
    locationsError = null
    // Decorative dots on the connect globe read the location list; the exit
    // picker reads the same list with its own error/retry state.
    val handle = { obj: JSONObject? ->
      if (seq == locationSeq) {
        if (obj?.optBoolean("ok") == true) {
          locations = parseUrLocations(obj.optJSONArray("locations"))
        } else {
          locationsError = obj?.optString("error").orEmpty().ifBlank {
            context.getString(R.string.urnetwork_picker_error, "")
          }
        }
        locationsLoading = false
      }
    }
    if (search.isNullOrBlank()) {
      actions.loadJsonData("$URNETWORK_API/locations", handle)
    } else {
      actions.postJsonResult(
        "$URNETWORK_API/locations/search",
        JSONObject().put("query", search.trim()),
        handle,
      )
    }
  }

  fun loadProviders(locationId: String) {
    val seq = ++providerSeq
    providers = emptyList()
    providersError = null
    actions.postJsonResult(
      "$URNETWORK_API/providers/search",
      JSONObject().put("location_id", locationId).put("count", 20).put("force_minimum", true),
    ) { obj ->
      if (seq != providerSeq) return@postJsonResult
      if (obj?.optBoolean("ok") == true) {
        providers = parseUrProviders(obj.optJSONArray("providers"))
      } else {
        providersError = obj?.optString("error").orEmpty().ifBlank {
          context.getString(R.string.urnetwork_picker_error, "")
        }
      }
    }
  }

  fun signOut() {
    actions.postJsonResult("$URNETWORK_API/auth/sign-out", JSONObject()) { obj ->
      if (obj?.optBoolean("ok") == true) {
        settings = settings?.copy(authorized = false)
        account = null
        notifyText(context.getString(R.string.urnetwork_sign_out_done))
      } else {
        notifyText(obj?.optString("error").orEmpty().ifBlank { context.getString(R.string.save_failed) })
      }
    }
  }

  fun saveSettings(next: UrSettings, notifyOnSuccess: Boolean = true, onDone: (Boolean) -> Unit = {}) {
    if (savingSettings) return
    savingSettings = true
    val locationChanged = settings?.let { old ->
      old.country.trim() != next.country.trim() ||
        old.region.trim() != next.region.trim() ||
        old.city.trim() != next.city.trim() ||
        old.providerId.trim() != next.providerId.trim()
    } == true
    actions.saveJsonResult("$URNETWORK_API/setting", next.payload()) { result ->
      savingSettings = false
      if (result.optBoolean("ok")) {
        settings = next
        val appliedNow = locationChanged && result.optBoolean("restarted")
        if (notifyOnSuccess) {
          notifyText(
            context.getString(if (appliedNow) R.string.urnetwork_exit_applied else R.string.saved_apply_after_restart),
          )
        }
      } else {
        val detail = result.optString("error").trim().ifBlank { context.getString(R.string.save_failed) }
        notifyText(detail)
      }
      onDone(result.optBoolean("ok"))
    }
  }

  fun setEnabled(next: Boolean) {
    if (toggling) return
    if (next && settings == null) {
      notify(R.string.load_failed)
      return
    }
    if (next && settings?.authorized != true) {
      notify(R.string.urnetwork_login_required)
      return
    }
    toggling = true
    actions.setProgramEnabled(program.id, next) { ok ->
      if (ok) enabled = next
      toggling = false
      notify(if (ok) R.string.saved_apply_after_restart else R.string.toggle_failed)
    }
  }

  val lifecycle = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(lifecycle, enabled, settings?.authorized) {
    loadSettings()
    loadPorts()
    loadStatus()
    lifecycle.pollWhileStarted(4_000L) { loadStatus() }
  }

  LaunchedEffect(tab) {
    if (tab == UrTab.CONNECT.ordinal) {
      loadAccount()
      if (locations.isEmpty()) loadLocations()
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    EnabledCard(
      title = stringResource(R.string.enabled_card_program_title),
      checked = enabled,
      onCheckedChange = ::setEnabled,
    )

    val webPort = ports?.optInt("t2s_web_port", 1948)?.takeIf { it in 1..65535 }
    AnimatedVisibility(visible = enabled && (settings?.routeMode ?: "t2s") != "tun2socks" && webPort != null) {
      UrWebPanelCard(port = webPort ?: 1948, checking = webPanelChecking) {
        if (webPanelChecking) return@UrWebPanelCard
        val port = webPort ?: 1948
        scope.launch {
          webPanelChecking = true
          val available = isUrWebPanelPortOpen(port)
          webPanelChecking = false
          if (available) {
            context.startActivity(
              Intent(context, T2sPanelActivity::class.java)
                .putExtra(T2sPanelActivity.EXTRA_SCOPE, "program/urnetwork")
                .putExtra(T2sPanelActivity.EXTRA_PORT, port)
                .putExtra(T2sPanelActivity.EXTRA_TITLE, "urnetwork"),
            )
          } else {
            notify(R.string.web_panel_unavailable)
          }
        }
      }
    }

    StrategicProfileTabs(
      tabs = listOf(
        UrTab.CONNECT.ordinal to stringResource(R.string.urnetwork_tab_connect),
        UrTab.APPS.ordinal to stringResource(R.string.tab_apps),
        UrTab.SETTINGS.ordinal to stringResource(R.string.settings_title),
      ),
      selected = tab,
      onSelect = { tab = it },
      activeTextColor = UrBlue,
    )

    AnimatedContent(
      targetState = tab,
      modifier = Modifier.fillMaxWidth(),
      transitionSpec = {
        val direction = if (targetState > initialState) 1 else -1
        val enter = fadeIn(tween(160)) + slideInHorizontally(tween(220)) { direction * it / 8 }
        val exit = fadeOut(tween(140)) + slideOutHorizontally(tween(200)) { -direction * it / 8 }
        enter togetherWith exit
      },
      label = "urnetworkTab",
    ) { selected ->
      when (UrTab.entries[selected]) {
        UrTab.CONNECT -> {
          val current = settings
          if (current == null) {
            UrLoadPanel(loadingSettings, ::loadSettings)
          } else {
            UrConnectTab(
              settings = current,
              enabled = enabled,
              running = statusCount > 0,
              failedPolls = failedPolls,
              account = account,
              busy = toggling || savingSettings,
              signIn = signIn,
              locations = locations,
              onSave = ::saveSettings,
              onOpenExitPicker = { exitPickerShown = true },
              clientLimit = clientLimit,
              onAuthorized = {
                settings = settings?.copy(authorized = true)
                loadAccount()
              },
              onSignOut = ::signOut,
              actions = actions,
              notify = ::notify,
              notifyText = ::notifyText,
            )
          }
        }
        UrTab.APPS -> UrAppsTab(programs, actions, snackHost)
        UrTab.SETTINGS -> {
          val current = ports
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
              stringResource(R.string.urnetwork_autosave_hint),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
            if (current == null) {
              UrLoadPanel(loadingPorts, ::loadPorts)
            } else {
              UrPortsTab(
                ports = current,
                saving = savingPorts,
                routeMode = settings?.routeMode ?: "t2s",
                tun = settings?.tun ?: "urtun0",
                settingsAvailable = settings != null,
                onRouteChange = { mode, tunName, silent ->
                  settings?.let { currentSettings ->
                    saveSettings(
                      currentSettings.copy(routeMode = mode, tun = tunName),
                      notifyOnSuccess = !silent,
                    )
                  }
                },
              ) { payload ->
                if (!savingPorts) {
                  savingPorts = true
                  actions.saveJsonResult("$URNETWORK_API/ports", payload) { result ->
                    savingPorts = false
                    if (result.optBoolean("ok")) {
                      ports = payload
                    } else {
                      val detail = result.optString("error").trim()
                      notifyText(detail.ifBlank { context.getString(R.string.save_failed) })
                    }
                  }
                }
              }
            }
            settings?.let { currentSettings ->
              UrTechnicalCard(currentSettings, savingSettings) { next -> saveSettings(next, notifyOnSuccess = false) }
            }
            if (settings?.authorized == true) {
              UrDevicesCard(
                devices = devices,
                loading = devicesLoading,
                onReload = ::loadDevices,
                onRemove = ::removeDevice,
              )
            }
          }
        }
      }
    }

    val currentSettings = settings
    if (exitPickerShown && currentSettings != null) {
      UrExitPickerSheet(
        settings = currentSettings,
        locations = locations,
        providers = providers,
        loading = locationsLoading,
        errorText = locationsError,
        providersError = providersError,
        expandedLocation = expandedLocation,
        busy = toggling || savingSettings,
        onSearch = ::loadLocations,
        onDismiss = { exitPickerShown = false },
        onExpand = { id ->
          expandedLocation = if (expandedLocation == id) null else id
          if (expandedLocation == id) loadProviders(id)
        },
        onUseLocation = { loc ->
          val current = settings
          if (current != null) {
            val next = when (loc.type.lowercase()) {
              "region" -> current.copy(country = "", region = loc.name, city = "", providerId = "")
              "city" -> current.copy(
                country = loc.countryCode.ifBlank { loc.name },
                region = "",
                city = loc.name,
                providerId = "",
              )
              else -> current.copy(
                country = loc.name.ifBlank { loc.countryCode },
                region = "",
                city = "",
                providerId = "",
              )
            }
            saveSettings(next) { ok ->
              if (ok) exitPickerShown = false
            }
          }
        },
        onUseProvider = { provider ->
          settings?.let { current ->
            saveSettings(current.copy(providerId = provider.id)) { ok ->
              if (ok) exitPickerShown = false
            }
          }
        },
        onAuto = {
          settings?.let { current ->
            saveSettings(current.copy(country = "", region = "", city = "", providerId = "")) { ok ->
              if (ok) exitPickerShown = false
            }
          }
        },
      )
    }
  }
}

private fun parseUrLocations(array: org.json.JSONArray?): List<UrLocation> {
  if (array == null) return emptyList()
  return (0 until array.length()).mapNotNull { index ->
    val row = array.optJSONObject(index) ?: return@mapNotNull null
    val id = row.optString("location_id").ifBlank { row.optString("id") }.trim()
    if (id.isBlank()) return@mapNotNull null
    UrLocation(
      id = id,
      name = row.optString("name").trim().ifBlank { id },
      countryCode = row.optString("country_code").trim(),
      providerCount = row.optInt("provider_count", 0),
      type = row.optString("location_type").trim(),
    )
  }
}

@Composable
private fun UrDevicesCard(
  devices: List<UrDevice>?,
  loading: Boolean,
  onReload: () -> Unit,
  onRemove: (UrDevice) -> Unit,
) {
  LaunchedEffect(Unit) { onReload() }
  SettingsCard(
    title = stringResource(R.string.urnetwork_devices_title),
    body = stringResource(R.string.urnetwork_devices_hint),
    icon = Icons.Outlined.Devices,
  ) {
    AnimatedVisibility(visible = loading) {
      LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    val rows = devices.orEmpty()
    if (!loading && rows.isEmpty()) {
      Text(
        stringResource(R.string.urnetwork_devices_empty),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    rows.forEach { device ->
      val label = device.description.ifBlank {
        device.deviceSpec.ifBlank { device.clientId.take(8) }
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Surface(
          modifier = Modifier.size(8.dp),
          shape = CircleShape,
          color = if (device.active) Color(0xFF87FB67) else MaterialTheme.colorScheme.outline,
        ) {}
        Column(Modifier.weight(1f)) {
          Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          val spec = listOf(device.deviceSpec, device.authTime)
            .filter { it.isNotBlank() }.joinToString(" · ")
          if (spec.isNotBlank()) {
            Text(
              spec,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        if (device.active) {
          Text(
            stringResource(R.string.urnetwork_devices_active),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
        } else {
          IconButton(onClick = { onRemove(device) }) {
            Icon(
              Icons.Outlined.Delete,
              contentDescription = stringResource(R.string.urnetwork_devices_remove),
              tint = MaterialTheme.colorScheme.error,
            )
          }
        }
      }
    }
    TextButton(onClick = onReload, modifier = Modifier.align(Alignment.End)) {
      Text(stringResource(R.string.common_retry))
    }
  }
}

@Composable
private fun UrLoadPanel(loading: Boolean, onRetry: () -> Unit) {
  SettingsCard(
    title = stringResource(if (loading) R.string.common_loading else R.string.load_failed),
    body = if (loading) null else stringResource(R.string.urnetwork_load_hint),
    icon = Icons.Outlined.Info,
  ) {
    if (loading) {
      LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else {
      FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.common_retry)) }
    }
  }
}

@Composable
private fun UrWebPanelCard(
  port: Int,
  checking: Boolean,
  onClick: () -> Unit,
) {
  // Same pattern as the Opera Proxy web panel card: accent gradient card with
  // a round icon, a title/description column and a pill-shaped open button on
  // the right that spins while the panel port is being checked.
  val accent = UrBlue
  val shape = RoundedCornerShape(22.dp)
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .background(
        brush = Brush.horizontalGradient(
          listOf(
            accent.copy(alpha = 0.14f),
            MaterialTheme.colorScheme.surface.copy(alpha = 0.68f),
          )
        ),
        shape = shape,
      )
      .border(BorderStroke(1.dp, accent.copy(alpha = 0.30f)), shape)
      .clickable(enabled = !checking, onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 11.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Surface(
        modifier = Modifier.size(42.dp),
        shape = CircleShape,
        color = accent.copy(alpha = 0.16f),
        contentColor = accent,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.28f)),
      ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Icon(Icons.Filled.Public, contentDescription = null, modifier = Modifier.size(21.dp))
        }
      }

      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.app_picker_t2s_panel_title),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = stringResource(R.string.app_picker_t2s_panel_desc) + " · 127.0.0.1:$port",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      Surface(
        shape = RoundedCornerShape(100.dp),
        color = accent.copy(alpha = 0.18f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.30f)),
      ) {
        Box(
          modifier = Modifier
            .height(38.dp)
            .widthIn(min = 48.dp)
            .padding(horizontal = 13.dp),
          contentAlignment = Alignment.Center,
        ) {
          if (checking) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          } else {
            Icon(Icons.Filled.Public, contentDescription = null, modifier = Modifier.size(20.dp))
          }
        }
      }
    }
  }
}

@Composable
private fun UrConnectTab(
  settings: UrSettings,
  enabled: Boolean,
  running: Boolean,
  failedPolls: Int,
  locations: List<UrLocation>,
  account: JSONObject?,
  busy: Boolean,
  signIn: UrSignInForm,
  onSave: (UrSettings, Boolean, (Boolean) -> Unit) -> Unit,
  onOpenExitPicker: () -> Unit,
  clientLimit: Boolean,
  onAuthorized: () -> Unit,
  onSignOut: () -> Unit,
  actions: ZdtdActions,
  notify: (Int) -> Unit,
  notifyText: (String) -> Unit,
) {
  val exitIp = account?.optString("exit_ip").orEmpty().trim().takeIf { it.isNotEmpty() }
  val location = listOf(settings.country, settings.region, settings.city)
    .filter { it.isNotBlank() }.joinToString(" \u00b7 ")
  val provider = settings.providerId.takeIf { it.isNotBlank() }?.let {
    stringResource(R.string.urnetwork_provider_summary, it)
  }
  val exit = listOfNotNull(location.takeIf { it.isNotBlank() }, provider).joinToString("\n")

  Column(
    modifier = Modifier.animateContentSize(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    UrMiniMap(
      enabled = enabled,
      authorized = settings.authorized,
      running = running,
      selectedCountry = settings.country.ifBlank { settings.region }.ifBlank { settings.city },
      locations = locations,
      exitIp = exitIp,
      vpnMode = settings.routeMode == "tun2socks",
      tun = settings.tun,
    )

    if (enabled && settings.authorized && running) {
      UrProvidersConnectedCard(exitIp)
    }

    if (enabled && clientLimit) {
      SettingsCard(
        title = stringResource(R.string.urnetwork_client_limit_title),
        body = stringResource(R.string.urnetwork_client_limit_hint),
        icon = Icons.Outlined.Warning,
      )
    }

    if (enabled && settings.authorized && failedPolls >= 5) {
      SettingsCard(
        title = stringResource(R.string.urnetwork_status_failed_title),
        body = stringResource(R.string.urnetwork_status_failed_hint),
        icon = Icons.Outlined.ErrorOutline,
      )
    }

    if (!settings.authorized) {
      UrSignInCard(signIn, actions, notify, onAuthorized)
    } else {
      SettingsCard(
        title = stringResource(R.string.urnetwork_exit_title),
        body = exit.ifBlank { stringResource(R.string.urnetwork_picker_auto) },
        icon = Icons.Outlined.Public,
        trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null) },
        onClick = onOpenExitPicker,
      )
      SettingsSwitchCard(
        title = stringResource(R.string.urnetwork_share_enabled_label),
        body = stringResource(R.string.urnetwork_share_hint),
        icon = Icons.Outlined.Router,
        checked = settings.shareEnabled,
        enabled = !busy,
        onCheckedChange = { next -> onSave(settings.copy(shareEnabled = next), true) {} },
      )
      UrAccountCard(account, onSignOut = onSignOut)
    }
  }
}

@Composable
private fun UrProvidersConnectedCard(exitIp: String?) {
  SettingsCard(
    title = stringResource(R.string.urnetwork_providers_connected_title),
    // The exit IP comes from the network; until the daemon reports one the
    // card shows the plain "—" placeholder instead of inventing a value.
    body = exitIp ?: "—",
    icon = Icons.Outlined.Public,
  )
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun UrExitPickerSheet(
  settings: UrSettings,
  locations: List<UrLocation>,
  providers: List<UrProvider>,
  loading: Boolean,
  errorText: String?,
  providersError: String?,
  expandedLocation: String?,
  busy: Boolean,
  onSearch: (String?) -> Unit,
  onDismiss: () -> Unit,
  onExpand: (String) -> Unit,
  onUseLocation: (UrLocation) -> Unit,
  onUseProvider: (UrProvider) -> Unit,
  onAuto: () -> Unit,
) {
  ModalBottomSheet(onDismissRequest = onDismiss) {
    Column(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 20.dp)) {
      Text(
        stringResource(R.string.urnetwork_exit_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Spacer(Modifier.height(10.dp))
      UrExitPickerBody(
        settings = settings,
        locations = locations,
        providers = providers,
        loading = loading,
        errorText = errorText,
        providersError = providersError,
        expandedLocation = expandedLocation,
        busy = busy,
        onSearch = onSearch,
        onExpand = onExpand,
        onUseLocation = onUseLocation,
        onUseProvider = onUseProvider,
        onAuto = onAuto,
      )
    }
  }
}

@Composable
private fun UrExitPickerBody(
  settings: UrSettings,
  locations: List<UrLocation>,
  providers: List<UrProvider>,
  loading: Boolean,
  errorText: String?,
  providersError: String?,
  expandedLocation: String?,
  busy: Boolean,
  onSearch: (String?) -> Unit,
  onExpand: (String) -> Unit,
  onUseLocation: (UrLocation) -> Unit,
  onUseProvider: (UrProvider) -> Unit,
  onAuto: () -> Unit,
) {
  var query by rememberSaveable { mutableStateOf("") }
  val selectedId = listOf(settings.country, settings.region, settings.city)
    .filter { it.isNotBlank() }.joinToString(" · ").lowercase()

  LaunchedEffect(query) {
    delay(if (query.isBlank()) 0L else 250L)
    onSearch(query)
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    OutlinedTextField(
      value = query,
      onValueChange = { query = it },
      label = { Text(stringResource(R.string.urnetwork_locations_search)) },
      leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(onClick = onAuto, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
      Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(Modifier.size(8.dp))
      Text(stringResource(R.string.urnetwork_picker_auto))
    }
    AnimatedVisibility(visible = loading) {
      LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    errorText?.takeIf { it.isNotBlank() }?.let { error ->
      SettingsCard(
        title = stringResource(R.string.load_failed),
        body = error,
        icon = Icons.Outlined.CloudOff,
      ) {
        FilledTonalButton(onClick = { onSearch(query) }) {
          Text(stringResource(R.string.common_retry))
        }
      }
    }
    if (!loading && errorText.isNullOrBlank() && locations.isEmpty()) {
      EmptyStateCard(
        title = stringResource(R.string.urnetwork_picker_empty),
        hint = stringResource(R.string.urnetwork_locations_hint),
        icon = Icons.Outlined.Public,
      )
    }
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = 520.dp)
        .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      locations.forEach { location ->
        val isSelected = location.name.lowercase() == selectedId ||
          settings.providerId.equals(location.id, ignoreCase = true)
        val expanded = expandedLocation == location.id
        Card(
          modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy) { onExpand(location.id) },
          shape = RoundedCornerShape(18.dp),
          colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
          border = BorderStroke(1.dp, if (isSelected) UrBlue.copy(alpha = 0.5f) else Color.Transparent),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Surface(
              modifier = Modifier.size(36.dp),
              shape = CircleShape,
              color = UrBlue.copy(alpha = 0.16f),
              contentColor = UrBlue,
            ) {
              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Public, contentDescription = null, modifier = Modifier.size(18.dp))
              }
            }
            Column(Modifier.weight(1f)) {
              Text(
                location.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              val subtitle = listOfNotNull(
                location.countryCode.takeIf { it.isNotBlank() },
                if (location.providerCount > 0) stringResource(R.string.urnetwork_provider_count, location.providerCount) else null,
              ).joinToString(" · ")
              if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
            }
            if (isSelected) Icon(Icons.Filled.Check, contentDescription = null, tint = UrBlue)
          }
          AnimatedVisibility(visible = expanded) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Text(
                stringResource(R.string.urnetwork_picker_provider_section),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              providersError?.takeIf { it.isNotBlank() }?.let { error ->
                Text(
                  error,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.error,
                )
              }
              providers.forEachIndexed { index, provider ->
                val providerSelected = settings.providerId.equals(provider.id, ignoreCase = true)
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy) { onUseProvider(provider) }
                    .padding(8.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Text(
                    stringResource(R.string.urnetwork_provider_item, index + 1),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  Text(provider.id.take(8), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                  if (providerSelected) Icon(Icons.Filled.Check, contentDescription = null, tint = UrBlue)
                }
              }
              if (providers.isEmpty() && providersError.isNullOrBlank()) {
                Text(
                  stringResource(R.string.urnetwork_providers_empty),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              FilledTonalButton(
                onClick = { onUseLocation(location) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
              ) { Text(stringResource(R.string.urnetwork_use_exit)) }
            }
          }
        }
      }
    }
  }
}

private const val UR_GLOBE_SHAPE =
  "M240,64C231.16,64 224,56.84 224,48C224,39.16 216.84,32 208,32C199.16,32 192,24.84 192,16C192,7.16 184.84,0 176,0H80C71.16,0 64,7.16 64,16C64,24.84 56.84,32 48,32C39.16,32 32,39.16 32,48C32,56.84 24.84,64 16,64C7.16,64 0,71.16 0,80V176C0,184.84 7.16,192 16,192C24.84,192 32,199.16 32,208C32,216.84 39.16,224 48,224C56.84,224 64,231.16 64,240C64,248.84 71.16,256 80,256H176C184.84,256 192,248.84 192,240C192,231.16 199.16,224 208,224C216.84,224 224,216.84 224,208C224,199.16 231.16,192 240,192C248.84,192 256,184.84 256,176V80C256,71.16 248.84,64 240,64Z"

private val urGlobePath: Path by lazy {
  PathParser().parsePathString(UR_GLOBE_SHAPE).toPath(Path())
}

@Composable
private fun UrMiniMap(
  enabled: Boolean,
  authorized: Boolean,
  running: Boolean,
  selectedCountry: String,
  locations: List<UrLocation>,
  exitIp: String?,
  vpnMode: Boolean,
  tun: String,
) {
  val accent = if (enabled && authorized) UrBlue else MaterialTheme.colorScheme.outline
  val globeFill = MaterialTheme.colorScheme.surfaceContainerHigh
  // Dot colors follow the official app's provider states (ConnectViewModel
  // getStateColor): green connected, yellow connecting, red offline.
  val officialGreen = Color(0xFF87FB67)
  val officialYellow = Color(0xFFE9F37D)
  val officialRed = Color(0xFFFF6C58)
  val statusColor = when {
    !authorized -> officialRed
    enabled && running -> officialGreen
    enabled -> officialYellow
    else -> accent
  }

  // Points are illustrative: their positions come from the stable location
  // id, never from geographic coordinates or list indexes, so a recomposition
  // or a reload keeps every dot in its place. The selected exit is highlighted
  // in place; dots never relocate when the selection changes.
  val dots = remember(locations, selectedCountry) {
    val selected = locations.firstOrNull { location ->
      selectedCountry.equals(location.name, ignoreCase = true) ||
        selectedCountry.equals(location.countryCode, ignoreCase = true)
    }
    buildList {
      if (selected != null) add(UrGlobeDot(selected.id, selected = true))
      locations.filter { it.id != selected?.id }.take(7).forEach { location ->
        add(UrGlobeDot(location.id, selected = false))
      }
      if (isEmpty()) add(UrGlobeDot("auto", selected = false))
    }
  }
  val selectedKey = dots.firstOrNull { it.selected }?.key

  // Per-dot entrance animation state, keyed by the stable dot identity. New
  // dots fade and scale in with a stagger; dots that left fade out and are
  // dropped; a dot whose animation was cancelled by an effect restart is
  // simply animated again by the next run (animateTo replaces in-flight work).
  val dotAnim = remember { mutableStateMapOf<String, UrGlobeDotAnim>() }
  LaunchedEffect(dots) {
    val wanted = dots.map { it.key }.toHashSet()
    dots.forEachIndexed { index, dot ->
      val anim = dotAnim.getOrPut(dot.key) { UrGlobeDotAnim() }
      if (anim.progress.value >= 1f) return@forEachIndexed
      launch {
        if (anim.progress.value <= 0.01f) delay(index * 70L)
        anim.progress.animateTo(1f, tween(420))
      }
    }
    dotAnim.keys.filterNot { it in wanted }.toList().forEach { key ->
      val anim = dotAnim[key] ?: return@forEach
      launch {
        anim.progress.animateTo(0f, tween(240))
        if (dotAnim[key] === anim) dotAnim.remove(key)
      }
    }
  }

  // Soft highlight when the selected exit changes: the ring grows out of the
  // selected dot instead of the dots themselves moving.
  val ringProgress = remember { Animatable(0f) }
  LaunchedEffect(selectedKey) {
    if (selectedKey != null) {
      ringProgress.snapTo(0f)
      ringProgress.animateTo(1f, tween(380))
    } else {
      ringProgress.snapTo(0f)
    }
  }

  // The official connected animation: when the service comes up, the dots
  // settle in two waves (the first half, then the second) while the globe's
  // petal outline closes around them.
  var wasRunning by remember { mutableStateOf(false) }
  val closing = remember { Animatable(0f) }
  LaunchedEffect(running, authorized) {
    if (enabled && running && !wasRunning) {
      closing.snapTo(0f)
      closing.animateTo(1f, tween(1500))
    }
    wasRunning = running
  }

  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(24.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Box(
        modifier = Modifier.fillMaxWidth().height(200.dp),
        contentAlignment = Alignment.Center,
      ) {
        Canvas(Modifier.size(200.dp)) {
          val scale = size.minDimension / 256f
          drawContext.canvas.save()
          drawContext.canvas.scale(scale, scale)

          drawPath(urGlobePath, globeFill)
          drawPath(urGlobePath, accent.copy(alpha = 0.45f), style = Stroke(1f))

          drawLine(
            accent.copy(alpha = 0.45f),
            Offset(0f, 128f),
            Offset(256f, 128f),
            strokeWidth = 1f,
          )
          drawOval(
            accent.copy(alpha = 0.45f),
            topLeft = Offset(100f, 1f),
            size = Size(56f, 254f),
            style = Stroke(1f),
          )

          // Dot sizes follow the official provider globe (ProviderGlobe.kt):
          // a 7-unit dot in its 600-unit space scales to ~3 units here, and
          // the selected ring keeps its gap/stroke ratio.
          // The dots are a touch larger than the official globe ratio and
          // each carries a thin dark outline so it reads on the light plate.
          val dotRadius = 4.2f
          dotAnim.forEach { (key, anim) ->
            val progress = anim.progress.value
            if (progress <= 0.01f) return@forEach
            val seed = key.hashCode() and 0x7fffffff
            val angle = ((seed % 360) / 360f * 2f * PI).toFloat()
            val orbit = 34f + ((seed / 360) % 44).toFloat()
            val point = Offset(128f + cos(angle) * orbit, 128f + sin(angle) * orbit * 0.78f)
            val selectedPoint = dots.firstOrNull { it.key == key }?.selected == true
            // The connected closing runs in two waves, like the official grid:
            // the first half of the dots settles, then the second.
            val dotIndex = dotAnim.keys.indexOf(key)
            val half = dots.size / 2f
            val wave = if (dotIndex.coerceAtLeast(0) < half) 0.30f else 0.62f
            val closeT = ((closing.value - wave) / 0.25f).coerceIn(0f, 1f)
            val closeBoost = (sin(closeT * PI) * 1.4f).toFloat()
            // Entrance is fade + scale from zero: the radius follows the same
            // progress as the alpha, so a dot grows out of nothing; the
            // closing wave lifts it briefly, like the official grid.
            val radius = dotRadius * progress + closeBoost
            val outline = Stroke(1.1f * progress)
            if (enabled && authorized) {
              if (selectedPoint) {
                drawCircle(statusColor.copy(alpha = progress), radius = radius, center = point)
                drawCircle(
                  statusColor.copy(alpha = progress),
                  radius = radius + (5.6f - dotRadius) * ringProgress.value,
                  center = point,
                  style = Stroke(0.65f * progress),
                )
              } else {
                drawCircle(statusColor.copy(alpha = 0.75f * progress), radius = radius, center = point)
                drawCircle(
                  Color.Black.copy(alpha = 0.30f * progress),
                  radius = radius + 0.8f,
                  center = point,
                  style = outline,
                )
              }
            } else {
              drawCircle(
                accent.copy(alpha = 0.65f * progress),
                radius = radius,
                center = point,
                style = Stroke(1.2f * progress),
              )
            }
          }
          drawContext.canvas.restore()
        }
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Surface(modifier = Modifier.size(10.dp), shape = CircleShape, color = statusColor) {}
        Text(
          text = stringResource(
            if (enabled && authorized && running) R.string.urnetwork_status_connected
            else if (enabled && authorized) R.string.urnetwork_status_connecting
            else R.string.urnetwork_connection_label,
          ),
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.weight(1f),
        )
        // The exit IP sits where the old "on the other side" link was.
        Text(
          text = exitIp ?: "—",
          style = MaterialTheme.typography.bodyMedium,
          color = if (exitIp.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (vpnMode) {
        Text(
          text = stringResource(R.string.urnetwork_tun_label) + ": " + tun,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

/** One globe dot: a stable identity key and whether it is the selected exit. */
private data class UrGlobeDot(
  val key: String,
  val selected: Boolean,
)

/** Entrance state of one globe dot, kept across recompositions by dot key. */
private class UrGlobeDotAnim {
  val progress = Animatable(0f)
}

@Composable
private fun UrAccountCard(account: JSONObject?, onSignOut: () -> Unit = {}) {
  val ranking = account?.optJSONObject("ranking")
  val reliability = account?.optJSONObject("reliability")
  val providers = account?.optJSONArray("providers")
  SettingsCard(
    title = stringResource(R.string.urnetwork_account_title),
    body = account?.optString("network_name").takeUnless { it.isNullOrBlank() }
      ?: stringResource(R.string.urnetwork_account_hint),
    icon = Icons.Outlined.AccountCircle,
  ) {
    val netMib = ranking?.optDouble("net_mib_count", 0.0) ?: 0.0
    val rank = ranking?.optInt("leaderboard_rank", 0) ?: 0
    val mean = reliability?.optDouble("mean", 0.0) ?: 0.0
    Text(
      stringResource(R.string.urnetwork_account_stats, String.format(Locale.ROOT, "%.1f", netMib), rank, String.format(Locale.ROOT, "%.2f", mean)),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
    )
    val count = providers?.length() ?: 0
    if (count > 0) {
      Text(
        stringResource(R.string.urnetwork_account_providers, count),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
      )
    }
    if (account != null) {
      FilledTonalButton(
        onClick = onSignOut,
        modifier = Modifier.align(Alignment.End),
      ) { Text(stringResource(R.string.urnetwork_sign_out)) }
    }
  }
}

@Composable
private fun UrSignInCard(
  form: UrSignInForm,
  actions: ZdtdActions,
  notify: (Int) -> Unit,
  onAuthorized: () -> Unit,
) {
  SettingsCard(
    title = stringResource(R.string.urnetwork_login_title),
    body = stringResource(
      if (form.sentTo == null) R.string.urnetwork_login_desc else R.string.urnetwork_setup_code_body,
    ),
    icon = Icons.Outlined.Email,
  ) {
    fun sendCode(emailAddress: String) {
      if (form.busy) return
      form.busy = true
      actions.postJsonData(
        "$URNETWORK_API/auth/send-code",
        JSONObject().put("email", emailAddress),
      ) { ok ->
        form.busy = false
        if (ok) {
          form.sentTo = emailAddress
          form.code = ""
        }
        notify(if (ok) R.string.urnetwork_code_sent else R.string.urnetwork_send_code_failed)
      }
    }

    AnimatedContent(targetState = form.sentTo, label = "urnetwork_sign_in_step") { sentTo ->
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (sentTo == null) {
          UrField(form.email, { form.email = it }, R.string.urnetwork_email_label, form.busy, KeyboardType.Email)
          Button(
            onClick = { if (form.sentTo == null) sendCode(form.email.trim()) },
            enabled = !form.busy && form.email.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
          ) { Text(stringResource(R.string.urnetwork_send_code_button)) }
        } else {
          Text(sentTo, style = MaterialTheme.typography.bodyMedium)
          UrField(form.code, { form.code = it }, R.string.urnetwork_code_label, form.busy, KeyboardType.Number)
          Button(
            onClick = {
              if (!form.busy && form.sentTo == sentTo) {
                form.busy = true
                actions.postJsonData(
                  "$URNETWORK_API/auth/verify-code",
                  JSONObject().put("email", sentTo).put("code", form.code.trim()),
                ) { ok ->
                  form.busy = false
                  if (ok) {
                    form.email = ""
                    form.sentTo = null
                    form.code = ""
                    onAuthorized()
                  }
                  notify(if (ok) R.string.urnetwork_login_success else R.string.urnetwork_verify_failed)
                }
              }
            },
            enabled = !form.busy && form.code.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
          ) { Text(stringResource(R.string.urnetwork_verify_button)) }
          TextButton(
            onClick = { if (form.sentTo == sentTo) sendCode(sentTo) },
            enabled = !form.busy,
          ) { Text(stringResource(R.string.urnetwork_setup_code_resend)) }
          TextButton(
            onClick = {
              form.sentTo = null
              form.code = ""
            },
            enabled = !form.busy,
          ) { Text(stringResource(R.string.urnetwork_change_email)) }
        }
      }
    }
    AnimatedVisibility(visible = form.busy) {
      LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
  }
}

@Composable
private fun UrAppsTab(
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
) {
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    NfqwsAppListsSection(pfx = URNETWORK_API, actions = actions, snackHost = snackHost, programs = programs)
  }
}

@Composable
private fun UrPortsTab(
  ports: JSONObject,
  saving: Boolean,
  routeMode: String,
  tun: String,
  settingsAvailable: Boolean,
  onRouteChange: (String, String, Boolean) -> Unit,
  onSave: (JSONObject) -> Unit,
) {
  val proxyPort = ports.optInt("proxy_port", 1945)
  val t2sPort = ports.optInt("t2s_port", 1947)
  val t2sWebPort = ports.optInt("t2s_web_port", 1948)
  val providerPort = ports.optInt("provider_port", 1946)
  val statusEnabled = ports.optBoolean("provider_status_enabled")
  val ifaceMobile = ports.optString("iface_mobile", "auto")
  val ifaceWifi = ports.optString("iface_wifi", "auto")
  var proxyText by rememberSaveable(proxyPort) { mutableStateOf(proxyPort.toString()) }
  var t2sText by rememberSaveable(t2sPort) { mutableStateOf(t2sPort.toString()) }
  var webText by rememberSaveable(t2sWebPort) { mutableStateOf(t2sWebPort.toString()) }
  var providerText by rememberSaveable(providerPort) { mutableStateOf(providerPort.toString()) }
  var status by rememberSaveable(statusEnabled) { mutableStateOf(statusEnabled) }
  var mobile by rememberSaveable(ifaceMobile) { mutableStateOf(ifaceMobile) }
  var wifi by rememberSaveable(ifaceWifi) { mutableStateOf(ifaceWifi) }
  var tunText by rememberSaveable(tun) { mutableStateOf(tun) }
  val vpnMode = routeMode == "tun2socks"
  val portsBaseline = remember(ports) { urPortsStateFromJson(ports) }

  // Auto-save: after the input settles, save valid changes silently. Invalid
  // input is skipped until it becomes valid; a save dropped while another one
  // is in flight is retried by the baseline update that follows the save.
  LaunchedEffect(portsBaseline, vpnMode, proxyText, t2sText, webText, providerText, status, mobile, wifi) {
    delay(URNETWORK_AUTOSAVE_DELAY_MS)
    val next = urPortsStateFromInputs(
      vpnMode, proxyText, t2sText, webText, providerText, status, mobile, wifi, portsBaseline,
    ) ?: return@LaunchedEffect
    if (next == portsBaseline) return@LaunchedEffect
    onSave(next.toPayload())
  }

  LaunchedEffect(tunText, tun, vpnMode) {
    if (!vpnMode || tunText.trim() == tun) return@LaunchedEffect
    delay(URNETWORK_AUTOSAVE_DELAY_MS)
    if (tunText.trim() == tun || !isValidUrTunName(tunText)) return@LaunchedEffect
    onRouteChange("tun2socks", tunText, true)
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    SettingsCategoryHeader(stringResource(R.string.urnetwork_settings_advanced))
    SettingsCard(
      title = stringResource(R.string.urnetwork_route_mode_title),
      body = if (vpnMode) stringResource(R.string.urnetwork_tun_hint) else null,
      icon = Icons.Outlined.Router,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = !saving && settingsAvailable) { onRouteChange("t2s", tunText, false) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        RadioButton(selected = !vpnMode, onClick = { onRouteChange("t2s", tunText, false) }, enabled = !saving && settingsAvailable)
        Text(stringResource(R.string.urnetwork_route_mode_t2s))
      }
      Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = !saving && settingsAvailable) { onRouteChange("tun2socks", tunText, false) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        RadioButton(selected = vpnMode, onClick = { onRouteChange("tun2socks", tunText, false) }, enabled = !saving && settingsAvailable)
        Text(stringResource(R.string.urnetwork_route_mode_tun2socks))
      }
      AnimatedVisibility(visible = vpnMode) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          UrField(tunText, { tunText = it }, R.string.urnetwork_tun_label)
        }
      }
    }
    if (vpnMode) {
      SettingsCard(
        title = stringResource(R.string.urnetwork_tun_label),
        body = stringResource(R.string.urnetwork_tun_hint) + " " + tun,
        icon = Icons.Outlined.Router,
      )
    } else {
      SettingsCard(title = stringResource(R.string.urnetwork_ports_title), icon = Icons.Outlined.Tune) {
        UrField(proxyText, { proxyText = it }, R.string.urnetwork_proxy_port_label, keyboard = KeyboardType.Number)
        UrField(t2sText, { t2sText = it }, R.string.urnetwork_t2s_port_label, keyboard = KeyboardType.Number)
        UrField(webText, { webText = it }, R.string.urnetwork_t2s_web_port_label, keyboard = KeyboardType.Number)
      }
      SettingsCard(title = stringResource(R.string.urnetwork_interfaces_title), icon = Icons.Outlined.SettingsEthernet) {
        UrField(mobile, { mobile = it }, R.string.urnetwork_iface_mobile_label)
        UrField(wifi, { wifi = it }, R.string.urnetwork_iface_wifi_label)
      }
    }
    SettingsCard(
      title = stringResource(R.string.urnetwork_provider_status_enabled),
      body = stringResource(R.string.urnetwork_provider_status_hint),
      icon = Icons.Outlined.Info,
      trailing = { Switch(checked = status, enabled = !saving, onCheckedChange = { status = it }) },
    ) {
      AnimatedVisibility(visible = status) {
        UrField(providerText, { providerText = it }, R.string.urnetwork_provider_status_port, keyboard = KeyboardType.Number)
      }
    }
  }
}

@Composable
private fun UrTechnicalCard(
  settings: UrSettings,
  busy: Boolean,
  onSave: (UrSettings) -> Unit,
) {
  var memory by rememberSaveable(settings.maxMemory) { mutableStateOf(settings.maxMemory) }
  var allowRegistration by rememberSaveable(settings.allowRegistration) { mutableStateOf(settings.allowRegistration) }
  var noPortMapping by rememberSaveable(settings.noPortMapping) { mutableStateOf(settings.noPortMapping) }
  var dnsText by rememberSaveable(settings.dns) { mutableStateOf(settings.dns.joinToString(",")) }
  var apiProxyText by rememberSaveable(settings.apiProxy) { mutableStateOf(settings.apiProxy) }
  val apiProxyTitle = stringResource(R.string.urnetwork_api_proxy_title)
  val apiProxyDesc = stringResource(R.string.urnetwork_api_proxy_desc)
  val apiProxyHint = stringResource(R.string.urnetwork_api_proxy_hint)
  val apiProxyInvalid = stringResource(R.string.urnetwork_api_proxy_invalid)

  // Auto-save: quiet debounce like the other tools' settings. The saved state
  // is the reference, so a completed save stops the loop and a save dropped
  // while another one was in flight is retried by the reference update.
  LaunchedEffect(settings, memory, dnsText, apiProxyText, allowRegistration, noPortMapping) {
    delay(URNETWORK_AUTOSAVE_DELAY_MS)
    val next = settings.copy(
      maxMemory = memory.trim().ifBlank { "512mib" },
      allowRegistration = allowRegistration,
      noPortMapping = noPortMapping,
      dns = dnsText.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() },
      apiProxy = apiProxyText.trim(),
    )
    if (next == settings) return@LaunchedEffect
    onSave(next)
  }

  SettingsCard(
    title = stringResource(R.string.urnetwork_technical_title),
    body = stringResource(R.string.urnetwork_technical_hint),
    icon = Icons.Outlined.Build,
  ) {
    UrField(memory, { memory = it }, R.string.urnetwork_max_memory)
    UrField(dnsText, { dnsText = it }, R.string.urnetwork_dns_label)
    ProxyOutboundCard(
      value = apiProxyText,
      onValueChange = { apiProxyText = it },
      title = apiProxyTitle,
      description = apiProxyDesc,
      hint = apiProxyHint,
      invalid = apiProxyInvalid,
      enabled = true,
    )
    SettingsSwitchCard(
      title = stringResource(R.string.urnetwork_allow_registration),
      body = stringResource(R.string.urnetwork_allow_registration_hint),
      icon = Icons.Outlined.PersonAdd,
      checked = allowRegistration,
      enabled = !busy,
      onCheckedChange = { allowRegistration = it },
    )
    SettingsSwitchCard(
      title = stringResource(R.string.urnetwork_no_port_mapping),
      body = stringResource(R.string.urnetwork_no_port_mapping_hint),
      icon = Icons.Outlined.Block,
      checked = noPortMapping,
      enabled = !busy,
      onCheckedChange = { noPortMapping = it },
    )
  }
}

@Composable
private fun UrField(
  value: String,
  onValueChange: (String) -> Unit,
  label: Int,
  busy: Boolean = false,
  keyboard: KeyboardType = KeyboardType.Text,
) {
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(stringResource(label)) },
    enabled = !busy,
    singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = keyboard),
    modifier = Modifier.fillMaxWidth(),
  )
}

private data class UrPortsState(
  val proxyPort: Int,
  val t2sPort: Int,
  val t2sWebPort: Int,
  val providerPort: Int,
  val statusEnabled: Boolean,
  val ifaceMobile: String,
  val ifaceWifi: String,
)

private fun urPortsStateFromJson(ports: JSONObject): UrPortsState = UrPortsState(
  proxyPort = ports.optInt("proxy_port", 1945),
  t2sPort = ports.optInt("t2s_port", 1947),
  t2sWebPort = ports.optInt("t2s_web_port", 1948),
  providerPort = ports.optInt("provider_port", 1946),
  statusEnabled = ports.optBoolean("provider_status_enabled"),
  ifaceMobile = ports.optString("iface_mobile", "auto").trim(),
  ifaceWifi = ports.optString("iface_wifi", "auto").trim(),
)

// Same port validation the save button applied; null when the current input is
// not saveable, so auto-save silently waits for valid input.
private fun urPortsStateFromInputs(
  vpnMode: Boolean,
  proxyText: String,
  t2sText: String,
  webText: String,
  providerText: String,
  status: Boolean,
  mobile: String,
  wifi: String,
  loaded: UrPortsState,
): UrPortsState? {
  val proxy = proxyText.trim().toIntOrNull()
  val t2s = t2sText.trim().toIntOrNull()
  val web = webText.trim().toIntOrNull()
  val provider = if (status) providerText.trim().toIntOrNull() else loaded.providerPort
  val used = mutableSetOf<Int>()
  if (proxy != null) used.add(proxy)
  if (!vpnMode && t2s != null) used.add(t2s)
  if (!vpnMode && web != null) used.add(web)
  if (proxy == null || proxy !in 1..65535 || used.size < (if (vpnMode) 1 else 3)) return null
  if (!vpnMode && (t2s == null || t2s !in 1..65535 || web == null || web !in 1..65535)) return null
  if (provider == null || (status && (provider !in 1024..65535 || provider in used))) return null
  return UrPortsState(
    proxyPort = proxy,
    t2sPort = t2s ?: loaded.t2sPort,
    t2sWebPort = web ?: loaded.t2sWebPort,
    providerPort = provider,
    statusEnabled = status,
    ifaceMobile = mobile.trim(),
    ifaceWifi = wifi.trim(),
  )
}

private fun UrPortsState.toPayload(): JSONObject = JSONObject()
  .put("proxy_port", proxyPort)
  .put("t2s_port", t2sPort)
  .put("t2s_web_port", t2sWebPort)
  .put("provider_port", providerPort)
  .put("provider_status_enabled", statusEnabled)
  .put("iface_mobile", ifaceMobile)
  .put("iface_wifi", ifaceWifi)

// Mirrors the daemon's tun name rules: is_valid_ifname + is_forbidden_tun_name.
private fun isValidUrTunName(raw: String): Boolean {
  val s = raw.trim()
  if (s.isEmpty() || s.length > 15) return false
  if (!s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }) return false
  if (s == "lo" || s == "dummy0") return false
  return listOf("wlan", "rmnet", "ccmni", "eth", "ap", "rndis").none { s.startsWith(it) }
}
