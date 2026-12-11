package `in`.relaysms.v2.receiver

import android.content.Context
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import relay.ConsentUiSnapshot
import relay.InstanceConfig
import relay.OtpDisplayState
import relay.PairedPeerInfo
import relay.PairingUiState
import relay.PeerConsentView
import relay.ReceiverErrorCode
import relay.ReceiverStatusSnapshot
import relay.SetupConfigException
import relay.SetupErrorKind
import relay.SetupInvitePayload

@Composable
fun ReceiverAppRoot(
    phase: RuntimePhase,
    currentInstanceConfig: InstanceConfig? = null,
    busy: Boolean,
    lastUiError: ReceiverErrorCode?,
    selectedTab: ReceiverTab,
    hasCameraPermission: Boolean,
    hasNotificationPermission: Boolean,
    consent: ConsentUiSnapshot,
    otpState: OtpDisplayState,
    pairingUi: PairingUiState,
    pairedPeers: List<PairedPeerInfo>,
    status: ReceiverStatusSnapshot,
    onSelectTab: (ReceiverTab) -> Unit,
    onRetryBiometricGate: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestCamera: () -> Unit,
    onEnroll: (config: InstanceConfig, invite: String, label: String) -> Unit,
    onEmergencyCloseAll: () -> Unit,
    onConfirmResetForRePair: () -> Unit,
    onStartScan: () -> Unit,
    onQrBytesScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairing: () -> Unit,
    onUnpair: (String) -> Unit,
    onOpenOrExtend: (senderId: String, durationMs: Long) -> Unit,
    onCloseWindow: (senderId: String) -> Unit,
    onCopyOtp: (String) -> Unit,
    onClearOtpNow: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp)
    ) {
        when (phase) {
            RuntimePhase.BIOMETRIC_BLOCKED -> BiometricBlockedScreen(onRetryBiometricGate)
            RuntimePhase.KEY_INVALIDATED,
            RuntimePhase.KEY_MISSING -> RePairRequiredScreen(
                isRollback = false,
                openWindowsCount = consent.openCount,
                onEmergencyCloseAll = onEmergencyCloseAll,
                onConfirmReset = onConfirmResetForRePair
            )
            RuntimePhase.ROLLBACK_OR_CORRUPT -> RePairRequiredScreen(
                isRollback = true,
                openWindowsCount = consent.openCount,
                onEmergencyCloseAll = onEmergencyCloseAll,
                onConfirmReset = onConfirmResetForRePair
            )
            RuntimePhase.UNENROLLED -> EnrollmentScreen(
                initialConfig = currentInstanceConfig,
                hasCameraPermission = hasCameraPermission,
                onRequestCamera = onRequestCamera,
                busy = busy,
                errorCode = lastUiError,
                onSubmit = onEnroll
            )
            RuntimePhase.READY -> ReadyMainScreen(
                selectedTab = selectedTab,
                busy = busy,
                lastUiError = lastUiError,
                hasCameraPermission = hasCameraPermission,
                hasNotificationPermission = hasNotificationPermission,
                consent = consent,
                otpState = otpState,
                pairingUi = pairingUi,
                pairedPeers = pairedPeers,
                status = status,
                onSelectTab = onSelectTab,
                onRequestNotifications = onRequestNotifications,
                onRequestCamera = onRequestCamera,
                onStartScan = onStartScan,
                onQrBytesScanned = onQrBytesScanned,
                onCancelPairing = onCancelPairing,
                onConfirmPairing = onConfirmPairing,
                onUnpair = onUnpair,
                onOpenOrExtend = onOpenOrExtend,
                onCloseWindow = onCloseWindow,
                onCopyOtp = onCopyOtp,
                onClearOtpNow = onClearOtpNow,
                onSyncNow = onSyncNow,
                onCheckHealth = onCheckHealth
            )
        }
    }
}

