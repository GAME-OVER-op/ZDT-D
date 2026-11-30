package com.android.zdtd.service.ui

import androidx.lifecycle.ViewModel

/** Keeps the profile write barrier when the editor leaves composition. */
internal class MihomoYamlEditorViewModel : ViewModel() {
  val sessions = MihomoYamlWriteSessions()
}
