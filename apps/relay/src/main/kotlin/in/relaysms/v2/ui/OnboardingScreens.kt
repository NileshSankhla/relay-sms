package `in`.relaysms.v2.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import `in`.relaysms.v2.R
import `in`.relaysms.v2.config.AppMode
import java.nio.charset.StandardCharsets
import relay.InstanceConfig
import relay.ReceiverErrorCode
import relay.SetupConfigException
import relay.SetupErrorKind
import relay.SetupInvitePayload

/**
 * First-run onboarding & manual enrollment screen.
 * Supports scanning `relaysms://setup#c=...` QR codes or deep links (auto-selecting SENDER vs RECEIVER),
 * or choosing the role manually and completing enrollment.
 */
@Composable
fun OnboardingScreen(
    pendingSetupPayload: SetupInvitePayload?,
    initialRoleChoice: AppMode?,
    initialConfig: InstanceConfig?,
    hasCameraPermission: Boolean,
    busy: Boolean,
    errorCode: ReceiverErrorCode?,
    onRequestCamera: () -> Unit,
    onClearPendingSetup: () -> Unit,
    onConfirmRoleAndEnroll: (mode: AppMode, config: InstanceConfig, inviteHex: String, label: String) -> Unit,
    onChooseRoleOnly: (mode: AppMode) -> Unit
) {
    var chosenRole by remember(initialRoleChoice, pendingSetupPayload) {
        mutableStateOf(
            when (pendingSetupPayload?.role) {
                "sender" -> AppMode.SENDER
                "receiver" -> AppMode.RECEIVER
                else -> initialRoleChoice
            }
        )
    }
    var setupInput by remember { mutableStateOf("") }
    var scanningQr by remember { mutableStateOf(false) }
    var showAdvanced by remember(initialConfig, pendingSetupPayload) {
        mutableStateOf(initialConfig == null && pendingSetupPayload == null)
    }
    var setupErrorMsg by remember { mutableStateOf<String?>(null) }
    var setupLoadedNotice by remember { mutableStateOf<String?>(null) }

    var invite by remember(pendingSetupPayload) { mutableStateOf(pendingSetupPayload?.inviteToken.orEmpty()) }
    var label by remember { mutableStateOf("") }
    var relayUrl by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(pendingSetupPayload?.instanceConfig?.relayUrl ?: initialConfig?.relayUrl.orEmpty())
    }
    var supabaseUrl by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(pendingSetupPayload?.instanceConfig?.supabaseUrl ?: initialConfig?.supabaseUrl.orEmpty())
    }
    var supabaseKey by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(
            pendingSetupPayload?.instanceConfig?.supabasePublishableKey
                ?: initialConfig?.supabasePublishableKey.orEmpty()
        )
    }
    var firebaseApiKey by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(pendingSetupPayload?.instanceConfig?.firebaseApiKey ?: initialConfig?.firebaseApiKey.orEmpty())
    }
    var firebaseAppId by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(pendingSetupPayload?.instanceConfig?.firebaseAppId ?: initialConfig?.firebaseAppId.orEmpty())
    }
    var firebaseSenderId by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(
            pendingSetupPayload?.instanceConfig?.firebaseSenderId ?: initialConfig?.firebaseSenderId.orEmpty()
        )
    }
    var firebaseProjectId by remember(pendingSetupPayload, initialConfig) {
        mutableStateOf(
            pendingSetupPayload?.instanceConfig?.firebaseProjectId ?: initialConfig?.firebaseProjectId.orEmpty()
        )
    }

    LaunchedEffect(pendingSetupPayload) {
        if (pendingSetupPayload != null) {
            setupLoadedNotice = "${pendingSetupPayload.role.uppercase()} • ${pendingSetupPayload.instanceConfig.firebaseProjectId} (${pendingSetupPayload.instanceConfig.qrOrigin()})"
            setupErrorMsg = null
            scanningQr = false
            showAdvanced = false
        }
    }

    val invalidErr = stringResource(R.string.onboard_setup_err_invalid)

    fun applySetupText(raw: String) {
        try {
            val expected = when (chosenRole) {
                AppMode.SENDER -> "sender"
                AppMode.RECEIVER -> "receiver"
                else -> null
            }
            val parsed = SetupInvitePayload.parse(raw, expectedRole = null)
            if (expected != null && parsed.role != expected) {
                setupErrorMsg = "Setup invite is for ${parsed.role.uppercase()} (switched role selection automatically)."
            } else {
                setupErrorMsg = null
            }
            chosenRole = if (parsed.role == "sender") AppMode.SENDER else AppMode.RECEIVER
            val cfg = parsed.instanceConfig
            relayUrl = cfg.relayUrl
            supabaseUrl = cfg.supabaseUrl
            supabaseKey = cfg.supabasePublishableKey
            firebaseApiKey = cfg.firebaseApiKey
            firebaseAppId = cfg.firebaseAppId
            firebaseSenderId = cfg.firebaseSenderId
            firebaseProjectId = cfg.firebaseProjectId
            invite = parsed.inviteToken
            setupLoadedNotice = "${parsed.role.uppercase()} • ${cfg.firebaseProjectId} (${cfg.qrOrigin()})"
            scanningQr = false
            showAdvanced = false
        } catch (ex: SetupConfigException) {
            setupErrorMsg = if (ex.kind == SetupErrorKind.WRONG_ROLE) ex.message ?: invalidErr else invalidErr
        } catch (_: Exception) {
            setupErrorMsg = invalidErr
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.onboard_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.testTag("onboard_title")
        )
        Text(
            text = stringResource(R.string.onboard_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.onboard_working), style = MaterialTheme.typography.bodySmall)
        }

        // Quick Setup QR / Link scanner available at step 0
        Button(
            onClick = {
                if (hasCameraPermission) scanningQr = !scanningQr else onRequestCamera()
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("onboard_scan_qr_btn")
        ) {
            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(if (scanningQr && hasCameraPermission) R.string.onboard_stop_scan else R.string.onboard_scan_qr))
        }

        if (scanningQr && hasCameraPermission) {
            QrScannerCameraPreview(
                onQrBytesScanned = { bytes -> applySetupText(String(bytes, StandardCharsets.UTF_8)) },
                modifier = Modifier.fillMaxWidth().height(240.dp)
            )
        }

        OutlinedTextField(
            value = setupInput,
            onValueChange = { setupInput = it },
            label = { Text(stringResource(R.string.onboard_paste_link_label)) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("onboard_paste_input")
        )
        OutlinedButton(
            onClick = { applySetupText(setupInput) },
            enabled = !busy && setupInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("onboard_apply_btn")
        ) {
            Text(stringResource(R.string.onboard_apply_link))
        }

        setupLoadedNotice?.let { notice ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth().testTag("onboard_loaded_card")
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        Icons.Rounded.VerifiedUser,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        setupErrorMsg?.let { msg ->
            Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Text(
            text = stringResource(R.string.onboard_choose_role_title),
            style = MaterialTheme.typography.titleMedium
        )

        RoleSelectionCard(
            title = stringResource(R.string.onboard_role_sender_title),
            description = stringResource(R.string.onboard_role_sender_desc),
            selected = chosenRole == AppMode.SENDER,
            icon = { Icon(Icons.Rounded.Sms, contentDescription = null) },
            onClick = {
                chosenRole = AppMode.SENDER
                if (pendingSetupPayload != null && pendingSetupPayload.role != "sender") {
                    onClearPendingSetup()
                }
            },
            tag = "role_card_sender"
        )

        RoleSelectionCard(
            title = stringResource(R.string.onboard_role_receiver_title),
            description = stringResource(R.string.onboard_role_receiver_desc),
            selected = chosenRole == AppMode.RECEIVER,
            icon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
            onClick = {
                chosenRole = AppMode.RECEIVER
                if (pendingSetupPayload != null && pendingSetupPayload.role != "receiver") {
                    onClearPendingSetup()
                }
            },
            tag = "role_card_receiver"
        )

        if (chosenRole == AppMode.SENDER || chosenRole == AppMode.RECEIVER) {
            val activeRole = chosenRole!!
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text(stringResource(R.string.onboard_device_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("onboard_label_input")
            )
            OutlinedTextField(
                value = invite,
                onValueChange = { invite = it },
                label = { Text(stringResource(R.string.onboard_invite_label)) },
                singleLine = false,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("onboard_invite_input")
            )

            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(stringResource(if (showAdvanced) R.string.onboard_advanced_hide else R.string.onboard_advanced_show))
            }

            if (showAdvanced) {
                InstanceFieldsBlock(
                    busy = busy,
                    relayUrl = relayUrl,
                    onRelayUrl = { relayUrl = it },
                    supabaseUrl = supabaseUrl,
                    onSupabaseUrl = { supabaseUrl = it },
                    supabaseKey = supabaseKey,
                    onSupabaseKey = { supabaseKey = it },
                    firebaseApiKey = firebaseApiKey,
                    onFirebaseApiKey = { firebaseApiKey = it },
                    firebaseAppId = firebaseAppId,
                    onFirebaseAppId = { firebaseAppId = it },
                    firebaseSenderId = firebaseSenderId,
                    onFirebaseSenderId = { firebaseSenderId = it },
                    firebaseProjectId = firebaseProjectId,
                    onFirebaseProjectId = { firebaseProjectId = it }
                )
            }

            if (errorCode != null && errorCode != ReceiverErrorCode.NONE) {
                Text(
                    text = errorCodeText(errorCode),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Button(
                onClick = {
                    try {
                        val cfg = InstanceConfig.fromFields(
                            relayUrl = relayUrl,
                            supabaseUrl = supabaseUrl,
                            supabasePublishableKey = supabaseKey,
                            firebaseApiKey = firebaseApiKey,
                            firebaseAppId = firebaseAppId,
                            firebaseSenderId = firebaseSenderId,
                            firebaseProjectId = firebaseProjectId
                        )
                        setupErrorMsg = null
                        onConfirmRoleAndEnroll(activeRole, cfg, invite, label)
                    } catch (_: SetupConfigException) {
                        setupErrorMsg = invalidErr
                    }
                },
                enabled = !busy && invite.isNotBlank() && label.isNotBlank() &&
                    relayUrl.isNotBlank() && supabaseKey.isNotBlank() &&
                    firebaseApiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                    firebaseSenderId.isNotBlank() && firebaseProjectId.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("onboard_enroll_submit")
            ) {
                Text(
                    stringResource(
                        if (activeRole == AppMode.SENDER) R.string.onboard_enroll_sender_btn
                        else R.string.onboard_enroll_receiver_btn
                    )
                )
            }

            // Allow entering the selected mode directly even before enrolling (e.g., to inspect SMS inbox or diagnostics first)
            OutlinedButton(
                onClick = { onChooseRoleOnly(activeRole) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("onboard_enter_mode_btn")
            ) {
                Text(
                    stringResource(
                        R.string.onboard_continue_role_fmt,
                        if (activeRole == AppMode.SENDER) "Sender" else "Receiver"
                    )
                )
            }
        }
    }
}

@Composable
private fun RoleSelectionCard(
    title: String,
    description: String,
    selected: Boolean,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    tag: String
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            icon()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun InstanceFieldsBlock(
    busy: Boolean,
    relayUrl: String,
    onRelayUrl: (String) -> Unit,
    supabaseUrl: String,
    onSupabaseUrl: (String) -> Unit,
    supabaseKey: String,
    onSupabaseKey: (String) -> Unit,
    firebaseApiKey: String,
    onFirebaseApiKey: (String) -> Unit,
    firebaseAppId: String,
    onFirebaseAppId: (String) -> Unit,
    firebaseSenderId: String,
    onFirebaseSenderId: (String) -> Unit,
    firebaseProjectId: String,
    onFirebaseProjectId: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = relayUrl,
            onValueChange = onRelayUrl,
            label = { Text(stringResource(R.string.onboard_relay_url_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = supabaseUrl,
            onValueChange = onSupabaseUrl,
            label = { Text(stringResource(R.string.onboard_supabase_url_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = supabaseKey,
            onValueChange = onSupabaseKey,
            label = { Text(stringResource(R.string.onboard_supabase_key_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = firebaseApiKey,
            onValueChange = onFirebaseApiKey,
            label = { Text(stringResource(R.string.onboard_firebase_api_key_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = firebaseAppId,
            onValueChange = onFirebaseAppId,
            label = { Text(stringResource(R.string.onboard_firebase_app_id_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = firebaseSenderId,
            onValueChange = onFirebaseSenderId,
            label = { Text(stringResource(R.string.onboard_firebase_sender_id_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = firebaseProjectId,
            onValueChange = onFirebaseProjectId,
            label = { Text(stringResource(R.string.onboard_firebase_project_id_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
