package com.android.zdtd.service.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.zdtd.service.R
import com.android.zdtd.service.ZdtdActions
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

internal data class MihomoSubscriptionStatusUi(
  val lastUpdatedAt: Long = 0L,
  val nextUpdateAt: Long = 0L,
  val serverCount: Int = 0,
  val contentBytes: Long = 0L,
  val lastError: String = "",
  val remoteTitle: String = "",
  val remoteIntervalMinutes: Long? = null,
  val upload: Long? = null,
  val download: Long? = null,
  val total: Long? = null,
  val expire: Long? = null,
  val webPageUrl: String = "",
  val supportUrl: String = "",
)

internal data class MihomoSubscriptionItemUi(
  val id: String,
  val name: String,
  val url: String,
  val kind: String,
  val targetPath: String,
  val enabled: Boolean,
  val basicEnabled: Boolean,
  val hwidEnabled: Boolean,
  val hwidMode: String,
  val userAgent: String,
  val updateIntervalMinutes: Long,
  val useRemoteInterval: Boolean,
  val refreshing: Boolean,
  val profiles: List<String>,
  val status: MihomoSubscriptionStatusUi,
)

private data class SubscriptionNodeUi(
  val id: String,
  val name: String,
  val protocol: String,
  val transport: String,
  val security: String,
  val server: String,
  val port: Int,
  val targets: List<String>,
)

private data class ManualImportDraft(
  val source: String = "",
  val node: SubscriptionNodeUi? = null,
  val format: String = "",
  val target: String = "",
  val profiles: List<String> = emptyList(),
  val selectedProfile: String = "",
  val newProfileName: String = "",
  val serverName: String = "",
  val previewing: Boolean = false,
  val loadingProfiles: Boolean = false,
  val saving: Boolean = false,
  val error: String = "",
)

private data class SubscriptionNodeExportUi(
  val name: String,
  val content: String,
  val format: String,
)

private data class SubscriptionLinkUi(
  val id: String,
  val nodeId: String,
  val target: String,
  val profile: String,
  val serverName: String,
  val missing: Boolean,
)

private data class SubscriptionNodesUi(
  val nodes: List<SubscriptionNodeUi> = emptyList(),
  val links: List<SubscriptionLinkUi> = emptyList(),
)

private data class SubscriptionImportDraft(
  val subscriptionId: String,
  val node: SubscriptionNodeUi,
  val target: String,
  val profiles: List<String> = emptyList(),
  val selectedProfile: String = "",
  val newProfileName: String = "",
  val serverName: String = "",
  val loadingProfiles: Boolean = true,
)

private data class SubscriptionBulkImportDraft(
  val subscriptionId: String,
  val target: String,
  val compatibleCount: Int,
  val profiles: List<String> = emptyList(),
  val selectedProfile: String = "",
  val newProfileName: String = "",
  val loadingProfiles: Boolean = true,
)

private data class MihomoSubscriptionDraft(
  val id: String? = null,
  val name: String = "",
  val url: String = "",
  val kind: String = "proxy",
  val targetPath: String = "",
  val enabled: Boolean = true,
  val basicEnabled: Boolean = false,
  val basicUsername: String = "",
  val basicPassword: String = "",
  val hwidEnabled: Boolean = false,
  val hwid: String = "",
  val hwidMode: String = "header",
  val userAgent: String = "",
  val sendDeviceHeaders: Boolean = true,
  val deviceLocale: String = Locale.getDefault().language,
  val deviceOs: String = "Android",
  val osVersion: String = Build.VERSION.RELEASE.orEmpty(),
  val deviceModel: String = Build.MODEL.orEmpty(),
  val customHeadersText: String = "",
  val content: String = "",
  val useRemoteInterval: Boolean = true,
  val updateIntervalMinutes: String = "60",
)

private fun parseStatus(obj: JSONObject?): MihomoSubscriptionStatusUi = MihomoSubscriptionStatusUi(
  lastUpdatedAt = obj?.optLong("last_updated_at", 0L) ?: 0L,
  nextUpdateAt = obj?.optLong("next_update_at", 0L) ?: 0L,
  serverCount = obj?.optInt("server_count", 0) ?: 0,
  contentBytes = obj?.optLong("content_bytes", 0L) ?: 0L,
  lastError = obj?.optString("last_error", "").orEmpty(),
  remoteTitle = obj?.optString("remote_title", "").orEmpty(),
  remoteIntervalMinutes = obj?.takeIf { it.has("remote_interval_minutes") && !it.isNull("remote_interval_minutes") }?.optLong("remote_interval_minutes"),
  upload = obj?.takeIf { it.has("upload") && !it.isNull("upload") }?.optLong("upload"),
  download = obj?.takeIf { it.has("download") && !it.isNull("download") }?.optLong("download"),
  total = obj?.takeIf { it.has("total") && !it.isNull("total") }?.optLong("total"),
  expire = obj?.takeIf { it.has("expire") && !it.isNull("expire") }?.optLong("expire"),
  webPageUrl = obj?.optString("web_page_url", "").orEmpty(),
  supportUrl = obj?.optString("support_url", "").orEmpty(),
)

private fun parseSubscriptionItem(obj: JSONObject): MihomoSubscriptionItemUi {
  val profilesArray = obj.optJSONArray("profiles") ?: JSONArray()
  val profiles = (0 until profilesArray.length()).mapNotNull { index -> profilesArray.optString(index).takeIf { it.isNotBlank() } }
  return MihomoSubscriptionItemUi(
    id = obj.optString("id"),
    name = obj.optString("name"),
    url = obj.optString("url"),
    kind = obj.optString("kind", "proxy"),
    targetPath = obj.optString("target_path", ""),
    enabled = obj.optBoolean("enabled", true),
    basicEnabled = obj.optBoolean("basic_enabled", false),
    hwidEnabled = obj.optBoolean("hwid_enabled", false),
    hwidMode = obj.optString("hwid_mode", "header"),
    userAgent = obj.optString("user_agent", ""),
    updateIntervalMinutes = obj.optLong("update_interval_minutes", 60L),
    useRemoteInterval = obj.optBoolean("use_remote_interval", true),
    refreshing = obj.optBoolean("refreshing", false),
    profiles = profiles,
    status = parseStatus(obj.optJSONObject("status")),
  )
}

private fun parseStringArray(array: JSONArray?): List<String> = if (array == null) emptyList() else
  (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }

private fun parseSubscriptionNode(node: JSONObject): SubscriptionNodeUi = SubscriptionNodeUi(
  id = node.optString("id"),
  name = node.optString("name"),
  protocol = node.optString("protocol"),
  transport = node.optString("transport"),
  security = node.optString("security"),
  server = node.optString("server"),
  port = node.optInt("port"),
  targets = parseStringArray(node.optJSONArray("targets")),
)

@Composable
private fun subscriptionErrorText(raw: String): String =
  if (raw.startsWith("HAPP_ENCRYPTED")) stringResource(R.string.mihomo_sub_happ_encrypted) else raw

private suspend fun loadSubscriptionNodes(actions: ZdtdActions, id: String): SubscriptionNodesUi? =
  suspendCancellableCoroutine { cont ->
    actions.loadJsonData("/api/subscriptions/${URLEncoder.encode(id, "UTF-8")}/nodes") { obj ->
      val nodesArray = obj?.optJSONArray("nodes")
      val importsArray = obj?.optJSONArray("imports")
      val result = if (nodesArray == null) null else SubscriptionNodesUi(
        nodes = (0 until nodesArray.length()).mapNotNull { index -> nodesArray.optJSONObject(index) }.map(::parseSubscriptionNode),
        links = if (importsArray == null) emptyList() else (0 until importsArray.length()).mapNotNull { index -> importsArray.optJSONObject(index) }.map { link ->
          SubscriptionLinkUi(
            id = link.optString("id"),
            nodeId = link.optString("node_id"),
            target = link.optString("target"),
            profile = link.optString("profile"),
            serverName = link.optString("server_name"),
            missing = link.optBoolean("missing"),
          )
        },
      )
      if (cont.isActive) cont.resume(result)
    }
  }

