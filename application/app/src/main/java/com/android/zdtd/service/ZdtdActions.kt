package com.android.zdtd.service

import com.android.zdtd.service.api.ApiModels
import com.android.zdtd.service.components.ToolReleaseUi
import com.android.zdtd.service.io.StrategicUploadResult
import com.android.zdtd.service.io.VpnConfigFile
import org.json.JSONObject

/**
 * UI -> ViewModel actions.
 * (Kept as interface so UI code stays clean and testable.)
 */
interface ZdtdActions {
  // ----- Setup / installer -----
  fun acceptWelcome()
  fun beginModuleInstall()
  fun confirmManualInstall()
  fun dismissManualInstallDialog()
  fun continueAfterInstall()
  fun refreshInstallConflicts()
  fun setInstallConflictMarked(modulePath: String, checked: Boolean)
  fun refreshZygiskInstallMarker()
  fun refreshPreserveWorkingFolder()
  fun setPreserveWorkingFolder(enabled: Boolean)
  fun refreshInstallComponentSelection()
  fun setInstallComponentSelected(componentId: String, selected: Boolean)
  fun requestSetInstallZygisk(enabled: Boolean)
  fun confirmInstallZygisk()
  fun dismissInstallZygiskConfirm()
  fun dismissZygiskInstallRecoveryDialog()
  fun dismissMetamoduleInstallBlockedDialog()
  fun retryInstallWithoutZygisk()
  fun downloadFullRootApkForMismatchedModule()
  fun dismissOnlineModuleVersionMismatchDialog()

  /** Remove module and uninstall the app (with reboot after uninstall). */
  fun beginModuleRemoval()
  fun rebootNow()


  // ----- Backup / Restore (working_folder) -----
  /** Refresh list of local backups from /storage/emulated/0/ZDT-D_Backups. */
  fun refreshBackups()

  /** Create a new backup of /data/adb/modules/ZDT-D/working_folder (directories only). */
  fun createBackup()

  /** Request importing a backup from a document provider (SAF). */
  fun requestBackupImport()

  /** Called after SAF returns a URI (or null if cancelled). */
  fun onBackupImportResult(uri: android.net.Uri?)

  /** Called when Android opens a .zdtb backup file with this app. */
  fun onExternalBackupOpen(uri: android.net.Uri)

  /** Apply the validated backup opened from Android file manager. */
  fun confirmExternalBackupRestore()

  /** Cancel applying the backup opened from Android file manager. */
  fun dismissExternalBackupRestore()

  /** Restore (apply) the selected backup file. */
  fun restoreBackup(name: String, ignoreVersionCode: Boolean = false)

  /** Delete the selected backup file. */
  fun deleteBackup(name: String)

  /** Share the selected backup file via Android Sharesheet. */
  fun shareBackup(name: String)

  /** Close the backup progress dialog after completion/error. */
  fun closeBackupProgress()


  // ----- Program updates (zapret / zapret2 / mihomo / mieru / opera-proxy via GitHub) -----
  /** Check zapret (nfqws) installed/latest versions. Safe while the service is running. */
  fun checkZapretNow()

  /** Download and atomically install selected/latest zapret (nfqws). */
  fun updateZapretNow()

  /** Check zapret2 (nfqws2 + lua) installed/latest versions. Safe while the service is running. */
  fun checkZapret2Now()

  /** Download and install selected/latest zapret2 (nfqws2 + lua). */
  fun updateZapret2Now()

  /** Check mihomo installed/latest versions. Safe while the service is running. */
  fun checkMihomoNow()

  /** Download and atomically install selected/latest mihomo. */
  fun updateMihomoNow()

  /** Check mieru installed/latest versions. Safe while the service is running. */
  fun checkMieruNow()

  /** Download and atomically install selected/latest mieru. */
  fun updateMieruNow()

  /** Check opera-proxy installed/latest versions. Safe while the service is running. */
  fun checkOperaProxyNow()

  /** Download and atomically install selected/latest opera-proxy. */
  fun updateOperaProxyNow()

  /** Check every supported tool. Failures stay local to their cards. */
  fun checkAllProgramUpdates()

  /** Update every tool whose update was successfully discovered. */
  fun updateAllProgramUpdates()

  /** Load the full list of zapret releases (for selecting a specific version). */
  fun loadZapretReleases()

  /** Load the full list of zapret2 releases (for selecting a specific version). */
  fun loadZapret2Releases()

  /** Load the full list of mihomo releases (for selecting a specific version). */
  fun loadMihomoReleases()

  /** Load the full list of mieru releases (for selecting a specific version). */
  fun loadMieruReleases()

  /** Load the full list of opera-proxy releases (for selecting a specific version). */
  fun loadOperaProxyReleases()

