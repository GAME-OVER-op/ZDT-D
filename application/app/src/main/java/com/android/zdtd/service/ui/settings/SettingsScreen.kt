package com.android.zdtd.service.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.zdtd.service.R
import com.android.zdtd.service.ui.rememberIsTelevision
import com.android.zdtd.service.ui.tvFocusHighlight

private val SettingsBackButtonSize = 48.dp
private val SettingsBackButtonMargin = 12.dp
private val SettingsBackTopReserve = SettingsBackButtonMargin + SettingsBackButtonSize + 4.dp

/**
 * Full-screen settings surface rendered inside the app's existing Compose window.
 *
 * Keeping Settings in the same window avoids OEM-specific Dialog/Window compositor
 * overhead. The host can supply Back itself, or let this surface draw and reserve it.
 */
@Composable
fun SettingsScreen(
  onDismiss: () -> Unit,
  loading: Boolean,
  showBackButton: Boolean = true,
  topContentPadding: Dp = SettingsBackTopReserve,
  contentFillsHeight: Boolean = false,
  content: @Composable () -> Unit,
) {
  val contentTop = when {
    showBackButton -> maxOf(topContentPadding, SettingsBackTopReserve)
    contentFillsHeight -> 0.dp
    else -> topContentPadding
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .windowInsetsPadding(WindowInsets.safeDrawing),
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(top = contentTop),
    ) {
      if (loading) {
        Box(
          modifier = Modifier.fillMaxSize(),
          contentAlignment = Alignment.Center,
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            CircularProgressIndicator()
            Text(
              text = stringResource(R.string.common_loading),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
        }
      } else {
        content()
      }
    }

    if (showBackButton) {
      val television = rememberIsTelevision()
      val focusModifier = if (television) {
        val requester = remember { FocusRequester() }
        LaunchedEffect(requester) { requester.requestFocus() }
        Modifier.focusRequester(requester).tvFocusHighlight(CircleShape)
      } else {
        Modifier
      }
      IconButton(
        onClick = onDismiss,
        modifier = Modifier
          .align(Alignment.TopStart)
          .padding(SettingsBackButtonMargin)
          .size(SettingsBackButtonSize)
          .then(focusModifier)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.surfaceContainerHigh),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = stringResource(R.string.common_back),
          tint = MaterialTheme.colorScheme.onSurface,
        )
      }
    }
  }
}