private suspend fun loadTargetProfiles(actions: ZdtdActions, target: String): List<String> =
  suspendCancellableCoroutine { cont ->
    actions.loadJsonData("/api/programs/${URLEncoder.encode(target, "UTF-8")}/profiles") { obj ->
      val array = obj?.optJSONArray("profiles")
      val profiles = if (array == null) emptyList() else (0 until array.length()).mapNotNull { index ->
        array.optJSONObject(index)?.optString("name")?.takeIf { it.isNotBlank() }
      }
      if (cont.isActive) cont.resume(profiles)
    }
  }

internal suspend fun loadMihomoSubscriptionItems(actions: ZdtdActions): List<MihomoSubscriptionItemUi>? =
  suspendCancellableCoroutine { cont ->
    actions.loadJsonData("/api/subscriptions") { obj ->
      val arr = obj?.optJSONArray("items")
      val result = if (arr == null) null else (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::parseSubscriptionItem) }
      if (cont.isActive) cont.resume(result)
    }
  }

@Composable
private fun ObserveMihomoSubscriptionRefresh(
  refreshing: Boolean,
  actions: ZdtdActions,
  onLoaded: (List<MihomoSubscriptionItemUi>) -> Unit,
) {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val acceptItems by rememberUpdatedState(onLoaded)
  LaunchedEffect(lifecycle, refreshing, actions) {
    if (!refreshing) return@LaunchedEffect
    lifecycle.pollUntilCompleteWhileStarted(1_000L) {
      val loaded = loadMihomoSubscriptionItems(actions) ?: return@pollUntilCompleteWhileStarted false
      acceptItems(loaded)
      loaded.any { it.refreshing }
    }
  }
}

private suspend fun loadMihomoSubscriptionDraft(actions: ZdtdActions, id: String): MihomoSubscriptionDraft? =
  suspendCancellableCoroutine { cont ->
    actions.loadJsonData("/api/subscriptions/${URLEncoder.encode(id, "UTF-8")}") { obj ->
      val s = obj?.optJSONObject("subscription")
      val headers = s?.optJSONObject("custom_headers")
      val headerText = if (headers == null) "" else headers.keys().asSequence().map { key -> "$key: ${headers.optString(key)}" }.joinToString("\n")
      val draft = s?.let {
        MihomoSubscriptionDraft(
          id = it.optString("id"),
          name = it.optString("name"),
          url = it.optString("url"),
          kind = it.optString("kind", "proxy"),
          targetPath = it.optString("target_path", ""),
          enabled = it.optBoolean("enabled", true),
          basicEnabled = it.optBoolean("basic_enabled", false),
          basicUsername = it.optString("basic_username", ""),
          basicPassword = it.optString("basic_password", ""),
          hwidEnabled = it.optBoolean("hwid_enabled", false),
          hwid = it.optString("hwid", ""),
          hwidMode = it.optString("hwid_mode", "header"),
          userAgent = it.optString("user_agent", ""),
          sendDeviceHeaders = it.optBoolean("send_device_headers", true),
          deviceLocale = it.optString("device_locale", Locale.getDefault().language),
          deviceOs = it.optString("device_os", "Android"),
          osVersion = it.optString("os_version", Build.VERSION.RELEASE.orEmpty()),
          deviceModel = it.optString("device_model", Build.MODEL.orEmpty()),
          customHeadersText = headerText,
          useRemoteInterval = it.optBoolean("use_remote_interval", true),
          updateIntervalMinutes = it.optLong("update_interval_minutes", 60L).toString(),
        )
      }
      if (cont.isActive) cont.resume(draft)
    }
  }

private fun customHeadersJson(text: String): JSONObject {
  val obj = JSONObject()
  text.lines().forEach { raw ->
    val line = raw.trim()
    if (line.isBlank() || line.startsWith("#")) return@forEach
    val idx = line.indexOf(':')
    if (idx <= 0) return@forEach
    val key = line.substring(0, idx).trim()
    val value = line.substring(idx + 1).trim()
    if (key.isNotBlank() && value.isNotBlank()) obj.put(key, value)
  }
  return obj
}

/// Unwrap `happ://add/<inner>` links the same way the daemon does: strip the
/// prefix, percent-decode once, then try a base64 payload; only http(s) inner
/// links are accepted, everything else is returned unchanged (the daemon
/// reports a precise error for unsupported happ:// links).
internal fun unwrapHappSubscriptionUrl(raw: String): String {
  val trimmed = raw.trim()
  val prefix = "happ://add/"
  if (!trimmed.startsWith(prefix, ignoreCase = true)) return trimmed
  val payload = trimmed.substring(prefix.length).trim()
  if (payload.isEmpty()) return trimmed
  fun httpUrl(candidate: String): Boolean {
    val lower = candidate.trim().lowercase(Locale.ROOT)
    return lower.startsWith("http://") || lower.startsWith("https://")
  }
  val decoded: String = run {
    if (payload.indexOf('%') >= 0) percentDecodeKeepPlus(payload).trim() else payload
  }
  if (httpUrl(decoded)) return decoded
  runCatching {
    val normalized = buildString {
      for (ch in payload) {
        when (ch) {
          ' ', '\n', '\r', '\t' -> {}
          '-' -> append('+')
          '_' -> append('/')
          else -> append(ch)
        }
      }
      val remainder = length % 4
      if (remainder != 0) repeat(4 - remainder) { append('=') }
    }
    val bytes = android.util.Base64.decode(normalized, android.util.Base64.DEFAULT)
    val text = String(bytes, Charsets.UTF_8).trim()
    if (bytes.isNotEmpty() && httpUrl(text)) text else null
  }.getOrNull()?.let { return it }
  return trimmed
}

private fun isPlainHttpUrl(raw: String): Boolean {
  val lower = raw.trim().lowercase(Locale.ROOT)
  return lower.startsWith("http://") || lower.startsWith("https://")
}

/// Percent-decode %XX escapes only, keeping '+' literal (mirrors the daemon).
private fun percentDecodeKeepPlus(raw: String): String {
  if (raw.indexOf('%') < 0) return raw
  val out = StringBuilder(raw.length)
  var index = 0
  while (index < raw.length) {
    val ch = raw[index]
    if (ch == '%' && index + 2 < raw.length) {
      val high = Character.digit(raw[index + 1], 16)
      val low = Character.digit(raw[index + 2], 16)
      if (high >= 0 && low >= 0) {
        out.append(((high shl 4) or low).toChar())
        index += 3
        continue
      }
    }
    out.append(ch)
    index += 1
  }
  return out.toString()
}

private fun draftToJson(draft: MihomoSubscriptionDraft): JSONObject = JSONObject()
  .put("name", draft.name.trim())
  .put("url", unwrapHappSubscriptionUrl(draft.url.trim()))
  .put("kind", draft.kind)
  .put("target_path", draft.targetPath.trim())
  .put("enabled", draft.enabled)
  .put("basic_enabled", draft.basicEnabled)
  .put("basic_username", draft.basicUsername.trim())
  .put("basic_password", draft.basicPassword)
  .put("hwid_enabled", draft.hwidEnabled)
  .put("hwid", draft.hwid.trim())
  .put("hwid_mode", draft.hwidMode)
  .put("user_agent", draft.userAgent.trim())
  .put("send_device_headers", draft.sendDeviceHeaders)
  .put("device_locale", draft.deviceLocale.trim())
  .put("device_os", draft.deviceOs.trim())
  .put("os_version", draft.osVersion.trim())
  .put("device_model", draft.deviceModel.trim())
  .put("custom_headers", customHeadersJson(draft.customHeadersText))
  .put("use_remote_interval", draft.useRemoteInterval)
  .put("update_interval_minutes", draft.updateIntervalMinutes.toLongOrNull()?.coerceIn(15L, 10080L) ?: 60L)

private fun formatBytes(bytes: Long?): String? {
  val v = bytes ?: return null
  if (v < 0) return null
  val units = arrayOf("B", "KB", "MB", "GB", "TB")
  var value = v.toDouble()
  var idx = 0
  while (value >= 1024.0 && idx < units.lastIndex) { value /= 1024.0; idx++ }
  return if (idx == 0) "${value.toLong()} ${units[idx]}" else String.format(Locale.US, "%.1f %s", value, units[idx])
}