  /** Set a specific target release for zapret. Pass nulls to use Latest. */
  fun selectZapretRelease(version: String?, downloadUrl: String?)

  /** Set a specific target release for zapret2. Pass nulls to use Latest. */
  fun selectZapret2Release(version: String?, downloadUrl: String?)

  /** Set a specific target release for mihomo. Pass nulls to use Latest. */
  fun selectMihomoRelease(version: String?, downloadUrl: String?)

  /** Set a specific target release for mieru. Pass nulls to use Latest. */
  fun selectMieruRelease(version: String?, downloadUrl: String?)

  /** Set a specific target release for opera-proxy. Pass nulls to use Latest. */
  fun selectOperaProxyRelease(version: String?, downloadUrl: String?)

  /** Reset transient errors/progress in program update UI. */
  fun resetProgramUpdatesUi()


  /**
   * Called when the app detects an outdated or suspicious module version.
   * Opens the installer flow.
   */
  fun openModuleInstaller()

  /** Expand the bundled module update question from the compact startup build card. */
  fun showUpdatePrompt()

  /** Collapse the optional update question back into the compact startup build card. */
  fun dismissUpdatePrompt()

  /** Retry the daemon startup handshake shown after app launch. */
  fun retryDaemonStartup()

  /** Restart the local daemon when its API is unavailable. */
  fun startDaemonManually()

  fun retryRoot()
  fun openRemoteSetup()
  fun exitRemoteControl()
  fun toggleService()
  fun refreshStatus()
  fun refreshPrograms()
  fun refreshOptionalTools()
  fun installTgWsProxy()
  fun removeTgWsProxy()
  fun installSingBoxLx()
  fun removeSingBoxLx()
  fun installRootComponent(componentId: String)
  fun removeRootComponent(componentId: String)
  fun clearLogs()

  /**
   * Read daemon log file tail (root).
   * The UI uses this for the Home screen logs card.
   */
  fun refreshDaemonLog()

  fun setProgramEnabled(programId: String, enabled: Boolean, onDone: (Boolean) -> Unit = {})
  fun setProfileEnabled(programId: String, profile: String, enabled: Boolean, onDone: (Boolean) -> Unit = {})
  fun deleteProfile(programId: String, profile: String, onDone: (Boolean) -> Unit = {})

  /** Clear downloaded Mihomo dashboard UI files for one profile. */
  fun clearMihomoProfileUi(profile: String, onDone: (Boolean) -> Unit = {})

  /**
   * Create the next profile for a program (server chooses the name).
   * Returns the created profile name (if detected), otherwise null.
   */
  fun createNextProfile(programId: String, onDone: (String?) -> Unit = {})

  /**
   * Create a profile with explicit name.
   * Returns the created profile name (if detected), otherwise null.
   */
  fun createNamedProfile(programId: String, profile: String, onDone: (String?) -> Unit = {})

  /** Create a sing-box server inside a specific profile. */
  fun createSingBoxServer(profile: String, server: String, onDone: (String?) -> Unit = {})

  /** Delete a sing-box server inside a specific profile. */
  fun deleteSingBoxServer(profile: String, server: String, onDone: (Boolean) -> Unit = {})

  /** Create a server for either the standard sing-box or optional sing-box-lx backend. */
  fun createSingBoxServer(programId: String, profile: String, server: String, onDone: (String?) -> Unit = {})

  /** Delete a server for either the standard sing-box or optional sing-box-lx backend. */
  fun deleteSingBoxServer(programId: String, profile: String, server: String, onDone: (Boolean) -> Unit = {})


  /** Validate a generated config with the installed sing-box-lx binary before saving it. */
  fun validateSingBoxLxConfig(configText: String, onDone: (String?) -> Unit = {})

  /** Create a hysteria2 server inside a specific profile. */
  fun createHysteria2Server(profile: String, server: String, onDone: (String?) -> Unit = {})

  /** Delete a hysteria2 server inside a specific profile. */
  fun deleteHysteria2Server(profile: String, server: String, onDone: (Boolean) -> Unit = {})

  /** Create a wireproxy server inside a specific profile. */
  fun createWireProxyServer(profile: String, server: String, onDone: (String?) -> Unit = {})

  /** Delete a wireproxy server inside a specific profile. */
  fun deleteWireProxyServer(profile: String, server: String, onDone: (Boolean) -> Unit = {})

  /** Upload one file into myprogram profile bin/. */
  fun uploadMyProgramBin(profile: String, filename: String, file: java.io.File, onDone: (Boolean) -> Unit = {})

  /** Delete one file from myprogram profile bin/. */
  fun deleteMyProgramBin(profile: String, filename: String, onDone: (Boolean) -> Unit = {})

  /** Apply or restart the myprogram profile. */
  fun applyMyProgramProfile(profile: String, onDone: (Boolean) -> Unit = {})

