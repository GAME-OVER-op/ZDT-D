package com.android.zdtd.service.api

import com.android.zdtd.service.RootConfigManager
import com.android.zdtd.service.io.moveAppListAssignments
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Networking strategy (per Danil):
 * 1) try regular HTTP to 127.0.0.1
 * 2) if it doesn't work (connectivity / WebView-like issues) -> fallback to root-proxy curl
 */
class ApiClient(
  private val rootManager: RootConfigManager,
  private val baseUrlProvider: () -> String,
  private val tokenProvider: () -> String,
) {

  private val http = OkHttpClient.Builder()
    .connectTimeout(2, TimeUnit.SECONDS)
    .readTimeout(3, TimeUnit.SECONDS)
    .writeTimeout(3, TimeUnit.SECONDS)
    .build()

  private val uploadHttp = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.MINUTES)
    .writeTimeout(15, TimeUnit.MINUTES)
    .build()

  private val urnetworkAuthHttp = http.newBuilder()
    .callTimeout(15, TimeUnit.SECONDS)
    .readTimeout(14, TimeUnit.SECONDS)
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .build()

  private val jsonMedia = "application/json".toMediaType()

  fun getStatus(): ApiModels.StatusReport? {
    val obj = requestJson("GET", "/api/status", null)
    val report = ApiModels.parseStatusReport(obj)
    val fileObj = runCatching {
      ApiModels.parseStatusFile(rootManager.readTextFile("/data/adb/modules/ZDT-D/api/status.json"))
    }.getOrNull()
    return ApiModels.applyStatusFile(report, fileObj)
  }

  fun startService(): Boolean = requestOk("POST", "/api/start", null)

  fun stopService(): Boolean = requestOk("POST", "/api/stop", null)

  fun getPrograms(): List<ApiModels.Program> {
    val obj = requestJson("GET", "/api/programs", null)
    return ApiModels.parsePrograms(obj)
  }

  fun getComponents(): List<ApiModels.Component> {
    val obj = requestJson("GET", "/api/system/components", null)
    return ApiModels.parseComponents(obj)
  }

  fun getTrafficRules(): ApiModels.TrafficReport {
    val obj = requestJson("GET", "/api/traffic/rules", null)
    return ApiModels.parseTrafficReport(obj)
  }

  fun getRuntimeApplyStatus(): ApiModels.RuntimeApplyStatus {
    val obj = requestJson("GET", "/api/runtime-apply/status", null)
    return ApiModels.parseRuntimeApplyStatus(obj)
  }

  fun setProgramEnabled(programId: String, enabled: Boolean): Boolean {
    val path = "/api/programs/${enc(programId)}/enabled"
    val body = JSONObject().put("enabled", enabled)
    return requestOk("PUT", path, body)
  }

  fun setProfileEnabled(programId: String, profile: String, enabled: Boolean): Boolean {
    val path = "/api/programs/${enc(programId)}/profiles/${enc(profile)}/enabled"
    val body = JSONObject().put("enabled", enabled)
    return requestOk("PUT", path, body)
  }

  fun deleteProfile(programId: String, profile: String): Boolean {
    val path = "/api/programs/${enc(programId)}/profiles/${enc(profile)}"
    return requestOk("DELETE", path, JSONObject())
  }

  /**
   * Create a profile. Per Danil: endpoint is /api/new/profile.
   * - If [profile] is null/blank -> server chooses the next profile name.
   * - If [profile] is provided -> server creates that profile name.
   */
  fun createProfile(programId: String, profile: String? = null): Boolean {
    val p = profile?.trim().orEmpty()
    if (programId == "myproxy" || programId == "myprogram" || programId == "openvpn" || programId == "tun2socks" || programId == "myvpn" || programId == "mihomo" || programId == "mieru" || programId == "hysteria2" || programId == "amneziawg" || programId == "sing-box" || programId == "sing-box-lx") {
      val body = JSONObject()
      if (p.isNotEmpty()) body.put("name", p)
      return requestOk("POST", "/api/programs/${enc(programId)}/profiles", body)
    }
    val body = JSONObject().put("program", programId)
    if (p.isNotEmpty()) body.put("profile", p)
    return requestOk("POST", "/api/new/profile", body)
  }

  fun createSingBoxServer(profile: String, server: String? = null): Boolean =
    createSingBoxServer("sing-box", profile, server)

  fun createSingBoxServer(programId: String, profile: String, server: String? = null): Boolean {
    require(programId == "sing-box" || programId == "sing-box-lx") { "unsupported sing-box backend: $programId" }
    val path = "/api/programs/${enc(programId)}/profiles/${enc(profile)}/servers"
    val body = JSONObject()
    val s = server?.trim().orEmpty()
    if (s.isNotEmpty()) body.put("name", s)
    return requestOk("POST", path, body)
  }

  fun deleteSingBoxServer(profile: String, server: String): Boolean =
    deleteSingBoxServer("sing-box", profile, server)

  fun deleteSingBoxServer(programId: String, profile: String, server: String): Boolean {
    require(programId == "sing-box" || programId == "sing-box-lx") { "unsupported sing-box backend: $programId" }
    val path = "/api/programs/${enc(programId)}/profiles/${enc(profile)}/servers/${enc(server)}"
    return requestOk("DELETE", path, null)
  }


  /** Returns null when the config is accepted by the installed sing-box-lx core, otherwise the core error. */
  fun validateSingBoxLxConfig(configText: String): String? {
    val obj = requestJson(
      "POST",
      "/api/programs/sing-box-lx/validate-config",
      JSONObject().put("content", configText),
    ) ?: return "empty validation response"
    return if (jsonBool(obj, "ok", false)) null else obj.optString("error", "sing-box-lx config validation failed")
  }

  fun createHysteria2Server(profile: String, server: String? = null): Boolean {
    val path = "/api/programs/hysteria2/profiles/${enc(profile)}/servers"
    val body = JSONObject()
    val s = server?.trim().orEmpty()
    if (s.isNotEmpty()) body.put("name", s)
    return requestOk("POST", path, body)
  }

  fun deleteHysteria2Server(profile: String, server: String): Boolean {
    val path = "/api/programs/hysteria2/profiles/${enc(profile)}/servers/${enc(server)}"
    return requestOk("DELETE", path, null)
  }

  fun createWireProxyServer(profile: String, server: String? = null): Boolean {
    val path = "/api/programs/wireproxy/profiles/${enc(profile)}/servers"
    val body = JSONObject()
    val s = server?.trim().orEmpty()
    if (s.isNotEmpty()) body.put("name", s)
    return requestOk("POST", path, body)
  }

  fun deleteWireProxyServer(profile: String, server: String): Boolean {
    val path = "/api/programs/wireproxy/profiles/${enc(profile)}/servers/${enc(server)}"
    return requestOk("DELETE", path, null)
  }

  fun getTextContent(path: String): String {
    val obj = requestJson("GET", path, null)
    return obj?.optString("content", "") ?: ""
  }

  fun putTextContent(path: String, content: String): Boolean {
    val body = JSONObject().put("content", content)
    return requestOk("PUT", path, body)
  }

  // Pin the connection for the whole move, including readback and restoration.
  internal fun saveAppListWithRemovals(
    targetPath: String,
    targetContent: String,
    removalsByPath: Map<String, Set<String>>,
    baseUrl: String,
    token: String,
    log: (String, String) -> Unit,
  ): Boolean = moveAppListAssignments(
    targetPath,
    targetContent,
    removalsByPath,
    readSnapshot = { path ->
      val response = requestJson("GET", path, null, baseUrl, token)
      if (response?.opt("ok") == true) response.opt("content") as? String else null
    },
    writeSnapshot = { path, text ->
      requestJson("PUT", path, JSONObject().put("content", text), baseUrl, token)?.opt("ok") == true
    },
    log = log,
  )

  fun getDaemonSettings(): ApiModels.DaemonSettings {
    val obj = requestJson("GET", "/api/setting", null)
    return ApiModels.parseDaemonSettings(obj)
  }
  fun getEnergySaver(): ApiModels.EnergySaverState {
    val obj = requestJson("GET", "/api/energy-saver", null)
    return ApiModels.parseEnergySaver(obj)
  }

  fun saveEnergySaver(config: ApiModels.EnergySaverConfig): ApiModels.EnergySaverState {
    val obj = requestJson("POST", "/api/energy-saver", ApiModels.energySaverConfigToJson(config))
    return ApiModels.parseEnergySaver(obj)
  }

  fun applyEnergySaver(): Boolean = requestOk("POST", "/api/energy-saver/apply", JSONObject())


  fun setProtectorMode(mode: String): ApiModels.DaemonSettings {
    val safe = when (mode.trim().lowercase()) {
      "on", "off", "auto" -> mode.trim().lowercase()
      else -> "off"
    }
    val obj = requestJson("POST", "/api/setting", JSONObject().put("protector_mode", safe))
    return ApiModels.parseDaemonSettings(obj)
  }

  fun setHotspotT2s(
    enabled: Boolean,
    target: String,
    singboxProfile: String = "",
    singboxLxProfile: String = "",
    wireproxyProfile: String = "",
    captureAll: Boolean? = null,
  ): ApiModels.DaemonSettings {
    val safeTarget = when (target.trim().lowercase()) {
      "operaproxy", "opera-proxy", "opera_proxy" -> "operaproxy"
      "singbox", "sing-box", "sing_box" -> "singbox"
      "singbox-lx", "sing-box-lx", "sing_box_lx" -> "singbox-lx"
      "wireproxy", "wire-proxy", "wire_proxy" -> "wireproxy"
      else -> ""
    }
    val safeProfile = if (safeTarget == "singbox") singboxProfile.trim() else ""
    val safeLxProfile = if (safeTarget == "singbox-lx") singboxLxProfile.trim() else ""
    val safeWireproxyProfile = if (safeTarget == "wireproxy") wireproxyProfile.trim() else ""
    val body = JSONObject()
      .put("hotspot_t2s_enabled", enabled)
      .put("hotspot_t2s_target", safeTarget)
      .put("hotspot_t2s_singbox_profile", safeProfile)
      .put("hotspot_t2s_singbox_lx_profile", safeLxProfile)
      .put("hotspot_t2s_wireproxy_profile", safeWireproxyProfile)
    if (enabled) body.put("ip_forward_enabled", true)
    captureAll?.let { body.put("hotspot_t2s_capture_all", it) }
    val obj = requestJson("POST", "/api/setting", body)
    return ApiModels.parseDaemonSettings(obj)
  }


  fun setHotspotMode(mode: String): ApiModels.DaemonSettings {
    val safeMode = if (mode.trim().lowercase() == "vpn") "vpn" else "proxy"
    val obj = requestJson(
      "POST",
      "/api/setting",
      JSONObject()
        .put("hotspot_t2s_enabled", true)
        .put("ip_forward_enabled", true)
        .put("hotspot_mode", safeMode)
        .put("hotspot_program", "")
        .put("hotspot_profile", ""),
    )
    return ApiModels.parseDaemonSettings(obj)
  }

  fun setHotspotSelection(
    mode: String,
    program: String,
    profile: String = "",
  ): ApiModels.DaemonSettings {
    val safeMode = if (mode.trim().lowercase() == "vpn") "vpn" else "proxy"
    val obj = requestJson(
      "POST",
      "/api/setting",
      JSONObject()
        .put("hotspot_t2s_enabled", true)
        .put("ip_forward_enabled", true)
        .put("hotspot_mode", safeMode)
        .put("hotspot_program", program.trim())
        .put("hotspot_profile", profile.trim()),
    )
    return ApiModels.parseDaemonSettings(obj)
  }

  fun setHotspotT2sCaptureAll(enabled: Boolean): ApiModels.DaemonSettings {
    val obj = requestJson(
      "POST",
      "/api/setting",
      JSONObject().put("hotspot_t2s_capture_all", enabled),
    )
    return ApiModels.parseDaemonSettings(obj)
  }


  fun setAdvancedSettings(
    selinuxPermissiveEnabled: Boolean? = null,
    ipForwardEnabled: Boolean? = null,
    tproxyEnabled: Boolean? = null,
  ): ApiModels.DaemonSettings {
    val body = JSONObject()
    selinuxPermissiveEnabled?.let { body.put("selinux_permissive_enabled", it) }
    ipForwardEnabled?.let { body.put("ip_forward_enabled", it) }
    tproxyEnabled?.let { body.put("tproxy_enabled", it) }
    val obj = requestJson("POST", "/api/setting", body)
    return ApiModels.parseDaemonSettings(obj)
  }

  // ----- Captive portal (hotspot device authorization) -----

  fun setCaptivePortalEnabled(enabled: Boolean): ApiModels.DaemonSettings {
    val obj = requestJson(
      "POST",
      "/api/setting",
      JSONObject().put("captive_portal_enabled", enabled),
    )
    return ApiModels.parseDaemonSettings(obj)
  }

  fun getCaptivePortalStatus(): ApiModels.CaptivePortalStatus {
    val obj = requestJson("GET", "/api/hotspot/captive/status", null)
    return ApiModels.parseCaptivePortalStatus(obj)
  }

  fun getCaptiveDevices(): List<ApiModels.CaptiveDevice> {
    val obj = requestJson("GET", "/api/hotspot/captive/devices", null)
    return ApiModels.parseCaptiveDevices(obj)
  }

  fun allowCaptiveDevice(id: String): Boolean {
    return requestOk("POST", "/api/hotspot/captive/allow", JSONObject().put("id", id))
  }

  fun denyCaptiveDevice(id: String): Boolean {
    return requestOk("POST", "/api/hotspot/captive/deny", JSONObject().put("id", id))
  }
  fun renameCaptiveDevice(id: String, name: String): Boolean {
    return requestOk("POST", "/api/hotspot/captive/rename", JSONObject().put("id", id).put("name", name))
  }

  fun getSingBoxProfiles(): List<ApiModels.SingBoxProfileChoice> {
    val obj = requestJson("GET", "/api/programs/sing-box/profiles", null)
    return ApiModels.parseSingBoxProfiles(obj)
  }

  fun getSingBoxLxProfiles(): List<ApiModels.SingBoxProfileChoice> {
    val obj = requestJson("GET", "/api/programs/sing-box-lx/profiles", null)
    return ApiModels.parseSingBoxProfiles(obj)
  }

  fun getWireProxyProfiles(): List<ApiModels.SingBoxProfileChoice> {
    val obj = requestJson("GET", "/api/programs/wireproxy/profiles", null)
    return ApiModels.parseSingBoxProfiles(obj)
  }

  fun getAppAssignments(): ApiModels.AppAssignmentsState {
    val obj = requestJson("GET", "/api/apps/assignments", null)
    return ApiModels.parseAppAssignments(obj)
  }
  fun getConstructionProxyEndpoints(): List<ApiModels.ConstructionProxyEndpointCandidate> {
    val obj = requestJson("GET", "/api/construction/proxy-endpoints", null)
    return ApiModels.parseConstructionProxyEndpoints(obj)
  }

  fun releaseConstructionProxyEndpoint(candidate: ApiModels.ConstructionProxyEndpointCandidate): ApiModels.ConstructionReleaseEndpointResult {
    val body = JSONObject()
      .put("program_id", candidate.programId)
      .put("slot", candidate.slot.ifBlank { "common" })
      .put("port", candidate.port)
    candidate.profile?.takeIf { it.isNotBlank() }?.let { body.put("profile", it) }
    candidate.server?.takeIf { it.isNotBlank() }?.let { body.put("server", it) }
    val obj = requestJson("POST", "/api/construction/proxy-endpoints/release", body)
    return ApiModels.parseConstructionReleaseEndpointResult(obj)
  }

  fun getProxyInfo(): ApiModels.ProxyInfoState {
    val obj = requestJson("GET", "/api/proxyinfo", null)
    return ApiModels.parseProxyInfo(obj)
  }

  fun getHidingStatus(): ApiModels.HidingStatus {
    val obj = requestJson("GET", "/api/hiding/status", null)
    return ApiModels.parseHidingStatus(obj)
  }

  fun setProxyInfoEnabled(enabled: Boolean): Boolean {
    val body = JSONObject().put("enabled", enabled)
    return requestOk("PUT", "/api/proxyinfo/enabled", body)
  }

  fun getProxyInfoApps(): String {
    val obj = requestJson("GET", "/api/proxyinfo/apps", null)
    return obj?.optString("content", "") ?: ""
  }

  fun setProxyInfoApps(content: String): Boolean {
    val body = JSONObject().put("content", content)
    return requestOk("PUT", "/api/proxyinfo/apps", body)
  }


  fun saveProxyInfoAppsResolved(content: String, removeConflicts: Boolean): Boolean {
    val body = JSONObject().put("content", content).put("remove_conflicts", removeConflicts)
    val obj = requestJson("POST", "/api/proxyinfo/save", body)
    return (obj?.optBoolean("ok", false) == true) && (obj.optBoolean("saved", false))
  }

  fun applyProxyInfo(): Boolean = requestOk("POST", "/api/proxyinfo/apply", JSONObject())


  fun getBlockedQuic(): ApiModels.ProxyInfoState {
    val obj = requestJson("GET", "/api/blockedquic", null)
    return ApiModels.parseProxyInfo(obj)
  }

  fun getBlockedQuicEnabled(): Boolean {
    val obj = requestJson("GET", "/api/blockedquic/enabled", null)
    return jsonBool(obj, "enabled", false)
  }

  fun setBlockedQuicEnabled(enabled: Boolean): Boolean {
    val body = JSONObject().put("enabled", enabled)
    return requestOk("PUT", "/api/blockedquic/enabled", body)
  }

  fun getBlockedQuicApps(): String {
    val obj = requestJson("GET", "/api/blockedquic/apps", null)
    return obj?.optString("content", "") ?: ""
  }

  fun setBlockedQuicApps(content: String): Boolean {
    val body = JSONObject().put("content", content)
    return requestOk("PUT", "/api/blockedquic/apps", body)
  }

  fun saveBlockedQuicApps(content: String): Boolean {
    val body = JSONObject().put("content", content)
    val obj = requestJson("POST", "/api/blockedquic/save", body)
    return (obj?.optBoolean("ok", false) == true) && obj.optBoolean("saved", false)
  }

  fun applyBlockedQuic(): Boolean = requestOk("POST", "/api/blockedquic/apply", JSONObject())

  fun getJsonData(path: String): JSONObject {
    val obj = requestJson("GET", path, null) ?: return JSONObject()
    // Prefer wrapped payload when server uses { data: {...} }, otherwise return the object as-is.
    return obj.optJSONObject("data") ?: obj
  }

  fun putJsonData(path: String, data: JSONObject): Boolean {
    // Preserve the server-side validation error instead of collapsing every
    // rejected save into a generic false result. MainViewModel logs it.
    val obj = requestJson("PUT", path, data)
    val ok = jsonBool(obj, "ok", true)
    if (!ok) {
      val error = obj?.optString("error", "")?.trim().orEmpty()
      throw IOException(error.ifBlank { "API rejected save" })
    }
    return true
  }

  fun postJsonData(path: String, data: JSONObject): Boolean {
    val obj = requestJson("POST", path, data)
    val ok = jsonBool(obj, "ok", true)
    if (!ok) {
      val error = obj?.optString("error", "")?.trim().orEmpty()
      throw IOException(error.ifBlank { "API rejected POST" })
    }
    return true
  }

  fun postJsonResult(path: String, data: JSONObject): JSONObject {
    val obj = requestJson("POST", path, data) ?: JSONObject()
    if (!jsonBool(obj, "ok", true)) {
      val error = obj.optString("error", "").trim()
      throw IOException(error.ifBlank { "API rejected POST" })
    }
    return obj
  }

  fun putJsonResult(path: String, data: JSONObject): JSONObject {
    val obj = requestJson("PUT", path, data) ?: JSONObject()
    if (!jsonBool(obj, "ok", true)) {
      val error = obj.optString("error", "").trim()
      throw IOException(error.ifBlank { "API rejected save" })
    }
    return obj
  }


  fun deletePath(path: String): Boolean {
    val obj = requestJson("DELETE", path, null)
    val ok = jsonBool(obj, "ok", true)
    if (!ok) {
      val error = obj?.optString("error", "")?.trim().orEmpty()
      throw IOException(error.ifBlank { "API rejected DELETE" })
    }
    return true
  }

  fun uploadOpenVpnConfig(profile: String, _filename: String, file: File): Boolean {
    val safeProfile = enc(profile.trim())
    // External display names never become internal profile file names.
    return uploadMultipart("/api/programs/openvpn/profiles/$safeProfile/upload-config", "client.ovpn", file)
  }

  fun uploadAmneziaWgConfig(profile: String, _filename: String, file: File): Boolean {
    val safeProfile = enc(profile.trim())
    return uploadMultipart("/api/programs/amneziawg/profiles/$safeProfile/upload-config", "client.conf", file)
  }