private fun formatEpoch(seconds: Long): String = if (seconds <= 0L) "—" else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(seconds * 1000L))

@Composable
fun SubscriptionsScreen(
  actions: ZdtdActions,
  snackHost: SnackbarHostState,
  singBoxLxInstalled: Boolean,
  onOpenOptionalTools: () -> Unit,
  topContentPadding: Dp = 0.dp,
  bottomContentPadding: Dp = 0.dp,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val compact = rememberIsCompactWidth()
  var loading by remember { mutableStateOf(true) }
  var items by remember { mutableStateOf(emptyList<MihomoSubscriptionItemUi>()) }
  var editor by remember { mutableStateOf<MihomoSubscriptionDraft?>(null) }
  var editorLoading by remember { mutableStateOf(false) }
  var deleting by remember { mutableStateOf<MihomoSubscriptionItemUi?>(null) }
  var busyId by remember { mutableStateOf<String?>(null) }
  var nodesFor by remember { mutableStateOf<MihomoSubscriptionItemUi?>(null) }
  val nodeRequests = remember { SubscriptionNodesRequests() }
  var nodesData by remember { mutableStateOf(SubscriptionNodesUi()) }
  var nodesLoading by remember { mutableStateOf(false) }
  var importDraft by remember { mutableStateOf<SubscriptionImportDraft?>(null) }
  var importSaving by remember { mutableStateOf(false) }
  var importCreatingProfile by remember { mutableStateOf(false) }
  var bulkDraft by remember { mutableStateOf<SubscriptionBulkImportDraft?>(null) }
  var bulkSaving by remember { mutableStateOf(false) }
  var bulkCreatingProfile by remember { mutableStateOf(false) }
  var manualDraft by remember { mutableStateOf<ManualImportDraft?>(null) }
  var manualCreatingProfile by remember { mutableStateOf(false) }
  var showLxInstallRequired by rememberSaveable { mutableStateOf(false) }
  var nodeExport by remember { mutableStateOf<SubscriptionNodeExportUi?>(null) }

  fun snack(text: String) { scope.launch { snackHost.showSnackbar(text) } }
  fun reload() {
    loading = true
    scope.launch {
      val loaded = loadMihomoSubscriptionItems(actions)
      if (loaded != null) items = loaded
      loading = false
    }
  }

  LaunchedEffect(Unit) { reload() }
  ObserveMihomoSubscriptionRefresh(items.any { it.refreshing }, actions) { items = it }

  fun openNodes(item: MihomoSubscriptionItemUi) {
    val request = nodeRequests.begin()
    nodesFor = item
    nodesData = SubscriptionNodesUi()
    nodesLoading = true
    scope.launch {
      val loaded = loadSubscriptionNodes(actions, item.id)
      if (nodeRequests.accepts(request)) {
        nodesData = loaded ?: SubscriptionNodesUi()
        nodesLoading = false
      }
    }
  }

  fun ensureTargetAvailable(target: String): Boolean {
    if (target == "sing-box-lx" && !singBoxLxInstalled) {
      showLxInstallRequired = true
      return false
    }
    return true
  }

  fun createTargetProfile(target: String, requested: String, onCreated: (String?) -> Unit) {
    val name = requested.trim()
    if (name.isBlank() || !ensureTargetAvailable(target)) {
      onCreated(null)
      return
    }
    actions.createNamedProfile(target, name, onCreated)
  }

  fun beginImport(subscriptionId: String, node: SubscriptionNodeUi, target: String) {
    if (!ensureTargetAvailable(target)) return
    importDraft = SubscriptionImportDraft(
      subscriptionId = subscriptionId,
      node = node,
      target = target,
      serverName = node.name,
    )
    scope.launch {
      val profiles = loadTargetProfiles(actions, target)
      importDraft = importDraft?.takeIf { it.node.id == node.id && it.target == target }?.copy(
        profiles = profiles,
        selectedProfile = profiles.firstOrNull().orEmpty(),
        loadingProfiles = false,
      )
    }
  }

  fun beginBulkImport(subscriptionId: String, data: SubscriptionNodesUi, target: String) {
    if (!ensureTargetAvailable(target)) return
    val compatibleCount = data.nodes.count { target in it.targets }
    if (compatibleCount <= 0) return
    bulkDraft = SubscriptionBulkImportDraft(
      subscriptionId = subscriptionId,
      target = target,
      compatibleCount = compatibleCount,
    )
    scope.launch {
      val profiles = loadTargetProfiles(actions, target)
      bulkDraft = bulkDraft?.takeIf { it.subscriptionId == subscriptionId && it.target == target }?.copy(
        profiles = profiles,
        selectedProfile = profiles.firstOrNull().orEmpty(),
        loadingProfiles = false,
      )
    }
  }

  fun selectManualTarget(target: String) {
    val current = manualDraft ?: return
    if (!ensureTargetAvailable(target)) return
    manualDraft = current.copy(target = target, profiles = emptyList(), selectedProfile = "", loadingProfiles = true, error = "")
    scope.launch {
      val profiles = loadTargetProfiles(actions, target)
      manualDraft = manualDraft?.takeIf { it.node?.id == current.node?.id && it.target == target }?.copy(
        profiles = profiles,
        selectedProfile = profiles.firstOrNull().orEmpty(),
        loadingProfiles = false,
      )
    }
  }

  fun previewManualImport() {
    val draft = manualDraft ?: return
    if (draft.source.isBlank()) return
    manualDraft = draft.copy(previewing = true, error = "", node = null, profiles = emptyList(), selectedProfile = "")
    actions.postJsonResult(
      "/api/subscription-import/preview",
      JSONObject().put("content", draft.source),
    ) { result ->
      val node = result?.optJSONObject("node")?.let(::parseSubscriptionNode)
      val target = node?.targets?.firstOrNull().orEmpty()
      if (node == null || target.isBlank()) {
        manualDraft = draft.copy(error = context.getString(R.string.subscription_manual_unrecognized))
        return@postJsonResult
      }
      val lxMissing = target == "sing-box-lx" && !singBoxLxInstalled
      manualDraft = draft.copy(
        node = node,
        format = result.optString("format"),
        target = target,
        serverName = node.name,
        previewing = false,
        loadingProfiles = !lxMissing,
        error = "",
      )
      if (lxMissing) {
        showLxInstallRequired = true
      } else {
        scope.launch {
          val profiles = loadTargetProfiles(actions, target)
          manualDraft = manualDraft?.takeIf { it.node?.id == node.id && it.target == target }?.copy(
            profiles = profiles,
            selectedProfile = profiles.firstOrNull().orEmpty(),
            loadingProfiles = false,
          )
        }
      }
    }
  }

  fun openNodeConfig(subscription: MihomoSubscriptionItemUi, node: SubscriptionNodeUi) {
    val path = "/api/subscriptions/${URLEncoder.encode(subscription.id, "UTF-8")}/nodes/${URLEncoder.encode(node.id, "UTF-8")}/export"
    actions.loadJsonData(path) { result ->
      val content = result?.optString("content").orEmpty()
      if (content.isBlank()) {
        snack(context.getString(R.string.subscription_copy_failed))
      } else {
        nodeExport = SubscriptionNodeExportUi(
          name = result?.optString("name").orEmpty().ifBlank { node.name },
          content = content,
          format = result?.optString("format").orEmpty(),
        )
      }
    }
  }

  manualDraft?.let { draft ->
    ManualSubscriptionImportDialog(
      draft = draft,
      creatingProfile = manualCreatingProfile,
      singBoxLxInstalled = singBoxLxInstalled,
      onChange = { manualDraft = it },
      onTargetChange = ::selectManualTarget,
      onCreateProfile = { requested ->
        manualDraft?.let { current ->
          manualCreatingProfile = true
          createTargetProfile(current.target, requested) { created ->
            manualCreatingProfile = false
            if (created == null) {
              snack(context.getString(R.string.subscription_profile_create_failed))
            } else {
              scope.launch {
                val profiles = loadTargetProfiles(actions, current.target)
                manualDraft = manualDraft?.takeIf { it.target == current.target }?.copy(
                  profiles = profiles, selectedProfile = created, newProfileName = "", loadingProfiles = false,
                )
                snack(context.getString(R.string.subscription_profile_created, created))
              }
            }
          }
        }
      },
      onPaste = {
        val text = runCatching {
          val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        }.getOrDefault("")
        if (text.isNotBlank()) manualDraft = ManualImportDraft(source = text)
      },
      onPreview = ::previewManualImport,
      onImport = {
        val current = manualDraft
        if (current != null && ensureTargetAvailable(current.target)) {
          manualDraft = current.copy(saving = true, error = "")
          val payload = JSONObject()
            .put("content", current.source)
            .put("target", current.target)
            .put("profile", current.selectedProfile)
            .put("server_name", current.serverName)
          actions.postJsonResult("/api/subscription-import", payload) { result ->
            if (result != null) {
              manualDraft = null
              snack(context.getString(R.string.subscription_import_success))
            } else {
              manualDraft = current.copy(saving = false, error = context.getString(R.string.subscription_import_failed))
            }
          }
        }
      },
      onDismiss = { if (!draft.saving && !draft.previewing) manualDraft = null },
    )
  }

  nodesFor?.let { subscription ->
    SubscriptionNodesDialog(
      subscription = subscription,
      data = nodesData,
      loading = nodesLoading,
      onDismiss = {
        if (!importSaving) {
          nodeRequests.dismiss()
          nodesFor = null
        }
      },
      singBoxLxInstalled = singBoxLxInstalled,
      onImport = { node, target -> beginImport(subscription.id, node, target) },
      onBulkImport = { target -> beginBulkImport(subscription.id, nodesData, target) },
      onCopy = { node -> openNodeConfig(subscription, node) },
      onDetach = { link ->
        actions.deleteJsonPath("/api/subscription-links/${URLEncoder.encode(link.id, "UTF-8")}") { ok ->
          if (ok) {
            // A delayed detach response must not reopen a closed or different dialog.
            nodesFor?.takeIf { it.id == subscription.id }?.let(::openNodes)
          } else {
            snack(context.getString(R.string.subscription_detach_failed))
          }
        }
      },
    )
  }

  nodeExport?.let { exported ->
    SubscriptionNodeExportDialog(
      exported = exported,
      onCopy = {
        runCatching {
          val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          clipboard.setPrimaryClip(ClipData.newPlainText(exported.name, exported.content))
        }.onSuccess {
          snack(context.getString(R.string.copied))
        }.onFailure {
          snack(context.getString(R.string.subscription_copy_failed))
        }
      },
      onDismiss = { nodeExport = null },
    )
  }

  importDraft?.let { draft ->
    SubscriptionImportDialog(
      draft = draft,
      saving = importSaving,
      creatingProfile = importCreatingProfile,
      onChange = { importDraft = it },
      onCreateProfile = { requested ->
        importDraft?.let { current ->
          importCreatingProfile = true
          createTargetProfile(current.target, requested) { created ->
            importCreatingProfile = false
            if (created == null) {
              snack(context.getString(R.string.subscription_profile_create_failed))
            } else {
              scope.launch {
                val profiles = loadTargetProfiles(actions, current.target)
                importDraft = importDraft?.takeIf { it.target == current.target }?.copy(
                  profiles = profiles, selectedProfile = created, newProfileName = "", loadingProfiles = false,
                )
                snack(context.getString(R.string.subscription_profile_created, created))
              }
            }
          }
        }
      },
      onDismiss = { if (!importSaving && !importCreatingProfile) importDraft = null },
      onSave = { current ->
        if (ensureTargetAvailable(current.target)) {
          importSaving = true
          val path = "/api/subscriptions/${URLEncoder.encode(current.subscriptionId, "UTF-8")}/nodes/${URLEncoder.encode(current.node.id, "UTF-8")}/import"
          val payload = JSONObject()
            .put("target", current.target)
            .put("profile", current.selectedProfile)
            .put("server_name", current.serverName)
          actions.postJsonData(path, payload) { ok ->
            importSaving = false
            if (ok) {
              importDraft = null
              nodesFor?.let(::openNodes)
              snack(context.getString(R.string.subscription_import_success))
            } else {
              snack(context.getString(R.string.subscription_import_failed))
            }
          }
        }
      },
    )
  }

  bulkDraft?.let { draft ->
    SubscriptionBulkImportDialog(
      draft = draft,
      saving = bulkSaving,
      creatingProfile = bulkCreatingProfile,
      onChange = { bulkDraft = it },
      onCreateProfile = { requested ->
        bulkDraft?.let { current ->
          bulkCreatingProfile = true
          createTargetProfile(current.target, requested) { created ->
            bulkCreatingProfile = false
            if (created == null) {
              snack(context.getString(R.string.subscription_profile_create_failed))
            } else {
              scope.launch {
                val profiles = loadTargetProfiles(actions, current.target)
                bulkDraft = bulkDraft?.takeIf { it.target == current.target }?.copy(
                  profiles = profiles, selectedProfile = created, newProfileName = "", loadingProfiles = false,
                )
                snack(context.getString(R.string.subscription_profile_created, created))
              }
            }
          }
        }
      },
      onDismiss = { if (!bulkSaving && !bulkCreatingProfile) bulkDraft = null },
      onSave = { current ->
        if (ensureTargetAvailable(current.target)) {
          bulkSaving = true
          val path = "/api/subscriptions/${URLEncoder.encode(current.subscriptionId, "UTF-8")}/nodes/import-bulk"
          val payload = JSONObject().put("target", current.target).put("profile", current.selectedProfile)
          actions.postJsonResult(path, payload) { response ->
            bulkSaving = false
            val result = response?.optJSONObject("result")
            if (result == null) {
              snack(context.getString(R.string.subscription_bulk_import_failed))
            } else {
              val imported = result.optInt("imported")
              val skipped = result.optInt("skipped")
              val failed = result.optInt("failed")
              bulkDraft = null
              nodesFor?.let(::openNodes)
              snack(context.getString(R.string.subscription_bulk_import_result, imported, skipped, failed))
            }
          }
        }
      },
    )
  }

  if (showLxInstallRequired) {
    SingBoxLxInstallRequiredDialog(
      onDismiss = { showLxInstallRequired = false },
      onOpenOptionalTools = {
        showLxInstallRequired = false
        onOpenOptionalTools()
      },
    )
  }

  if (editor != null) {
    MihomoSubscriptionEditorDialog(
      actions = actions,
      draft = editor!!,
      saving = editorLoading,
      onDismiss = { if (!editorLoading) editor = null },
      onSave = { draft ->
        editorLoading = true
        val body = draftToJson(draft)
        val id = draft.id
        if (id == null) {
          actions.postJsonData("/api/subscriptions", body) { ok ->
            editorLoading = false
            if (ok) { editor = null; reload(); snack(context.getString(R.string.mihomo_sub_saved)) }
            else snack(context.getString(R.string.save_failed))
          }
        } else {
          actions.saveJsonData("/api/subscriptions/${URLEncoder.encode(id, "UTF-8")}", body) { ok ->
            editorLoading = false
            if (ok) { editor = null; reload(); snack(context.getString(R.string.mihomo_sub_saved)) }
            else snack(context.getString(R.string.save_failed))
          }
        }
      },
    )
  }

  deleting?.let { item ->
    AlertDialog(
      onDismissRequest = { deleting = null },
      title = { Text(stringResource(R.string.mihomo_sub_delete_title)) },
      text = { Text(stringResource(R.string.mihomo_sub_delete_message, item.name)) },
      confirmButton = {
        Button(onClick = {
          busyId = item.id
          deleting = null
          actions.deleteJsonPath("/api/subscriptions/${URLEncoder.encode(item.id, "UTF-8")}") { ok ->
            busyId = null
            if (ok) reload() else snack(context.getString(R.string.delete_failed))
          }
        }) { Text(stringResource(R.string.action_delete)) }
      },
      dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.action_cancel)) } },
    )
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    contentPadding = rememberScreenContentPadding(topContentPadding, bottomContentPadding),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    item {
      SubscriptionsHeaderCard(
        items = items,
        loading = loading,
        onAdd = { editor = MihomoSubscriptionDraft() },
        onImport = { manualDraft = ManualImportDraft() },
        onRefreshAll = {
          busyId = "__all__"
          actions.postJsonData("/api/subscriptions/refresh-all", JSONObject()) { _ ->
            busyId = null
            reload()
          }
        },
      )
    }
    if (loading && items.isEmpty()) {
      item {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.76f))) {
          Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.common_loading))
          }
        }
      }
    } else if (items.isEmpty()) {
      item {
        MihomoSectionCard(
          title = stringResource(R.string.mihomo_sub_empty_title),
          desc = stringResource(R.string.mihomo_sub_empty_desc),
          icon = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
        )
      }
    }
    items(items, key = { it.id }) { item ->
      MihomoSubscriptionCard(
        item = item,
        busy = busyId == item.id || item.refreshing,
        onToggle = { enabled ->
          busyId = item.id
          actions.saveJsonData(
            "/api/subscriptions/${URLEncoder.encode(item.id, "UTF-8")}/enabled",
            JSONObject().put("enabled", enabled),
          ) { ok ->
            busyId = null
            if (ok) reload() else snack(context.getString(R.string.save_failed))
          }
        },
        onRefresh = {
          busyId = item.id
          actions.postJsonData("/api/subscriptions/${URLEncoder.encode(item.id, "UTF-8")}/refresh", JSONObject()) { _ ->
            busyId = null
            reload()
          }
        },
        onEdit = {
          if (!editorLoading) {
            editorLoading = true
            scope.launch {
              val draft = loadMihomoSubscriptionDraft(actions, item.id)
              editorLoading = false
              if (draft != null) editor = draft else snack(context.getString(R.string.load_failed))
            }
          }
        },
        onDelete = { deleting = item },
        onOpenNodes = { openNodes(item) },
      )
    }
  }
}

