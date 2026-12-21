package com.android.zdtd.service.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Shared validation for outbound proxy fields that follow opera-proxy's
 * `-api-proxy` input contract: proxy URLs with a scheme, several URLs
 * separated by commas, an http(s) URL to a plain text proxy list, or an
 * absolute local file path to a list already stored on the device.
 */
internal fun isValidProxyOutboundList(value: String): Boolean {
  val trimmed = value.trim()
  if (trimmed.isEmpty()) return false
  val allowed = listOf("http://", "https://", "socks5://", "socks5h://")
  return trimmed.split(',')
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .none { token -> !token.startsWith("/") && allowed.none { prefix -> token.startsWith(prefix, ignoreCase = true) } }
}

/**
 * Highlighted card for an outbound-proxy setting, styled like the opera-proxy
 * `-api-proxy` card: title, short description, a single-line input with
 * inline validation and a format hint. Reusable for any tool that lets the
 * daemon reach its backend API through a user-supplied outbound.
 *
 * All texts are passed by the caller so each tool keeps its own localized
 * wording; [isValidProxyOutboundList] stays shared.
 */
@Composable
internal fun ProxyOutboundCard(
  value: String,
  onValueChange: (String) -> Unit,
  title: String,
  description: String,
  hint: String,
  invalid: String,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  accent: Color = Color(0xFFFACC15),
) {
  val invalidInput = !isValidProxyOutboundList(value)
  Card(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f)),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.26f)),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Text(
        text = title,
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.titleSmall,
      )
      Text(
        text = description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
      )
      OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        enabled = enabled,
        label = { Text("api_proxy") },
        placeholder = { Text("socks5://host:port or /sdcard/proxies.txt") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        isError = invalidInput,
        supportingText = {
          Text(text = if (invalidInput) invalid else hint)
        },
      )
    }
  }
}