/**
 * Multipart file upload: POST <path> with form-data field "file".
 * Returns true for 2xx responses.
 */
fun uploadMultipart(path: String, filename: String, file: File): Boolean {
  val baseUrl = baseUrlProvider().trim().ifEmpty { "http://127.0.0.1:1006" }
  val url = baseUrl + path

  val body = MultipartBody.Builder()
    .setType(MultipartBody.FORM)
    .addFormDataPart(
      "file",
      filename,
      file.asRequestBody("application/octet-stream".toMediaType())
    )
    .build()

  val token = tokenProvider().trim()
  val b = Request.Builder().url(url).post(body)
  if (token.isNotEmpty()) {
    b.header("Authorization", "Bearer $token")
    b.header("X-Api-Key", token)
  }

  try {
    uploadHttp.newCall(b.build()).execute().use { resp ->
      if (resp.isSuccessful) return isOkJsonOrSuccess(resp.body?.string().orEmpty())
    }
  } catch (_: IOException) {
    // fall through to root-proxy only for the local daemon
  }

  if (!isLocalBaseUrl(baseUrl)) return false
  return multipartProxyResultOk(rootManager.proxyUploadMultipart(path, filename, file))
}

/**
 * Multipart file upload from memory: POST <path> with form-data field "file".
 * Kept for smaller uploads.
 */