@Composable
private fun SubscriptionsHeaderCard(
  items: List<MihomoSubscriptionItemUi>,
  loading: Boolean,
  onAdd: () -> Unit,
  onImport: () -> Unit,
  onRefreshAll: () -> Unit,
) {
  val active = items.count { it.enabled }
  val servers = items.filter { it.enabled }.sumOf { it.status.serverCount }
  MihomoSectionCard(
    title = stringResource(R.string.subscriptions_title),
    desc = stringResource(R.string.mihomo_subscriptions_summary, items.size, active, servers),
    accent = MaterialTheme.colorScheme.primary,
    icon = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
  ) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(onClick = onAdd, modifier = Modifier.weight(1f)) {
        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.mihomo_sub_add))
      }
      OutlinedButton(onClick = onRefreshAll, enabled = !loading, modifier = Modifier.weight(1f)) {
        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.mihomo_sub_refresh_all))
      }
    }
    OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
      Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
      Text(stringResource(R.string.subscription_manual_import))
    }
  }
}

@Composable
private fun MihomoSubscriptionCard(
  item: MihomoSubscriptionItemUi,
  busy: Boolean,
  onToggle: (Boolean) -> Unit,
  onRefresh: () -> Unit,
  onEdit: () -> Unit,
  onDelete: () -> Unit,
  onOpenNodes: () -> Unit,
) {
  val status = item.status
  val ok = status.lastError.isBlank() && status.lastUpdatedAt > 0L
  val accent = when {
    !item.enabled -> MaterialTheme.colorScheme.outline
    status.lastError.isNotBlank() -> MaterialTheme.colorScheme.error
    ok -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.tertiary
  }
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.extraLarge,
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.22f)),
    tonalElevation = 1.dp,
  ) {
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = androidx.compose.foundation.shape.CircleShape, color = accent.copy(alpha = 0.14f), contentColor = accent) {
          Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp) else Icon(Icons.Filled.CloudDownload, contentDescription = null)
          }
        }
        Column(Modifier.weight(1f)) {
          Text(item.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(
            when {
              !item.enabled -> stringResource(R.string.mihomo_sub_state_disabled)
              status.lastError.isNotBlank() -> stringResource(R.string.mihomo_sub_state_error)
              status.lastUpdatedAt > 0 -> stringResource(R.string.mihomo_sub_state_ready)
              else -> stringResource(R.string.mihomo_sub_state_waiting)
            },
            style = MaterialTheme.typography.bodySmall,
            color = accent,
          )
        }
        Switch(checked = item.enabled, onCheckedChange = onToggle, enabled = !busy)
      }

      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SubscriptionMetric(stringResource(R.string.mihomo_sub_servers), status.serverCount.toString(), Modifier.weight(1f))
        SubscriptionMetric(stringResource(R.string.mihomo_sub_profiles), item.profiles.size.toString(), Modifier.weight(1f))
        SubscriptionMetric(stringResource(R.string.mihomo_sub_interval), "${status.remoteIntervalMinutes ?: item.updateIntervalMinutes}m", Modifier.weight(1f))
      }

      val used = listOfNotNull(status.upload, status.download).sum()
      val traffic = if (status.total != null && status.total > 0L) {
        "${formatBytes(used)} / ${formatBytes(status.total)}"
      } else formatBytes(used.takeIf { it > 0 })
      if (traffic != null || status.expire != null) {
        Text(
          listOfNotNull(
            traffic?.let { stringResource(R.string.mihomo_sub_traffic_value, it) },
            status.expire?.takeIf { it > 0 }?.let { stringResource(R.string.mihomo_sub_expire_value, formatEpoch(it)) },
          ).joinToString("  •  "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
        )
      }
      if (item.profiles.isNotEmpty()) {
        Text(
          stringResource(R.string.mihomo_sub_used_by, item.profiles.joinToString(", ")),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
          maxLines = 2,
        )
      }
      if (status.lastError.isNotBlank()) {
        Surface(
          color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.44f),
          shape = MaterialTheme.shapes.medium,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.20f)),
        ) {
          Text(subscriptionErrorText(status.lastError), Modifier.fillMaxWidth().padding(10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
      } else if (status.lastUpdatedAt > 0) {
        Text(stringResource(R.string.mihomo_sub_updated_value, formatEpoch(status.lastUpdatedAt)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f))
      }

      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onOpenNodes, enabled = !busy && status.serverCount > 0) {
          Text(stringResource(R.string.subscription_view_servers))
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onRefresh, enabled = item.enabled && !busy) { Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.mihomo_sub_refresh)) }
        IconButton(onClick = onEdit, enabled = !busy) { Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.action_edit)) }
        IconButton(onClick = onDelete, enabled = !busy) { Icon(Icons.Filled.DeleteOutline, contentDescription = stringResource(R.string.action_delete), tint = MaterialTheme.colorScheme.error) }
      }
    }
  }
}

