package com.android.zdtd.service.vps

import android.app.Application
import android.media.MediaScannerConnection
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.android.zdtd.service.R
import com.android.zdtd.service.RootConfigManager
import com.android.zdtd.service.singbox.importer.SingBoxOneLineImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

class VpsViewModel(application: Application) : AndroidViewModel(application) {
  private val store = VpsSecureStore(application)
  private val ssh = VpsSshClient()
  private val controller = VpsRemoteController(application, ssh)
  private val authRepository = UrnetworkAuthRepository()
  private val root = RootConfigManager(application)

  private val _servers = MutableStateFlow(store.loadServers())
  val servers: StateFlow<List<VpsServer>> = _servers.asStateFlow()

  private val _metrics = MutableStateFlow<Map<String, VpsMetrics>>(emptyMap())
  val metrics: StateFlow<Map<String, VpsMetrics>> = _metrics.asStateFlow()

  private val _serviceStates = MutableStateFlow<Map<String, List<VpsServiceState>>>(emptyMap())
  val serviceStates: StateFlow<Map<String, List<VpsServiceState>>> = _serviceStates.asStateFlow()

  private val _profiles = MutableStateFlow<Map<String, List<VpsServiceProfile>>>(emptyMap())
  val profiles: StateFlow<Map<String, List<VpsServiceProfile>>> = _profiles.asStateFlow()

  private val _clients = MutableStateFlow<Map<String, List<VpsClientConfig>>>(emptyMap())
  val clients: StateFlow<Map<String, List<VpsClientConfig>>> = _clients.asStateFlow()

  private val _serviceLoads = MutableStateFlow<Map<String, VpsLoadState>>(emptyMap())
  val serviceLoads: StateFlow<Map<String, VpsLoadState>> = _serviceLoads.asStateFlow()

  private val _profileLoads = MutableStateFlow<Map<String, VpsLoadState>>(emptyMap())
  val profileLoads: StateFlow<Map<String, VpsLoadState>> = _profileLoads.asStateFlow()

  private val _clientLoads = MutableStateFlow<Map<String, VpsLoadState>>(emptyMap())
  val clientLoads: StateFlow<Map<String, VpsLoadState>> = _clientLoads.asStateFlow()

  private val _pendingProbe = MutableStateFlow<PendingServerProbe?>(null)
  val pendingProbe: StateFlow<PendingServerProbe?> = _pendingProbe.asStateFlow()

  private val _operation = MutableStateFlow(VpsOperationState())
  val operation: StateFlow<VpsOperationState> = _operation.asStateFlow()
  private var nextConsoleEntryId = 1L

  private val _configResult = MutableStateFlow<VpsConfigResult?>(null)
  val configResult: StateFlow<VpsConfigResult?> = _configResult.asStateFlow()

  private val _urnetworkSetup = MutableStateFlow(UrnetworkSetupUiState())
  val urnetworkSetup: StateFlow<UrnetworkSetupUiState> = _urnetworkSetup.asStateFlow()

  private val monitorJobs = ConcurrentHashMap<String, Job>()
  private var lastServerStatePersistAt = 0L
  private val monitorSemaphore = Semaphore(3)
  private val activeMetricRefreshes = ConcurrentHashMap.newKeySet<String>()
  private val activeServiceRefreshes = ConcurrentHashMap.newKeySet<String>()
  private val activeProfileRefreshes = ConcurrentHashMap.newKeySet<String>()
  private val activeClientRefreshes = ConcurrentHashMap.newKeySet<String>()

  data class PendingServerProbe(
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    val auth: VpsSshAuth,
    val result: VpsProbeResult,
  )

  fun server(id: String): VpsServer? = _servers.value.firstOrNull { it.id == id }

  fun probeNewServer(name: String, host: String, port: Int, username: String, auth: VpsSshAuth) {
    if (_operation.value.running) return
    viewModelScope.launch {
      startOperation("Checking SSH connection")
      runCatching { ssh.probe(host.trim(), port, username.trim(), auth) }
        .onSuccess { probe ->
          appendConsole("SSH connection established", VpsConsoleEntryType.INFO)
          appendConsole("Host key: ${probe.fingerprint}", VpsConsoleEntryType.INFO)
          _pendingProbe.value = PendingServerProbe(name.trim().ifBlank { host.trim() }, host.trim(), port, username.trim(), auth, probe)
          _operation.value = VpsOperationState()
        }
        .onFailure { failOperation(it.message ?: "SSH connection failed") }
    }
  }

  fun dismissPendingProbe() { _pendingProbe.value = null }

  fun confirmPendingServer() {
    val pending = _pendingProbe.value ?: return
    val server = VpsServer(
      name = pending.name,
      host = pending.host,
      port = pending.port,
      username = pending.username,
      password = pending.auth.password,
      authType = pending.auth.type,
      privateKey = pending.auth.privateKey,
      privateKeyName = pending.auth.privateKeyName,
      privateKeyPassphrase = pending.auth.privateKeyPassphrase,
      pinnedHostKey = pending.result.hostKeyBase64,
      fingerprint = pending.result.fingerprint,
      lastSuccessfulCheck = System.currentTimeMillis(),
    )
    _servers.value = _servers.value + server
    _metrics.value = _metrics.value + (server.id to pending.result.metrics)
    store.saveServers(_servers.value)
    lastServerStatePersistAt = System.currentTimeMillis()
    _pendingProbe.value = null
  }

