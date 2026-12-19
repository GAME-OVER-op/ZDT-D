package com.android.zdtd.service.ui

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import com.android.zdtd.service.worldmap.ui.dashboard.WorldLandData
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.zdtd.service.R
import com.android.zdtd.service.T2sPanelActivity
import com.android.zdtd.service.ZdtdActions
import com.android.zdtd.service.api.ApiModels
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val URNETWORK_API = "/api/programs/urnetwork"

private val UrBlue = Color(0xFF2A60FF)
private val UrPink = Color(0xFFDC40F5)
private val UrGreen = Color(0xFF31D70B)

private enum class UrTab { CONNECT, LOCATIONS, APPS, SETTINGS }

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
    .put("provider_addr", providerAddr)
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
  val lat: Float = 0f,
  val lon: Float = 0f,
)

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
  var locations by remember { mutableStateOf(emptyList<UrLocation>()) }
  var providers by remember { mutableStateOf(emptyList<UrProvider>()) }
  var mapProviders by remember { mutableStateOf(emptyList<UrProvider>()) }
  var locationsLoading by remember { mutableStateOf(false) }
  var locationsError by remember { mutableStateOf<String?>(null) }
  var expandedLocation by remember { mutableStateOf<String?>(null) }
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
      statusCount = obj?.optJSONObject("urnetwork")?.optInt("count", 0) ?: 0
    }
  }

  fun loadAccount() {
    actions.loadJsonData("$URNETWORK_API/account") { obj ->
      account = obj?.takeIf { it.optBoolean("ok") }
    }
  }

  fun loadLocations(search: String?) {
    locationsLoading = true
    locationsError = null
    val onDone: (JSONObject?) -> Unit = { obj ->
      if (obj?.optBoolean("ok") == true) {
        locations = parseUrLocations(obj.optJSONArray("locations"))
      } else {
        val detail = obj?.optString("error").orEmpty().ifBlank {
          context.getString(R.string.urnetwork_picker_error, "")
        }
        locationsError = detail
      }
      locationsLoading = false
    }
    if (search.isNullOrBlank()) {
      actions.loadJsonData("$URNETWORK_API/locations", onDone)
    } else {
      actions.postJsonResult(
        "$URNETWORK_API/locations/search",
        JSONObject().put("query", search.trim()),
        onDone,
      )
    }
  }

  fun loadMapProviders() {
    actions.postJsonResult(
      "$URNETWORK_API/providers/search",
      JSONObject().put("count", 30).put("force_minimum", true),
    ) { obj ->
      mapProviders = if (obj?.optBoolean("ok") == true) {
        parseUrProviders(obj.optJSONArray("providers"))
      } else {
        emptyList()
      }
    }
  }

  fun loadProviders(locationId: String) {
    providers = emptyList()
    actions.postJsonResult(
      "$URNETWORK_API/providers/search",
      JSONObject().put("location_id", locationId).put("count", 20).put("force_minimum", true),
    ) { obj ->
      providers = if (obj?.optBoolean("ok") == true) {
        parseUrProviders(obj.optJSONArray("providers"))
      } else {
        emptyList()
      }
    }
  }

  fun saveSettings(next: UrSettings, onDone: (Boolean) -> Unit = {}) {
    if (savingSettings) return
    savingSettings = true
    actions.saveJsonData("$URNETWORK_API/setting", next.payload()) { ok ->
      if (ok) settings = next
      savingSettings = false
      onDone(ok)
      notify(if (ok) R.string.saved_apply_after_restart else R.string.save_failed)
    }
  }

  fun setEnabled(next: Boolean) {
    if (toggling) return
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

  LaunchedEffect(Unit) {
    loadSettings()
    loadPorts()
    loadStatus()
    while (isActive) {
      delay(4_000L)
      loadStatus()
    }
  }

  LaunchedEffect(tab) {
    if (tab == UrTab.CONNECT.ordinal) {
      loadAccount()
      loadMapProviders()
      if (locations.isEmpty()) loadLocations(null)
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    EnabledCard(
      title = stringResource(R.string.enabled_card_program_title),
      checked = enabled,
      onCheckedChange = ::setEnabled,
    )

    StrategicProfileTabs(
      tabs = listOf(
        UrTab.CONNECT.ordinal to stringResource(R.string.urnetwork_tab_connect),
        UrTab.LOCATIONS.ordinal to stringResource(R.string.urnetwork_tab_locations),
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
              account = account,
              locations = locations,
              providers = mapProviders,
              busy = toggling || savingSettings,
              signIn = signIn,
              onOpenLocations = { tab = UrTab.LOCATIONS.ordinal },
              onSave = ::saveSettings,
              onAuthorized = { settings = settings?.copy(authorized = true) },
              actions = actions,
              notify = ::notify,
            )
          }
        }
        UrTab.LOCATIONS -> {
          val current = settings
          if (current == null) {
            UrLoadPanel(loadingSettings, ::loadSettings)
          } else {
            UrLocationsTab(
              settings = current,
              locations = locations,
              providers = providers,
              loading = locationsLoading,
              errorText = locationsError,
              expandedLocation = expandedLocation,
              busy = savingSettings,
              onSearch = ::loadLocations,
              onExpand = { id ->
                expandedLocation = if (expandedLocation == id) null else id
                if (expandedLocation == id) loadProviders(id)
              },
              onUseLocation = { loc ->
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
                  if (ok) {
                    notify(R.string.saved_apply_after_restart)
                    tab = UrTab.CONNECT.ordinal
                  }
                }
              },
              onUseProvider = { provider ->
                saveSettings(current.copy(providerId = provider.id)) { ok ->
                  if (ok) {
                    notify(R.string.saved_apply_after_restart)
                    tab = UrTab.CONNECT.ordinal
                  }
                }
              },
              onAuto = {
                saveSettings(current.copy(country = "", region = "", city = "", providerId = "")) { ok ->
                  if (ok) tab = UrTab.CONNECT.ordinal
                }
              },
            )
          }
        }
        UrTab.APPS -> UrAppsTab(programs, actions, snackHost)
        UrTab.SETTINGS -> {
          val current = ports
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (current == null) {
              UrLoadPanel(loadingPorts, ::loadPorts)
            } else {
              UrPortsTab(current, savingPorts, onInvalidPort = { notify(R.string.invalid_port) }) { payload ->
                if (!savingPorts) {
                  savingPorts = true
                  actions.saveJsonData("$URNETWORK_API/ports", payload) { ok ->
                    if (ok) ports = payload
                    savingPorts = false
                    notify(if (ok) R.string.saved_apply_after_restart else R.string.save_failed)
                  }
                }
              }
            }
            settings?.let { currentSettings ->
              UrTechnicalCard(currentSettings, savingSettings) { next -> saveSettings(next) }
            }
          }
        }
      }
    }
  }
}