@Composable
private fun SubscriptionMetric(label: String, value: String, modifier: Modifier = Modifier) {
  Surface(modifier = modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f)) {
    Column(Modifier.padding(horizontal = 9.dp, vertical = 7.dp)) {
      Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
      Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f), maxLines = 1)
    }
  }
}

@Composable
private fun subscriptionTargetLabel(target: String): String = when (target) {
  "sing-box" -> "sing-box"
  "hysteria2" -> "Hysteria2"
  "wireproxy" -> "WireProxy"
  else -> target
}

@Composable
private fun SubscriptionNodesDialog(
  subscription: MihomoSubscriptionItemUi,
  data: SubscriptionNodesUi,
  loading: Boolean,
  onDismiss: () -> Unit,
  singBoxLxInstalled: Boolean,
  onImport: (SubscriptionNodeUi, String) -> Unit,
  onBulkImport: (String) -> Unit,
  onCopy: (SubscriptionNodeUi) -> Unit,
  onDetach: (SubscriptionLinkUi) -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Column {
        Text(subscription.name)
        Text(
          stringResource(R.string.subscription_servers_count, data.nodes.size),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
        )
      }
    },
    text = {
      if (loading) {
        Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
          CircularProgressIndicator()
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          val missing = data.links.filter { it.missing }
          if (missing.isNotEmpty()) {
            item(key = "missing") {
              Surface(
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.46f),
                shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.22f)),
              ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                  Text(stringResource(R.string.subscription_missing_title), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                  missing.forEach { link ->
                    Text(
                      "${subscriptionTargetLabel(link.target)} · ${link.profile} / ${link.serverName}",
                      style = MaterialTheme.typography.bodySmall,
                    )
                    Text(stringResource(R.string.subscription_local_copy_saved), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { onDetach(link) }) { Text(stringResource(R.string.subscription_detach)) }
                  }
                }
              }
            }
          }
          val bulkTargets = data.nodes.flatMap { it.targets }.distinct().sortedWith(compareBy<String> {
            when (it) {
              "sing-box" -> 0
              "sing-box-lx" -> 1
              "hysteria2" -> 2
              "wireproxy" -> 3
              else -> 9
            }
          }.thenBy { it })
          if (bulkTargets.isNotEmpty()) {
            item(key = "bulk-import") {
              Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.32f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f)),
              ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                  Text(stringResource(R.string.subscription_bulk_import_section), fontWeight = FontWeight.Bold)
                  Text(
                    stringResource(R.string.subscription_bulk_import_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.64f),
                  )
                  bulkTargets.forEach { target ->
                    val count = data.nodes.count { target in it.targets }
                    OutlinedButton(
                      onClick = { onBulkImport(target) },
                      modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
                    ) {
                      val label = stringResource(R.string.subscription_bulk_import_to, subscriptionTargetLabel(target), count)
                      Text(if (target == "sing-box-lx" && !singBoxLxInstalled) "$label · ${stringResource(R.string.subscription_install_required_short)}" else label)
                    }
                  }
                }
              }
            }
          }
          if (data.nodes.isEmpty()) {
            item { Text(stringResource(R.string.subscription_nodes_empty)) }
          }
          items(data.nodes, key = { it.id }) { node ->
            val links = data.links.filter { it.nodeId == node.id && !it.missing }
            Surface(
              shape = MaterialTheme.shapes.large,
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f)),
            ) {
              Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(node.name, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                  listOf(node.protocol, node.transport, node.security)
                    .filter { it.isNotBlank() }
                    .distinctBy { it.lowercase(Locale.ROOT) }
                    .joinToString(" · ") { it.uppercase(Locale.ROOT) },
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.primary,
                )
                if (node.server.isNotBlank()) {
                  Text(
                    if (node.port > 0) "${node.server}:${node.port}" else node.server,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.70f),
                  )
                }
                val lxOnly = "sing-box-lx" in node.targets && "sing-box" !in node.targets
                if (lxOnly) {
                  Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.56f),
                  ) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 6.dp)) {
                      Text(stringResource(R.string.subscription_lx_required_badge), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                      Text(
                        stringResource(if (singBoxLxInstalled) R.string.subscription_lx_required_hint else R.string.subscription_lx_not_installed_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.64f),
                      )
                    }
                  }
                }
                links.forEach { link ->
                  Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)) {
                    Row(
                      Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 5.dp),
                      verticalAlignment = Alignment.CenterVertically,
                    ) {
                      Text(
                        stringResource(R.string.subscription_linked_to, subscriptionTargetLabel(link.target), link.profile, link.serverName),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f),
                      )
                      TextButton(onClick = { onDetach(link) }) { Text(stringResource(R.string.subscription_detach)) }
                    }
                  }
                }
                node.targets.forEach { target ->
                  OutlinedButton(
                    onClick = { onImport(node, target) },
                    modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
                  ) {
                    val label = stringResource(R.string.subscription_add_to_target, subscriptionTargetLabel(target))
                    Text(if (target == "sing-box-lx" && !singBoxLxInstalled) "$label · ${stringResource(R.string.subscription_install_required_short)}" else label)
                  }
                }
                OutlinedButton(onClick = { onCopy(node) }, modifier = Modifier.fillMaxWidth()) {
                  Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(Modifier.width(6.dp))
                  Text(stringResource(R.string.subscription_copy_config))
                }
                if (node.targets.isEmpty()) {
                  Text(
                    stringResource(R.string.subscription_unsupported_node),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                  )
                }
              }
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
  )
}