@Composable
private fun BiometricBlockedScreen(onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.biometric_blocked_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("biometric_blocked_title")
        )
        Text(
            text = stringResource(R.string.biometric_blocked_body),
            style = MaterialTheme.typography.bodyLarge
        )
        Button(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth().testTag("biometric_retry_button")
        ) {
            Text(stringResource(R.string.biometric_retry_check))
        }
    }
}

@Composable
private fun RePairRequiredScreen(
    isRollback: Boolean,
    openWindowsCount: Int,
    onEmergencyCloseAll: () -> Unit,
    onConfirmReset: () -> Unit
) {
    var askConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(if (isRollback) R.string.rollback_title else R.string.invalidated_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag(if (isRollback) "rollback_title" else "invalidated_key_title")
        )
        Text(
            text = stringResource(if (isRollback) R.string.rollback_body else R.string.invalidated_body),
            style = MaterialTheme.typography.bodyLarge
        )
        if (!isRollback && openWindowsCount > 0) {
            Button(
                onClick = onEmergencyCloseAll,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().testTag("emergency_close_button")
            ) {
                Text(stringResource(R.string.emergency_close_all, openWindowsCount))
            }
        }
        OutlinedButton(
            onClick = { askConfirm = true },
            modifier = Modifier.fillMaxWidth().testTag("reset_repair_button")
        ) {
            Text(stringResource(R.string.reset_repair_button))
        }
    }

    if (askConfirm) {
        AlertDialog(
            onDismissRequest = { askConfirm = false },
            title = { Text(stringResource(R.string.reset_confirm_title)) },
            text = { Text(stringResource(R.string.reset_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    askConfirm = false
                    onConfirmReset()
                }) {
                    Text(stringResource(R.string.reset_confirm_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { askConfirm = false }) {
                    Text(stringResource(R.string.pair_cancel))
                }
            }
        )
    }
}

@Composable
private fun EnrollmentScreen(
    initialConfig: InstanceConfig?,
    hasCameraPermission: Boolean,
    onRequestCamera: () -> Unit,
    busy: Boolean,
    errorCode: ReceiverErrorCode?,
    onSubmit: (InstanceConfig, String, String) -> Unit
) {
    var setupInput by remember { mutableStateOf("") }
    var scanningSetupQr by remember { mutableStateOf(false) }
    var showAdvancedFields by remember { mutableStateOf(initialConfig == null) }
    var setupLoadedNotice by remember { mutableStateOf<Pair<String, String>?>(null) }
    var setupErrorKind by remember { mutableStateOf<SetupErrorKind?>(null) }

    var invite by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var relayUrl by remember(initialConfig) { mutableStateOf(initialConfig?.relayUrl.orEmpty()) }
    var supabaseUrl by remember(initialConfig) { mutableStateOf(initialConfig?.supabaseUrl.orEmpty()) }
    var supabaseKey by remember(initialConfig) { mutableStateOf(initialConfig?.supabasePublishableKey.orEmpty()) }
    var firebaseApiKey by remember(initialConfig) { mutableStateOf(initialConfig?.firebaseApiKey.orEmpty()) }
    var firebaseAppId by remember(initialConfig) { mutableStateOf(initialConfig?.firebaseAppId.orEmpty()) }
    var firebaseSenderId by remember(initialConfig) { mutableStateOf(initialConfig?.firebaseSenderId.orEmpty()) }
    var firebaseProjectId by remember(initialConfig) { mutableStateOf(initialConfig?.firebaseProjectId.orEmpty()) }

    fun applySetupText(raw: String) {
        try {
            val payload = SetupInvitePayload.parse(raw, expectedRole = "receiver")
            val cfg = payload.instanceConfig
            relayUrl = cfg.relayUrl
            supabaseUrl = cfg.supabaseUrl
            supabaseKey = cfg.supabasePublishableKey
            firebaseApiKey = cfg.firebaseApiKey
            firebaseAppId = cfg.firebaseAppId
            firebaseSenderId = cfg.firebaseSenderId
            firebaseProjectId = cfg.firebaseProjectId
            invite = payload.inviteToken
            setupLoadedNotice = cfg.firebaseProjectId to cfg.qrOrigin()
            setupErrorKind = null
            scanningSetupQr = false
            showAdvancedFields = false
        } catch (ex: SetupConfigException) {
            setupErrorKind = ex.kind
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.enroll_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.testTag("enroll_title")
        )
        Text(text = stringResource(R.string.enroll_subtitle), style = MaterialTheme.typography.bodyMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    if (hasCameraPermission) {
                        scanningSetupQr = !scanningSetupQr
                    } else {
                        onRequestCamera()
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).testTag("enroll_scan_setup_qr_button")
            ) {
                Text(
                    stringResource(
                        if (scanningSetupQr && hasCameraPermission) R.string.enroll_stop_scan
                        else R.string.enroll_scan_setup_qr
                    )
                )
            }
        }

        if (scanningSetupQr && hasCameraPermission) {
            Text(stringResource(R.string.enroll_setup_scan_hint), style = MaterialTheme.typography.bodySmall)
            QrScannerCameraPreview(
                onQrBytesScanned = { bytes ->
                    applySetupText(String(bytes, StandardCharsets.UTF_8))
                },
                modifier = Modifier.fillMaxWidth().height(260.dp)
            )
        } else if (scanningSetupQr && !hasCameraPermission) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.pair_camera_rationale))
                    Button(onClick = onRequestCamera) {
                        Text(stringResource(R.string.pair_grant_camera))
                    }
                }
            }
        }

        OutlinedTextField(
            value = setupInput,
            onValueChange = { setupInput = it },
            label = { Text(stringResource(R.string.enroll_paste_link_label)) },
            singleLine = false,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("enroll_setup_paste_input")
        )
        OutlinedButton(
            onClick = { applySetupText(setupInput) },
            enabled = !busy && setupInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("enroll_apply_link_button")
        ) {
            Text(stringResource(R.string.enroll_apply_link))
        }

        setupLoadedNotice?.let { (proj, origin) ->
            Card(modifier = Modifier.fillMaxWidth().testTag("enroll_setup_loaded_card")) {
                Text(
                    text = stringResource(R.string.enroll_setup_loaded, proj, origin),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        OutlinedTextField(
            value = label,
            onValueChange = { label = it },
            label = { Text(stringResource(R.string.enroll_label_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("enroll_label_input")
        )
        OutlinedTextField(
            value = invite,
            onValueChange = { invite = it },
            label = { Text(stringResource(R.string.enroll_invite_label)) },
            singleLine = false,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("enroll_invite_input")
        )

        TextButton(
            onClick = { showAdvancedFields = !showAdvancedFields },
            modifier = Modifier.testTag("enroll_toggle_advanced")
        ) {
            Text(stringResource(if (showAdvancedFields) R.string.enroll_advanced_hide else R.string.enroll_advanced_show))
        }

        if (showAdvancedFields) {
            OutlinedTextField(
                value = relayUrl,
                onValueChange = { relayUrl = it },
                label = { Text(stringResource(R.string.enroll_relay_url_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_url_input")
            )
            OutlinedTextField(
                value = supabaseUrl,
                onValueChange = { supabaseUrl = it },
                label = { Text(stringResource(R.string.enroll_supabase_url_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_supabase_url_input")
            )
            OutlinedTextField(
                value = supabaseKey,
                onValueChange = { supabaseKey = it },
                label = { Text(stringResource(R.string.enroll_supabase_key_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_supabase_key_input")
            )
            OutlinedTextField(
                value = firebaseApiKey,
                onValueChange = { firebaseApiKey = it },
                label = { Text(stringResource(R.string.enroll_firebase_api_key_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_fb_api_key_input")
            )
            OutlinedTextField(
                value = firebaseAppId,
                onValueChange = { firebaseAppId = it },
                label = { Text(stringResource(R.string.enroll_firebase_app_id_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_fb_app_id_input")
            )
            OutlinedTextField(
                value = firebaseSenderId,
                onValueChange = { firebaseSenderId = it },
                label = { Text(stringResource(R.string.enroll_firebase_sender_id_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_fb_sender_id_input")
            )
            OutlinedTextField(
                value = firebaseProjectId,
                onValueChange = { firebaseProjectId = it },
                label = { Text(stringResource(R.string.enroll_firebase_project_id_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("enroll_fb_project_id_input")
            )
        }

        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.enroll_working), style = MaterialTheme.typography.bodySmall)
        }
        setupErrorKind?.let { kind ->
            Text(
                text = stringResource(
                    if (kind == SetupErrorKind.WRONG_ROLE) R.string.enroll_setup_err_wrong_role
                    else R.string.enroll_setup_err_invalid
                ),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("enroll_setup_error")
            )
        }
        if (errorCode != null && errorCode != ReceiverErrorCode.NONE) {
            Text(
                text = errorString(errorCode),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("enroll_error")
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
                    setupErrorKind = null
                    onSubmit(cfg, invite, label)
                } catch (ex: SetupConfigException) {
                    setupErrorKind = ex.kind
                }
            },
            enabled = !busy && invite.isNotBlank() && label.isNotBlank() && relayUrl.isNotBlank() &&
                supabaseKey.isNotBlank() && firebaseApiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                firebaseSenderId.isNotBlank() && firebaseProjectId.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("enroll_submit_button")
        ) {
            Text(stringResource(R.string.enroll_submit))
        }
    }
}

@Composable
private fun ReadyMainScreen(
    selectedTab: ReceiverTab,
    busy: Boolean,
    lastUiError: ReceiverErrorCode?,
    hasCameraPermission: Boolean,
    hasNotificationPermission: Boolean,
    consent: ConsentUiSnapshot,
    otpState: OtpDisplayState,
    pairingUi: PairingUiState,
    pairedPeers: List<PairedPeerInfo>,
    status: ReceiverStatusSnapshot,
    onSelectTab: (ReceiverTab) -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestCamera: () -> Unit,
    onStartScan: () -> Unit,
    onQrBytesScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairing: () -> Unit,
    onUnpair: (String) -> Unit,
    onOpenOrExtend: (String, Long) -> Unit,
    onCloseWindow: (String) -> Unit,
    onCopyOtp: (String) -> Unit,
    onClearOtpNow: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
            Tab(
                selected = selectedTab == ReceiverTab.CONSENT,
                onClick = { onSelectTab(ReceiverTab.CONSENT) },
                text = { Text(stringResource(R.string.tab_consent)) },
                modifier = Modifier.testTag("tab_consent")
            )
            Tab(
                selected = selectedTab == ReceiverTab.CODE,
                onClick = { onSelectTab(ReceiverTab.CODE) },
                text = { Text(stringResource(R.string.tab_code)) },
                modifier = Modifier.testTag("tab_code")
            )
            Tab(
                selected = selectedTab == ReceiverTab.PAIR,
                onClick = { onSelectTab(ReceiverTab.PAIR) },
                text = { Text(stringResource(R.string.tab_pair)) },
                modifier = Modifier.testTag("tab_pair")
            )
            Tab(
                selected = selectedTab == ReceiverTab.STATUS,
                onClick = { onSelectTab(ReceiverTab.STATUS) },
                text = { Text(stringResource(R.string.tab_status)) },
                modifier = Modifier.testTag("tab_status")
            )
        }

        if (!hasNotificationPermission) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onRequestNotifications,
                modifier = Modifier.fillMaxWidth().testTag("allow_notifications_button")
            ) {
                Text(stringResource(R.string.action_allow_notifications))
            }
        }

        if (lastUiError != null && lastUiError != ReceiverErrorCode.NONE) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = errorString(lastUiError),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("main_error_banner")
            )
        }

        Spacer(Modifier.height(12.dp))

        when (selectedTab) {
            ReceiverTab.CONSENT -> ConsentTab(
                consent = consent,
                busy = busy,
                onSyncNow = onSyncNow,
                onOpenOrExtend = onOpenOrExtend,
                onCloseWindow = onCloseWindow
            )
            ReceiverTab.CODE -> CodeTab(
                otpState = otpState,
                onCopy = onCopyOtp,
                onClearNow = onClearOtpNow
            )
            ReceiverTab.PAIR -> PairTab(
                pairingUi = pairingUi,
                pairedPeers = pairedPeers,
                hasCameraPermission = hasCameraPermission,
                busy = busy,
                onRequestCamera = onRequestCamera,
                onStartScan = onStartScan,
                onQrBytesScanned = onQrBytesScanned,
                onCancelPairing = onCancelPairing,
                onConfirmPairing = onConfirmPairing,
                onUnpair = onUnpair
            )
            ReceiverTab.STATUS -> StatusTab(
                status = status,
                onCheckHealth = onCheckHealth,
                onSyncNow = onSyncNow
            )
        }
    }
}

@Composable
private fun ConsentTab(
    consent: ConsentUiSnapshot,
    busy: Boolean,
    onSyncNow: () -> Unit,
    onOpenOrExtend: (String, Long) -> Unit,
    onCloseWindow: (String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.consent_title), style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = onSyncNow, modifier = Modifier.testTag("sync_now_button")) {
                Text(stringResource(R.string.action_sync_now))
            }
        }

        if (consent.peers.isEmpty()) {
            Text(
                text = stringResource(R.string.consent_no_peers),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("consent_empty_peers")
            )
        } else {
            for (peerView in consent.peers) {
                SenderConsentCard(
                    view = peerView,
                    busy = busy,
                    onOpenOrExtend = onOpenOrExtend,
                    onCloseWindow = onCloseWindow
                )
            }
        }
    }
}

@Composable
private fun SenderConsentCard(
    view: PeerConsentView,
    busy: Boolean,
    onOpenOrExtend: (String, Long) -> Unit,
    onCloseWindow: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("consent_card_${view.peer.id}"),
        colors = CardDefaults.cardColors(
            containerColor = if (view.isOpen) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(view.peer.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (view.isOpen) {
                val totalSec = (view.remainingMs / 1000L).toInt()
                Text(
                    text = stringResource(R.string.consent_status_open, totalSec / 60, totalSec % 60),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("consent_open_timer_${view.peer.id}")
                )
                Text(
                    text = stringResource(if (view.ackReceived) R.string.consent_ack_yes else R.string.consent_ack_no),
                    style = MaterialTheme.typography.bodySmall
                )
                val sessSec = (view.sessionRemainingMs / 1000L).toInt()
                Text(
                    text = stringResource(R.string.consent_session_left, sessSec / 60, sessSec % 60),
                    style = MaterialTheme.typography.bodySmall
                )

                if (view.availableExtendDurationsMs.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (dur in view.availableExtendDurationsMs) {
                            val mins = (dur / 60_000L).toInt()
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { onOpenOrExtend(view.peer.id, dur) },
                                modifier = Modifier.testTag("extend_${view.peer.id}_$mins")
                            ) {
                                Text(stringResource(R.string.consent_extend_prefix, mins))
                            }
                        }
                    }
                }

                // R3: Large, unmistakable Close button always reachable.
                Button(
                    onClick = { onCloseWindow(view.peer.id) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().height(52.dp).testTag("close_window_${view.peer.id}")
                ) {
                    Text(stringResource(R.string.consent_close_button), fontWeight = FontWeight.Bold)
                }
            } else {
                Text(
                    text = stringResource(R.string.consent_status_closed),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("consent_closed_status_${view.peer.id}")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        enabled = !busy,
                        onClick = { onOpenOrExtend(view.peer.id, 300_000L) },
                        modifier = Modifier.weight(1f).testTag("open_5_${view.peer.id}")
                    ) { Text(stringResource(R.string.consent_duration_5)) }
                    Button(
                        enabled = !busy,
                        onClick = { onOpenOrExtend(view.peer.id, 600_000L) },
                        modifier = Modifier.weight(1f).testTag("open_10_${view.peer.id}")
                    ) { Text(stringResource(R.string.consent_duration_10)) }
                    Button(
                        enabled = !busy,
                        onClick = { onOpenOrExtend(view.peer.id, 900_000L) },
                        modifier = Modifier.weight(1f).testTag("open_15_${view.peer.id}")
                    ) { Text(stringResource(R.string.consent_duration_15)) }
                }
            }
        }
    }
}

@Composable
private fun CodeTab(
    otpState: OtpDisplayState,
    onCopy: (String) -> Unit,
    onClearNow: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(stringResource(R.string.code_title), style = MaterialTheme.typography.titleLarge)
        val item = otpState.item
        if (item == null) {
            Text(
                text = stringResource(R.string.code_empty),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("code_empty_text")
            )
        } else {
            val formattedTime = remember(item.createdAtMs) {
                DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(item.createdAtMs))
            }
            Card(modifier = Modifier.fillMaxWidth().testTag("code_card")) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.code_from_sender, item.senderLabel, item.addressText),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("code_sender_label")
                    )
                    Text(
                        text = stringResource(R.string.code_received_time, formattedTime),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = item.bodyText,
                        fontSize = 28.sp,
                        lineHeight = 36.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.testTag("code_body_text")
                    )
                    Text(
                        text = stringResource(R.string.code_clearing_in, otpState.remainingSeconds),
                        color = MaterialTheme.colorScheme.secondary,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.testTag("code_countdown_text")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { onCopy(item.bodyText) },
                            modifier = Modifier.weight(1f).testTag("code_copy_button")
                        ) {
                            Text(stringResource(R.string.code_copy))
                        }
                        OutlinedButton(
                            onClick = onClearNow,
                            modifier = Modifier.weight(1f).testTag("code_clear_button")
                        ) {
                            Text(stringResource(R.string.code_clear_now))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PairTab(
    pairingUi: PairingUiState,
    pairedPeers: List<PairedPeerInfo>,
    hasCameraPermission: Boolean,
    busy: Boolean,
    onRequestCamera: () -> Unit,
    onStartScan: () -> Unit,
    onQrBytesScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairing: () -> Unit,
    onUnpair: (String) -> Unit
) {
    var confirmUnpairPeer by remember { mutableStateOf<PairedPeerInfo?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        when (pairingUi) {
            PairingUiState.Idle,
            is PairingUiState.Failed -> {
                if (pairingUi is PairingUiState.Failed) {
                    Text(
                        text = errorString(pairingUi.code),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("pair_error_text")
                    )
                }
                Button(
                    onClick = onStartScan,
                    modifier = Modifier.fillMaxWidth().testTag("pair_scan_button")
                ) {
                    Text(stringResource(R.string.pair_scan_sender_qr))
                }
                Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.titleMedium)
                if (pairedPeers.isEmpty()) {
                    Text(stringResource(R.string.pair_none), style = MaterialTheme.typography.bodyMedium)
                } else {
                    for (peer in pairedPeers) {
                        Card(modifier = Modifier.fillMaxWidth().testTag("paired_peer_${peer.id}")) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(peer.label, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = stringResource(R.string.pair_fp_prefix, peer.digits),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                OutlinedButton(
                                    onClick = { confirmUnpairPeer = peer },
                                    modifier = Modifier.testTag("unpair_${peer.id}")
                                ) {
                                    Text(stringResource(R.string.pair_unpair))
                                }
                            }
                        }
                    }
                }
            }

            PairingUiState.ScanningSenderQr -> {
                Text(stringResource(R.string.pair_scanning_hint), style = MaterialTheme.typography.titleMedium)
                if (!hasCameraPermission) {
                    Text(stringResource(R.string.pair_camera_rationale))
                    Button(onClick = onRequestCamera, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.pair_grant_camera))
                    }
                } else {
                    QrScannerCameraPreview(
                        onQrBytesScanned = onQrBytesScanned,
                        modifier = Modifier.fillMaxWidth().height(320.dp)
                    )
                }
                OutlinedButton(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.pair_cancel))
                }
            }

            is PairingUiState.ComparingFingerprints -> {
                Text(stringResource(R.string.pair_compare_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.pair_compare_instruction), style = MaterialTheme.typography.bodyMedium)

                val bmp = remember(pairingUi.receiverQrEncoded) {
                    QrCodeSupport.generateQrBitmap(pairingUi.receiverQrEncoded, 440).asImageBitmap()
                }
                Image(
                    bitmap = bmp,
                    contentDescription = stringResource(R.string.pair_compare_title),
                    modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally).testTag("receiver_qr_image")
                )

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.pair_self_fp_label), fontWeight = FontWeight.Bold)
                        Text(pairingUi.selfFp.words, fontFamily = FontFamily.Monospace)
                        Text(pairingUi.selfFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.pair_peer_fp_label, pairingUi.senderQr.label),
                            fontWeight = FontWeight.Bold
                        )
                        Text(pairingUi.peerFp.words, fontFamily = FontFamily.Monospace)
                        Text(pairingUi.peerFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }

                pairingUi.recoverableError?.let { code ->
                    Text(errorString(code), color = MaterialTheme.colorScheme.error)
                }

                Button(
                    enabled = !busy && !pairingUi.isConfirming,
                    onClick = onConfirmPairing,
                    modifier = Modifier.fillMaxWidth().testTag("confirm_pair_button")
                ) {
                    Text(stringResource(R.string.pair_confirm_match))
                }
                OutlinedButton(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.pair_cancel))
                }
            }

            is PairingUiState.AwaitingRouteApproval -> {
                Text(
                    text = stringResource(R.string.pair_awaiting_admin, pairingUi.senderLabel),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("pair_awaiting_approval_text")
                )
                Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.pair_done))
                }
            }
        }
    }

    confirmUnpairPeer?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmUnpairPeer = null },
            title = { Text(stringResource(R.string.pair_unpair_confirm_title, target.label)) },
            text = { Text(stringResource(R.string.pair_unpair_confirm_body, target.label)) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = target.id
                    confirmUnpairPeer = null
                    onUnpair(sid)
                }) {
                    Text(stringResource(R.string.pair_unpair))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnpairPeer = null }) {
                    Text(stringResource(R.string.pair_cancel))
                }
            }
        )
    }
}