private fun parseUrLocations(array: org.json.JSONArray?): List<UrLocation> {
  if (array == null) return emptyList()
  return (0 until array.length()).mapNotNull { index ->
    val row = array.optJSONObject(index) ?: return@mapNotNull null
    val id = row.optString("location_id").trim()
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
        lat = row.optDouble("lat", 0.0).toFloat(),
        lon = row.optDouble("lon", 0.0).toFloat(),
      )
    }
  }.distinctBy { it.id }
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
private fun UrConnectTab(
  settings: UrSettings,
  enabled: Boolean,
  running: Boolean,
  account: JSONObject?,
  locations: List<UrLocation>,
  providers: List<UrProvider>,
  busy: Boolean,
  signIn: UrSignInForm,
  onOpenLocations: () -> Unit,
  onSave: (UrSettings, (Boolean) -> Unit) -> Unit,
  onAuthorized: () -> Unit,
  actions: ZdtdActions,
  notify: (Int) -> Unit,
) {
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
      locations = locations,
      providers = providers,
      selectedCountry = settings.country.ifBlank { settings.region }.ifBlank { settings.city },
      selectedProviderId = settings.providerId,
      onOpenLocations = onOpenLocations,
    )

    if (!settings.authorized) {
      UrSignInCard(signIn, actions, notify, onAuthorized)
    } else {
      SettingsCard(
        title = stringResource(R.string.urnetwork_exit_title),
        body = exit.ifBlank { stringResource(R.string.urnetwork_picker_auto) },
        icon = Icons.Outlined.Public,
        trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null) },
        onClick = onOpenLocations,
      )
      SettingsSwitchCard(
        title = stringResource(R.string.urnetwork_share_enabled_label),
        body = stringResource(R.string.urnetwork_share_hint),
        icon = Icons.Outlined.Router,
        checked = settings.shareEnabled,
        enabled = !busy,
        onCheckedChange = { next -> onSave(settings.copy(shareEnabled = next)) {} },
      )
      UrAccountCard(account)
    }
  }
}

private data class UrGlobePoint(val x: Float, val y: Float, val visible: Boolean)

