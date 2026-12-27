// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.easytier.EasyTierConfig
import com.ybblab.ddremote.easytier.EasyTierManager
import com.ybblab.ddremote.easytier.EasyTierState
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.Ink
import com.ybblab.ddremote.ui.theme.StatusError
import com.ybblab.ddremote.ui.theme.StatusWarning
import java.net.URLEncoder

// EasyTier is an extra way to connect next to Tailscale and Tailcat. Its screens live here so the shared ones
// stay close to upstream.

/** What a controller needs to join this phone's network and pair with it. Null while no network is set up. */
internal fun easyTierInvitation(config: EasyTierConfig, ip: String, fingerprint: String, code: String): String? {
    if (!config.isConfigured) return null
    fun encoded(value: String) = URLEncoder.encode(value, "UTF-8")
    return "ddremote://easytier?v=1&ip=$ip&key=$fingerprint&code=$code&net=${encoded(config.networkName)}" +
        "&sec=${encoded(config.networkSecret)}&peers=${encoded(config.peers.joinToString(","))}"
}

/** Starts EasyTier on the saved network, or on a new one of its own. Returns the message to show when it cannot. */
internal fun turnOnEasyTier(manager: EasyTierManager): Int? {
    val config = manager.ensureDefaultConfig()
    if (config != null && manager.updateConfig(config, enableAndStart = true)) return null
    return if (manager.config.value.secretUnreadable) R.string.ui_easytier_secret_unreadable else R.string.ui_easytier_save_failed
}