@Composable
private fun ManualSubscriptionImportDialog(
  draft: ManualImportDraft,
  creatingProfile: Boolean,
  singBoxLxInstalled: Boolean,
  onChange: (ManualImportDraft) -> Unit,
  onTargetChange: (String) -> Unit,
  onCreateProfile: (String) -> Unit,
  onPaste: () -> Unit,
  onPreview: () -> Unit,
  onImport: () -> Unit,
  onDismiss: () -> Unit,
) {
  val busy = draft.previewing || draft.saving || creatingProfile
  val valid = draft.node != null && draft.selectedProfile.isNotBlank() && draft.serverName.isNotBlank() && !draft.loadingProfiles
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.subscription_manual_import)) },
    text = {
      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 590.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        item {
          Text(
            stringResource(R.string.subscription_manual_import_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
          )
        }
        item {
          OutlinedTextField(
            value = draft.source,
            onValueChange = { value ->
              onChange(ManualImportDraft(source = value.take(4 * 1024 * 1024)))
            },
            label = { Text(stringResource(R.string.subscription_manual_source)) },
            minLines = 5,
            maxLines = 10,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
          )
        }
        item {
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPaste, enabled = !busy, modifier = Modifier.weight(1f).tvFocusHighlight(MaterialTheme.shapes.large, !busy)) {
              Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(5.dp))
              Text(stringResource(R.string.subscription_paste))
            }
            Button(onClick = onPreview, enabled = draft.source.isNotBlank() && !busy, modifier = Modifier.weight(1f).tvFocusHighlight(MaterialTheme.shapes.large, draft.source.isNotBlank() && !busy)) {
              if (draft.previewing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
              else Text(stringResource(R.string.subscription_recognize))
            }
          }
        }
        if (draft.error.isNotBlank()) {
          item { Text(draft.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        draft.node?.let { node ->
          item {
            Surface(
              shape = MaterialTheme.shapes.large,
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
            ) {
              Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(node.name, fontWeight = FontWeight.Bold)
                Text(
                  listOf(node.protocol, node.transport, node.security).filter { it.isNotBlank() }.distinct()
                    .joinToString(" · ") { it.uppercase(Locale.ROOT) },
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.primary,
                )
                if (node.server.isNotBlank()) Text("${node.server}:${node.port}", style = MaterialTheme.typography.bodySmall)
              }
            }
          }
          item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text(stringResource(R.string.subscription_target_choice), style = MaterialTheme.typography.labelLarge)
              node.targets.forEach { target ->
                FilterChip(
                  selected = target == draft.target,
                  onClick = { onTargetChange(target) },
                  label = {
                    val label = subscriptionTargetLabel(target)
                    Text(if (target == "sing-box-lx" && !singBoxLxInstalled) "$label · ${stringResource(R.string.subscription_install_required_short)}" else label)
                  },
                  modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
                )
              }
            }
          }
          item { Text(stringResource(R.string.subscription_choose_profile), style = MaterialTheme.typography.labelLarge) }
          if (draft.loadingProfiles) {
            item { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) }
          } else if (draft.profiles.isEmpty()) {
            item { Text(stringResource(R.string.subscription_no_target_profiles), color = MaterialTheme.colorScheme.error) }
          } else {
            items(draft.profiles, key = { it }) { profile ->
              FilterChip(
                selected = profile == draft.selectedProfile,
                onClick = { onChange(draft.copy(selectedProfile = profile)) },
                label = { Text(profile) },
                modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
              )
            }
          }
          item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
              OutlinedTextField(
                value = draft.newProfileName,
                onValueChange = { onChange(draft.copy(newProfileName = it)) },
                label = { Text(stringResource(R.string.subscription_new_profile_name)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
              )
              OutlinedButton(
                onClick = { onCreateProfile(draft.newProfileName) },
                enabled = draft.newProfileName.isNotBlank() && !busy,
                modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large),
              ) {
                if (creatingProfile) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.subscription_create_profile))
              }
            }
          }
          item {
            OutlinedTextField(
              value = draft.serverName,
              onValueChange = { onChange(draft.copy(serverName = it)) },
              label = { Text(stringResource(R.string.subscription_local_server_name)) },
              singleLine = true,
              enabled = !busy,
              modifier = Modifier.fillMaxWidth(),
            )
          }
        }
      }
    },
    confirmButton = {
      Button(onClick = onImport, enabled = valid && !busy, modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large, valid && !busy)) {
        if (draft.saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else Text(stringResource(R.string.subscription_import_action))
      }
    },
    dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large, !busy)) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@Composable
