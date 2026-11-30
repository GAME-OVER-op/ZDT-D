package com.android.zdtd.service.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Use the space inside the parent (card, pane, or dialog), not the device's screen width. */
@Composable
internal fun AdaptiveActionRow(
  label: String,
  icon: ImageVector,
  onClick: () -> Unit,
  enabled: Boolean = true,
  minBodyWidth: Dp = 156.dp,
  content: @Composable (Modifier) -> Unit,
) {
  val density = LocalDensity.current
  val textMeasurer = rememberTextMeasurer()
  val labelStyle = MaterialTheme.typography.labelLarge
  val labelWidth = with(density) { textMeasurer.measure(label, style = labelStyle, maxLines = 1).size.width.toDp() }
  val gap = 8.dp
  val targetSize = 48.dp
  val buttonPadding = 16.dp
  val iconSize = 18.dp
  val bodyWidth = minBodyWidth * density.fontScale.coerceAtLeast(1f)

  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val fit = adaptiveActionFit(
      maxWidth.value,
      bodyWidth.value,
      (labelWidth + iconSize + gap + buttonPadding * 2).value,
      targetSize.value,
      gap.value,
    )
    val labeledAction: @Composable (Modifier) -> Unit = { modifier ->
      Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = targetSize),
        contentPadding = PaddingValues(horizontal = buttonPadding, vertical = 8.dp),
      ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(iconSize))
        Spacer(Modifier.width(gap))
        Text(label)
      }
    }

    if (fit == AdaptiveActionFit.Stacked) {
      Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        content(Modifier.fillMaxWidth())
        labeledAction(Modifier.align(Alignment.End))
      }
    } else {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
        content(Modifier.weight(1f))
        if (fit == AdaptiveActionFit.Icon) {
          FilledIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(targetSize)) {
            Icon(icon, contentDescription = label)
          }
        } else {
          labeledAction(Modifier)
        }
      }
    }
  }
}
