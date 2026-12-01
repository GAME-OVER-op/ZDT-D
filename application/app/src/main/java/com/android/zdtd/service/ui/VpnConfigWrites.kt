package com.android.zdtd.service.ui

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class VpnConfigDraft(val text: String = "", val saved: String = text, val importing: Boolean = false) {
  val pendingText: String? get() = text.takeIf { it != saved && it.isNotBlank() }
}

internal enum class VpnConfigWriteResult { COMMITTED, REJECTED, SKIPPED }

/** Main-only state for one open editor. Only one config request can be in flight. */
internal class VpnConfigWrites {
  private val draft = MutableStateFlow(VpnConfigDraft())
  val state = draft.asStateFlow()
  private val writes = Mutex()

  fun load(text: String) {
    draft.value = VpnConfigDraft(text)
  }

  fun edit(text: String) {
    val current = draft.value
    if (!current.importing) draft.value = current.copy(text = text)
  }

  suspend fun save(expected: String, send: suspend (String) -> Boolean): VpnConfigWriteResult = writes.withLock {
    val current = draft.value
    if (current.importing || current.pendingText != expected) return@withLock VpnConfigWriteResult.SKIPPED
    if (!send(expected)) return@withLock VpnConfigWriteResult.REJECTED
    draft.value = draft.value.copy(saved = expected)
    VpnConfigWriteResult.COMMITTED
  }

  suspend fun importSelected(
    read: suspend () -> String?,
    send: suspend (String) -> Boolean,
    readBack: suspend (String) -> String = { it },
  ): VpnConfigWriteResult {
    if (draft.value.importing) return VpnConfigWriteResult.SKIPPED
    draft.value = draft.value.copy(importing = true)
    try {
      return writes.withLock {
        val selected = read() ?: return@withLock VpnConfigWriteResult.REJECTED
        currentCoroutineContext().ensureActive()
        if (!send(selected)) return@withLock VpnConfigWriteResult.REJECTED
        val committed = readBack(selected)
        currentCoroutineContext().ensureActive()
        draft.value = VpnConfigDraft(committed, importing = true)
        VpnConfigWriteResult.COMMITTED
      }
    } finally {
      draft.value = draft.value.copy(importing = false)
    }
  }
}
