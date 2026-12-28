package com.android.zdtd.service

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.BatteryManager
import android.provider.OpenableColumns
import android.util.Base64
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import android.content.res.Resources
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.ContextCompat
import com.android.zdtd.service.api.ApiClient
import com.android.zdtd.service.api.ApiModels
import com.android.zdtd.service.components.ToolArchiveKind
import com.android.zdtd.service.components.ToolReleaseCatalog
import com.android.zdtd.service.components.ToolReleaseSpec
import com.android.zdtd.service.components.ToolReleaseUi
import com.android.zdtd.service.api.DeviceInfo
import com.android.zdtd.service.components.ComponentSelectionStore
import com.android.zdtd.service.components.RootBinaryComponentCatalog
import com.android.zdtd.service.components.RootBinaryComponentRepository
import com.android.zdtd.service.components.RootBinaryComponentStage
import com.android.zdtd.service.components.RootBinaryComponentState
import com.android.zdtd.service.components.selectUrnetworkForModuleInstall
import com.android.zdtd.service.io.ExternalTextImport
import com.android.zdtd.service.io.StrategicUploadResult
import com.android.zdtd.service.io.VpnConfigFile
import com.android.zdtd.service.io.publishImportedBackupCommand
import com.android.zdtd.service.io.uploadPickedStrategicFile
import com.android.zdtd.service.io.uploadVpnConfigDocument
import com.android.zdtd.service.remote.RemoteControlCenter
import com.android.zdtd.service.remote.RemoteRootClient
import com.android.zdtd.service.singboxlx.SingBoxLxComponentError
import com.android.zdtd.service.singboxlx.SingBoxLxComponentRepository
import com.android.zdtd.service.singboxlx.SingBoxLxComponentStage
import com.android.zdtd.service.singboxlx.SingBoxLxComponentState
import com.android.zdtd.service.tgwsproxy.TgWsProxyComponentRepository
import com.android.zdtd.service.tgwsproxy.TgWsProxyComponentStage
import com.android.zdtd.service.tgwsproxy.TgWsProxyComponentState
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.net.URLEncoder
import java.net.InetSocketAddress
import java.net.Proxy
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.max
import androidx.annotation.StringRes
import kotlin.random.Random

private const val ZIP_GENERAL_PURPOSE_ENCRYPTED_FLAG = 0x0001
private const val ZIP_EOCD_MIN_SIZE = 22
private const val ZIP_EOCD_MAX_SEARCH = 65557
private const val LSPOSED_HIDE_PREFS_NAME = "zdtd_hide_targets"
private const val LSPOSED_HIDE_PREF_ENABLED = "enabled"
private const val LSPOSED_HIDE_PREF_PACKAGES = "packages"
private const val LSPOSED_HIDE_PREF_UIDS = "uids"
private const val LSPOSED_HIDE_PREF_UPDATED_AT = "updated_at"
private const val APP_DISTRIBUTION_META_DATA = "com.android.zdtd.service.DISTRIBUTION"
private const val ONLINE_MODULE_VERSION_MISMATCH_MARKER = "ZDTD_ONLINE_MODULE_VERSION_MISMATCH"
private const val ONLINE_MODULE_DOWNLOAD_FAILED_MARKER = "ZDTD_ONLINE_MODULE_DOWNLOAD_FAILED"
private const val ONLINE_MODULE_URL = "https://github.com/GAME-OVER-op/ZDT-D/releases/download/Technical_Assets/zdt_module.zip"
private const val FULL_ROOT_APK_ASSET_NAME = "app-release.apk"
private const val SERVICE_FULL_ROOT_APK_ASSET_NAME = "ZDT-D-service-build.apk"
private const val MAX_FULL_ROOT_APK_BYTES = 1024L * 1024L * 1024L
private const val MAX_ONLINE_MODULE_BYTES = 1024L * 1024L * 1024L
private const val PRESERVE_WORKING_FLAG_PATH = "/data/adb/ZDT-D/preserve-working-folder"

enum class RootState {
  CHECKING,
  GRANTED,
  DENIED,
}

enum class SetupStep {
  WELCOME,
  ROOT,
  INSTALL,
  REBOOT,
  DONE,
}


data class InstallConflictUi(
  val moduleName: String,
  val modulePath: String,
  val message: String,
  val markedForRemove: Boolean = false,
)

data class SetupUiState(
  val step: SetupStep = SetupStep.WELCOME,
  val installing: Boolean = false,
  val installLog: String = "",
  val installProgressPercent: Int = 0,
  val installProgressLabel: String = "",
  // For UI: which installer the app is going to use (Magisk / KernelSU / APatch / Manual).
  val installerLabel: String = "",
  // Manual export (when no installer is detected): we save zip to shared storage.
  val manualZipSaved: Boolean = false,
  val manualZipPath: String = "",
  val showManualDialog: Boolean = false,
  val manualDialogText: String = "",
  val showOnlineModuleVersionMismatchDialog: Boolean = false,
  val onlineModuleVersionMismatchText: String = "",
  val onlineModuleFullApkDownloading: Boolean = false,
  val onlineModuleFullApkDownloadPercent: Int = 0,
  val onlineModuleFullApkError: String? = null,

  // Update / integrity prompts
  val showUpdatePrompt: Boolean = false,
  val updatePromptMandatory: Boolean = false,
  val updatePromptTitle: String = "",
  val updatePromptText: String = "",
  /** Build identity embedded into the APK/module pair by GitHub Actions. */
  val buildType: String = "",
  val buildNumber: Long? = null,
  val buildVersionName: String = "",
  val buildVersionCode: Int? = null,
  /** Active module identity read from /data/adb/modules/ZDT-D/module.prop. */
  val installedVersionName: String = "",
  val installedVersionCode: Int? = null,
  val installedBuildNumber: Long? = null,
  /** Bundled module build is newer than the currently installed module. */
  val buildUpdateAvailable: Boolean = false,
  /** Release builds expand the update question automatically on launcher cold start. */
  val updatePromptAutoExpand: Boolean = false,

  // Pre-install warnings (forced update / tamper / unsupported)
  val preInstallWarning: String? = null,
  val installConflicts: List<InstallConflictUi> = emptyList(),
  val installZygiskRequested: Boolean = false,
  /** Module script transfers the whole working_folder to the new version when enabled. */
  val preserveWorkingFolder: Boolean = false,
  /** Online distribution only: logical tools selected for the initial module install. */
  val installComponentsResolved: Boolean = false,
  val installSelectedComponents: Set<String> = emptySet(),
  val showZygiskInstallConfirm: Boolean = false,
  val showKsuApatchZygiskWarning: Boolean = false,
  val showZygiskInstallRecoveryDialog: Boolean = false,
  val showMetamoduleInstallBlockedDialog: Boolean = false,

  // Reboot required screen text
  val rebootRequiredText: String = "",
  val rebootPendingIsUpdate: Boolean = false,

  val oldVersionDetected: Boolean = false,
  // True when active module state is invalid/tampered and user must reinstall.
  val moduleReinstallRequired: Boolean = false,
  val tamperReinstallPendingReboot: Boolean = false,
  // True when the user explicitly opened the installer as a reinstall action.
  val explicitReinstallRequested: Boolean = false,
  val installOk: Boolean = false,
  val installError: String? = null,
)

enum class StartupStage {
  IDLE,
  CONNECTING_DAEMON,
  LOADING_STATUS,
  COMPLETE,
  FAILED,
}

data class StartupUiState(
  val visible: Boolean = true,
  val stage: StartupStage = StartupStage.CONNECTING_DAEMON,
  val errorText: String = "",
  val moduleFound: Boolean = false,
  val moduleStructureOk: Boolean = true,
  val connectingDurationMs: Int = 2200,
  val loadingDurationMs: Int = 2200,
  val completeDurationMs: Int = 900,
) {
  companion object {
    fun hidden(): StartupUiState = StartupUiState(
      visible = false,
      stage = StartupStage.IDLE,
      errorText = "",
      moduleFound = false,
      moduleStructureOk = true,
      connectingDurationMs = 2200,
      loadingDurationMs = 2200,
      completeDurationMs = 900,
    )
  }
}

data class StatsPowerUiState(
  val loading: Boolean = false,
  val resolved: Boolean = false,
  val milliAmps: Double? = null,
)

data class UiState(
  val baseUrl: String = "http://127.0.0.1:1006",
  val token: String = "",
  val remoteTargetName: String = "",
  val remoteTargetAddress: String = "",
  val device: DeviceInfo = DeviceInfo(),
  val statsPower: StatsPowerUiState = StatsPowerUiState(),
  val status: ApiModels.StatusReport? = null,
  // True when the daemon API responds successfully (e.g., /api/status returns 2xx).
  val daemonOnline: Boolean = false,
  val startup: StartupUiState = StartupUiState(),
  val daemonUnavailableVisible: Boolean = false,
  val programs: List<ApiModels.Program> = emptyList(),
  val busy: Boolean = false,
  val daemonLogTail: String = "",
  val daemonLogDetailedTail: String = "",
  val tgWsProxy: TgWsProxyComponentState = TgWsProxyComponentState(),
  val singBoxLx: SingBoxLxComponentState = SingBoxLxComponentState(),
  /** Logical component availability reported by zdtd. */
  val components: List<ApiModels.Component> = emptyList(),
  val componentsResolved: Boolean = false,
  /** Download/install state for module-delivered components. */
  val rootComponents: Map<String, RootBinaryComponentState> = emptyMap(),
)

private data class StartupTimingPlan(
  val totalMs: Long,
  val connectingEndMs: Long,
  val completeMs: Long,
) {
  val loadingDurationMs: Long get() = (totalMs - completeMs - connectingEndMs).coerceAtLeast(0L)
}

private data class StatsDeviceCpuSnapshot(
  val totalTicks: Long,
  val idleTicks: Long,
)


data class LogLine(
  val ts: String,
  val level: String,
  val msg: String,
)

// ----- Backup / Restore (working_folder) -----

data class BackupItem(
  val name: String,
  val sizeBytes: Long = 0L,
  val createdAtText: String = "",
)

data class BackupUiState(
  val loading: Boolean = false,
  val items: List<BackupItem> = emptyList(),
  val error: String? = null,

  // Progress dialog (create / restore / import / delete)
  val progressVisible: Boolean = false,
  val progressTitle: String = "",
  val progressText: String = "",
  val progressPercent: Int = 0,
  val progressFinished: Boolean = false,
  val progressError: String? = null,

  // Version mismatch: allow user to force restore (advanced).
  val forceRestoreAvailable: Boolean = false,
  val forceRestoreName: String? = null,

  // Backup file opened externally by Android file manager (.zdtb ACTION_VIEW).
  val externalRestorePromptVisible: Boolean = false,
  val externalRestoreName: String? = null,
  val externalRestoreDisplayName: String = "",
)


// ----- Program updates (zapret / zapret2 / mihomo / mieru / opera-proxy) -----

data class ProgramReleaseUi(
  val version: String,
  val downloadUrl: String,
  val publishedAt: String = "",
)

data class ProgramUpdateItemUi(
  val title: String,
  val titleRes: Int? = null,
  val installedVersion: String? = null,
  val latestVersion: String? = null,
  val latestDownloadUrl: String? = null,
  // Optional override chosen by user from the release list. If null -> use latest.
  val selectedVersion: String? = null,
  val selectedDownloadUrl: String? = null,
  val releases: List<ProgramReleaseUi> = emptyList(),
  val releasesLoading: Boolean = false,
  val releasesError: String? = null,
  val warningText: String? = null,
  val checking: Boolean = false,
  val updating: Boolean = false,
  val progressPercent: Int = 0,
  val statusText: String = "",
  val errorText: String? = null,
  val updateAvailable: Boolean = false,
)

data class ProgramUpdatesUiState(
  val bulkChecking: Boolean = false,
  val bulkUpdating: Boolean = false,
  val bulkCheckCompleted: Boolean = false,
  val bulkCheckHadFailures: Boolean = false,
  val zapret: ProgramUpdateItemUi = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_zapret_title),
  val zapret2: ProgramUpdateItemUi = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_zapret2_title),
  val mihomo: ProgramUpdateItemUi = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_mihomo_title),
  val mieru: ProgramUpdateItemUi = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_mieru_title),
  val operaProxy: ProgramUpdateItemUi = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_operaproxy_title),
)

sealed class BackupEvent {
  data object RequestImport : BackupEvent()
  data class ShareFile(val filePath: String, val mime: String) : BackupEvent()
}

class MainViewModel(app: Application) : AndroidViewModel(app), ZdtdActions {

  private val ctx: Context = app.applicationContext

  private fun str(@StringRes id: Int, vararg args: Any): String =
    getApplication<Application>().getString(id, *args)

  private val root = RootConfigManager(ctx)
  private val api = ApiClient(
    rootManager = root,
    baseUrlProvider = { _uiState.value.baseUrl },
    tokenProvider = { _uiState.value.token },
  )
  private val remoteRoot = RemoteRootClient()
  private val tgWsProxyRepository = TgWsProxyComponentRepository(ctx, root)
  private val singBoxLxRepository = SingBoxLxComponentRepository(ctx, root)
  private val componentSelectionStore = ComponentSelectionStore(root)
  private val rootBinaryComponentRepository = RootBinaryComponentRepository(ctx, root, componentSelectionStore)
  private val componentSelectionMutex = Mutex()

  // Version probes and manifest reads are expensive; keep them in memory.
  private val manifestVersionCache = LinkedHashMap<String, String>()
  private val manifestVersionLock = Any()
  private val binaryVersionCache = LinkedHashMap<String, Map<String, String>>()
  private val binaryVersionLock = Any()

  private val hotspotSettingsMutex = Mutex()

  private val githubHttp = OkHttpClient.Builder()
    .retryOnConnectionFailure(true)
    .build()

  @Volatile
  private var githubPreferredProxy: ApiModels.ConstructionProxyEndpointCandidate? = null
  private val githubProxyClientLock = Any()
  private val githubProxyClients = LinkedHashMap<String, OkHttpClient>()

  private val ceh = CoroutineExceptionHandler { _, e ->
    // Prevent background coroutine crashes from killing the app.
    log("ERR", "uncaught: ${e::class.java.simpleName}: ${e.message ?: e}")
  }

  private fun launchIO(block: suspend CoroutineScope.() -> Unit) =
    viewModelScope.launch(Dispatchers.IO + ceh, block = block)

  private val _rootState = MutableStateFlow(RootState.DENIED)
  val rootState: StateFlow<RootState> = _rootState.asStateFlow()

  private val _setup = MutableStateFlow(
    SetupUiState(
      step = when {
        root.isSetupDone() -> SetupStep.DONE
        root.isWelcomeAccepted() -> SetupStep.ROOT
        else -> SetupStep.WELCOME
      }
    )
  )
  val setup: StateFlow<SetupUiState> = _setup.asStateFlow()

  private val _uiState = MutableStateFlow(UiState(device = detectDeviceInfo()))
  val uiState: StateFlow<UiState> = _uiState.asStateFlow()

  private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
  val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

  // ----- Backup / Restore -----
  private val _backup = MutableStateFlow(BackupUiState())
  val backup: StateFlow<BackupUiState> = _backup.asStateFlow()

  private val _backupEvents = MutableSharedFlow<BackupEvent>(extraBufferCapacity = 8)
  val backupEvents: SharedFlow<BackupEvent> = _backupEvents.asSharedFlow()
  private var externalBackupOpenJob: Job? = null

  // ----- Program updates (zapret / zapret2 / mihomo / mieru / opera-proxy) -----
  private val _programUpdates = MutableStateFlow(ProgramUpdatesUiState())
  val programUpdates: StateFlow<ProgramUpdatesUiState> = _programUpdates.asStateFlow()

  // ----- App updates (GitHub) -----
  private val _appUpdate = MutableStateFlow(
    AppUpdateUiState(
      enabled = root.isAppUpdateCheckEnabled(),
      languageMode = root.getAppLanguageMode(),
      themeMode = root.getThemeMode(),
      protectorMode = "off",
      hotspotT2sEnabled = false,
      hotspotT2sTarget = "",
      hotspotT2sSingboxProfile = "",
      hotspotT2sSingboxLxProfile = "",
      hotspotT2sWireproxyProfile = "",
      hotspotT2sCaptureAll = false,
      selinuxPermissiveEnabled = false,
      ipForwardEnabled = false,
      tproxyEnabled = false,
      daemonStatusNotificationEnabled = root.isDaemonStatusNotificationEnabled(),
    )
  )
  val appUpdate: StateFlow<AppUpdateUiState> = _appUpdate.asStateFlow()

  // ----- App theme (system | light | dark) -----
  private val _themeMode =
    MutableStateFlow(com.android.zdtd.service.ui.theme.ZdtdThemeMode.fromStorage(root.getThemeMode()))
  val themeMode: StateFlow<com.android.zdtd.service.ui.theme.ZdtdThemeMode> = _themeMode.asStateFlow()

  private val _appUpdateEvents = MutableSharedFlow<AppUpdateEvent>(extraBufferCapacity = 8)
  val appUpdateEvents: SharedFlow<AppUpdateEvent> = _appUpdateEvents.asSharedFlow()

  // ----- Runtime permissions (Android 13+) -----
  private val _notificationEvents = MutableSharedFlow<NotificationEvent>(extraBufferCapacity = 4)
  val notificationEvents: SharedFlow<NotificationEvent> = _notificationEvents.asSharedFlow()

  // One-shot toasts for user-facing feedback (e.g. manual update checks).
  private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
  val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

  private fun toast(msg: String) {
    _toastEvents.tryEmit(msg)
  }

  private fun scheduleProxyInfoApply(reason: String) {
    proxyInfoApplyJob?.cancel()
    proxyInfoApplyJob = launchIO {
      delay(proxyInfoApplyDelayMs)
      val ok = runCatching { api.applyProxyInfo() }.getOrElse {
        log("ERR", "proxyInfo delayed apply failed ($reason): ${it.message ?: it}")
        false
      }
      if (!ok) return@launchIO
      log("OK", "proxyInfo apply completed ($reason)")
      refreshProxyInfo()
    }
  }

  private fun isRuntimeApplyAppListPath(path: String): Boolean {
    val p = path.substringBefore('?')
    if (p == "/api/blockedquic/apps" || p == "/api/proxyinfo/apps") return false
    if (p == "/api/programs/tor/apps") return true
    if (p.startsWith("/api/programs/operaproxy/apps/")) return true
    if (p.startsWith("/api/programs/urnetwork/apps/")) return true
    return Regex("^/api/programs/[^/]+/profiles/[^/]+/apps/[^/]+$").matches(p)
  }

  private fun beginRuntimeApplyPolling(reason: String) {
    runtimeApplyPollJob?.cancel()
    runtimeApplyPollJob = launchIO {
      var lastState = ""
      repeat(40) {
        val status = runCatching { api.getRuntimeApplyStatus() }.getOrElse {
          log("WARN", "runtime apply status failed ($reason): ${it.message ?: it}")
          return@launchIO
        }
        if (status.state != "idle") {
          _appUpdate.update { it.copy(runtimeApplyStatus = status, runtimeApplyVisible = true) }
          if (status.state != lastState) {
            lastState = status.state
            log("OK", "runtime apply ${status.state}: ${status.message}")
          }
        }
        if (status.finished) {
          delay(if (status.state == "failed") 4200L else 2400L)
          _appUpdate.update { it.copy(runtimeApplyVisible = false) }
          return@launchIO
        }
        delay(550L)
      }
    }
  }

  private fun beginRuntimeApplyPollingIfAppList(path: String, reason: String = path) {
    if (isRuntimeApplyAppListPath(path)) {
      beginRuntimeApplyPolling(reason)
    }
  }

  private var appUpdateCheckedThisSession: Boolean = false
  private var appUpdateDownloadJob: Job? = null
  private var fullRootFallbackDownloadJob: Job? = null
  private var pendingFullRootFallbackApkPath: String? = null
  private var pendingOnlineModuleMismatch: ModuleBuildInfo? = null
  private var appReleaseBuildPollJob: Job? = null
  private var lastReleaseBuildApiFallbackAtMs: Long = 0L
  private var lastReleaseReadyApiCheckAtMs: Long = 0L
  private var lastReleaseReadyRunId: Long? = null

  private var pendingEnableDaemonNotification: Boolean = false

  private val moduleIdentifierFlagPath = "/data/adb/modules/ZDT-D/working_folder/flag.sha256"

  private var statusJob: Job? = null
  private var statsPowerJob: Job? = null
  private var statsPowerCalibrationMa: Double? = null
  private var statsDeviceCpuPrevious: StatsDeviceCpuSnapshot? = null
  @Volatile private var statsPowerStartedAtMs: Long = 0L
  @Volatile private var statsPowerReady: Boolean = false
  private var daemonLogJob: Job? = null
  private var startupJob: Job? = null
  private val daemonProcessControl = DaemonProcessControl(root)
  private var daemonRestartJob: Job? = null
  private var settingsRefreshJob: Job? = null
  private var proxyInfoApplyJob: Job? = null
  private var runtimeApplyPollJob: Job? = null
  private val proxyInfoApplyDelayMs: Long = 1_200L
  private var appVisible: Boolean = false
  private var startupCompleted: Boolean = false
  private val startupMinVisibleMsRange: LongRange = 2_000L..4_500L
  private val startupMinCompleteMs: Long = 900L
  private val startupMinConnectingMsFloor: Long = 700L
  private val startupMinLoadingMsFloor: Long = 400L

  private val statusFreshMs: Long = 1_800L
  private val programsFreshMs: Long = 1_200L
  private val statusPollFailureThreshold: Int = 5
  private val statusPollGraceMs: Long = 60_000L
  private val statusPollWarnLogThrottleMs: Long = 45_000L
  @Volatile private var lastStatusFetchAtMs: Long = 0L
  @Volatile private var lastStatusOkAtMs: Long = 0L
  @Volatile private var lastStatusPollWarnLogAtMs: Long = 0L
  @Volatile private var statusPollFailureCount: Int = 0
  @Volatile private var lastProgramsFetchAtMs: Long = 0L
  @Volatile private var statusRefreshInFlight: Boolean = false
  @Volatile private var programsRefreshInFlight: Boolean = false
  @Volatile private var activeMainTabHint: String = "HOME"

  private var didInit: Boolean = false
  private var startedFromLauncher: Boolean = true

  private fun isSetupDone(): Boolean = _setup.value.step == SetupStep.DONE

  init {
    // Initialization is triggered from MainActivity.onCreate via onAppStart().
    viewModelScope.launch(Dispatchers.Main.immediate + ceh) {
      RemoteControlCenter.target.collect { target ->
        if (target == null) {
          _uiState.update {
            it.copy(
              baseUrl = "http" + "://127.0.0.1:1006",
              remoteTargetName = "",
              remoteTargetAddress = "",
            )
          }
          if (activeMainTabHint == "STATS") startStatsPowerSampling()
        } else {
          stopStatsPowerSampling()
          startupJob?.cancel()
          startupCompleted = true
          statusPollFailureCount = 0
          lastStatusOkAtMs = System.currentTimeMillis()
          lastStatusFetchAtMs = 0L
          lastProgramsFetchAtMs = 0L
          programsRefreshInFlight = false
          _uiState.update {
            it.copy(
              baseUrl = target.baseUrl,
              token = target.sessionToken,
              remoteTargetName = target.device.displayTitle(),
              remoteTargetAddress = "${target.device.host}:${target.device.port}",
              status = null,
              programs = emptyList(),
              daemonOnline = true,
              daemonUnavailableVisible = false,
              startup = StartupUiState.hidden(),
            )
          }
          log("OK", "remote connected: ${target.device.displayTitle()} (${target.device.host}:${target.device.port})")
          refreshStatus()
          launchIO { refreshProgramsNow(force = true) }
          refreshDaemonSettings()
          refreshEnergySaver()
          refreshProxyInfo()
          refreshBlockedQuic()
        }
      }
    }
  }

  fun openRootSetup() {
    startupJob?.cancel()
    startupCompleted = false
    _rootState.value = RootState.DENIED
    _setup.update { state ->
      state.copy(
        step = SetupStep.ROOT,
        installing = false,
        installLog = "",
        installProgressPercent = 0,
        installProgressLabel = "",
      )
    }
  }

  fun onAppStart(fromLauncher: Boolean, forceRootSetup: Boolean = false) {
    if (didInit) return
    didInit = true
    startedFromLauncher = fromLauncher

    // Restore cached app-update banner state (persists across restarts).
    restoreCachedAppUpdateState()

    if (forceRootSetup) {
      openRootSetup()
      return
    }

    // If the user has already accepted the welcome screen (or completed setup earlier),
    // kick off a root check automatically on app start.
    if (root.isWelcomeAccepted() || root.isSetupDone()) {
      _rootState.value = RootState.CHECKING
      ensureRootAndLoadToken()
    }
  }

  private fun parseVersionCode(modulePropText: String): Int? {
    return modulePropText.lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("versionCode=") }
      ?.substringAfter("versionCode=")
      ?.trim()
      ?.toIntOrNull()
  }

  private fun parseVersion(modulePropText: String): String? {
    return modulePropText.lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("version=") }
      ?.substringAfter("version=")
      ?.trim()
      ?.takeIf { it.isNotBlank() }
  }

  private fun parseBuildType(modulePropText: String): String? {
    val raw = modulePropText.lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("buildType=") }
      ?.substringAfter("buildType=")
      ?.trim()
      ?.lowercase()
    return raw?.takeIf { it == "release" || it == "service" }
  }

  private fun parseBuildNumber(modulePropText: String): Long? {
    return modulePropText.lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("buildNumber=") }
      ?.substringAfter("buildNumber=")
      ?.trim()
      ?.toLongOrNull()
  }

  private data class ModuleBuildInfo(
    val versionName: String?,
    val versionCode: Int?,
    val buildType: String?,
    val buildNumber: Long?,
  )

  private class OnlineModuleVersionMismatchException(
    val moduleBuild: ModuleBuildInfo,
  ) : Exception(ONLINE_MODULE_VERSION_MISMATCH_MARKER)

  private fun parseModuleBuildInfo(modulePropText: String): ModuleBuildInfo = ModuleBuildInfo(
    versionName = parseVersion(modulePropText),
    versionCode = parseVersionCode(modulePropText),
    buildType = parseBuildType(modulePropText),
    buildNumber = parseBuildNumber(modulePropText),
  )

  private fun readBundledModuleBuildInfo(): ModuleBuildInfo? {
    val text = runCatching {
      ctx.assets.open("module.prop").bufferedReader().use { it.readText() }
    }.getOrNull() ?: return null
    return parseModuleBuildInfo(text)
  }

  private fun isBundledModuleBuildNewer(installed: ModuleBuildInfo, bundled: ModuleBuildInfo): Boolean {
    val installedCode = installed.versionCode ?: return false
    val bundledCode = bundled.versionCode ?: return false
    if (bundledCode != installedCode) return bundledCode > installedCode

    val bundledBuild = bundled.buildNumber ?: return false
    val installedBuild = installed.buildNumber
    return installedBuild == null || bundledBuild > installedBuild
  }

  private fun readBundledModuleVersionCode(): Int? {
    val text = runCatching {
      ctx.assets.open("module.prop").bufferedReader().use { it.readText() }
    }.getOrNull() ?: return null
    return parseVersionCode(text)
  }

  private fun readBundledModuleVersionAndCode(): Pair<String?, Int?> {
    val text = runCatching {
      ctx.assets.open("module.prop").bufferedReader().use { it.readText() }
    }.getOrNull() ?: return Pair<String?, Int?>(null, null)
    return parseVersion(text) to parseVersionCode(text)
  }

  private fun readInstalledModuleVersionCode(): Int? {
    val text = runCatching {
      root.readTextFile("/data/adb/modules/ZDT-D/module.prop")
    }.getOrNull() ?: return null
    return parseVersionCode(text)
  }


  private fun isNetworkAvailable(): Boolean {
    val cm = runCatching { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }.getOrNull()
      ?: return false
    val net = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(net) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
      || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
      || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
      || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
  }

  private fun markGitHubApiOnline(online: Boolean) {
    _appUpdate.update { it.copy(githubApiOnline = online) }
  }

  private fun isGitHubApiUrl(url: String): Boolean =
    runCatching { Uri.parse(url).host.equals("api.github.com", ignoreCase = true) }.getOrDefault(false)

  private fun normalizeTagToVersion(tag: String): String {
    var s = tag.trim()
    if (s.startsWith("v", ignoreCase = true)) s = s.substring(1)
    return s
  }

  private fun releaseApkUrl(tag: String): String {
    return "https" + "://github.com/GAME-OVER-op/ZDT-D/releases/download/${tag}/${releaseApkAssetName()}"
  }

  private fun releaseDistribution(): String {
    val distribution = moduleDistributionSnapshot()
    return when {
      distribution.usesOnlineModule -> "online"
      distribution.buildMode == "bundled" || distribution.manifestMode == "bundled" -> "bundled"
      else -> error(
        "App updates are unavailable for build=${distribution.buildMode} manifest=${distribution.manifestMode}",
      )
    }
  }

  private fun releaseApkAssetName(): String = when (releaseDistribution()) {
    "online" -> "app-release-online.apk"
    else -> "app-release.apk"
  }

  private fun isExpectedReleaseApkUrl(url: String): Boolean = runCatching {
    val uri = Uri.parse(url)
    uri.scheme.equals("https", ignoreCase = true) &&
      uri.host.equals("github.com", ignoreCase = true) &&
      uri.lastPathSegment == releaseApkAssetName()
  }.getOrDefault(false)

  private suspend fun httpGetMaybeCached(
    url: String,
    etag: String?,
  ): Triple<Int, String?, String?> {
    val req = Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .apply {
        if (!etag.isNullOrBlank()) header("If-None-Match", etag)
      }
      .build()

    try {
      githubHttp.newCall(req).execute().use { resp ->
        if (isGitHubApiUrl(url)) markGitHubApiOnline(true)
        val code = resp.code
        val newEtag = resp.header("ETag")
        val body = if (code == 200) resp.body?.string() else null
        return Triple(code, body, newEtag)
      }
    } catch (e: Exception) {
      if (isGitHubApiUrl(url)) markGitHubApiOnline(false)
      throw e
    }
  }


  private suspend fun httpGetText(url: String): String? {
    val req = Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .build()
    return try {
      githubHttp.newCall(req).execute().use { resp ->
        if (isGitHubApiUrl(url)) markGitHubApiOnline(true)
        if (!resp.isSuccessful) return null
        return resp.body?.string()
      }
    } catch (e: Exception) {
      if (isGitHubApiUrl(url)) markGitHubApiOnline(false)
      null
    }
  }

  private data class ReleaseMeta(
    val version: String? = null,
    val versionCode: Int? = null,
    val commit: String? = null,
    val workflowRunId: Long? = null,
    val assetReady: Boolean = false,
  )

  private data class WorkflowRunInfo(
    val id: Long,
    val htmlUrl: String,
    val headSha: String,
    val status: String,
    val conclusion: String?,
  )

  private data class WorkflowJobInfo(
    val name: String,
    val status: String,
    val conclusion: String?,
  )



  private suspend fun fetchReleaseJsonByTag(tag: String): JSONObject? {
    val body = httpGetText("https" + "://api.github.com/repos/GAME-OVER-op/ZDT-D/releases/tags/${tag}") ?: return null
    return runCatching { JSONObject(body) }.getOrNull()
  }

  private fun releaseHasApkAsset(js: JSONObject?): Boolean {
    val assets = js?.optJSONArray("assets") ?: return true
    for (i in 0 until assets.length()) {
      val asset = assets.optJSONObject(i) ?: continue
      if (asset.optString("name") == releaseApkAssetName()) return true
    }
    return false
  }

  private fun parseReleaseMeta(body: String?): ReleaseMeta? {
    if (body.isNullOrBlank()) return null
    val start = body.indexOf("ZDTD_APP_UPDATE_META_START")
    val end = body.indexOf("ZDTD_APP_UPDATE_META_END")
    if (start >= 0 && end > start) {
      val raw = body.substring(start + "ZDTD_APP_UPDATE_META_START".length, end)
        .replace("```json", "")
        .replace("```", "")
        .trim()
        .trim('-', '>', '<', '!', ' ', '\n', '\r', '\t')
      val js = runCatching { JSONObject(raw) }.getOrNull()
      if (js != null) {
        return ReleaseMeta(
          version = js.optString("version").takeIf { it.isNotBlank() },
          versionCode = js.optInt("versionCode", 0).takeIf { it > 0 },
          commit = js.optString("commit").takeIf { it.isNotBlank() },
          workflowRunId = js.optLong("workflowRunId", 0L).takeIf { it > 0L },
          assetReady = js.optBoolean("assetReady", false),
        )
      }
    }
    return ReleaseMeta(versionCode = parseVersionCodeFromReleaseBody(body), assetReady = true)
  }

  private fun parseVersionCodeFromReleaseBody(body: String?): Int? {
    if (body.isNullOrBlank()) return null
    val tableMatch = Regex("(?im)^\\|\\s*(?:Version code|Код версии)\\s*\\|\\s*`?([0-9]+)`?\\s*\\|").find(body)
    if (tableMatch != null) return tableMatch.groupValues.getOrNull(1)?.toIntOrNull()
    val jsonMatch = Regex("\\\"versionCode\\\"\\s*:\\s*([0-9]+)").find(body)
    return jsonMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
  }

  private fun defaultReleaseBuildStages(status: AppReleaseStageStatus = AppReleaseStageStatus.WAITING): List<AppReleaseBuildStageUi> = listOf(
    AppReleaseBuildStageUi("binaries", R.string.app_update_stage_binaries, status),
    AppReleaseBuildStageUi("archives", R.string.app_update_stage_archives, AppReleaseStageStatus.WAITING),
    AppReleaseBuildStageUi("apk", R.string.app_update_stage_apk, AppReleaseStageStatus.WAITING),
    AppReleaseBuildStageUi("release", R.string.app_update_stage_release, AppReleaseStageStatus.WAITING),
    AppReleaseBuildStageUi("ready", R.string.app_update_stage_ready, AppReleaseStageStatus.WAITING),
  )

  private data class PublishedBuildStatus(
    val overall: String,
    val headSha: String?,
    val versionCode: Int?,
    val updatedAtMs: Long?,
    val ui: AppReleaseBuildUi,
  )

  private fun parsePublishedStageStatus(value: String?): AppReleaseStageStatus = when (value?.lowercase(Locale.ROOT)) {
    "running" -> AppReleaseStageStatus.RUNNING
    "done" -> AppReleaseStageStatus.DONE
    "failed" -> AppReleaseStageStatus.FAILED
    else -> AppReleaseStageStatus.WAITING
  }

  private suspend fun fetchPublishedBuildStatus(expectedVersionCode: Int?): PublishedBuildStatus? {
    val cacheBust = System.currentTimeMillis()
    val url = "https://github.com/GAME-OVER-op/ZDT-D/releases/download/Technical_Assets/zdt-build-status.json?ts=$cacheBust"
    val body = httpGetText(url) ?: return null
    val js = runCatching { JSONObject(body) }.getOrNull() ?: return null
    if (js.optInt("schema", 0) != 1 || js.optString("workflow") != "build.yml") return null

    val versionCode = js.optInt("versionCode", 0).takeIf { it > 0 }
    if (expectedVersionCode != null && versionCode != expectedVersionCode) return null

    val stagesJson = js.optJSONObject("stages") ?: return null
    val stages = listOf(
      AppReleaseBuildStageUi("binaries", R.string.app_update_stage_binaries, parsePublishedStageStatus(stagesJson.optString("binaries"))),
      AppReleaseBuildStageUi("archives", R.string.app_update_stage_archives, parsePublishedStageStatus(stagesJson.optString("archives"))),
      AppReleaseBuildStageUi("apk", R.string.app_update_stage_apk, parsePublishedStageStatus(stagesJson.optString("apk"))),
      AppReleaseBuildStageUi("release", R.string.app_update_stage_release, parsePublishedStageStatus(stagesJson.optString("release"))),
      AppReleaseBuildStageUi("ready", R.string.app_update_stage_ready, parsePublishedStageStatus(stagesJson.optString("ready"))),
    )
    val overall = js.optString("status").lowercase(Locale.ROOT)
    if (overall !in setOf("preparing", "ready", "failed")) return null
    val failed = overall == "failed" || stages.any { it.status == AppReleaseStageStatus.FAILED }
    val runId = js.optLong("runId", 0L).takeIf { it > 0L }
    val runUrl = js.optString("runUrl").takeIf { it.isNotBlank() }

    return PublishedBuildStatus(
      overall = overall,
      headSha = js.optString("headSha").takeIf { it.isNotBlank() },
      versionCode = versionCode,
      updatedAtMs = js.optString("updatedAt").takeIf { it.isNotBlank() }?.let { raw ->
        runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
      },
      ui = AppReleaseBuildUi(
        // "ready" in the workflow asset is only a signal to re-check stable release metadata.
        // The update button is enabled only after the APK asset itself is confirmed.
        status = if (failed) AppReleaseBuildStatus.FAILED else AppReleaseBuildStatus.PREPARING,
        runId = runId,
        runUrl = runUrl,
        messageRes = if (failed) R.string.app_update_release_failed_body else R.string.app_update_release_preparing_body,
        stages = stages,
      ),
    )
  }

  private suspend fun fetchRelevantBuildRun(publishedSha: String?): WorkflowRunInfo? {
    val body = httpGetText("https://api.github.com/repos/GAME-OVER-op/ZDT-D/actions/workflows/build.yml/runs?branch=main&per_page=10") ?: return null
    val arr = runCatching { JSONObject(body).optJSONArray("workflow_runs") }.getOrNull() ?: return null
    val runs = buildList {
      for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        add(WorkflowRunInfo(
          id = o.optLong("id", 0L),
          htmlUrl = o.optString("html_url"),
          headSha = o.optString("head_sha"),
          status = o.optString("status"),
          conclusion = o.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
        ))
      }
    }.filter { it.id > 0L }

    // Prefer the newest active run on main. Release rebuilds often do not touch module.prop,
    // so the live workflow must not be tied to the commit that last changed module.prop.
    return runs.firstOrNull {
      it.status in setOf("queued", "in_progress", "waiting", "requested", "pending") &&
        (publishedSha == null || !it.headSha.equals(publishedSha, ignoreCase = true))
    } ?: runs.firstOrNull { publishedSha == null || !it.headSha.equals(publishedSha, ignoreCase = true) }
      ?: runs.firstOrNull()
  }

  private suspend fun fetchWorkflowJobs(runId: Long): List<WorkflowJobInfo> {
    val body = httpGetText("https://api.github.com/repos/GAME-OVER-op/ZDT-D/actions/runs/${runId}/jobs?per_page=100") ?: return emptyList()
    val arr = runCatching { JSONObject(body).optJSONArray("jobs") }.getOrNull() ?: return emptyList()
    return buildList {
      for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        add(WorkflowJobInfo(
          name = o.optString("name"),
          status = o.optString("status"),
          conclusion = o.optString("conclusion").takeIf { it.isNotBlank() && it != "null" },
        ))
      }
    }
  }

  private fun jobIsFailed(job: WorkflowJobInfo): Boolean = job.conclusion in setOf("failure", "cancelled", "timed_out")
  private fun jobIsDone(job: WorkflowJobInfo): Boolean = job.status == "completed" && job.conclusion == "success"
  private fun jobIsRunning(job: WorkflowJobInfo): Boolean = job.status in setOf("queued", "in_progress", "waiting", "requested", "pending")

  private fun stageStatusForJobs(jobs: List<WorkflowJobInfo>): AppReleaseStageStatus {
    if (jobs.isEmpty()) return AppReleaseStageStatus.WAITING
    if (jobs.any { jobIsFailed(it) }) return AppReleaseStageStatus.FAILED
    if (jobs.all { jobIsDone(it) }) return AppReleaseStageStatus.DONE
    if (jobs.any { jobIsRunning(it) }) return AppReleaseStageStatus.RUNNING
    return AppReleaseStageStatus.WAITING
  }

  private suspend fun fetchReleaseBuildUi(publishedSha: String?): AppReleaseBuildUi? {
    val run = fetchRelevantBuildRun(publishedSha) ?: return null
    val jobs = fetchWorkflowJobs(run.id)
    // If the jobs endpoint is temporarily unavailable/rate-limited, preserve the last UI state.
    if (jobs.isEmpty() && run.status != "queued") return null

    fun named(predicate: (String) -> Boolean): List<WorkflowJobInfo> = jobs.filter { predicate(it.name.lowercase(Locale.ROOT)) }

    val binaries = named { n ->
      n.startsWith("build ") ||
        n.contains("core ready") ||
        n.contains("module binaries ready") ||
        n.contains("module zygisk ready") ||
        n.contains("apk tools ready")
    }.filter { job ->
      val n = job.name.lowercase(Locale.ROOT)
      !n.contains("build apk") && !n.contains("pack module")
    }
    val archives = named { it.contains("pack module zip") }
    val apk = named { it.contains("build apk") }
    val release = named { it.contains("publish service") }

    var binariesStatus = stageStatusForJobs(binaries)
    var archivesStatus = stageStatusForJobs(archives)
    var apkStatus = stageStatusForJobs(apk)
    var releaseStatus = stageStatusForJobs(release)
    val readyStatus = AppReleaseStageStatus.WAITING

    fun promotePreviousStages() {
      if (archivesStatus == AppReleaseStageStatus.RUNNING || archivesStatus == AppReleaseStageStatus.DONE) {
        if (binariesStatus == AppReleaseStageStatus.WAITING) binariesStatus = AppReleaseStageStatus.DONE
      }
      if (apkStatus == AppReleaseStageStatus.RUNNING || apkStatus == AppReleaseStageStatus.DONE) {
        if (binariesStatus == AppReleaseStageStatus.WAITING) binariesStatus = AppReleaseStageStatus.DONE
        if (archivesStatus == AppReleaseStageStatus.WAITING) archivesStatus = AppReleaseStageStatus.DONE
      }
      if (releaseStatus == AppReleaseStageStatus.RUNNING || releaseStatus == AppReleaseStageStatus.DONE) {
        if (binariesStatus == AppReleaseStageStatus.WAITING) binariesStatus = AppReleaseStageStatus.DONE
        if (archivesStatus == AppReleaseStageStatus.WAITING) archivesStatus = AppReleaseStageStatus.DONE
        if (apkStatus == AppReleaseStageStatus.WAITING) apkStatus = AppReleaseStageStatus.DONE
      }
    }

    if (run.status == "queued" && binariesStatus == AppReleaseStageStatus.WAITING) binariesStatus = AppReleaseStageStatus.RUNNING
    promotePreviousStages()
    if (run.status in setOf("queued", "in_progress") &&
      listOf(binariesStatus, archivesStatus, apkStatus, releaseStatus).none { it == AppReleaseStageStatus.RUNNING || it == AppReleaseStageStatus.FAILED }
    ) {
      when {
        binariesStatus == AppReleaseStageStatus.WAITING -> binariesStatus = AppReleaseStageStatus.RUNNING
        archivesStatus == AppReleaseStageStatus.WAITING -> archivesStatus = AppReleaseStageStatus.RUNNING
        apkStatus == AppReleaseStageStatus.WAITING -> apkStatus = AppReleaseStageStatus.RUNNING
        releaseStatus == AppReleaseStageStatus.WAITING -> releaseStatus = AppReleaseStageStatus.RUNNING
      }
    }

    if (run.status == "completed" && run.conclusion == "success") {
      if (binariesStatus == AppReleaseStageStatus.WAITING) binariesStatus = AppReleaseStageStatus.DONE
      if (archivesStatus == AppReleaseStageStatus.WAITING) archivesStatus = AppReleaseStageStatus.DONE
      if (apkStatus == AppReleaseStageStatus.WAITING) apkStatus = AppReleaseStageStatus.DONE
      releaseStatus = if (releaseStatus == AppReleaseStageStatus.DONE) AppReleaseStageStatus.DONE else AppReleaseStageStatus.RUNNING
    }
    if (run.status == "completed" && run.conclusion in setOf("failure", "cancelled", "timed_out")) {
      if (listOf(binariesStatus, archivesStatus, apkStatus, releaseStatus).none { it == AppReleaseStageStatus.FAILED }) {
        when {
          release.isNotEmpty() -> releaseStatus = AppReleaseStageStatus.FAILED
          apk.isNotEmpty() -> apkStatus = AppReleaseStageStatus.FAILED
          archives.isNotEmpty() -> archivesStatus = AppReleaseStageStatus.FAILED
          else -> binariesStatus = AppReleaseStageStatus.FAILED
        }
      }
    }

    val failed = listOf(binariesStatus, archivesStatus, apkStatus, releaseStatus).any { it == AppReleaseStageStatus.FAILED }
    return AppReleaseBuildUi(
      status = if (failed) AppReleaseBuildStatus.FAILED else AppReleaseBuildStatus.PREPARING,
      runId = run.id,
      runUrl = run.htmlUrl.takeIf { it.isNotBlank() },
      messageRes = if (failed) R.string.app_update_release_failed_body else R.string.app_update_release_preparing_body,
      stages = listOf(
        AppReleaseBuildStageUi("binaries", R.string.app_update_stage_binaries, binariesStatus),
        AppReleaseBuildStageUi("archives", R.string.app_update_stage_archives, archivesStatus),
        AppReleaseBuildStageUi("apk", R.string.app_update_stage_apk, apkStatus),
        AppReleaseBuildStageUi("release", R.string.app_update_stage_release, releaseStatus),
        AppReleaseBuildStageUi("ready", R.string.app_update_stage_ready, readyStatus),
      ),
    )
  }

  private suspend fun refreshReleaseBuildStatus() {
    val current = _appUpdate.value
    val published = fetchPublishedBuildStatus(current.remoteVersionCode)
    val now = System.currentTimeMillis()

    if (published != null) {
      _appUpdate.update { state ->
        if (!state.bannerVisible || state.downloadUrl != null) state else state.copy(releaseBuild = published.ui)
      }

      if (published.overall == "ready") {
        val shouldConfirmRelease = lastReleaseReadyRunId != published.ui.runId ||
          now - lastReleaseReadyApiCheckAtMs >= 90_000L
        if (shouldConfirmRelease) {
          lastReleaseReadyRunId = published.ui.runId
          lastReleaseReadyApiCheckAtMs = now
          checkAppUpdateInternal(force = true, silent = true)
        }
      }

      val ageMs = published.updatedAtMs?.let { now - it }
      if (ageMs == null || ageMs in 0..180_000L) return
      // A milestone can legitimately take several minutes. Once the published document
      // becomes stale, use REST only as a slow fallback so a missed status upload cannot
      // leave the UI stuck forever.
    }

    // REST is only a fallback. Unauthenticated GitHub REST requests have a low per-IP
    // quota, so never poll workflow runs/jobs every few seconds.
    if (now - lastReleaseBuildApiFallbackAtMs < 90_000L) return
    lastReleaseBuildApiFallbackAtMs = now
    val fallback = fetchReleaseBuildUi(publishedSha = null) ?: return
    _appUpdate.update { state ->
      if (!state.bannerVisible || state.downloadUrl != null) state else state.copy(releaseBuild = fallback)
    }
  }

  private fun startReleaseBuildPolling() {
    appReleaseBuildPollJob?.cancel()
    appReleaseBuildPollJob = viewModelScope.launch(Dispatchers.IO + ceh) {
      while (isActive && _appUpdate.value.bannerVisible && _appUpdate.value.releaseBuild.status in setOf(AppReleaseBuildStatus.PREPARING, AppReleaseBuildStatus.FAILED)) {
        delay(20_000L)
        refreshReleaseBuildStatus()
      }
    }
  }

  private fun maybeCheckAppUpdate(force: Boolean) {
    if (!_appUpdate.value.enabled) return
    val liveBuildVisible = _appUpdate.value.bannerVisible && _appUpdate.value.releaseBuild.status in setOf(AppReleaseBuildStatus.PREPARING, AppReleaseBuildStatus.FAILED)
    if (!force && appUpdateCheckedThisSession && !liveBuildVisible) return
    appUpdateCheckedThisSession = true
    launchIO { checkAppUpdateInternal(force = force || liveBuildVisible, silent = liveBuildVisible) }
  }

  private suspend fun checkAppUpdateInternal(force: Boolean, silent: Boolean = false) {
    val manual = force && !silent
    if (!root.isAppUpdateCheckEnabled()) {
      if (manual) toast(str(R.string.mv_auto_001))
      return
    }
    if (!isNetworkAvailable()) {
      markGitHubApiOnline(false)
      _appUpdate.update { it.copy(checking = false) }
      if (manual) toast(str(R.string.mv_auto_002))
      return
    }

    val now = System.currentTimeMillis()
    val cooldownMs = 12L * 60L * 60L * 1000L
    val lastTs = root.getAppUpdateLastCheckTs()
    // If device clock moved backwards, don't lock the user out of checks.
    val withinCooldown = (lastTs > 0L) && (now >= lastTs) && ((now - lastTs) < cooldownMs)
    if (!force && withinCooldown) {
      return
    }

    _appUpdate.update { it.copy(enabled = true, checking = true, errorText = null) }

    // 1) Latest release
    val latestUrl = "https://api.github.com/repos/GAME-OVER-op/ZDT-D/releases/latest"
    val etagRel = root.getGitHubEtagLatestRelease()
    val (codeRel, bodyRel, newEtagRel) = runCatching { httpGetMaybeCached(latestUrl, etagRel) }
      .getOrElse {
        markGitHubApiOnline(false)
        _appUpdate.update { it.copy(checking = false) }
        if (manual) toast(str(R.string.mv_auto_003))
        return
      }

    val tag: String?
    val htmlUrl: String?
    when (codeRel) {
      200 -> {
        val js = runCatching { JSONObject(bodyRel ?: "{}") }.getOrNull() ?: JSONObject()
        tag = js.optString("tag_name").takeIf { it.isNotBlank() }
        htmlUrl = js.optString("html_url").takeIf { it.isNotBlank() }
        root.setCachedLatestReleaseTag(tag)
        root.setCachedLatestReleaseHtmlUrl(htmlUrl)
        root.setGitHubEtagLatestRelease(newEtagRel)
      }
      304 -> {
        tag = root.getCachedLatestReleaseTag()
        htmlUrl = root.getCachedLatestReleaseHtmlUrl()
      }
      else -> {
        _appUpdate.update { it.copy(checking = false) }
        if (manual) toast(str(R.string.mv_auto_003))
        return
      }
    }

    if (tag.isNullOrBlank()) {
      _appUpdate.update { it.copy(checking = false) }
      if (manual) toast(str(R.string.mv_auto_003))
      return
    }

    // 2) module.prop (always main)
    val modulePropUrl = "https://raw.githubusercontent.com/GAME-OVER-op/ZDT-D/main/module.prop"
    val etagProp = root.getGitHubEtagModuleProp()
    val (codeProp, bodyProp, newEtagProp) = runCatching { httpGetMaybeCached(modulePropUrl, etagProp) }
      .getOrElse {
        _appUpdate.update { it.copy(checking = false) }
        if (manual) toast(str(R.string.mv_auto_003))
        return
      }

    val remoteVersion: String?
    val remoteCode: Int?
    when (codeProp) {
      200 -> {
        val txt = bodyProp ?: ""
        remoteVersion = parseVersion(txt)
        remoteCode = parseVersionCode(txt)
        root.setCachedRemoteVersion(remoteVersion)
        root.setCachedRemoteVersionCode(remoteCode ?: 0)
        root.setGitHubEtagModuleProp(newEtagProp)
      }
      304 -> {
        remoteVersion = root.getCachedRemoteVersion()
        val c = root.getCachedRemoteVersionCode()
        remoteCode = if (c > 0) c else null
      }
      else -> {
        _appUpdate.update { it.copy(checking = false) }
        if (manual) toast(str(R.string.mv_auto_003))
        return
      }
    }

    if (remoteVersion.isNullOrBlank() || remoteCode == null || remoteCode <= 0) {
      _appUpdate.update { it.copy(checking = false) }
      if (manual) toast(str(R.string.mv_auto_003))
      return
    }

    // remoteCode is a var (filled through multiple branches), so keep it in a stable val for smart-casts.
    val rc = remoteCode!!

    // Preferred stable release tag for the version currently present in module.prop.
    // If latest release is still older, keep showing the preparation state instead of hiding the update.
    val tagVer = normalizeTagToVersion(tag)
    val stableTag = if (tagVer == remoteVersion) tag else "V${remoteVersion}"
    val stableHtmlUrl = if (tagVer == remoteVersion) htmlUrl else "https" + "://github.com/GAME-OVER-op/ZDT-D/releases/tag/${stableTag}"

    // Local comparison is based on the bundled module.prop inside the APK (next to the installer payload).
    // This ensures that online update checks follow the same versioning as the embedded module.
    val (localNameRaw, localCodeRaw) = readBundledModuleVersionAndCode()
    val localCode = localCodeRaw ?: BuildConfig.VERSION_CODE
    val localName = localNameRaw ?: BuildConfig.VERSION_NAME
    val downloadUrl = releaseApkUrl(stableTag)
    val updateAvailable = rc > localCode

    if (!updateAvailable) {
      root.setAppUpdateLastCheckTs(now)
      root.clearCachedAppUpdate()
      _appUpdate.update { it.copy(
        enabled = root.isAppUpdateCheckEnabled(),
        checking = false,
        bannerVisible = false,
        urgent = false,
        localVersionName = localName,
        localVersionCode = localCode,
        remoteVersionName = remoteVersion,
        remoteVersionCode = rc,
        releaseTag = stableTag,
        releaseHtmlUrl = stableHtmlUrl,
        downloadUrl = downloadUrl,
        releaseBuild = AppReleaseBuildUi(),
        errorText = null,
      ) }
      if (manual) toast(str(R.string.mv_auto_005))
      return
    }

    val urgent = (rc / 100 == localCode / 100) && (rc % 100 != 0)
    val releaseJson = fetchReleaseJsonByTag(stableTag)
    val releaseMeta = parseReleaseMeta(releaseJson?.optString("body"))
    val releaseVersionCode = releaseMeta?.versionCode ?: 0
    val releaseAssetReady = releaseMeta?.assetReady == true && releaseHasApkAsset(releaseJson)
    val releaseReady = releaseVersionCode >= rc && releaseAssetReady

    root.setAppUpdateLastCheckTs(now)
    root.setCachedAppUpdateAvailable(true)
    root.setCachedAppUpdateUrgent(urgent)
    root.setCachedAppUpdateReleaseTag(stableTag)
    root.setCachedAppUpdateReleaseHtmlUrl(stableHtmlUrl)
    root.setCachedAppUpdateRemoteVersion(remoteVersion)
    root.setCachedAppUpdateRemoteVersionCode(rc)
    root.setCachedAppUpdateFoundTs(now)

    if (!releaseReady) {
      val publishedStatus = fetchPublishedBuildStatus(rc)
      val buildUi = publishedStatus?.ui
        ?: fetchReleaseBuildUi(publishedSha = releaseMeta?.commit)
        ?: _appUpdate.value.releaseBuild.takeIf { it.status in setOf(AppReleaseBuildStatus.PREPARING, AppReleaseBuildStatus.FAILED) }
        ?: AppReleaseBuildUi(
          status = AppReleaseBuildStatus.PREPARING,
          messageRes = R.string.app_update_release_preparing_body,
          stages = defaultReleaseBuildStages(AppReleaseStageStatus.RUNNING),
        )
      root.setCachedAppUpdateDownloadUrl(null)
      _appUpdate.update { it.copy(
        enabled = root.isAppUpdateCheckEnabled(),
        checking = false,
        urgent = urgent,
        localVersionName = localName,
        localVersionCode = localCode,
        remoteVersionName = remoteVersion,
        remoteVersionCode = rc,
        releaseTag = stableTag,
        releaseHtmlUrl = stableHtmlUrl,
        downloadUrl = null,
        releaseBuild = buildUi,
        errorText = null,
      ).showAvailableApkUpdate(manual) }
      startReleaseBuildPolling()
      if (manual) toast(str(R.string.app_update_release_preparing_title))
      return
    }

    appReleaseBuildPollJob?.cancel()
    root.setCachedAppUpdateDownloadUrl(downloadUrl)
    _appUpdate.update { it.copy(
      enabled = root.isAppUpdateCheckEnabled(),
      checking = false,
      urgent = urgent,
      localVersionName = localName,
      localVersionCode = localCode,
      remoteVersionName = remoteVersion,
      remoteVersionCode = rc,
      releaseTag = stableTag,
      releaseHtmlUrl = stableHtmlUrl,
      downloadUrl = downloadUrl,
      releaseBuild = AppReleaseBuildUi(
        status = AppReleaseBuildStatus.READY,
        stages = listOf(
          AppReleaseBuildStageUi("binaries", R.string.app_update_stage_binaries, AppReleaseStageStatus.DONE),
          AppReleaseBuildStageUi("archives", R.string.app_update_stage_archives, AppReleaseStageStatus.DONE),
          AppReleaseBuildStageUi("apk", R.string.app_update_stage_apk, AppReleaseStageStatus.DONE),
          AppReleaseBuildStageUi("release", R.string.app_update_stage_release, AppReleaseStageStatus.DONE),
          AppReleaseBuildStageUi("ready", R.string.app_update_stage_ready, AppReleaseStageStatus.DONE),
        ),
      ),
      errorText = null,
    ).showAvailableApkUpdate(manual) }

    if (manual) {
      toast(if (urgent) str(R.string.mv_auto_006) else str(R.string.mv_auto_007))
    }
  }


private fun restoreCachedAppUpdateState() {
  // If checks are disabled, hide banner and clear persisted "available" flag (to avoid surprises).
  if (!root.isAppUpdateCheckEnabled()) {
    root.clearCachedAppUpdate()
    _appUpdate.update { it.copy(enabled = false, bannerVisible = false, urgent = false) }
    return
  }

  val available = root.isCachedAppUpdateAvailable()
  if (!available) return

  val remoteCode = root.getCachedAppUpdateRemoteVersionCode()
  val remoteVer = root.getCachedAppUpdateRemoteVersion()
  val tag = root.getCachedAppUpdateReleaseTag()
  val htmlUrl = root.getCachedAppUpdateReleaseHtmlUrl()
  val cachedDownloadUrl = root.getCachedAppUpdateDownloadUrl()
  // Full-root and online builds share the same package/preferences. Rebuild a
  // persisted URL from the release tag so installing one flavor over the other
  // can never reuse the previous flavor's APK URL.
  val downloadUrl = when {
    cachedDownloadUrl.isNullOrBlank() -> null
    !tag.isNullOrBlank() -> releaseApkUrl(tag)
    isExpectedReleaseApkUrl(cachedDownloadUrl) -> cachedDownloadUrl
    else -> null
  }
  if (downloadUrl != cachedDownloadUrl) {
    root.setCachedAppUpdateDownloadUrl(downloadUrl)
  }
  val urgent = root.getCachedAppUpdateUrgent()

  // Local comparison is based on bundled module.prop in the APK.
  val (localNameRaw, localCodeRaw) = readBundledModuleVersionAndCode()
  val localCode = localCodeRaw ?: BuildConfig.VERSION_CODE
  val localName = localNameRaw ?: BuildConfig.VERSION_NAME

  // If app was updated and now includes the newer module version, drop the banner.
  if (remoteCode > 0 && localCode >= remoteCode) {
    root.clearCachedAppUpdate()
    _appUpdate.update { it.copy(
      enabled = true,
      checking = false,
      bannerVisible = false,
      urgent = false,
      localVersionName = localName,
      localVersionCode = localCode,
      remoteVersionName = null,
      remoteVersionCode = null,
      releaseTag = null,
      releaseHtmlUrl = null,
      downloadUrl = null,
      releaseBuild = AppReleaseBuildUi(),
      errorText = null,
    ) }
    return
  }

  _appUpdate.update { it.copy(
    enabled = true,
    checking = false,
    urgent = urgent,
    localVersionName = localName,
    localVersionCode = localCode,
    remoteVersionName = remoteVer,
    remoteVersionCode = remoteCode.takeIf { it > 0 },
    releaseTag = tag,
    releaseHtmlUrl = htmlUrl,
    downloadUrl = downloadUrl,
    releaseBuild = if (downloadUrl.isNullOrBlank()) {
      AppReleaseBuildUi(
        status = AppReleaseBuildStatus.PREPARING,
        messageRes = R.string.app_update_release_preparing_body,
        stages = defaultReleaseBuildStages(AppReleaseStageStatus.RUNNING),
      )
    } else {
      AppReleaseBuildUi()
    },
    errorText = null,
  ).showAvailableApkUpdate() }
  if (downloadUrl.isNullOrBlank() && _appUpdate.value.bannerVisible) {
    startReleaseBuildPolling()
  }
}

fun onAppResumed() {
  // Re-sync banner state first so cached preparing states immediately enter live polling.
  restoreCachedAppUpdateState()
  val liveBuildVisible = _appUpdate.value.bannerVisible &&
    _appUpdate.value.releaseBuild.status in setOf(AppReleaseBuildStatus.PREPARING, AppReleaseBuildStatus.FAILED)
  if (liveBuildVisible) {
    // Refresh the workflow-published HTTPS status immediately without spending REST API quota.
    launchIO { refreshReleaseBuildStatus() }
  } else {
    maybeCheckAppUpdate(force = false)
  }
}

fun onApkInstallerReturned(filePath: String?) {
  if (filePath.isNullOrBlank()) return
  AppStorageMaintenance.deleteCacheArtifact(ctx, filePath)
  if (_appUpdate.value.downloadedPath == filePath) {
    _appUpdate.update {
      it.copy(
        downloadedPath = null,
        needsUnknownSourcesPermission = false,
        downloading = false,
        downloadPercent = 0,
        downloadSpeedBytesPerSec = 0,
      )
    }
  }
  if (pendingFullRootFallbackApkPath == filePath) {
    pendingFullRootFallbackApkPath = null
  }
}

private fun clearDownloadedUpdateApk() {
    val p = _appUpdate.value.downloadedPath
    if (!p.isNullOrBlank()) {
      AppStorageMaintenance.deleteCacheArtifact(ctx, p)
    }
    _appUpdate.update { it.copy(downloadedPath = null, needsUnknownSourcesPermission = false) }
  }

  private fun updateDownloadUi(
    downloading: Boolean,
    percent: Int,
    speedBps: Long,
    path: String?,
    err: String? = null,
  ) {
    _appUpdate.update {
      it.copy(
        downloading = downloading,
        downloadPercent = percent,
        downloadSpeedBytesPerSec = max(0, speedBps),
        downloadedPath = path,
        errorText = err,
      )
    }
  }

  private fun canRequestPackageInstalls(): Boolean {
    return runCatching {
      ctx.packageManager.canRequestPackageInstalls()
    }.getOrDefault(false)
  }

  private fun hasPostNotificationsPermission(): Boolean {
    if (Build.VERSION.SDK_INT < 33) return true
    return ContextCompat.checkSelfPermission(
      ctx,
      android.Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED
  }

  private suspend fun downloadLatestApk(url: String): String? {
    check(isExpectedReleaseApkUrl(url)) {
      "Unexpected update APK URL for ${releaseDistribution()} distribution"
    }
    val dest = File(ctx.cacheDir, "zdt_app_update.apk")
    runCatching { dest.delete() }

    val req = Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .build()

    githubHttp.newCall(req).execute().use { resp ->
      if (!resp.isSuccessful) return null
      val body = resp.body ?: return null
      val total = body.contentLength().takeIf { it > 0 } ?: -1L

      body.byteStream().use { input ->
        FileOutputStream(dest).use { out ->
          val buf = ByteArray(64 * 1024)
          var read: Int
          var done = 0L
          var lastBytes = 0L
          var lastTs = System.currentTimeMillis()
          var speedBps = 0L

          while (true) {
            read = input.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
            done += read.toLong()

            val now = System.currentTimeMillis()
            if (now - lastTs >= 500) {
              val deltaBytes = done - lastBytes
              val deltaMs = (now - lastTs).coerceAtLeast(1)
              speedBps = (deltaBytes * 1000L) / deltaMs
              lastBytes = done
              lastTs = now
            }

            val pct = if (total > 0) ((done * 100L) / total).toInt() else 0
            updateDownloadUi(
              downloading = true,
              percent = pct.coerceIn(0, 100),
              speedBps = speedBps,
              path = dest.absolutePath,
              err = null,
            )
          }
        }
      }
    }
    validateDownloadedAppUpdateApk(dest)
    return dest.absolutePath
  }

  @Suppress("DEPRECATION")
  private fun validateDownloadedAppUpdateApk(apk: File) {
    check(apk.isFile && apk.length() > 0L) { "Downloaded update APK is empty" }
    val info = ctx.packageManager.getPackageArchiveInfo(
      apk.absolutePath,
      PackageManager.GET_META_DATA,
    ) ?: error("Unable to inspect downloaded update APK")
    check(info.packageName == BuildConfig.APPLICATION_ID) { "Update APK package mismatch" }
    val distribution = info.applicationInfo?.metaData
      ?.getString(APP_DISTRIBUTION_META_DATA)
      .orEmpty()
    check(distribution == releaseDistribution()) {
      "Update APK distribution mismatch: expected=${releaseDistribution()} actual=$distribution"
    }
  }

  private suspend fun readBootIdRoot(): String {
    val r = root.execRootSh("cat /proc/sys/kernel/random/boot_id 2>/dev/null || true")
    return r.out.joinToString("\n").trim()
  }

  private suspend fun snapshotAndUpdateBootState(): Boolean {
    val current = runCatching { readBootIdRoot() }.getOrDefault("")
    if (current.isBlank()) return false
    val prev = runCatching { root.getLastSeenBootId() }.getOrNull()?.trim().orEmpty()
    val changed = prev.isNotBlank() && prev != current
    if (prev != current) runCatching { root.setLastSeenBootId(current) }
    return changed
  }


  private suspend fun determinePendingModuleAction(activeInstalled: Boolean): RootConfigManager.PendingModuleAction {
    val marked = runCatching { root.readPendingModuleAction("ZDT-D") }.getOrDefault(RootConfigManager.PendingModuleAction.NONE)
    if (marked != RootConfigManager.PendingModuleAction.NONE) return marked
    return if (activeInstalled) RootConfigManager.PendingModuleAction.UPDATE else RootConfigManager.PendingModuleAction.INSTALL
  }

  private suspend fun isRealModuleUpdate(pendingCode: Int?): Boolean {
    val marked = runCatching { root.readPendingModuleAction("ZDT-D") }.getOrDefault(RootConfigManager.PendingModuleAction.NONE)
    if (marked == RootConfigManager.PendingModuleAction.INSTALL || marked == RootConfigManager.PendingModuleAction.REINSTALL) return false
    if (marked == RootConfigManager.PendingModuleAction.UPDATE) return true

    // Heuristic fallback:
    // If a module is already installed AND there is a staged module under modules_update,
    // treat the flow as UPDATE even when versionCode is missing (some module.prop variants
    // may not include it). Reinstall flows are excluded by the markers above and by
    // moduleReinstallRequired / tamper flags in UI gating.
    val hasActive = runCatching { root.execRoot("sh -c 'test -f /data/adb/modules/ZDT-D/module.prop'").isSuccess }.getOrDefault(false)
    val hasStaged = runCatching { root.execRoot("sh -c 'test -f /data/adb/modules_update/ZDT-D/module.prop'").isSuccess }.getOrDefault(false)
    if (hasActive && hasStaged) {
      val activeText = runCatching { root.readTextFile("/data/adb/modules/ZDT-D/module.prop") }.getOrDefault("")
      val activeCode = parseVersionCode(activeText)
      // If either side lacks versionCode, assume it's an update (but only when module is already installed).
      if (activeCode == null || pendingCode == null) return true
      return pendingCode > activeCode
    }

    val activeText = runCatching { root.readTextFile("/data/adb/modules/ZDT-D/module.prop") }.getOrDefault("")
    val activeCode = parseVersionCode(activeText)
    if (activeCode == null || pendingCode == null) return false
    return pendingCode > activeCode
  }

  private suspend fun rememberPendingModuleAction(action: RootConfigManager.PendingModuleAction) {
    runCatching { root.writePendingModuleAction(action, "ZDT-D") }
  }

  private suspend fun clearPendingModuleActionIfApplied() {
    runCatching { root.clearPendingModuleAction("ZDT-D") }
  }

  fun ensureRootAndLoadToken() {
    if (_rootState.value != RootState.CHECKING) return
    launchIO {
      val ok = runCatching { root.testRoot() }.getOrDefault(false)
      if (!ok) {
        _rootState.value = RootState.DENIED
        log("ERR", str(R.string.log_root_access_required))
        return@launchIO
      }
      _rootState.value = RootState.GRANTED

      val bootChanged = snapshotAndUpdateBootState()

      val token = runCatching { root.readApiToken() }.getOrDefault("")
      _uiState.update { it.copy(token = token) }
      if (token.isBlank()) {
        log("WARN", str(R.string.log_api_token_missing_fmt, "/data/adb/modules/ZDT-D/api/token"))
      }

      val id = "ZDT-D"
      val activeInstalled = runCatching {
        root.execRoot("sh -c 'test -f /data/adb/modules/${id}/module.prop'").isSuccess
      }.getOrDefault(false)

      // 1) If an update is staged, the device must reboot so Magisk can apply it.
      val updatePending = runCatching { root.isModuleUpdatePending() }.getOrDefault(false)
      if (updatePending) {
        val pendingText = runCatching { root.readTextFile("/data/adb/modules_update/${id}/module.prop") }.getOrDefault("")
        val pendingCode = parseVersionCode(pendingText)
        val pendingAction = runCatching { root.readPendingModuleAction("ZDT-D") }.getOrDefault(RootConfigManager.PendingModuleAction.NONE)
        val stagedUpdateIsRealUpdate = when (pendingAction) {
          RootConfigManager.PendingModuleAction.UPDATE -> true
          RootConfigManager.PendingModuleAction.INSTALL,
          RootConfigManager.PendingModuleAction.REINSTALL -> false
          RootConfigManager.PendingModuleAction.NONE -> isRealModuleUpdate(pendingCode)
        }
        val isProblemReinstall = pendingAction == RootConfigManager.PendingModuleAction.REINSTALL
        val reason = if (stagedUpdateIsRealUpdate && pendingCode != null) {
          str(R.string.mv_reboot_pending_update, pendingCode)
        } else {
          str(R.string.mv_reboot_pending_install)
        }
        _setup.update { st ->
          st.copy(
            step = SetupStep.REBOOT,
            rebootRequiredText = reason,
            rebootPendingIsUpdate = stagedUpdateIsRealUpdate,
            showUpdatePrompt = false,
            updatePromptMandatory = false,
            updatePromptTitle = "",
            updatePromptText = "",
            moduleReinstallRequired = isProblemReinstall,
            tamperReinstallPendingReboot = if (stagedUpdateIsRealUpdate) false else runCatching { root.isTamperReinstallPendingReboot() }.getOrDefault(false),
            explicitReinstallRequested = isProblemReinstall,
          )
        }
        return@launchIO
      }


      // 2) Check if module is installed in the active directory (modules).
      val installed = runCatching {
        root.execRoot("sh -c 'test -f /data/adb/modules/${id}/module.prop'").isSuccess
      }.getOrDefault(false)
      if (installed) clearPendingModuleActionIfApplied()

      val oldVer = runCatching { root.hasOldModuleVersionWebroot() }.getOrDefault(false)

      if (!installed) {
        val bundledBuild = readBundledModuleBuildInfo()
        _setup.update { st ->
          st.copy(
            step = SetupStep.INSTALL,
            oldVersionDetected = oldVer,
            showUpdatePrompt = false,
            buildType = bundledBuild?.buildType ?: "service",
            buildNumber = bundledBuild?.buildNumber,
            buildVersionName = bundledBuild?.versionName ?: BuildConfig.VERSION_NAME,
            buildVersionCode = bundledBuild?.versionCode ?: BuildConfig.VERSION_CODE,
            installedVersionName = "",
            installedVersionCode = null,
            installedBuildNumber = null,
            moduleReinstallRequired = false,
            tamperReinstallPendingReboot = runCatching { root.isTamperReinstallPendingReboot() }.getOrDefault(false),
            explicitReinstallRequested = false,
          )
        }
        return@launchIO
      }

      // Mark setup done (we still verify versions/layout below).
      root.setSetupDone(true)

      // 3) Anti-tamper / legacy layout detection.
      val legacyLayout = runCatching { root.hasLegacySystemDir() }.getOrDefault(false)
      if (legacyLayout) {
        runCatching { root.setTamperReinstallPendingReboot(true) }
        _setup.update { st ->
          st.copy(
            step = SetupStep.INSTALL,
            oldVersionDetected = oldVer,
            preInstallWarning = str(R.string.mv_auto_009) +
              str(R.string.mv_auto_010),
            showUpdatePrompt = false,
            moduleReinstallRequired = true,
            tamperReinstallPendingReboot = true,
            explicitReinstallRequested = false,
          )
        }
        return@launchIO
      }

      // 4) Version gate.
      val installedText = runCatching { root.readTextFile("/data/adb/modules/${id}/module.prop") }.getOrDefault("")
      val installedCode = parseVersionCode(installedText)
      val minSupported = 29000

      if (installedCode != null && installedCode < minSupported) {
        runCatching { root.setTamperReinstallPendingReboot(true) }
        _setup.update { st ->
          st.copy(
            step = SetupStep.INSTALL,
            oldVersionDetected = oldVer,
            preInstallWarning = str(R.string.mv_module_version_unsupported, installedCode),
            showUpdatePrompt = false,
            moduleReinstallRequired = true,
            tamperReinstallPendingReboot = true,
            explicitReinstallRequested = false,
          )
        }
        return@launchIO
      }

      // Clear sticky anti-tamper reinstall state after a real reboot if module is clean again.
      if (bootChanged) {
        runCatching { root.setTamperReinstallPendingReboot(false) }
      }
      val stickyTamperPending = runCatching { root.isTamperReinstallPendingReboot() }.getOrDefault(false)

      // 5) Build identity + optional bundled-module update prompt.
      // A real module versionCode upgrade must always auto-expand on a launcher cold start,
      // regardless of whether this workflow run is labelled release or service. A service-only
      // buildNumber update within the same versionCode stays available through the compact card.
      val installedBuild = parseModuleBuildInfo(installedText)
      val bundledBuild = readBundledModuleBuildInfo()
      val buildUpdateAvailable = bundledBuild != null &&
        installedCode != null &&
        installedCode >= minSupported &&
        isBundledModuleBuildNewer(installedBuild, bundledBuild)
      val buildType = bundledBuild?.buildType ?: "service"
      val bundledCodeForPrompt = bundledBuild?.versionCode
      val isVersionCodeUpgrade = installedCode != null &&
        bundledCodeForPrompt != null &&
        bundledCodeForPrompt > installedCode
      val autoExpandUpdate = startedFromLauncher && buildUpdateAvailable && isVersionCodeUpgrade
      val bundledVersionName = bundledBuild?.versionName ?: BuildConfig.VERSION_NAME
      val bundledVersionCode = bundledBuild?.versionCode ?: BuildConfig.VERSION_CODE
      val installedVersionName = installedBuild.versionName ?: "?"
      val installedBuildNumber = installedBuild.buildNumber?.toString() ?: "?"
      val bundledBuildNumber = bundledBuild?.buildNumber?.toString() ?: "?"
      val promptText = if (buildUpdateAvailable) {
        str(
          R.string.mv_module_build_update_prompt_text,
          installedVersionName,
          installedCode?.toString() ?: "?",
          installedBuildNumber,
          buildType,
          bundledVersionName,
          bundledVersionCode.toString(),
          bundledBuildNumber,
        )
      } else ""

      _setup.update { st ->
        st.copy(
          step = SetupStep.DONE,
          oldVersionDetected = oldVer,
          preInstallWarning = null,
          rebootRequiredText = "",
          showUpdatePrompt = autoExpandUpdate,
          explicitReinstallRequested = false,
          updatePromptMandatory = false,
          updatePromptTitle = if (buildUpdateAvailable) str(R.string.mv_module_update_available) else "",
          updatePromptText = promptText,
          buildType = buildType,
          buildNumber = bundledBuild?.buildNumber,
          buildVersionName = bundledVersionName,
          buildVersionCode = bundledVersionCode,
          installedVersionName = installedBuild.versionName.orEmpty(),
          installedVersionCode = installedBuild.versionCode,
          installedBuildNumber = installedBuild.buildNumber,
          buildUpdateAvailable = buildUpdateAvailable,
          updatePromptAutoExpand = autoExpandUpdate,
          moduleReinstallRequired = false,
          tamperReinstallPendingReboot = stickyTamperPending,
        )
      }

      // Start daemon handshake / polling only after setup is complete.
      maybeStartForegroundJobs()
    }
  }

  /**
   * Called from Activity.onStart/onStop.
   * We keep all polling strictly foreground-only.
   */
  fun setAppVisible(visible: Boolean) {
    appVisible = visible
    if (!visible) {
      startupJob?.cancel(); startupJob = null
      statusJob?.cancel(); statusJob = null
      stopStatsPowerSampling()
      daemonLogJob?.cancel(); daemonLogJob = null
      settingsRefreshJob?.cancel(); settingsRefreshJob = null
      return
    }

    maybeStartForegroundJobs()
  }

  private fun maybeStartForegroundJobs() {
    if (!appVisible) return
    if (_rootState.value != RootState.GRANTED) return
    if (!isSetupDone()) return

    // Background update check (non-blocking).
    maybeCheckAppUpdate(force = false)

    if (startupCompleted) {
      if (activeMainTabHint == "STATS") startStatsPowerSampling()
      startStatusPolling()
      startDaemonLogPolling()
      refreshPrograms()
      return
    }

    if (startupJob?.isActive == true) return
    startStartupHandshake()
  }

  override fun setActiveMainTab(tab: String) {
    val previousTab = activeMainTabHint
    val wasHome = previousTab == "HOME"
    activeMainTabHint = tab

    if (previousTab == "SETTINGS" && tab != "SETTINGS") {
      settingsRefreshJob?.cancel()
      settingsRefreshJob = null
      if (tab != "HOME" && startupCompleted && appVisible && _rootState.value == RootState.GRANTED && isSetupDone()) {
        startDaemonLogPolling()
      }
    }

    if (!wasHome && tab == "HOME") {
      refreshDaemonLog()
      if (appVisible && _rootState.value == RootState.GRANTED && isSetupDone()) {
        // If the previous tab put daemon log polling into the long background delay,
        // restart it so HOME immediately switches back to the fast live-tail interval.
        startDaemonLogPolling()
      }
    }

    if (tab == "STATS") {
      if (previousTab != "STATS") startStatsPowerSampling()
    } else if (previousTab == "STATS") {
      stopStatsPowerSampling()
    }

    // Apply the new screen-aware status cadence immediately instead of waiting for
    // the previous tab's delay to expire. Statistics gets a fresh sample on entry.
    if (previousTab != tab && startupCompleted && appVisible && _rootState.value == RootState.GRANTED && isSetupDone()) {
      startStatusPolling()
    }
  }

  private fun currentStatusPollDelayMs(): Long = when (activeMainTabHint) {
    "HOME" -> 5_800L
    "STATS" -> 5_000L
    "APPS" -> 9_500L
    "SETTINGS" -> 20_000L
    else -> 10_500L
  }

  private fun currentDaemonLogPollDelayMs(): Long = when (activeMainTabHint) {
    "HOME" -> 650L
    "SETTINGS" -> 30_000L
    else -> 15_000L
  }

  private fun moduleDirExists(): Boolean = runCatching {
    root.execRoot("sh -c 'test -d /data/adb/modules/ZDT-D'").isSuccess
  }.getOrDefault(false)

  private fun moduleStructureLooksValid(): Boolean = runCatching {
    root.execRoot(
      "sh -c 'test -f /data/adb/modules/ZDT-D/module.prop && test -d /data/adb/modules/ZDT-D/api && test -d /data/adb/modules/ZDT-D/working_folder && test -f /data/adb/modules/ZDT-D/service.sh'"
    ).isSuccess
  }.getOrDefault(false)

  private fun setStartupStage(stage: StartupStage) {
    _uiState.update { st ->
      st.copy(startup = st.startup.copy(visible = true, stage = stage, errorText = ""))
    }
  }

  private suspend fun waitForStartupElapsed(startedAt: Long, minElapsedMs: Long) {
    val remaining = minElapsedMs - (System.currentTimeMillis() - startedAt)
    if (remaining > 0L) delay(remaining)
  }

  private fun createStartupTimingPlan(): StartupTimingPlan {
    val totalMs = Random.nextLong(startupMinVisibleMsRange.first, startupMinVisibleMsRange.last + 1L)
    val remainingBeforeComplete = (totalMs - startupMinCompleteMs).coerceAtLeast(
      startupMinConnectingMsFloor + startupMinLoadingMsFloor
    )
    val maxConnecting = minOf(
      3_200L,
      (remainingBeforeComplete - startupMinLoadingMsFloor).coerceAtLeast(startupMinConnectingMsFloor)
    )
    val connectingEndMs = if (maxConnecting <= startupMinConnectingMsFloor) {
      startupMinConnectingMsFloor
    } else {
      Random.nextLong(startupMinConnectingMsFloor, maxConnecting + 1L)
    }
    return StartupTimingPlan(
      totalMs = totalMs,
      connectingEndMs = connectingEndMs,
      completeMs = startupMinCompleteMs,
    )
  }

  private fun beginStartupHandshake(plan: StartupTimingPlan) {
    _uiState.update { st ->
      st.copy(
        startup = StartupUiState(
          visible = true,
          stage = StartupStage.CONNECTING_DAEMON,
          errorText = "",
          moduleFound = false,
          moduleStructureOk = true,
          connectingDurationMs = plan.connectingEndMs.toInt(),
          loadingDurationMs = plan.loadingDurationMs.toInt(),
          completeDurationMs = plan.completeMs.toInt(),
        )
      )
    }
  }

  private fun finishStartupHandshake() {
    startupCompleted = true
    startupJob = null
    _uiState.update { st ->
      st.copy(
        startup = st.startup.copy(
          visible = true,
          stage = StartupStage.COMPLETE,
          errorText = "",
        ),
        daemonUnavailableVisible = false,
      )
    }
    if (activeMainTabHint == "STATS") startStatsPowerSampling()
    startStatusPolling()
    startDaemonLogPolling()
    refreshPrograms()
    refreshDaemonSettings()
    launchIO {
      delay(startupMinCompleteMs)
      _uiState.update { it.copy(startup = StartupUiState.hidden(), daemonUnavailableVisible = false) }
    }
  }


  private fun handleDaemonUnreachable() {
    _uiState.update { st ->
      if (st.remoteTargetName.isNotBlank()) {
        st.copy(daemonOnline = false, daemonUnavailableVisible = false)
      } else {
        val showOverlay = startupCompleted && appVisible && daemonRestartJob?.isActive != true
        val nextVisible = if (showOverlay) true else st.daemonUnavailableVisible
        if (!st.daemonOnline && st.daemonUnavailableVisible == nextVisible) st
        else st.copy(daemonOnline = false, daemonUnavailableVisible = nextVisible)
      }
    }
  }

  private fun noteStatusPollSuccess(now: Long = System.currentTimeMillis()) {
    statusPollFailureCount = 0
    lastStatusOkAtMs = now
  }

  private fun handleStatusPollFailure(source: String, error: Throwable) {
    val now = System.currentTimeMillis()
    val failures = (statusPollFailureCount + 1).coerceAtMost(Int.MAX_VALUE)
    statusPollFailureCount = failures
    val recentlyOk = lastStatusOkAtMs > 0L && (now - lastStatusOkAtMs) < statusPollGraceMs
    val message = error.message ?: error.toString()

    if (failures >= statusPollFailureThreshold && !recentlyOk) {
      handleDaemonUnreachable()
      log("ERR", "$source failed after $failures attempts: $message")
      lastStatusPollWarnLogAtMs = now
      return
    }

    if ((now - lastStatusPollWarnLogAtMs) >= statusPollWarnLogThrottleMs) {
      log("WARN", "temporary $source failed ($failures/$statusPollFailureThreshold): $message")
      lastStatusPollWarnLogAtMs = now
    }
  }

  private fun failStartupHandshake() {
    startupCompleted = false
    startupJob = null
    val moduleFound = moduleDirExists()
    val structureOk = if (moduleFound) moduleStructureLooksValid() else false
    val msg = if (moduleFound) {
      if (structureOk) str(R.string.startup_daemon_failed_module_found)
      else str(R.string.startup_daemon_failed_module_broken)
    } else {
      str(R.string.startup_daemon_failed_module_missing)
    }
    _uiState.update { st ->
      st.copy(
        daemonOnline = false,
        startup = StartupUiState(
          visible = true,
          stage = StartupStage.FAILED,
          errorText = msg,
          moduleFound = moduleFound,
          moduleStructureOk = structureOk,
        )
      )
    }
  }


  private fun startStartupHandshake(): Job {
  startupJob?.cancel()
  val job = launchIO {
    startupCompleted = false
    val startupStartedAt = System.currentTimeMillis()
    val timingPlan = createStartupTimingPlan()
    val loadingStageStartAt = timingPlan.connectingEndMs + timingPlan.loadingDurationMs

    beginStartupHandshake(timingPlan)
    val deadline = startupStartedAt + 10_000L
    while (isActive && System.currentTimeMillis() < deadline) {
      try {
        val rep = api.getStatus()
        _uiState.update { it.copy(status = rep, daemonOnline = true, daemonUnavailableVisible = false) }
        root.setCachedServiceOn(ApiModels.isServiceOn(rep))
        waitForStartupElapsed(startupStartedAt, timingPlan.connectingEndMs)
        if (!isActive) return@launchIO
        setStartupStage(StartupStage.LOADING_STATUS)
        // Load the data the interface opens onto while the "initializing"
        // stage is showing, and keep that stage until the fetches actually
        // finish. Completing on the stage timer alone left the "loaded"
        // indicator ahead of the data: on slow devices the first program
        // screen opened before the programs list and daemon settings arrived.
        val programsLoad = launch { refreshProgramsNow(force = false) }
        val settingsLoad = launch { runCatching { refreshDaemonSettingsNow() } }
        waitForStartupElapsed(startupStartedAt, loadingStageStartAt)
        if (!isActive) return@launchIO
        programsLoad.join()
        settingsLoad.join()
        if (!isActive) return@launchIO
        finishStartupHandshake()
        return@launchIO
      } catch (_: Throwable) {
      }
      delay(700)
    }
    failStartupHandshake()
  }
  startupJob = job
  return job
}

  override fun retryDaemonStartup() {
    if (_rootState.value != RootState.GRANTED || !isSetupDone() || !appVisible) return
    startStartupHandshake()
  }

  /** Restart a local daemon whose API is unavailable, then retry the startup handshake. */
  override fun startDaemonManually() {
    if (_rootState.value != RootState.GRANTED || !isSetupDone() || !appVisible) return
    if (_uiState.value.remoteTargetName.isNotBlank() || _uiState.value.daemonOnline) return
    if (daemonRestartJob?.isActive == true) return
    _uiState.update { it.copy(daemonUnavailableVisible = false) }

    daemonRestartJob = launchIO {
      val started = try {
        daemonProcessControl.restart()
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Throwable) {
        log("ERR", "manual daemon restart error: ${e.message ?: e}")
        false
      }
      if (!started) log("ERR", "manual daemon restart failed")
      if (appVisible) startStartupHandshake().join()
    }
  }

  override fun retryRoot() {
    // If the user denied the initial Magisk prompt, libsu may keep a non-root shell cached.
    // Reset it so Magisk can show the prompt again on retry.
    runCatching { root.resetRootShell() }
    _rootState.value = RootState.CHECKING
    ensureRootAndLoadToken()
  }

  override fun openRemoteSetup() {
    // Remote control is intentionally disabled/hidden for now: the feature is not stable yet.
    // Keep the implementation in the project so it can be restored and continued later.
    log("WARN", "remote setup is disabled")
    return

    @Suppress("UNREACHABLE_CODE")
    val intent = Intent(ctx, RemoteSetupActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { ctx.startActivity(intent) }
      .onFailure { log("ERR", "remote setup open failed: ${it.message ?: it}") }
  }

  override fun exitRemoteControl() {
    RemoteControlCenter.exit()
    launchIO {
      val token = runCatching { root.readApiToken() }.getOrDefault("")
      _uiState.update { it.copy(token = token) }
    }
    log("OK", "remote disconnected")
  }

  override fun acceptWelcome() {
    root.setWelcomeAccepted(true)
    _setup.update { it.copy(step = SetupStep.ROOT) }
  }

  private fun updateInstallProgress(percent: Int, label: String) {
    _setup.update {
      it.copy(
        installProgressPercent = percent.coerceIn(0, 100),
        installProgressLabel = label,
      )
    }
  }

  private fun updateInstallProgress(@androidx.annotation.StringRes labelRes: Int, percent: Int) {
    updateInstallProgress(percent, str(labelRes))
  }

  private fun readZygiskInstallMarker(): Boolean {
    if (_rootState.value != RootState.GRANTED) return false
    return runCatching {
      root.execRootSh("test -f /data/adb/ZDT-D/zygisk").isSuccess
    }.getOrDefault(false)
  }

  private fun moduleInstallerLabel(installer: RootConfigManager.ModuleInstaller): String {
    return when (installer) {
      RootConfigManager.ModuleInstaller.MAGISK -> "Magisk"
      RootConfigManager.ModuleInstaller.KSU -> str(R.string.mv_auto_013)
      RootConfigManager.ModuleInstaller.APATCH -> "APatch"
      RootConfigManager.ModuleInstaller.UNKNOWN -> str(R.string.mv_auto_014)
    }
  }

  private fun hasZygiskInstallErrorMarker(logText: String): Boolean {
    return logText.contains("ZDTD_ZYGISK_")
  }

  private fun hasMetamoduleInstallBlockedMarker(logText: String): Boolean {
    return logText.contains("Metamodule installation blocked", ignoreCase = true) ||
      logText.contains("A metamodule with custom installer is active", ignoreCase = true)
  }

  override fun refreshZygiskInstallMarker() {
    if (_rootState.value != RootState.GRANTED) {
      _setup.update {
        it.copy(
          installZygiskRequested = false,
          showZygiskInstallConfirm = false,
          showKsuApatchZygiskWarning = false,
        )
      }
      return
    }
    launchIO {
      val enabled = readZygiskInstallMarker()
      val installer = runCatching { root.detectModuleInstaller() }.getOrDefault(RootConfigManager.ModuleInstaller.UNKNOWN)
      val label = moduleInstallerLabel(installer)
      val showZygiskWarning = installer == RootConfigManager.ModuleInstaller.KSU || installer == RootConfigManager.ModuleInstaller.APATCH
      _setup.update {
        it.copy(
          installZygiskRequested = enabled,
          installerLabel = label,
          showKsuApatchZygiskWarning = showZygiskWarning,
        )
      }
    }
  }

  private fun hasInstalledModuleForSettings(): Boolean =
    _setup.value.installedVersionName.isNotBlank() || _setup.value.installedVersionCode != null

  override fun refreshPreserveWorkingFolder() {
    if (_rootState.value != RootState.GRANTED) {
      _setup.update { it.copy(preserveWorkingFolder = false) }
      return
    }
    if (!hasInstalledModuleForSettings()) {
      // First install: the transfer card is irrelevant and a stale flag must not survive.
      _setup.update { it.copy(preserveWorkingFolder = false) }
      launchIO {
        runCatching { root.execRootSh("rm -f $PRESERVE_WORKING_FLAG_PATH 2>/dev/null || true") }
      }
      return
    }
    launchIO {
      val raw = runCatching { root.readTextFile(PRESERVE_WORKING_FLAG_PATH) }.getOrDefault("")
      val enabled = raw.trim() == "1"
      _setup.update { it.copy(preserveWorkingFolder = enabled) }
    }
  }

  override fun setPreserveWorkingFolder(enabled: Boolean) {
    if (_rootState.value != RootState.GRANTED || _setup.value.installing || !hasInstalledModuleForSettings()) return
    launchIO {
      val ok = runCatching { root.writeTextFile(PRESERVE_WORKING_FLAG_PATH, if (enabled) "1" else "0") }
        .getOrDefault(false)
      if (!ok) {
        log("ERR", "unable to save preserve-working-folder flag")
      } else {
        _setup.update { it.copy(preserveWorkingFolder = enabled) }
      }
    }
  }

  override fun requestSetInstallZygisk(enabled: Boolean) {
    if (_rootState.value != RootState.GRANTED || _setup.value.installing) return
    if (enabled) {
      _setup.update { it.copy(showZygiskInstallConfirm = true) }
    } else {
      launchIO {
        runCatching {
          root.execRootSh("rm -f /data/adb/ZDT-D/zygisk 2>/dev/null || true; rmdir /data/adb/ZDT-D 2>/dev/null || true")
        }
        val marker = readZygiskInstallMarker()
        _setup.update { it.copy(installZygiskRequested = marker, showZygiskInstallConfirm = false) }
      }
    }
  }

  override fun confirmInstallZygisk() {
    if (_rootState.value != RootState.GRANTED || _setup.value.installing) return
    launchIO {
      val ok = runCatching {
        root.execRootSh("mkdir -p /data/adb/ZDT-D && : > /data/adb/ZDT-D/zygisk && chmod 700 /data/adb/ZDT-D && chmod 600 /data/adb/ZDT-D/zygisk")
      }.getOrNull()?.isSuccess == true
      val marker = if (ok) readZygiskInstallMarker() else false
      _setup.update { it.copy(installZygiskRequested = marker, showZygiskInstallConfirm = false) }
    }
  }

  private fun inferInstalledModuleComponents(): Set<String> {
    val installed = RootBinaryComponentCatalog.moduleComponents
      .asSequence()
      .filter { spec -> runCatching { rootBinaryComponentRepository.isInstalled(spec) }.getOrDefault(false) }
      .map { it.id }
      .toMutableSet()
    RootBinaryComponentCatalog.moduleComponents
      .filter { it.id in installed }
      .flatMapTo(installed) { it.dependencies }
    return installed
  }

  private fun moduleSelectionWithUrnetwork(selected: Set<String>): Set<String> =
    selectUrnetworkForModuleInstall(
      selected = selected,
      supportsArm64 = RootBinaryComponentCatalog.urnetwork.supportsDevice(),
    )

  override fun refreshInstallComponentSelection() {
    if (!isOnlineModuleDistribution()) {
      _setup.update {
        it.copy(
          installComponentsResolved = true,
          installSelectedComponents = ComponentSelectionStore.allowedStateIds,
        )
      }
      return
    }
    if (_rootState.value != RootState.GRANTED) return
    launchIO {
      val saved = runCatching { componentSelectionStore.read() }.getOrNull()
      val selected = (saved ?: inferInstalledModuleComponents())
        .intersect(ComponentSelectionStore.allowedStateIds)
      _setup.update {
        it.copy(
          installComponentsResolved = true,
          installSelectedComponents = moduleSelectionWithUrnetwork(selected),
        )
      }
    }
  }

  override fun setInstallComponentSelected(componentId: String, selected: Boolean) {
    if (!isOnlineModuleDistribution() || _rootState.value != RootState.GRANTED || _setup.value.installing) return
    if (componentId !in ComponentSelectionStore.allowedStateIds) return
    val previous = if (_setup.value.installComponentsResolved) {
      _setup.value.installSelectedComponents
    } else {
      inferInstalledModuleComponents()
    }
    val next = previous.toMutableSet().apply {
      val spec = RootBinaryComponentCatalog.find(componentId)
      if (selected) {
        add(componentId)
        spec?.dependencies.orEmpty().forEach(::add)
      } else {
        remove(componentId)
        // Keep the persisted set self-consistent: removing a dependency also removes
        // tools that cannot work without it (currently Opera Proxy -> ByeDPI).
        RootBinaryComponentCatalog.moduleComponents
          .filter { componentId in it.dependencies }
          .forEach { remove(it.id) }
      }
    }.toSet()
    _setup.update { it.copy(installComponentsResolved = true, installSelectedComponents = next) }
    launchIO {
      componentSelectionMutex.withLock {
        val latest = _setup.value.installSelectedComponents.intersect(ComponentSelectionStore.allowedStateIds)
        val ok = runCatching { componentSelectionStore.writeModuleSelection(latest) }.getOrDefault(false)
        if (!ok) log("ERR", "failed to save online component selection")
      }
    }
  }

  override fun dismissInstallZygiskConfirm() {
    _setup.update { it.copy(showZygiskInstallConfirm = false) }
  }

  override fun beginModuleInstall() {
    if (_rootState.value != RootState.GRANTED) {
      log("ERR", "root required")
      return
    }

    if (_setup.value.installing) return
    launchIO {
      if (!hasInstalledModuleForSettings()) {
        // A fresh install must never inherit a transfer flag from a removed module.
        runCatching { root.execRootSh("rm -f $PRESERVE_WORKING_FLAG_PATH 2>/dev/null || true") }
      }
      val selected = if (isOnlineModuleDistribution()) {
        if (_setup.value.installComponentsResolved) {
          _setup.value.installSelectedComponents.intersect(ComponentSelectionStore.allowedStateIds)
        } else {
          componentSelectionStore.read()?.intersect(ComponentSelectionStore.allowedStateIds)
            ?: inferInstalledModuleComponents()
        }
      } else {
        ComponentSelectionStore.allowedStateIds
      }
      val selectionSaved = componentSelectionMutex.withLock {
        componentSelectionStore.writeModuleSelection(
          moduleSelectionWithUrnetwork(selected)
        )
      }
      if (!selectionSaved) {
        _setup.update { it.copy(installError = str(R.string.component_selection_save_failed)) }
        log("ERR", "unable to save component selection before module install")
        return@launchIO
      }

      val oldVer = runCatching { root.hasOldModuleVersionWebroot() }.getOrDefault(false)
      val installer = runCatching { root.detectModuleInstaller() }.getOrDefault(RootConfigManager.ModuleInstaller.UNKNOWN)
      val label = moduleInstallerLabel(installer)
      val showZygiskWarning = installer == RootConfigManager.ModuleInstaller.KSU || installer == RootConfigManager.ModuleInstaller.APATCH
      val zygiskRequestedAtStart = readZygiskInstallMarker()

      // The bundled build can export its embedded module when no root-manager installer is detected.
      // The online build intentionally has no local module archive, so never offer a ZIP export there.
      if (installer == RootConfigManager.ModuleInstaller.UNKNOWN) {
        if (isOnlineModuleDistribution()) {
          _setup.update {
            it.copy(
              installing = false,
              installError = str(R.string.setup_online_module_installer_missing),
              installOk = false,
              installLog = moduleDistributionDiagnosticLine(),
              installProgressPercent = 100,
              installProgressLabel = str(R.string.setup_install_progress_failed),
              installerLabel = label,
              showKsuApatchZygiskWarning = showZygiskWarning,
              manualZipSaved = false,
              manualZipPath = "",
              showManualDialog = false,
              manualDialogText = "",
              oldVersionDetected = oldVer,
            )
          }
        } else {
          _setup.update {
            it.copy(
              installing = false,
              installerLabel = label,
              showKsuApatchZygiskWarning = showZygiskWarning,
              manualZipSaved = false,
              manualZipPath = "",
              showManualDialog = true,
              oldVersionDetected = oldVer,
              manualDialogText = str(R.string.mv_auto_015) +
                str(R.string.mv_auto_016),
            )
          }
        }
        return@launchIO
      }

      _setup.update {
        it.copy(
          installing = true,
          installError = null,
          installOk = false,
          installLog = "",
          installProgressPercent = 3,
          installProgressLabel = str(R.string.setup_install_progress_preparing),
          installerLabel = label,
          showKsuApatchZygiskWarning = showZygiskWarning,
          showZygiskInstallRecoveryDialog = false,
          showMetamoduleInstallBlockedDialog = false,
          showManualDialog = false,
          manualZipSaved = false,
          manualZipPath = "",
          oldVersionDetected = oldVer,
        )
      }

      val pendingAction = when {
        _setup.value.explicitReinstallRequested || _setup.value.moduleReinstallRequired || _setup.value.tamperReinstallPendingReboot -> RootConfigManager.PendingModuleAction.REINSTALL
        runCatching { root.execRoot("sh -c 'test -f /data/adb/modules/ZDT-D/module.prop'").isSuccess }.getOrDefault(false) -> RootConfigManager.PendingModuleAction.UPDATE
        else -> RootConfigManager.PendingModuleAction.INSTALL
      }

      updateInstallProgress(
        18,
        if (isOnlineModuleDistribution()) {
          str(R.string.prog_update_status_downloading_pct_fmt, 0)
        } else {
          str(R.string.setup_install_progress_copying)
        },
      )

      val (ok, out) = when (installer) {
        RootConfigManager.ModuleInstaller.MAGISK -> installViaMagisk()
        RootConfigManager.ModuleInstaller.KSU -> installViaKsu()
        RootConfigManager.ModuleInstaller.APATCH -> installViaApatch()
        RootConfigManager.ModuleInstaller.UNKNOWN -> false to ""
      }

      if (ok) {
        cleanupTemporaryModuleArtifacts()
        // Mark setup as completed so we don't show the installer again after reboot.
        root.setSetupDone(true)
        rememberPendingModuleAction(pendingAction)
        _setup.update {
          it.copy(
            installing = false,
            installOk = true,
            installLog = out,
            installProgressPercent = 100,
            installProgressLabel = str(R.string.setup_install_progress_complete),
            explicitReinstallRequested = false,
          )
        }
      } else {
        cleanupTemporaryModuleArtifacts()
        if (showOnlineModuleVersionMismatch(out)) return@launchIO
        if (showOnlineModuleDownloadFailure(out)) return@launchIO
        val metamoduleInstallBlocked = hasMetamoduleInstallBlockedMarker(out)
        val zygiskInstallError = !metamoduleInstallBlocked && zygiskRequestedAtStart && hasZygiskInstallErrorMarker(out)
        val manualExportAllowed = !isOnlineModuleDistribution() && !metamoduleInstallBlocked && !zygiskInstallError
        _setup.update {
          it.copy(
            installing = false,
            installError = str(R.string.mv_auto_017),
            installLog = out,
            installProgressPercent = 100,
            installProgressLabel = str(R.string.setup_install_progress_failed),
            showManualDialog = manualExportAllowed,
            showZygiskInstallRecoveryDialog = zygiskInstallError,
            showMetamoduleInstallBlockedDialog = metamoduleInstallBlocked,
            manualZipSaved = false,
            manualZipPath = "",
            manualDialogText = if (manualExportAllowed) {
              str(R.string.mv_auto_018) + str(R.string.mv_auto_019) + str(R.string.mv_auto_020)
            } else {
              ""
            },
          )
        }
      }
    }
  }

  override fun dismissManualInstallDialog() {
    _setup.update { it.copy(showManualDialog = false, manualDialogText = "") }
  }

  override fun dismissZygiskInstallRecoveryDialog() {
    _setup.update { it.copy(showZygiskInstallRecoveryDialog = false) }
  }

  override fun dismissMetamoduleInstallBlockedDialog() {
    _setup.update { it.copy(showMetamoduleInstallBlockedDialog = false) }
  }

  private fun showOnlineModuleDownloadFailure(error: String): Boolean {
    if (!error.startsWith(ONLINE_MODULE_DOWNLOAD_FAILED_MARKER)) return false
    val technical = error.removePrefix(ONLINE_MODULE_DOWNLOAD_FAILED_MARKER).trimStart('\n', '\r', ' ', '\t')
    _setup.update {
      it.copy(
        installing = false,
        installError = str(R.string.setup_online_module_download_failed),
        installLog = technical.ifBlank { moduleDistributionDiagnosticLine() },
        installProgressPercent = 100,
        installProgressLabel = str(R.string.setup_install_progress_failed),
        showManualDialog = false,
        manualDialogText = "",
        showOnlineModuleVersionMismatchDialog = false,
        onlineModuleVersionMismatchText = "",
        manualZipSaved = false,
        manualZipPath = "",
      )
    }
    return true
  }

  private fun showOnlineModuleVersionMismatch(error: String): Boolean {
    if (error.trim() != ONLINE_MODULE_VERSION_MISMATCH_MARKER) return false
    val module = pendingOnlineModuleMismatch ?: return false
    val moduleVersion = formatModuleBuildVersion(module)
    val moduleVersionCode = module.versionCode?.toString() ?: "?"
    val appBuild = readBundledModuleBuildInfo()
    val appVersion = appBuild?.let(::formatModuleBuildVersion) ?: BuildConfig.VERSION_NAME
    _setup.update {
      it.copy(
        installing = false,
        installError = str(R.string.setup_online_module_version_mismatch_title),
        installLog = "",
        installProgressPercent = 100,
        installProgressLabel = str(R.string.setup_install_progress_failed),
        showManualDialog = false,
        showOnlineModuleVersionMismatchDialog = true,
        onlineModuleVersionMismatchText = str(
          R.string.setup_online_module_version_mismatch_body,
          moduleVersion,
          moduleVersionCode,
          appVersion,
          BuildConfig.VERSION_CODE,
        ),
        onlineModuleFullApkDownloading = false,
        onlineModuleFullApkDownloadPercent = 0,
        onlineModuleFullApkError = null,
      )
    }
    return true
  }

  private fun formatModuleBuildVersion(build: ModuleBuildInfo): String {
    val version = build.versionName?.takeIf { it.isNotBlank() } ?: "?"
    val buildNumber = build.buildNumber
    return if (buildNumber != null) "$version #$buildNumber" else version
  }

  private fun moduleBuildsMatch(first: ModuleBuildInfo, second: ModuleBuildInfo): Boolean =
    normalizeTagToVersion(first.versionName.orEmpty()) == normalizeTagToVersion(second.versionName.orEmpty()) &&
      first.versionCode == second.versionCode &&
      first.buildType?.lowercase(Locale.US) == second.buildType?.lowercase(Locale.US) &&
      first.buildNumber == second.buildNumber

  override fun dismissOnlineModuleVersionMismatchDialog() {
    if (_setup.value.onlineModuleFullApkDownloading) return
    pendingOnlineModuleMismatch = null
    _setup.update {
      it.copy(
        showOnlineModuleVersionMismatchDialog = false,
        onlineModuleVersionMismatchText = "",
        onlineModuleFullApkError = null,
      )
    }
  }

  override fun downloadFullRootApkForMismatchedModule() {
    if (!isOnlineModuleDistribution() || _setup.value.onlineModuleFullApkDownloading) return
    val target = pendingOnlineModuleMismatch ?: return
    val targetVersion = target.versionName?.trim().orEmpty()
    if (targetVersion.isBlank() || target.versionCode == null || target.buildType.isNullOrBlank() || target.buildNumber == null) return

    fullRootFallbackDownloadJob?.cancel()
    fullRootFallbackDownloadJob = viewModelScope.launch(Dispatchers.IO + ceh) {
      _setup.update {
        it.copy(
          onlineModuleFullApkDownloading = true,
          onlineModuleFullApkDownloadPercent = 0,
          onlineModuleFullApkError = null,
        )
      }
      try {
        val releaseAsset = findBundledRootApkForBuild(target)
        val apk = downloadFullRootFallbackApk(releaseAsset.downloadUrl, releaseAsset.assetName)
        validateFullRootFallbackApk(apk, target)
        pendingFullRootFallbackApkPath = apk.absolutePath
        _setup.update {
          it.copy(
            onlineModuleFullApkDownloading = false,
            onlineModuleFullApkDownloadPercent = 100,
            showOnlineModuleVersionMismatchDialog = false,
            onlineModuleFullApkError = null,
          )
        }
        if (canRequestPackageInstalls()) {
          pendingFullRootFallbackApkPath = null
          _appUpdateEvents.tryEmit(AppUpdateEvent.InstallApk(apk.absolutePath))
        } else {
          _appUpdateEvents.tryEmit(AppUpdateEvent.OpenUnknownSourcesSettings)
        }
      } catch (_: CancellationException) {
        fullRootFallbackApkFile().delete()
        _setup.update {
          it.copy(
            onlineModuleFullApkDownloading = false,
            onlineModuleFullApkDownloadPercent = 0,
          )
        }
      } catch (error: Throwable) {
        pendingFullRootFallbackApkPath = null
        fullRootFallbackApkFile().delete()
        _setup.update {
          it.copy(
            onlineModuleFullApkDownloading = false,
            onlineModuleFullApkDownloadPercent = 0,
            onlineModuleFullApkError = str(
              R.string.setup_online_full_apk_download_failed,
              error.message ?: error.javaClass.simpleName,
            ),
          )
        }
      } finally {
        fullRootFallbackDownloadJob = null
      }
    }
  }

  private data class FullRootReleaseAsset(
    val assetName: String,
    val downloadUrl: String,
  )

  private fun findBundledRootApkForBuild(target: ModuleBuildInfo): FullRootReleaseAsset {
    val versionName = target.versionName?.trim().orEmpty()
    val serviceBuild = target.buildType.equals("service", ignoreCase = true)
    val expectedTag = if (serviceBuild) "service-build" else "V${normalizeTagToVersion(versionName)}"
    val expectedAssetName = if (serviceBuild) SERVICE_FULL_ROOT_APK_ASSET_NAME else FULL_ROOT_APK_ASSET_NAME
    val request = Request.Builder()
      .url("https://api.github.com/repos/GAME-OVER-op/ZDT-D/releases?per_page=100")
      .header("User-Agent", "ZDT-D-Android")
      .header("Accept", "application/vnd.github+json")
      .build()
    githubHttp.newCall(request).execute().use { response ->
      check(response.isSuccessful) { "GitHub releases HTTP ${response.code}" }
      val releases = JSONArray(response.body.string())
      for (releaseIndex in 0 until releases.length()) {
        val release = releases.optJSONObject(releaseIndex) ?: continue
        if (release.optBoolean("draft", false)) continue
        if (!release.optString("tag_name").equals(expectedTag, ignoreCase = true)) continue
        val assets = release.optJSONArray("assets") ?: continue
        for (assetIndex in 0 until assets.length()) {
          val asset = assets.optJSONObject(assetIndex) ?: continue
          if (asset.optString("name") != expectedAssetName) continue
          val url = asset.optString("browser_download_url").trim()
          check(isExpectedBundledRootApkUrl(url, expectedAssetName)) { "Unexpected full root APK download URL" }
          return FullRootReleaseAsset(expectedAssetName, url)
        }
      }
      error("$expectedAssetName for build ${formatModuleBuildVersion(target)} was not found")
    }
  }

  private fun isExpectedBundledRootApkUrl(url: String, assetName: String): Boolean = runCatching {
    val uri = Uri.parse(url)
    uri.scheme.equals("https", ignoreCase = true) &&
      uri.host.equals("github.com", ignoreCase = true) &&
      uri.path.orEmpty().startsWith("/GAME-OVER-op/ZDT-D/releases/download/") &&
      uri.lastPathSegment == assetName
  }.getOrDefault(false)

  private suspend fun downloadFullRootFallbackApk(url: String, assetName: String): File {
    check(isExpectedBundledRootApkUrl(url, assetName)) { "Unexpected full root APK download URL" }
    val destination = fullRootFallbackApkFile().apply {
      parentFile?.mkdirs()
      delete()
    }
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .build()
    githubHttp.newCall(request).execute().use { response ->
      check(response.isSuccessful) { "Full root APK download HTTP ${response.code}" }
      val body = response.body
      val total = body.contentLength()
      check(total != 0L && total <= MAX_FULL_ROOT_APK_BYTES) { "Invalid full root APK size: $total" }
      body.byteStream().use { input ->
        destination.outputStream().buffered().use { output ->
          val buffer = ByteArray(64 * 1024)
          var copied = 0L
          while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
            check(copied <= MAX_FULL_ROOT_APK_BYTES) { "Full root APK exceeds the size limit" }
            val percent = if (total > 0L) {
              ((copied * 100L) / total).toInt().coerceIn(0, 99)
            } else {
              0
            }
            _setup.update { it.copy(onlineModuleFullApkDownloadPercent = percent) }
          }
        }
      }
      check(destination.isFile && destination.length() > 0L) { "Downloaded full root APK is empty" }
      if (total > 0L) check(destination.length() == total) { "Downloaded full root APK is incomplete" }
    }
    return destination
  }

  private fun validateFullRootFallbackApk(
    apk: File,
    expectedBuild: ModuleBuildInfo,
  ) {
    val expectedVersionName = expectedBuild.versionName.orEmpty()
    val expectedVersionCode = expectedBuild.versionCode ?: error("Expected module versionCode is missing")
    val packageManager = ctx.packageManager
    val archive = packageManager.getPackageArchiveInfo(apk.absolutePath, apkPackageInfoFlags())
      ?: error("Unable to inspect downloaded full root APK")
    check(archive.packageName == BuildConfig.APPLICATION_ID) { "Full root APK package mismatch" }
    check(archive.longVersionCodeCompat() == expectedVersionCode.toLong()) {
      "Full root APK versionCode mismatch"
    }
    check(normalizeTagToVersion(archive.versionName.orEmpty()) == normalizeTagToVersion(expectedVersionName)) {
      "Full root APK version name mismatch"
    }
    val distribution = archive.applicationInfo?.metaData
      ?.getString(APP_DISTRIBUTION_META_DATA)
      .orEmpty()
    check(distribution == "bundled") { "Downloaded APK is not the bundled root distribution" }

    val installed = packageManager.getPackageInfo(ctx.packageName, apkPackageInfoFlags())
    val installedSigners = apkSignerDigests(installed).toSet()
    val archiveSigners = apkSignerDigests(archive).toSet()
    check(installedSigners.isNotEmpty() && archiveSigners.isNotEmpty()) {
      "Unable to read APK signing certificate"
    }
    check(installedSigners.intersect(archiveSigners).isNotEmpty()) {
      "Full root APK signature does not match ZDT-D"
    }
    val embeddedBuild = readModuleBuildInfoFromApk(apk)
    check(moduleBuildsMatch(embeddedBuild, expectedBuild)) {
      "Full root APK internal module build does not match ${formatModuleBuildVersion(expectedBuild)}"
    }
  }

  private fun readModuleBuildInfoFromApk(apk: File): ModuleBuildInfo =
    readModuleBuildInfoFromZip(apk, "assets/module.prop", "Full root APK")

  private fun readModuleBuildInfoFromZip(
    zipFile: File,
    entryName: String,
    sourceLabel: String,
  ): ModuleBuildInfo = ZipFile(zipFile).use { zip ->
    val entry = zip.getEntry(entryName)
      ?: error("$sourceLabel has no $entryName")
    check(!entry.isDirectory) { "$sourceLabel $entryName is a directory" }
    check(entry.size in 1..(128L * 1024L)) { "$sourceLabel $entryName has an invalid size" }
    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
    val build = parseModuleBuildInfo(text)
    check(
      !build.versionName.isNullOrBlank() &&
        build.versionCode != null &&
        !build.buildType.isNullOrBlank() &&
        build.buildNumber != null
    ) { "$sourceLabel $entryName is invalid" }
    build
  }

  private fun apkPackageInfoFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA
  } else {
    @Suppress("DEPRECATION")
    PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA
  }

  private fun apkSignerDigests(info: PackageInfo): List<String> {
    val certificates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val signingInfo = info.signingInfo ?: return emptyList()
      if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners.toList()
      else signingInfo.signingCertificateHistory.toList()
    } else {
      @Suppress("DEPRECATION")
      info.signatures?.toList().orEmpty()
    }
    return certificates.map { certificate ->
      MessageDigest.getInstance("SHA-256")
        .digest(certificate.toByteArray())
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
  }

  private fun PackageInfo.longVersionCodeCompat(): Long = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    longVersionCode
  } else {
    @Suppress("DEPRECATION")
    versionCode.toLong()
  }

  private fun fullRootFallbackApkFile(): File =
    File(ctx.cacheDir, "online-module-full-fallback/$FULL_ROOT_APK_ASSET_NAME")

  override fun retryInstallWithoutZygisk() {
    if (_rootState.value != RootState.GRANTED || _setup.value.installing) return
    launchIO {
      runCatching {
        root.execRootSh("rm -f /data/adb/ZDT-D/zygisk 2>/dev/null || true; rmdir /data/adb/ZDT-D 2>/dev/null || true")
      }
      _setup.update {
        it.copy(
          installZygiskRequested = false,
          showZygiskInstallRecoveryDialog = false,
          showMetamoduleInstallBlockedDialog = false,
          showZygiskInstallConfirm = false,
        )
      }
      beginModuleInstall()
    }
  }

  override fun continueAfterInstall() {
    if (_rootState.value != RootState.GRANTED) return
    _setup.update { it.copy(step = SetupStep.DONE) }
    // Re-read token after installation and proceed.
    launchIO {
      val token = runCatching { root.readApiToken() }.getOrDefault("")
      _uiState.update { it.copy(token = token) }
      maybeStartForegroundJobs()
    }
  }

  override fun refreshInstallConflicts() {
    launchIO {
      val conflicts = detectInstallConflicts()
      val zygiskMarker = readZygiskInstallMarker()
      val installer = runCatching { root.detectModuleInstaller() }.getOrDefault(RootConfigManager.ModuleInstaller.UNKNOWN)
      val showZygiskWarning = installer == RootConfigManager.ModuleInstaller.KSU || installer == RootConfigManager.ModuleInstaller.APATCH
      _setup.update {
        it.copy(
          installConflicts = conflicts,
          installZygiskRequested = zygiskMarker,
          installerLabel = moduleInstallerLabel(installer),
          showKsuApatchZygiskWarning = showZygiskWarning,
        )
      }
    }
  }

  override fun setInstallConflictMarked(modulePath: String, checked: Boolean) {
    launchIO {
      val script = if (checked) {
        "mkdir -p ${shQuote(modulePath)} 2>/dev/null || true; : > ${shQuote(modulePath + "/remove")}"
      } else {
        "rm -f ${shQuote(modulePath + "/remove")} 2>/dev/null || true"
      }
      runCatching { root.execRootSh(script) }
      val conflicts = detectInstallConflicts()
      _setup.update { it.copy(installConflicts = conflicts) }
    }
  }

  private suspend fun detectInstallConflicts(): List<InstallConflictUi> {
    if (_rootState.value != RootState.GRANTED) return emptyList()
    val script = """
      for d in /data/adb/modules/*; do
        [ -d "${'$'}d" ] || continue
        name="${'$'}{d##*/}"
        lower=$$(printf '%s' "${'$'}name" | tr '[:upper:]' '[:lower:]')
        [ "${'$'}lower" = "zdt-d" ] && continue
        kind=""
        if [ "${'$'}name" = "zapret" ] || [ "${'$'}name" = "zaprett" ]; then
          kind="zapret"
        elif [ "${'$'}name" = "dnscrypt-proxy-android" ]; then
          kind="dnscrypt"
        elif printf '%s' "${'$'}lower" | grep -q 'dnscrypt'; then
          kind="dnscrypt"
        elif [ "${'$'}lower" = "portguard" ]; then
          kind="portguard"
        elif [ "${'$'}lower" = "vpn-to-hotspot-usb" ]; then
          kind="vpn_tether"
        fi
        [ -n "${'$'}kind" ] || continue
        if [ -f "${'$'}d/remove" ]; then marked=1; else marked=0; fi
        printf '%s\t%s\t%s\t%s\n' "${'$'}name" "${'$'}d" "${'$'}kind" "${'$'}marked"
      done
    """.trimIndent().replace("$$", "$")
    val r = runCatching { root.execRootSh(script) }.getOrNull() ?: return emptyList()
    return r.out.mapNotNull { raw ->
      val line = raw.trim()
      if (line.isEmpty()) return@mapNotNull null
      val parts = line.split('	')
      if (parts.size < 4) return@mapNotNull null
      val moduleName = parts[0].trim()
      val modulePath = parts[1].trim()
      val kind = parts[2].trim()
      val marked = parts[3].trim() == "1"
      val message = when (kind) {
        "zapret" -> str(R.string.setup_install_conflict_zapret_message)
        "dnscrypt" -> str(R.string.setup_install_conflict_dnscrypt_message)
        "portguard" -> str(R.string.setup_install_conflict_portguard_message)
        "vpn_tether" -> str(R.string.setup_install_conflict_vpn_tether_message)
        else -> return@mapNotNull null
      }
      InstallConflictUi(
        moduleName = moduleName,
        modulePath = modulePath,
        message = message,
        markedForRemove = marked,
      )
    }.sortedBy { it.moduleName.lowercase(Locale.ROOT) }
  }

  override fun confirmManualInstall() {
    if (_rootState.value != RootState.GRANTED) {
      log("ERR", "root required")
      return
    }
    if (isOnlineModuleDistribution()) {
      _setup.update {
        it.copy(
          installing = false,
          installError = str(R.string.setup_online_module_installer_missing),
          installOk = false,
          installLog = moduleDistributionDiagnosticLine(),
          installProgressPercent = 100,
          installProgressLabel = str(R.string.setup_install_progress_failed),
          showManualDialog = false,
          manualDialogText = "",
          manualZipSaved = false,
          manualZipPath = "",
        )
      }
      return
    }
    if (_setup.value.installing) return
    launchIO {
      val oldVer = runCatching { root.hasOldModuleVersionWebroot() }.getOrDefault(false)
      _setup.update {
        it.copy(
          installing = true,
          installError = null,
          installOk = false,
          installLog = "",
          installProgressPercent = 3,
          installProgressLabel = str(R.string.setup_install_progress_preparing),
          showManualDialog = false,
          manualZipSaved = false,
          manualZipPath = "",
          oldVersionDetected = oldVer,
        )
      }
      updateInstallProgress(45, str(R.string.setup_install_progress_exporting))

      val (ok, out, path) = exportModuleZipToSdcard()
      if (ok) {
        _setup.update {
          it.copy(
            installing = false,
            installError = null,
            installOk = false,
            installLog = out,
            installProgressPercent = 100,
            installProgressLabel = str(R.string.setup_install_progress_complete),
            manualZipSaved = true,
            manualZipPath = path,
          )
        }
      } else {
        if (showOnlineModuleVersionMismatch(out)) return@launchIO
        _setup.update {
          it.copy(
            installing = false,
            installError = str(R.string.mv_auto_021),
            installLog = out,
            installProgressPercent = 100,
            installProgressLabel = str(R.string.setup_install_progress_failed),
          )
        }
      }
    }
  }

  override fun beginModuleRemoval() {
    // 1) Mark Magisk module for removal.
    // 2) Start a small root watcher that waits until the app is uninstalled, then reboots.
    // 3) UI shows instructions to uninstall the app manually.
    val pkg = ctx.packageName
    launchIO {
      // Create Magisk remove marker.
      root.execRootSh("mkdir -p /data/adb/modules/ZDT-D && : > /data/adb/modules/ZDT-D/remove")

      val scriptPath = "/data/local/tmp/zdtd_uninstall_watch.sh"
      val logPath = "/data/local/tmp/zdtd_uninstall_watch.log"
      val script = """#!/system/bin/sh
PKG="$pkg"
LOG="$logPath"

echo "[\$(date)] watch start: ${'$'}PKG" >> "${'$'}LOG"

# Wait up to 15 minutes (180 * 5s)
i=0
while [ ${'$'}i -lt 180 ]; do
  if pm path "${'$'}PKG" >/dev/null 2>&1; then
    sleep 5
  else
    echo "[\$(date)] package removed, rebooting" >> "${'$'}LOG"
    sleep 5
    svc power reboot >/dev/null 2>&1 || reboot >/dev/null 2>&1
    exit 0
  fi
  i=${'$'}((i+1))
done

echo "[\$(date)] timeout waiting for uninstall" >> "${'$'}LOG"
exit 0
"""

      // Write script (safe heredoc) and chmod.
      root.execRootSh(
        """cat > '$scriptPath' <<'EOF'
$script
EOF
chmod 700 '$scriptPath'"""
      )

      // Run watcher detached.
      root.execRootSh(
        """if command -v setsid >/dev/null 2>&1; then
  setsid sh '$scriptPath' >/dev/null 2>&1 </dev/null &
elif toybox setsid >/dev/null 2>&1; then
  toybox setsid sh '$scriptPath' >/dev/null 2>&1 </dev/null &
else
  sh '$scriptPath' >/dev/null 2>&1 </dev/null &
fi""".trimIndent()
      )
    }


  }

  override fun rebootNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO {
      runCatching { root.setTamperReinstallPendingReboot(false) }
      root.execRoot("sh -c 'svc power reboot'")
    }
  }


  // ----- Backup / Restore (working_folder) -----

  private val backupDirPath = "/storage/emulated/0/ZDT-D_Backups"
  private val workingFolderPath = "/data/adb/modules/ZDT-D/working_folder"

  override fun refreshBackups() {
    if (_rootState.value != RootState.GRANTED) {
      _backup.update { it.copy(loading = false, items = emptyList(), error = str(R.string.mv_auto_022)) }
      return
    }
    launchIO {
      _backup.update { it.copy(loading = true, error = null) }
      runCatching {
        root.execRootSh("mkdir -p ${shQuote(backupDirPath)} 2>/dev/null || true")
        val script = buildString {
          append("cd ")
          append(shQuote(backupDirPath))
          append(" 2>/dev/null || exit 0; ")
          append("for f in *.zdtb; do ")
          append("[ -f \"${'$'}f\" ] || continue; ")
          append("sz=$(stat -c %s \"${'$'}f\" 2>/dev/null || (wc -c < \"${'$'}f\" 2>/dev/null) || echo 0); ")
          append("echo \"${'$'}f|${'$'}sz\"; ")
          append("done")
        }
        val r = root.execRootSh(script)
        val lines = r.out.joinToString("\n")
          .lineSequence()
          .map { it.trim() }
          .filter { it.isNotEmpty() }
          .toList()

        val items = lines.mapNotNull { line ->
          val parts = line.split("|", limit = 2)
          if (parts.isEmpty()) return@mapNotNull null
          val name = parts[0].trim()
          if (name.isBlank()) return@mapNotNull null
          val sz = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
          BackupItem(
            name = name,
            sizeBytes = sz,
            createdAtText = parseBackupCreatedAtText(name),
          )
        }.sortedByDescending { it.name }

        _backup.update { it.copy(loading = false, items = items, error = null) }
      }.onFailure { e ->
        _backup.update { it.copy(loading = false, error = str(R.string.mv_backup_list_read_error, (e.message ?: e.toString()))) }
      }
    }
  }

  override fun createBackup() {
  if (_rootState.value != RootState.GRANTED) return
  // Prevent starting another operation while one is running.
  if (_backup.value.progressVisible && !_backup.value.progressFinished) return

  launchIO {
    showBackupProgress(title = str(R.string.mv_auto_023), text = str(R.string.mv_auto_024), percent = 0)

    // Pre-check source.
    if (!rootPathExists(workingFolderPath)) {
      finishBackupProgress(error = str(R.string.mv_backup_settings_folder_missing, workingFolderPath))
      return@launchIO
    }
    val dirsFull = listSubdirs(workingFolderPath)
    if (dirsFull.isEmpty()) {
      finishBackupProgress(error = str(R.string.mv_auto_025))
      return@launchIO
    }

    root.execRootSh("mkdir -p ${shQuote(backupDirPath)} 2>/dev/null || true")

    val tsForFile = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
    val createdAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
    val backupName = "ZDT-D_backup_${tsForFile}.zdtb"
    val dest = "${backupDirPath}/${backupName}"

    // Stage folder (snapshot) to avoid tar warnings like "file changed as we read it"
    // and to avoid relying on tar append (-r), which is not supported by some Android tar builds.
    val tmpStage = "/data/local/tmp/zdt_backup_stage_${tsForFile}"
    val tmpTar = "${backupDirPath}/.tmp_${tsForFile}.tar"
    val warnings = mutableListOf<String>()

    // Prepare temp locations.
    root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true; rm -f ${shQuote(tmpTar)} 2>/dev/null || true; mkdir -p ${shQuote(tmpStage)}")

    // Write manifest into stage.
    val manifest = buildBackupManifest(createdAt = createdAt, dirsFull = dirsFull)
    val wrote = runCatching { root.writeTextFile("${tmpStage}/zdt_backup_manifest.json", manifest) }.getOrDefault(false)
    if (!wrote) {
      root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true")
      finishBackupProgress(error = str(R.string.mv_auto_026))
      return@launchIO
    }
    // Ensure manifest stays readable across different root managers / shells.
    root.execRootSh("chmod 0644 ${shQuote(tmpStage)}/zdt_backup_manifest.json 2>/dev/null || true")

    // Compute weights for progress (based on source folders).
    val sizes = mutableMapOf<String, Long>()
    var total = 0L
    for (d in dirsFull) {
      val sz = duKb(d)
      sizes[d] = sz
      total += sz
    }
    if (total <= 0L) total = dirsFull.size.toLong().coerceAtLeast(1L)

    var done = 0L

    // Copy directories into stage one by one for progress.
    for (d in dirsFull) {
      currentCoroutineContext().ensureActive()
      val name = d.substringAfterLast('/').ifBlank { "folder" }

      val pct = ((done * 80L) / total).toInt().coerceIn(0, 80)
      _backup.update { st -> st.copy(progressText = str(R.string.mv_copying_name, name), progressPercent = pct) }

      val rCopy = root.execRootSh("cp -a ${shQuote(d)} ${shQuote(tmpStage)}/ 2>/dev/null || cp -r ${shQuote(d)} ${shQuote(tmpStage)}/")
      if (!rCopy.isSuccess) {
        val err = (rCopy.out + rCopy.err).joinToString("\n").trim()
        root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true")
        val detail = if (err.isBlank()) "cp failed" else err
        finishBackupProgress(error = str(R.string.mv_copy_error_with_detail, name, detail))
        return@launchIO
      }

      val w = sizes[d] ?: 0L
      done += if (w > 0L) w else 1L
    }

    _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_027), progressPercent = 85) }
    val rTar = root.execRootSh("tar -cf ${shQuote(tmpTar)} -C ${shQuote(tmpStage)} .")
    if (!rTar.isSuccess) {
      val code = runCatching { rTar.code }.getOrDefault(-1)
      val err = (rTar.out + rTar.err).joinToString("\n").trim()
      if (code == 1) {
        warnings += (if (err.isBlank()) "tar warning" else err)
      } else {
        root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true; rm -f ${shQuote(tmpTar)} 2>/dev/null || true")
        val detail = if (err.isBlank()) "tar failed (code=$code)" else err
        finishBackupProgress(error = str(R.string.mv_backup_archive_create_failed, detail))
        return@launchIO
      }
    }

    // Verify that the tar contains something besides the manifest (otherwise we produced a useless backup).
    val rHas = root.execRootSh(
      "tar -tf ${shQuote(tmpTar)} 2>/dev/null | " +
        "while IFS= read -r e; do " +
        "case \"${'$'}e\" in ''|'.'|'./'|'zdt_backup_manifest.json'|'./zdt_backup_manifest.json') ;; " +
        "*) echo \"${'$'}e\"; break;; esac; " +
        "done"
    )
    val hasOther = rHas.out.joinToString("\n").trim().isNotBlank()
    if (!hasOther) {
      val err = (rTar.out + rTar.err).joinToString("\n").trim()
      root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true; rm -f ${shQuote(tmpTar)} 2>/dev/null || true")
      val detail = if (err.isBlank()) "" else err.take(200)
      val msg = if (detail.isBlank()) str(R.string.mv_backup_not_created_no_folders_short) else str(R.string.mv_backup_not_created_no_folders_detail, detail)
      finishBackupProgress(error = msg.trim())
      return@launchIO
    }

    _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_028), progressPercent = 95) }
    val gzipScript = buildString {
      append("rm -f ")
      append(shQuote(dest))
      append(" 2>/dev/null || true; ")
      append("if gzip -c ")
      append(shQuote(tmpTar))
      append(" > ")
      append(shQuote(dest))
      append(" 2>/dev/null; then :; ")
      append("elif /system/bin/toybox gzip -c ")
      append(shQuote(tmpTar))
      append(" > ")
      append(shQuote(dest))
      append(" 2>/dev/null; then :; ")
      append("else echo 'gzip not found' 1>&2; exit 1; fi; ")
      append("chmod 0644 ")
      append(shQuote(dest))
      append(" 2>/dev/null || true; ")
      append("rm -rf ")
      append(shQuote(tmpStage))
      append(" 2>/dev/null || true; ")
      append("rm -f ")
      append(shQuote(tmpTar))
      append(" 2>/dev/null || true")
    }
    val rGz = root.execRootSh(gzipScript)
    if (!rGz.isSuccess) {
      val err = (rGz.out + rGz.err).joinToString("\n").trim()
      // Cleanup stage/tar even on failure.
      root.execRootSh("rm -rf ${shQuote(tmpStage)} 2>/dev/null || true; rm -f ${shQuote(tmpTar)} 2>/dev/null || true")
      val detail = if (err.isBlank()) "gzip failed" else err
      finishBackupProgress(error = str(R.string.mv_backup_compress_failed, detail))
      return@launchIO
    }

    if (warnings.isNotEmpty()) {
      val first = warnings.first().lineSequence().firstOrNull()?.take(200).orEmpty()
      finishBackupProgress(text = str(R.string.mv_backup_done_with_warning, backupName), percent = 100)
      if (first.isNotBlank()) toast(str(R.string.mv_backup_created_with_warning, first))
    } else {
      finishBackupProgress(text = str(R.string.mv_backup_done_name, backupName), percent = 100)
    }
    refreshBackups()
  }
}
  override fun requestBackupImport() {
    if (_rootState.value != RootState.GRANTED) {
      toast(str(R.string.mv_auto_029))
      return
    }
    _backupEvents.tryEmit(BackupEvent.RequestImport)
  }

  override fun onBackupImportResult(uri: Uri?) {
    if (_rootState.value != RootState.GRANTED) return
    if (uri == null) {
      toast(str(R.string.mv_auto_030))
      return
    }
    if (_backup.value.progressVisible && !_backup.value.progressFinished) return

    launchIO {
      showBackupProgress(title = str(R.string.mv_auto_031), text = str(R.string.mv_auto_032), percent = 5)
      val tmp = File(ctx.cacheDir, "zdtb_import_${System.currentTimeMillis()}.zdtb")
      val okCopy = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
          FileOutputStream(tmp).use { output ->
            input.copyTo(output)
          }
        } ?: return@runCatching false
        true
      }.getOrDefault(false)

      if (!okCopy || !tmp.exists()) {
        finishBackupProgress(error = str(R.string.mv_auto_033))
        runCatching { tmp.delete() }
        return@launchIO
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_034), progressPercent = 20) }
      val v = validateBackupFile(tmp.absolutePath)
      if (!v.ok) {
        finishBackupProgress(error = v.error ?: str(R.string.mv_auto_035))
        runCatching { tmp.delete() }
        return@launchIO
      }

      val tsForFile = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
      val name = "ZDT-D_backup_${tsForFile}_import.zdtb"
      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_036), progressPercent = 60) }

      val r = root.execRoot(publishImportedBackupCommand(tmp.absolutePath, backupDirPath, name))
      runCatching { tmp.delete() }
      if (!r.isSuccess) {
        val err = (r.out + r.err).joinToString("\n").trim()
        val detail = if (err.isBlank()) "copy failed" else err
        finishBackupProgress(error = str(R.string.mv_backup_import_save_failed, detail))
        return@launchIO
      }

      finishBackupProgress(text = str(R.string.mv_backup_import_done, name), percent = 100)
      refreshBackups()
    }
  }

  override fun onExternalBackupOpen(uri: Uri) {
    externalBackupOpenJob?.cancel()
    externalBackupOpenJob = launchIO {
      // ACTION_VIEW can arrive before the cold-start root check finishes.
      val waitStartedAt = System.currentTimeMillis()
      while (_rootState.value != RootState.GRANTED && System.currentTimeMillis() - waitStartedAt < 15_000L) {
        currentCoroutineContext().ensureActive()
        delay(250L)
      }
      if (_rootState.value != RootState.GRANTED) {
        toast(str(R.string.mv_auto_029))
        return@launchIO
      }
      if (_backup.value.progressVisible && !_backup.value.progressFinished) return@launchIO

      showBackupProgress(
        title = str(R.string.backup_external_restore_checking),
        text = str(R.string.mv_auto_032),
        percent = 5,
      )

      val tmp = File(ctx.cacheDir, "zdtb_external_${System.currentTimeMillis()}.zdtb")
      val okCopy = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
          FileOutputStream(tmp).use { output -> input.copyTo(output) }
        } ?: return@runCatching false
        true
      }.getOrDefault(false)

      if (!okCopy || !tmp.exists()) {
        runCatching { tmp.delete() }
        _backup.update { it.copy(progressVisible = false, progressFinished = false, progressError = null) }
        toast(str(R.string.mv_auto_033))
        return@launchIO
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_034), progressPercent = 25) }
      // Validate the archive structure here, but let restoreBackup() do the strict versionCode
      // decision so the existing "Restore anyway" path still works for external files.
      val validation = validateBackupFile(tmp.absolutePath, ignoreVersionCode = true)
      if (!validation.ok) {
        runCatching { tmp.delete() }
        _backup.update { it.copy(progressVisible = false, progressFinished = false, progressError = null) }
        toast(validation.error ?: str(R.string.backup_external_restore_invalid))
        return@launchIO
      }

      val tsForFile = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
      val importedName = "ZDT-D_backup_${tsForFile}_external.zdtb"
      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_036), progressPercent = 70) }
      val r = root.execRoot(publishImportedBackupCommand(tmp.absolutePath, backupDirPath, importedName))
      runCatching { tmp.delete() }
      if (!r.isSuccess) {
        val err = (r.out + r.err).joinToString("\n").trim()
        val detail = if (err.isBlank()) "copy failed" else err
        _backup.update { it.copy(progressVisible = false, progressFinished = false, progressError = null) }
        toast(str(R.string.mv_backup_import_save_failed, detail))
        return@launchIO
      }

      val displayName = uri.lastPathSegment
        ?.substringAfterLast('/')
        ?.substringAfterLast(':')
        ?.takeIf { it.isNotBlank() }
        ?: importedName

      _backup.update { st ->
        st.copy(
          progressVisible = false,
          progressFinished = false,
          progressError = null,
          externalRestorePromptVisible = true,
          externalRestoreName = importedName,
          externalRestoreDisplayName = displayName,
        )
      }
      refreshBackups()
    }
  }

  override fun confirmExternalBackupRestore() {
    val name = _backup.value.externalRestoreName ?: return
    _backup.update { st ->
      st.copy(
        externalRestorePromptVisible = false,
        externalRestoreName = null,
        externalRestoreDisplayName = "",
      )
    }
    restoreBackup(name, ignoreVersionCode = false)
  }

  override fun dismissExternalBackupRestore() {
    val name = _backup.value.externalRestoreName
    _backup.update { st ->
      st.copy(
        externalRestorePromptVisible = false,
        externalRestoreName = null,
        externalRestoreDisplayName = "",
      )
    }
    if (!name.isNullOrBlank()) {
      launchIO {
        root.execRootSh("rm -f ${shQuote(backupDirPath + "/" + name)} 2>/dev/null || true")
        refreshBackups()
      }
    }
  }

  override fun restoreBackup(name: String, ignoreVersionCode: Boolean) {
    if (_rootState.value != RootState.GRANTED) return
    if (_backup.value.progressVisible && !_backup.value.progressFinished) return

    launchIO {
      showBackupProgress(title = str(R.string.mv_auto_037), text = str(R.string.mv_auto_034), percent = 0)
      val path = "${backupDirPath}/${name}"

      if (!rootPathExists(path)) {
        finishBackupProgress(error = str(R.string.mv_backup_file_not_found, name))
        return@launchIO
      }

      val v = validateBackupFile(path, ignoreVersionCode = ignoreVersionCode)
      if (!v.ok) {
        // If this is a versionCode mismatch, offer "Restore anyway" in UI.
        val canForce = v.versionMismatch && !ignoreVersionCode
        finishBackupProgress(
          error = v.error ?: str(R.string.mv_auto_035),
          forceRestoreAvailable = canForce,
          forceRestoreName = if (canForce) name else null,
        )
        return@launchIO
      }

      // Stop is async: after /api/stop the processes may still be shutting down and API may temporarily reject start.
      // We must wait until /api/status confirms everything is stopped.
      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_038), progressPercent = 5) }
      val stopOk = runCatching { api.stopService() }.getOrDefault(false)
      if (!stopOk) {
        finishBackupProgress(error = str(R.string.mv_auto_039))
        return@launchIO
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_040), progressPercent = 8) }
      val waitStart = System.currentTimeMillis()
      val waitTimeoutMs = 30_000L
      val pollMs = 1_000L
      var stoppedAt: Long? = null
      while (System.currentTimeMillis() - waitStart < waitTimeoutMs) {
        currentCoroutineContext().ensureActive()
        val report = runCatching { api.getStatus() }.getOrNull()
        // Per requirements: status reliably reflects current state.
        if (report != null && !ApiModels.isServiceOn(report)) {
          stoppedAt = System.currentTimeMillis()
          break
        }
        delay(pollMs)
      }
      if (stoppedAt == null) {
        finishBackupProgress(error = str(R.string.mv_auto_041))
        return@launchIO
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_042), progressPercent = 10) }
      val wipe = root.execRootSh("rm -rf ${shQuote(workingFolderPath)} 2>/dev/null || true; mkdir -p ${shQuote(workingFolderPath)} 2>/dev/null || true")
      if (!wipe.isSuccess) {
        finishBackupProgress(error = str(R.string.mv_auto_043))
        return@launchIO
      }

      // Extract into temp dir first to avoid polluting working_folder with manifest.
      val tmpDir = "/data/local/tmp/zdt_restore_${System.currentTimeMillis()}"
      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_044), progressPercent = 20) }
      root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true; mkdir -p ${shQuote(tmpDir)}")
      val rExtract = root.execRootSh("cd ${shQuote(tmpDir)} && tar -xzf ${shQuote(path)} 2>/dev/null")
      if (!rExtract.isSuccess) {
        val err = (rExtract.out + rExtract.err).joinToString("\n").trim()
        root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
        val detail = if (err.isBlank()) "tar failed" else err
        finishBackupProgress(error = str(R.string.mv_backup_extract_failed, detail))
        return@launchIO
      }
      val rMf = root.execRootSh(
  "find ${shQuote(tmpDir)} -maxdepth 10 -name zdt_backup_manifest.json -type f -print -quit 2>/dev/null || true"
)
val mf = rMf.out.joinToString("\n").trim()
if (mf.isNotBlank()) {
  root.execRootSh("rm -f ${shQuote(mf)} 2>/dev/null || true")
}

      val dirs = listSubdirs(tmpDir)
      if (dirs.isEmpty()) {
        root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
        finishBackupProgress(error = str(R.string.mv_auto_045))
        return@launchIO
      }

      val sizes = mutableMapOf<String, Long>()
      var total = 0L
      for (d in dirs) {
        val sz = duKb(d)
        sizes[d] = sz
        total += sz
      }
      if (total <= 0L) total = dirs.size.toLong().coerceAtLeast(1L)

      var done = 0L
      for ((i, d) in dirs.withIndex()) {
        currentCoroutineContext().ensureActive()
        val folderName = d.substringAfterLast('/').ifBlank { "folder" }

        val pct = 20 + ((done * 75L) / total).toInt().coerceIn(0, 75)
        _backup.update { st -> st.copy(progressText = str(R.string.mv_copying_name, folderName), progressPercent = pct) }

        val rCopy = root.execRootSh("cp -a ${shQuote(d)} ${shQuote(workingFolderPath)}/ 2>/dev/null || cp -r ${shQuote(d)} ${shQuote(workingFolderPath)}/")
        if (!rCopy.isSuccess) {
          val err = (rCopy.out + rCopy.err).joinToString("\n").trim()
          root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
          val detail = if (err.isBlank()) "cp failed" else err
          finishBackupProgress(error = str(R.string.mv_copy_error_with_detail, folderName, detail))
          return@launchIO
        }

        val w = sizes[d] ?: 0L
        done += if (w > 0L) w else 1L
        val pct2 = 20 + ((done * 75L) / total).toInt().coerceIn(0, 75)
        _backup.update { st -> st.copy(progressText = str(R.string.mv_copied_count, i + 1, dirs.size), progressPercent = pct2) }
      }

      root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")

      // After status becomes OFF we must allow a short cool-down window before sending start.
      // Restore work can happen inside this window.
      val elapsedSinceStopped = System.currentTimeMillis() - (stoppedAt ?: System.currentTimeMillis())
      val coolDownMs = 5_000L
      if (elapsedSinceStopped < coolDownMs) {
        val remain = coolDownMs - elapsedSinceStopped
        _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_046), progressPercent = 96) }
        delay(remain)
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_047), progressPercent = 97) }
      // Per requirement: send start only once (no retries/spam).
      val started = runCatching { api.startService() }.getOrDefault(false)
      if (!started) {
        finishBackupProgress(error = str(R.string.mv_auto_048))
        return@launchIO
      }

      _backup.update { st -> st.copy(progressText = str(R.string.mv_auto_049), progressPercent = 99) }
      refreshAfterBackupRestore()
      finishBackupProgress(text = str(R.string.mv_auto_049), percent = 100)
    }
  }

  private suspend fun refreshAfterBackupRestore() {
    lastStatusFetchAtMs = 0L
    lastProgramsFetchAtMs = 0L

    val delays = listOf(0L, 800L, 2_000L)
    for (waitMs in delays) {
      if (waitMs > 0L) delay(waitMs)
      currentCoroutineContext().ensureActive()

      runCatching { fetchAndUpdateStatus(force = true) }
        .onFailure { log("ERR", "restore status refresh failed: ${it.message ?: it}") }

      lastProgramsFetchAtMs = 0L
      runCatching { refreshProgramsNow(force = true) }
        .onFailure { log("ERR", "restore programs refresh failed: ${it.message ?: it}") }

      runCatching { refreshDaemonSettingsNow() }
        .onFailure { log("ERR", "restore settings refresh failed: ${it.message ?: it}") }
    }
  }

  override fun deleteBackup(name: String) {
    if (_rootState.value != RootState.GRANTED) return
    launchIO {
      val path = "${backupDirPath}/${name}"
      val r = root.execRootSh("rm -f ${shQuote(path)} 2>/dev/null || true")
      if (!r.isSuccess) toast(str(R.string.mv_auto_050))
      refreshBackups()
    }
  }

  override fun shareBackup(name: String) {
    if (_rootState.value != RootState.GRANTED) return
    launchIO {
      val src = "${backupDirPath}/${name}"
      if (!rootPathExists(src)) {
        toast(str(R.string.mv_auto_051))
        return@launchIO
      }
      AppStorageMaintenance.deleteBackupShareCopies(ctx)
      val outFile = File(ctx.cacheDir, "zdtb_share_${System.currentTimeMillis()}.zdtb")
      val r = root.execRootSh("cp -f ${shQuote(src)} ${shQuote(outFile.absolutePath)} 2>/dev/null || cat ${shQuote(src)} > ${shQuote(outFile.absolutePath)}; chmod 0644 ${shQuote(outFile.absolutePath)} 2>/dev/null || true")
      if (!r.isSuccess) {
        runCatching { outFile.delete() }
        toast(str(R.string.mv_auto_052))
        return@launchIO
      }
      _backupEvents.tryEmit(BackupEvent.ShareFile(outFile.absolutePath, "application/octet-stream"))
    }
  }

  override fun closeBackupProgress() {
    _backup.update { st ->
      st.copy(
        progressVisible = false,
        progressTitle = "",
        progressText = "",
        progressPercent = 0,
        progressFinished = false,
        progressError = null,
        forceRestoreAvailable = false,
        forceRestoreName = null,
      )
    }
  }


  // ----- Program updates (zapret / zapret2 / mihomo / mieru / opera-proxy) -----

  override fun resetProgramUpdatesUi() {
    githubPreferredProxy = null
    _programUpdates.update { st ->
      st.copy(
        bulkChecking = false,
        bulkUpdating = false,
        bulkCheckCompleted = false,
        bulkCheckHadFailures = false,
        zapret = st.zapret.copy(
          checking = false,
          updating = false,
          progressPercent = 0,
          latestVersion = null,
          latestDownloadUrl = null,
          updateAvailable = false,
          statusText = "",
          errorText = null,
          warningText = null,
          selectedVersion = null,
          selectedDownloadUrl = null,
          releases = emptyList(),
          releasesLoading = false,
          releasesError = null,
        ),
        zapret2 = st.zapret2.copy(
          checking = false,
          updating = false,
          progressPercent = 0,
          latestVersion = null,
          latestDownloadUrl = null,
          updateAvailable = false,
          statusText = "",
          errorText = null,
          warningText = null,
          selectedVersion = null,
          selectedDownloadUrl = null,
          releases = emptyList(),
          releasesLoading = false,
          releasesError = null,
        ),
        mihomo = st.mihomo.copy(
          checking = false,
          updating = false,
          progressPercent = 0,
          latestVersion = null,
          latestDownloadUrl = null,
          updateAvailable = false,
          statusText = "",
          errorText = null,
          warningText = null,
          selectedVersion = null,
          selectedDownloadUrl = null,
          releases = emptyList(),
          releasesLoading = false,
          releasesError = null,
        ),
        mieru = st.mieru.copy(
          checking = false,
          updating = false,
          progressPercent = 0,
          latestVersion = null,
          latestDownloadUrl = null,
          updateAvailable = false,
          statusText = "",
          errorText = null,
          warningText = null,
          selectedVersion = null,
          selectedDownloadUrl = null,
          releases = emptyList(),
          releasesLoading = false,
          releasesError = null,
        ),
        operaProxy = st.operaProxy.copy(
          checking = false,
          updating = false,
          progressPercent = 0,
          latestVersion = null,
          latestDownloadUrl = null,
          updateAvailable = false,
          statusText = "",
          errorText = null,
          warningText = null,
          selectedVersion = null,
          selectedDownloadUrl = null,
          releases = emptyList(),
          releasesLoading = false,
          releasesError = null,
        ),
      )
    }
  }

  override fun loadZapretReleases() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { loadReleasesInternal(which = "zapret") }
  }

  override fun loadZapret2Releases() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { loadReleasesInternal(which = "zapret2") }
  }

  override fun loadMihomoReleases() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { loadReleasesInternal(which = "mihomo") }
  }

  override fun loadMieruReleases() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { loadReleasesInternal(which = "mieru") }
  }

  override fun loadOperaProxyReleases() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { loadReleasesInternal(which = "operaproxy") }
  }

  override fun selectZapretRelease(version: String?, downloadUrl: String?) {
    _programUpdates.update { st ->
      val installed = st.zapret.installedVersion
      val latest = st.zapret.latestVersion
      val target = version ?: latest
      val updAvail = isUpdateAvailableWithUnknownInstalled(installed, target)
      val warn = if (!target.isNullOrBlank()) buildDowngradeWarning(program = "zapret", targetVersion = target) else null
      val detectWarn = if (installed.isNullOrBlank() && !target.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
      st.copy(
        zapret = st.zapret.copy(
          selectedVersion = version,
          selectedDownloadUrl = downloadUrl,
          warningText = warn ?: detectWarn,
          updateAvailable = updAvail,
        )
      )
    }
  }

  override fun selectZapret2Release(version: String?, downloadUrl: String?) {
    _programUpdates.update { st ->
      val installed = st.zapret2.installedVersion
      val latest = st.zapret2.latestVersion
      val target = version ?: latest
      val updAvail = isUpdateAvailableWithUnknownInstalled(installed, target)
      val warn = if (!target.isNullOrBlank()) buildDowngradeWarning(program = "zapret2", targetVersion = target) else null
      val detectWarn = if (installed.isNullOrBlank() && !target.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
      st.copy(
        zapret2 = st.zapret2.copy(
          selectedVersion = version,
          selectedDownloadUrl = downloadUrl,
          warningText = warn ?: detectWarn,
          updateAvailable = updAvail,
        )
      )
    }
  }

  override fun selectMihomoRelease(version: String?, downloadUrl: String?) {
    _programUpdates.update { st ->
      val installed = st.mihomo.installedVersion
      val latest = st.mihomo.latestVersion
      val target = version ?: latest
      val updAvail = isUpdateAvailableWithUnknownInstalled(installed, target)
      val detectWarn = if (installed.isNullOrBlank() && !target.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
      st.copy(
        mihomo = st.mihomo.copy(
          selectedVersion = version,
          selectedDownloadUrl = downloadUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
        )
      )
    }
  }

  override fun selectMieruRelease(version: String?, downloadUrl: String?) {
    _programUpdates.update { st ->
      val installed = st.mieru.installedVersion
      val latest = st.mieru.latestVersion
      val target = version ?: latest
      val updAvail = isUpdateAvailableWithUnknownInstalled(installed, target)
      val detectWarn = if (installed.isNullOrBlank() && !target.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
      st.copy(
        mieru = st.mieru.copy(
          selectedVersion = version,
          selectedDownloadUrl = downloadUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
        )
      )
    }
  }


  override fun selectOperaProxyRelease(version: String?, downloadUrl: String?) {
    _programUpdates.update { st ->
      val installed = st.operaProxy.installedVersion
      val latest = st.operaProxy.latestVersion
      val target = version ?: latest
      val updAvail = isUpdateAvailableWithUnknownInstalled(installed, target)
      val detectWarn = if (installed.isNullOrBlank() && !target.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
      st.copy(
        operaProxy = st.operaProxy.copy(
          selectedVersion = version,
          selectedDownloadUrl = downloadUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
        )
      )
    }
  }


  private val updaterComponentIds = setOf("nfqws", "nfqws2", "mihomo", "mieru", "operaproxy")

  private suspend fun refreshInstalledUpdaterComponentIds(): Set<String> {
    val report = runCatching { api.getComponents() }.getOrElse { return emptySet() }
    _uiState.update { it.copy(components = report, componentsResolved = true) }
    return report.asSequence()
      .filter { it.installed && it.id in updaterComponentIds }
      .map { it.id }
      .toSet()
  }

  private fun updaterItem(state: ProgramUpdatesUiState, componentId: String): ProgramUpdateItemUi? = when (componentId) {
    "nfqws" -> state.zapret
    "nfqws2" -> state.zapret2
    "mihomo" -> state.mihomo
    "mieru" -> state.mieru
    "operaproxy" -> state.operaProxy
    else -> null
  }

  private fun resetProgramUpdateStateForComponent(componentId: String) {
    if (componentId !in updaterComponentIds) return
    _programUpdates.update { st ->
      val base = st.copy(
        bulkCheckCompleted = false,
        bulkCheckHadFailures = false,
      )
      when (componentId) {
        "nfqws" -> base.copy(zapret = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_zapret_title))
        "nfqws2" -> base.copy(zapret2 = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_zapret2_title))
        "mihomo" -> base.copy(mihomo = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_mihomo_title))
        "mieru" -> base.copy(mieru = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_mieru_title))
        "operaproxy" -> base.copy(operaProxy = ProgramUpdateItemUi(title = "", titleRes = R.string.program_updates_operaproxy_title))
        else -> base
      }
    }
  }


  override fun checkAllProgramUpdates() {
    if (_rootState.value != RootState.GRANTED) return
    val current = _programUpdates.value
    if (current.bulkChecking || current.bulkUpdating) return
    launchIO {
      _programUpdates.update {
        it.copy(
          bulkChecking = true,
          bulkCheckCompleted = false,
          bulkCheckHadFailures = false,
        )
      }
      val installed = refreshInstalledUpdaterComponentIds()
      try {
        // Keep checks independent: a broken/changed repository or an unexpected failure
        // in one installed tool must never prevent the remaining installed tools from being checked.
        if ("nfqws" in installed) runProgramUpdateCheckSafely("zapret") { checkZapretInternal() }
        if ("nfqws2" in installed) runProgramUpdateCheckSafely("zapret2") { checkZapret2Internal() }
        if ("mihomo" in installed) runProgramUpdateCheckSafely("mihomo") { checkMihomoInternal() }
        if ("mieru" in installed) runProgramUpdateCheckSafely("mieru") { checkMieruInternal() }
        if ("operaproxy" in installed) runProgramUpdateCheckSafely("operaproxy") { checkOperaProxyInternal() }
      } finally {
        _programUpdates.update { st ->
          val failed = installed.any { updaterItem(st, it)?.errorText != null }
          st.copy(
            bulkChecking = false,
            bulkCheckCompleted = true,
            bulkCheckHadFailures = failed,
          )
        }
      }
    }
  }

  override fun updateAllProgramUpdates() {
    if (_rootState.value != RootState.GRANTED) return
    val current = _programUpdates.value
    if (current.bulkChecking || current.bulkUpdating) return

    launchIO {
      val installed = refreshInstalledUpdaterComponentIds()
      val snapshot = _programUpdates.value
      val updateZapret = "nfqws" in installed && snapshot.zapret.updateAvailable
      val updateZapret2 = "nfqws2" in installed && snapshot.zapret2.updateAvailable
      val updateMihomo = "mihomo" in installed && snapshot.mihomo.updateAvailable
      val updateMieru = "mieru" in installed && snapshot.mieru.updateAvailable
      val updateOperaProxy = "operaproxy" in installed && snapshot.operaProxy.updateAvailable
      if (!listOf(updateZapret, updateZapret2, updateMihomo, updateMieru, updateOperaProxy).any { it }) return@launchIO

      _programUpdates.update { it.copy(bulkUpdating = true) }
      try {
        // Sequential updates keep disk/root operations predictable. A failure in one
        // component does not prevent other already-discovered updates from installing.
        if (updateZapret) runProgramUpdateInstallSafely("zapret") { updateZapretInternal() }
        if (updateZapret2) runProgramUpdateInstallSafely("zapret2") { updateZapret2Internal() }
        if (updateMihomo) runProgramUpdateInstallSafely("mihomo") { updateMihomoInternal() }
        if (updateMieru) runProgramUpdateInstallSafely("mieru") { updateMieruInternal() }
        if (updateOperaProxy) runProgramUpdateInstallSafely("operaproxy") { updateOperaProxyInternal() }
      } finally {
        _programUpdates.update { it.copy(bulkUpdating = false) }
      }
    }
  }

  private suspend fun runProgramUpdateCheckSafely(which: String, block: suspend () -> Unit) {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log("WARN", "Updater: unexpected $which check failure: ${e.message ?: e}")
      _programUpdates.update { st ->
        val error = str(R.string.program_updates_err_check_latest)
        when (which) {
          "zapret" -> st.copy(zapret = st.zapret.copy(checking = false, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = error, statusText = ""))
          "zapret2" -> st.copy(zapret2 = st.zapret2.copy(checking = false, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = error, statusText = ""))
          "mihomo" -> st.copy(mihomo = st.mihomo.copy(checking = false, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = error, statusText = ""))
          "mieru" -> st.copy(mieru = st.mieru.copy(checking = false, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = error, statusText = ""))
          "operaproxy" -> st.copy(operaProxy = st.operaProxy.copy(checking = false, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = error, statusText = ""))
          else -> st
        }
      }
    }
  }

  private suspend fun runProgramUpdateInstallSafely(which: String, block: suspend () -> Unit) {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      log("WARN", "Updater: unexpected $which install failure: ${e.message ?: e}")
      _programUpdates.update { st ->
        val error = str(R.string.prog_update_error_install_failed)
        when (which) {
          "zapret" -> st.copy(zapret = st.zapret.copy(updating = false, errorText = error, statusText = ""))
          "zapret2" -> st.copy(zapret2 = st.zapret2.copy(updating = false, errorText = error, statusText = ""))
          "mihomo" -> st.copy(mihomo = st.mihomo.copy(updating = false, errorText = error, statusText = ""))
          "mieru" -> st.copy(mieru = st.mieru.copy(updating = false, errorText = error, statusText = ""))
          "operaproxy" -> st.copy(operaProxy = st.operaProxy.copy(updating = false, errorText = error, statusText = ""))
          else -> st
        }
      }
    }
  }

  override fun checkZapretNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("nfqws" in refreshInstalledUpdaterComponentIds()) checkZapretInternal() }
  }

  override fun checkZapret2Now() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("nfqws2" in refreshInstalledUpdaterComponentIds()) checkZapret2Internal() }
  }

  override fun updateZapretNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("nfqws" in refreshInstalledUpdaterComponentIds()) updateZapretInternal() }
  }

  override fun updateZapret2Now() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("nfqws2" in refreshInstalledUpdaterComponentIds()) updateZapret2Internal() }
  }

  override fun checkMihomoNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("mihomo" in refreshInstalledUpdaterComponentIds()) checkMihomoInternal() }
  }

  override fun updateMihomoNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("mihomo" in refreshInstalledUpdaterComponentIds()) updateMihomoInternal() }
  }

  override fun checkMieruNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("mieru" in refreshInstalledUpdaterComponentIds()) checkMieruInternal() }
  }

  override fun updateMieruNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("mieru" in refreshInstalledUpdaterComponentIds()) updateMieruInternal() }
  }

  override fun checkOperaProxyNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("operaproxy" in refreshInstalledUpdaterComponentIds()) checkOperaProxyInternal() }
  }

  override fun updateOperaProxyNow() {
    if (_rootState.value != RootState.GRANTED) return
    launchIO { if ("operaproxy" in refreshInstalledUpdaterComponentIds()) updateOperaProxyInternal() }
  }


  private suspend fun checkZapretInternal() {
    _programUpdates.update { st ->
      st.copy(zapret = st.zapret.copy(checking = true, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = null, statusText = str(R.string.mv_auto_055), progressPercent = 0))
    }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/nfqws",
          "/data/adb/modules_update/ZDT-D/bin/nfqws",
        )
      )
    }.getOrNull()
    val latest = fetchLatestZapretAsset()
    if (latest == null) {
      _programUpdates.update { st ->
        st.copy(zapret = st.zapret.copy(checking = false, installedVersion = installed, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = str(R.string.program_updates_err_check_latest), statusText = ""))
      }
      return
    }

    val (latestVer, latestUrl) = latest
    val targetVer = _programUpdates.value.zapret.selectedVersion ?: latestVer
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val warn = buildDowngradeWarning(program = "zapret", targetVersion = targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null

    _programUpdates.update { st ->
      st.copy(
        zapret = st.zapret.copy(
          checking = false,
          installedVersion = installed,
          latestVersion = latestVer,
          latestDownloadUrl = latestUrl,
          warningText = warn ?: detectWarn,
          updateAvailable = updAvail,
          statusText = if (updAvail) str(R.string.prog_update_status_ready) else str(R.string.prog_update_status_already_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun checkZapret2Internal() {
    _programUpdates.update { st ->
      st.copy(zapret2 = st.zapret2.copy(checking = true, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = null, statusText = str(R.string.mv_auto_055), progressPercent = 0))
    }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/nfqws2",
          "/data/adb/modules_update/ZDT-D/bin/nfqws2",
        )
      )
    }.getOrNull()
    val latest = fetchLatestZapret2Asset()
    if (latest == null) {
      _programUpdates.update { st ->
        st.copy(zapret2 = st.zapret2.copy(checking = false, installedVersion = installed, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = str(R.string.program_updates_err_check_latest), statusText = ""))
      }
      return
    }

    val (latestVer, latestUrl) = latest
    val targetVer = _programUpdates.value.zapret2.selectedVersion ?: latestVer
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val warn = buildDowngradeWarning(program = "zapret2", targetVersion = targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null

    _programUpdates.update { st ->
      st.copy(
        zapret2 = st.zapret2.copy(
          checking = false,
          installedVersion = installed,
          latestVersion = latestVer,
          latestDownloadUrl = latestUrl,
          warningText = warn ?: detectWarn,
          updateAvailable = updAvail,
          statusText = if (updAvail) str(R.string.prog_update_status_ready) else str(R.string.prog_update_status_already_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun checkMihomoInternal() {
    _programUpdates.update { st ->
      st.copy(mihomo = st.mihomo.copy(checking = true, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = null, statusText = str(R.string.mv_auto_055), progressPercent = 0))
    }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/mihomo",
          "/data/adb/modules_update/ZDT-D/bin/mihomo",
        )
      )
    }.getOrNull()

    val latest = fetchLatestMihomoAsset()
    if (latest == null) {
      _programUpdates.update { st ->
        st.copy(mihomo = st.mihomo.copy(checking = false, installedVersion = installed, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = str(R.string.program_updates_err_check_latest), statusText = ""))
      }
      return
    }

    val (latestVer, latestUrl) = latest
    val targetVer = _programUpdates.value.mihomo.selectedVersion ?: latestVer
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null

    _programUpdates.update { st ->
      st.copy(
        mihomo = st.mihomo.copy(
          checking = false,
          installedVersion = installed,
          latestVersion = latestVer,
          latestDownloadUrl = latestUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
          statusText = if (updAvail) str(R.string.prog_update_status_ready) else str(R.string.prog_update_status_already_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun checkMieruInternal() {
    _programUpdates.update { st ->
      st.copy(mieru = st.mieru.copy(checking = true, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = null, statusText = str(R.string.mv_auto_055), progressPercent = 0))
    }

    val installed = runCatching {
      readInstalledMieruVersion(
        listOf(
          "/data/adb/modules/ZDT-D/bin/mieru",
          "/data/adb/modules_update/ZDT-D/bin/mieru",
        )
      )
    }.getOrNull()

    val latest = fetchLatestMieruAsset()
    if (latest == null) {
      _programUpdates.update { st ->
        st.copy(mieru = st.mieru.copy(checking = false, installedVersion = installed, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = str(R.string.program_updates_err_check_latest), statusText = ""))
      }
      return
    }

    val (latestVer, latestUrl) = latest
    val targetVer = _programUpdates.value.mieru.selectedVersion ?: latestVer
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null

    _programUpdates.update { st ->
      st.copy(
        mieru = st.mieru.copy(
          checking = false,
          installedVersion = installed,
          latestVersion = latestVer,
          latestDownloadUrl = latestUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
          statusText = if (updAvail) str(R.string.prog_update_status_ready) else str(R.string.prog_update_status_already_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun checkOperaProxyInternal() {
    _programUpdates.update { st ->
      st.copy(operaProxy = st.operaProxy.copy(checking = true, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = null, statusText = str(R.string.mv_auto_055), progressPercent = 0))
    }

    val installed = runCatching { readInstalledOperaProxyVersion() }.getOrNull()
    val latest = fetchLatestOperaProxyAsset()
    if (latest == null) {
      _programUpdates.update { st ->
        st.copy(operaProxy = st.operaProxy.copy(checking = false, installedVersion = installed, latestVersion = null, latestDownloadUrl = null, updateAvailable = false, errorText = str(R.string.program_updates_err_check_latest), statusText = ""))
      }
      return
    }

    val (latestVer, latestUrl) = latest
    val targetVer = _programUpdates.value.operaProxy.selectedVersion ?: latestVer
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null

    _programUpdates.update { st ->
      st.copy(
        operaProxy = st.operaProxy.copy(
          checking = false,
          installedVersion = installed,
          latestVersion = latestVer,
          latestDownloadUrl = latestUrl,
          warningText = detectWarn,
          updateAvailable = updAvail,
          statusText = if (updAvail) str(R.string.prog_update_status_ready) else str(R.string.prog_update_status_already_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun updateZapretInternal() {
    // Ensure we have target info (latest or selected).
    val stBefore = _programUpdates.value.zapret
    if (stBefore.selectedVersion.isNullOrBlank() && (stBefore.latestVersion.isNullOrBlank() || stBefore.latestDownloadUrl.isNullOrBlank())) {
      checkZapretInternal()
    }
    val st0 = _programUpdates.value.zapret
    val url = st0.selectedDownloadUrl ?: st0.latestDownloadUrl
    val targetVer = st0.selectedVersion ?: st0.latestVersion
    if (url.isNullOrBlank() || targetVer.isNullOrBlank()) return

    _programUpdates.update { st ->
      st.copy(zapret = st.zapret.copy(updating = true, progressPercent = 0, errorText = null, statusText = str(R.string.mv_auto_056)))
    }

    val zipFile = File(ctx.cacheDir, "zapret_target.zip")
    val extracted = File(ctx.cacheDir, "zapret_nfqws_${System.currentTimeMillis()}")
    AppStorageMaintenance.deleteCacheEntriesWithPrefix(ctx, "zapret_nfqws_")
    runCatching { zipFile.delete() }
    runCatching { extracted.delete() }

    val okDl = downloadToFileWithProgress(url, zipFile) { pct ->
      _programUpdates.update { st ->
        val cur = st.zapret
        if (cur.progressPercent == pct) st else st.copy(zapret = cur.copy(progressPercent = pct, statusText = str(R.string.prog_update_status_downloading_pct_fmt, pct)))
      }
    }
    if (!okDl) {
      _programUpdates.update { st -> st.copy(zapret = st.zapret.copy(updating = false, errorText = str(R.string.prog_update_error_download_failed), statusText = "")) }
      runCatching { zipFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(zapret = st.zapret.copy(statusText = str(R.string.mv_auto_057))) }
    val okExtract = extractZipSingle(zipFile, { name -> name.endsWith("/binaries/android-arm64/nfqws") }, extracted)
    if (!okExtract) {
      _programUpdates.update { st -> st.copy(zapret = st.zapret.copy(updating = false, errorText = str(R.string.prog_update_error_archive_changed), statusText = "")) }
      runCatching { zipFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(zapret = st.zapret.copy(statusText = str(R.string.mv_auto_058), progressPercent = 100)) }
    val okInstall = installZapretBinary(extracted)
    runCatching { zipFile.delete() }
    runCatching { extracted.delete() }

    if (!okInstall) {
      _programUpdates.update { st -> st.copy(zapret = st.zapret.copy(updating = false, errorText = str(R.string.prog_update_error_install_failed), statusText = "")) }
      return
    }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/nfqws",
          "/data/adb/modules_update/ZDT-D/bin/nfqws",
        )
      )
    }.getOrNull()
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val warn = if (!targetVer.isNullOrBlank()) buildDowngradeWarning(program = "zapret", targetVersion = targetVer) else null
    _programUpdates.update { st ->
      st.copy(
        zapret = st.zapret.copy(
          updating = false,
          installedVersion = installed ?: st.zapret.installedVersion,
          updateAvailable = updAvail,
          warningText = warn,
          statusText = str(R.string.prog_update_status_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun updateZapret2Internal() {
    val stBefore = _programUpdates.value.zapret2
    if (stBefore.selectedVersion.isNullOrBlank() && (stBefore.latestVersion.isNullOrBlank() || stBefore.latestDownloadUrl.isNullOrBlank())) {
      checkZapret2Internal()
    }
    val st0 = _programUpdates.value.zapret2
    val url = st0.selectedDownloadUrl ?: st0.latestDownloadUrl
    val targetVer = st0.selectedVersion ?: st0.latestVersion
    if (url.isNullOrBlank() || targetVer.isNullOrBlank()) return

    _programUpdates.update { st ->
      st.copy(zapret2 = st.zapret2.copy(updating = true, progressPercent = 0, errorText = null, statusText = str(R.string.mv_auto_056)))
    }

    val zipFile = File(ctx.cacheDir, "zapret2_target.zip")
    val extractDir = File(ctx.cacheDir, "zapret2_extract_${System.currentTimeMillis()}")
    AppStorageMaintenance.deleteCacheEntriesWithPrefix(ctx, "zapret2_extract_")
    runCatching { zipFile.delete() }
    runCatching { extractDir.deleteRecursively() }
    extractDir.mkdirs()

    val okDl = downloadToFileWithProgress(url, zipFile) { pct ->
      _programUpdates.update { st ->
        val cur = st.zapret2
        if (cur.progressPercent == pct) st else st.copy(zapret2 = cur.copy(progressPercent = pct, statusText = str(R.string.prog_update_status_downloading_pct_fmt, pct)))
      }
    }
    if (!okDl) {
      _programUpdates.update { st -> st.copy(zapret2 = st.zapret2.copy(updating = false, errorText = str(R.string.prog_update_error_download_failed), statusText = "")) }
      runCatching { zipFile.delete() }
      runCatching { extractDir.deleteRecursively() }
      return
    }

    _programUpdates.update { st -> st.copy(zapret2 = st.zapret2.copy(statusText = str(R.string.mv_auto_057))) }
    val binOut = File(extractDir, "nfqws2")
    val luaOut = File(extractDir, "lua")
    val okExtractBin = extractZipSingle(zipFile, { name -> name.endsWith("/binaries/android-arm64/nfqws2") }, binOut)
    val okExtractLua = extractZipTree(zipFile, subDirSuffix = "/lua/", outDir = luaOut)
    val requiredLuaOk = listOf("zapret-lib.lua", "zapret-antidpi.lua").all { name ->
      File(luaOut, name).let { it.isFile && it.length() > 0L }
    }
    if (!okExtractBin || !okExtractLua || !requiredLuaOk) {
      _programUpdates.update { st -> st.copy(zapret2 = st.zapret2.copy(updating = false, errorText = str(R.string.prog_update_error_archive_changed), statusText = "")) }
      runCatching { zipFile.delete() }
      runCatching { extractDir.deleteRecursively() }
      return
    }

    _programUpdates.update { st -> st.copy(zapret2 = st.zapret2.copy(statusText = str(R.string.mv_auto_058), progressPercent = 100)) }
    val installResult = installZapret2(binOut, luaOut)
    if (!installResult.success) {
      val detail = installResult.detail.trim().take(1200)
      val message = if (detail.isBlank()) {
        str(R.string.prog_update_error_install_failed)
      } else {
        str(R.string.prog_update_error_install_failed) + "\n" + detail
      }
      _programUpdates.update { st -> st.copy(zapret2 = st.zapret2.copy(updating = false, errorText = message, statusText = "")) }
      runCatching { zipFile.delete() }
      runCatching { extractDir.deleteRecursively() }
      return
    }
    runCatching { zipFile.delete() }
    runCatching { extractDir.deleteRecursively() }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/nfqws2",
          "/data/adb/modules_update/ZDT-D/bin/nfqws2",
        )
      )
    }.getOrNull()
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val warn = if (!targetVer.isNullOrBlank()) buildDowngradeWarning(program = "zapret2", targetVersion = targetVer) else null
    _programUpdates.update { st ->
      st.copy(
        zapret2 = st.zapret2.copy(
          updating = false,
          installedVersion = installed ?: st.zapret2.installedVersion,
          updateAvailable = updAvail,
          warningText = warn,
          statusText = str(R.string.prog_update_status_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun updateMihomoInternal() {
    val stBefore = _programUpdates.value.mihomo
    if (stBefore.selectedVersion.isNullOrBlank() && (stBefore.latestVersion.isNullOrBlank() || stBefore.latestDownloadUrl.isNullOrBlank())) {
      checkMihomoInternal()
    }
    val st0 = _programUpdates.value.mihomo
    val url = st0.selectedDownloadUrl ?: st0.latestDownloadUrl
    val targetVer = st0.selectedVersion ?: st0.latestVersion
    if (url.isNullOrBlank() || targetVer.isNullOrBlank()) return

    _programUpdates.update { st ->
      st.copy(mihomo = st.mihomo.copy(updating = true, progressPercent = 0, errorText = null, statusText = str(R.string.mv_auto_056)))
    }

    val gzFile = File(ctx.cacheDir, "mihomo_target.gz")
    val extracted = File(ctx.cacheDir, "mihomo_${System.currentTimeMillis()}")
    AppStorageMaintenance.deleteCacheEntriesWithPrefix(ctx, "mihomo_")
    runCatching { gzFile.delete() }
    runCatching { extracted.delete() }

    val okDl = downloadToFileWithProgress(url, gzFile) { pct ->
      _programUpdates.update { st ->
        val cur = st.mihomo
        if (cur.progressPercent == pct) st else st.copy(mihomo = cur.copy(progressPercent = pct, statusText = str(R.string.prog_update_status_downloading_pct_fmt, pct)))
      }
    }
    if (!okDl) {
      _programUpdates.update { st -> st.copy(mihomo = st.mihomo.copy(updating = false, errorText = str(R.string.prog_update_error_download_failed), statusText = "")) }
      runCatching { gzFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(mihomo = st.mihomo.copy(statusText = str(R.string.mv_auto_057))) }
    val okExtract = extractGzipSingle(gzFile, extracted)
    if (!okExtract) {
      _programUpdates.update { st -> st.copy(mihomo = st.mihomo.copy(updating = false, errorText = str(R.string.prog_update_error_archive_changed), statusText = "")) }
      runCatching { gzFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(mihomo = st.mihomo.copy(statusText = str(R.string.mv_auto_058), progressPercent = 100)) }
    val okInstall = installMihomoBinary(extracted)
    runCatching { gzFile.delete() }
    runCatching { extracted.delete() }

    if (!okInstall) {
      _programUpdates.update { st -> st.copy(mihomo = st.mihomo.copy(updating = false, errorText = str(R.string.prog_update_error_install_failed), statusText = "")) }
      return
    }

    val installed = runCatching {
      readInstalledVersionAny(
        listOf(
          "/data/adb/modules/ZDT-D/bin/mihomo",
          "/data/adb/modules_update/ZDT-D/bin/mihomo",
        )
      )
    }.getOrNull()
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
    _programUpdates.update { st ->
      st.copy(
        mihomo = st.mihomo.copy(
          updating = false,
          installedVersion = installed ?: st.mihomo.installedVersion,
          updateAvailable = updAvail,
          warningText = detectWarn,
          statusText = str(R.string.prog_update_status_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun updateMieruInternal() {
    val stBefore = _programUpdates.value.mieru
    if (stBefore.selectedVersion.isNullOrBlank() && (stBefore.latestVersion.isNullOrBlank() || stBefore.latestDownloadUrl.isNullOrBlank())) {
      checkMieruInternal()
    }
    val st0 = _programUpdates.value.mieru
    val url = st0.selectedDownloadUrl ?: st0.latestDownloadUrl
    val targetVer = st0.selectedVersion ?: st0.latestVersion
    if (url.isNullOrBlank() || targetVer.isNullOrBlank()) return

    _programUpdates.update { st ->
      st.copy(mieru = st.mieru.copy(updating = true, progressPercent = 0, errorText = null, statusText = str(R.string.mv_auto_056)))
    }

    val tarGzFile = File(ctx.cacheDir, "mieru_target.tar.gz")
    val extracted = File(ctx.cacheDir, "mieru_${System.currentTimeMillis()}")
    AppStorageMaintenance.deleteCacheEntriesWithPrefix(ctx, "mieru_")
    runCatching { tarGzFile.delete() }
    runCatching { extracted.delete() }

    val okDl = downloadToFileWithProgress(url, tarGzFile) { pct ->
      _programUpdates.update { st ->
        val cur = st.mieru
        if (cur.progressPercent == pct) st else st.copy(mieru = cur.copy(progressPercent = pct, statusText = str(R.string.prog_update_status_downloading_pct_fmt, pct)))
      }
    }
    if (!okDl) {
      _programUpdates.update { st -> st.copy(mieru = st.mieru.copy(updating = false, errorText = str(R.string.prog_update_error_download_failed), statusText = "")) }
      runCatching { tarGzFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(mieru = st.mieru.copy(statusText = str(R.string.mv_auto_057))) }
    val okExtract = extractTarGzSingle(tarGzFile, { name -> name.substringAfterLast('/') == "mieru" }, extracted)
    if (!okExtract) {
      _programUpdates.update { st -> st.copy(mieru = st.mieru.copy(updating = false, errorText = str(R.string.prog_update_error_archive_changed), statusText = "")) }
      runCatching { tarGzFile.delete() }
      runCatching { extracted.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(mieru = st.mieru.copy(statusText = str(R.string.mv_auto_058), progressPercent = 100)) }
    val okInstall = installMieruBinary(extracted)
    runCatching { tarGzFile.delete() }
    runCatching { extracted.delete() }

    if (!okInstall) {
      _programUpdates.update { st -> st.copy(mieru = st.mieru.copy(updating = false, errorText = str(R.string.prog_update_error_install_failed), statusText = "")) }
      return
    }

    val installed = runCatching {
      readInstalledMieruVersion(
        listOf(
          "/data/adb/modules/ZDT-D/bin/mieru",
          "/data/adb/modules_update/ZDT-D/bin/mieru",
        )
      )
    }.getOrNull()
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
    _programUpdates.update { st ->
      st.copy(
        mieru = st.mieru.copy(
          updating = false,
          installedVersion = installed ?: st.mieru.installedVersion,
          updateAvailable = updAvail,
          warningText = detectWarn,
          statusText = str(R.string.prog_update_status_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun updateOperaProxyInternal() {
    val stBefore = _programUpdates.value.operaProxy
    if (stBefore.selectedVersion.isNullOrBlank() && (stBefore.latestVersion.isNullOrBlank() || stBefore.latestDownloadUrl.isNullOrBlank())) {
      checkOperaProxyInternal()
    }
    val st0 = _programUpdates.value.operaProxy
    val url = st0.selectedDownloadUrl ?: st0.latestDownloadUrl
    val targetVer = st0.selectedVersion ?: st0.latestVersion
    if (url.isNullOrBlank() || targetVer.isNullOrBlank()) return

    _programUpdates.update { st ->
      st.copy(operaProxy = st.operaProxy.copy(updating = true, progressPercent = 0, errorText = null, statusText = str(R.string.mv_auto_056)))
    }

    val binFile = File(ctx.cacheDir, "opera_proxy_${System.currentTimeMillis()}")
    AppStorageMaintenance.deleteCacheEntriesWithPrefix(ctx, "opera_proxy_")
    runCatching { binFile.delete() }

    val okDl = downloadToFileWithProgress(url, binFile) { pct ->
      _programUpdates.update { st ->
        val cur = st.operaProxy
        if (cur.progressPercent == pct) st else st.copy(operaProxy = cur.copy(progressPercent = pct, statusText = str(R.string.prog_update_status_downloading_pct_fmt, pct)))
      }
    }
    if (!okDl) {
      _programUpdates.update { st -> st.copy(operaProxy = st.operaProxy.copy(updating = false, errorText = str(R.string.prog_update_error_download_failed), statusText = "")) }
      runCatching { binFile.delete() }
      return
    }

    _programUpdates.update { st -> st.copy(operaProxy = st.operaProxy.copy(statusText = str(R.string.mv_auto_058), progressPercent = 100)) }
    val okInstall = installOperaProxyBinary(binFile)
    runCatching { binFile.delete() }

    if (!okInstall) {
      _programUpdates.update { st -> st.copy(operaProxy = st.operaProxy.copy(updating = false, errorText = str(R.string.prog_update_error_install_failed), statusText = "")) }
      return
    }

    val installed = runCatching { readInstalledOperaProxyVersion() }.getOrNull()
    val updAvail = isUpdateAvailableWithUnknownInstalled(installed, targetVer)
    val detectWarn = if (installed.isNullOrBlank()) str(R.string.program_updates_warn_installed_unknown) else null
    _programUpdates.update { st ->
      st.copy(
        operaProxy = st.operaProxy.copy(
          updating = false,
          installedVersion = installed ?: st.operaProxy.installedVersion,
          updateAvailable = updAvail,
          warningText = detectWarn,
          statusText = str(R.string.prog_update_status_installed),
          errorText = null,
        )
      )
    }
  }

  private suspend fun loadReleasesInternal(which: String) {
    _programUpdates.update { st ->
      when (which) {
        "zapret" -> st.copy(zapret = st.zapret.copy(releasesLoading = true, releasesError = null))
        "zapret2" -> st.copy(zapret2 = st.zapret2.copy(releasesLoading = true, releasesError = null))
        "mihomo" -> st.copy(mihomo = st.mihomo.copy(releasesLoading = true, releasesError = null))
        "mieru" -> st.copy(mieru = st.mieru.copy(releasesLoading = true, releasesError = null))
        "operaproxy" -> st.copy(operaProxy = st.operaProxy.copy(releasesLoading = true, releasesError = null))
        else -> st
      }
    }

    val spec = when (which) {
      "zapret" -> ReleaseAssetSpec(repo = "bol-van/zapret", assetPrefix = "zapret-v", assetSuffix = ".zip")
      "zapret2" -> ReleaseAssetSpec(repo = "bol-van/zapret2", assetPrefix = "zapret2-v", assetSuffix = ".zip")
      "mihomo" -> ReleaseAssetSpec(repo = "MetaCubeX/mihomo", assetPrefix = "mihomo-android-arm64-v8-v", assetSuffix = ".gz")
      "mieru" -> ReleaseAssetSpec(
        repo = "enfein/mieru",
        assetPrefix = "mieru_",
        assetSuffix = "_android_arm64.tar.gz",
        versionRegex = Regex("""^mieru_([0-9]+(?:\.[0-9]+){1,3})_android_arm64\.tar\.gz$""")
      )
      "operaproxy" -> operaProxyReleaseSpec()
      else -> return
    }

    val releases = runCatching { fetchAllReleaseAssets(spec) }.getOrNull()
    if (releases == null || releases.isEmpty()) {
      _programUpdates.update { st ->
        when (which) {
          "zapret" -> st.copy(zapret = st.zapret.copy(releasesLoading = false, releasesError = str(R.string.program_updates_err_load_releases)))
          "zapret2" -> st.copy(zapret2 = st.zapret2.copy(releasesLoading = false, releasesError = str(R.string.program_updates_err_load_releases)))
          "mihomo" -> st.copy(mihomo = st.mihomo.copy(releasesLoading = false, releasesError = str(R.string.program_updates_err_load_releases)))
          "mieru" -> st.copy(mieru = st.mieru.copy(releasesLoading = false, releasesError = str(R.string.program_updates_err_load_releases)))
          "operaproxy" -> st.copy(operaProxy = st.operaProxy.copy(releasesLoading = false, releasesError = str(R.string.program_updates_err_load_releases)))
          else -> st
        }
      }
      return
    }

    _programUpdates.update { st ->
      when (which) {
        "zapret" -> st.copy(zapret = st.zapret.copy(releasesLoading = false, releasesError = null, releases = releases))
        "zapret2" -> st.copy(zapret2 = st.zapret2.copy(releasesLoading = false, releasesError = null, releases = releases))
        "mihomo" -> st.copy(mihomo = st.mihomo.copy(releasesLoading = false, releasesError = null, releases = releases))
        "mieru" -> st.copy(mieru = st.mieru.copy(releasesLoading = false, releasesError = null, releases = releases))
        "operaproxy" -> st.copy(operaProxy = st.operaProxy.copy(releasesLoading = false, releasesError = null, releases = releases))
        else -> st
      }
    }
  }

  private data class ReleaseAssetSpec(
    val repo: String,
    val assetPrefix: String = "",
    val assetSuffix: String = "",
    val versionRegex: Regex? = null,
    val exactAssetName: String? = null,
    val versionFromTagName: Boolean = false,
  )

  private fun operaProxyReleaseSpec(): ReleaseAssetSpec = ReleaseAssetSpec(
    repo = "Alexey71/opera-proxy",
    exactAssetName = "opera-proxy.android-arm64",
    versionFromTagName = true,
  )

  private fun normalizeReleaseVersion(raw: String): String {
    val v = raw.trim()
    return if (v.startsWith("v") || v.startsWith("V")) v.lowercase() else "v${v}"
  }

  private fun releaseAssetMatches(name: String, spec: ReleaseAssetSpec): Boolean {
    spec.exactAssetName?.let { return name == it }
    return name.startsWith(spec.assetPrefix) && name.endsWith(spec.assetSuffix)
  }

  private fun normalizeAssetVersion(name: String, spec: ReleaseAssetSpec, tagName: String? = null): String {
    if (spec.versionFromTagName) {
      val raw = tagName?.takeIf { it.isNotBlank() } ?: name
      return normalizeReleaseVersion(raw)
    }
    spec.versionRegex?.matchEntire(name)?.let { m ->
      val raw = m.groupValues.getOrNull(1).orEmpty()
      if (raw.isNotBlank()) return normalizeReleaseVersion(raw)
    }
    val verRaw = name.removePrefix(spec.assetPrefix).removeSuffix(spec.assetSuffix)
    return normalizeReleaseVersion(verRaw)
  }

  private fun isUpdateAvailableWithUnknownInstalled(installed: String?, target: String?): Boolean {
    if (target.isNullOrBlank()) return false
    if (installed.isNullOrBlank()) return true
    return compareVersions(installed, target) != 0
  }

  /**
   * Reads installed version by executing `<bin> -v` via root.
   * Some ROMs/SELinux setups may block executing a binary directly from the root context,
   * so we also try running it under the `shell` user (uid 2000) as a fallback.
   */
  private suspend fun readInstalledVersionAny(binaryPaths: List<String>): String? {
    if (binaryPaths.isEmpty()) return null

    // Strict format used by upstream builds.
    val strict = Regex(
      "github\\s+android\\s+version\\s+(v[0-9]+(?:\\.[0-9]+){0,3})",
      RegexOption.IGNORE_CASE
    )
    // Fallback: any vX[.Y[.Z[.W]]] token.
    val loose = Regex("\\bv[0-9]+(?:\\.[0-9]+){0,3}\\b", RegexOption.IGNORE_CASE)

    fun parseVersion(text: String): String? {
      val t = text.trim()
      strict.find(t)?.let { return it.groupValues.getOrNull(1) }
      loose.find(t)?.let { return it.value.lowercase() }
      return null
    }

    for (p in binaryPaths) {
      // 1) Quick existence check.
      val rExist = root.execRootSh("test -f ${shQuote(p)}")
      if (!rExist.isSuccess) continue

      // 2) Ensure executable bit (best-effort). Some users may have wrong permissions.
      root.execRootSh("chmod 0755 ${shQuote(p)} 2>/dev/null || true")

      // 3) Try to run directly as root.
      val r1 = root.execRootSh("${shQuote(p)} -v 2>&1 || true")
      val out1 = (r1.out + r1.err).joinToString("\n").trim()
      parseVersion(out1)?.let { return it }

      // 4) Fallback: run under shell user (uid 2000). Helps on some SELinux policies.
      val r2 = root.execRootSh("su -lp 2000 -c ${shQuote("${p} -v 2>&1")} || true")
      val out2 = (r2.out + r2.err).joinToString("\n").trim()
      parseVersion(out2)?.let { return it }
    }

    return null
  }

  private suspend fun readInstalledMieruVersion(binaryPaths: List<String>): String? {
    if (binaryPaths.isEmpty()) return null
    val versionRegex = Regex("""\b(?:v)?([0-9]+(?:\.[0-9]+){1,3})\b""", RegexOption.IGNORE_CASE)

    fun parseMieruVersion(text: String): String? {
      val raw = versionRegex.find(text.trim())?.groupValues?.getOrNull(1) ?: return null
      return "v${raw}"
    }

    for (p in binaryPaths) {
      val rExist = root.execRootSh("test -f ${shQuote(p)}")
      if (!rExist.isSuccess) continue
      root.execRootSh("chmod 0755 ${shQuote(p)} 2>/dev/null || true")

      val r1 = root.execRootSh("${shQuote(p)} version 2>&1 || true")
      val out1 = (r1.out + r1.err).joinToString("\n").trim()
      parseMieruVersion(out1)?.let { return it }

      val r2 = root.execRootSh("su -lp 2000 -c ${shQuote("${p} version 2>&1")} || true")
      val out2 = (r2.out + r2.err).joinToString("\n").trim()
      parseMieruVersion(out2)?.let { return it }
    }
    return null
  }

  private suspend fun readInstalledOperaProxyVersion(): String? {
    val p = "/data/adb/modules/ZDT-D/bin/opera-proxy"
    val versionRegex = Regex("""\bv[0-9]+(?:\.[0-9]+){1,3}\b""", RegexOption.IGNORE_CASE)

    fun parseOperaProxyVersion(text: String): String? {
      return versionRegex.find(text.trim())?.value?.lowercase()
    }

    val rExist = root.execRootSh("test -f ${shQuote(p)}")
    if (!rExist.isSuccess) return null
    root.execRootSh("chmod 0755 ${shQuote(p)} 2>/dev/null || true")

    val r1 = root.execRootSh("${shQuote(p)} -version 2>&1 || true")
    val out1 = (r1.out + r1.err).joinToString("\n").trim()
    parseOperaProxyVersion(out1)?.let { return it }

    val r2 = root.execRootSh("su -lp 2000 -c ${shQuote("${p} -version 2>&1")} || true")
    val out2 = (r2.out + r2.err).joinToString("\n").trim()
    parseOperaProxyVersion(out2)?.let { return it }

    return null
  }


  private fun githubProxyClient(candidate: ApiModels.ConstructionProxyEndpointCandidate): OkHttpClient {
    val key = "${candidate.host}:${candidate.port}:${candidate.kind}"
    synchronized(githubProxyClientLock) {
      githubProxyClients[key]?.let { return it }
      // All endpoint kinds currently exported by the daemon (socks5, mixed, t2s)
      // accept SOCKS5 connections. Using SOCKS keeps DNS resolution on the proxy side.
      val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(candidate.host, candidate.port))
      return githubHttp.newBuilder().proxy(proxy).build().also { githubProxyClients[key] = it }
    }
  }

  private fun isGithubUpdateHost(host: String): Boolean {
    val h = host.lowercase(Locale.US)
    return h == "github.com" ||
      h == "api.github.com" ||
      h.endsWith(".github.com") ||
      h == "githubusercontent.com" ||
      h.endsWith(".githubusercontent.com")
  }

  private fun shouldRetryGithubRoute(request: Request, response: okhttp3.Response): Boolean {
    if (response.code == 403 || response.code == 429 || response.code == 500 || response.code == 502 || response.code == 503 || response.code == 504) {
      return true
    }
    if (response.isSuccessful && isGithubUpdateHost(request.url.host)) {
      val finalHost = response.request.url.host
      // A transparent block/captive page can return HTTP 200 after redirecting GitHub to
      // an unrelated host. Treat that as a broken route so the hidden proxy fallback runs.
      if (!isGithubUpdateHost(finalHost)) return true

      if (request.url.host.equals("api.github.com", ignoreCase = true)) {
        val contentType = response.header("Content-Type").orEmpty()
        if (!finalHost.equals("api.github.com", ignoreCase = true) || !contentType.contains("json", ignoreCase = true)) {
          return true
        }
      }
    }
    return false
  }

  private fun loadGithubProxyCandidates(): List<ApiModels.ConstructionProxyEndpointCandidate> {
    val candidates = runCatching { api.getConstructionProxyEndpoints() }
      .onFailure { log("WARN", "Updater: module proxy discovery failed: ${it.message ?: it}") }
      .getOrDefault(emptyList())

    val byAddress = LinkedHashMap<String, ApiModels.ConstructionProxyEndpointCandidate>()
    candidates.asSequence()
      .filter { it.running && it.port in 1..65535 }
      .filter { it.kind.equals("socks5", true) || it.kind.equals("mixed", true) || it.kind.equals("t2s", true) }
      .sortedWith(
        compareBy<ApiModels.ConstructionProxyEndpointCandidate> { if (it.kind.equals("t2s", true)) 0 else 1 }
          .thenBy { it.programId }
          .thenBy { it.port }
      )
      .forEach { candidate -> byAddress.putIfAbsent("${candidate.host}:${candidate.port}", candidate) }
    return byAddress.values.toList()
  }

  /**
   * Executes a GitHub request without changing device routing. Direct access is used normally.
   * If it cannot reach GitHub, already-running module SOCKS/mixed/t2s endpoints are tried under
   * the hood. Once one works it is preferred for the rest of this update session.
   */
  private fun executeGithubRequest(request: Request): okhttp3.Response? {
    val preferred = githubPreferredProxy
    if (preferred != null) {
      try {
        val response = githubProxyClient(preferred).newCall(request).execute()
        if (!shouldRetryGithubRoute(request, response)) return response
        log("WARN", "Updater: cached module proxy returned HTTP ${response.code}; rediscovering route")
        response.close()
      } catch (e: IOException) {
        log("WARN", "Updater: cached module proxy failed: ${e.message ?: e}")
      }
      githubPreferredProxy = null
    }

    try {
      val response = githubHttp.newCall(request).execute()
      if (!shouldRetryGithubRoute(request, response)) return response
      log("WARN", "Updater: direct GitHub request returned HTTP ${response.code}; trying module proxies")
      response.close()
    } catch (e: IOException) {
      log("WARN", "Updater: direct GitHub request failed; trying module proxies: ${e.message ?: e}")
    }

    for (candidate in loadGithubProxyCandidates()) {
      try {
        val response = githubProxyClient(candidate).newCall(request).execute()
        if (!shouldRetryGithubRoute(request, response)) {
          githubPreferredProxy = candidate
          log("OK", "Updater: GitHub reachable through module proxy ${candidate.programId} ${candidate.host}:${candidate.port}")
          return response
        }
        log("WARN", "Updater: module proxy ${candidate.programId} ${candidate.host}:${candidate.port} returned HTTP ${response.code}")
        response.close()
      } catch (e: IOException) {
        log("WARN", "Updater: module proxy ${candidate.programId} ${candidate.host}:${candidate.port} failed: ${e.message ?: e}")
      }
    }
    return null
  }

  private suspend fun fetchLatestZapretAsset(): Pair<String, String>? {
    return fetchLatestAsset(ReleaseAssetSpec(repo = "bol-van/zapret", assetPrefix = "zapret-v", assetSuffix = ".zip"))
  }

  private suspend fun fetchLatestZapret2Asset(): Pair<String, String>? {
    return fetchLatestAsset(ReleaseAssetSpec(repo = "bol-van/zapret2", assetPrefix = "zapret2-v", assetSuffix = ".zip"))
  }

  private suspend fun fetchLatestMihomoAsset(): Pair<String, String>? {
    return fetchLatestAsset(ReleaseAssetSpec(repo = "MetaCubeX/mihomo", assetPrefix = "mihomo-android-arm64-v8-v", assetSuffix = ".gz"))
  }

  private suspend fun fetchLatestMieruAsset(): Pair<String, String>? {
    return fetchLatestAsset(
      ReleaseAssetSpec(
        repo = "enfein/mieru",
        assetPrefix = "mieru_",
        assetSuffix = "_android_arm64.tar.gz",
        versionRegex = Regex("""^mieru_([0-9]+(?:\.[0-9]+){1,3})_android_arm64\.tar\.gz$""")
      )
    )
  }

  private suspend fun fetchLatestOperaProxyAsset(): Pair<String, String>? {
    return fetchLatestAsset(operaProxyReleaseSpec())
  }

  private suspend fun fetchLatestAsset(spec: ReleaseAssetSpec): Pair<String, String>? {
    val url = "https://api.github.com/repos/${spec.repo}/releases/latest"
    val req = okhttp3.Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .build()
    val response = executeGithubRequest(req) ?: return null
    response.use { resp ->
      if (resp.code != 200) return null
      val body = resp.body?.string() ?: return null
      val js = runCatching { org.json.JSONObject(body) }.getOrNull() ?: return null
      val tagName = js.optString("tag_name")
      val assets = js.optJSONArray("assets") ?: return null
      for (i in 0 until assets.length()) {
        val a = assets.optJSONObject(i) ?: continue
        val name = a.optString("name")
        if (releaseAssetMatches(name, spec)) {
          val dl = a.optString("browser_download_url").takeIf { it.isNotBlank() } ?: continue
          return Pair(normalizeAssetVersion(name, spec, tagName), dl)
        }
      }
      return null
    }
  }

  /**
   * Fetches ALL releases pages and returns a list of versions that have the expected zip asset.
   * GitHub API is paginated; we request 100 per page and keep going until an empty page.
   */
  private suspend fun fetchAllReleaseAssets(spec: ReleaseAssetSpec): List<ProgramReleaseUi> {
    val out = LinkedHashMap<String, ProgramReleaseUi>() // preserve order, unique by version
    var page = 1
    while (true) {
      val url = "https://api.github.com/repos/${spec.repo}/releases?per_page=100&page=${page}"
      val req = okhttp3.Request.Builder()
        .url(url)
        .header("User-Agent", "ZDT-D-Android")
        .build()

      val response = executeGithubRequest(req) ?: return out.values.toList()
      val body = response.use { resp ->
        if (resp.code != 200) return out.values.toList()
        resp.body?.string() ?: return out.values.toList()
      }
      val arr = runCatching { org.json.JSONArray(body) }.getOrNull() ?: break
      if (arr.length() == 0) break

      for (i in 0 until arr.length()) {
        val rel = arr.optJSONObject(i) ?: continue
        val publishedAt = rel.optString("published_at")
        val tagName = rel.optString("tag_name")
        val assets = rel.optJSONArray("assets") ?: continue
        var foundName: String? = null
        var foundUrl: String? = null
        for (j in 0 until assets.length()) {
          val a = assets.optJSONObject(j) ?: continue
          val name = a.optString("name")
          if (releaseAssetMatches(name, spec)) {
            val dl = a.optString("browser_download_url")
            if (dl.isNotBlank()) {
              foundName = name
              foundUrl = dl
              break
            }
          }
        }
        if (foundName != null && foundUrl != null) {
          val v = normalizeAssetVersion(foundName, spec, tagName)
          if (!out.containsKey(v)) {
            out[v] = ProgramReleaseUi(version = v, downloadUrl = foundUrl, publishedAt = publishedAt)
          }
        }
      }

      page += 1
    }
    return out.values.toList()
  }

  private fun parseVersionParts(v: String): List<Int>? {
    val s = v.trim().removePrefix("v").removePrefix("V")
    if (s.isBlank()) return null
    val parts = s.split('.')
    val nums = parts.mapNotNull { it.toIntOrNull() }
    if (nums.isEmpty() || nums.size != parts.size) return null
    // Pad to 4: X.Y.Z.W (W is sub-version)
    return (nums + listOf(0, 0, 0, 0)).take(4)
  }

  /** Returns -1 if a<b, 0 if equal, +1 if a>b. */
  private fun compareVersions(a: String, b: String): Int {
    val pa = parseVersionParts(a) ?: return 0
    val pb = parseVersionParts(b) ?: return 0
    for (i in 0 until 4) {
      val da = pa[i]
      val db = pb[i]
      if (da != db) return if (da < db) -1 else 1
    }
    return 0
  }

  private fun buildDowngradeWarning(program: String, targetVersion: String): String? {
    val min = when (program) {
      "zapret" -> "v71.4"
      "zapret2" -> "v0.8.6"
      else -> return null
    }
    return if (compareVersions(targetVersion, min) < 0) {
      str(R.string.mv_version_below_min_warning, min)
    } else null
  }

  private fun downloadToFileWithProgress(url: String, outFile: File, onProgress: (Int) -> Unit): Boolean {
    val req = okhttp3.Request.Builder()
      .url(url)
      .header("User-Agent", "ZDT-D-Android")
      .build()
    val response = executeGithubRequest(req) ?: return false
    response.use { resp ->
      if (!resp.isSuccessful) return false
      val body = resp.body ?: return false
      val total = body.contentLength().takeIf { it > 0L } ?: -1L
      outFile.outputStream().use { fos ->
        body.byteStream().use { ins ->
          val buf = ByteArray(64 * 1024)
          var read: Int
          var done = 0L
          var lastPct = -1
          while (true) {
            read = ins.read(buf)
            if (read <= 0) break
            fos.write(buf, 0, read)
            done += read.toLong()
            if (total > 0) {
              val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
              if (pct != lastPct) {
                lastPct = pct
                onProgress(pct)
              }
            }
          }
        }
      }
      onProgress(100)
      return outFile.exists() && outFile.length() > 0L
    }
  }

  private fun extractZipSingle(zipFile: File, match: (String) -> Boolean, outFile: File): Boolean {
    java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
      while (true) {
        val e = zis.nextEntry ?: break
        val name = e.name
        if (!e.isDirectory && match(name)) {
          outFile.parentFile?.mkdirs()
          outFile.outputStream().use { os ->
            zis.copyTo(os)
          }
          return outFile.exists() && outFile.length() > 0L
        }
      }
    }
    return false
  }

  /** Extracts all files under any path ending with [subDirSuffix] into [outDir]. */
  private fun extractZipTree(zipFile: File, subDirSuffix: String, outDir: File): Boolean {
    var extractedAny = false
    java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
      while (true) {
        val e = zis.nextEntry ?: break
        val name = e.name
        val idx = name.indexOf(subDirSuffix)
        if (idx < 0) continue
        val rel = name.substring(idx + subDirSuffix.length)
        if (rel.isBlank()) continue
        // ZipSlip protection
        // Normalize Windows-style separators just in case.
        val cleanRel = rel.replace('\\', '/').trimStart('/')
        if (cleanRel.contains("../")) continue
        val dst = File(outDir, cleanRel)
        if (e.isDirectory) {
          dst.mkdirs()
          continue
        }
        dst.parentFile?.mkdirs()
        dst.outputStream().use { os ->
          zis.copyTo(os)
        }
        extractedAny = true
      }
    }
    return extractedAny
  }

  private fun extractGzipSingle(gzFile: File, outFile: File): Boolean {
    outFile.parentFile?.mkdirs()
    GZIPInputStream(gzFile.inputStream().buffered()).use { gis ->
      outFile.outputStream().use { os ->
        gis.copyTo(os)
      }
    }
    return outFile.exists() && outFile.length() > 0L
  }

  private fun parseTarOctalSize(header: ByteArray): Long {
    val raw = String(header, 124, 12, StandardCharsets.US_ASCII).trim('\u0000', ' ', '\n')
    return raw.toLongOrNull(radix = 8) ?: 0L
  }

  private fun extractTarGzSingle(tarGzFile: File, match: (String) -> Boolean, outFile: File): Boolean {
    outFile.parentFile?.mkdirs()
    GZIPInputStream(tarGzFile.inputStream().buffered()).use { gis ->
      val header = ByteArray(512)
      while (true) {
        var read = 0
        while (read < header.size) {
          val n = gis.read(header, read, header.size - read)
          if (n <= 0) return false
          read += n
        }
        if (header.all { it.toInt() == 0 }) break

        val nameRaw = String(header, 0, 100, StandardCharsets.UTF_8).trim('\u0000')
        val prefixRaw = String(header, 345, 155, StandardCharsets.UTF_8).trim('\u0000')
        val name = if (prefixRaw.isNotBlank()) "${prefixRaw}/${nameRaw}" else nameRaw
        val size = parseTarOctalSize(header).coerceAtLeast(0L)
        val typeflag = header[156].toInt().toChar()
        val isFile = typeflag == '0' || typeflag == '\u0000'

        if (isFile && match(name)) {
          outFile.outputStream().use { os ->
            var remaining = size
            val buf = ByteArray(64 * 1024)
            while (remaining > 0) {
              val n = gis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
              if (n <= 0) break
              os.write(buf, 0, n)
              remaining -= n.toLong()
            }
          }
          return outFile.exists() && outFile.length() > 0L
        } else {
          var remaining = size
          val buf = ByteArray(64 * 1024)
          while (remaining > 0) {
            val n = gis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            remaining -= n.toLong()
          }
        }

        val padding = (512 - (size % 512)) % 512
        var skip = padding
        val skipBuf = ByteArray(512)
        while (skip > 0) {
          val n = gis.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skip).toInt())
          if (n <= 0) break
          skip -= n.toLong()
        }
      }
    }
    return false
  }


  private suspend fun installBinaryAtomically(src: File, dst: String): Boolean {
    val dstDir = dst.substringBeforeLast('/')
    val tmpPath = "${dst}.zdt-update.${System.nanoTime()}"
    val script = """
      set -e
      mkdir -p ${shQuote(dstDir)} 2>/dev/null || true
      tmp=${shQuote(tmpPath)}
      trap 'rm -f "${'$'}tmp" 2>/dev/null || true' EXIT HUP INT TERM
      cp -f ${shQuote(src.absolutePath)} "${'$'}tmp" 2>/dev/null || cat ${shQuote(src.absolutePath)} > "${'$'}tmp"
      test -s "${'$'}tmp"
      chmod 0755 "${'$'}tmp" 2>/dev/null || true
      mv -f "${'$'}tmp" ${shQuote(dst)}
      trap - EXIT HUP INT TERM
    """.trimIndent()
    return root.execRootSh(script).isSuccess
  }

  private suspend fun installZapretBinary(src: File): Boolean =
    installBinaryAtomically(src, "/data/adb/modules/ZDT-D/bin/nfqws")

  private suspend fun installMihomoBinary(src: File): Boolean =
    installBinaryAtomically(src, "/data/adb/modules/ZDT-D/bin/mihomo")

  private suspend fun installMieruBinary(src: File): Boolean =
    installBinaryAtomically(src, "/data/adb/modules/ZDT-D/bin/mieru")

  private suspend fun installOperaProxyBinary(src: File): Boolean =
    installBinaryAtomically(src, "/data/adb/modules/ZDT-D/bin/opera-proxy")

  private data class Zapret2InstallResult(
    val success: Boolean,
    val detail: String = "",
  )

  private suspend fun installZapret2(binSrc: File, luaSrcDir: File): Zapret2InstallResult {
    val moduleRoot = when {
      rootPathExists("/data/adb/modules/ZDT-D") -> "/data/adb/modules/ZDT-D"
      rootPathExists("/data/adb/modules_update/ZDT-D") -> "/data/adb/modules_update/ZDT-D"
      else -> return Zapret2InstallResult(false, "ZDT-D module directory was not found")
    }
    val dstBin = "${moduleRoot}/bin/nfqws2"
    val luaParent = "${moduleRoot}/strategic"
    val dstLua = "${luaParent}/lua"
    val nonce = System.nanoTime()
    val stagedBin = "${dstBin}.zdt-new.${nonce}"
    val backupBin = "${dstBin}.zdt-old.${nonce}"
    val stagedLua = "${luaParent}/.lua.zdt-new.${nonce}"
    val backupLua = "${luaParent}/.lua.zdt-old.${nonce}"
    val customLuaFiles = listOf("zapret-sni.lua", "zapret-wgobfs.lua")

    if (!binSrc.isFile || binSrc.length() <= 0L) {
      return Zapret2InstallResult(false, "Extracted nfqws2 binary is empty")
    }
    if (!File(luaSrcDir, "zapret-lib.lua").isFile || !File(luaSrcDir, "zapret-antidpi.lua").isFile) {
      return Zapret2InstallResult(false, "Required zapret2 Lua files are missing")
    }

    val preserveCustomLua = customLuaFiles.joinToString("\n") { name ->
      val src = "${dstLua}/${name}"
      val dst = "${stagedLua}/${name}"
      "if test -f ${shQuote(src)}; then cp -f ${shQuote(src)} ${shQuote(dst)} || { echo ${shQuote("Failed to preserve $name")} >&2; exit 1; }; fi"
    }

    val script = """
      set -e
      dst_bin=${shQuote(dstBin)}
      dst_lua=${shQuote(dstLua)}
      staged_bin=${shQuote(stagedBin)}
      backup_bin=${shQuote(backupBin)}
      staged_lua=${shQuote(stagedLua)}
      backup_lua=${shQuote(backupLua)}
      had_bin=0
      had_lua=0
      mutated=0

      cleanup_stage() {
        rm -f "${'$'}staged_bin" "${'$'}backup_bin" 2>/dev/null || true
        rm -rf "${'$'}staged_lua" "${'$'}backup_lua" 2>/dev/null || true
      }

      rollback() {
        if test "${'$'}mutated" != 1; then return; fi
        echo "nfqws2 update: rolling back previous files" >&2
        rm -f "${'$'}dst_bin" 2>/dev/null || true
        rm -rf "${'$'}dst_lua" 2>/dev/null || true
        if test "${'$'}had_bin" = 1 && test -s "${'$'}backup_bin"; then
          cp -f "${'$'}backup_bin" "${'$'}dst_bin" 2>/dev/null || cat "${'$'}backup_bin" > "${'$'}dst_bin"
          chmod 0755 "${'$'}dst_bin" 2>/dev/null || true
        fi
        if test "${'$'}had_lua" = 1 && test -d "${'$'}backup_lua"; then
          mkdir -p "${'$'}dst_lua"
          cp -r "${'$'}backup_lua"/. "${'$'}dst_lua"/ 2>/dev/null || true
          find "${'$'}dst_lua" -type f -name '*.lua' -exec chmod 0644 {} \; 2>/dev/null || true
        fi
      }

      fail_install() {
        echo "nfqws2 update failed: ${'$'}1" >&2
        rollback
        cleanup_stage
        exit 1
      }

      mkdir -p ${shQuote(moduleRoot + "/bin")} ${shQuote(luaParent)}
      cleanup_stage

      echo "nfqws2 update: staging binary"
      if ! cp -f ${shQuote(binSrc.absolutePath)} "${'$'}staged_bin" 2>/dev/null; then
        cat ${shQuote(binSrc.absolutePath)} > "${'$'}staged_bin" || fail_install "unable to stage nfqws2 binary"
      fi
      test -s "${'$'}staged_bin" || fail_install "staged nfqws2 binary is empty"
      chmod 0755 "${'$'}staged_bin" || fail_install "unable to mark nfqws2 executable"

      echo "nfqws2 update: staging upstream Lua files"
      mkdir -p "${'$'}staged_lua" || fail_install "unable to create Lua staging directory"
      cp -r ${shQuote(luaSrcDir.absolutePath)}/. "${'$'}staged_lua"/ || fail_install "unable to stage zapret2 Lua files"
      $preserveCustomLua
      test -s "${'$'}staged_lua/zapret-lib.lua" || fail_install "zapret-lib.lua is missing after staging"
      test -s "${'$'}staged_lua/zapret-antidpi.lua" || fail_install "zapret-antidpi.lua is missing after staging"
      find "${'$'}staged_lua" -type f -name '*.lua' -exec chmod 0644 {} \; 2>/dev/null || true
      find "${'$'}staged_lua" -type d -exec chmod 0755 {} \; 2>/dev/null || true

      echo "nfqws2 update: creating rollback copy"
      if test -e "${'$'}dst_bin"; then
        cp -f "${'$'}dst_bin" "${'$'}backup_bin" 2>/dev/null || cat "${'$'}dst_bin" > "${'$'}backup_bin" || fail_install "unable to back up current nfqws2 binary"
        test -s "${'$'}backup_bin" || fail_install "nfqws2 binary backup is empty"
        had_bin=1
      fi
      if test -d "${'$'}dst_lua"; then
        mkdir -p "${'$'}backup_lua" || fail_install "unable to create Lua backup directory"
        cp -r "${'$'}dst_lua"/. "${'$'}backup_lua"/ || fail_install "unable to back up current Lua files"
        had_lua=1
      fi

      mutated=1
      echo "nfqws2 update: installing binary"
      mv -f "${'$'}staged_bin" "${'$'}dst_bin" || fail_install "unable to replace nfqws2 binary"
      chmod 0755 "${'$'}dst_bin" || fail_install "unable to set nfqws2 permissions"
      test -x "${'$'}dst_bin" || fail_install "installed nfqws2 is not executable"
      test -s "${'$'}dst_bin" || fail_install "installed nfqws2 is empty"

      echo "nfqws2 update: installing Lua files"
      rm -rf "${'$'}dst_lua" || fail_install "unable to replace Lua directory"
      mkdir -p "${'$'}dst_lua" || fail_install "unable to create Lua directory"
      cp -r "${'$'}staged_lua"/. "${'$'}dst_lua"/ || fail_install "unable to install zapret2 Lua files"
      find "${'$'}dst_lua" -type f -name '*.lua' -exec chmod 0644 {} \; 2>/dev/null || true
      find "${'$'}dst_lua" -type d -exec chmod 0755 {} \; 2>/dev/null || true
      test -s "${'$'}dst_lua/zapret-lib.lua" || fail_install "installed zapret-lib.lua is missing"
      test -s "${'$'}dst_lua/zapret-antidpi.lua" || fail_install "installed zapret-antidpi.lua is missing"

      for custom_lua in zapret-sni.lua zapret-wgobfs.lua; do
        if test -f "${'$'}backup_lua/${'$'}custom_lua" && ! test -s "${'$'}dst_lua/${'$'}custom_lua"; then
          fail_install "custom ${'$'}custom_lua was not preserved"
        fi
      done

      mutated=0
      cleanup_stage
      echo "nfqws2 update: installation completed"
    """.trimIndent()

    val result = root.execRootSh(script)
    val detail = (result.err + result.out)
      .map { it.trim() }
      .filter { it.isNotBlank() }
      .takeLast(12)
      .joinToString("\n")
      .take(1200)
    if (!result.isSuccess) {
      android.util.Log.e(
        "ZDTD-Updates",
        "nfqws2 install failed (code=${result.code}, root=$moduleRoot): ${detail.ifBlank { "no shell output" }}",
      )
    }
    return Zapret2InstallResult(result.isSuccess, detail)
  }


  override fun openModuleInstaller() {
    _setup.update { st ->
      st.copy(
        step = SetupStep.INSTALL,
        installing = false,
        installLog = "",
        installProgressPercent = 0,
        installProgressLabel = "",
        installOk = false,
        installError = null,
        showZygiskInstallRecoveryDialog = false,
        showMetamoduleInstallBlockedDialog = false,
        manualZipSaved = false,
        manualZipPath = "",
        showUpdatePrompt = false,
        updatePromptMandatory = false,
        updatePromptTitle = "",
        updatePromptText = "",
        moduleReinstallRequired = false,
        explicitReinstallRequested = true,
      )
    }
  }

  override fun showUpdatePrompt() {
    _setup.update { st ->
      if (!st.buildUpdateAvailable) st else st.copy(showUpdatePrompt = true)
    }
  }

  override fun dismissUpdatePrompt() {
    _setup.update { st ->
      st.copy(
        showUpdatePrompt = false,
        updatePromptMandatory = false,
        updatePromptAutoExpand = false,
      )
    }
  }

  private suspend fun installViaMagisk(): Pair<Boolean, String> {
    val (stagedOk, stageLog) = stageModuleZipToTmp(normalizeForStrictZipInstaller = false)
    if (!stagedOk) return false to stageLog

    return runRootManagerInstallWithModuleProgress(
      installerLabel = "Magisk",
      installCommand = "magisk --install-module /data/local/tmp/zdt_module.zip",
      stageLog = stageLog,
    )
  }

  private suspend fun installViaKsu(): Pair<Boolean, String> {
    val (stagedOk, stageLog) = stageModuleZipToTmp(normalizeForStrictZipInstaller = true)
    if (!stagedOk) return false to stageLog

    val ksu = runCatching { root.ksuPath() }.getOrNull() ?: "ksud"
    return runRootManagerInstallWithModuleProgress(
      installerLabel = str(R.string.mv_auto_013),
      installCommand = "${shQuote(ksu)} module install /data/local/tmp/zdt_module.zip",
      stageLog = stageLog,
    )
  }

  private suspend fun installViaApatch(): Pair<Boolean, String> {
    val (stagedOk, stageLog) = stageModuleZipToTmp(normalizeForStrictZipInstaller = true)
    if (!stagedOk) return false to stageLog

    val apd = runCatching { root.apatchPath() }.getOrNull() ?: "apd"
    return runRootManagerInstallWithModuleProgress(
      installerLabel = "APatch",
      installCommand = "${shQuote(apd)} module install /data/local/tmp/zdt_module.zip",
      stageLog = stageLog,
    )
  }

  private suspend fun runRootManagerInstallWithModuleProgress(
    installerLabel: String,
    installCommand: String,
    stageLog: String,
  ): Pair<Boolean, String> {
    val progressDir = File(ctx.applicationInfo.dataDir, "install_status")
    runCatching { progressDir.mkdirs() }
    val progressFile = File(progressDir, "progress.properties").absolutePath
    val progressLog = File(progressDir, "progress.log").absolutePath
    val installLog = File(progressDir, "install.log").absolutePath
    val resultFile = File(progressDir, "result.properties").absolutePath
    val runnerPath = "/data/local/tmp/zdt_module_install_runner.sh"
    val installLabel = str(R.string.setup_install_progress_installing_fmt, installerLabel)
    updateInstallProgress(62, installLabel)

    val cleanupScript = """
      mkdir -p ${shQuote(progressDir.absolutePath)} 2>/dev/null || true
      rm -f ${shQuote(progressFile)} ${shQuote(progressLog)} ${shQuote(installLog)} ${shQuote(resultFile)} ${shQuote(runnerPath)} ${shQuote(progressFile + ".tmp")}.* 2>/dev/null || true
      chmod 0771 ${shQuote(progressDir.absolutePath)} 2>/dev/null || true
    """.trimIndent()
    root.execRootSh(cleanupScript)

    val runnerScript = """
      #!/system/bin/sh
      export ZDTD_INSTALL_STATUS_DIR=${shQuote(progressDir.absolutePath)}
      export ZDTD_INSTALL_PROGRESS_FILE=${shQuote(progressFile)}
      export ZDTD_INSTALL_PROGRESS_LOG=${shQuote(progressLog)}
      mkdir -p ${shQuote(progressDir.absolutePath)} 2>/dev/null || true
      rm -f ${shQuote(resultFile)} 2>/dev/null || true
      {
        echo "runner_start=$(date +%s 2>/dev/null || echo 0)"
        echo "installer=${installerLabel}"
      } > ${shQuote(installLog)} 2>/dev/null || true
      chmod 0644 ${shQuote(installLog)} 2>/dev/null || true
      (${installCommand}) >> ${shQuote(installLog)} 2>&1
      rc=$?
      {
        echo "rc=${'$'}rc"
        echo "time=$(date +%s 2>/dev/null || echo 0)"
      } > ${shQuote(resultFile)} 2>/dev/null || true
      chmod 0644 ${shQuote(resultFile)} 2>/dev/null || true
      exit 0
    """.trimIndent()

    val runnerB64 = Base64.encodeToString(runnerScript.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val startScript = """
      set -e
      mkdir -p /data/local/tmp 2>/dev/null || true
      echo ${shQuote(runnerB64)} | (base64 -d 2>/dev/null || /system/bin/toybox base64 -d 2>/dev/null) > ${shQuote(runnerPath)}
      chmod 0700 ${shQuote(runnerPath)}
      sh ${shQuote(runnerPath)} >/dev/null 2>&1 &
      echo "started"
    """.trimIndent()

    val start = root.execRootSh(startScript)
    val startOut = (start.out + start.err).joinToString("\n").trim()
    if (!start.isSuccess) {
      return false to listOf(stageLog, startOut.ifBlank { "failed to start module installer runner" }).filter { it.isNotBlank() }.joinToString("\n")
    }

    var lastPercent = 62
    var rc: Int? = null
    val deadline = System.currentTimeMillis() + 10L * 60L * 1000L
    while (currentCoroutineContext().isActive && rc == null) {
      val text = readInstallProgressText(progressLog, progressFile)
      val percent = parseInstallProgressPercent(text)
      if (percent != null && percent > lastPercent) {
        val next = percent.coerceIn(63, 98)
        if (next > lastPercent) {
          lastPercent = next
          updateInstallProgress(next, installLabel)
        }
      }

      val resultText = readInstallStatusFile(resultFile)
      rc = parseInstallResultCode(resultText)
      if (rc != null) break

      if (System.currentTimeMillis() > deadline) {
        val logText = root.readLogTail(installLog, 400)
        return false to listOf(stageLog, "installer timeout", startOut, logText).filter { it.isNotBlank() }.joinToString("\n")
      }
      delay(450)
    }

    val installOut = root.readLogTail(installLog, 1200)
    root.execRootSh("rm -f ${shQuote(runnerPath)} ${shQuote(progressFile + ".tmp")}.* 2>/dev/null || true")
    val ok = rc == 0
    val finalLog = listOf(stageLog, startOut, installOut).filter { it.isNotBlank() }.joinToString("\n").trim()
    return ok to finalLog
  }

  private fun readInstallProgressText(progressLog: String, progressFile: String): String {
    val logText = runCatching { root.readLogTail(progressLog, 80) }.getOrDefault("")
    if (logText.isNotBlank()) return logText

    val propsText = runCatching { root.readLogTail(progressFile, 20) }.getOrDefault("")
    if (propsText.isNotBlank()) return propsText

    return runCatching {
      val f = File(progressFile)
      if (f.isFile && f.canRead()) f.readText() else ""
    }.getOrDefault("")
  }

  private fun readInstallStatusFile(resultFile: String): String {
    return runCatching { root.readLogTail(resultFile, 20) }.getOrDefault("")
  }

  private fun parseInstallResultCode(text: String): Int? {
    return text.lineSequence()
      .mapNotNull { line ->
        val trimmed = line.trim()
        if (!trimmed.startsWith("rc=")) return@mapNotNull null
        trimmed.removePrefix("rc=").trim().toIntOrNull()
      }
      .lastOrNull()
  }

  private fun parseInstallProgressPercent(text: String): Int? {
    return text.lineSequence()
      .mapNotNull { line ->
        val trimmed = line.trim()
        when {
          trimmed.startsWith("percent=") -> trimmed.removePrefix("percent=").trim().toIntOrNull()
          trimmed.startsWith("ZDTD_PROGRESS:") -> trimmed.removePrefix("ZDTD_PROGRESS:").substringBefore(':').trim().toIntOrNull()
          else -> null
        }
      }
      .lastOrNull()
  }

  private suspend fun exportModuleZipToSdcard(): Triple<Boolean, String, String> {
    if (isOnlineModuleDistribution()) {
      return Triple(false, "manual module export is disabled for the online distribution\n${moduleDistributionDiagnosticLine()}", "")
    }
    val (cacheZip, copyError) = acquireModuleZipToCache()
    if (copyError != null || cacheZip == null) {
      return Triple(false, copyError ?: "module archive acquisition failed without details", "")
    }
    val verify = verifyModuleZip(cacheZip)
    if (!verify.ok) return Triple(false, verify.message, "")

    val normalizeLog = runCatching { clearFakeEncryptedCentralDirectoryFlagsInPlace(cacheZip) }.getOrElse {
      return Triple(false, str(R.string.module_zip_patch_failed, it.message ?: it.toString()), "")
    }

    val src = cacheZip.absolutePath
    val dst = "/sdcard/ZDT-D.zip"
    val copyRes = root.execRoot("sh -c 'cp ${shQuote(src)} ${shQuote(dst)} && chmod 644 ${shQuote(dst)}'")
    val out = (copyRes.out + copyRes.err).joinToString("\n").trim()
    if (!copyRes.isSuccess) return Triple(false, out, dst)

    val msg = buildString {
      append(str(R.string.mv_auto_068)).append(dst).append("\n\n")
      append(str(R.string.mv_auto_069))
    }
    return Triple(true, listOf(verify.message, normalizeLog, out, msg).filter { it.isNotBlank() }.joinToString("\n"), dst)
  }

  private suspend fun stageModuleZipToTmp(
    normalizeForStrictZipInstaller: Boolean = false,
  ): Pair<Boolean, String> {
    updateInstallProgress(
      22,
      if (isOnlineModuleDistribution()) {
        str(R.string.prog_update_status_downloading_pct_fmt, 0)
      } else {
        str(R.string.setup_install_progress_copying)
      },
    )
    // Copy assets/zdt_module.zip to cache, verify the protected archive,
    // optionally normalize the same temporary copy for strict ZIP parsers,
    // then stage it for the selected root manager.
    val (cacheZip, copyError) = acquireModuleZipToCache()
    if (copyError != null || cacheZip == null) return false to (copyError ?: "module archive acquisition failed without details")

    val verify = verifyModuleZip(cacheZip)
    if (!verify.ok) return false to verify.message

    val normalizeLog = if (normalizeForStrictZipInstaller) {
      runCatching { clearFakeEncryptedCentralDirectoryFlagsInPlace(cacheZip) }.getOrElse {
        return false to str(R.string.module_zip_patch_failed, it.message ?: it.toString())
      }
    } else {
      str(R.string.module_zip_patch_protection_kept_magisk)
    }

    val src = cacheZip.absolutePath
    updateInstallProgress(42, str(R.string.setup_install_progress_copying))
    val copyRes = root.execRoot("sh -c 'cp ${shQuote(src)} /data/local/tmp/zdt_module.zip && chmod 644 /data/local/tmp/zdt_module.zip'")
    val out1 = (copyRes.out + copyRes.err).joinToString("\n")
    val log = listOf(verify.message, normalizeLog, out1.trim()).filter { it.isNotBlank() }.joinToString("\n")
    return copyRes.isSuccess to log
  }

  private suspend fun installManually(): Pair<Boolean, String> {
    val unpackDir = File(ctx.cacheDir, "module_unpack")
    runCatching { unpackDir.deleteRecursively() }
    unpackDir.mkdirs()

    val (cacheZip, copyError) = acquireModuleZipToCache()
    if (copyError != null || cacheZip == null) return false to (copyError ?: "module archive acquisition failed without details")
    val verify = verifyModuleZip(cacheZip)
    if (!verify.ok) return false to verify.message

    val extractLog = StringBuilder()
    extractLog.append(verify.message).append("\n")
    val extractedOk = runCatching {
      extractZipFile(cacheZip, unpackDir, extractLog)
    }.getOrElse {
      return false to "extract failed: ${it.message ?: it}"
    }
    if (!extractedOk) return false to extractLog.toString()

    val src = unpackDir.absolutePath
    val id = "ZDT-D"

    // Delete existing module dirs (manual install replaces). If old version exists, user is warned in UI.
    val cmd = buildString {
      append("set -e; ")
      append("rm -rf /data/adb/modules_update/")
      append(id)
      append("; rm -rf /data/adb/modules/")
      append(id)
      append("; ")
      append("mkdir -p /data/adb/modules_update/")
      append(id)
      append("; ")
      append("cp -R ")
      append(shQuote(src))
      append("/. /data/adb/modules_update/")
      append(id)
      append("/; ")

      // Permissions: dirs 755, files 644.
      append("find /data/adb/modules_update/")
      append(id)
      append(" -type d -exec chmod 755 {} +; ")
      append("find /data/adb/modules_update/")
      append(id)
      append(" -type f -exec chmod 644 {} +; ")

      // Executables.
      append("if [ -f /data/adb/modules_update/")
      append(id)
      append("/service.sh ]; then chmod 755 /data/adb/modules_update/")
      append(id)
      append("/service.sh; fi; ")

      append("for f in post-fs-data.sh uninstall.sh customize.sh; do ")
      append("if [ -f /data/adb/modules_update/")
      append(id)
      // NOTE: we want a shell variable ($f) here; escape Kotlin string templates.
      append("/${'$'}f ]; then chmod 755 /data/adb/modules_update/")
      append(id)
      append("/${'$'}f; fi; ")
      append("done; ")

      append("if [ -d /data/adb/modules_update/")
      append(id)
      append("/bin ]; then chmod 755 /data/adb/modules_update/")
      append(id)
      append("/bin; chmod 755 /data/adb/modules_update/")
      append(id)
      append("/bin/* 2>/dev/null || true; fi; ")

      // Create marker in /data/adb/modules/<id>: module.prop + update
      append("mkdir -p /data/adb/modules/")
      append(id)
      append("; ")
      append("cp /data/adb/modules_update/")
      append(id)
      append("/module.prop /data/adb/modules/")
      append(id)
      append("/module.prop; ")
      append("touch /data/adb/modules/")
      append(id)
      append("/update; ")
      append("rm -f /data/adb/modules/")
      append(id)
      append("/disable /data/adb/modules/")
      append(id)
      append("/remove; ")
    }

    val r = root.execRoot("sh -c ${shQuote(cmd)}")
    val out = (extractLog.toString() + "\n" + (r.out + r.err).joinToString("\n")).trim()
    return r.isSuccess to out
  }


  // ----- Backup helpers -----

  private fun showBackupProgress(title: String, text: String, percent: Int) {
    _backup.update { st ->
      st.copy(
        progressVisible = true,
        progressTitle = title,
        progressText = text,
        progressPercent = percent.coerceIn(0, 100),
        progressFinished = false,
        progressError = null,
        forceRestoreAvailable = false,
        forceRestoreName = null,
      )
    }
  }

  private fun finishBackupProgress(
    text: String? = null,
    percent: Int = 100,
    error: String? = null,
    forceRestoreName: String? = null,
    forceRestoreAvailable: Boolean = false,
  ) {
    _backup.update { st ->
      st.copy(
        progressVisible = true,
        progressText = text ?: st.progressText,
        progressPercent = percent.coerceIn(0, 100),
        progressFinished = true,
        progressError = error,
        forceRestoreAvailable = forceRestoreAvailable,
        forceRestoreName = forceRestoreName,
      )
    }
  }

  private fun parseBackupCreatedAtText(name: String): String {
    val m = Regex("(\\d{4}-\\d{2}-\\d{2})_(\\d{2}-\\d{2}-\\d{2})").find(name)
    if (m != null) {
      val date = m.groupValues.getOrNull(1).orEmpty()
      val time = m.groupValues.getOrNull(2).orEmpty().replace('-', ':')
      if (date.isNotBlank() && time.isNotBlank()) return "$date $time"
    }
    return ""
  }

  private fun buildBackupManifest(createdAt: String, dirsFull: List<String>): String {
    val folders = JSONArray()
    dirsFull
      .map { it.substringAfterLast('/').trim() }
      .filter { it.isNotBlank() }
      .distinct()
      .sorted()
      .forEach { folders.put(it) }

    val obj = JSONObject()
      .put("magic", "ZDTD_BACKUP_V1")
      .put("format", 1)
      .put("module_id", "ZDT-D")
      .put("created_at", createdAt)
      .put("app_version", BuildConfig.VERSION_NAME)
      .put("app_version_code", readInstalledModuleVersionCode() ?: readBundledModuleVersionCode() ?: BuildConfig.VERSION_CODE)
      .put("folders", folders)

    return obj.toString(2)
  }

  private data class BackupValidation(val ok: Boolean, val error: String? = null, val versionMismatch: Boolean = false)

  private data class BackupArchiveReadResult(
    val entries: List<String>,
    val manifestText: String?,
  )

  private fun readBackupArchiveForValidation(path: String): BackupArchiveReadResult? {
    var tmpFile: File? = null
    val source = File(path)
    val readableFile = if (source.exists() && source.canRead()) {
      source
    } else {
      val tmp = File(ctx.cacheDir, "zdtb_validate_${System.currentTimeMillis()}_${Random.nextInt(10000)}.zdtb")
      val r = root.execRootSh(
        "rm -f ${shQuote(tmp.absolutePath)} 2>/dev/null || true; " +
          "(cp -f ${shQuote(path)} ${shQuote(tmp.absolutePath)} 2>/dev/null || cat ${shQuote(path)} > ${shQuote(tmp.absolutePath)}) && " +
          "chmod 0644 ${shQuote(tmp.absolutePath)} 2>/dev/null || true"
      )
      if (!r.isSuccess || !tmp.exists() || tmp.length() <= 0L) {
        runCatching { tmp.delete() }
        null
      } else {
        tmpFile = tmp
        tmp
      }
    }

    if (readableFile == null) return null
    return try {
      parseBackupTarGzForValidation(readableFile)
    } catch (_: Throwable) {
      null
    } finally {
      tmpFile?.let { runCatching { it.delete() } }
    }
  }

  private fun parseBackupTarGzForValidation(file: File): BackupArchiveReadResult {
    val entries = mutableListOf<String>()
    var manifestText: String? = null

    GZIPInputStream(file.inputStream().buffered()).use { input ->
      var pendingLongName: String? = null
      while (true) {
        val header = ByteArray(512)
        val headerRead = readFullyOrEof(input, header)
        if (headerRead == 0) break
        if (headerRead < 512) break
        if (header.all { it == 0.toByte() }) break

        val size = parseTarOctal(header, 124, 12)
        val typeFlag = header[156].toInt().toChar()
        var name = pendingLongName ?: tarHeaderName(header)
        pendingLongName = null

        if (typeFlag == 'L') {
          val longNameBytes = if (size in 1L..8192L) readExactBytes(input, size.toInt()) else ByteArray(0)
          if (size > 8192) skipFully(input, size)
          skipTarPadding(input, size)
          pendingLongName = cleanTarString(longNameBytes)
          continue
        }

        if (name.isNotBlank() && entries.size < 5000) entries.add(name)

        if (manifestText == null && name.endsWith("zdt_backup_manifest.json") && size in 1L..1_048_576L) {
          val data = readExactBytes(input, size.toInt())
          manifestText = String(data, StandardCharsets.UTF_8)
          skipTarPadding(input, size)
        } else {
          skipTarEntry(input, size)
        }
      }
    }

    return BackupArchiveReadResult(entries = entries, manifestText = manifestText)
  }

  private fun readFullyOrEof(input: InputStream, buffer: ByteArray): Int {
    var off = 0
    while (off < buffer.size) {
      val n = input.read(buffer, off, buffer.size - off)
      if (n < 0) return off
      off += n
    }
    return off
  }

  private fun readExactBytes(input: InputStream, count: Int): ByteArray {
    val out = ByteArray(count)
    var off = 0
    while (off < count) {
      val n = input.read(out, off, count - off)
      if (n < 0) break
      off += n
    }
    return if (off == count) out else out.copyOf(off)
  }

  private fun skipTarEntry(input: InputStream, size: Long) {
    skipFully(input, size)
    skipTarPadding(input, size)
  }

  private fun skipTarPadding(input: InputStream, size: Long) {
    val padding = (512L - (size % 512L)) % 512L
    if (padding > 0) skipFully(input, padding)
  }

  private fun skipFully(input: InputStream, bytes: Long) {
    var left = bytes
    val scratch = ByteArray(8192)
    while (left > 0) {
      val toRead = minOf(scratch.size.toLong(), left).toInt()
      val n = input.read(scratch, 0, toRead)
      if (n < 0) break
      left -= n.toLong()
    }
  }

  private fun parseTarOctal(header: ByteArray, offset: Int, length: Int): Long {
    val raw = String(header, offset, length, StandardCharsets.US_ASCII)
      .trim('\u0000', ' ', '\n', '\r', '\t')
    return raw.takeIf { it.isNotBlank() }?.toLongOrNull(8) ?: 0L
  }

  private fun tarHeaderName(header: ByteArray): String {
    val name = cleanTarString(header.copyOfRange(0, 100))
    val prefix = cleanTarString(header.copyOfRange(345, 500))
    return when {
      prefix.isBlank() -> name
      name.isBlank() -> prefix
      else -> "$prefix/$name"
    }
  }

  private fun cleanTarString(bytes: ByteArray): String {
    val end = bytes.indexOfFirst { it == 0.toByte() }.let { if (it >= 0) it else bytes.size }
    return String(bytes, 0, end, StandardCharsets.UTF_8).trim('\u0000', ' ', '\n', '\r', '\t')
  }

  private fun sanitizeManifestJson(raw: String): String {
    val trimmed = raw.trim('\uFEFF', '\u0000', ' ', '\n', '\r', '\t')
    val start = trimmed.indexOf('{')
    val end = trimmed.lastIndexOf('}')
    return if (start >= 0 && end > start) trimmed.substring(start, end + 1) else trimmed
  }

  private suspend fun validateBackupFile(path: String, ignoreVersionCode: Boolean = false): BackupValidation {
    val appRead = readBackupArchiveForValidation(path)

    val entries = if (appRead?.entries?.isNotEmpty() == true) {
      appRead.entries
    } else {
      // Fallback only for archive listing. Manifest reading below still prefers app-side parsing.
      val rList = root.execRootSh("tar -tzf ${shQuote(path)} 2>/dev/null || true")
      rList.out
        .joinToString("\n")
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(5000)
        .toList()
    }

    if (entries.isEmpty()) {
      return BackupValidation(false, str(R.string.mv_auto_070))
    }

    val bad = entries.firstOrNull { e ->
      e.startsWith("/") || e.startsWith("\\") ||
        e.contains("../") || e.contains("..\\") ||
        e.contains("/..") || e.contains("\\..")
    }
    if (bad != null) {
      return BackupValidation(false, str(R.string.mv_backup_suspicious_path, bad))
    }

    val manifestInTar = entries.firstOrNull { it.endsWith("zdt_backup_manifest.json") }
    if (manifestInTar == null) {
      return BackupValidation(false, str(R.string.mv_auto_071))
    }

    var manifestText = appRead?.manifestText?.let { sanitizeManifestJson(it) }.orEmpty()

    if (manifestText.isBlank()) {
      // Last-resort compatibility fallback for unusual archives/devices where app-side parsing failed.
      fun normalizeTarPath(p: String): String {
        var s = p.trim()
        while (s.startsWith("./")) s = s.removePrefix("./")
        while (s.startsWith("/")) s = s.removePrefix("/")
        return s
      }

      val manifestNorm = normalizeTarPath(manifestInTar)
      val candidates = listOf(
        manifestInTar,
        manifestNorm,
        "./$manifestNorm",
        "zdt_backup_manifest.json",
        "./zdt_backup_manifest.json"
      ).distinct()

      val rStdout = root.execRootSh(
        "(" + candidates.joinToString(" || ") { cand ->
          "tar -xOzf ${shQuote(path)} ${shQuote(cand)} 2>/dev/null"
        } + " || true)"
      )
      manifestText = sanitizeManifestJson(rStdout.out.joinToString("\n"))

      if (manifestText.isBlank()) {
        val tmpDir = "/data/local/tmp/zdtb_chk_${System.currentTimeMillis()}"
        root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true; mkdir -p ${shQuote(tmpDir)}")

        for (cand in candidates) {
          root.execRootSh("cd ${shQuote(tmpDir)} && tar -xzf ${shQuote(path)} ${shQuote(cand)} 2>/dev/null || true")
        }

        val rFind = root.execRootSh(
          "find ${shQuote(tmpDir)} -maxdepth 10 -name zdt_backup_manifest.json -type f -print -quit 2>/dev/null || true"
        )
        val found = rFind.out.joinToString("\n").trim()
        if (found.isBlank()) {
          root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
          return BackupValidation(false, str(R.string.mv_auto_071))
        }

        val rSizeOk = root.execRootSh("test -s ${shQuote(found)}")
        if (!rSizeOk.isSuccess) {
          root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
          return BackupValidation(false, str(R.string.mv_auto_072))
        }

        val rCat = root.execRootSh("cat ${shQuote(found)} 2>/dev/null || true")
        manifestText = sanitizeManifestJson(rCat.out.joinToString("\n"))
        root.execRootSh("rm -rf ${shQuote(tmpDir)} 2>/dev/null || true")
      }
    }

    if (manifestText.isBlank()) return BackupValidation(false, str(R.string.mv_auto_072))
    val magic = runCatching { JSONObject(manifestText).optString("magic", "") }.getOrDefault("")
    if (magic != "ZDTD_BACKUP_V1") {
      return BackupValidation(false, str(R.string.mv_auto_073))
    }

    val manifestObj = runCatching { JSONObject(manifestText) }.getOrNull()
      ?: return BackupValidation(false, str(R.string.mv_auto_073))
    val backupVersionCode = when {
      manifestObj.has("app_version_code") -> manifestObj.optInt("app_version_code", -1)
      else -> -1
    }
    // Current module/app versionCode used for backup compatibility checks.
    // Use installed module versionCode if available, otherwise fall back to bundled/build version.
    val currentVersionCode = readInstalledModuleVersionCode() ?: readBundledModuleVersionCode() ?: BuildConfig.VERSION_CODE
    val minSupportedBackupVersionCode = 29000

    // Block restore when the currently installed module/app is below the minimum supported architecture.
    // Requirement: versions below 29000 are not supported for restore in either direction.
    if (currentVersionCode in 1 until minSupportedBackupVersionCode) {
      return BackupValidation(
        ok = false,
        error = str(
          R.string.mv_restore_min_supported_current_version,
          currentVersionCode.toString(),
          minSupportedBackupVersionCode.toString()
        ),
        versionMismatch = false,
      )
    }
    if (backupVersionCode in 1 until minSupportedBackupVersionCode) {
      return BackupValidation(
        ok = false,
        error = str(
          R.string.mv_backup_min_supported_version,
          backupVersionCode.toString(),
          minSupportedBackupVersionCode.toString()
        ),
        versionMismatch = false,
      )
    }
    // Version mismatch: allow "Restore anyway" (ignoreVersionCode=true) for any mismatch direction
    // as long as both versions are within supported architecture range.
    if (!ignoreVersionCode && (backupVersionCode <= 0 || backupVersionCode != currentVersionCode)) {
      return BackupValidation(
        ok = false,
        error = str(
          R.string.mv_backup_version_mismatch,
          if (backupVersionCode > 0) backupVersionCode.toString() else "?",
          currentVersionCode.toString()
        ),
        versionMismatch = true,
      )
    }

    return BackupValidation(true, null)
  }

private fun shQuote(s: String): String {
    return "'" + s.replace("'", "'\\''") + "'"
  }

  private data class ModuleZipVerification(val ok: Boolean, val message: String)

  private data class ModuleDistributionSnapshot(
    val buildMode: String,
    val manifestMode: String,
    val buildUsesOnlineModule: Boolean,
  ) {
    val usesOnlineModule: Boolean
      get() = buildUsesOnlineModule || buildMode == "online" || manifestMode == "online"
  }

  @Suppress("DEPRECATION")
  private fun moduleDistributionSnapshot(): ModuleDistributionSnapshot {
    val buildMode = BuildConfig.DISTRIBUTION_MODE.trim().lowercase(Locale.US)
    val manifestMode = runCatching {
      ctx.packageManager
        .getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
        .metaData
        ?.getString(APP_DISTRIBUTION_META_DATA)
        .orEmpty()
        .trim()
        .lowercase(Locale.US)
    }.getOrDefault("")
    return ModuleDistributionSnapshot(
      buildMode = buildMode,
      manifestMode = manifestMode,
      buildUsesOnlineModule = BuildConfig.USES_ONLINE_MODULE,
    )
  }

  private fun isOnlineModuleDistribution(): Boolean {
    val snapshot = moduleDistributionSnapshot()
    if (snapshot.manifestMode.isNotBlank() && snapshot.manifestMode != snapshot.buildMode) {
      log(
        "WARN",
        "APK distribution mismatch: build=${snapshot.buildMode} manifest=${snapshot.manifestMode} " +
          "usesOnline=${snapshot.buildUsesOnlineModule}",
      )
    }
    if (snapshot.buildUsesOnlineModule != (snapshot.buildMode == "online")) {
      log(
        "WARN",
        "BuildConfig online-module mismatch: distribution=${snapshot.buildMode} " +
          "usesOnline=${snapshot.buildUsesOnlineModule}",
      )
    }
    return snapshot.usesOnlineModule
  }

  private fun moduleDistributionDiagnosticLine(snapshot: ModuleDistributionSnapshot = moduleDistributionSnapshot()): String =
    "distribution build=${snapshot.buildMode.ifBlank { "?" }} " +
      "manifest=${snapshot.manifestMode.ifBlank { "?" }} " +
      "usesOnline=${snapshot.buildUsesOnlineModule} effectiveOnline=${snapshot.usesOnlineModule}"

  private fun onlineModuleFailure(
    detail: String,
    snapshot: ModuleDistributionSnapshot = moduleDistributionSnapshot(),
  ): Pair<File?, String?> {
    val technical = buildString {
      append(ONLINE_MODULE_DOWNLOAD_FAILED_MARKER)
      append('\n')
      append("Online module acquisition failed: ")
      append(detail.ifBlank { "unknown error" })
      append('\n')
      append(moduleDistributionDiagnosticLine(snapshot))
      append('\n')
      append("source=")
      append(ONLINE_MODULE_URL)
    }
    return null to technical
  }

  private suspend fun acquireModuleZipToCache(): Pair<File?, String?> {
    val cacheZip = File(ctx.cacheDir, "zdt_module.zip")
    val distribution = moduleDistributionSnapshot()
    if (!distribution.usesOnlineModule) {
      runCatching { cacheZip.delete() }
      val input = runCatching { ctx.assets.open("zdt_module.zip") }.getOrElse { error ->
        return null to buildString {
          append("bundled module asset zdt_module.zip is unavailable: ")
          append(error.message ?: error.toString())
          append('\n')
          append(moduleDistributionDiagnosticLine(distribution))
        }
      }
      val copyError = runCatching {
        input.use { source ->
          cacheZip.outputStream().buffered().use { output -> source.copyTo(output) }
        }
        check(cacheZip.isFile && cacheZip.length() > 0L) { "cached bundled module archive is empty" }
      }.exceptionOrNull()
      if (copyError != null) {
        runCatching { cacheZip.delete() }
        return null to buildString {
          append("unable to copy bundled module archive to app cache: ")
          append(copyError.message ?: copyError.toString())
          append('\n')
          append(moduleDistributionDiagnosticLine(distribution))
        }
      }
      return cacheZip to null
    }

    if (distribution.buildMode != "online" || distribution.manifestMode != "online" || !distribution.buildUsesOnlineModule) {
      log("WARN", "Online module fallback selected because distribution markers disagree: ${moduleDistributionDiagnosticLine(distribution)}")
    }
    pendingOnlineModuleMismatch = null

    val (metadata, metadataError) = readOnlineModuleMetadata()
    if (metadata == null) {
      return onlineModuleFailure(
        "online module metadata is missing or invalid: ${metadataError ?: "unknown metadata error"}",
        distribution,
      )
    }

    runCatching { cacheZip.delete() }
    val part = File(ctx.cacheDir, "zdt_module.zip.part")
    runCatching { part.delete() }
    updateInstallProgress(22, str(R.string.prog_update_status_downloading_pct_fmt, 0))

    // Technical_Assets keeps a stable asset name across builds. Add a cache buster so an
    // intermediate CDN/proxy cannot hand an older zdt_module.zip to a newer online APK.
    val downloadUrl = "${metadata.url}?ts=${System.currentTimeMillis()}"
    val request = Request.Builder()
      .url(downloadUrl)
      .header("User-Agent", "ZDT-D-Android")
      .header("Accept", "application/octet-stream")
      .header("Cache-Control", "no-cache, no-store")
      .header("Pragma", "no-cache")
      .build()

    val downloadError = runCatching {
      githubHttp.newCall(request).execute().use { response ->
        check(response.isSuccessful) { "module download HTTP ${response.code}" }
        val body = response.body
        val reportedSize = body.contentLength()
        check(reportedSize <= 0L || reportedSize <= MAX_ONLINE_MODULE_BYTES) {
          "online module archive exceeds the size limit: $reportedSize"
        }
        body.byteStream().use { inputStream ->
          part.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            while (true) {
              currentCoroutineContext().ensureActive()
              val read = inputStream.read(buffer)
              if (read < 0) break
              output.write(buffer, 0, read)
              copied += read
              check(copied <= MAX_ONLINE_MODULE_BYTES) { "online module archive exceeds the size limit" }
              val percent = if (reportedSize > 0L) {
                ((copied * 100L) / reportedSize).toInt().coerceIn(0, 100)
              } else {
                0
              }
              updateInstallProgress(
                percent = 22 + ((percent * 20) / 100),
                label = str(R.string.prog_update_status_downloading_pct_fmt, percent),
              )
            }
          }
        }
      }
      check(part.isFile && part.length() > 0L) { "downloaded online module archive is empty" }
      val (moduleBuild, inspectError) = readModuleBuildInfoFromNormalizedModuleCopy(part)
      check(moduleBuild != null) { inspectError ?: "module.prop is missing from the downloaded module archive" }
      val appBuild = readBundledModuleBuildInfo()
        ?: error("online installer internal module.prop is missing or invalid")
      if (!moduleBuildsMatch(moduleBuild, appBuild)) {
        throw OnlineModuleVersionMismatchException(moduleBuild)
      }
      check(moduleBuild.versionName == metadata.moduleVersion && moduleBuild.versionCode == metadata.moduleVersionCode) {
        "downloaded module version does not match online installer metadata"
      }
      check(part.length() == metadata.size) {
        "module size mismatch: expected=${metadata.size} actual=${part.length()}"
      }
      val actualSha = sha256Hex(part)
      check(actualSha.equals(metadata.sha256, ignoreCase = true)) {
        "module SHA-256 mismatch: expected=${metadata.sha256} actual=$actualSha"
      }
      pendingOnlineModuleMismatch = null
      if (cacheZip.exists()) check(cacheZip.delete()) { "unable to replace cached module archive" }
      check(part.renameTo(cacheZip)) { "unable to finalize downloaded module archive" }
    }.exceptionOrNull()

    if (downloadError != null) {
      runCatching { part.delete() }
      if (downloadError is CancellationException) throw downloadError
      if (downloadError is OnlineModuleVersionMismatchException) {
        pendingOnlineModuleMismatch = downloadError.moduleBuild
        return null to ONLINE_MODULE_VERSION_MISMATCH_MARKER
      }
      return onlineModuleFailure(downloadError.message ?: downloadError.toString(), distribution)
    }
    return cacheZip to null
  }

  private data class OnlineModuleMetadata(
    val url: String,
    val sha256: String,
    val size: Long,
    val moduleVersion: String,
    val moduleVersionCode: Int,
  )

  private fun readOnlineModuleMetadata(): Pair<OnlineModuleMetadata?, String?> = runCatching {
    val props = Properties()
    ctx.assets.open("metadata/zdt_module.cache").use { input -> props.load(input) }
    val url = props.getProperty("onlineUrl")?.trim().orEmpty()
    val sha = props.getProperty("sha256")?.trim()?.lowercase(Locale.US).orEmpty()
    val size = props.getProperty("size")?.trim()?.toLongOrNull() ?: 0L
    val moduleVersion = props.getProperty("moduleVersion")?.trim().orEmpty()
    val moduleVersionCode = props.getProperty("moduleVersionCode")?.trim()?.toIntOrNull() ?: 0
    check(url == ONLINE_MODULE_URL) {
      "unexpected or missing onlineUrl"
    }
    check(sha.matches(Regex("[0-9a-f]{64}"))) { "invalid or missing sha256" }
    check(size > 0L) { "invalid or missing size" }
    check(moduleVersion.isNotBlank()) { "moduleVersion is missing" }
    check(moduleVersionCode > 0) { "moduleVersionCode is missing or invalid" }
    OnlineModuleMetadata(url, sha, size, moduleVersion, moduleVersionCode)
  }.fold(
    onSuccess = { it to null },
    onFailure = { null to (it.message ?: it.toString()) },
  )

  /**
   * The module ZIP intentionally has a fake encrypted flag in its central directory.
   * Keep the downloaded archive byte-identical for its SHA-256 check and installation.
   * Clear only the fake flag in a disposable copy, then inspect module.prop with
   * the platform ZIP implementation. The downloaded archive remains byte-identical
   * for its SHA-256 verification and for Magisk installation.
   */
  private fun readModuleBuildInfoFromNormalizedModuleCopy(
    zipFile: File,
  ): Pair<ModuleBuildInfo?, String?> {
    val inspectionZip = File(ctx.cacheDir, "zdt_module_version_check.zip")
    runCatching { inspectionZip.delete() }
    return try {
      runCatching {
        zipFile.copyTo(inspectionZip, overwrite = true)
        clearFakeEncryptedCentralDirectoryFlagsInPlace(inspectionZip)
      }.getOrElse {
        return null to "Unable to prepare the protected module archive for version inspection: ${it.message ?: it}"
      }
      runCatching {
        readModuleBuildInfoFromZip(inspectionZip, "module.prop", "Downloaded module archive")
      }.fold(
        onSuccess = { it to null },
        onFailure = { null to (it.message ?: it.toString()) },
      )
    } finally {
      runCatching { inspectionZip.delete() }
    }
  }

  private fun cleanupTemporaryModuleArtifacts() {
    listOf(
      File(ctx.cacheDir, "zdt_module.zip"),
      File(ctx.cacheDir, "zdt_module.zip.part"),
      File(ctx.cacheDir, "zdt_module_version_check.zip"),
      File(ctx.cacheDir, "module_unpack"),
    ).forEach { file ->
      val deleted = if (file.isDirectory) {
        runCatching { file.deleteRecursively() }.getOrDefault(false)
      } else {
        runCatching { file.delete() }.getOrDefault(false)
      }
      if (file.exists() && !deleted) {
        log("WARN", "Unable to delete temporary module artifact: ${file.absolutePath}")
      }
    }

    val cleanup = runCatching {
      root.execRootSh(
        "rm -f /data/local/tmp/zdt_module.zip /data/local/tmp/zdt_module_version_check.zip /data/local/tmp/zdt_busybox 2>/dev/null || true"
      )
    }
    if (cleanup.isFailure || cleanup.getOrNull()?.isSuccess != true) {
      log("WARN", "Unable to delete staged module archive after module installation attempt")
    }
  }

  private fun verifyModuleZip(zipFile: File): ModuleZipVerification {
    val expected = readSha256Asset("metadata/zdt_module.sha256")
      ?: return ModuleZipVerification(false, "asset metadata/zdt_module.sha256 missing or invalid")
    val actual = runCatching { sha256Hex(zipFile) }.getOrElse {
      return ModuleZipVerification(false, "module zip SHA-256 failed: ${it.message ?: it}")
    }
    if (!actual.equals(expected, ignoreCase = true)) {
      return ModuleZipVerification(false, "module zip SHA-256 mismatch: expected=$expected actual=$actual")
    }
    return ModuleZipVerification(true, "module zip SHA-256 verified: $actual")
  }

  private fun clearFakeEncryptedCentralDirectoryFlagsInPlace(zipFile: File): String {
    return try {
      clearFakeEncryptedCentralDirectoryFlagsInMemory(zipFile)
    } catch (oom: OutOfMemoryError) {
      val detail = oom.message ?: oom.toString()
      val warning = str(R.string.module_zip_patch_oom_warning, detail)
      log("WARN", warning)

      val fallbackResult = clearFakeEncryptedCentralDirectoryFlagsLowMemory(zipFile)
      log("OK", fallbackResult)
      listOf(warning, fallbackResult).joinToString("\n")
    }
  }

  private fun clearFakeEncryptedCentralDirectoryFlagsInMemory(zipFile: File): String {
    val data = zipFile.readBytes()
    val eocd = findZipEocdOffset(data)
    val diskNo = readLe16(data, eocd + 4)
    val cdDisk = readLe16(data, eocd + 6)
    val entriesOnDisk = readLe16(data, eocd + 8)
    val entriesTotal = readLe16(data, eocd + 10)
    val cdSize = readLe32(data, eocd + 12)
    val cdOffset = readLe32(data, eocd + 16)

    require(diskNo == 0 && cdDisk == 0) { "multi-disk ZIP is not supported" }
    require(entriesOnDisk == entriesTotal) { "split Central Directory is not supported" }
    require(entriesTotal != 0xFFFF && cdSize != 0xFFFFFFFFL && cdOffset != 0xFFFFFFFFL) {
      "ZIP64 Central Directory is not supported"
    }
    require(cdOffset >= 0 && cdSize >= 0 && cdOffset + cdSize <= data.size.toLong()) {
      "invalid Central Directory bounds"
    }

    var pos = cdOffset.toInt()
    val end = (cdOffset + cdSize).toInt()
    var entries = 0
    var patched = 0

    while (pos < end) {
      require(hasZipSignature(data, pos, 0x02014b50)) {
        "Central Directory entry signature not found at offset $pos"
      }
      val flagsOffset = pos + 8
      val flags = readLe16(data, flagsOffset)
      if ((flags and ZIP_GENERAL_PURPOSE_ENCRYPTED_FLAG) != 0) {
        writeLe16(data, flagsOffset, flags and ZIP_GENERAL_PURPOSE_ENCRYPTED_FLAG.inv())
        patched++
      }
      val nameLen = readLe16(data, pos + 28)
      val extraLen = readLe16(data, pos + 30)
      val commentLen = readLe16(data, pos + 32)
      pos += 46 + nameLen + extraLen + commentLen
      entries++
    }

    require(pos == end) { "Central Directory walk ended at unexpected offset" }
    require(entries == entriesTotal) { "Central Directory entry count mismatch: expected=$entriesTotal actual=$entries" }

    if (patched > 0) {
      zipFile.writeBytes(data)
    }

    return if (patched > 0) {
      str(R.string.module_zip_patch_normalized, patched)
    } else {
      str(R.string.module_zip_patch_compatible)
    }
  }

  private fun clearFakeEncryptedCentralDirectoryFlagsLowMemory(zipFile: File): String {
    return RandomAccessFile(zipFile, "rw").use { raf ->
      val fileSize = raf.length()
      require(fileSize >= ZIP_EOCD_MIN_SIZE.toLong()) { "ZIP file is too small" }

      val tailSize = minOf(fileSize, ZIP_EOCD_MAX_SEARCH.toLong()).toInt()
      val tailOffset = fileSize - tailSize
      val tail = ByteArray(tailSize)
      raf.seek(tailOffset)
      raf.readFully(tail)

      val eocdInTail = findZipEocdOffset(tail)
      val diskNo = readLe16(tail, eocdInTail + 4)
      val cdDisk = readLe16(tail, eocdInTail + 6)
      val entriesOnDisk = readLe16(tail, eocdInTail + 8)
      val entriesTotal = readLe16(tail, eocdInTail + 10)
      val cdSize = readLe32(tail, eocdInTail + 12)
      val cdOffset = readLe32(tail, eocdInTail + 16)

      require(diskNo == 0 && cdDisk == 0) { "multi-disk ZIP is not supported" }
      require(entriesOnDisk == entriesTotal) { "split Central Directory is not supported" }
      require(entriesTotal != 0xFFFF && cdSize != 0xFFFFFFFFL && cdOffset != 0xFFFFFFFFL) {
        "ZIP64 Central Directory is not supported"
      }
      require(cdOffset >= 0 && cdSize >= 0 && cdOffset + cdSize <= fileSize) {
        "invalid Central Directory bounds"
      }

      var pos = cdOffset
      val end = cdOffset + cdSize
      var entries = 0
      var patched = 0
      val header = ByteArray(46)

      while (pos < end) {
        require(pos + header.size <= end) {
          "Central Directory entry header exceeds directory bounds at offset $pos"
        }

        raf.seek(pos)
        raf.readFully(header)
        require(hasZipSignature(header, 0, 0x02014b50)) {
          "Central Directory entry signature not found at offset $pos"
        }

        val flags = readLe16(header, 8)
        if ((flags and ZIP_GENERAL_PURPOSE_ENCRYPTED_FLAG) != 0) {
          val normalizedFlags = flags and ZIP_GENERAL_PURPOSE_ENCRYPTED_FLAG.inv()
          raf.seek(pos + 8)
          raf.write(normalizedFlags and 0xff)
          raf.write((normalizedFlags shr 8) and 0xff)
          patched++
        }

        val nameLen = readLe16(header, 28)
        val extraLen = readLe16(header, 30)
        val commentLen = readLe16(header, 32)
        val next = pos + 46L + nameLen + extraLen + commentLen
        require(next > pos && next <= end) {
          "Central Directory entry exceeds directory bounds at offset $pos"
        }
        pos = next
        entries++
      }

      require(pos == end) { "Central Directory walk ended at unexpected offset" }
      require(entries == entriesTotal) {
        "Central Directory entry count mismatch: expected=$entriesTotal actual=$entries"
      }

      if (patched > 0) {
        raf.fd.sync()
        str(R.string.module_zip_patch_low_memory_normalized, patched)
      } else {
        str(R.string.module_zip_patch_low_memory_compatible)
      }
    }
  }

  private fun findZipEocdOffset(data: ByteArray): Int {
    val minOffset = max(0, data.size - ZIP_EOCD_MAX_SEARCH)
    var pos = data.size - ZIP_EOCD_MIN_SIZE
    while (pos >= minOffset) {
      if (hasZipSignature(data, pos, 0x06054b50)) return pos
      pos--
    }
    error("ZIP EOCD signature not found")
  }

  private fun hasZipSignature(data: ByteArray, offset: Int, signature: Int): Boolean {
    if (offset < 0 || offset + 4 > data.size) return false
    return (data[offset].toInt() and 0xff) == (signature and 0xff) &&
      (data[offset + 1].toInt() and 0xff) == ((signature shr 8) and 0xff) &&
      (data[offset + 2].toInt() and 0xff) == ((signature shr 16) and 0xff) &&
      (data[offset + 3].toInt() and 0xff) == ((signature shr 24) and 0xff)
  }

  private fun readLe16(data: ByteArray, offset: Int): Int {
    require(offset >= 0 && offset + 2 <= data.size) { "ZIP read out of bounds at offset $offset" }
    return (data[offset].toInt() and 0xff) or
      ((data[offset + 1].toInt() and 0xff) shl 8)
  }

  private fun readLe32(data: ByteArray, offset: Int): Long {
    require(offset >= 0 && offset + 4 <= data.size) { "ZIP read out of bounds at offset $offset" }
    return ((data[offset].toLong() and 0xffL) or
      ((data[offset + 1].toLong() and 0xffL) shl 8) or
      ((data[offset + 2].toLong() and 0xffL) shl 16) or
      ((data[offset + 3].toLong() and 0xffL) shl 24))
  }

  private fun writeLe16(data: ByteArray, offset: Int, value: Int) {
    require(offset >= 0 && offset + 2 <= data.size) { "ZIP write out of bounds at offset $offset" }
    data[offset] = (value and 0xff).toByte()
    data[offset + 1] = ((value shr 8) and 0xff).toByte()
  }

  private fun readSha256Asset(assetName: String): String? = runCatching {
    ctx.assets.open(assetName).bufferedReader().use { it.readText() }
      .trim()
      .split(Regex("\\s+"))
      .firstOrNull()
      ?.lowercase(Locale.US)
      ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
  }.getOrNull()

  private fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
  }

  private fun extractZipFile(zipFile: File, destDir: File, log: StringBuilder): Boolean {
    zipFile.inputStream().use { input ->
      return extractZipStream(input, destDir, log)
    }
  }

  private fun extractAssetZip(assetName: String, destDir: File, log: StringBuilder): Boolean {
    ctx.assets.open(assetName).use { input ->
      return extractZipStream(input, destDir, log)
    }
  }

  private fun extractZipStream(input: InputStream, destDir: File, log: StringBuilder): Boolean {
    val base = destDir.canonicalFile
    java.util.zip.ZipInputStream(input).use { zis ->
      while (true) {
        val e = zis.nextEntry ?: break
        val name = e.name
        if (name.startsWith("META-INF/")) continue
        if (name.isBlank()) continue

        val outFile = File(destDir, name)
        val canon = outFile.canonicalFile
        if (!canon.path.startsWith(base.path)) {
          log.append("skip suspicious entry: ").append(name).append("\n")
          continue
        }

        if (e.isDirectory) {
          canon.mkdirs()
        } else {
          canon.parentFile?.mkdirs()
          canon.outputStream().use { os ->
            zis.copyTo(os)
          }
        }
      }
    }

    // Basic sanity check.
    val prop = File(destDir, "module.prop")
    if (!prop.exists()) {
      log.append("module.prop missing in asset zip\n")
      return false
    }
    log.append("extracted to: ").append(destDir.absolutePath).append("\n")
    return true
  }



  private fun startStatsPowerSampling() {
    if (activeMainTabHint != "STATS" || !appVisible || !startupCompleted || _rootState.value != RootState.GRANTED || !isSetupDone()) return
    if (_uiState.value.remoteTargetAddress.isNotBlank()) {
      stopStatsPowerSampling()
      _uiState.update { state -> state.copy(statsPower = StatsPowerUiState(loading = false, resolved = true, milliAmps = null)) }
      return
    }

    statsPowerJob?.cancel()
    statsPowerReady = false
    statsPowerStartedAtMs = System.currentTimeMillis()
    statsDeviceCpuPrevious = null
    _uiState.update { it.copy(statsPower = StatsPowerUiState(loading = true, resolved = false, milliAmps = null)) }

    statsPowerJob = launchIO {
      val startedAt = System.currentTimeMillis()
      if (statsPowerCalibrationMa == null) {
        statsPowerCalibrationMa = loadStatsCpuCalibrationMa()
      }

      val remaining = 5_000L - (System.currentTimeMillis() - startedAt)
      if (remaining > 0L) delay(remaining)
      ensureActive()
      if (activeMainTabHint != "STATS" || !appVisible) return@launchIO

      statsPowerReady = true
      if (!_uiState.value.daemonOnline || _uiState.value.status == null) {
        _uiState.update { state -> state.copy(statsPower = StatsPowerUiState(loading = false, resolved = true, milliAmps = null)) }
      }
    }
  }

  private fun stopStatsPowerSampling() {
    statsPowerJob?.cancel()
    statsPowerJob = null
    statsPowerReady = false
    statsPowerStartedAtMs = 0L
    statsDeviceCpuPrevious = null
    _uiState.update { state ->
      if (state.statsPower == StatsPowerUiState()) state
      else state.copy(statsPower = StatsPowerUiState())
    }
  }

  private fun updateStatsPowerFromReport(report: ApiModels.StatusReport?) {
    if (activeMainTabHint != "STATS" || !appVisible || statsPowerStartedAtMs <= 0L || report == null) return

    // /proc/stat is read directly by the Android app (no root process is spawned). The snapshot
    // cadence matches /api/status, so daemon process CPU and whole-device busy CPU refer to the
    // same ~5 second interval. Nothing here runs while the Statistics tab is closed.
    val cpuNow = readStatsDeviceCpuSnapshot()
    val cpuPrevious = statsDeviceCpuPrevious
    if (cpuNow != null) statsDeviceCpuPrevious = cpuNow

    val elapsedMs = System.currentTimeMillis() - statsPowerStartedAtMs
    if (!statsPowerReady && elapsedMs >= 4_500L) statsPowerReady = true
    if (!statsPowerReady) return

    val zdtCpuPercent = ApiModels.computeTotals(report).cpuPercent.coerceIn(0.0, 100.0)
    val cpuWorkShare = if (cpuPrevious != null && cpuNow != null) {
      val totalDelta = cpuNow.totalTicks - cpuPrevious.totalTicks
      val idleDelta = cpuNow.idleTicks - cpuPrevious.idleTicks
      val busyDelta = (totalDelta - idleDelta).coerceAtLeast(0L)
      if (totalDelta > 0L && busyDelta > 0L) {
        // zdtd reports process CPU normalized to the same whole-device /proc/stat scale:
        //   cpuPercent = processDeltaTicks / totalDeltaTicks * 100.
        // Reconstruct that process work for this interval and divide it by busy CPU ticks.
        // This is the same quantity validated by the standalone probe:
        //   Δticks(ZDT-D) / ΔbusyTicks(device).
        val zdtDeltaTicks = (zdtCpuPercent / 100.0) * totalDelta.toDouble()
        (zdtDeltaTicks / busyDelta.toDouble()).coerceIn(0.0, 1.0)
      } else if (zdtCpuPercent <= 0.0) {
        0.0
      } else {
        (zdtCpuPercent / 100.0).coerceIn(0.0, 1.0)
      }
    } else if (zdtCpuPercent <= 0.0) {
      0.0
    } else {
      (zdtCpuPercent / 100.0).coerceIn(0.0, 1.0)
    }

    val calibrationMa = statsPowerCalibrationMa
    val rawMa = when {
      calibrationMa != null && calibrationMa.isFinite() && calibrationMa > 0.0 -> {
        calibrationMa * cpuWorkShare
      }
      else -> {
        val deviceCurrentMa = readDeviceBatteryCurrentMa()
        if (deviceCurrentMa == null) {
          _uiState.update { state -> state.copy(statsPower = StatsPowerUiState(loading = false, resolved = true, milliAmps = null)) }
          return
        }
        deviceCurrentMa * cpuWorkShare
      }
    }.coerceIn(0.0, 10_000.0)

    _uiState.update { state ->
      val previous = state.statsPower.milliAmps
      val smoothed = if (previous == null || !previous.isFinite()) rawMa else (previous * 0.70) + (rawMa * 0.30)
      state.copy(statsPower = StatsPowerUiState(loading = false, resolved = true, milliAmps = smoothed))
    }
  }

  private fun readStatsDeviceCpuSnapshot(): StatsDeviceCpuSnapshot? {
    val line = runCatching {
      File("/proc/stat").bufferedReader().use { reader -> reader.readLine() }
    }.getOrNull()?.takeIf { it.startsWith("cpu ") } ?: return null

    val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
    if (values.size < 5) return null
    // Keep total accounting aligned with rust/zdtd/src/stats.rs, which sums every exposed field.
    val total = values.fold(0L) { acc, value -> acc + value }
    val idle = values.getOrElse(3) { 0L } + values.getOrElse(4) { 0L }
    return StatsDeviceCpuSnapshot(totalTicks = total, idleTicks = idle)
  }

  private fun readDeviceBatteryCurrentMa(): Double? {
    val manager = getApplication<Application>().getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
    val microAmps = runCatching { manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }.getOrNull() ?: return null
    if (microAmps == Long.MIN_VALUE || microAmps == 0L) return null
    return kotlin.math.abs(microAmps.toDouble()) / 1000.0
  }

  private fun loadStatsCpuCalibrationMa(): Double? {
    val result = runCatching { root.execRoot("dumpsys batterystats --charged") }.getOrNull() ?: return null
    if (!result.isSuccess) return null
    return parseStatsCpuCalibration(result.out.joinToString("\n"))
  }

  private fun parseStatsCpuCalibration(text: String): Double? {
    var inEstimatedPower = false
    var inGlobal = false
    val cpuLineRegex = Regex("""^cpu:\s*([0-9.eE+\-]+).*duration:\s*(.+)$""", RegexOption.IGNORE_CASE)
    val durationTokenRegex = Regex("""([0-9]+(?:\.[0-9]+)?)(ms|h|m|s)""", RegexOption.IGNORE_CASE)

    for (rawLine in text.lineSequence()) {
      val line = rawLine.trim()
      if (line.startsWith("Estimated power use (mAh):", ignoreCase = true)) {
        inEstimatedPower = true
        inGlobal = false
        continue
      }
      if (!inEstimatedPower) continue
      if (line.equals("Global", ignoreCase = true)) {
        inGlobal = true
        continue
      }
      if (inGlobal && line.startsWith("UID ", ignoreCase = true)) break
      if (!inGlobal) continue

      val match = cpuLineRegex.find(line) ?: continue
      val energyMah = match.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
      var durationSeconds = 0.0
      for (token in durationTokenRegex.findAll(match.groupValues[2])) {
        val value = token.groupValues[1].toDoubleOrNull() ?: continue
        durationSeconds += when (token.groupValues[2].lowercase(Locale.ROOT)) {
          "h" -> value * 3600.0
          "m" -> value * 60.0
          "s" -> value
          "ms" -> value / 1000.0
          else -> 0.0
        }
      }
      if (durationSeconds < 60.0) return null
      return (energyMah / (durationSeconds / 3600.0)).takeIf { it.isFinite() && it in 0.1..10_000.0 }
    }
    return null
  }

  private fun startStatusPolling() {
    statusJob?.cancel()
    statusJob = launchIO {
      while (isActive) {
        try {
          fetchAndUpdateStatus(force = true)
        } catch (e: Throwable) {
          handleStatusPollFailure("status poll", e)
        }
        delay(currentStatusPollDelayMs())
      }
    }
  }

  private fun startDaemonLogPolling() {
    daemonLogJob?.cancel()
    daemonLogJob = launchIO {
      while (isActive) {
        try {
          refreshDaemonLogOnce()
        } catch (e: Throwable) {
          log("ERR", "daemon log poll failed: ${e.message ?: e}")
        }
        delay(currentDaemonLogPollDelayMs())
      }
    }
  }

  override fun clearLogs() {
    _logs.update { emptyList() }
    log("OK", str(R.string.log_logs_cleared))
  }

  private fun log(level: String, msg: String) {
    val ts = ApiModels.fmtTs()
    _logs.update { (it + LogLine(ts, level, msg)).takeLast(250) }
  }

  override fun refreshDaemonLog() {
    launchIO { refreshDaemonLogOnce() }
  }

  private suspend fun refreshDaemonLogOnce() {
    // Root-only: /data/adb/... is not readable by the app.
    val mainPath = "/data/adb/modules/ZDT-D/log/zdtd.log"
    val detailedPath = "/data/adb/modules/ZDT-D/log/deamon.log"
    val pair = runCatching {
      root.readLogTailPair(mainPath, detailedPath, 220)
    }.getOrElse { e ->
      log("WARN", "daemon log read failed: ${e.message ?: e}")
      return
    }
    val (mainText, detailedText) = pair
    _uiState.update { st ->
      val nextMain = if (mainText.isBlank() && st.daemonLogTail.isNotBlank()) st.daemonLogTail else mainText
      val nextDetailed = if (detailedText.isBlank() && st.daemonLogDetailedTail.isNotBlank()) st.daemonLogDetailedTail else detailedText
      if (st.daemonLogTail == nextMain && st.daemonLogDetailedTail == nextDetailed) st
      else st.copy(daemonLogTail = nextMain, daemonLogDetailedTail = nextDetailed)
    }
  }

  override fun refreshStatus() {
    launchIO {
      try {
        fetchAndUpdateStatus(force = true)
      } catch (e: Throwable) {
        handleStatusPollFailure("status refresh", e)
      }
    }
  }

  private suspend fun fetchAndUpdateStatus(force: Boolean = false) {
    val now = System.currentTimeMillis()
    val cached = _uiState.value.status
    if (!force && cached != null && (now - lastStatusFetchAtMs) < statusFreshMs) return
    if (statusRefreshInFlight) {
      if (!force) return
      // A manual/toggle refresh must not silently reuse stale pre-operation
      // state. Wait briefly for the current poll to finish, then fetch again.
      var waitedMs = 0L
      while (statusRefreshInFlight && waitedMs < 1_500L) {
        delay(25L)
        waitedMs += 25L
      }
      if (statusRefreshInFlight) return
    }
    statusRefreshInFlight = true
    try {
      val rep = api.getStatus()
      val okAt = System.currentTimeMillis()
      lastStatusFetchAtMs = okAt
      noteStatusPollSuccess(okAt)
      _uiState.update { it.copy(status = rep, daemonOnline = true, daemonUnavailableVisible = false) }
      updateStatsPowerFromReport(rep)
      // Cache last-known state for the Quick Settings tile.
      root.setCachedServiceOn(ApiModels.isServiceOn(rep))
    } finally {
      statusRefreshInFlight = false
    }
  }

  override fun toggleService() {
    val snapshot = _uiState.value
    if (snapshot.busy) return
    val wasOn = ApiModels.isServiceOn(snapshot.status)

    // Publish the transition synchronously, before the IO coroutine is
    // scheduled. Home can immediately animate STARTING/STOPPING on touch.
    _uiState.update { it.copy(busy = true) }

    launchIO {
      try {
        if (!wasOn && isNfqwsTesterLockActive()) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.nfqws_tester_service_blocked_start))
          }
          log("ERR", "start blocked: nfqws tester session is active")
          return@launchIO
        }
        val ok = if (wasOn) api.stopService() else api.startService()
        if (ok) root.setCachedServiceOn(!wasOn)
        if (ok) {
          log("OK", str(if (wasOn) R.string.log_service_stopped else R.string.log_service_started))
        } else {
          log("ERR", if (wasOn) "/api/stop failed" else "/api/start failed")
        }
      } catch (e: Throwable) {
        log("ERR", "toggle failed: ${e.message ?: e}")
      } finally {
        // Keep busy=true until an authoritative post-operation status has been
        // read. This prevents STOPPING -> RUNNING -> STOPPED flicker caused by
        // clearing busy while the old status report is still cached.
        try {
          fetchAndUpdateStatus(force = true)
        } catch (e: Throwable) {
          handleStatusPollFailure("toggle status refresh", e)
        }
        _uiState.update { it.copy(busy = false) }
      }
    }
  }

  private fun isNfqwsTesterLockActive(): Boolean {
    return runCatching {
      root.execRootSh("test -f /data/adb/modules/ZDT-D/working_folder/nfqws_tester/session.json").isSuccess
    }.getOrDefault(false)
  }

  private suspend fun refreshProgramsNow(force: Boolean = false) {
    val now = System.currentTimeMillis()
    val current = _uiState.value.programs
    if (!force && current.isNotEmpty() && (now - lastProgramsFetchAtMs) < programsFreshMs) return
    if (programsRefreshInFlight) {
      if (!force) return
      var waitedMs = 0L
      while (programsRefreshInFlight && waitedMs < 1_000L) {
        delay(50L)
        waitedMs += 50L
      }
      if (programsRefreshInFlight) return
    }
    programsRefreshInFlight = true
    try {
      val list = api.getPrograms()
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      // Some programs (dnscrypt / operaproxy) use active.json under working_folder for enable state.
      val remoteActive = RemoteControlCenter.target.value != null
      if (remoteActive && list.isEmpty()) {
        log("WARN", "remote programs returned empty list")
      }
      val patched = if (remoteActive) {
        list
      } else {
        list.map { p ->
          val ap = activeJsonPath(p.id)
          if (ap != null) {
            val en = root.readEnabledFlag(ap)
            if (en != null) p.copy(enabled = en) else p
          } else {
            p
          }
        }
      }
      val unavailableProgramIds = if (componentResult.isSuccess) {
        componentReport.asSequence()
          .filterNot { it.installed }
          .flatMap { it.programIds.asSequence() }
          .toSet()
      } else {
        emptySet()
      }
      val visiblePrograms = patched.filterNot { it.id in unavailableProgramIds }
      lastProgramsFetchAtMs = System.currentTimeMillis()
      _uiState.update {
        it.copy(
          programs = visiblePrograms,
          components = componentReport,
          componentsResolved = componentResult.isSuccess || it.componentsResolved,
        )
      }
    } catch (e: Throwable) {
      log("ERR", "programs failed: ${e.message ?: e}")
    } finally {
      programsRefreshInFlight = false
    }
  }

  override fun refreshPrograms() {
    launchIO {
      refreshProgramsNow(force = false)
    }
  }


  override fun refreshOptionalTools() {
    launchIO {
      val tgWsState = runCatching { tgWsProxyRepository.currentState() }
        .getOrDefault(TgWsProxyComponentState(stage = TgWsProxyComponentStage.FAILED, errorMessage = "Status check failed"))
      val lxState = runCatching { singBoxLxRepository.currentState() }
        .getOrDefault(
          SingBoxLxComponentState(
            stage = SingBoxLxComponentStage.FAILED,
            statusResolved = false,
            error = SingBoxLxComponentError.STATUS,
          )
        )
      val genericStates = RootBinaryComponentCatalog.moduleComponents.associate { spec ->
        spec.id to runCatching { rootBinaryComponentRepository.currentState(spec) }.getOrElse { error ->
          RootBinaryComponentState(
            id = spec.id,
            stage = RootBinaryComponentStage.FAILED,
            statusResolved = true,
            errorMessage = error.message ?: error.javaClass.simpleName,
          )
        }
      }
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      _uiState.update { st ->
        st.copy(
          tgWsProxy = if (st.tgWsProxy.stage == TgWsProxyComponentStage.REMOVING) st.tgWsProxy else tgWsState,
          singBoxLx = if (st.singBoxLx.stage == SingBoxLxComponentStage.REMOVING) st.singBoxLx else lxState,
          rootComponents = st.rootComponents.mapValues { (id, state) ->
            if (state.stage == RootBinaryComponentStage.REMOVING) state else genericStates[id] ?: state
          } + genericStates.filterKeys { it !in st.rootComponents },
          components = componentReport,
          componentsResolved = componentResult.isSuccess || st.componentsResolved,
        )
      }
    }
  }

  override fun installTgWsProxy() {
    launchIO {
      val initial = TgWsProxyComponentState(stage = TgWsProxyComponentStage.DOWNLOADING, selectedAbi = _uiState.value.tgWsProxy.selectedAbi)
      _uiState.update { it.copy(tgWsProxy = initial) }
      val finalState = tgWsProxyRepository.downloadAndInstall { state ->
        _uiState.update { it.copy(tgWsProxy = state) }
      }
      _uiState.update { it.copy(tgWsProxy = finalState) }
      if (finalState.installed) componentSelectionStore.add("tgwsproxy")
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      _uiState.update { it.copy(components = componentReport, componentsResolved = componentResult.isSuccess || it.componentsResolved) }
      if (finalState.installed) {
        log("OK", "tg-ws-proxy installed (${finalState.selectedAbi})")
        lastProgramsFetchAtMs = 0L
        refreshProgramsNow(force = true)
      } else {
        log("ERR", "tg-ws-proxy install failed: ${finalState.errorMessage ?: "unknown"}")
      }
    }
  }

  override fun removeTgWsProxy() {
    _uiState.update { st ->
      st.copy(tgWsProxy = st.tgWsProxy.copy(stage = TgWsProxyComponentStage.REMOVING, errorMessage = null))
    }
    launchIO {
      val state = runCatching { tgWsProxyRepository.remove() }.getOrElse {
        TgWsProxyComponentState(
          stage = TgWsProxyComponentStage.FAILED,
          installed = tgWsProxyRepository.isInstalled(),
          errorMessage = it.message ?: it.javaClass.simpleName,
        )
      }
      _uiState.update { it.copy(tgWsProxy = state) }
      if (!state.installed && state.stage != TgWsProxyComponentStage.FAILED) componentSelectionStore.remove("tgwsproxy")
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      _uiState.update { it.copy(components = componentReport, componentsResolved = componentResult.isSuccess || it.componentsResolved) }
      if (!state.installed && state.stage != TgWsProxyComponentStage.FAILED) {
        log("OK", "tg-ws-proxy removed")
        lastProgramsFetchAtMs = 0L
        refreshProgramsNow(force = true)
      } else if (state.stage == TgWsProxyComponentStage.FAILED) {
        log("ERR", "tg-ws-proxy remove failed: ${state.errorMessage ?: "unknown"}")
      }
    }
  }


  override fun installSingBoxLx() {
    launchIO {
      val initial = SingBoxLxComponentState(
        stage = SingBoxLxComponentStage.DOWNLOADING,
        statusResolved = true,
        selectedAbi = _uiState.value.singBoxLx.selectedAbi,
      )
      _uiState.update { it.copy(singBoxLx = initial) }
      val finalState = singBoxLxRepository.downloadAndInstall { state ->
        _uiState.update { it.copy(singBoxLx = state) }
      }
      _uiState.update { it.copy(singBoxLx = finalState) }
      if (finalState.installed && finalState.stage == SingBoxLxComponentStage.INSTALLED) componentSelectionStore.add("sing-box-lx")
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      _uiState.update { it.copy(components = componentReport, componentsResolved = componentResult.isSuccess || it.componentsResolved) }
      if (finalState.installed && finalState.stage == SingBoxLxComponentStage.INSTALLED) {
        log("OK", "sing-box-lx installed (${finalState.selectedAbi}, ${finalState.installedVersion})")
      } else {
        log(
          "ERR",
          "sing-box-lx install failed: ${finalState.error?.name ?: "unknown"}${finalState.errorDetail?.let { ": $it" } ?: ""}",
        )
      }
      // Refresh the daemon program list immediately so the newly installed optional core appears
      // without restarting the application.
      lastProgramsFetchAtMs = 0L
      refreshProgramsNow(force = true)
    }
  }

  override fun removeSingBoxLx() {
    _uiState.update { st ->
      st.copy(
        singBoxLx = st.singBoxLx.copy(
          stage = SingBoxLxComponentStage.REMOVING,
          error = null,
          errorDetail = null,
        ),
      )
    }
    launchIO {
      val state = runCatching { singBoxLxRepository.remove() }.getOrElse {
        SingBoxLxComponentState(
          stage = SingBoxLxComponentStage.FAILED,
          installed = singBoxLxRepository.isInstalled(),
          statusResolved = true,
          error = SingBoxLxComponentError.REMOVE,
          errorDetail = it.message ?: it.javaClass.simpleName,
        )
      }
      _uiState.update { it.copy(singBoxLx = state) }
      if (!state.installed && state.stage != SingBoxLxComponentStage.FAILED) componentSelectionStore.remove("sing-box-lx")
      val componentResult = runCatching { api.getComponents() }
      val componentReport = componentResult.getOrElse { _uiState.value.components }
      _uiState.update { it.copy(components = componentReport, componentsResolved = componentResult.isSuccess || it.componentsResolved) }
      if (!state.installed && state.stage != SingBoxLxComponentStage.FAILED) {
        log("OK", "sing-box-lx removed")
      } else if (state.stage == SingBoxLxComponentStage.FAILED) {
        log(
          "ERR",
          "sing-box-lx remove failed: ${state.errorDetail ?: state.error?.name ?: "unknown"}",
        )
      }
      lastProgramsFetchAtMs = 0L
      refreshProgramsNow(force = true)
    }
  }

  override fun installRootComponent(componentId: String) {
    val spec = RootBinaryComponentCatalog.find(componentId) ?: return
    launchIO {
      // Install logical dependencies first. They use their own verified Technical_Assets
      // archives and are persisted independently so later module updates keep them too.
      for (dependencyId in spec.dependencies) {
        val dependency = RootBinaryComponentCatalog.find(dependencyId) ?: continue
        if (!rootBinaryComponentRepository.isInstalled(dependency)) {
          val depFinal = rootBinaryComponentRepository.downloadAndInstall(dependency) { state ->
            _uiState.update { it.copy(rootComponents = it.rootComponents + (dependencyId to state)) }
          }
          _uiState.update { it.copy(rootComponents = it.rootComponents + (dependencyId to depFinal)) }
          if (!depFinal.installed) {
            log("ERR", "component ${spec.id} dependency ${dependency.id} install failed: ${depFinal.errorMessage ?: "unknown"}")
            val componentResult = runCatching { api.getComponents() }
            val componentReport = componentResult.getOrElse { _uiState.value.components }
            _uiState.update {
              it.copy(
                components = componentReport,
                componentsResolved = componentResult.isSuccess || it.componentsResolved,
              )
            }
            return@launchIO
          }
        }
      }

      val current = _uiState.value.rootComponents[componentId]
      val initial = RootBinaryComponentState(
        id = componentId,
        stage = RootBinaryComponentStage.DOWNLOADING,
        installed = current?.installed == true,
        statusResolved = true,
        selectedAbi = current?.selectedAbi.orEmpty(),
      )
      _uiState.update { it.copy(rootComponents = it.rootComponents + (componentId to initial)) }
      val finalState = rootBinaryComponentRepository.downloadAndInstall(spec) { state ->
        _uiState.update { it.copy(rootComponents = it.rootComponents + (componentId to state)) }
      }
      _uiState.update { it.copy(rootComponents = it.rootComponents + (componentId to finalState)) }
      if (finalState.installed) {
        log("OK", "component ${spec.id} installed (${finalState.selectedAbi})")
      } else {
        log("ERR", "component ${spec.id} install failed: ${finalState.errorMessage ?: "unknown"}")
      }
      val componentResult = runCatching { api.getComponents() }
      val report = componentResult.getOrElse { _uiState.value.components }
      _uiState.update {
        it.copy(
          components = report,
          componentsResolved = componentResult.isSuccess || it.componentsResolved,
        )
      }
      if (finalState.installed) {
        resetProgramUpdateStateForComponent(spec.id)
        lastProgramsFetchAtMs = 0L
        refreshProgramsNow(force = true)
      }
    }
  }

  override fun removeRootComponent(componentId: String) {
    val spec = RootBinaryComponentCatalog.find(componentId) ?: return
    _uiState.update { st ->
      val current = st.rootComponents[componentId] ?: RootBinaryComponentState(id = componentId)
      st.copy(
        rootComponents = st.rootComponents + (
          componentId to current.copy(stage = RootBinaryComponentStage.REMOVING, errorMessage = null)
        ),
      )
    }
    launchIO {
      val state = runCatching { rootBinaryComponentRepository.remove(spec) }.getOrElse { error ->
        RootBinaryComponentState(
          id = spec.id,
          stage = RootBinaryComponentStage.FAILED,
          installed = rootBinaryComponentRepository.isInstalled(spec),
          statusResolved = true,
          errorMessage = error.message ?: error.javaClass.simpleName,
        )
      }
      _uiState.update { it.copy(rootComponents = it.rootComponents + (componentId to state)) }
      if (!state.installed && state.stage != RootBinaryComponentStage.FAILED) {
        log("OK", "component ${spec.id} removed")
      } else if (state.stage == RootBinaryComponentStage.FAILED) {
        log("ERR", "component ${spec.id} remove failed: ${state.errorMessage ?: "unknown"}")
      }
      val componentResult = runCatching { api.getComponents() }
      val report = componentResult.getOrElse { _uiState.value.components }
      _uiState.update {
        it.copy(
          components = report,
          componentsResolved = componentResult.isSuccess || it.componentsResolved,
        )
      }
      if (!state.installed && state.stage != RootBinaryComponentStage.FAILED) {
        resetProgramUpdateStateForComponent(spec.id)
        lastProgramsFetchAtMs = 0L
        refreshProgramsNow(force = true)
      }
    }
  }

  override fun setProgramEnabled(programId: String, enabled: Boolean, onDone: (Boolean) -> Unit) {
    launchIO {
      val ap = activeJsonPath(programId)
      val ok = runCatching {
        if (ap != null) root.writeEnabledFlag(ap, enabled)
        else api.setProgramEnabled(programId, enabled)
      }.getOrDefault(false)
      if (ok) {
        log("OK", "$programId enabled=$enabled (apply after stop/start)")
        if (ap != null) {
          // File-backed toggle: update UI immediately even if daemon API is temporarily unavailable.
          _uiState.update { st ->
            st.copy(programs = st.programs.map { p -> if (p.id == programId) p.copy(enabled = enabled) else p })
          }
        } else {
          lastProgramsFetchAtMs = 0L
          refreshPrograms()
        }
      } else {
        log("ERR", "$programId toggle failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  private fun activeJsonPath(programId: String): String? {
    return when (programId) {
      "dnscrypt" -> "/data/adb/modules/ZDT-D/working_folder/dnscrypt/active.json"
      "operaproxy" -> "/data/adb/modules/ZDT-D/working_folder/operaproxy/active.json"
      "tgwsproxy" -> "/data/adb/modules/ZDT-D/working_folder/tgwsproxy/active.json"
      else -> null
    }
  }

  private val guardedProfileProgramIds = setOf(
    "nfqws",
    "nfqws2",
    "byedpi",
    "dpitunnel",
    "sing-box",
    "sing-box-lx",
    "hysteria2",
    "wireproxy",
    "myproxy",
    "myprogram",
    "openvpn",
    "amneziawg",
    "tun2socks",
    "myvpn",
    "mihomo",
    "mieru",
  )

  private fun normalizedProfileNameForGuard(name: String): String = name.trim().lowercase(Locale.ROOT)

  private fun findProfileNameOwnerAcrossPrograms(
    programs: List<ApiModels.Program>,
    requestedName: String,
    excludeProgramId: String,
  ): ApiModels.Program? {
    val needle = normalizedProfileNameForGuard(requestedName)
    if (needle.isEmpty()) return null
    return programs.firstOrNull { program ->
      program.id in guardedProfileProgramIds &&
        program.id != excludeProgramId &&
        program.profiles.any { normalizedProfileNameForGuard(it.name) == needle }
    }
  }

  private fun nextGlobalProfileName(programId: String, programs: List<ApiModels.Program>): String {
    val used = programs
      .filter { it.id in guardedProfileProgramIds }
      .flatMap { it.profiles }
      .map { normalizedProfileNameForGuard(it.name) }
      .toSet()
    val currentUsed = programs.firstOrNull { it.id == programId }
      ?.profiles
      ?.map { normalizedProfileNameForGuard(it.name) }
      ?.toSet()
      .orEmpty()
    for (i in 1..9999) {
      val candidate = "profile$i"
      val normalized = normalizedProfileNameForGuard(candidate)
      if (normalized !in used && normalized !in currentUsed) return candidate
    }
    return "profile${System.currentTimeMillis()}"
  }

  private suspend fun freshestProgramsForProfileGuard(): List<ApiModels.Program> {
    return runCatching { api.getPrograms() }.getOrElse { _uiState.value.programs }
  }

  override fun setProfileEnabled(programId: String, profile: String, enabled: Boolean, onDone: (Boolean) -> Unit) {
    launchIO {
      val ok = runCatching { api.setProfileEnabled(programId, profile, enabled) }.getOrDefault(false)
      if (ok) {
        log("OK", "$programId/$profile enabled=$enabled (apply after stop/start)")
        lastProgramsFetchAtMs = 0L
        refreshPrograms()
      } else {
        log("ERR", "$programId/$profile toggle failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun deleteProfile(programId: String, profile: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val ok = runCatching { api.deleteProfile(programId, profile) }.getOrDefault(false)
      if (ok) {
        log("OK", "$programId/$profile deleted")
        lastProgramsFetchAtMs = 0L
        refreshPrograms()
      } else {
        log("ERR", "$programId/$profile delete failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun clearMihomoProfileUi(profile: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = profile.trim().ifBlank { "main" }
      val ok = if (safeProfile.contains('/') || safeProfile.contains('\\') || safeProfile == "." || safeProfile == ".." || safeProfile.contains("../")) {
        false
      } else {
        val uiDir = "/data/adb/modules/ZDT-D/working_folder/mihomo/profile/$safeProfile/work/ui"
        val script = """
          ui_dir=${shQuote(uiDir)}
          if [ -L "${'$'}ui_dir" ]; then
            rm -f "${'$'}ui_dir" || exit 1
          fi
          mkdir -p "${'$'}ui_dir" || exit 1
          rm -rf "${'$'}ui_dir"/* "${'$'}ui_dir"/.[!.]* "${'$'}ui_dir"/..?* 2>/dev/null || true
          mkdir -p "${'$'}ui_dir" || exit 1
          chmod 0755 "${'$'}ui_dir" 2>/dev/null || true
        """.trimIndent()
        runCatching { root.execRootSh(script).isSuccess }.getOrDefault(false)
      }
      if (ok) log("OK", "mihomo/$safeProfile UI cache cleared")
      else log("ERR", "mihomo/$safeProfile UI cache clear failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun createNextProfile(programId: String, onDone: (String?) -> Unit) {
    launchIO {
      val guardPrograms = freshestProgramsForProfileGuard()
      val requestedName = if (programId in guardedProfileProgramIds) nextGlobalProfileName(programId, guardPrograms) else ""
      val before = guardPrograms.firstOrNull { it.id == programId }?.profiles?.map { it.name }?.toSet().orEmpty()
      val ok = runCatching {
        if (requestedName.isNotBlank()) api.createProfile(programId, requestedName) else api.createProfile(programId)
      }.getOrDefault(false)
      if (!ok) {
        log("ERR", "$programId: create profile failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
        return@launchIO
      }

      // Refresh and detect newly created profile by diff.
      val programs = runCatching { api.getPrograms() }.getOrDefault(emptyList())
      _uiState.update { it.copy(programs = programs) }
      lastProgramsFetchAtMs = System.currentTimeMillis()
      val after = programs.firstOrNull { it.id == programId }?.profiles?.map { it.name }?.toSet().orEmpty()
      val created = when {
        requestedName.isNotBlank() && after.contains(requestedName) -> requestedName
        else -> (after - before).firstOrNull()
      }
      log("OK", "$programId/${created ?: "(new)"} created (apply after stop/start)")
      withContext(Dispatchers.Main.immediate) { onDone(created) }
    }
  }

  override fun createNamedProfile(programId: String, profile: String, onDone: (String?) -> Unit) {
    launchIO {
      val p = profile.trim()
      val guardPrograms = freshestProgramsForProfileGuard()
      if (programId in guardedProfileProgramIds) {
        val owner = findProfileNameOwnerAcrossPrograms(guardPrograms, p, excludeProgramId = programId)
        if (owner != null) {
          log("ERR", "$programId: profile '$p' already exists in ${owner.id}")
          withContext(Dispatchers.Main.immediate) { onDone(null) }
          return@launchIO
        }
      }

      val before = guardPrograms.firstOrNull { it.id == programId }?.profiles?.map { it.name }?.toSet().orEmpty()
      val ok = runCatching { api.createProfile(programId, p) }.getOrDefault(false)
      if (!ok) {
        log("ERR", "$programId: create profile '$p' failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
        return@launchIO
      }

      // Refresh and prefer the explicitly requested name.
      val programs = runCatching { api.getPrograms() }.getOrDefault(emptyList())
      _uiState.update { it.copy(programs = programs) }
      lastProgramsFetchAtMs = System.currentTimeMillis()
      val after = programs.firstOrNull { it.id == programId }?.profiles?.map { it.name }?.toSet().orEmpty()
      val created = when {
        after.contains(p) -> p
        else -> (after - before).firstOrNull() ?: p
      }
      log("OK", "$programId/$created created (apply after stop/start)")
      withContext(Dispatchers.Main.immediate) { onDone(created) }
    }
  }

  override fun createSingBoxServer(profile: String, server: String, onDone: (String?) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.createSingBoxServer(safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "sing-box/$safeProfile/$safeServer created (apply after stop/start)")
        withContext(Dispatchers.Main.immediate) { onDone(safeServer) }
      } else {
        log("ERR", "sing-box/$safeProfile/$safeServer create failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
      }
    }
  }

  override fun deleteSingBoxServer(profile: String, server: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.deleteSingBoxServer(safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "sing-box/$safeProfile/$safeServer deleted")
      } else {
        log("ERR", "sing-box/$safeProfile/$safeServer delete failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun createSingBoxServer(programId: String, profile: String, server: String, onDone: (String?) -> Unit) {
    launchIO {
      val safeProgram = programId.trim()
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.createSingBoxServer(safeProgram, safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "$safeProgram/$safeProfile/$safeServer created (apply after stop/start)")
        withContext(Dispatchers.Main.immediate) { onDone(safeServer) }
      } else {
        log("ERR", "$safeProgram/$safeProfile/$safeServer create failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
      }
    }
  }

  override fun deleteSingBoxServer(programId: String, profile: String, server: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProgram = programId.trim()
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.deleteSingBoxServer(safeProgram, safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "$safeProgram/$safeProfile/$safeServer deleted")
      } else {
        log("ERR", "$safeProgram/$safeProfile/$safeServer delete failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }


  override fun validateSingBoxLxConfig(configText: String, onDone: (String?) -> Unit) {
    launchIO {
      val error = runCatching { api.validateSingBoxLxConfig(configText) }
        .getOrElse { it.message ?: it.toString() }
      withContext(Dispatchers.Main.immediate) { onDone(error) }
    }
  }

  override fun createHysteria2Server(profile: String, server: String, onDone: (String?) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.createHysteria2Server(safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "hysteria2/$safeProfile/$safeServer created (apply after stop/start)")
        withContext(Dispatchers.Main.immediate) { onDone(safeServer) }
      } else {
        log("ERR", "hysteria2/$safeProfile/$safeServer create failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
      }
    }
  }

  override fun deleteHysteria2Server(profile: String, server: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.deleteHysteria2Server(safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "hysteria2/$safeProfile/$safeServer deleted")
      } else {
        log("ERR", "hysteria2/$safeProfile/$safeServer delete failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun createWireProxyServer(profile: String, server: String, onDone: (String?) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val requested = server.trim()
      val beforeObj = runCatching { api.getJsonData("/api/programs/wireproxy/profiles/${URLEncoder.encode(safeProfile, "UTF-8")}/servers") }.getOrNull()
      val before = mutableSetOf<String>()
      val beforeArr = beforeObj?.optJSONArray("servers")
      if (beforeArr != null) {
        for (i in 0 until beforeArr.length()) {
          val item = beforeArr.optJSONObject(i) ?: continue
          val name = item.optString("name", "").trim()
          if (name.isNotEmpty()) before.add(name)
        }
      }
      val ok = runCatching { api.createWireProxyServer(safeProfile, requested.ifBlank { null }) }.getOrDefault(false)
      if (!ok) {
        log("ERR", "wireproxy/$safeProfile/${requested.ifBlank { "(new)" }} create failed")
        withContext(Dispatchers.Main.immediate) { onDone(null) }
        return@launchIO
      }
      val afterObj = runCatching { api.getJsonData("/api/programs/wireproxy/profiles/${URLEncoder.encode(safeProfile, "UTF-8")}/servers") }.getOrNull()
      val after = mutableSetOf<String>()
      val afterArr = afterObj?.optJSONArray("servers")
      if (afterArr != null) {
        for (i in 0 until afterArr.length()) {
          val item = afterArr.optJSONObject(i) ?: continue
          val name = item.optString("name", "").trim()
          if (name.isNotEmpty()) after.add(name)
        }
      }
      val created = when {
        requested.isNotBlank() && after.contains(requested) -> requested
        else -> (after - before).firstOrNull() ?: requested.ifBlank { null }
      }
      if (created != null) log("OK", "wireproxy/$safeProfile/$created created")
      withContext(Dispatchers.Main.immediate) { onDone(created) }
    }
  }

  override fun deleteWireProxyServer(profile: String, server: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = profile.trim()
      val safeServer = server.trim()
      val ok = runCatching { api.deleteWireProxyServer(safeProfile, safeServer) }.getOrDefault(false)
      if (ok) {
        log("OK", "wireproxy/$safeProfile/$safeServer deleted")
      } else {
        log("ERR", "wireproxy/$safeProfile/$safeServer delete failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun uploadMyProgramBin(profile: String, filename: String, file: File, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = URLEncoder.encode(profile.trim(), "UTF-8")
      val ok = runCatching {
        api.uploadMultipart("/api/programs/myprogram/profiles/$safeProfile/bin/upload", filename, file)
      }.getOrDefault(false)
      if (ok) log("OK", "myprogram/$profile/bin/$filename uploaded") else log("ERR", "myprogram/$profile/bin/$filename upload failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun deleteMyProgramBin(profile: String, filename: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = URLEncoder.encode(profile.trim(), "UTF-8")
      val safeFile = URLEncoder.encode(filename.trim(), "UTF-8")
      val ok = runCatching {
        api.deletePath("/api/programs/myprogram/profiles/$safeProfile/bin/$safeFile")
      }.getOrDefault(false)
      if (ok) log("OK", "myprogram/$profile/bin/$filename deleted") else log("ERR", "myprogram/$profile/bin/$filename delete failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun applyMyProgramProfile(profile: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val safeProfile = URLEncoder.encode(profile.trim(), "UTF-8")
      val ok = runCatching {
        api.postJsonData("/api/programs/myprogram/profiles/$safeProfile/apply", JSONObject())
      }.getOrDefault(false)
      if (ok) log("OK", "myprogram/$profile applied") else log("ERR", "myprogram/$profile apply failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }


  override fun uploadOpenVpnConfig(profile: String, filename: String, file: File, onDone: (Boolean) -> Unit) {
    launchIO {
      val ok = sendVpnConfig(profile, VpnConfigFile.OPENVPN, filename, file)
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun uploadAmneziaWgConfig(profile: String, filename: String, file: File, onDone: (Boolean) -> Unit) {
    launchIO {
      val ok = sendVpnConfig(profile, VpnConfigFile.AMNEZIAWG, filename, file)
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override suspend fun uploadVpnConfigText(profile: String, fileType: VpnConfigFile, text: String): Boolean =
    uploadVpnConfigDocument(
      text,
      stage = { normalized ->
        val suffix = ".${fileType.fileName.substringAfterLast('.')}"
        ExternalTextImport.writeUtf8Temp(ctx, "vpn_config_", suffix, normalized).getOrThrow()
      },
      send = { file -> sendVpnConfig(profile, fileType, fileType.fileName, file) },
    )

  private fun sendVpnConfig(profile: String, fileType: VpnConfigFile, filename: String, file: File): Boolean {
    val safeProfile = profile.trim()
    val ok = runCatching {
      when (fileType) {
        VpnConfigFile.OPENVPN -> api.uploadOpenVpnConfig(safeProfile, filename, file)
        VpnConfigFile.AMNEZIAWG -> api.uploadAmneziaWgConfig(safeProfile, filename, file)
      }
    }.getOrDefault(false)
    val target = "${fileType.name.lowercase(Locale.ROOT)}/$safeProfile/${fileType.fileName}"
    if (ok) log("OK", "$target uploaded (apply after stop/start)") else log("ERR", "$target upload failed")
    return ok
  }

  override fun loadText(path: String, onDone: (String?) -> Unit) {
    launchIO {
      val content = runCatching { api.getTextContent(path) }.getOrNull()
      if (content == null) log("ERR", "$path: load failed")
      withContext(Dispatchers.Main.immediate) { onDone(content) }
    }
  }

  override fun loadRootTextFile(path: String, onDone: (String?) -> Unit) {
    launchIO {
      val target = RemoteControlCenter.target.value
      val content = runCatching {
        if (target != null) remoteRoot.readText(target, path) else root.readTextFile(path)
      }.getOrNull()
      if (content == null) log("ERR", "$path: root read failed")
      withContext(Dispatchers.Main.immediate) { onDone(content) }
    }
  }

  override fun saveText(path: String, content: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val ok = runCatching { api.putTextContent(path, content) }.getOrDefault(false)
      if (ok) {
        if (isRuntimeApplyAppListPath(path)) {
          log("OK", "$path: saved (runtime apply queued if service is running)")
          beginRuntimeApplyPolling(path)
        } else {
          log("OK", "$path: saved (apply after stop/start)")
        }
      } else log("ERR", "$path: save failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun saveAppListResolvingConflicts(
    targetPath: String,
    targetContent: String,
    removalsByPath: Map<String, Set<String>>,
    onDone: (Boolean) -> Unit,
  ) {
    val connection = _uiState.value
    launchIO {
      val ok = api.saveAppListWithRemovals(
        targetPath, targetContent, removalsByPath, connection.baseUrl, connection.token, ::log,
      )
      if (ok) {
        log("OK", "$targetPath: saved and conflicts resolved")
        if (_uiState.value.baseUrl == connection.baseUrl) {
          beginRuntimeApplyPollingIfAppList(targetPath, "conflict-resolve")
        }
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun saveRootTextFile(path: String, content: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val target = RemoteControlCenter.target.value
      val ok = runCatching {
        if (target != null) remoteRoot.writeText(target, path, content) else root.writeTextFile(path, content)
      }.getOrDefault(false)
      if (ok) log("OK", "$path: root saved")
      else log("ERR", "$path: root save failed")
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun loadJsonData(path: String, onDone: (JSONObject?) -> Unit) {
    launchIO {
      val result = runCatching { api.getJsonData(path) }
      val obj = result.getOrNull()
      if (obj == null) {
        val detail = result.exceptionOrNull()?.message?.trim().orEmpty()
        log("ERR", if (detail.isBlank()) "$path: load failed" else "$path: load failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(obj) }
    }
  }


  // ----- Generic upstream tool releases (safe, ABI-aware) -----

  private fun toolReleaseSpec(componentId: String): ToolReleaseSpec? {
    val abi = ToolReleaseCatalog.currentAbi() ?: return null
    return ToolReleaseCatalog.forComponent(componentId, abi)
  }

  private fun manifestVersionPath(componentId: String): String = when (componentId) {
    "sing-box-lx" -> "/data/adb/modules/ZDT-D/working_folder/singbox-lx/component.json"
    "tgwsproxy" -> "/data/adb/modules/ZDT-D/working_folder/tgwsproxy/component.json"
    else -> "/data/adb/ZDT-D/component-info/$componentId.json"
  }

  /** Installed version from the component manifest, cached in memory. */
  private fun manifestVersion(componentId: String): String? {
    synchronized(manifestVersionLock) {
      manifestVersionCache[componentId]?.let { return it.takeIf { it.isNotBlank() } }
    }
    val raw = runCatching { root.readTextFile(manifestVersionPath(componentId)) }.getOrDefault("")
    val version = runCatching { JSONObject(raw).optString("installed_version", "").trim() }
      .getOrDefault("")
      .takeIf { it.isNotBlank() }
    if (version != null) {
      synchronized(manifestVersionLock) { manifestVersionCache[componentId] = version }
    }
    return version
  }

  override fun readBinaryVersions(componentId: String, onDone: (Map<String, String>) -> Unit) {
    val names = when (componentId) {
      "sing-box-lx" -> listOf("sing-box-lx")
      "tgwsproxy" -> listOf("tg-ws-proxy")
      "byedpi" -> listOf("ciadpi-zdt", "ciadpi", "bye_dpi", "byedpi")
      else -> RootBinaryComponentCatalog.find(componentId)?.binaryNames.orEmpty()
    }
    if (names.isEmpty()) {
      onDone(emptyMap())
      return
    }
    synchronized(binaryVersionLock) {
      binaryVersionCache[componentId]?.let {
        onDone(it)
        return
      }
    }
    viewModelScope.launch {
      val found = withContext(Dispatchers.IO) {
        val result = LinkedHashMap<String, String>()

        fun parse(name: String, text: String): String? {
          val token = "(v?[0-9]+(?:\\.[0-9]+){1,3}(?:-[0-9A-Za-z.]+)?)"
          val anchored: Regex? = when (name) {
            "nfqws", "nfqws2" ->
              Regex("github\\s+android\\s+version\\s+$token", RegexOption.IGNORE_CASE)
            "openvpn" -> Regex("OpenVPN\\s+$token", RegexOption.IGNORE_CASE)
            "torproxy" -> Regex("tor(?:\\s+version)?\\s+$token", RegexOption.IGNORE_CASE)
            "sing-box", "sing-box-lx" ->
              Regex("sing-box(?:-lx)?\\s+version\\s+$token", RegexOption.IGNORE_CASE)
            "mihomo" -> Regex("mihomo\\s+$token", RegexOption.IGNORE_CASE)
            "mieru" -> Regex("mieru(?:\\s+version)?\\s+$token", RegexOption.IGNORE_CASE)
            "tg-ws-proxy" -> Regex("tg-ws-proxy-rs\\s+$token", RegexOption.IGNORE_CASE)
            "awg", "amneziawg-go" ->
              Regex("(?:awg|amneziawg-go)(?:\\s+version)?\\s+$token", RegexOption.IGNORE_CASE)
            "byedpi", "ciadpi-zdt", "ciadpi", "bye_dpi" ->
              Regex("(?:byedpi|ciadpi)(?:\\s+version)?\\s+$token", RegexOption.IGNORE_CASE)
            else -> null
          }
          anchored?.find(text)?.let { return it.groupValues[1] }
          // Last resort: look only at lines that mention "version".
          val versionLine = text.lineSequence().firstOrNull { it.contains("version", ignoreCase = true) } ?: text
          return Regex("\\b(v?[0-9]+\\.[0-9]+(?:\\.[0-9]+){0,2}(?:-[0-9A-Za-z.]+)?)\\b")
            .find(versionLine)?.value
        }

        fun flagsFor(name: String): List<String> = when (name) {
          "nfqws", "nfqws2" -> listOf("--version", "version", "-v")
          "sing-box", "sing-box-lx", "mieru", "hysteria2" -> listOf("version", "--version", "-v")
          "mihomo", "awg", "amneziawg-go" -> listOf("-v", "--version", "version")
          "openvpn", "torproxy", "lyrebird", "wireproxy", "dpitunnel-cli" ->
            listOf("--version", "version", "-v", "-version")
          "opera-proxy" -> listOf("-version", "--version", "version", "-v")
          "tg-ws-proxy" -> listOf("--version", "version", "-version", "-v")
          "byedpi", "ciadpi-zdt", "ciadpi", "bye_dpi" -> listOf("-v", "--version", "version", "-version")
          else -> listOf("--version", "version", "-v", "-version")
        }

        for (name in names) {
          var version: String? = null
          val flags = flagsFor(name).joinToString(" ")
          for (dir in listOf("/data/adb/modules/ZDT-D/bin", "/data/adb/modules_update/ZDT-D/bin")) {
            val path = "$dir/$name"
            // One root shell per binary: test, chmod and try every flag in a
            // single invocation instead of spawning a process per flag.
            val script = "test -f ${shQuote(path)} || exit 1; " +
              "chmod 0755 ${shQuote(path)} 2>/dev/null; " +
              "for f in $flags; do timeout 3 ${shQuote(path)} \"\$f\" 2>&1; done"
            val direct = root.execRootSh("$script || true")
            version = parse(name, (direct.out + direct.err).joinToString("\n").trim())
            if (version == null) {
              val shellUser = root.execRootSh("su -lp 2000 -c ${shQuote(script)} || true")
              version = parse(name, (shellUser.out + shellUser.err).joinToString("\n").trim())
            }
            if (version != null) break
          }
          if (version != null) result[name] = version
        }
        if (result.isEmpty()) {
          manifestVersion(componentId)?.let { result[names.first()] = it }
        }
        if (result.isNotEmpty()) {
          synchronized(binaryVersionLock) { binaryVersionCache[componentId] = result }
        }
        result
      }
      withContext(Dispatchers.Main.immediate) { onDone(found) }
    }
  }

  override fun loadToolReleases(componentId: String, onDone: (List<ToolReleaseUi>, String?) -> Unit) {
    val spec = toolReleaseSpec(componentId)
    if (spec == null) {
      onDone(emptyList(), str(R.string.tool_releases_unsupported))
      return
    }
    val abi = ToolReleaseCatalog.currentAbi() ?: return onDone(emptyList(), str(R.string.tool_releases_unsupported))
    val assetPattern = runCatching { Regex(spec.assetRegex(abi)) }.getOrNull()
    if (assetPattern == null) {
      onDone(emptyList(), str(R.string.tool_releases_unsupported))
      return
    }
    viewModelScope.launch {
      val found = LinkedHashMap<String, ToolReleaseUi>()
      var error: String? = null
      withContext(Dispatchers.IO) {
      for (page in 1..5) {
        val req = okhttp3.Request.Builder()
          .url("https://api.github.com/repos/${spec.repo}/releases?per_page=100&page=$page")
          .header("User-Agent", "ZDT-D-Android")
          .build()
        val resp = executeGithubRequest(req)
        if (resp == null) {
          error = str(R.string.program_updates_err_check_latest)
          break
        }
        val body = resp.use { response ->
          if (response.code != 200) {
            error = str(R.string.program_updates_err_load_releases)
            null
          } else {
            response.body?.string()
          }
        }
        if (body.isNullOrBlank()) break
        val arr = runCatching { org.json.JSONArray(body) }.getOrNull() ?: break
        if (arr.length() == 0) break
        for (i in 0 until arr.length()) {
          val rel = arr.optJSONObject(i) ?: continue
          val tag = rel.optString("tag_name")
          val assets = rel.optJSONArray("assets") ?: continue
          for (j in 0 until assets.length()) {
            val asset = assets.optJSONObject(j) ?: continue
            val match = assetPattern.matchEntire(asset.optString("name")) ?: continue
            val url = asset.optString("browser_download_url").takeIf { it.isNotBlank() } ?: continue
            val version = if (spec.versionFromTag) {
              val stripped = tag.removePrefix(spec.versionTagStrip)
              if (stripped.firstOrNull()?.isDigit() == true && !stripped.startsWith("v", true)) "v$stripped" else stripped
            } else {
              "v" + (match.groupValues.getOrNull(1) ?: continue)
            }
            if (version.isBlank()) continue
            found.putIfAbsent(
              version,
              ToolReleaseUi(
                version = version,
                downloadUrl = url,
                sha256 = asset.optString("digest").removePrefix("sha256:"),
                publishedAt = rel.optString("published_at"),
                releaseNotes = rel.optString("body"),
                htmlUrl = rel.optString("html_url"),
              )
            )
            break
          }
        }
      }
      }
      withContext(Dispatchers.Main.immediate) {
        onDone(found.values.toList(), if (found.isEmpty()) error ?: str(R.string.program_updates_err_load_releases) else null)
      }
    }
  }

  private fun looksLikeElfForAbi(file: File, abi: String): Boolean {
    val header = ByteArray(20)
    file.inputStream().use { input -> if (input.read(header) < header.size) return false }
    if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
      header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) return false
    val elfClass = header[4].toInt() and 0xff
    val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
    return if (abi == "arm64") elfClass == 2 && machine == 183 else elfClass == 1 && machine == 40
  }

  override fun installToolRelease(
    componentId: String,
    release: ToolReleaseUi,
    onProgress: (Int, String) -> Unit,
    onDone: (Boolean, String?) -> Unit,
  ) {
    val spec = toolReleaseSpec(componentId)
    if (spec == null) {
      onDone(false, str(R.string.tool_releases_unsupported))
      return
    }
    val abi = ToolReleaseCatalog.currentAbi() ?: return onDone(false, str(R.string.tool_releases_unsupported))
    viewModelScope.launch {
      val workDir = File(ctx.cacheDir, "tool-release-$componentId").also { it.mkdirs() }
      val suffix = release.version.filter { it.isLetterOrDigit() }.take(32).ifBlank { "release" }
      val archive = File(workDir, "asset-$suffix-${System.currentTimeMillis()}")
      val binary = File(workDir, "binary-$suffix-${System.currentTimeMillis()}")
      suspend fun report(pct: Int, text: String) {
        withContext(Dispatchers.Main.immediate) { onProgress(pct, text) }
      }
      suspend fun finish(ok: Boolean, message: String?) {
        withContext(Dispatchers.Main.immediate) { onDone(ok, message) }
      }
      try {
        report(2, str(R.string.mv_auto_056))
        val okDownload = withContext(Dispatchers.IO) {
          downloadToFileWithProgress(release.downloadUrl, archive) { pct ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
              onProgress(2 + pct * 58 / 100, str(R.string.prog_update_status_downloading_pct_fmt, pct))
            }
          }
        }
        if (!okDownload) {
          finish(false, str(R.string.prog_update_error_download_failed))
          return@launch
        }
        report(64, str(R.string.mv_auto_057))
        if (release.sha256.isNotBlank()) {
          val actual = withContext(Dispatchers.IO) { sha256Hex(archive) }
          if (!actual.equals(release.sha256, ignoreCase = true)) {
            finish(false, str(R.string.tool_releases_checksum_failed))
            return@launch
          }
        }
        // Release versions are displayed with a leading "v", but archive paths
        // use the bare version (e.g. zapret-v72.13, not zapret-vv72.13).
        val versionForPath = release.version.trim().removePrefix("v").removePrefix("V")
        val wanted = spec.binaryPath(abi, versionForPath)
        val okExtract = withContext(Dispatchers.IO) {
          when (spec.archiveKind) {
            ToolArchiveKind.RAW -> runCatching { archive.copyTo(binary, overwrite = true); binary.length() > 0L }.getOrDefault(false)
            ToolArchiveKind.GZ -> runCatching { extractGzipSingle(archive, binary) }.getOrDefault(false)
            ToolArchiveKind.ZIP -> runCatching {
              extractZipSingle(archive, { name -> name == wanted || name.endsWith("/$wanted") }, binary)
            }.getOrDefault(false)
            ToolArchiveKind.TARGZ -> runCatching {
              extractTarGzSingle(archive, { name -> name == wanted || name.endsWith("/$wanted") }, binary)
            }.getOrDefault(false)
          }
        }
        if (!okExtract) {
          finish(false, str(R.string.prog_update_error_archive_changed))
          return@launch
        }
        if (!withContext(Dispatchers.IO) { looksLikeElfForAbi(binary, abi) }) {
          finish(false, str(R.string.tool_releases_abi_mismatch))
          return@launch
        }
        report(90, str(R.string.mv_auto_058))
        val okInstall = installBinaryAtomically(binary, "/data/adb/modules/ZDT-D/bin/${spec.installName}")
        if (okInstall) {
          rootBinaryComponentRepository.markVersionInstalled(componentId, versionForPath)
          synchronized(manifestVersionLock) { manifestVersionCache.remove(componentId) }
          synchronized(binaryVersionLock) { binaryVersionCache.remove(componentId) }
          refreshOptionalTools()
        }
        report(100, "")
        finish(okInstall, if (okInstall) null else str(R.string.prog_update_error_install_failed))
      } catch (e: Exception) {
        finish(false, e.message ?: str(R.string.prog_update_error_install_failed))
      } finally {
        runCatching { archive.delete() }
        runCatching { binary.delete() }
      }
    }
  }

  override fun loadTrafficRules(onDone: (ApiModels.TrafficReport?) -> Unit) {
    launchIO {
      val report = runCatching { api.getTrafficRules() }.getOrNull()
      if (report == null) log("ERR", "/api/traffic/rules: load failed")
      withContext(Dispatchers.Main.immediate) { onDone(report) }
    }
  }

  override fun loadConstructionProxyEndpoints(onDone: (List<ApiModels.ConstructionProxyEndpointCandidate>?) -> Unit) {
    launchIO {
      val endpoints = runCatching { api.getConstructionProxyEndpoints() }.getOrNull()
      if (endpoints == null) log("ERR", "/api/construction/proxy-endpoints: load failed")
      withContext(Dispatchers.Main.immediate) { onDone(endpoints) }
    }
  }

  override fun releaseConstructionProxyEndpoint(candidate: ApiModels.ConstructionProxyEndpointCandidate, onDone: (ApiModels.ConstructionReleaseEndpointResult?) -> Unit) {
    launchIO {
      val result = runCatching { api.releaseConstructionProxyEndpoint(candidate) }.getOrNull()
      if (result?.ok == true) {
        log("OK", "construction endpoint ${candidate.label.ifBlank { candidate.programId }} ${if (result.stopped) "stopped" else "released"}")
      } else {
        log("ERR", "construction endpoint ${candidate.label.ifBlank { candidate.programId }} release failed")
      }
      withContext(Dispatchers.Main.immediate) { onDone(result) }
    }
  }

  override fun saveJsonData(path: String, obj: JSONObject, onDone: (Boolean) -> Unit) {
    launchIO {
      val result = runCatching { api.putJsonData(path, obj) }
      val ok = result.getOrDefault(false)
      if (ok) {
        log("OK", "$path: saved (apply after stop/start)")
      } else {
        val detail = result.exceptionOrNull()?.message?.trim().orEmpty()
        log("ERR", if (detail.isBlank()) "$path: save failed" else "$path: save failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun saveJsonResult(path: String, obj: JSONObject, onDone: (JSONObject) -> Unit) {
    launchIO {
      val result = runCatching { api.putJsonResult(path, obj) }.getOrElse { error ->
        JSONObject().put("ok", false).put("error", error.message ?: "")
      }
      if (!result.optBoolean("ok")) {
        val detail = result.optString("error").trim()
        log("ERR", if (detail.isBlank()) "$path: save failed" else "$path: save failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(result) }
    }
  }

  override fun postJsonData(path: String, obj: JSONObject, onDone: (Boolean) -> Unit) {
    launchIO {
      val result = runCatching { api.postJsonData(path, obj) }
      val ok = result.getOrDefault(false)
      if (!ok) {
        val detail = result.exceptionOrNull()?.message?.trim().orEmpty()
        log("ERR", if (detail.isBlank()) "$path: POST failed" else "$path: POST failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }

  override fun postJsonResult(path: String, obj: JSONObject, onDone: (JSONObject?) -> Unit) {
    launchIO {
      val result = runCatching { api.postJsonResult(path, obj) }
      val value = result.getOrNull()
      if (value == null) {
        val detail = result.exceptionOrNull()?.message?.trim().orEmpty()
        log("ERR", if (detail.isBlank()) "$path: POST failed" else "$path: POST failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(value) }
    }
  }

  override fun deleteJsonPath(path: String, onDone: (Boolean) -> Unit) {
    launchIO {
      val result = runCatching { api.deletePath(path) }
      val ok = result.getOrDefault(false)
      if (!ok) {
        val detail = result.exceptionOrNull()?.message?.trim().orEmpty()
        log("ERR", if (detail.isBlank()) "$path: DELETE failed" else "$path: DELETE failed — $detail")
      }
      withContext(Dispatchers.Main.immediate) { onDone(ok) }
    }
  }


override fun listStrategicFiles(dir: String, onDone: (List<String>?) -> Unit) {
  launchIO {
    val obj = runCatching { api.getJsonData("/api/strategic/$dir") }.getOrNull()
    val arr = obj?.optJSONArray("files")
    val files = if (arr != null) (0 until arr.length()).mapNotNull { i -> arr.optString(i) } else null
    withContext(Dispatchers.Main.immediate) { onDone(files) }
  }
}

override fun loadStrategicText(dir: String, filename: String, onDone: (String?) -> Unit) {
  launchIO {
    val enc = URLEncoder.encode(filename, "UTF-8")
    val obj = runCatching { api.getJsonData("/api/strategic/$dir/$enc") }.getOrNull()
    val text = obj?.optString("content", null)
    withContext(Dispatchers.Main.immediate) { onDone(text) }
  }
}

override fun saveStrategicText(dir: String, filename: String, content: String, onDone: (Boolean) -> Unit) {
  launchIO {
    val enc = URLEncoder.encode(filename, "UTF-8")
    val payload = JSONObject().put("content", content)
    val ok = runCatching { api.putJsonData("/api/strategic/$dir/$enc", payload) }.getOrDefault(false)
    withContext(Dispatchers.Main.immediate) { onDone(ok) }
  }
}

override fun deleteStrategicFile(dir: String, filename: String, onDone: (Boolean) -> Unit) {
  launchIO {
    val enc = URLEncoder.encode(filename, "UTF-8")
    val ok = runCatching { api.deletePath("/api/strategic/$dir/$enc") }.getOrDefault(false)
    withContext(Dispatchers.Main.immediate) { onDone(ok) }
  }
}

override fun uploadStrategicFile(dir: String, filename: String, bytes: ByteArray, onDone: (Boolean) -> Unit) {
  launchIO {
    val ok = runCatching { api.uploadMultipart("/api/strategic/$dir/upload", filename, bytes) }.getOrDefault(false)
    withContext(Dispatchers.Main.immediate) { onDone(ok) }
  }
}

override suspend fun uploadPickedStrategicFile(dir: String, uri: Uri, textLimitBytes: Int?): StrategicUploadResult {
  val path = "/api/strategic/$dir/upload"
  val resolver = ctx.contentResolver
  return uploadPickedStrategicFile(
    cacheDir = { ctx.cacheDir },
    readName = {
      resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
      }
    },
    readText = textLimitBytes?.let { limit ->
      {
        ExternalTextImport.readText(ctx, uri, maxBytes = limit).getOrElse { failure ->
          if (failure is CancellationException) throw failure
          null
        }
      }
    },
    openBinary = { resolver.openInputStream(uri) },
    uploadText = { name, bytes -> api.uploadMultipart(path, name, bytes) },
    uploadBinary = { name, file -> api.uploadMultipart(path, name, file) },
  )
}

override fun listStrategicVariants(programId: String, onDone: (List<ApiModels.StrategyVariant>?) -> Unit) {
  launchIO {
    val obj = runCatching { api.getJsonData("/api/strategicvar/${URLEncoder.encode(programId, "UTF-8")}") }.getOrNull()
    val filesArr = obj?.optJSONArray("files")
    val metaArr = obj?.optJSONArray("meta")

    val meta = HashMap<String, ApiModels.StrategyVariant>()
    if (metaArr != null) {
      for (i in 0 until metaArr.length()) {
        val o = metaArr.optJSONObject(i) ?: continue
        val name = o.optString("name", "").trim()
        if (name.isEmpty()) continue
        val sha = o.optString("sha256", "").trim().ifEmpty { null }
        meta[name] = ApiModels.StrategyVariant(name = name, sha256 = sha)
      }
    }

    val out = ArrayList<ApiModels.StrategyVariant>()
    if (filesArr != null) {
      for (i in 0 until filesArr.length()) {
        val name = filesArr.optString(i, "").trim()
        if (name.isEmpty()) continue
        out.add(meta[name] ?: ApiModels.StrategyVariant(name = name, sha256 = null))
      }
    } else {
      // Fallback: if server doesn't expose list, return whatever meta we have.
      out.addAll(meta.values)
    }
    out.sortBy { it.name }
    withContext(Dispatchers.Main.immediate) { onDone(out) }
  }
}

override fun applyStrategicVariant(programId: String, profile: String, file: String, onDone: (Boolean) -> Unit) {
  launchIO {
    val payload = JSONObject()
      .put("program", programId)
      .put("profile", profile)
      .put("file", file)
    val ok = runCatching { api.postJsonData("/api/strategicvar/apply", payload) }.getOrDefault(false)
    withContext(Dispatchers.Main.immediate) { onDone(ok) }
  }
}

  // ----- App update (GitHub) -----

  private fun applyAppLanguageMode(mode: String) {
    val tag = AppLanguageSupport.languageTagForMode(mode)
    if (tag.isNullOrBlank()) {
      AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    } else {
      AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }
  }

  override fun setAppUpdateChecksEnabled(enabled: Boolean) {
    root.setAppUpdateCheckEnabled(enabled)
    _appUpdate.update { st ->
      st.copy(
        enabled = enabled,
        bannerVisible = if (enabled) st.bannerVisible else false,
        checking = false,
        errorText = null,
        needsUnknownSourcesPermission = false,
      )
    }
    if (!enabled) {
      root.clearCachedAppUpdate()
      cancelAppUpdateDownload()
    } else {
      // Optionally re-check when user enables it.
      maybeCheckAppUpdate(force = true)
    }
  }

  override fun setDaemonStatusNotificationsEnabled(enabled: Boolean) {
    if (!enabled) {
      pendingEnableDaemonNotification = false
      root.setDaemonStatusNotificationEnabled(false)
      _appUpdate.update { it.copy(daemonStatusNotificationEnabled = false) }
      DaemonStatusNotifier.cancel(ctx)
      return
    }

    // Enabling: request runtime permission on Android 13+.
    if (!hasPostNotificationsPermission()) {
      pendingEnableDaemonNotification = true
      _notificationEvents.tryEmit(NotificationEvent.RequestPostNotificationsPermission)
      toast(str(R.string.mv_auto_074))
      return
    }

    pendingEnableDaemonNotification = false
    root.setDaemonStatusNotificationEnabled(true)
    _appUpdate.update { it.copy(daemonStatusNotificationEnabled = true) }
  }

  override fun setAppLanguageMode(mode: String) {
    root.setAppLanguageMode(mode)
    applyAppLanguageMode(root.getAppLanguageMode())
    _appUpdate.update { it.copy(languageMode = root.getAppLanguageMode()) }
  }

  override fun setThemeMode(mode: String) {
    root.setThemeMode(mode)
    _themeMode.value = com.android.zdtd.service.ui.theme.ZdtdThemeMode.fromStorage(root.getThemeMode())
    _appUpdate.update { it.copy(themeMode = root.getThemeMode()) }
  }

  private suspend fun fetchHotspotSingBoxProfiles(): List<ApiModels.SingBoxProfileChoice> {
    return runCatching { api.getSingBoxProfiles() }
      .getOrElse {
        log("ERR", "hotspot sing-box profiles load failed: ${it.message ?: it}")
        emptyList()
      }
  }

  private suspend fun fetchHotspotSingBoxLxProfiles(): List<ApiModels.SingBoxProfileChoice> {
    return runCatching { api.getSingBoxLxProfiles() }
      .getOrElse {
        log("ERR", "hotspot sing-box-lx profiles load failed: ${it.message ?: it}")
        emptyList()
      }
  }

  private suspend fun fetchHotspotWireproxyProfiles(): List<ApiModels.SingBoxProfileChoice> {
    return runCatching { api.getWireProxyProfiles() }
      .getOrElse {
        log("ERR", "hotspot wireproxy profiles load failed: ${it.message ?: it}")
        emptyList()
      }
  }

  private suspend fun fetchEnergySaverState(): ApiModels.EnergySaverState {
    return runCatching { api.getEnergySaver() }
      .getOrElse {
        log("ERR", "energy saver load failed: ${it.message ?: it}")
        ApiModels.EnergySaverState()
      }
  }

  private suspend fun refreshDaemonSettingsNow() {
    val settings = runCatching { api.getDaemonSettings() }
      .getOrDefault(com.android.zdtd.service.api.ApiModels.DaemonSettings())
    val singboxProfiles = fetchHotspotSingBoxProfiles()
    val singboxLxProfiles = fetchHotspotSingBoxLxProfiles()
    val wireproxyProfiles = fetchHotspotWireproxyProfiles()
    val programs = runCatching { api.getPrograms() }.getOrDefault(emptyList())
    val energySaver = fetchEnergySaverState()
    val proxyIds = setOf("operaproxy", "urnetwork", "singbox", "sing-box", "singbox-lx", "sing-box-lx", "wireproxy")
    val vpnIds = setOf("openvpn", "amneziawg", "mihomo", "mieru")
    val proxyPrograms = programs.filter { it.id in proxyIds || (it.id == "sing-box") }
    val vpnPrograms = programs.filter { it.id in vpnIds }
    _appUpdate.update {
      it.copy(
        protectorMode = settings.protectorMode,
        energySaver = energySaver,
        hotspotT2sEnabled = settings.hotspotT2sEnabled,
        hotspotMode = settings.hotspotMode,
        hotspotProgram = settings.hotspotProgram,
        hotspotProfile = settings.hotspotProfile,
        hotspotT2sTarget = settings.hotspotT2sTarget,
        hotspotT2sSingboxProfile = settings.hotspotT2sSingboxProfile,
        hotspotT2sSingboxLxProfile = settings.hotspotT2sSingboxLxProfile,
        hotspotT2sWireproxyProfile = settings.hotspotT2sWireproxyProfile,
        hotspotT2sCaptureAll = settings.hotspotT2sCaptureAll,
        captivePortalEnabled = settings.captivePortalEnabled,
        selinuxPermissiveEnabled = settings.selinuxPermissiveEnabled,
        ipForwardEnabled = settings.ipForwardEnabled,
        tproxyEnabled = settings.tproxyEnabled,
        hotspotSingboxProfiles = singboxProfiles,
        hotspotSingboxLxProfiles = singboxLxProfiles,
        hotspotWireproxyProfiles = wireproxyProfiles,
        hotspotProxyPrograms = proxyPrograms,
        hotspotVpnPrograms = vpnPrograms,
      )
    }
  }

  override fun refreshSettings(onDone: () -> Unit) {
    settingsRefreshJob?.cancel()
    settingsRefreshJob = launchIO {
      coroutineScope {
          val daemonSettingsDeferred = async {
            runCatching { api.getDaemonSettings() }
              .onFailure { log("ERR", "settings refresh failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val singboxProfilesDeferred = async {
            runCatching { api.getSingBoxProfiles() }
              .onFailure { log("ERR", "hotspot sing-box profiles load failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val singboxLxProfilesDeferred = async {
            runCatching { api.getSingBoxLxProfiles() }
              .onFailure { log("ERR", "hotspot sing-box-lx profiles load failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val wireproxyProfilesDeferred = async {
            runCatching { api.getWireProxyProfiles() }
              .onFailure { log("ERR", "hotspot wireproxy profiles load failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val programsDeferred = async {
            runCatching { api.getPrograms() }
              .onFailure { log("ERR", "settings programs load failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val energySaverDeferred = async {
            runCatching { api.getEnergySaver() }
              .onFailure { log("ERR", "energy saver load failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val proxyInfoDeferred = async {
            runCatching {
              val base = api.getProxyInfo()
              val apps = base.appsContent.ifBlank { api.getProxyInfoApps() }
              base.copy(appsContent = apps)
            }.onFailure { log("ERR", "proxyInfo refresh failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val hidingStatusDeferred = async {
            runCatching { api.getHidingStatus() }
              .onFailure { log("ERR", "hiding status refresh failed: ${it.message ?: it}") }
              .getOrNull()
          }
          val blockedQuicDeferred = async {
            runCatching {
              val base = api.getBlockedQuic()
              val apps = base.appsContent.ifBlank { api.getBlockedQuicApps() }
              base.copy(appsContent = apps)
            }.onFailure { log("ERR", "blockedQuic refresh failed: ${it.message ?: it}") }
              .getOrNull()
          }

          val settings = daemonSettingsDeferred.await()
          val singboxProfiles = singboxProfilesDeferred.await()
          val singboxLxProfiles = singboxLxProfilesDeferred.await()
          val wireproxyProfiles = wireproxyProfilesDeferred.await()
          val programs = programsDeferred.await()
          val energySaver = energySaverDeferred.await()
          val proxyInfo = proxyInfoDeferred.await()
          val hidingStatus = hidingStatusDeferred.await()
          val blockedQuic = blockedQuicDeferred.await()

          _appUpdate.update { current ->
            var next = current
            if (settings != null) {
              next = next.copy(
                protectorMode = settings.protectorMode,
                hotspotT2sEnabled = settings.hotspotT2sEnabled,
                hotspotMode = settings.hotspotMode,
                hotspotProgram = settings.hotspotProgram,
                hotspotProfile = settings.hotspotProfile,
                hotspotT2sTarget = settings.hotspotT2sTarget,
                hotspotT2sSingboxProfile = settings.hotspotT2sSingboxProfile,
                hotspotT2sSingboxLxProfile = settings.hotspotT2sSingboxLxProfile,
                hotspotT2sWireproxyProfile = settings.hotspotT2sWireproxyProfile,
                hotspotT2sCaptureAll = settings.hotspotT2sCaptureAll,
                captivePortalEnabled = settings.captivePortalEnabled,
                selinuxPermissiveEnabled = settings.selinuxPermissiveEnabled,
                ipForwardEnabled = settings.ipForwardEnabled,
                tproxyEnabled = settings.tproxyEnabled,
              )
            }
            if (energySaver != null) next = next.copy(energySaver = energySaver)
            if (singboxProfiles != null) next = next.copy(hotspotSingboxProfiles = singboxProfiles)
            if (singboxLxProfiles != null) next = next.copy(hotspotSingboxLxProfiles = singboxLxProfiles)
            if (wireproxyProfiles != null) next = next.copy(hotspotWireproxyProfiles = wireproxyProfiles)
            if (programs != null) {
              val proxyIds = setOf("operaproxy", "urnetwork", "singbox", "sing-box", "singbox-lx", "sing-box-lx", "wireproxy")
              val vpnIds = setOf("openvpn", "amneziawg", "mihomo", "mieru")
              next = next.copy(
                hotspotProxyPrograms = programs.filter { it.id in proxyIds },
                hotspotVpnPrograms = programs.filter { it.id in vpnIds },
              )
            }
            if (proxyInfo != null) {
              next = next.copy(
                proxyInfoEnabled = proxyInfo.enabled,
                proxyInfoAppsContent = proxyInfo.appsContent,
              )
            }
            if (hidingStatus != null) next = next.copy(hidingStatus = hidingStatus)
            if (blockedQuic != null) {
              next = next.copy(
                blockedQuicEnabled = blockedQuic.enabled,
                blockedQuicAppsContent = blockedQuic.appsContent,
              )
            }
            next
          }
          if (proxyInfo != null) {
            syncLsposedHidePreferences(proxyInfo.enabled, proxyInfo.appsContent)
          }
      }
      withContext(Dispatchers.Main.immediate) { onDone() }
    }
  }

  override fun refreshDaemonSettings() {
    launchIO {
      refreshDaemonSettingsNow()
    }
  }

  override fun refreshEnergySaver() {
    launchIO {
      _appUpdate.update { it.copy(energySaverBusy = true) }
      val state = fetchEnergySaverState()
      _appUpdate.update { it.copy(energySaver = state, energySaverBusy = false) }
    }
  }

  override fun saveEnergySaver(config: ApiModels.EnergySaverConfig) {
    _appUpdate.update { it.copy(energySaverBusy = true, energySaver = it.energySaver.copy(settings = config)) }
    launchIO {
      var success = true
      val state = runCatching {
        val saved = api.saveEnergySaver(config)
        runCatching { api.applyEnergySaver() }
        saved
      }.getOrElse {
        success = false
        log("ERR", "energy saver save failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_energy_saver_save_failed))
        }
        fetchEnergySaverState()
      }
      _appUpdate.update { it.copy(energySaver = state, energySaverBusy = false) }
      if (success) {
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_energy_saver_saved))
        }
      }
    }
  }

  override fun setAdvancedDaemonSetting(key: String, enabled: Boolean) {
    val safeKey = key.trim()
    _appUpdate.update { current ->
      when (safeKey) {
        "selinux_permissive_enabled" -> current.copy(selinuxPermissiveEnabled = enabled)
        "ip_forward_enabled" -> current.copy(ipForwardEnabled = enabled)
        "tproxy_enabled" -> current.copy(tproxyEnabled = enabled)
        else -> current
      }
    }

    launchIO {
      val applied = runCatching {
        when (safeKey) {
          "selinux_permissive_enabled" -> api.setAdvancedSettings(selinuxPermissiveEnabled = enabled)
          "ip_forward_enabled" -> api.setAdvancedSettings(ipForwardEnabled = enabled)
          "tproxy_enabled" -> api.setAdvancedSettings(tproxyEnabled = enabled)
          else -> api.getDaemonSettings()
        }
      }.getOrElse {
        log("ERR", "advanced setting failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_advanced_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update { current ->
        current.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          selinuxPermissiveEnabled = applied.selinuxPermissiveEnabled,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_advanced_saved))
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun syncLsposedHidePreferences(enabled: Boolean, content: String) {
    if (RemoteControlCenter.target.value != null) return
    val packages = content
      .lineSequence()
      .map { it.substringBefore('#').trim() }
      .filter { it.isNotEmpty() && it != BuildConfig.APPLICATION_ID }
      .distinct()
      .toList()
    val app = getApplication<Application>()
    val pm = app.packageManager
    val uids = packages.mapNotNull { pkg ->
      runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
          pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).uid
        } else {
          pm.getApplicationInfo(pkg, 0).uid
        }
      }.getOrNull()
    }.map { it.toString() }.toSet()

    val prefs = runCatching {
      app.getSharedPreferences(LSPOSED_HIDE_PREFS_NAME, Context.MODE_WORLD_READABLE)
    }.getOrElse { err ->
      log("WARN", "LSPosed hide prefs world-readable open failed: ${err.message ?: err}")
      app.getSharedPreferences(LSPOSED_HIDE_PREFS_NAME, Context.MODE_PRIVATE)
    }
    prefs.edit()
      .putBoolean(LSPOSED_HIDE_PREF_ENABLED, enabled)
      .putStringSet(LSPOSED_HIDE_PREF_PACKAGES, packages.toSet())
      .putStringSet(LSPOSED_HIDE_PREF_UIDS, uids)
      .putLong(LSPOSED_HIDE_PREF_UPDATED_AT, System.currentTimeMillis())
      .apply()
    log("OK", "LSPosed hide prefs synced: enabled=$enabled packages=${packages.size} uids=${uids.size}")
  }

  private suspend fun fetchProxyInfoState(): ApiModels.ProxyInfoState {
    val base = runCatching { api.getProxyInfo() }.getOrDefault(ApiModels.ProxyInfoState())
    val apps = base.appsContent.ifBlank {
      runCatching { api.getProxyInfoApps() }.getOrDefault("")
    }
    return base.copy(appsContent = apps)
  }

  private suspend fun fetchHidingStatus(): ApiModels.HidingStatus {
    return runCatching { api.getHidingStatus() }.getOrDefault(ApiModels.HidingStatus())
  }

  private suspend fun fetchBlockedQuicState(): ApiModels.ProxyInfoState {
    val base = runCatching { api.getBlockedQuic() }.getOrDefault(ApiModels.ProxyInfoState())
    val apps = base.appsContent.ifBlank {
      runCatching { api.getBlockedQuicApps() }.getOrDefault("")
    }
    return base.copy(appsContent = apps)
  }

  override fun refreshProxyInfo() {
    launchIO {
      _appUpdate.update { it.copy(proxyInfoBusy = true) }
      val state = runCatching { fetchProxyInfoState() }.getOrElse {
        log("ERR", "proxyInfo refresh failed: ${it.message ?: it}")
        ApiModels.ProxyInfoState(
          enabled = _appUpdate.value.proxyInfoEnabled,
          appsContent = _appUpdate.value.proxyInfoAppsContent,
          active = false,
        )
      }
      val hiding = fetchHidingStatus()
      _appUpdate.update {
        it.copy(
          proxyInfoEnabled = state.enabled,
          proxyInfoAppsContent = state.appsContent,
          proxyInfoBusy = false,
          hidingStatus = hiding,
        )
      }
      syncLsposedHidePreferences(state.enabled, state.appsContent)
    }
  }


  override fun refreshBlockedQuic() {
    launchIO {
      _appUpdate.update { it.copy(blockedQuicBusy = true) }
      val state = runCatching { fetchBlockedQuicState() }.getOrElse {
        log("ERR", "blockedQuic refresh failed: ${it.message ?: it}")
        ApiModels.ProxyInfoState(
          enabled = _appUpdate.value.blockedQuicEnabled,
          appsContent = _appUpdate.value.blockedQuicAppsContent,
          active = false,
        )
      }
      _appUpdate.update {
        it.copy(
          blockedQuicEnabled = state.enabled,
          blockedQuicAppsContent = state.appsContent,
          blockedQuicBusy = false,
        )
      }
    }
  }

  override fun loadAppAssignments(onDone: (ApiModels.AppAssignmentsState?) -> Unit) {
    launchIO {
      val data = runCatching { api.getAppAssignments() }.getOrElse {
        log("ERR", "app assignments load failed: ${it.message ?: it}")
        null
      }
      withContext(Dispatchers.Main.immediate) { onDone(data) }
    }
  }

  override fun setProxyInfoEnabled(enabled: Boolean) {
    val previous = _appUpdate.value.proxyInfoEnabled
    if (previous == enabled) return
    _appUpdate.update { it.copy(proxyInfoEnabled = enabled) }
    launchIO {
      val ok = runCatching {
        api.setProxyInfoEnabled(enabled) && api.applyProxyInfo()
      }.getOrElse {
        log("ERR", "proxyInfo enabled failed: ${it.message ?: it}")
        false
      }
      if (!ok) {
        _appUpdate.update { it.copy(proxyInfoEnabled = previous) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_proxyinfo_save_failed))
        }
        return@launchIO
      }
      val hiding = fetchHidingStatus()
      _appUpdate.update { it.copy(hidingStatus = hiding) }
      syncLsposedHidePreferences(enabled, _appUpdate.value.proxyInfoAppsContent)
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_proxyinfo_saved))
      }
    }
  }

  override fun saveProxyInfoApps(content: String, onDone: (Boolean) -> Unit) {
    val normalized = content
      .lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .joinToString("\n")
    val previous = _appUpdate.value.proxyInfoAppsContent
    _appUpdate.update { it.copy(proxyInfoAppsContent = normalized, proxyInfoBusy = true) }
    launchIO {
      val ok = runCatching {
        api.setProxyInfoApps(normalized)
      }.getOrElse {
        log("ERR", "proxyInfo apps save failed: ${it.message ?: it}")
        false
      }
      if (!ok) {
        _appUpdate.update { it.copy(proxyInfoAppsContent = previous, proxyInfoBusy = false) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_proxyinfo_save_failed))
          onDone(false)
        }
        return@launchIO
      }
      val hiding = fetchHidingStatus()
      _appUpdate.update { it.copy(proxyInfoAppsContent = normalized, proxyInfoBusy = false, hidingStatus = hiding) }
      syncLsposedHidePreferences(_appUpdate.value.proxyInfoEnabled, normalized)
      scheduleProxyInfoApply("apps-save")
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_proxyinfo_saved))
        onDone(true)
      }
    }
  }


  override fun saveProxyInfoAppsRemovingConflicts(content: String, onDone: (Boolean) -> Unit) {
    val normalized = content
      .lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .joinToString("\n")
    val previous = _appUpdate.value.proxyInfoAppsContent
    _appUpdate.update { it.copy(proxyInfoAppsContent = normalized, proxyInfoBusy = true) }
    launchIO {
      val ok = runCatching {
        api.saveProxyInfoAppsResolved(normalized, true)
      }.getOrElse {
        log("ERR", "proxyInfo resolve-save failed: ${it.message ?: it}")
        false
      }
      if (!ok) {
        _appUpdate.update { it.copy(proxyInfoAppsContent = previous, proxyInfoBusy = false) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_proxyinfo_save_failed))
          onDone(false)
        }
        return@launchIO
      }
      val hiding = fetchHidingStatus()
      _appUpdate.update { it.copy(proxyInfoAppsContent = normalized, proxyInfoBusy = false, hidingStatus = hiding) }
      syncLsposedHidePreferences(_appUpdate.value.proxyInfoEnabled, normalized)
      scheduleProxyInfoApply("apps-save-resolved")
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_proxyinfo_saved))
        onDone(true)
      }
    }
  }


  override fun setBlockedQuicEnabled(enabled: Boolean) {
    val previous = _appUpdate.value.blockedQuicEnabled
    if (previous == enabled) return
    _appUpdate.update { it.copy(blockedQuicEnabled = enabled) }
    launchIO {
      val ok = runCatching {
        api.setBlockedQuicEnabled(enabled) && api.applyBlockedQuic()
      }.getOrElse {
        log("ERR", "blockedQuic enabled failed: ${it.message ?: it}")
        false
      }
      if (!ok) {
        _appUpdate.update { it.copy(blockedQuicEnabled = previous) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_blockedquic_save_failed))
        }
        return@launchIO
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_blockedquic_saved))
      }
    }
  }

  override fun saveBlockedQuicApps(content: String, onDone: (Boolean) -> Unit) {
    val normalized = content
      .lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .joinToString("\n")
    val previous = _appUpdate.value.blockedQuicAppsContent
    _appUpdate.update { it.copy(blockedQuicAppsContent = normalized, blockedQuicBusy = true) }
    launchIO {
      val ok = runCatching {
        api.saveBlockedQuicApps(normalized) && api.applyBlockedQuic()
      }.getOrElse {
        log("ERR", "blockedQuic apps failed: ${it.message ?: it}")
        false
      }
      if (!ok) {
        _appUpdate.update { it.copy(blockedQuicAppsContent = previous, blockedQuicBusy = false) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_blockedquic_save_failed))
          onDone(false)
        }
        return@launchIO
      }
      _appUpdate.update { it.copy(blockedQuicAppsContent = normalized, blockedQuicBusy = false) }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_blockedquic_saved))
        onDone(true)
      }
    }
  }

  override fun setProtectorMode(mode: String) {
    val safe = when (mode.trim().lowercase()) {
      "on", "off", "auto" -> mode.trim().lowercase()
      else -> "off"
    }
    _appUpdate.update { it.copy(protectorMode = safe) }
    launchIO {
      val applied = runCatching { api.setProtectorMode(safe) }.getOrElse {
        log("ERR", "protector mode failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_protector_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_protector_saved))
      }
    }
  }

  override fun setHotspotT2sEnabled(enabled: Boolean) {
    _appUpdate.update {
      it.copy(
        hotspotT2sEnabled = enabled,
        ipForwardEnabled = if (enabled) true else it.ipForwardEnabled,
        hotspotMode = "proxy",
        hotspotProgram = "",
        hotspotProfile = "",
        hotspotT2sTarget = "",
        hotspotT2sSingboxProfile = "",
        hotspotT2sSingboxLxProfile = "",
        hotspotT2sWireproxyProfile = "",
      )
    }

    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock {
          if (enabled) api.setHotspotMode("proxy") else api.setHotspotT2s(
            enabled = false,
            target = "",
            singboxProfile = "",
            wireproxyProfile = "",
          )
        }
      }.getOrElse {
        log("ERR", "hotspot toggle failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }

  override fun setHotspotMode(mode: String) {
    val safeMode = if (mode.trim().lowercase() == "vpn") "vpn" else "proxy"
    _appUpdate.update {
      it.copy(
        hotspotT2sEnabled = true,
        ipForwardEnabled = true,
        hotspotMode = safeMode,
        hotspotProgram = "",
        hotspotProfile = "",
        hotspotT2sTarget = "",
        hotspotT2sSingboxProfile = "",
        hotspotT2sSingboxLxProfile = "",
        hotspotT2sWireproxyProfile = "",
      )
    }
    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotMode(safeMode) }
      }.getOrElse {
        log("ERR", "hotspot mode failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) { toast(str(R.string.settings_hotspot_save_failed)) }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
    }
  }

  override fun setHotspotSelection(mode: String, program: String, profile: String) {
    val safeMode = if (mode.trim().lowercase() == "vpn") "vpn" else "proxy"
    val safeProgram = program.trim().lowercase()
    val safeProfile = profile.trim()
    val proxyTarget = if (safeMode == "proxy") safeProgram else ""
    _appUpdate.update {
      it.copy(
        hotspotT2sEnabled = true,
        ipForwardEnabled = true,
        hotspotMode = safeMode,
        hotspotProgram = safeProgram,
        hotspotProfile = safeProfile,
        hotspotT2sTarget = proxyTarget,
        hotspotT2sSingboxProfile = if (proxyTarget == "singbox") safeProfile else "",
        hotspotT2sSingboxLxProfile = if (proxyTarget == "singbox-lx") safeProfile else "",
        hotspotT2sWireproxyProfile = if (proxyTarget == "wireproxy") safeProfile else "",
      )
    }
    val needsProfile = safeMode == "vpn" || safeProgram == "singbox" || safeProgram == "singbox-lx" || safeProgram == "wireproxy"
    if (needsProfile && safeProfile.isBlank()) return
    if (safeProgram.isBlank()) return
    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotSelection(safeMode, safeProgram, safeProfile) }
      }.getOrElse {
        log("ERR", "hotspot selection failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) { toast(str(R.string.settings_hotspot_save_failed)) }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) { toast(str(R.string.settings_hotspot_saved)) }
    }
  }

  override fun setHotspotT2sTarget(target: String) {
    val safeTarget = when (target.trim().lowercase()) {
      "operaproxy", "singbox", "singbox-lx", "wireproxy" -> target.trim().lowercase()
      else -> ""
    }
    val enabled = _appUpdate.value.hotspotT2sEnabled
    val singboxProfile = if (safeTarget == "singbox") _appUpdate.value.hotspotT2sSingboxProfile else ""
    val singboxLxProfile = if (safeTarget == "singbox-lx") _appUpdate.value.hotspotT2sSingboxLxProfile else ""
    val wireproxyProfile = if (safeTarget == "wireproxy") _appUpdate.value.hotspotT2sWireproxyProfile else ""
    _appUpdate.update {
      it.copy(
        hotspotT2sTarget = safeTarget,
        hotspotT2sSingboxProfile = singboxProfile,
        hotspotT2sSingboxLxProfile = singboxLxProfile,
        hotspotT2sWireproxyProfile = wireproxyProfile,
      )
    }

    if (!enabled || safeTarget.isBlank()) {
      return
    }
    if (safeTarget == "singbox" || safeTarget == "singbox-lx" || safeTarget == "wireproxy") {
      return
    }

    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotSelection("proxy", safeTarget, "") }
      }.getOrElse {
        log("ERR", "hotspot t2s target failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }

  override fun setHotspotT2sSingboxProfile(profile: String) {
    val safeProfile = profile.trim()
    val enabled = _appUpdate.value.hotspotT2sEnabled
    _appUpdate.update {
      it.copy(
        hotspotT2sTarget = "singbox",
        hotspotT2sSingboxProfile = safeProfile,
        hotspotT2sWireproxyProfile = "",
      )
    }
    if (!enabled || safeProfile.isBlank()) {
      return
    }
    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotSelection("proxy", "singbox", safeProfile) }
      }.getOrElse {
        log("ERR", "hotspot sing-box profile failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }

  override fun setHotspotT2sWireproxyProfile(profile: String) {
    val safeProfile = profile.trim()
    val enabled = _appUpdate.value.hotspotT2sEnabled
    _appUpdate.update {
      it.copy(
        hotspotT2sTarget = "wireproxy",
        hotspotT2sSingboxProfile = "",
        hotspotT2sSingboxLxProfile = "",
        hotspotT2sWireproxyProfile = safeProfile,
      )
    }
    if (!enabled || safeProfile.isBlank()) {
      return
    }
    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotSelection("proxy", "wireproxy", safeProfile) }
      }.getOrElse {
        log("ERR", "hotspot wireproxy profile failed: ${it.message ?: it}")
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        refreshDaemonSettings()
        return@launchIO
      }
      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }

  override fun setHotspotT2sCaptureAll(enabled: Boolean) {
    val previous = _appUpdate.value.hotspotT2sCaptureAll
    if (previous == enabled) return

    _appUpdate.update { it.copy(hotspotT2sCaptureAll = enabled) }

    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setHotspotT2sCaptureAll(enabled) }
      }.getOrElse {
        log("ERR", "hotspot capture-all failed: ${it.message ?: it}")
        _appUpdate.update { it.copy(hotspotT2sCaptureAll = previous) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        return@launchIO
      }

      _appUpdate.update {
        it.copy(
          protectorMode = applied.protectorMode,
          hotspotT2sEnabled = applied.hotspotT2sEnabled,
          hotspotMode = applied.hotspotMode,
          hotspotProgram = applied.hotspotProgram,
          hotspotProfile = applied.hotspotProfile,
          hotspotT2sTarget = applied.hotspotT2sTarget,
          hotspotT2sSingboxProfile = applied.hotspotT2sSingboxProfile,
          hotspotT2sSingboxLxProfile = applied.hotspotT2sSingboxLxProfile,
          hotspotT2sWireproxyProfile = applied.hotspotT2sWireproxyProfile,
          hotspotT2sCaptureAll = applied.hotspotT2sCaptureAll,
          selinuxPermissiveEnabled = applied.selinuxPermissiveEnabled,
          ipForwardEnabled = applied.ipForwardEnabled,
          tproxyEnabled = applied.tproxyEnabled,
        )
      }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }

  override fun setCaptivePortalEnabled(enabled: Boolean) {
    val previous = _appUpdate.value.captivePortalEnabled
    if (previous == enabled) return

    _appUpdate.update { it.copy(captivePortalEnabled = enabled) }

    launchIO {
      val applied = runCatching {
        hotspotSettingsMutex.withLock { api.setCaptivePortalEnabled(enabled) }
      }.getOrElse {
        log("ERR", "captive portal toggle failed: ${it.message ?: it}")
        _appUpdate.update { it.copy(captivePortalEnabled = previous) }
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_hotspot_save_failed))
        }
        return@launchIO
      }

      _appUpdate.update { it.copy(captivePortalEnabled = applied.captivePortalEnabled) }
      withContext(Dispatchers.Main.immediate) {
        toast(str(R.string.settings_hotspot_saved))
      }
    }
  }


  override fun resetModuleIdentifier() {
    if (_rootState.value != RootState.GRANTED) return
    if (_appUpdate.value.resettingModuleIdentifier) return

    launchIO {
      val serviceWasRunning = runCatching { api.getStatus() }
        .map { ApiModels.isServiceOn(it) }
        .getOrElse { ApiModels.isServiceOn(_uiState.value.status) }

      if (!serviceWasRunning) {
        val removed = root.execRootSh("rm -f ${shQuote(moduleIdentifierFlagPath)} 2>/dev/null || true")
        if (removed.isSuccess) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_done))
          }
        } else {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_failed))
          }
        }
        return@launchIO
      }

      _appUpdate.update { it.copy(resettingModuleIdentifier = true) }
      try {
        val stopOk = runCatching { api.stopService() }.getOrDefault(false)
        if (!stopOk) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_failed))
          }
          return@launchIO
        }

        val waitStart = System.currentTimeMillis()
        val waitTimeoutMs = 30_000L
        val pollMs = 1_000L
        var stoppedAt: Long? = null
        while (System.currentTimeMillis() - waitStart < waitTimeoutMs) {
          currentCoroutineContext().ensureActive()
          val report = runCatching { api.getStatus() }.getOrNull()
          if (report != null && !ApiModels.isServiceOn(report)) {
            stoppedAt = System.currentTimeMillis()
            break
          }
          delay(pollMs)
        }
        if (stoppedAt == null) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_failed))
          }
          return@launchIO
        }

        val removed = root.execRootSh("rm -f ${shQuote(moduleIdentifierFlagPath)} 2>/dev/null || true")
        if (!removed.isSuccess) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_failed))
          }
          return@launchIO
        }

        val elapsedSinceStopped = System.currentTimeMillis() - (stoppedAt ?: System.currentTimeMillis())
        val coolDownMs = 5_000L
        if (elapsedSinceStopped < coolDownMs) {
          delay(coolDownMs - elapsedSinceStopped)
        }

        val started = runCatching { api.startService() }.getOrDefault(false)
        if (!started) {
          withContext(Dispatchers.Main.immediate) {
            toast(str(R.string.settings_reset_identifier_failed))
          }
          return@launchIO
        }

        root.setCachedServiceOn(true)
        withContext(Dispatchers.Main.immediate) {
          toast(str(R.string.settings_reset_identifier_done))
        }
      } finally {
        _appUpdate.update { it.copy(resettingModuleIdentifier = false) }
        refreshStatus()
      }
    }
  }

  override fun checkAppUpdateNow() {
    maybeCheckAppUpdate(force = true)
  }

  override fun dismissAppUpdateBanner() {
    _appUpdate.update { it.dismissApkUpdateBanner() }
  }

  override fun startAppUpdateDownload() {
    val state = _appUpdate.value
    val cachedUrl = state.downloadUrl
    val releaseTag = state.releaseTag
    val url = when {
      cachedUrl.isNullOrBlank() -> null
      !releaseTag.isNullOrBlank() -> releaseApkUrl(releaseTag)
      isExpectedReleaseApkUrl(cachedUrl) -> cachedUrl
      else -> null
    }
    if (url != cachedUrl) {
      root.setCachedAppUpdateDownloadUrl(url)
      _appUpdate.update { it.copy(downloadUrl = url) }
    }
    val releaseUrl = state.releaseHtmlUrl ?: "https://github.com/GAME-OVER-op/ZDT-D/releases"
    if (url.isNullOrBlank()) {
      if (_appUpdate.value.releaseBuild.status !in setOf(AppReleaseBuildStatus.PREPARING, AppReleaseBuildStatus.FAILED)) {
        _appUpdateEvents.tryEmit(AppUpdateEvent.OpenUrl(releaseUrl))
      }
      return
    }

    if (_appUpdate.value.downloading) return

    appUpdateDownloadJob?.cancel()
    appUpdateDownloadJob = viewModelScope.launch(Dispatchers.IO + ceh) {
      updateDownloadUi(downloading = true, percent = 0, speedBps = 0, path = null, err = null)
      try {
        val path = downloadLatestApk(url)
        if (!currentCoroutineContext().isActive) return@launch
        if (path.isNullOrBlank()) {
          runCatching { File(ctx.cacheDir, "zdt_app_update.apk").delete() }
          updateDownloadUi(downloading = false, percent = 0, speedBps = 0, path = null, err = str(R.string.mv_auto_075))
          return@launch
        }
        updateDownloadUi(downloading = false, percent = 100, speedBps = 0, path = path, err = null)

        if (canRequestPackageInstalls()) {
          _appUpdateEvents.tryEmit(AppUpdateEvent.InstallApk(path))
        } else {
          _appUpdate.update { it.copy(needsUnknownSourcesPermission = true) }
        }
      } catch (_: CancellationException) {
        runCatching { File(ctx.cacheDir, "zdt_app_update.apk").delete() }
        updateDownloadUi(downloading = false, percent = 0, speedBps = 0, path = null, err = null)
      } catch (e: Throwable) {
        runCatching { File(ctx.cacheDir, "zdt_app_update.apk").delete() }
        updateDownloadUi(downloading = false, percent = 0, speedBps = 0, path = null, err = str(R.string.mv_error_with_detail, (e.message ?: e.toString())))
      }
    }
  }

  override fun cancelAppUpdateDownload() {
    appUpdateDownloadJob?.cancel()
    appUpdateDownloadJob = null
    clearDownloadedUpdateApk()
    _appUpdate.update { it.copy(downloading = false, downloadPercent = 0, downloadSpeedBytesPerSec = 0, errorText = null) }
  }

  override fun requestUnknownSourcesPermission() {
    _appUpdate.update { it.copy(needsUnknownSourcesPermission = false) }
    _appUpdateEvents.tryEmit(AppUpdateEvent.OpenUnknownSourcesSettings)
  }

  override fun declineUnknownSourcesPermission() {
    val releaseUrl = _appUpdate.value.releaseHtmlUrl ?: "https://github.com/GAME-OVER-op/ZDT-D/releases"
    clearDownloadedUpdateApk()
    _appUpdate.update { it.copy(bannerVisible = false, errorText = null) }
    _appUpdateEvents.tryEmit(AppUpdateEvent.OpenUrl(releaseUrl))
  }

  override fun onUnknownSourcesPermissionResult(granted: Boolean) {
    val fullRootFallbackPath = pendingFullRootFallbackApkPath
    if (!fullRootFallbackPath.isNullOrBlank()) {
      pendingFullRootFallbackApkPath = null
      val apk = File(fullRootFallbackPath)
      if (granted && apk.isFile && apk.length() > 0L) {
        _appUpdateEvents.tryEmit(AppUpdateEvent.InstallApk(fullRootFallbackPath))
      } else {
        apk.delete()
        _setup.update {
          it.copy(
            showOnlineModuleVersionMismatchDialog = true,
            onlineModuleFullApkDownloading = false,
            onlineModuleFullApkDownloadPercent = 0,
            onlineModuleFullApkError = str(R.string.permission_required_body),
          )
        }
      }
      return
    }

    val releaseUrl = _appUpdate.value.releaseHtmlUrl ?: "https://github.com/GAME-OVER-op/ZDT-D/releases"
    val path = _appUpdate.value.downloadedPath
    _appUpdate.update { it.copy(needsUnknownSourcesPermission = false) }

    if (granted && !path.isNullOrBlank()) {
      _appUpdateEvents.tryEmit(AppUpdateEvent.InstallApk(path))
    } else {
      clearDownloadedUpdateApk()
      _appUpdate.update { it.copy(bannerVisible = false, errorText = null) }
      _appUpdateEvents.tryEmit(AppUpdateEvent.OpenUrl(releaseUrl))
    }
  }

  override fun onPostNotificationsPermissionResult(granted: Boolean) {
    val pending = pendingEnableDaemonNotification
    pendingEnableDaemonNotification = false
    if (!pending) return

    if (granted) {
      root.setDaemonStatusNotificationEnabled(true)
      _appUpdate.update { it.copy(daemonStatusNotificationEnabled = true) }
      toast(str(R.string.mv_auto_076))
    } else {
      root.setDaemonStatusNotificationEnabled(false)
      _appUpdate.update { it.copy(daemonStatusNotificationEnabled = false) }
      toast(str(R.string.mv_auto_077))
    }
  }




  private suspend fun rootPathExists(path: String): Boolean {
    val r = root.execRootSh("test -e ${shQuote(path)}")
    return r.isSuccess
  }

  private suspend fun listSubdirs(parent: String): List<String> {
    val script = "find ${shQuote(parent)} -mindepth 1 -maxdepth 1 -type d 2>/dev/null || true"
    val r = root.execRootSh(script)
    val out = (r.out + r.err).joinToString("\n")
    return out.lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .toList()
  }

  private suspend fun duKb(path: String): Long {
    val script = "set -- $(du -sk ${shQuote(path)} 2>/dev/null); echo ${'$'}{1:-0}"
    val r = root.execRootSh(script)
    val s = r.out.joinToString("\n").trim()
    return s.toLongOrNull() ?: 0L
  }

  private fun detectDeviceInfo(): DeviceInfo {
    val cpu = detectCpuName()
    val ram = getTotalRamMb()
    return DeviceInfo(cpuName = cpu, totalRamMb = ram.takeIf { it > 0 })
  }

  private fun getTotalRamMb(): Long {
    return try {
      val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val mi = ActivityManager.MemoryInfo()
      am.getMemoryInfo(mi)
      (mi.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
    } catch (_: Throwable) {
      0L
    }
  }

  private fun detectCpuName(): String {
    val socModel = tryGetBuildField("SOC_MODEL") ?: getProp("ro.soc.model")
    val socMfr = tryGetBuildField("SOC_MANUFACTURER") ?: getProp("ro.soc.manufacturer")

    val modelClean = socModel?.trim().orEmpty()
    val mfrClean = socMfr?.trim().orEmpty()
    if (modelClean.isNotBlank() && !modelClean.equals("unknown", ignoreCase = true)) {
      return if (mfrClean.isNotBlank() && !modelClean.contains(mfrClean, ignoreCase = true)) {
        "$mfrClean $modelClean".trim()
      } else {
        modelClean
      }
    }

    readCpuInfoLine("Hardware")?.let { return it }
    readCpuInfoLine("model name")?.let { return it }
    readCpuInfoLine("Processor")?.let { return it }

    val hw = Build.HARDWARE?.trim().orEmpty()
    return hw.ifBlank { str(R.string.stats_unknown_cpu) }
  }

  private fun tryGetBuildField(fieldName: String): String? {
    return try {
      val f = Build::class.java.getDeclaredField(fieldName)
      (f.get(null) as? String)?.takeIf { it.isNotBlank() && it != "UNKNOWN" }
    } catch (_: Throwable) {
      null
    }
  }

  private fun getProp(name: String): String? {
    val candidates = listOf("/system/bin/getprop", "getprop")
    for (bin in candidates) {
      try {
        val p = ProcessBuilder(bin, name).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        if (out.isNotBlank()) return out
      } catch (_: Throwable) {
        // ignore
      }
    }
    return null
  }

  private fun readCpuInfoLine(key: String): String? {
    return try {
      val text = runCatching { File("/proc/cpuinfo").readText() }.getOrNull() ?: return null
      text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith(key, ignoreCase = true) && it.contains(":") }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
      null
    }
  }
}