  /** Upload client.ovpn into an OpenVPN profile. */
  fun uploadOpenVpnConfig(profile: String, filename: String, file: java.io.File, onDone: (Boolean) -> Unit = {})

  /** Upload client.conf into an AmneziaWG profile. */
  fun uploadAmneziaWgConfig(profile: String, filename: String, file: java.io.File, onDone: (Boolean) -> Unit = {})

  /** Stage and upload selected config text on IO, retaining the file until the transport finishes. */
  suspend fun uploadVpnConfigText(profile: String, fileType: VpnConfigFile, text: String): Boolean

  fun loadText(path: String, onDone: (String?) -> Unit)
  fun saveText(path: String, content: String, onDone: (Boolean) -> Unit)

  /**
   * Save an app list after removing selected packages from inactive conflicting app lists.
   * removalsByPath maps source app-list API paths to packages that must be removed there.
   * A false result means the move was not confirmed; separate daemon writes are not atomic.
   */
  fun saveAppListResolvingConflicts(
    targetPath: String,
    targetContent: String,
    removalsByPath: Map<String, Set<String>>,
    onDone: (Boolean) -> Unit,
  )

  /** Root-only: read a text file from filesystem (e.g. /data/adb/...). */
  fun loadRootTextFile(path: String, onDone: (String?) -> Unit)

  /** Root-only: write a text file to filesystem (e.g. /data/adb/...). */
  fun saveRootTextFile(path: String, content: String, onDone: (Boolean) -> Unit)

  fun loadJsonData(path: String, onDone: (JSONObject?) -> Unit)
  fun saveJsonData(path: String, obj: JSONObject, onDone: (Boolean) -> Unit)
  fun saveJsonResult(path: String, obj: JSONObject, onDone: (JSONObject) -> Unit)
  fun postJsonData(path: String, obj: JSONObject = JSONObject(), onDone: (Boolean) -> Unit = {})
  fun postJsonResult(path: String, obj: JSONObject = JSONObject(), onDone: (JSONObject?) -> Unit)
  fun deleteJsonPath(path: String, onDone: (Boolean) -> Unit = {})

  /** Query installed binaries for their own version strings. */
  fun readBinaryVersions(componentId: String, onDone: (Map<String, String>) -> Unit)

  /** Load upstream GitHub releases for a tool, filtered for this device ABI. */
  fun loadToolReleases(componentId: String, onDone: (List<ToolReleaseUi>, String?) -> Unit)

  /** Download, verify, extract and install a selected upstream release. */
  fun installToolRelease(
    componentId: String,
    release: ToolReleaseUi,
    onProgress: (Int, String) -> Unit,
    onDone: (Boolean, String?) -> Unit,
  )

  fun loadTrafficRules(onDone: (ApiModels.TrafficReport?) -> Unit)

  fun loadConstructionProxyEndpoints(onDone: (List<ApiModels.ConstructionProxyEndpointCandidate>?) -> Unit)
  fun releaseConstructionProxyEndpoint(candidate: ApiModels.ConstructionProxyEndpointCandidate, onDone: (ApiModels.ConstructionReleaseEndpointResult?) -> Unit)

  // ----- Strategic files (zapret / zapret2) -----
  /** List files in strategic/<dir>. dir: list | bin | lua */
  fun listStrategicFiles(dir: String, onDone: (List<String>?) -> Unit)

  /** Read text file from strategic/<dir>/<filename>. dir: list | lua */
  fun loadStrategicText(dir: String, filename: String, onDone: (String?) -> Unit)

  /** Create/overwrite text file in strategic/<dir>/<filename>. dir: list | lua */
  fun saveStrategicText(dir: String, filename: String, content: String, onDone: (Boolean) -> Unit)

  /** Delete file in strategic/<dir>/<filename>. dir: list | bin | lua */
  fun deleteStrategicFile(dir: String, filename: String, onDone: (Boolean) -> Unit)

  /** Upload file into strategic/<dir> via multipart. dir: list | bin | lua */
  fun uploadStrategicFile(dir: String, filename: String, bytes: ByteArray, onDone: (Boolean) -> Unit)

  /** Read a picked document on IO and upload it. A null text limit selects the binary path. */
  suspend fun uploadPickedStrategicFile(dir: String, uri: android.net.Uri, textLimitBytes: Int?): StrategicUploadResult

  // ----- Strategic variants (prebuilt strategies -> apply to profile config) -----
  /** List prebuilt strategy variants for a program: nfqws|nfqws2|dpitunnel|byedpi */
  fun listStrategicVariants(programId: String, onDone: (List<com.android.zdtd.service.api.ApiModels.StrategyVariant>?) -> Unit)