fun uploadMultipart(path: String, filename: String, bytes: ByteArray): Boolean {
  val baseUrl = baseUrlProvider().trim().ifEmpty { "http://127.0.0.1:1006" }
  val url = baseUrl + path

  val body = MultipartBody.Builder()
    .setType(MultipartBody.FORM)
    .addFormDataPart(
      "file",
      filename,
      bytes.toRequestBody("application/octet-stream".toMediaType())
    )
    .build()

  val token = tokenProvider().trim()
  val b = Request.Builder().url(url).post(body)
  if (token.isNotEmpty()) {
    b.header("Authorization", "Bearer $token")
    b.header("X-Api-Key", token)
  }

  try {
    uploadHttp.newCall(b.build()).execute().use { resp ->
      if (resp.isSuccessful) return isOkJsonOrSuccess(resp.body?.string().orEmpty())
    }
  } catch (_: IOException) {
    // fall through to root-proxy only for the local daemon
  }

  if (!isLocalBaseUrl(baseUrl)) return false
  return multipartProxyResultOk(rootManager.proxyUploadMultipart(path, filename, bytes))
}

private fun multipartProxyResultOk(wrapper: JSONObject): Boolean {
  val code = wrapper.optInt("code", 0)
  if (code !in 200..299) return false
  return isOkJsonOrSuccess(wrapper.optString("body", ""))
}

