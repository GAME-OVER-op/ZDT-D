package com.android.zdtd.service.ui

internal data class StrategicTextEditorState(
  val file: String,
  val tooLarge: Boolean,
  val loading: Boolean = !tooLarge,
  val text: String = "",
  val savedText: String = "",
  val error: String? = null,
  private val opening: Any = Any(),
) {
  // A reopened file must not accept callbacks from its previous editor.
  fun isSameOpening(other: StrategicTextEditorState): Boolean = opening === other.opening

  fun afterLoad(request: StrategicTextEditorState, content: String?, errorMessage: String): StrategicTextEditorState {
    if (!isSameOpening(request)) return this
    return copy(
      loading = false,
      text = content.orEmpty(),
      savedText = content.orEmpty(),
      error = if (content == null) errorMessage else null,
    )
  }

  fun afterSave(request: StrategicTextEditorState): StrategicTextEditorState =
    if (isSameOpening(request)) copy(savedText = request.text) else this
}