  fun deleteServer(serverId: String) {
    monitorJobs.keys.filter { it.contains(serverId) }.forEach(::stopMonitor)
    _servers.value = _servers.value.filterNot { it.id == serverId }
    _metrics.value = _metrics.value - serverId
    _serviceStates.value = _serviceStates.value - serverId
    _serviceLoads.value = _serviceLoads.value - serverId
    _profiles.value = _profiles.value.filterKeys { !it.startsWith("$serverId:") }
    _profileLoads.value = _profileLoads.value.filterKeys { !it.startsWith("$serverId:") }
    _clients.value = _clients.value.filterKeys { !it.startsWith("$serverId:") }
    _clientLoads.value = _clientLoads.value.filterKeys { !it.startsWith("$serverId:") }
    store.saveServers(_servers.value)
    lastServerStatePersistAt = System.currentTimeMillis()
  }

  fun startListMonitoring() = startMonitor(MONITOR_LIST_KEY) {
    refreshAllServers()
  }

  fun stopListMonitoring() = stopMonitor(MONITOR_LIST_KEY)

  fun startServerDetailsMonitoring(serverId: String) = startMonitor("details:$serverId") {
    refreshServer(serverId)
    loadServices(serverId, silent = true)
  }

  fun stopServerDetailsMonitoring(serverId: String) = stopMonitor("details:$serverId")

  fun startServiceMonitoring(serverId: String, kind: VpsServiceKind) = startMonitor("service:$serverId:${kind.wireId}") {
    refreshServer(serverId)
    loadServices(serverId, silent = true)
    if (kind != VpsServiceKind.DNSCRYPT) loadProfiles(serverId, kind, silent = true)
    if (kind == VpsServiceKind.HYSTERIA2) loadProfiles(serverId, VpsServiceKind.XRAY, silent = true)
  }

  fun stopServiceMonitoring(serverId: String, kind: VpsServiceKind) = stopMonitor("service:$serverId:${kind.wireId}")

  fun startProfileMonitoring(serverId: String, kind: VpsServiceKind, profileId: String) =
    startMonitor("profile:$serverId:${kind.wireId}:$profileId") {
      refreshServer(serverId)
      loadProfiles(serverId, kind, silent = true)
      loadClients(serverId, kind, profileId, silent = true)
    }

  fun stopProfileMonitoring(serverId: String, kind: VpsServiceKind, profileId: String) =
    stopMonitor("profile:$serverId:${kind.wireId}:$profileId")

  private fun startMonitor(key: String, refresh: () -> Unit) {
    if (monitorJobs[key]?.isActive == true) return
    monitorJobs[key] = viewModelScope.launch {
      while (isActive) {
        if (!_operation.value.running) refresh()
        delay(MONITOR_INTERVAL_MS)
      }
    }
  }

  private fun stopMonitor(key: String) {
    monitorJobs.remove(key)?.cancel()
  }

  fun refreshAllServers() {
    for (server in _servers.value) refreshServer(server.id)
  }

  fun refreshServer(serverId: String) {
    val server = server(serverId) ?: return
    if (!activeMetricRefreshes.add(serverId)) return
    _metrics.update { current ->
      val previous = current[serverId] ?: VpsMetrics()
      current + (serverId to previous.copy(
        reachability = if (previous.reachability == VpsReachability.UNKNOWN) VpsReachability.CHECKING else previous.reachability,
        refreshing = true,
        error = if (previous.reachability == VpsReachability.OFFLINE) previous.error else null,
      ))
    }
    viewModelScope.launch {
      try {
        monitorSemaphore.withPermit {
          runCatching { ssh.collectMetrics(server) }
            .onSuccess { value ->
              val now = System.currentTimeMillis()
              _metrics.update { it + (serverId to value.copy(refreshing = false, error = null)) }
              _servers.update { current ->
                current.map { item -> if (item.id == serverId) item.copy(lastSuccessfulCheck = now) else item }
              }
              if (now - lastServerStatePersistAt >= SERVER_STATE_PERSIST_INTERVAL_MS) {
                store.saveServers(_servers.value)
                lastServerStatePersistAt = now
              }
            }
            .onFailure { error ->
              _metrics.update { current ->
                val previous = current[serverId] ?: VpsMetrics()
                current + (serverId to previous.copy(
                  reachability = VpsReachability.OFFLINE,
                  refreshing = false,
                  lastUpdatedAt = System.currentTimeMillis(),
                  error = error.message ?: "Connection failed",
                ))
              }
            }
        }
      } finally {
        activeMetricRefreshes.remove(serverId)
      }
    }
  }

  fun loadServices(serverId: String, silent: Boolean = false) {
    val server = server(serverId) ?: return
    if (!activeServiceRefreshes.add(serverId)) return
    markLoadStarted(_serviceLoads, serverId)
    viewModelScope.launch {
      try {
        runCatching { controller.inventory(server) }
          .onSuccess { states ->
            _serviceStates.value = _serviceStates.value + (serverId to states)
            markLoadSucceeded(_serviceLoads, serverId)
          }
          .onFailure { error ->
            val message = error.message ?: "Unable to read services"
            markLoadFailed(_serviceLoads, serverId, message)
            if (!silent) failOperation(message)
          }
      } finally {
        activeServiceRefreshes.remove(serverId)
      }
    }
  }

