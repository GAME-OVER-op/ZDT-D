package com.android.zdtd.service.vps

import java.util.UUID

enum class VpsReachability { UNKNOWN, CHECKING, ONLINE, OFFLINE }

enum class VpsAuthType { PASSWORD, PRIVATE_KEY }

data class VpsSshAuth(
  val type: VpsAuthType = VpsAuthType.PASSWORD,
  val password: String = "",
  val privateKey: String = "",
  val privateKeyName: String = "",
  val privateKeyPassphrase: String = "",
)

enum class VpsServiceKind(val wireId: String) {
  DNSCRYPT("dnscrypt"),
  OPENVPN("openvpn"),
  XRAY("xray"),
  HYSTERIA2("hysteria2"),
  WIREPROXY("wireproxy"),
  URNETWORK("urnetwork");

  companion object {
    fun fromWireId(value: String): VpsServiceKind? = entries.firstOrNull { it.wireId == value }
  }
}

data class VpsServer(
  val id: String = UUID.randomUUID().toString(),
  val name: String,
  val host: String,
  val port: Int = 22,
  val username: String,
  val password: String = "",
  val authType: VpsAuthType = VpsAuthType.PASSWORD,
  val privateKey: String = "",
  val privateKeyName: String = "",
  val privateKeyPassphrase: String = "",
  val pinnedHostKey: String,
  val fingerprint: String,
  val createdAt: Long = System.currentTimeMillis(),
  val lastSuccessfulCheck: Long = 0L,
)

fun VpsServer.sshAuth(): VpsSshAuth = VpsSshAuth(
  type = authType,
  password = password,
  privateKey = privateKey,
  privateKeyName = privateKeyName,
  privateKeyPassphrase = privateKeyPassphrase,
)

data class VpsMetrics(
  val reachability: VpsReachability = VpsReachability.UNKNOWN,
  val osName: String = "",
  val osId: String = "",
  val osVersion: String = "",
  val architecture: String = "",
  val cpuModel: String = "",
  val cpuCores: Int = 0,
  val cpuPercent: Double = 0.0,
  val ramUsedBytes: Long = 0L,
  val ramTotalBytes: Long = 0L,
  val diskUsedBytes: Long = 0L,
  val diskTotalBytes: Long = 0L,
  val uptimeSeconds: Long = 0L,
  val networkInterface: String = "",
  val networkRxBytes: Long = 0L,
  val networkTxBytes: Long = 0L,
  val refreshing: Boolean = false,
  val lastUpdatedAt: Long = 0L,
  val error: String? = null,
) {
  val supportedPlatform: Boolean
    get() = architecture in setOf("x86_64", "amd64") &&
      ((osId == "ubuntu" && osVersion in setOf("20.04", "22.04", "24.04")) ||
        (osId == "debian" && osVersion.substringBefore('.').toIntOrNull() in 11..13))
}

data class VpsServiceState(
  val kind: VpsServiceKind,
  val installed: Boolean,
  val active: Boolean,
  val version: String = "",
  val warning: String = "",
)

data class VpsServiceProfile(
  val id: String,
  val name: String,
  val kind: VpsServiceKind,
  val mode: String,
  val protocol: String,
  val port: Int,
  val host: String = "",
  val domain: String = "",
  val clientCount: Int = 0,
  val active: Boolean = false,
  val uploadBytes: Long = 0L,
  val downloadBytes: Long = 0L,
  val sniOptions: List<String> = emptyList(),
)

data class VpsClientConfig(
  val id: String,
  val name: String,
  val profileId: String,
  val kind: VpsServiceKind,
  val createdAt: Long = 0L,
  val active: Boolean = true,
  val uploadBytes: Long = 0L,
  val downloadBytes: Long = 0L,
)

data class VpsConfigResult(
  val kind: VpsServiceKind,
  val profileId: String,
  val clientId: String,
  val clientName: String,
  val fileName: String,
  val mimeType: String,
  val content: String,
  val shareLink: String? = null,
  val sniOptions: List<String> = emptyList(),
)