private fun SubscriptionNodeExportDialog(
  exported: SubscriptionNodeExportUi,
  onCopy: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Column {
        Text(exported.name)
        if (exported.format.isNotBlank()) {
          Text(
            exported.format.uppercase(Locale.ROOT),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }
    },
    text = {
      Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.20f)),
      ) {
        SelectionContainer {
          LazyColumn(Modifier.fillMaxWidth().heightIn(max = 500.dp).padding(12.dp)) {
            item { Text(exported.content, style = MaterialTheme.typography.bodySmall) }
          }
        }
      }
    },
    confirmButton = {
      Button(onClick = onCopy) {
        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.subscription_copy_config))
      }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
  )
}

@Composable
private fun SubscriptionImportDialog(
  draft: SubscriptionImportDraft,
  saving: Boolean,
  creatingProfile: Boolean,
  onChange: (SubscriptionImportDraft) -> Unit,
  onCreateProfile: (String) -> Unit,
  onDismiss: () -> Unit,
  onSave: (SubscriptionImportDraft) -> Unit,
) {
  val busy = saving || creatingProfile
  val valid = !draft.loadingProfiles && draft.selectedProfile.isNotBlank() && draft.serverName.isNotBlank()
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.subscription_import_title, subscriptionTargetLabel(draft.target))) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(draft.node.name, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.subscription_choose_profile), style = MaterialTheme.typography.labelLarge)
        if (draft.loadingProfiles) {
          CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else if (draft.profiles.isEmpty()) {
          Text(stringResource(R.string.subscription_no_target_profiles), color = MaterialTheme.colorScheme.error)
        } else {
          LazyColumn(Modifier.fillMaxWidth().heightIn(max = 160.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items(draft.profiles, key = { it }) { profile ->
              FilterChip(
                selected = profile == draft.selectedProfile,
                onClick = { onChange(draft.copy(selectedProfile = profile)) },
                label = { Text(profile) },
                modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
              )
            }
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          OutlinedTextField(
            value = draft.newProfileName,
            onValueChange = { onChange(draft.copy(newProfileName = it)) },
            label = { Text(stringResource(R.string.subscription_new_profile_name)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.weight(1f),
          )
          OutlinedButton(
            onClick = { onCreateProfile(draft.newProfileName) },
            enabled = draft.newProfileName.isNotBlank() && !busy,
            modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large),
          ) {
            if (creatingProfile) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(stringResource(R.string.subscription_create_profile))
          }
        }
        OutlinedTextField(
          value = draft.serverName,
          onValueChange = { onChange(draft.copy(serverName = it)) },
          label = { Text(stringResource(R.string.subscription_local_server_name)) },
          supportingText = { Text(stringResource(R.string.subscription_server_name_hint)) },
          singleLine = true,
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    },
    confirmButton = {
      Button(onClick = { onSave(draft) }, enabled = valid && !busy, modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large)) {
        if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.subscription_import_action))
      }
    },
    dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large)) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@Composable
