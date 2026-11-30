package com.android.zdtd.service.ui

import androidx.compose.runtime.saveable.listSaver
import com.android.zdtd.service.vps.VpsServiceKind

internal sealed interface NonRootPage {
  data class Main(val tab: Tab) : NonRootPage
  data class Profile(val id: String) : NonRootPage
  data object T2s : NonRootPage
  data object TgWs : NonRootPage
  data object Vps : NonRootPage
  data class VpsServer(val serverId: String) : NonRootPage
  data class VpsTerminal(val serverId: String) : NonRootPage
  data class VpsService(val serverId: String, val kind: VpsServiceKind) : NonRootPage
  data class VpsProfile(val serverId: String, val kind: VpsServiceKind, val profileId: String) : NonRootPage
}

internal fun NonRootPage.parent(): NonRootPage = when (this) {
  is NonRootPage.Main -> NonRootPage.Main(Tab.HOME)
  is NonRootPage.VpsProfile -> NonRootPage.VpsService(serverId, kind)
  is NonRootPage.VpsService -> NonRootPage.VpsServer(serverId)
  is NonRootPage.VpsTerminal -> NonRootPage.VpsServer(serverId)
  is NonRootPage.VpsServer -> NonRootPage.Vps
  else -> NonRootPage.Main(Tab.APPS)
}

private fun NonRootPage.parts(): List<String> = when (this) {
  is NonRootPage.Main -> listOf("tab", tab.name)
  is NonRootPage.Profile -> listOf("profile", id)
  NonRootPage.T2s -> listOf("t2s")
  NonRootPage.TgWs -> listOf("tgws")
  NonRootPage.Vps -> listOf("vps")
  is NonRootPage.VpsServer -> listOf("vps-server", serverId)
  is NonRootPage.VpsTerminal -> listOf("vps-terminal", serverId)
  is NonRootPage.VpsService -> listOf("vps-service", serverId, kind.wireId)
  is NonRootPage.VpsProfile -> listOf("vps-profile", serverId, kind.wireId, profileId)
}

internal fun NonRootPage.stateKey(): String = parts().joinToString("") { "${it.length}:$it" }

internal fun NonRootPage.order(): Int = when (this) {
  is NonRootPage.Main -> when (tab) {
    Tab.HOME -> 0
    Tab.STATS -> 10
    Tab.APPS -> 20
    Tab.SUPPORT -> 40
  }
  is NonRootPage.VpsServer -> 31
  is NonRootPage.VpsTerminal, is NonRootPage.VpsService -> 32
  is NonRootPage.VpsProfile -> 33
  else -> 30
}

internal val NonRootPageSaver = listSaver<NonRootPage, String>(
  // Unlike the other pages, composing Terminal initiates a connection.
  save = { if (it is NonRootPage.VpsTerminal) it.parent().parts() else it.parts() },
  restore = { saved ->
    if (saved.any { it.isBlank() }) null else when (saved.size) {
      1 -> when (saved[0]) {
        "t2s" -> NonRootPage.T2s
        "tgws" -> NonRootPage.TgWs
        "vps" -> NonRootPage.Vps
        else -> null
      }
      2 -> when (saved[0]) {
        "tab" -> Tab.entries.firstOrNull { it.name == saved[1] }?.let(NonRootPage::Main)
        "profile" -> NonRootPage.Profile(saved[1])
        "vps-server" -> NonRootPage.VpsServer(saved[1])
        else -> null
      }
      3 -> if (saved[0] == "vps-service") VpsServiceKind.fromWireId(saved[2])?.let {
        NonRootPage.VpsService(saved[1], it)
      } else null
      4 -> if (saved[0] == "vps-profile") VpsServiceKind.fromWireId(saved[2])?.let {
        NonRootPage.VpsProfile(saved[1], it, saved[3])
      } else null
      else -> null
    }
  },
)