private fun urGlobeProject(
  lonDeg: Float,
  latDeg: Float,
  rotLambdaDeg: Float,
  rotPhiDeg: Float,
  scale: Float,
  center: Offset,
): UrGlobePoint {
  val lambda = (lonDeg + rotLambdaDeg) * (PI / 180f).toFloat()
  val phi = latDeg * (PI / 180f).toFloat()
  val deltaPhi = rotPhiDeg * (PI / 180f).toFloat()
  val toward = cos(lambda) * cos(phi) * cos(deltaPhi) - sin(phi) * sin(deltaPhi)
  val right = sin(lambda) * cos(phi)
  val up = sin(phi) * cos(deltaPhi) + cos(lambda) * cos(phi) * sin(deltaPhi)
  if (toward < 0f) {
    val length = sqrt(right * right + up * up)
    if (length < 1e-6f) return UrGlobePoint(center.x + scale, center.y, false)
    return UrGlobePoint(
      center.x + scale * right / length,
      center.y - scale * up / length,
      false,
    )
  }
  return UrGlobePoint(center.x + scale * right, center.y - scale * up, true)
}

private fun countryCoordinates(code: String): Pair<Float, Float>? = when (code.trim().uppercase()) {
  "US" -> 38f to -97f
  "CA" -> 56f to -106f
  "MX" -> 23f to -102f
  "BR" -> -10f to -52f
  "AR" -> -38f to -64f
  "CL" -> -33f to -71f
  "CO" -> 4f to -74f
  "PE" -> -9f to -75f
  "GB" -> 54f to -2f
  "IE" -> 53f to -8f
  "FR" -> 47f to 2f
  "DE" -> 51f to 10f
  "NL" -> 52f to 5f
  "BE" -> 51f to 4f
  "CH" -> 47f to 8f
  "AT" -> 48f to 14f
  "IT" -> 42f to 13f
  "ES" -> 40f to -4f
  "PT" -> 39f to -8f
  "SE" -> 62f to 15f
  "NO" -> 64f to 10f
  "FI" -> 64f to 26f
  "DK" -> 56f to 10f
  "PL" -> 52f to 20f
  "CZ" -> 50f to 15f
  "RO" -> 46f to 25f
  "HU" -> 47f to 19f
  "GR" -> 39f to 22f
  "TR" -> 39f to 35f
  "UA" -> 49f to 32f
  "RU" -> 61f to 90f
  "IL" -> 31f to 35f
  "AE" -> 24f to 54f
  "SA" -> 24f to 45f
  "EG" -> 27f to 30f
  "ZA" -> -29f to 24f
  "NG" -> 9f to 8f
  "KE" -> 0f to 38f
  "IN" -> 22f to 79f
  "CN" -> 35f to 104f
  "JP" -> 36f to 138f
  "KR" -> 36f to 128f
  "SG" -> 1f to 104f
  "MY" -> 4f to 102f
  "ID" -> -2f to 118f
  "TH" -> 15f to 101f
  "VN" -> 16f to 107f
  "PH" -> 13f to 122f
  "AU" -> -25f to 134f
  "NZ" -> -41f to 174f
  else -> null
}

