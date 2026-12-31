// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.ui.*
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.Ink
import com.ybblab.ddremote.ui.theme.RemoteTheme

/**
 * Protected owner consent activity for Remote Assist (fallback when overlay permission is not granted).
 * Flagged FLAG_SECURE and filterTouchesWhenObscured so neither remote capture nor tapjacking
 * can view or approve a Remote Assist request.
 */
class AssistConsentActivity : ComponentActivity() {
    private val app get() = application as RemoteApp
    private var requestedId by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.filterTouchesWhenObscured = true
        enableEdgeToEdge()
        requestedId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()

        setContent {
            RemoteTheme {
                val state by app.assist.state.collectAsStateWithLifecycle()
                val req = state.pendingRequest?.takeIf { requestedId.isEmpty() || it.requestId == requestedId }
                LaunchedEffect(req) {
                    if (req == null) finish()
                }
                if (req != null) {
                    AssistConsentScreen(
                        request = req,
                        onApprove = { permission ->
                            app.assist.approveRequest(req.requestId, permission)
                            finish()
                        },
                        onDecline = {
                            app.assist.declineRequest(req.requestId)
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "assist_request_id"
    }
}

@Composable
private fun AssistConsentScreen(
    request: AssistCoordinator.PendingRequest,
    onApprove: (AssistCoordinator.Permission) -> Unit,
    onDecline: () -> Unit,
) {
    var selectedPermission by remember(request.requestId) { mutableStateOf(request.requestedPermission) }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x660F172A))
            .safeDrawingPadding()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 26.dp),
        ) {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                IconTile(RemoteIcons.Shield, size = 44.dp, symbolSize = 22.dp)
                Spacer(Modifier.height(14.dp))
                Text(
                    stringResource(
                        if (request.fromHostOffer) R.string.assist_confirm_title else R.string.assist_request_title,
                    ),
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = Ink.primary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    request.controllerName,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                    color = Ink.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(
                        if (request.fromHostOffer) R.string.assist_confirm_subtitle
                        else if (selectedPermission == AssistCoordinator.Permission.VIEW_ONLY) R.string.assist_request_subtitle_view
                        else R.string.assist_request_subtitle_control,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Ink.secondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                Segmented(
                    options = listOf(
                        stringResource(R.string.assist_perm_control),
                        stringResource(R.string.assist_perm_view_only),
                    ),
                    selected = if (selectedPermission == AssistCoordinator.Permission.CONTROL) 0 else 1,
                    onSelect = {
                        selectedPermission = if (it == 0) AssistCoordinator.Permission.CONTROL
                        else AssistCoordinator.Permission.VIEW_ONLY
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(18.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SecondaryButton(
                        text = stringResource(R.string.assist_decline),
                        modifier = Modifier.weight(1f),
                        onClick = onDecline,
                    )
                    PrimaryActionButton(
                        text = stringResource(
                            if (request.fromHostOffer) R.string.assist_confirm_start else R.string.assist_allow,
                        ),
                        modifier = Modifier.weight(1f),
                        onClick = { onApprove(selectedPermission) },
                    )
                }
            }
        }
    }
}