private fun isOkJsonOrSuccess(text: String): Boolean {
  val t = text.trim()
  if (t.isBlank()) return true
  return runCatching { JSONObject(t) }
    .getOrNull()
    ?.let { jsonBool(it, "ok", true) }
    ?: true
}

  private fun jsonBool(obj: JSONObject?, key: String, default: Boolean = false): Boolean {
    if (obj == null || !obj.has(key)) return default
    return when (val raw = obj.opt(key)) {
      is Boolean -> raw
      is Number -> raw.toInt() != 0
      is String -> when (raw.trim().lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off", "" -> false
        else -> default
      }
      else -> default
    }
  }


  private fun requestOk(method: String, path: String, body: JSONObject?): Boolean {
    val obj = requestJson(method, path, body)
    // Many endpoints return { ok: true }, some return raw objects.
    // We treat missing "ok" as success if HTTP status was 2xx (handled by requestJson).
    return jsonBool(obj, "ok", true)
  }

  private fun requestJson(
    method: String,
    path: String,
    body: JSONObject?,
    requestedBaseUrl: String = baseUrlProvider(),
    token: String? = null,
  ): JSONObject? {
    // 1) Try normal HTTP.
    val baseUrl = requestedBaseUrl.trimEnd('/').ifEmpty { "h" + "ttp://127.0.0.1:1006" }
    val urnetworkAuth = method == "POST" && path.startsWith("/api/programs/urnetwork/auth/")
    if (urnetworkAuth && !isLocalBaseUrl(baseUrl) && !baseUrl.startsWith("https://", ignoreCase = true)) {
      throw IOException("URnetwork sign-in requires a local or HTTPS daemon connection")
    }
    try {
      val url = baseUrl + path
      val req = buildRequest(method, url, body, (token ?: tokenProvider()).trim())
      val client = if (urnetworkAuth) urnetworkAuthHttp else http
      client.newCall(req).execute().use { resp ->
        val text = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${text.take(120)}")
        return parseJsonOrThrow(text)
      }
    } catch (e: Throwable) {
      if (!isLocalBaseUrl(baseUrl)) throw e
      // Retrying after a read timeout could send a second code or re-submit a consumed code.
      if (urnetworkAuth && e !is ConnectException) throw e
      // 2) Root-proxy fallback.
      val raw = when (method.uppercase()) {
        "GET", "HEAD" -> rootManager.proxyGet(path)
        "POST" -> rootManager.proxyPost(path, (body ?: JSONObject()).toString())
        "PUT" -> rootManager.proxyPut(path, (body ?: JSONObject()).toString())
        "DELETE" -> rootManager.proxyDelete(path, (body ?: JSONObject()).toString())
        else -> rootManager.proxyPost(path, (body ?: JSONObject()).toString())
      }
      val wrapper = parseJsonOrThrow(raw)
      val code = wrapper.optInt("code", 0)
      val bodyText = wrapper.optString("body", "")
      if (code < 200 || code >= 300) {
        val proxyError = wrapper.optString("error", "").ifBlank { wrapper.optString("shell_error", "") }
        val detail = buildString {
          append("proxy HTTP ").append(code)
          if (proxyError.isNotBlank()) append(" (").append(proxyError.take(100)).append(")")
          if (bodyText.isNotBlank()) append(": ").append(bodyText.take(120))
        }
        throw IOException(detail)
      }
      return parseJsonOrThrow(bodyText)
    }
  }

  private fun parseJsonOrThrow(text: String): JSONObject {
    val t = text.trim()
    if (t.isBlank()) return JSONObject()
    try {
      return JSONObject(t)
    } catch (e: Throwable) {
      throw IOException("Invalid JSON: ${t.take(160)}", e)
    }
  }

  private fun buildRequest(method: String, url: String, body: JSONObject?, token: String): Request {
    val b = Request.Builder().url(url)
    if (token.isNotEmpty()) {
      b.header("Authorization", "Bearer $token")
      b.header("X-Api-Key", token)
    }
    return when (method.uppercase()) {
      "GET" -> b.get().build()
      "POST" -> b.post((body ?: JSONObject()).toString().toRequestBody(jsonMedia)).build()
      "PUT" -> b.put((body ?: JSONObject()).toString().toRequestBody(jsonMedia)).build()
      "DELETE" -> b.delete((body ?: JSONObject()).toString().toRequestBody(jsonMedia)).build()
      else -> b.method(method.uppercase(), (body ?: JSONObject()).toString().toRequestBody(jsonMedia)).build()
    }
  }

  private fun isLocalBaseUrl(baseUrl: String): Boolean {
    val url = runCatching { java.net.URI(baseUrl) }.getOrNull() ?: return false
    return url.scheme.equals("http", ignoreCase = true) &&
      url.host?.lowercase() in setOf("127.0.0.1", "localhost", "[::1]")
  }

  private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