  fun installService(
    serverId: String,
    kind: VpsServiceKind,
    variant: String = "normal",
    jwt: String? = null,
    onSuccess: () -> Unit = {},
    onFailure: (String) -> Unit = {},
  ) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Installing ${kind.wireId}",
      block = { onLine -> controller.install(server, kind, variant, onLine, jwt) },
      onSuccess = {
        loadServices(serverId)
        onSuccess()
      },
      onFailure = onFailure,
    )
  }

  /** Open the guided URnetwork setup for a server. */
  fun startUrnetworkSetup(serverId: String) {
    val server = server(serverId) ?: return
    _urnetworkSetup.value = UrnetworkSetupUiState(
      step = VpsUrnetworkSetupStep.EMAIL,
      serverId = serverId,
      busy = true,
    )
    viewModelScope.launch {
      val settings = runCatching { controller.getUrnetworkSettings(server) }
        .getOrDefault(VpsUrnetworkSettings())
      _urnetworkSetup.update { current ->
        if (current.serverId == serverId) {
          current.copy(settings = settings, share = settings.share, busy = false, error = null)
        } else {
          current
        }
      }
    }
  }

  fun setUrnetworkEmail(email: String) {
    _urnetworkSetup.update { it.copy(email = email, error = null) }
  }

  fun sendUrnetworkCode() {
    val current = _urnetworkSetup.value
    if (current.busy) return
    val email = current.email.trim()
    if (email.isBlank()) {
      _urnetworkSetup.update { it.copy(error = "Введите e-mail") }
      return
    }
    _urnetworkSetup.update { it.copy(busy = true, error = null, info = null) }
    viewModelScope.launch {
      authRepository.sendCode(email)
        .onSuccess {
          _urnetworkSetup.update {
            it.copy(step = VpsUrnetworkSetupStep.CODE, busy = false, info = "Код отправлен. Проверьте почту.")
          }
        }
        .onFailure { error ->
          // Only a timeout opens the workaround path. Any other API error keeps
          // the existing behaviour so the user still sees the real reason.
          if (error is SocketTimeoutException) {
            _urnetworkSetup.update {
              it.copy(
                step = VpsUrnetworkSetupStep.WORKAROUND_PROMPT,
                busy = false,
                error = null,
                info = getApplication<Application>().getString(R.string.urnetwork_workaround_timeout),
              )
            }
          } else {
            _urnetworkSetup.update { it.copy(busy = false, error = error.message ?: "Не удалось отправить код") }
          }
        }
    }
  }

  fun setUrnetworkCode(code: String) {
    _urnetworkSetup.update { it.copy(code = code, error = null) }
  }

  /** Verify the code; the JWT lives only in [urnetworkSetup] and is never persisted. */
  fun verifyUrnetworkCode() {
    val current = _urnetworkSetup.value
    if (current.busy) return
    val code = current.code.trim()
    if (code.isBlank()) {
      _urnetworkSetup.update { it.copy(error = "Введите код из письма") }
      return
    }
    _urnetworkSetup.update { it.copy(busy = true, error = null) }
    viewModelScope.launch {
      authRepository.verifyCode(current.email.trim(), code)
        .onSuccess { jwt ->
          _urnetworkSetup.update {
            it.copy(jwt = jwt, step = VpsUrnetworkSetupStep.SETTINGS, busy = false, error = null)
          }
        }
        .onFailure { error ->
          if (error is SocketTimeoutException) {
            _urnetworkSetup.update {
              it.copy(
                step = VpsUrnetworkSetupStep.WORKAROUND_PROMPT,
                busy = false,
                error = null,
                info = getApplication<Application>().getString(R.string.urnetwork_workaround_timeout),
              )
            }
          } else {
            _urnetworkSetup.update { it.copy(busy = false, error = error.message ?: "Не удалось подтвердить код") }
          }
        }
    }
  }

  // --- server-side workaround -------------------------------------------------
  // The direct phone request timed out. The user supplies their own outbound;
  // the app never stores any of it in code or preferences.

  fun acceptUrnetworkWorkaround() {
    _urnetworkSetup.update { it.copy(step = VpsUrnetworkSetupStep.WORKAROUND_SETUP, error = null, info = null) }
  }

  fun declineUrnetworkWorkaround() {
    _urnetworkSetup.update {
      it.copy(
        step = VpsUrnetworkSetupStep.EMAIL,
        error = getApplication<Application>().getString(R.string.urnetwork_workaround_declined),
        info = null,
      )
    }
  }

  fun toggleUrnetworkWorkaroundMode(mode: String) {
    _urnetworkSetup.update { current ->
      val modes = current.workaround.modes
      val next = if (mode in modes) modes - mode else modes + mode
      current.copy(workaround = current.workaround.copy(modes = next), error = null)
    }
  }

  fun setUrnetworkWorkaroundProxyHost(value: String) =
    updateWorkaround { it.copy(proxyHost = value) }

  fun setUrnetworkWorkaroundProxyPort(value: String) =
    updateWorkaround { it.copy(proxyPort = value) }

  fun setUrnetworkWorkaroundProxyUser(value: String) =
    updateWorkaround { it.copy(proxyUser = value) }

  fun setUrnetworkWorkaroundProxyPass(value: String) =
    updateWorkaround { it.copy(proxyPass = value) }

  fun setUrnetworkWorkaroundSubscription(value: String) =
    updateWorkaround { it.copy(subscription = value) }

  fun setUrnetworkWorkaroundConfig(value: String) =
    updateWorkaround { it.copy(configJson = value) }

  private fun updateWorkaround(change: (UrnetworkWorkaroundSpec) -> UrnetworkWorkaroundSpec) {
    _urnetworkSetup.update { it.copy(workaround = change(it.workaround), error = null) }
  }

  private fun serverError(output: String): String =
    output.lineSequence()
      .firstOrNull { it.startsWith("ZDT_ERROR=") }
      ?.substringAfter('=')?.trim()
      ?.takeIf { it.isNotBlank() }
      ?: output.lineSequence().firstOrNull { it.isNotBlank() }
      ?: getApplication<Application>().getString(R.string.urnetwork_workaround_failed)

  /** Reusable VLESS/JSON normalization from the project's sing-box importer. */
  private fun normalizedWorkaroundConfig(raw: String): String =
    runCatching { SingBoxOneLineImporter.import(raw.trim(), 2065).configJson }
      .getOrDefault("")

  private fun preparedWorkaround(): UrnetworkWorkaroundSpec? {
    val current = _urnetworkSetup.value
    val raw = current.workaround
    val modes = raw.modes
    val proxyReady = "proxy" in modes && raw.proxyHost.isNotBlank() && raw.proxyPort.isNotBlank()
    val configJson = if ("vless" in modes && raw.configJson.isNotBlank()) {
      normalizedWorkaroundConfig(raw.configJson)
    } else {
      ""
    }
    val configReady = "vless" in modes && configJson.isNotBlank()
    val subscriptionReady = "subscription" in modes && raw.subscription.isNotBlank()
    if (!proxyReady && !configReady && !subscriptionReady) return null
    return raw.copy(configJson = configJson)
  }

  fun sendUrnetworkCodeViaServer() {
    val current = _urnetworkSetup.value
    if (current.busy) return
    val serverId = current.serverId ?: return
    val server = server(serverId) ?: return
    val workaround = preparedWorkaround()
    if (workaround == null) {
      _urnetworkSetup.update {
        it.copy(error = getApplication<Application>().getString(R.string.urnetwork_workaround_need_data))
      }
      return
    }
    _urnetworkSetup.update { it.copy(busy = true, error = null, info = null) }
    viewModelScope.launch {
      val result = runCatching {
        controller.sendUrnetworkCodeOnServer(server, current.email.trim(), workaround)
      }
      result.onSuccess { command ->
        if (command.successful) {
          _urnetworkSetup.update {
            it.copy(
              step = VpsUrnetworkSetupStep.SERVER_CODE,
              busy = false,
              info = getApplication<Application>().getString(R.string.urnetwork_workaround_code_sent),
            )
          }
        } else {
          _urnetworkSetup.update { it.copy(busy = false, error = serverError(command.output)) }
        }
      }.onFailure { error ->
        _urnetworkSetup.update { it.copy(busy = false, error = error.message) }
      }
    }
  }

  fun verifyUrnetworkCodeViaServer() {
    val current = _urnetworkSetup.value
    if (current.busy) return
    val code = current.code.trim()
    if (code.isBlank()) {
      _urnetworkSetup.update {
        it.copy(error = getApplication<Application>().getString(R.string.urnetwork_setup_code_hint))
      }
      return
    }
    val serverId = current.serverId ?: return
    val server = server(serverId) ?: return
    val workaround = preparedWorkaround() ?: run {
      _urnetworkSetup.update {
        it.copy(error = getApplication<Application>().getString(R.string.urnetwork_workaround_need_data))
      }
      return
    }
    _urnetworkSetup.update { it.copy(busy = true, error = null) }
    viewModelScope.launch {
      controller.verifyUrnetworkCodeOnServer(server, current.email.trim(), code, workaround)
        .onSuccess { jwt ->
          _urnetworkSetup.update {
            it.copy(jwt = jwt, step = VpsUrnetworkSetupStep.SETTINGS, busy = false, error = null)
          }
        }
        .onFailure { error ->
          _urnetworkSetup.update { it.copy(busy = false, error = error.message) }
        }
    }
  }

  fun setUrnetworkShare(share: Boolean) {
    if (_operation.value.running) return
    val current = _urnetworkSetup.value
    val serverId = current.serverId ?: return
    val server = server(serverId) ?: return
    val settings = current.settings.copy(share = share)
    _urnetworkSetup.update { it.copy(share = share, settings = settings, busy = true) }
    viewModelScope.launch {
      // Persist the chosen share flag with the rest of the settings; install still
      // applies its own share variant, so a failed write is not treated as fatal.
      runCatching { controller.setUrnetworkSettings(server, settings) }
      installUrnetworkWithShare(serverId, share)
    }
  }

  private fun installUrnetworkWithShare(serverId: String, share: Boolean) {
    val current = _urnetworkSetup.value
    _urnetworkSetup.update {
      it.copy(step = VpsUrnetworkSetupStep.INSTALL, share = share, busy = true, error = null, info = null)
    }
    installService(
      serverId = serverId,
      kind = VpsServiceKind.URNETWORK,
      variant = if (share) "share" else "noshare",
      jwt = current.jwt,
      onSuccess = {
        _urnetworkSetup.update { it.copy(step = VpsUrnetworkSetupStep.ROUTING, busy = false) }
      },
      onFailure = { message -> _urnetworkSetup.update { it.copy(busy = false, error = message) } },
    )
  }

  fun updateUrnetworkSettings(settings: VpsUrnetworkSettings) {
    _urnetworkSetup.update { it.copy(settings = settings, error = null) }
  }

  fun saveUrnetworkSettingsFromSetup() {
    val current = _urnetworkSetup.value
    if (current.busy || _operation.value.running) return
    val serverId = current.serverId ?: return
    val server = server(serverId) ?: return
    val settings = current.settings
    _urnetworkSetup.update { it.copy(busy = true, error = null, info = null) }
    viewModelScope.launch {
      val written = runCatching { controller.setUrnetworkSettings(server, settings) }
      val message = when {
        written.isFailure -> written.exceptionOrNull()?.message ?: "Не удалось сохранить настройки URnetwork"
        written.getOrNull()?.successful == false ->
          written.getOrNull()?.output?.takeIf { it.isNotBlank() } ?: "Не удалось сохранить настройки URnetwork"
        else -> null
      }
      if (message != null) {
        _urnetworkSetup.update { it.copy(busy = false, error = message) }
        return@launch
      }
      if (settings.share) {
        // The share flag is already known: skip the question and proceed to installation.
        _urnetworkSetup.update { it.copy(step = VpsUrnetworkSetupStep.INSTALL) }
        installUrnetworkWithShare(serverId, true)
      } else {
        _urnetworkSetup.update { it.copy(step = VpsUrnetworkSetupStep.SHARE, busy = false) }
      }
    }
  }

  fun loadUrnetworkSettings(serverId: String) {
    val server = server(serverId) ?: return
    if (_operation.value.running || _urnetworkSetup.value.busy) return
    // The exit picker methods read serverId from this state; keep it in sync
    // when settings are opened from the service screen (outside the setup wizard).
    _urnetworkSetup.update { it.copy(serverId = serverId, busy = true, error = null) }
    viewModelScope.launch {
      runCatching { controller.getUrnetworkSettings(server) }
        .onSuccess { settings ->
          _urnetworkSetup.update { it.copy(settings = settings, busy = false, error = null) }
        }
        .onFailure { error ->
          _urnetworkSetup.update {
            it.copy(busy = false, error = error.message ?: "Не удалось загрузить настройки URnetwork")
          }
        }
    }
  }

  fun saveUrnetworkSettings(serverId: String, settings: VpsUrnetworkSettings) {
    if (_operation.value.running || _urnetworkSetup.value.busy) return
    val server = server(serverId) ?: return
    _urnetworkSetup.update { it.copy(serverId = serverId, settings = settings, busy = true, error = null, info = null) }
    viewModelScope.launch {
      startOperation("Saving URnetwork settings")
      try {
        val written = controller.setUrnetworkSettings(server, settings)
        if (!written.successful) {
          val message = written.output.ifBlank { "Не удалось сохранить настройки URnetwork" }
          failOperation(message)
          _urnetworkSetup.update { it.copy(busy = false, error = message) }
          return@launch
        }
        // Same effect as restartService(serverId, VpsServiceKind.URNETWORK), but kept
        // inside this operation so the exit check cannot race with the restart.
        val restarted = controller.restart(server, VpsServiceKind.URNETWORK, null, ::consumeRemoteLine)
        if (!restarted.successful) {
          val message = restarted.output.ifBlank { "Не удалось перезапустить URnetwork" }
          failOperation(message)
          _urnetworkSetup.update { it.copy(busy = false, error = message) }
          return@launch
        }
        val exitInfo = controller.checkUrnetworkExit(server, ::consumeRemoteLine)
        finishOperation()
        _urnetworkSetup.update {
          it.copy(
            settings = settings,
            exitInfo = exitInfo,
            busy = false,
            error = null,
            info = "Настройки URnetwork сохранены",
          )
        }
        loadServices(serverId, silent = true)
      } catch (error: Throwable) {
        val message = error.message ?: "Не удалось сохранить настройки URnetwork"
        failOperation(message)
        _urnetworkSetup.update { it.copy(busy = false, error = message) }
      }
    }
  }

  /** Finish setup by choosing whether the server routes traffic through the exit. */
  fun chooseUrnetworkRouting(enable: Boolean) {
    if (_operation.value.running) return
    val serverId = _urnetworkSetup.value.serverId ?: return
    val server = server(serverId) ?: return
    var exitInfo: VpsUrnetworkExitInfo? = null
    _urnetworkSetup.update { it.copy(busy = true, error = null) }
    runRemoteOperation(
      title = "Configuring URnetwork routing",
      block = { onLine ->
        val configured = controller.configureUrnetworkExit(server, enable, onLine)
        if (!configured.successful) return@runRemoteOperation configured
        exitInfo = controller.checkUrnetworkExit(server, onLine)
        configured
      },
      onSuccess = {
        _urnetworkSetup.update {
          it.copy(
            step = VpsUrnetworkSetupStep.DONE,
            share = enable,
            exitInfo = exitInfo,
            busy = false,
            info = if (enable) "Трафик направляется через URnetwork" else "Маршрутизация через URnetwork отключена",
          )
        }
        loadServices(serverId, silent = true)
      },
      onFailure = { message -> _urnetworkSetup.update { it.copy(busy = false, error = message) } },
    )
  }

  fun dismissUrnetworkSetup() {
    _urnetworkSetup.value = UrnetworkSetupUiState()
  }

  /** Refresh exit state for the service settings screen. */
  fun checkUrnetworkExit(serverId: String) {
    val server = server(serverId) ?: return
    _urnetworkSetup.update { it.copy(busy = true, error = null, info = null) }
    viewModelScope.launch {
      runCatching { controller.checkUrnetworkExit(server) }
        .onSuccess { info -> _urnetworkSetup.update { it.copy(exitInfo = info, busy = false) } }
        .onFailure { error ->
          _urnetworkSetup.update {
            it.copy(
              busy = false,
              error = error.message ?: "Не удалось получить состояние URnetwork",
            )
          }
        }
    }
  }

  /** Toggle exit routing from the service settings screen. */
  fun setUrnetworkRouting(serverId: String, enable: Boolean) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Configuring URnetwork routing",
      block = { onLine -> controller.configureUrnetworkExit(server, enable, onLine) },
      onSuccess = {
        checkUrnetworkExit(serverId)
        loadServices(serverId, silent = true)
      },
    )
  }

  /** Load exit countries for the URnetwork exit picker. */
  fun loadUrnetworkCountries() {
    val serverId = _urnetworkSetup.value.serverId ?: return
    val server = server(serverId) ?: return
    _urnetworkSetup.update { it.copy(pickerLoading = true, pickerError = null) }
    viewModelScope.launch {
      runCatching { controller.listUrnetworkCountries(server) }
        .onSuccess { locations ->
          _urnetworkSetup.update {
            it.copy(
              locations = locations,
              pickerLoading = false,
              pickerError = if (locations.isEmpty()) "Не удалось получить список стран" else null,
            )
          }
        }
        .onFailure { error ->
          _urnetworkSetup.update {
            it.copy(
              pickerLoading = false,
              pickerError = error.message ?: "Не удалось загрузить список стран",
            )
          }
        }
    }
  }

  /** Load providers for a chosen exit country. */
  fun loadUrnetworkProviders(locationId: String) {
    val serverId = _urnetworkSetup.value.serverId ?: return
    val server = server(serverId) ?: return
    _urnetworkSetup.update { it.copy(pickerLoading = true) }
    viewModelScope.launch {
      runCatching { controller.listUrnetworkProviders(server, locationId) }
        .onSuccess { providers ->
          _urnetworkSetup.update { it.copy(providers = providers, pickerLoading = false) }
        }
        .onFailure { error ->
          _urnetworkSetup.update {
            it.copy(
              pickerLoading = false,
              pickerError = error.message ?: "Не удалось загрузить список провайдеров",
            )
          }
        }
    }
  }

  /** Apply the selected exit country and provider to the settings being edited. */
  fun chooseUrnetworkExit(
    location: VpsUrnetworkLocationOption?,
    provider: VpsUrnetworkProviderOption?,
  ) {
    _urnetworkSetup.update { current ->
      current.copy(
        settings = current.settings.copy(
          country = location?.name.orEmpty(),
          providerId = provider?.id.orEmpty(),
        ),
        pickerError = null,
      )
    }
  }

  fun clearUrnetworkPickerError() {
    _urnetworkSetup.update { it.copy(pickerError = null) }
  }

  fun removeService(serverId: String, kind: VpsServiceKind) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Removing ${kind.wireId}",
      block = { onLine -> controller.remove(server, kind, onLine) },
      onSuccess = {
        loadServices(serverId)
        val key = profileKey(serverId, kind)
        _profiles.value = _profiles.value - key
        _profileLoads.value = _profileLoads.value - key
        _clients.value = _clients.value.filterKeys { !it.startsWith("$key:") }
        _clientLoads.value = _clientLoads.value.filterKeys { !it.startsWith("$key:") }
      },
    )
  }

  fun loadProfiles(serverId: String, kind: VpsServiceKind, silent: Boolean = false) {
    val server = server(serverId) ?: return
    val key = profileKey(serverId, kind)
    if (!activeProfileRefreshes.add(key)) return
    markLoadStarted(_profileLoads, key)
    viewModelScope.launch {
      try {
        runCatching { controller.listProfiles(server, kind) }
          .onSuccess { profiles ->
            _profiles.value = _profiles.value + (key to profiles)
            markLoadSucceeded(_profileLoads, key)
          }
          .onFailure { error ->
            val message = error.message ?: "Unable to read profiles"
            markLoadFailed(_profileLoads, key, message)
            if (!silent) failOperation(message)
          }
      } finally {
        activeProfileRefreshes.remove(key)
      }
    }
  }

  fun createProfile(
    serverId: String,
    kind: VpsServiceKind,
    displayName: String,
    port: Int,
    mode: String,
    domain: String,
    email: String,
    snis: List<String>,
  ) {
    val server = server(serverId) ?: return
    val id = VpsRemoteController.normalizeId(displayName)
    runRemoteOperation(
      title = "Creating $displayName",
      block = { onLine ->
        controller.createProfile(
          server, kind, id, displayName.trim(), port, mode, domain.trim(), email.trim(),
          snis.map(String::trim).filter(String::isNotBlank).distinct(), onLine,
        )
      },
      onSuccess = { loadProfiles(serverId, kind) },
    )
  }

  fun deleteProfile(serverId: String, kind: VpsServiceKind, profileId: String) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Deleting profile",
      block = { onLine -> controller.deleteProfile(server, kind, profileId, onLine) },
      onSuccess = {
        loadProfiles(serverId, kind)
        val key = clientKey(serverId, kind, profileId)
        _clients.value = _clients.value - key
        _clientLoads.value = _clientLoads.value - key
      },
    )
  }

  fun loadClients(serverId: String, kind: VpsServiceKind, profileId: String, silent: Boolean = false) {
    val server = server(serverId) ?: return
    val key = clientKey(serverId, kind, profileId)
    if (!activeClientRefreshes.add(key)) return
    markLoadStarted(_clientLoads, key)
    viewModelScope.launch {
      try {
        runCatching { controller.listClients(server, kind, profileId) }
          .onSuccess { clients ->
            _clients.value = _clients.value + (key to clients)
            markLoadSucceeded(_clientLoads, key)
          }
          .onFailure { error ->
            val message = error.message ?: "Unable to read client configurations"
            markLoadFailed(_clientLoads, key, message)
            if (!silent) failOperation(message)
          }
      } finally {
        activeClientRefreshes.remove(key)
      }
    }
  }

  fun createClient(serverId: String, kind: VpsServiceKind, profileId: String, clientName: String) {
    val server = server(serverId) ?: return
    val id = VpsRemoteController.normalizeId(clientName)
    runRemoteOperation(
      title = "Creating client $clientName",
      block = { onLine -> controller.createClient(server, kind, profileId, id, clientName.trim(), onLine) },
      onSuccess = {
        loadClients(serverId, kind, profileId)
        loadProfiles(serverId, kind)
      },
    )
  }

  fun deleteClient(serverId: String, kind: VpsServiceKind, profileId: String, clientId: String) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Revoking client access",
      block = { onLine -> controller.deleteClient(server, kind, profileId, clientId, onLine) },
      onSuccess = {
        loadClients(serverId, kind, profileId)
        loadProfiles(serverId, kind)
      },
    )
  }

  fun requestConfig(serverId: String, kind: VpsServiceKind, profileId: String, clientId: String) {
    val server = server(serverId) ?: return
    viewModelScope.launch {
      startOperation("Generating client configuration")
      runCatching { controller.getConfig(server, kind, profileId, clientId) }
        .onSuccess { result -> _configResult.value = result; finishOperation() }
        .onFailure { failOperation(it.message ?: "Configuration generation failed") }
    }
  }

  fun clearConfigResult() { _configResult.value = null }

  fun rebootServer(serverId: String) {
    if (_operation.value.running) return
    val server = server(serverId) ?: return
    val app = getApplication<Application>()
    viewModelScope.launch {
      startOperation(app.getString(R.string.vps_rebooting))
      updateStage(app.getString(R.string.vps_rebooting))
      appendConsole("reboot", VpsConsoleEntryType.COMMAND)
      val scheduled = runCatching { controller.reboot(server) }.getOrElse { error ->
        failOperation(error.message ?: app.getString(R.string.vps_reboot_failed))
        return@launch
      }
      if (!scheduled.successful) {
        failOperation(scheduled.output.ifBlank { app.getString(R.string.vps_reboot_failed) })
        return@launch
      }

      appendConsole(app.getString(R.string.vps_reboot_scheduled), VpsConsoleEntryType.INFO)
      updateStage(app.getString(R.string.vps_waiting_for_server))
      val startedAt = System.currentTimeMillis()
      val deadline = startedAt + REBOOT_WAIT_TIMEOUT_MS
      var observedOffline = false
      delay(REBOOT_INITIAL_DELAY_MS)

      while (isActive && System.currentTimeMillis() < deadline) {
        val probe = runCatching { ssh.collectMetrics(server) }
        val value = probe.getOrNull()
        if (value != null && (observedOffline || System.currentTimeMillis() - startedAt >= REBOOT_MIN_RETURN_MS)) {
          val now = System.currentTimeMillis()
          _metrics.update { it + (serverId to value.copy(refreshing = false, error = null)) }
          _servers.update { current ->
            current.map { item -> if (item.id == serverId) item.copy(lastSuccessfulCheck = now) else item }
          }
          store.saveServers(_servers.value)
          lastServerStatePersistAt = now
          appendConsole(app.getString(R.string.vps_server_online_again), VpsConsoleEntryType.INFO)
          finishOperation()
          loadServices(serverId, silent = true)
          return@launch
        }

        if (value == null) {
          observedOffline = true
          _metrics.update { current ->
            val previous = current[serverId] ?: VpsMetrics()
            current + (serverId to previous.copy(
              reachability = VpsReachability.OFFLINE,
              refreshing = false,
              lastUpdatedAt = System.currentTimeMillis(),
              error = null,
            ))
          }
        }
        delay(REBOOT_POLL_INTERVAL_MS)
      }
      failOperation(app.getString(R.string.vps_reboot_timeout))
    }
  }

  fun restartService(serverId: String, kind: VpsServiceKind, profileId: String? = null) {
    val server = server(serverId) ?: return
    runRemoteOperation(
      title = "Restarting ${kind.wireId}",
      block = { onLine -> controller.restart(server, kind, profileId, onLine) },
      onSuccess = {
        loadServices(serverId)
        if (profileId != null) loadProfiles(serverId, kind)
      },
    )
  }

  fun loadLogs(serverId: String, kind: VpsServiceKind, profileId: String?, onDone: (String) -> Unit) {
    val server = server(serverId) ?: return
    viewModelScope.launch {
      onDone(runCatching { controller.logs(server, kind, profileId) }.getOrElse { it.message ?: "Unable to read logs" })
    }
  }

  fun saveConfigToSharedStorage(serverName: String, result: VpsConfigResult, onDone: (Result<String>) -> Unit) {
    viewModelScope.launch {
      val outcome = withContext(Dispatchers.IO) {
        runCatching {
          val safeServer = sanitizePath(serverName)
          val safeKind = sanitizePath(result.kind.wireId)
          val safeFile = sanitizeFileName(result.fileName)
          val dir = "/storage/emulated/0/ZDT-D_Files/VPS/$safeServer/$safeKind"
          val path = "$dir/$safeFile"
          if (root.isNonRootRuntimeMode()) {
            val base = getApplication<Application>().getExternalFilesDir(null)
              ?: error("Unable to access app external storage")
            val fallbackDir = java.io.File(base, "VPS/$safeServer/$safeKind").apply { mkdirs() }
            val fallback = java.io.File(fallbackDir, safeFile)
            fallback.writeText(result.content)
            fallback.absolutePath
          } else {
            val encoded = Base64.encodeToString(result.content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val script = "mkdir -p '${escapeSingle(dir)}'; printf '%s' '$encoded' | base64 -d > '${escapeSingle(path)}'; chmod 0664 '${escapeSingle(path)}'; chown 1023:1023 '${escapeSingle(path)}' 2>/dev/null || true"
            val shellResult = root.execRootSh(script)
            if (shellResult.isSuccess) {
              path
            } else {
              val base = getApplication<Application>().getExternalFilesDir(null)
                ?: error(shellResult.err.joinToString("\n").ifBlank { "Unable to save file" })
              val fallbackDir = java.io.File(base, "VPS/$safeServer/$safeKind").apply { mkdirs() }
              val fallback = java.io.File(fallbackDir, safeFile)
              fallback.writeText(result.content)
              fallback.absolutePath
            }
          }
        }
      }
      outcome.getOrNull()?.let { path ->
        MediaScannerConnection.scanFile(getApplication(), arrayOf(path), null, null)
      }
      onDone(outcome)
    }
  }

  private fun consumeRemoteLine(line: String) {
    when {
      line.startsWith("ZDT_STAGE=") -> updateStage(line.substringAfter('='))
      line.startsWith("ZDT_CMD=") -> appendConsole(line.substringAfter('='), VpsConsoleEntryType.COMMAND)
      line.startsWith("ZDT_INFO=") -> appendConsole(line.substringAfter('='), VpsConsoleEntryType.INFO)
      line.startsWith("ZDT_WARNING=") -> appendConsole(line.substringAfter('='), VpsConsoleEntryType.WARNING)
      line.startsWith("ZDT_ERROR=") -> appendConsole(line.substringAfter('='), VpsConsoleEntryType.ERROR)
      line.startsWith("ZDT_ROLLBACK=") -> {
        appendConsole(line.substringAfter('='), VpsConsoleEntryType.ROLLBACK)
        _operation.value = _operation.value.copy(rolledBack = true)
      }
      line.startsWith("ZDT_FAILED_STAGE=") || line.startsWith("ZDT_COMMIT=") || line.startsWith("ZDT_BACKUP=") -> Unit
      else -> appendConsole(line, VpsConsoleEntryType.OUTPUT)
    }
  }

  private fun runRemoteOperation(
    title: String,
    block: suspend ((String) -> Unit) -> VpsCommandResult,
    onSuccess: () -> Unit = {},
    onFailure: (String) -> Unit = {},
  ) {
    if (_operation.value.running) return
    viewModelScope.launch {
      startOperation(title)
      val result = runCatching {
        block(::consumeRemoteLine)
      }.getOrElse {
        val message = it.message ?: "Operation failed"
        failOperation(message)
        onFailure(message)
        return@launch
      }
      if (result.successful) {
        finishOperation()
        onSuccess()
      } else {
        val failedStage = result.output.lineSequence().firstOrNull { it.startsWith("ZDT_FAILED_STAGE=") }?.substringAfter('=')
        val message = result.output.lineSequence().firstOrNull { it.startsWith("ZDT_ERROR=") }?.substringAfter('=') ?: result.output.ifBlank { "Operation failed" }
        failOperation(message, failedStage)
        onFailure(message)
      }
    }
  }

  private fun markLoadStarted(flow: MutableStateFlow<Map<String, VpsLoadState>>, key: String) {
    flow.update { current ->
      val previous = current[key] ?: VpsLoadState()
      val next = if (!previous.loaded || previous.error != null) {
        VpsLoadState(loaded = false, loading = true)
      } else {
        previous
      }
      current + (key to next)
    }
  }

  private fun markLoadSucceeded(flow: MutableStateFlow<Map<String, VpsLoadState>>, key: String) {
    flow.update { it + (key to VpsLoadState(loaded = true, loading = false)) }
  }

  private fun markLoadFailed(flow: MutableStateFlow<Map<String, VpsLoadState>>, key: String, message: String) {
    flow.update { current ->
      val previous = current[key] ?: VpsLoadState()
      val next = if (previous.loaded && previous.error == null) {
        previous.copy(loading = false)
      } else {
        VpsLoadState(loaded = true, loading = false, error = message)
      }
      current + (key to next)
    }
  }

  private fun startOperation(title: String) {
    _operation.value = VpsOperationState(
      running = true,
      title = title,
      stage = title,
      startedAt = System.currentTimeMillis(),
    )
  }

  private fun updateStage(stage: String) { _operation.value = _operation.value.copy(stage = stage) }

  private fun appendConsole(line: String, type: VpsConsoleEntryType) {
    if (line.isBlank()) return
    val now = System.currentTimeMillis()
    val display = if (type == VpsConsoleEntryType.COMMAND) "~Root $ $line" else line
    val entry = VpsConsoleEntry(
      id = nextConsoleEntryId++,
      text = line,
      type = type,
      receivedAt = now,
    )
    _operation.value = _operation.value.copy(
      log = (_operation.value.log + display).takeLast(MAX_CONSOLE_LINES),
      console = (_operation.value.console + entry).takeLast(MAX_CONSOLE_LINES),
    )
  }

  private fun finishOperation() {
    _operation.value = _operation.value.copy(running = false, finishedAt = System.currentTimeMillis())
  }

  private fun failOperation(error: String, stage: String? = null) {
    if (_operation.value.console.lastOrNull()?.let { it.type == VpsConsoleEntryType.ERROR && it.text == error } != true) {
      appendConsole(error, VpsConsoleEntryType.ERROR)
    }
    val now = System.currentTimeMillis()
    _operation.value = _operation.value.copy(
      running = false,
      error = error,
      stage = stage ?: _operation.value.stage,
      startedAt = _operation.value.startedAt.takeIf { it > 0L } ?: now,
      finishedAt = now,
    )
  }
  fun clearOperation() { if (!_operation.value.running) _operation.value = VpsOperationState() }

  companion object {
    private const val MONITOR_LIST_KEY = "list"
    private const val MONITOR_INTERVAL_MS = 15_000L
    private const val SERVER_STATE_PERSIST_INTERVAL_MS = 5 * 60_000L
    private const val REBOOT_INITIAL_DELAY_MS = 4_000L
    private const val REBOOT_POLL_INTERVAL_MS = 3_000L
    private const val REBOOT_MIN_RETURN_MS = 12_000L
    private const val REBOOT_WAIT_TIMEOUT_MS = 3 * 60_000L
    private const val MAX_CONSOLE_LINES = 1_200
    fun profileKey(serverId: String, kind: VpsServiceKind) = "$serverId:${kind.wireId}"
    fun clientKey(serverId: String, kind: VpsServiceKind, profileId: String) = "$serverId:${kind.wireId}:$profileId"
    private fun sanitizePath(value: String) = value.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().take(60).ifBlank { "server" }
    private fun sanitizeFileName(value: String) = value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "config.txt" }
    private fun escapeSingle(value: String) = value.replace("'", "'\\''")
  }
}

class VpsViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
  @Suppress("UNCHECKED_CAST")
  override fun <T : ViewModel> create(modelClass: Class<T>): T {
    if (modelClass.isAssignableFrom(VpsViewModel::class.java)) return VpsViewModel(application) as T
    error("Unknown ViewModel class: ${modelClass.name}")
  }
}