/** The EasyTier section of the connection settings. */
@Composable
internal fun EasyTierConnectionSetting(app: RemoteApp, remoteEnabled: Boolean) {
    val state by app.easytier.state.collectAsStateWithLifecycle()
    val config by app.easytier.config.collectAsStateWithLifecycle()
    val running = state.status == EasyTierState.Status.RUNNING
    var confirmReset by remember { mutableStateOf(false) }
    if (confirmReset) ConfirmDialog(
        title = stringResource(R.string.easytier_reset),
        text = stringResource(R.string.easytier_reset_note),
        confirm = stringResource(R.string.easytier_reset),
        onConfirm = { confirmReset = false; app.easytier.resetConfig() },
        onDismiss = { confirmReset = false },
    )
    Card {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconTile(RemoteIcons.Globe)
            Column(Modifier.weight(1f).padding(start = 11.dp, end = 8.dp)) {
                Text(stringResource(R.string.ui_setup_easytier_title), style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold, color = Ink.primary)
                val status = easyTierStatusText(state, app.easytier.enabled, config.isConfigured)
                val peers = if (running && state.peerCount > 0) " · " + stringResource(R.string.ui_easytier_peers_count, state.peerCount) else ""
                Text(status + peers, style = MaterialTheme.typography.bodySmall, color = Ink.secondary,
                    modifier = Modifier.padding(top = 2.dp))
            }
            when {
                running && state.online -> StatusPill(stringResource(R.string.ui_easytier_connected), Ink.live)
                running -> StatusPill(stringResource(R.string.ui_easytier_connecting), StatusWarning)
                state.status == EasyTierState.Status.STARTING ->
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Ink.secondary)
                state.status == EasyTierState.Status.ERROR ->
                    StatusPill(stringResource(R.string.ui_network_error_short), StatusError)
                else -> StatusPill(stringResource(R.string.ui_easytier_off), Ink.secondary, showDot = false)
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    EasyTierConfigCard(app.easytier, state, config, onEnabled = app.sessions::requestBatteryExemption)
    if (config.isConfigured || config.secretUnreadable) {
        Spacer(Modifier.height(10.dp))
        Card {
            ListRow(title = stringResource(R.string.easytier_reset), titleColor = StatusError, onClick = { confirmReset = true })
        }
    }
    val warning = when {
        running && !state.online -> R.string.ui_easytier_waiting_note
        running && !remoteEnabled -> R.string.ui_easytier_remote_off_note
        else -> null
    }
    GroupFooter(stringResource(warning ?: R.string.ui_network_easytier_footer), warning = warning != null)
}

@Composable
internal fun EasyTierConfigCard(
    manager: EasyTierManager,
    state: EasyTierState,
    cfg: EasyTierConfig,
    onEnabled: () -> Unit = {},
) {
    val context = LocalContext.current
    var netName by remember(cfg.networkName) { mutableStateOf(cfg.networkName) }
    var netSecret by remember(cfg.networkSecret) { mutableStateOf(cfg.networkSecret) }
    var peersText by remember(cfg.peers) {
        mutableStateOf(cfg.peers.ifEmpty { EasyTierConfig.DEFAULT_PEERS }.joinToString(", "))
    }
    var showSecret by remember { mutableStateOf(false) }
    var enabled by remember(manager.enabled) { mutableStateOf(manager.enabled) }
    fun connect(candidate: EasyTierConfig): Boolean {
        val problem = when {
            candidate.usesPublicSecret -> R.string.ui_easytier_secret_public
            !manager.updateConfig(candidate, enableAndStart = true) -> R.string.ui_easytier_save_failed
            else -> null
        }
        if (problem != null) Toast.makeText(context, problem, Toast.LENGTH_LONG).show() else onEnabled()
        return problem == null
    }

    Card {
        Column(Modifier.padding(bottom = 14.dp)) {
            SettingRow(RemoteIcons.Globe, stringResource(R.string.easytier_title)) {
                RemoteSwitch(enabled, enabled = manager.available, onCheckedChange = { checked ->
                    if (!checked) {
                        enabled = false
                        manager.enabled = false
                    } else if (netName.isNotBlank() && netSecret.isNotBlank()) {
                        enabled = connect(
                            EasyTierConfig(
                                networkName = netName,
                                networkSecret = netSecret,
                                peers = EasyTierConfig.parsePeers(peersText).ifEmpty { EasyTierConfig.DEFAULT_PEERS },
                            ),
                        )
                    } else if (cfg.secretUnreadable) {
                        // A saved network must not be swapped for a new one behind the owner's back.
                        Toast.makeText(context, R.string.ui_easytier_secret_unreadable, Toast.LENGTH_LONG).show()
                    } else {
                        val generated = EasyTierConfig.generateDefault()
                        netName = generated.networkName
                        netSecret = generated.networkSecret
                        peersText = generated.peers.joinToString(", ")
                        enabled = connect(generated)
                    }
                })
            }
            InsetDivider(14.dp)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = netName,
                    onValueChange = { netName = it.take(64) },
                    label = { Text(stringResource(R.string.ui_easytier_network_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = netSecret,
                    onValueChange = { netSecret = it.take(64) },
                    label = { Text(stringResource(R.string.ui_easytier_network_secret)) },
                    singleLine = true,
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showSecret = !showSecret }) {
                            Text(stringResource(if (showSecret) R.string.ui_password_hide else R.string.ui_password_show))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = peersText,
                    onValueChange = { peersText = it.take(512) },
                    label = { Text(stringResource(R.string.ui_easytier_peers)) },
                    supportingText = { Text(stringResource(R.string.ui_easytier_peers_hint)) },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val gen = EasyTierConfig.generateDefault()
                        netName = gen.networkName
                        netSecret = gen.networkSecret
                    }) {
                        Text(stringResource(R.string.ui_easytier_generate))
                    }
                    Spacer(Modifier.weight(1f))
                }
                PrimaryActionButton(
                    text = stringResource(R.string.ui_easytier_save_connect),
                    enabled = manager.available,
                    onClick = {
                        if (netName.isBlank() || netSecret.isBlank()) {
                            Toast.makeText(context, R.string.ui_easytier_invalid, Toast.LENGTH_SHORT).show()
                            return@PrimaryActionButton
                        }
                        val saved = connect(
                            EasyTierConfig(
                                networkName = netName,
                                networkSecret = netSecret,
                                peers = EasyTierConfig.parsePeers(peersText).ifEmpty { EasyTierConfig.DEFAULT_PEERS },
                            ),
                        )
                        if (saved) {
                            enabled = true
                            Toast.makeText(context, R.string.ui_easytier_saved, Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }
    }
    if (state.status == EasyTierState.Status.ERROR || state.status == EasyTierState.Status.UNAVAILABLE) {
        GroupFooter(easyTierStatusText(state, manager.enabled, cfg.isConfigured), warning = true)
    } else if (cfg.secretUnreadable) {
        GroupFooter(stringResource(R.string.ui_easytier_secret_unreadable), warning = true)
    }
    if (cfg.publicSecretReplaced) GroupFooter(stringResource(R.string.ui_easytier_public_replaced), warning = true)
}

@Composable
internal fun easyTierStatusText(state: EasyTierState, enabled: Boolean, configured: Boolean): String = when (state.status) {
    EasyTierState.Status.UNAVAILABLE -> stringResource(R.string.easytier_unavailable)
    EasyTierState.Status.OFF -> stringResource(when {
        !configured -> R.string.ui_easytier_unconfigured
        enabled -> R.string.easytier_starting
        else -> R.string.ui_easytier_off
    })
    EasyTierState.Status.STARTING -> stringResource(R.string.easytier_starting)
    EasyTierState.Status.RUNNING -> if (state.online) {
        stringResource(R.string.ui_easytier_connected)
    } else {
        stringResource(R.string.ui_easytier_connecting)
    }
    EasyTierState.Status.ERROR -> if (state.message == EasyTierState.SECRET_UNREADABLE) {
        stringResource(R.string.ui_easytier_secret_unreadable)
    } else {
        stringResource(R.string.easytier_error, state.message)
    }
}