@Composable
private fun UrMiniMap(
  enabled: Boolean,
  authorized: Boolean,
  running: Boolean,
  locations: List<UrLocation>,
  providers: List<UrProvider>,
  selectedCountry: String,
  selectedProviderId: String,
  onOpenLocations: () -> Unit,
) {
  val active = enabled && authorized && running
  val accent = if (active) UrBlue else MaterialTheme.colorScheme.outline
  val selected = providers.firstOrNull { it.id.equals(selectedProviderId, ignoreCase = true) }
  val focus = selected?.takeIf { it.lat != 0f || it.lon != 0f }?.let { it.lat to it.lon }
    ?: locations.firstOrNull { location ->
      selectedCountry.equals(location.name, ignoreCase = true) ||
        selectedCountry.equals(location.countryCode, ignoreCase = true)
    }?.let { countryCoordinates(it.countryCode) }
    ?: (25f to -30f)
  val targetLambda = -focus.second
  val targetPhi = -focus.first

  // Only a selection change moves the globe. There is no idle animation.
  val lambda = remember { Animatable(targetLambda) }
  val phi = remember { Animatable(targetPhi) }
  LaunchedEffect(targetLambda, targetPhi) {
    var to = targetLambda
    while (to - lambda.value > 180f) to -= 360f
    while (to - lambda.value < -180f) to += 360f
    val spec = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow)
    launch { lambda.animateTo(to, spec) }
    launch { phi.animateTo(targetPhi.coerceIn(-90f, 90f), spec) }
  }

  Card(
    modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenLocations),
    shape = RoundedCornerShape(24.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        stringResource(R.string.urnetwork_mini_map_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
      )
      Box(
        modifier = Modifier.fillMaxWidth().height(190.dp),
        contentAlignment = Alignment.Center,
      ) {
        Canvas(Modifier.matchParentSize()) {
          val center = Offset(size.width / 2f, size.height / 2f)
          val scale = minOf(size.width, size.height) * 0.43f
          val rotLambda = lambda.value
          val rotPhi = phi.value

          drawCircle(accent.copy(alpha = 0.08f), radius = scale)
          drawCircle(accent.copy(alpha = 0.55f), radius = scale, style = Stroke(1.5.dp.toPx()))

          WorldLandData.polygons.forEach { coords ->
            if (coords.size < 6) return@forEach
            val path = Path()
            var started = false
            var anyVisible = false
            var index = 0
            while (index + 1 < coords.size) {
              val lon = coords[index] / 10000f * 360f - 180f
              val lat = 90f - coords[index + 1] / 10000f * 180f
              val point = urGlobeProject(lon, lat, rotLambda, rotPhi, scale, center)
              if (point.visible) anyVisible = true
              if (!started) {
                path.moveTo(point.x, point.y)
                started = true
              } else {
                path.lineTo(point.x, point.y)
              }
              index += 2
            }
            if (started && anyVisible) {
              path.close()
              drawPath(path, accent.copy(alpha = 0.14f))
              drawPath(path, accent.copy(alpha = 0.32f), style = Stroke(0.7.dp.toPx()))
            }
          }

          for (lon in -150..180 step 30) {
            var previous: UrGlobePoint? = null
            for (lat in -80..80 step 5) {
              val point = urGlobeProject(lon.toFloat(), lat.toFloat(), rotLambda, rotPhi, scale, center)
              val prev = previous
              if (prev != null && prev.visible && point.visible) {
                drawLine(accent.copy(alpha = 0.16f), Offset(prev.x, prev.y), Offset(point.x, point.y), 0.6.dp.toPx())
              }
              previous = point
            }
          }
          for (lat in -60..60 step 30) {
            var previous: UrGlobePoint? = null
            for (lon in -180..180 step 5) {
              val point = urGlobeProject(lon.toFloat(), lat.toFloat(), rotLambda, rotPhi, scale, center)
              val prev = previous
              if (prev != null && prev.visible && point.visible) {
                drawLine(accent.copy(alpha = 0.16f), Offset(prev.x, prev.y), Offset(point.x, point.y), 0.6.dp.toPx())
              }
              previous = point
            }
          }

          providers.forEach { provider ->
            if (provider.lat == 0f && provider.lon == 0f) return@forEach
            val point = urGlobeProject(provider.lon, provider.lat, rotLambda, rotPhi, scale, center)
            if (!point.visible) return@forEach
            val isSelected = provider.id.equals(selectedProviderId, ignoreCase = true)
            if (isSelected) {
              drawCircle(UrPink.copy(alpha = 0.30f), radius = 9.dp.toPx(), center = Offset(point.x, point.y))
            }
            drawCircle(
              color = if (isSelected) UrPink else UrGreen.copy(alpha = 0.85f),
              radius = (if (isSelected) 5f else 3.5f).dp.toPx(),
              center = Offset(point.x, point.y),
            )
          }
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(modifier = Modifier.size(10.dp), shape = CircleShape, color = if (active) UrGreen else accent) {}
        Text(
          stringResource(
            when {
              !authorized -> R.string.urnetwork_status_sign_in_required
              enabled && running -> R.string.urnetwork_status_connected
              enabled -> R.string.urnetwork_status_connecting
              else -> R.string.urnetwork_status_disconnected
            },
          ),
          style = MaterialTheme.typography.bodyMedium,
        )
      }
    }
  }
}