@Composable
private fun QrScannerCameraPreview(
    onQrBytesScanned: (ByteArray) -> Unit,
    modifier: Modifier = Modifier
) {
    val context: Context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { analysisExecutor.shutdown() }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener(
                {
                    val provider = runCatching { cameraProviderFuture.get() }.getOrNull() ?: return@addListener
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { ia ->
                            ia.setAnalyzer(analysisExecutor, QrCodeSupport.CameraQrAnalyzer(onQrBytesScanned))
                        }
                    runCatching {
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    }
                },
                ContextCompat.getMainExecutor(ctx)
            )
            previewView
        }
    )
}

@Composable
private fun StatusTab(
    status: ReceiverStatusSnapshot,
    onCheckHealth: () -> Unit,
    onSyncNow: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleLarge)
        StatusRow(
            stringResource(R.string.status_relay_label),
            when (status.relayReachable) {
                true -> stringResource(R.string.status_yes)
                false -> stringResource(R.string.status_no)
                null -> stringResource(R.string.status_unknown)
            },
            tag = "status_relay"
        )
        StatusRow(
            stringResource(R.string.status_cred_label),
            stringResource(if (status.credentialValid) R.string.status_yes else R.string.status_no),
            tag = "status_credential"
        )
        StatusRow(stringResource(R.string.status_backing_label), status.keyBacking, tag = "status_backing")
        StatusRow(
            stringResource(R.string.status_push_label),
            stringResource(if (status.pushTokenRegistered) R.string.status_yes else R.string.status_no),
            tag = "status_push"
        )
        StatusRow(
            stringResource(R.string.status_windows_label),
            status.openWindowsCount.toString(),
            tag = "status_windows"
        )
        StatusRow(
            stringResource(R.string.status_wakes_label),
            status.fcmWakeCount.toString(),
            tag = "status_wakes"
        )
        StatusRow(
            stringResource(R.string.status_last_error_label),
            errorString(status.lastErrorCode),
            tag = "status_last_error"
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onCheckHealth, modifier = Modifier.weight(1f).testTag("status_health_button")) {
                Text(stringResource(R.string.status_check_relay))
            }
            OutlinedButton(onClick = onSyncNow, modifier = Modifier.weight(1f).testTag("status_sync_button")) {
                Text(stringResource(R.string.action_sync_now))
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, tag: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag(tag)
        )
    }
}