  /** Apply a prebuilt strategy file to a profile (overwrites config/config.txt). */
  fun applyStrategicVariant(programId: String, profile: String, file: String, onDone: (Boolean) -> Unit)

  // ----- App update (GitHub) -----
  /** Enable/disable background update checks for the app. */
  fun setAppUpdateChecksEnabled(enabled: Boolean)

  /** Show/hide the app-owned notification about daemon status (running/stopped). */
  fun setDaemonStatusNotificationsEnabled(enabled: Boolean)

  /** Set app UI language: auto or one of the supported BCP-47 language tags. */
  fun setAppLanguageMode(mode: String)

  /** Set app theme mode: system | light | dark. */
  fun setThemeMode(mode: String)

  /** Reload all settings-screen data in one coordinated refresh. */
  fun refreshSettings(onDone: () -> Unit = {})

  /** Reload daemon settings used by the settings sheet. */
  fun refreshDaemonSettings()

  /** Reload proxyInfo settings used by the settings sheet. */
  fun refreshProxyInfo()

  /** Load current app assignments across program lists and proxyInfo. */
  fun loadAppAssignments(onDone: (com.android.zdtd.service.api.ApiModels.AppAssignmentsState?) -> Unit)

  /** Enable/disable port scan protection. */
  fun setProxyInfoEnabled(enabled: Boolean)

  /** Save selected app package names for port scan protection and apply changes. */
  fun saveProxyInfoApps(content: String, onDone: (Boolean) -> Unit = {})

  /** Save proxyInfo apps after removing conflicts from program lists on the daemon side. */
  fun saveProxyInfoAppsRemovingConflicts(content: String, onDone: (Boolean) -> Unit = {})

  /** Reload blocked QUIC settings used by the settings sheet. */
  fun refreshBlockedQuic()

  /** Enable/disable blocking QUIC for selected apps. */
  fun setBlockedQuicEnabled(enabled: Boolean)

  /** Save selected app package names for QUIC blocking and apply changes. */
  fun saveBlockedQuicApps(content: String, onDone: (Boolean) -> Unit = {})

  /** Set module protector mode: off | on | auto. */
  fun setProtectorMode(mode: String)

  /** Reload advanced energy saver settings. */
  fun refreshEnergySaver()

  /** Save advanced energy saver settings and apply CPU affinity immediately. */
  fun saveEnergySaver(config: com.android.zdtd.service.api.ApiModels.EnergySaverConfig)

  /** Toggle advanced daemon/system setting by API field name. */
  fun setAdvancedDaemonSetting(key: String, enabled: Boolean)

  /** Enable/disable hotspot routing. Enabling starts with an empty program/profile selection. */
  fun setHotspotT2sEnabled(enabled: Boolean)

  /** Choose hotspot mode: proxy | vpn. */
  fun setHotspotMode(mode: String)

  /** Choose the single hotspot backend program/profile for the selected mode. */
  fun setHotspotSelection(mode: String, program: String, profile: String = "")

  /** Choose which program receives hotspot traffic: operaproxy | singbox | wireproxy. */
  fun setHotspotT2sTarget(target: String)

  /** Choose which sing-box profile receives hotspot traffic when sing-box is selected. */
  fun setHotspotT2sSingboxProfile(profile: String)

  /** Choose which wireproxy profile receives hotspot traffic when wireproxy is selected. */
  fun setHotspotT2sWireproxyProfile(profile: String)

  /** Capture all hotspot TCP traffic instead of bypassing known reverse-proxy service ports. */
  fun setHotspotT2sCaptureAll(enabled: Boolean)

  /** Toggle the captive authorization portal for hotspot clients (proxy mode). */
  fun setCaptivePortalEnabled(enabled: Boolean)

  /** Remove working_folder/flag.sha256 and restart the daemon when needed. */
  fun resetModuleIdentifier()

  /** Trigger an immediate update check (ignores the 12h cooldown). */
  fun checkAppUpdateNow()

  /** Hide the update banner. */
  fun dismissAppUpdateBanner()

  /** Start downloading the latest APK and then request installation. */
  fun startAppUpdateDownload()

  /** Cancel an in-progress APK download. */
  fun cancelAppUpdateDownload()

  /** User chose to request "install unknown apps" permission. */
  fun requestUnknownSourcesPermission()

  /** User declined to grant permission / online install; fallback to browser. */
  fun declineUnknownSourcesPermission()

  /** Called after returning from the unknown-sources settings screen. */
  fun onUnknownSourcesPermissionResult(granted: Boolean)

  /** Called after the POST_NOTIFICATIONS runtime permission request (Android 13+). */
  fun onPostNotificationsPermissionResult(granted: Boolean)

  /** Hint from UI for screen-aware polling/throttling. */
  fun setActiveMainTab(tab: String)
}
