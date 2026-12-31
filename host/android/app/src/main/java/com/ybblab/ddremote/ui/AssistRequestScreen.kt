// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.AssistCoordinator
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.RemoteService
import com.ybblab.ddremote.TlsIdentity
import com.ybblab.ddremote.tailnet.TailcatInvitations
import com.ybblab.ddremote.tailnet.TailnetState
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.AppShapes
import com.ybblab.ddremote.ui.theme.Ink
import com.ybblab.ddremote.ui.theme.StatusError
import com.ybblab.ddremote.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Simplified, restrained Remote Assist screen on the Android host:
 * - Active session management (timer, permission toggle, pause, end)
 * - Pick a paired device to request help from, or create a one-time assist invitation
 */
@Composable
fun AssistRequestScreen(app: RemoteApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val assistState by app.assist.state.collectAsStateWithLifecycle()
    val snapshot by app.sessions.snapshot.collectAsStateWithLifecycle()
    val remoteEnabled by app.sessions.enabled.collectAsStateWithLifecycle()
    val trustVersion by app.trust.version.collectAsStateWithLifecycle()
    val devices = remember(trustVersion) { app.trust.listDevices() }
    val tailcatState by app.accountless.state.collectAsStateWithLifecycle()
    val invite by app.accountless.invitations.view.collectAsStateWithLifecycle()

    var permission by remember { mutableStateOf(AssistCoordinator.Permission.CONTROL) }
    var creatingInvite by remember { mutableStateOf(false) }
    var showInviteCode by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val running = remoteEnabled && snapshot.state == RemoteService.State.RUNNING && snapshot.engineReady

    LaunchedEffect(assistState.active) {
        while (assistState.active != null) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (invite.assist && invite.phase != TailcatInvitations.Phase.COMPLETE) {
                app.accountless.cancelPairingInvitation()
            }
        }
    }

    fun startTemporaryInvite() {
        if (creatingInvite) return
        creatingInvite = true
        showInviteCode = false
        app.assist.setTemporaryInvitePermission(permission)
        scope.launch {
            val pin = withContext(Dispatchers.IO) {
                runCatching { TlsIdentity.publicKeySha256(context) }.getOrDefault("")
            }
            app.accountless.startPairingInvitation(pin, assist = true)
            creatingInvite = false
        }
    }

    SubScreen(title = stringResource(R.string.assist_title), onBack = onBack) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Active session card: unified iOS displayLarge timer, calm dot, zero loud badges.
            val active = assistState.active
            if (active != null) {
                val elapsed = AssistCoordinator.formatTimer(
                    (nowMs - active.startedAtMs).coerceAtLeast(0L),
                )
                Card(contentPadding = PaddingValues(14.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LiveDot(
                            color = if (assistState.reconnecting || active.paused) StatusWarning else Ink.live,
                            listening = !active.paused,
                        )
                        Text(
                            stringResource(
                                when {
                                    assistState.reconnecting -> R.string.assist_island_reconnecting
                                    active.paused -> R.string.assist_island_paused_short
                                    else -> R.string.assist_title
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = Ink.secondary,
                        )
                    }
                    Text(
                        elapsed,
                        style = MaterialTheme.typography.displayLarge,
                        color = Ink.primary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    Text(
                        active.controllerName,
                        style = MaterialTheme.typography.bodySmall,
                        color = Ink.secondary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Segmented(
                        options = listOf(
                            stringResource(R.string.assist_perm_control),
                            stringResource(R.string.assist_perm_view_only),
                        ),
                        selected = if (active.permission == AssistCoordinator.Permission.CONTROL) 0 else 1,
                        onSelect = {
                            app.assist.setPermission(
                                if (it == 0) AssistCoordinator.Permission.CONTROL else AssistCoordinator.Permission.VIEW_ONLY,
                            )
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (active.permission == AssistCoordinator.Permission.CONTROL) {
                            SecondaryButton(
                                text = stringResource(
                                    if (active.paused) R.string.assist_resume_control else R.string.assist_pause_control,
                                ),
                                modifier = Modifier.weight(1f),
                                onClick = { app.assist.togglePause() },
                            )
                        }
                        DangerSoftButton(
                            text = stringResource(R.string.assist_end),
                            modifier = Modifier.weight(1f),
                            onClick = { app.assist.endSession(AssistCoordinator.EndReason.OWNER) },
                        )
                    }
                }
                return@Column
            }

            if (!remoteEnabled || !running) {
                Card(contentPadding = PaddingValues(14.dp)) {
                    Text(
                        stringResource(R.string.assist_needs_service_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = Ink.primary,
                    )
                    if (!remoteEnabled && app.lock.isSet.value) {
                        PrimaryActionButton(
                            text = stringResource(R.string.ui_turn_on_now),
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            onClick = { app.sessions.setEnabled(true) },
                        )
                    }
                }
                return@Column
            }

            // Clean single permission selector
            Segmented(
                options = listOf(
                    stringResource(R.string.assist_perm_control),
                    stringResource(R.string.assist_perm_view_only),
                ),
                selected = if (permission == AssistCoordinator.Permission.CONTROL) 0 else 1,
                onSelect = {
                    permission = if (it == 0) AssistCoordinator.Permission.CONTROL else AssistCoordinator.Permission.VIEW_ONLY
                    app.assist.setTemporaryInvitePermission(permission)
                },
                modifier = Modifier.fillMaxWidth(),
            )

            // Waiting for paired controller to accept our offer
            val offer = assistState.hostOffer
            if (offer != null) {
                Card(contentPadding = PaddingValues(22.dp)) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Ink.primary)
                        Text(
                            stringResource(R.string.assist_offer_waiting_title, offer.targetDeviceName),
                            style = MaterialTheme.typography.titleMedium,
                            color = Ink.primary,
                            textAlign = TextAlign.Center,
                        )
                        SecondaryButton(
                            text = stringResource(R.string.cancel),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { app.assist.cancelHostOffer() },
                        )
                    }
                }
            } else if (devices.isNotEmpty()) {
                GroupTitle(stringResource(R.string.assist_tab_paired))
                Card {
                    devices.forEachIndexed { idx, device ->
                        if (idx > 0) InsetDivider()
                        val label = deviceLabel(device.name, device.model)
                        ListRow(
                            title = label,
                            subtitle = lastSeen(device.lastSeenAtMs),
                            leading = { IconTile(deviceIcon(device.platform)) },
                            onClick = { app.assist.createHostOffer(device.id, label, permission) },
                        ) {
                            Chevron()
                        }
                    }
                }
            }

            // One-time invite section (single clean card)
            GroupTitle(stringResource(R.string.assist_tab_invite))
            val phase = if (creatingInvite) TailcatInvitations.Phase.STARTING
            else if (invite.assist) invite.phase else TailcatInvitations.Phase.IDLE
            val canInvite = tailcatState.status == TailnetState.Status.RUNNING

            if (!canInvite) {
                Card(contentPadding = PaddingValues(18.dp)) {
                    Text(
                        stringResource(
                            if (tailcatState.status == TailnetState.Status.STARTING) R.string.accountless_starting
                            else R.string.assist_invite_enable_tailcat,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Ink.secondary,
                    )
                    if (app.accountless.available && tailcatState.status != TailnetState.Status.STARTING) {
                        SecondaryButton(
                            text = stringResource(R.string.ui_setup_tailcat_enable),
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            onClick = {
                                if (tailcatState.status == TailnetState.Status.ERROR) app.accountless.stop()
                                app.accountless.enabled = true
                                app.accountless.start()
                            },
                        )
                    }
                }
            } else when (phase) {
                TailcatInvitations.Phase.IDLE, TailcatInvitations.Phase.UNAVAILABLE, TailcatInvitations.Phase.EXPIRED, TailcatInvitations.Phase.COMPLETE -> {
                    Card {
                        ListRow(
                            title = stringResource(R.string.assist_invite_create),
                            leading = { IconTile(RemoteIcons.Link) },
                            onClick = ::startTemporaryInvite,
                        ) { Chevron() }
                    }
                }
                TailcatInvitations.Phase.STARTING -> {
                    Card(contentPadding = PaddingValues(18.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ink.primary)
                            Spacer(Modifier.width(10.dp))
                            Text(stringResource(R.string.ui_pair_tailcat_preparing), style = MaterialTheme.typography.bodyMedium, color = Ink.secondary)
                        }
                    }
                }
                TailcatInvitations.Phase.READY -> {
                    Card(contentPadding = PaddingValues(18.dp)) {
                        Column(
                            Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Segmented(
                                options = listOf(stringResource(R.string.ui_pair_show_qr), stringResource(R.string.ui_pair_tailcat_code)),
                                selected = if (showInviteCode) 1 else 0,
                                onSelect = { showInviteCode = it == 1 },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (showInviteCode) {
                                InfoPanel {
                                    Text(
                                        invite.invitation,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = Ink.secondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                                PrimaryActionButton(
                                    text = stringResource(R.string.assist_invite_copy),
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { copy(context, invite.invitation, R.string.ui_copied, sensitive = true) },
                                )
                            } else {
                                val qr = remember(invite.invitation) { generateQrBitmap(invite.invitation).asImageBitmap() }
                                Image(
                                    qr,
                                    contentDescription = stringResource(R.string.ui_pair_show_qr),
                                    modifier = Modifier.widthIn(max = 210.dp).fillMaxWidth().aspectRatio(1f).clip(AppShapes.Control),
                                )
                            }
                            SecondaryButton(
                                text = stringResource(R.string.cancel),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { app.accountless.cancelPairingInvitation() },
                            )
                        }
                    }
                }
                TailcatInvitations.Phase.PENDING, TailcatInvitations.Phase.APPROVED -> {
                    val approved = phase == TailcatInvitations.Phase.APPROVED
                    Card(contentPadding = PaddingValues(20.dp)) {
                        Column(
                            Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                invite.controller.ifBlank { stringResource(R.string.ui_pair_tailcat_controller) },
                                style = MaterialTheme.typography.titleLarge,
                                color = Ink.primary,
                            )
                            Text(
                                invite.verification,
                                style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                                color = Ink.primary,
                            )
                            if (!approved) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    SecondaryButton(
                                        text = stringResource(R.string.cancel),
                                        modifier = Modifier.weight(1f),
                                        onClick = { app.accountless.cancelPairingInvitation() },
                                    )
                                    PrimaryActionButton(
                                        text = stringResource(R.string.assist_confirm_start),
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            app.assist.setTemporaryInvitePermission(permission)
                                            app.accountless.invitations.approve(invite.requestId)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}