private fun SubscriptionBulkImportDialog(
  draft: SubscriptionBulkImportDraft,
  saving: Boolean,
  creatingProfile: Boolean,
  onChange: (SubscriptionBulkImportDraft) -> Unit,
  onCreateProfile: (String) -> Unit,
  onDismiss: () -> Unit,
  onSave: (SubscriptionBulkImportDraft) -> Unit,
) {
  val busy = saving || creatingProfile
  val valid = !draft.loadingProfiles && draft.selectedProfile.isNotBlank()
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.subscription_bulk_import_title, subscriptionTargetLabel(draft.target))) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          stringResource(R.string.subscription_bulk_import_count, draft.compatibleCount),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
        )
        Text(stringResource(R.string.subscription_choose_profile), style = MaterialTheme.typography.labelLarge)
        if (draft.loadingProfiles) {
          CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else if (draft.profiles.isEmpty()) {
          Text(stringResource(R.string.subscription_no_target_profiles), color = MaterialTheme.colorScheme.error)
        } else {
          LazyColumn(Modifier.fillMaxWidth().heightIn(max = 180.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items(draft.profiles, key = { it }) { profile ->
              FilterChip(
                selected = profile == draft.selectedProfile,
                onClick = { onChange(draft.copy(selectedProfile = profile)) },
                label = { Text(profile) },
                modifier = Modifier.fillMaxWidth().tvFocusHighlight(MaterialTheme.shapes.large),
              )
            }
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          OutlinedTextField(
            value = draft.newProfileName,
            onValueChange = { onChange(draft.copy(newProfileName = it)) },
            label = { Text(stringResource(R.string.subscription_new_profile_name)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.weight(1f),
          )
          OutlinedButton(
            onClick = { onCreateProfile(draft.newProfileName) },
            enabled = draft.newProfileName.isNotBlank() && !busy,
            modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large),
          ) {
            if (creatingProfile) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(stringResource(R.string.subscription_create_profile))
          }
        }
        Text(
          stringResource(R.string.subscription_bulk_import_naming_hint),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = { onSave(draft) },
        enabled = valid && !busy,
        modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large),
      ) {
        if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else Text(stringResource(R.string.subscription_import_action))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight(MaterialTheme.shapes.large)) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun MihomoSubscriptionEditorDialog(
  actions: ZdtdActions,
  draft: MihomoSubscriptionDraft,
  saving: Boolean,
  onDismiss: () -> Unit,
  onSave: (MihomoSubscriptionDraft) -> Unit,
) {
  val context = LocalContext.current
  var state by remember(draft) { mutableStateOf(draft) }
  var preview by remember { mutableStateOf<List<SubscriptionNodeUi>>(emptyList()) }
  var previewing by remember { mutableStateOf(false) }
  var previewError by remember { mutableStateOf("") }
  val valid = state.name.trim().isNotBlank() &&
    (state.url.trim().startsWith("http://") ||
      state.url.trim().startsWith("https://") ||
      unwrapHappSubscriptionUrl(state.url.trim()).let(::isPlainHttpUrl)) &&
    (state.kind != "file" || state.targetPath.isNotBlank()) &&
    (!state.hwidEnabled || state.hwid.trim().isNotBlank()) &&
    (!state.basicEnabled || state.basicUsername.trim().isNotBlank()) &&
    (state.updateIntervalMinutes.toLongOrNull() ?: 0L) in 15L..10080L

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(if (draft.id == null) R.string.mihomo_sub_add_title else R.string.mihomo_sub_edit_title)) },
    text = {
      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 590.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        item {
          OutlinedTextField(state.name, { state = state.copy(name = it.take(80)) }, label = { Text(stringResource(R.string.mihomo_sub_name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        }
        item {
          OutlinedTextField(state.url, { state = state.copy(url = it.trim().take(2048)) }, label = { Text(stringResource(R.string.mihomo_sub_url)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        }
        item {
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
              selected = state.kind != "file",
              onClick = { state = state.copy(kind = "proxy") },
              label = { Text(stringResource(R.string.subscription_kind_proxy)) },
            )
            FilterChip(
              selected = state.kind == "file",
              onClick = { state = state.copy(kind = "file") },
              label = { Text(stringResource(R.string.subscription_kind_file)) },
            )
          }
          if (state.kind == "file") {
            OutlinedTextField(
              value = state.targetPath,
              onValueChange = { state = state.copy(targetPath = it.trim().take(512)) },
              label = { Text(stringResource(R.string.subscription_target_path)) },
              supportingText = { Text(stringResource(R.string.subscription_target_path_hint)) },
              modifier = Modifier.fillMaxWidth(),
              singleLine = true,
            )
          }
        }
        item {
          if (state.kind == "proxy") {
          OutlinedTextField(
            value = state.content,
            onValueChange = { state = state.copy(content = it.take(4 * 1024 * 1024)) },
            label = { Text(stringResource(R.string.mihomo_sub_content_label)) },
            supportingText = { Text(stringResource(R.string.mihomo_sub_content_hint)) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 8,
          )
          Button(
            enabled = !previewing && state.content.isNotBlank(),
            onClick = {
              previewing = true
              previewError = ""
              actions.postJsonResult(
                "/api/subscriptions/preview",
                JSONObject().put("content", state.content),
              ) { obj ->
                previewing = false
                val nodes = obj?.optJSONArray("nodes")
                if (nodes == null) {
                  preview = emptyList()
                  previewError = obj?.optString("error", "").orEmpty()
                    .ifBlank { context.getString(R.string.mihomo_sub_preview_failed) }
                } else {
                  preview = (0 until nodes.length()).mapNotNull { index ->
                    nodes.optJSONObject(index)?.let(::parseSubscriptionNode)
                  }
                }
              }
            },
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(stringResource(if (previewing) R.string.mihomo_sub_previewing else R.string.mihomo_sub_preview))
          }
          if (previewError.isNotBlank()) {
            Text(previewError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }
          if (preview.isNotEmpty()) {
            Text(
              stringResource(R.string.mihomo_sub_preview_count, preview.size),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
            preview.forEach { node ->
              Text(
                "${node.name} — ${node.protocol}${if (node.transport.isNotBlank()) "/${node.transport}" else ""} (${node.server}:${node.port})",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
          }
        }
        item {
          SubscriptionToggleRow(stringResource(R.string.mihomo_sub_basic_auth), stringResource(R.string.mihomo_sub_basic_auth_desc), state.basicEnabled) { state = state.copy(basicEnabled = it) }
        }
        if (state.basicEnabled) {
          item { OutlinedTextField(state.basicUsername, { state = state.copy(basicUsername = it.take(160)) }, label = { Text(stringResource(R.string.mihomo_sub_username)) }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
          item { OutlinedTextField(state.basicPassword, { state = state.copy(basicPassword = it.take(512)) }, label = { Text(stringResource(R.string.mihomo_sub_password)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation()) }
        }
        item {
          SubscriptionToggleRow(stringResource(R.string.mihomo_sub_hwid), stringResource(R.string.mihomo_sub_hwid_desc), state.hwidEnabled) { state = state.copy(hwidEnabled = it) }
        }
        if (state.hwidEnabled) {
          item {
            OutlinedTextField(state.hwid, { state = state.copy(hwid = it.trim().take(512)) }, label = { Text(stringResource(R.string.mihomo_sub_hwid_value)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
          }
          item {
            OutlinedButton(
              onClick = {
                val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
                if (androidId.isNotBlank()) state = state.copy(hwid = androidId)
              },
              modifier = Modifier.fillMaxWidth(),
            ) {
              Icon(Icons.Filled.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text(stringResource(R.string.mihomo_sub_use_device_hwid))
            }
          }
          item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              FilterChip(selected = state.hwidMode == "header", onClick = { state = state.copy(hwidMode = "header") }, label = { Text("X-HWID") })
              FilterChip(selected = state.hwidMode == "cookie", onClick = { state = state.copy(hwidMode = "cookie") }, label = { Text("Cookie") })
            }
          }
        }
        item {
          SubscriptionToggleRow(stringResource(R.string.mihomo_sub_device_headers), stringResource(R.string.mihomo_sub_device_headers_desc), state.sendDeviceHeaders) { state = state.copy(sendDeviceHeaders = it) }
        }
        item {
          OutlinedTextField(
            state.userAgent,
            { state = state.copy(userAgent = it.take(300)) },
            label = { Text(stringResource(R.string.mihomo_sub_user_agent)) },
            supportingText = { Text(stringResource(R.string.mihomo_sub_user_agent_hint)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
          )
        }
        if (state.sendDeviceHeaders) {
          item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedTextField(state.deviceLocale, { state = state.copy(deviceLocale = it.take(32)) }, label = { Text(stringResource(R.string.mihomo_sub_locale)) }, modifier = Modifier.weight(1f), singleLine = true)
              OutlinedTextField(state.osVersion, { state = state.copy(osVersion = it.take(64)) }, label = { Text(stringResource(R.string.mihomo_sub_os_version)) }, modifier = Modifier.weight(1f), singleLine = true)
            }
          }
          item { OutlinedTextField(state.deviceModel, { state = state.copy(deviceModel = it.take(120)) }, label = { Text(stringResource(R.string.mihomo_sub_device_model)) }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
        }
        item {
          OutlinedTextField(
            state.customHeadersText,
            { state = state.copy(customHeadersText = it.take(6000)) },
            label = { Text(stringResource(R.string.mihomo_sub_custom_headers)) },
            supportingText = { Text(stringResource(R.string.mihomo_sub_custom_headers_hint)) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 7,
          )
        }
        item {
          SubscriptionToggleRow(stringResource(R.string.mihomo_sub_remote_interval), stringResource(R.string.mihomo_sub_remote_interval_desc), state.useRemoteInterval) { state = state.copy(useRemoteInterval = it) }
        }
        item {
          OutlinedTextField(
            state.updateIntervalMinutes,
            { state = state.copy(updateIntervalMinutes = it.filter(Char::isDigit).take(5)) },
            label = { Text(stringResource(R.string.mihomo_sub_fallback_interval)) },
            supportingText = { Text(stringResource(R.string.mihomo_sub_interval_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
          )
        }
      }
    },
    confirmButton = {
      Button(onClick = { onSave(state) }, enabled = valid && !saving) {
        if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.action_save))
      }
    },
    dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@Composable
private fun SubscriptionToggleRow(title: String, desc: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
  Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f))
      }
      Switch(checked = checked, onCheckedChange = onChecked)
    }
  }
}


@Composable
internal fun MihomoProfileSubscriptionsTab(
  selectedIds: Set<String>,
  actions: ZdtdActions,
  onSelectionChange: (Set<String>) -> Unit,
) {
  val scope = rememberCoroutineScope()
  var loading by remember { mutableStateOf(true) }
  var items by remember { mutableStateOf(emptyList<MihomoSubscriptionItemUi>()) }

  fun reload() {
    loading = true
    scope.launch {
      loadMihomoSubscriptionItems(actions)?.let { items = it }
      loading = false
    }
  }
  LaunchedEffect(Unit) { reload() }
  ObserveMihomoSubscriptionRefresh(items.any { it.refreshing }, actions) { items = it }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    MihomoSectionCard(
      title = stringResource(R.string.mihomo_profile_subscriptions_title),
      desc = stringResource(R.string.mihomo_profile_subscriptions_desc),
      accent = MaterialTheme.colorScheme.tertiary,
      icon = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
    ) {
      val selectedAvailable = items.count { it.id in selectedIds && it.enabled }
      Text(
        stringResource(R.string.mihomo_profile_subscriptions_selected, selectedAvailable, items.size),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
      )
      Text(
        stringResource(R.string.mihomo_profile_subscriptions_runtime_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f),
      )
    }

    if (loading && items.isEmpty()) {
      Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.76f))) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
          Text(stringResource(R.string.common_loading))
        }
      }
    } else if (items.isEmpty()) {
      MihomoSectionCard(
        title = stringResource(R.string.mihomo_sub_empty_title),
        desc = stringResource(R.string.subscriptions_entry_desc),
        icon = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
      )
    } else {
      items.forEach { item ->
        val selected = item.id in selectedIds
        val statusAccent = when {
          !item.enabled -> MaterialTheme.colorScheme.outline
          item.status.lastError.isNotBlank() -> MaterialTheme.colorScheme.error
          else -> MaterialTheme.colorScheme.primary
        }
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface.copy(alpha = 0.76f),
          border = BorderStroke(1.dp, statusAccent.copy(alpha = 0.18f)),
        ) {
          Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                  stringResource(R.string.mihomo_profile_subscription_servers, item.status.serverCount),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                )
              }
              Switch(
                checked = selected,
                onCheckedChange = { checked ->
                  val next = selectedIds.toMutableSet()
                  if (checked) next += item.id else next -= item.id
                  onSelectionChange(next)
                },
                enabled = item.enabled || selected,
              )
            }
            if (!item.enabled) {
              Text(stringResource(R.string.mihomo_profile_subscription_disabled_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.52f))
            }
            if (item.status.lastError.isNotBlank()) {
              Text(subscriptionErrorText(item.status.lastError), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
          }
        }
      }
    }
  }
}