@Composable
private fun errorString(code: ReceiverErrorCode): String = when (code) {
    ReceiverErrorCode.NONE -> stringResource(R.string.err_none)
    ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE -> stringResource(R.string.err_biometric_unavailable)
    ReceiverErrorCode.BIOMETRIC_CANCELLED -> stringResource(R.string.err_biometric_cancelled)
    ReceiverErrorCode.KEY_INVALIDATED -> stringResource(R.string.err_key_invalidated)
    ReceiverErrorCode.KEY_MISSING -> stringResource(R.string.err_key_missing)
    ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE -> stringResource(R.string.err_rollback)
    ReceiverErrorCode.AUTH_REQUIRED -> stringResource(R.string.err_auth_required)
    ReceiverErrorCode.CLOCK_OR_AUTOMATIC_TIME -> stringResource(R.string.err_clock_auto)
    ReceiverErrorCode.CLOCK_JUMP -> stringResource(R.string.err_clock_jump)
    ReceiverErrorCode.INVITE_INVALID_FORMAT -> stringResource(R.string.err_invite_format)
    ReceiverErrorCode.RELAY_HTTP_401 -> stringResource(R.string.err_http_401)
    ReceiverErrorCode.RELAY_HTTP_403 -> stringResource(R.string.err_http_403)
    ReceiverErrorCode.RELAY_HTTP_429 -> stringResource(R.string.err_http_429)
    ReceiverErrorCode.RELAY_HTTP_5XX -> stringResource(R.string.err_http_5xx)
    ReceiverErrorCode.RELAY_NETWORK_IO -> stringResource(R.string.err_network_io)
    ReceiverErrorCode.QR_INVALID -> stringResource(R.string.err_qr_invalid)
    ReceiverErrorCode.QR_WRONG_ORIGIN -> stringResource(R.string.err_qr_origin)
    ReceiverErrorCode.QR_WRONG_ROLE -> stringResource(R.string.err_qr_role)
    ReceiverErrorCode.QR_SELF_ID -> stringResource(R.string.err_qr_self)
    ReceiverErrorCode.PEER_RETIRED -> stringResource(R.string.err_peer_retired)
    ReceiverErrorCode.QR_STALE_OR_MISMATCH -> stringResource(R.string.err_qr_mismatch)
    ReceiverErrorCode.SESSION_CAP_REACHED -> stringResource(R.string.err_session_cap)
    ReceiverErrorCode.UNKNOWN_INTERNAL -> stringResource(R.string.err_unknown)
}