data class VpsProbeResult(
  val hostKeyBase64: String,
  val fingerprint: String,
  val metrics: VpsMetrics,
  val privilege: String,
)

data class VpsCommandResult(
  val exitCode: Int,
  val output: String,
) {
  val successful: Boolean get() = exitCode == 0
}

data class VpsLoadState(
  val loaded: Boolean = false,
  val loading: Boolean = false,
  val error: String? = null,
)

enum class VpsConsoleEntryType {
  COMMAND,
  OUTPUT,
  INFO,
  WARNING,
  ERROR,
  ROLLBACK,
}

data class VpsConsoleEntry(
  val id: Long,
  val text: String,
  val type: VpsConsoleEntryType,
  val receivedAt: Long,
)

data class VpsOperationState(
  val running: Boolean = false,
  val title: String = "",
  val stage: String = "",
  val log: List<String> = emptyList(),
  val console: List<VpsConsoleEntry> = emptyList(),
  val error: String? = null,
  val rolledBack: Boolean = false,
  val startedAt: Long = 0L,
  val finishedAt: Long = 0L,
)

data class VpsUrnetworkExitInfo(
  val connected: Boolean,
  val ip: String = "",
  val country: String = "",
  val countryCode: String = "",
)

data class VpsUrnetworkLocationOption(
  val id: String,
  val name: String,
  val countryCode: String = "",
  val providerCount: Int = 0,
)

data class VpsUrnetworkProviderOption(
  val id: String,
  val name: String = "",
  val country: String = "",
)

data class VpsUrnetworkSettings(
  val share: Boolean = false,
  val routing: Boolean = false,
  val country: String = "Germany",
  val region: String = "",
  val city: String = "",
  val providerId: String = "",
  val socksAddr: String = "127.0.0.1:9999",
  val maxMemory: String = "512mib",
  val noPortMapping: Boolean = true,
  val apiUrl: String = "https://api.bringyour.com",
  val platformUrl: String = "wss://connect.bringyour.com",
  val apiHosts: String = "api.bringyour.com connect.bringyour.com whodis.bringyour.com extender.bringyour.com api.urnetwork.com connect.urnetwork.com exchange.urnetwork.com",
)

// WORKAROUND_* and SERVER_CODE are only reached when the direct phone request
// times out. All workaround values come from the user; none are built into the app.
enum class VpsUrnetworkSetupStep {
  NONE, EMAIL, CODE, SETTINGS, SHARE, INSTALL, ROUTING, DONE,
  WORKAROUND_PROMPT, WORKAROUND_SETUP, SERVER_CODE,
}

/** Values entered by the user when the direct auth request times out.
 * No endpoint or credential is compiled into the app. */
data class UrnetworkWorkaroundSpec(
  val proxyHost: String = "",
  val proxyPort: String = "",
  val proxyUser: String = "",
  val proxyPass: String = "",
  val configJson: String = "",
  val subscription: String = "",
  val modes: Set<String> = emptySet(),
)

data class UrnetworkSetupUiState(
  val step: VpsUrnetworkSetupStep = VpsUrnetworkSetupStep.NONE,
  val serverId: String? = null,
  val email: String = "",
  val code: String = "",
  val jwt: String = "",
  val share: Boolean = false,
  val busy: Boolean = false,
  val error: String? = null,
  val info: String? = null,
  val exitInfo: VpsUrnetworkExitInfo? = null,
  val settings: VpsUrnetworkSettings = VpsUrnetworkSettings(),
  val locations: List<VpsUrnetworkLocationOption> = emptyList(),
  val providers: List<VpsUrnetworkProviderOption> = emptyList(),
  val pickerLoading: Boolean = false,
  val pickerError: String? = null,
  val workaround: UrnetworkWorkaroundSpec = UrnetworkWorkaroundSpec(),
)