@Composable
private fun UrAccountCard(account: JSONObject?) {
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
      stringResource(R.string.urnetwork_account_stats, "%.1f".format(netMib), rank, "%.2f".format(mean)),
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
private fun UrLocationsTab(
  settings: UrSettings,
  locations: List<UrLocation>,
  providers: List<UrProvider>,
  loading: Boolean,
  errorText: String?,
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
              if (providers.isEmpty()) {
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

@Composable
private fun UrAppsTab(
  programs: List<ApiModels.Program>,
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
) {
  val context = LocalContext.current
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    SettingsCard(
      title = stringResource(R.string.app_picker_t2s_panel_title),
      body = stringResource(R.string.app_picker_t2s_panel_desc),
      icon = Icons.Outlined.Tune,
      trailing = { Icon(Icons.Outlined.ChevronRight, contentDescription = null) },
      onClick = {
        context.startActivity(
          Intent(context, T2sPanelActivity::class.java)
            .putExtra(T2sPanelActivity.EXTRA_SCOPE, "program/urnetwork")
            .putExtra(T2sPanelActivity.EXTRA_TITLE, "urnetwork"),
        )
      },
    )
    NfqwsAppListsSection(pfx = URNETWORK_API, actions = actions, snackHost = snackHost, programs = programs)
  }
}

@Composable
private fun UrPortsTab(
  ports: JSONObject,
  saving: Boolean,
  onInvalidPort: () -> Unit,
  onSave: (JSONObject) -> Unit,
) {
  val proxyPort = ports.optInt("proxy_port", 19090)
  val t2sPort = ports.optInt("t2s_port", 19092)
  val providerPort = ports.optInt("provider_port", 19091)
  val statusEnabled = ports.optBoolean("provider_status_enabled")
  val ifaceMobile = ports.optString("iface_mobile", "auto")
  val ifaceWifi = ports.optString("iface_wifi", "auto")
  var proxyText by rememberSaveable(proxyPort) { mutableStateOf(proxyPort.toString()) }
  var t2sText by rememberSaveable(t2sPort) { mutableStateOf(t2sPort.toString()) }
  var providerText by rememberSaveable(providerPort) { mutableStateOf(providerPort.toString()) }
  var status by rememberSaveable(statusEnabled) { mutableStateOf(statusEnabled) }
  var mobile by rememberSaveable(ifaceMobile) { mutableStateOf(ifaceMobile) }
  var wifi by rememberSaveable(ifaceWifi) { mutableStateOf(ifaceWifi) }

  fun save() {
    val proxy = proxyText.trim().toIntOrNull()
    val t2s = t2sText.trim().toIntOrNull()
    val provider = if (status) providerText.trim().toIntOrNull() else providerPort
    if (proxy == null || proxy !in 1..65535 || t2s == null || t2s !in 1..65535 || proxy == t2s ||
      provider == null || (status && (provider !in 1024..65535 || provider == proxy || provider == t2s))
    ) {
      onInvalidPort()
      return
    }
    onSave(
      JSONObject()
        .put("proxy_port", proxy)
        .put("t2s_port", t2s)
        .put("provider_port", provider)
        .put("provider_status_enabled", status)
        .put("iface_mobile", mobile.trim())
        .put("iface_wifi", wifi.trim()),
    )
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    SettingsCategoryHeader(stringResource(R.string.urnetwork_settings_advanced))
    SettingsCard(title = stringResource(R.string.urnetwork_ports_title), icon = Icons.Outlined.Tune) {
      UrField(proxyText, { proxyText = it }, R.string.urnetwork_proxy_port_label, saving, KeyboardType.Number)
      UrField(t2sText, { t2sText = it }, R.string.urnetwork_t2s_port_label, saving, KeyboardType.Number)
    }
    SettingsCard(
      title = stringResource(R.string.urnetwork_provider_status_enabled),
      body = stringResource(R.string.urnetwork_provider_status_hint),
      icon = Icons.Outlined.Info,
      trailing = { Switch(checked = status, enabled = !saving, onCheckedChange = { status = it }) },
    ) {
      AnimatedVisibility(visible = status) {
        UrField(providerText, { providerText = it }, R.string.urnetwork_provider_status_port, saving, KeyboardType.Number)
      }
    }
    Button(onClick = ::save, enabled = !saving, modifier = Modifier.align(Alignment.End)) {
      Text(stringResource(R.string.common_save))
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

  SettingsCard(
    title = stringResource(R.string.urnetwork_technical_title),
    body = stringResource(R.string.urnetwork_technical_hint),
    icon = Icons.Outlined.Build,
  ) {
    UrField(memory, { memory = it }, R.string.urnetwork_max_memory, busy)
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
    Button(
      onClick = {
        onSave(
          settings.copy(
            maxMemory = memory.trim().ifBlank { "512mib" },
            allowRegistration = allowRegistration,
            noPortMapping = noPortMapping,
          ),
        )
      },
      enabled = !busy,
      modifier = Modifier.align(Alignment.End),
    ) { Text(stringResource(R.string.common_save)) }
  }
}

@Composable
private fun UrField(
  value: String,
  onValueChange: (String) -> Unit,
  label: Int,
  busy: Boolean,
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
