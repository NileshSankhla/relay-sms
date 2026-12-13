package `in`.relaysms.v2.receiver

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import `in`.relaysms.v2.BuildConfig
import `in`.relaysms.v2.R
import `in`.relaysms.v2.ui.InstanceFieldsBlock
import `in`.relaysms.v2.ui.QrCodeSupport
import `in`.relaysms.v2.ui.QrScannerCameraPreview
import `in`.relaysms.v2.ui.ResetRoleConfirmDialog
import `in`.relaysms.v2.ui.errorCodeText
import `in`.relaysms.v2.ui.formatRemainingDuration
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.util.Date
import relay.ConsentStateModel
import relay.ConsentUiSnapshot
import relay.InstanceConfig
import relay.PairedPeerInfo
import relay.PairingUiState
import relay.PeerConsentView
import relay.ReceiverErrorCode
import relay.ReceiverStatusSnapshot
import relay.RelayedMessageItem
import relay.SetupConfigException
import relay.SetupErrorKind
import relay.SetupInvitePayload

enum class ReceiverTab { FEED, WINDOWS, PAIR, STATUS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverAppRoot(
    phase: RuntimePhase,
    currentInstanceConfig: InstanceConfig?,
    pendingSetupPayload: SetupInvitePayload?,
    busy: Boolean,
    lastUiError: ReceiverErrorCode?,
    selectedTab: ReceiverTab,
    nowWallMs: Long,
    hasCameraPermission: Boolean,
    hasNotificationPermission: Boolean,
    consent: ConsentUiSnapshot,
    feedItems: List<RelayedMessageItem>,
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
    onConfirmResetAndSwitchRole: () -> Unit,
    onStartScan: () -> Unit,
    onQrBytesScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairing: () -> Unit,
    onUnpair: (String) -> Unit,
    onOpenOrExtend: (senderId: String, durationMs: Long) -> Unit,
    onToggleAlwaysOn: (senderId: String, enable: Boolean) -> Unit,
    onCloseWindow: (senderId: String) -> Unit,
    onCopyText: (String) -> Unit,
    onClearFeedNow: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit,
    onRefreshPushToken: () -> Unit,
    consentCapturedAtMs: Long = nowWallMs
) {
    var askResetRole by remember { mutableStateOf(false) }

    when (phase) {
        RuntimePhase.BIOMETRIC_BLOCKED -> {
            Scaffold(
                topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }
            ) { padding ->
                BiometricBlockedScreen(
                    modifier = Modifier.padding(padding).padding(20.dp),
                    onRetry = onRetryBiometricGate,
                    onResetRole = { askResetRole = true }
                )
            }
        }

        RuntimePhase.KEY_INVALIDATED,
        RuntimePhase.KEY_MISSING -> {
            Scaffold(
                topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }
            ) { padding ->
                RePairRequiredScreen(
                    modifier = Modifier.padding(padding).padding(20.dp),
                    isRollback = false,
                    openWindowsCount = consent.openCount,
                    onEmergencyCloseAll = onEmergencyCloseAll,
                    onConfirmReset = onConfirmResetForRePair,
                    onResetRole = { askResetRole = true }
                )
            }
        }

        RuntimePhase.ROLLBACK_OR_CORRUPT -> {
            Scaffold(
                topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }
            ) { padding ->
                RePairRequiredScreen(
                    modifier = Modifier.padding(padding).padding(20.dp),
                    isRollback = true,
                    openWindowsCount = consent.openCount,
                    onEmergencyCloseAll = onEmergencyCloseAll,
                    onConfirmReset = onConfirmResetForRePair,
                    onResetRole = { askResetRole = true }
                )
            }
        }

        RuntimePhase.UNENROLLED -> {
            Scaffold(
                topBar = { TopAppBar(title = { Text(stringResource(R.string.onboard_role_receiver_title)) }) }
            ) { padding ->
                ReceiverEnrollmentScreen(
                    modifier = Modifier.padding(padding).padding(20.dp),
                    initialConfig = currentInstanceConfig,
                    pendingSetupPayload = pendingSetupPayload,
                    hasCameraPermission = hasCameraPermission,
                    busy = busy,
                    errorCode = lastUiError,
                    onRequestCamera = onRequestCamera,
                    onSubmit = onEnroll,
                    onResetRole = { askResetRole = true }
                )
            }
        }

        RuntimePhase.READY -> {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.app_name)) },
                        actions = {
                            if (consent.isAlwaysOnActive) {
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = MaterialTheme.shapes.small,
                                    modifier = Modifier.padding(end = 12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.AllInclusive,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                        Text(
                                            text = "Always On",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                }
                            }
                        }
                    )
                },
                bottomBar = {
                    NavigationBar {
                        NavigationBarItem(
                            selected = selectedTab == ReceiverTab.FEED,
                            onClick = { onSelectTab(ReceiverTab.FEED) },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (feedItems.isNotEmpty()) {
                                            Badge { Text(feedItems.size.toString()) }
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.MarkEmailRead, contentDescription = null)
                                }
                            },
                            label = { Text(stringResource(R.string.receiver_tab_feed)) },
                            modifier = Modifier.testTag("tab_feed")
                        )
                        NavigationBarItem(
                            selected = selectedTab == ReceiverTab.WINDOWS,
                            onClick = { onSelectTab(ReceiverTab.WINDOWS) },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (consent.openCount > 0) {
                                            Badge { Text(consent.openCount.toString()) }
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.Timer, contentDescription = null)
                                }
                            },
                            label = { Text(stringResource(R.string.receiver_tab_windows)) },
                            modifier = Modifier.testTag("tab_windows")
                        )
                        NavigationBarItem(
                            selected = selectedTab == ReceiverTab.PAIR,
                            onClick = { onSelectTab(ReceiverTab.PAIR) },
                            icon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) },
                            label = { Text(stringResource(R.string.receiver_tab_pair)) },
                            modifier = Modifier.testTag("tab_pair")
                        )
                        NavigationBarItem(
                            selected = selectedTab == ReceiverTab.STATUS,
                            onClick = { onSelectTab(ReceiverTab.STATUS) },
                            icon = { Icon(Icons.Rounded.HealthAndSafety, contentDescription = null) },
                            label = { Text(stringResource(R.string.receiver_tab_status)) },
                            modifier = Modifier.testTag("tab_status")
                        )
                    }
                }
            ) { padding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!hasNotificationPermission) {
                        OutlinedButton(
                            onClick = onRequestNotifications,
                            modifier = Modifier.fillMaxWidth().testTag("allow_notifications_button")
                        ) {
                            Icon(Icons.Rounded.Notifications, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(8.dp))
                            Text(stringResource(R.string.action_allow_notifications))
                        }
                    }

                    if (lastUiError != null && lastUiError != ReceiverErrorCode.NONE) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                            modifier = Modifier.fillMaxWidth().testTag("main_error_banner")
                        ) {
                            Text(
                                text = errorCodeText(lastUiError),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    if (busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    when (selectedTab) {
                        ReceiverTab.FEED -> FeedTab(
                            items = feedItems,
                            nowWallMs = nowWallMs,
                            onCopy = onCopyText,
                            onClearAll = onClearFeedNow,
                            onSyncNow = onSyncNow
                        )
                        ReceiverTab.WINDOWS -> WindowsTab(
                            consent = consent,
                            nowWallMs = nowWallMs,
                            consentCapturedAtMs = consentCapturedAtMs,
                            busy = busy,
                            onSyncNow = onSyncNow,
                            onOpenOrExtend = onOpenOrExtend,
                            onToggleAlwaysOn = onToggleAlwaysOn,
                            onCloseWindow = onCloseWindow
                        )
                        ReceiverTab.PAIR -> ReceiverPairTab(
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
                        ReceiverTab.STATUS -> ReceiverStatusTab(
                            status = status,
                            isAlwaysOnActive = consent.isAlwaysOnActive,
                            onCheckHealth = onCheckHealth,
                            onSyncNow = onSyncNow,
                            onRefreshPushToken = onRefreshPushToken,
                            onRequestSwitchRole = { askResetRole = true }
                        )
                    }
                }
            }
        }
    }

    if (askResetRole) {
        ResetRoleConfirmDialog(
            onConfirm = {
                askResetRole = false
                onConfirmResetAndSwitchRole()
            },
            onDismiss = { askResetRole = false }
        )
    }
}

@Composable
private fun BiometricBlockedScreen(
    modifier: Modifier = Modifier,
    onRetry: () -> Unit,
    onResetRole: () -> Unit
) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.biometric_blocked_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("biometric_blocked_title")
        )
        Text(text = stringResource(R.string.biometric_blocked_body), style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().testTag("biometric_retry_button")) {
            Text(stringResource(R.string.biometric_retry_check))
        }
        OutlinedButton(onClick = onResetRole, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.reset_switch_role_button))
        }
    }
}

@Composable
private fun RePairRequiredScreen(
    modifier: Modifier = Modifier,
    isRollback: Boolean,
    openWindowsCount: Int,
    onEmergencyCloseAll: () -> Unit,
    onConfirmReset: () -> Unit,
    onResetRole: () -> Unit
) {
    var askConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()),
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
        TextButton(onClick = onResetRole, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.reset_switch_role_button))
        }
    }

    if (askConfirm) {
        AlertDialog(
            onDismissRequest = { askConfirm = false },
            title = { Text(stringResource(R.string.reset_switch_role_title)) },
            text = { Text(stringResource(R.string.reset_switch_role_body)) },
            confirmButton = {
                TextButton(onClick = { askConfirm = false; onConfirmReset() }) {
                    Text(stringResource(R.string.reset_switch_role_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun ReceiverEnrollmentScreen(
    modifier: Modifier = Modifier,
    initialConfig: InstanceConfig?,
    pendingSetupPayload: SetupInvitePayload?,
    hasCameraPermission: Boolean,
    busy: Boolean,
    errorCode: ReceiverErrorCode?,
    onRequestCamera: () -> Unit,
    onSubmit: (InstanceConfig, String, String) -> Unit,
    onResetRole: () -> Unit
) {
    var setupInput by remember { mutableStateOf("") }
    var scanningSetupQr by remember { mutableStateOf(false) }
    var showAdvancedFields by remember(initialConfig, pendingSetupPayload) {
        mutableStateOf(initialConfig == null && pendingSetupPayload == null)
    }
    var setupErrorMsg by remember { mutableStateOf<String?>(null) }

    val seedCfg = pendingSetupPayload?.instanceConfig ?: initialConfig
    var invite by remember(pendingSetupPayload) { mutableStateOf(pendingSetupPayload?.inviteToken.orEmpty()) }
    var label by remember { mutableStateOf("") }
    var relayUrl by remember(seedCfg) { mutableStateOf(seedCfg?.relayUrl.orEmpty()) }
    var supabaseUrl by remember(seedCfg) { mutableStateOf(seedCfg?.supabaseUrl.orEmpty()) }
    var supabaseKey by remember(seedCfg) { mutableStateOf(seedCfg?.supabasePublishableKey.orEmpty()) }
    var firebaseApiKey by remember(seedCfg) { mutableStateOf(seedCfg?.firebaseApiKey.orEmpty()) }
    var firebaseAppId by remember(seedCfg) { mutableStateOf(seedCfg?.firebaseAppId.orEmpty()) }
    var firebaseSenderId by remember(seedCfg) { mutableStateOf(seedCfg?.firebaseSenderId.orEmpty()) }
    var firebaseProjectId by remember(seedCfg) { mutableStateOf(seedCfg?.firebaseProjectId.orEmpty()) }

    val invalidErr = stringResource(R.string.onboard_setup_err_invalid)
    val wrongRoleErr = stringResource(R.string.onboard_setup_err_wrong_role, "sender", "receiver")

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
            setupErrorMsg = null
            scanningSetupQr = false
            showAdvancedFields = false
        } catch (ex: SetupConfigException) {
            setupErrorMsg = if (ex.kind == SetupErrorKind.WRONG_ROLE) wrongRoleErr else invalidErr
        }
    }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        Button(
            onClick = { if (hasCameraPermission) scanningSetupQr = !scanningSetupQr else onRequestCamera() },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(if (scanningSetupQr && hasCameraPermission) R.string.onboard_stop_scan else R.string.onboard_scan_qr))
        }

        if (scanningSetupQr && hasCameraPermission) {
            QrScannerCameraPreview(
                onQrBytesScanned = { bytes -> applySetupText(String(bytes, StandardCharsets.UTF_8)) },
                modifier = Modifier.fillMaxWidth().height(220.dp)
            )
        }

        OutlinedTextField(
            value = setupInput,
            onValueChange = { setupInput = it },
            label = { Text(stringResource(R.string.onboard_paste_link_label)) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedButton(
            onClick = { applySetupText(setupInput) },
            enabled = !busy && setupInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.onboard_apply_link))
        }

        OutlinedTextField(
            value = label,
            onValueChange = { label = it },
            label = { Text(stringResource(R.string.onboard_device_label)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = invite,
            onValueChange = { invite = it },
            label = { Text(stringResource(R.string.onboard_invite_label)) },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )

        TextButton(onClick = { showAdvancedFields = !showAdvancedFields }) {
            Text(stringResource(if (showAdvancedFields) R.string.onboard_advanced_hide else R.string.onboard_advanced_show))
        }
        if (showAdvancedFields) {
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

        setupErrorMsg?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (errorCode != null && errorCode != ReceiverErrorCode.NONE) {
            Text(errorCodeText(errorCode), color = MaterialTheme.colorScheme.error)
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
                    onSubmit(cfg, invite, label)
                } catch (_: SetupConfigException) {
                    setupErrorMsg = invalidErr
                }
            },
            enabled = !busy && invite.isNotBlank() && label.isNotBlank() && relayUrl.isNotBlank() &&
                supabaseKey.isNotBlank() && firebaseApiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                firebaseSenderId.isNotBlank() && firebaseProjectId.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.onboard_enroll_receiver_btn))
        }

        TextButton(onClick = onResetRole, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.reset_switch_role_button))
        }
    }
}

@Composable
private fun FeedTab(
    items: List<RelayedMessageItem>,
    nowWallMs: Long,
    onCopy: (String) -> Unit,
    onClearAll: () -> Unit,
    onSyncNow: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(stringResource(R.string.feed_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.feed_count_fmt, items.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onSyncNow, modifier = Modifier.testTag("feed_sync_btn")) {
                    Text(stringResource(R.string.action_sync_now))
                }
                if (items.isNotEmpty()) {
                    TextButton(onClick = onClearAll, modifier = Modifier.testTag("feed_clear_all_btn")) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(stringResource(R.string.feed_clear_all))
                    }
                }
            }
        }

        if (items.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().testTag("feed_empty_card")) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(
                        Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(stringResource(R.string.feed_empty), style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items, key = { it.messageId }) { item ->
                    RelayedMessageCard(item = item, nowWallMs = nowWallMs, onCopy = onCopy)
                }
            }
        }
    }
}

@Composable
private fun RelayedMessageCard(
    item: RelayedMessageItem,
    nowWallMs: Long,
    onCopy: (String) -> Unit
) {
    val formattedTime = remember(item.createdAtMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.createdAtMs))
    }
    val remainingMs = maxOf(0L, item.expiresAtMs - nowWallMs)

    Card(modifier = Modifier.fillMaxWidth().testTag("feed_card_${item.messageId}")) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.feed_from_fmt, item.senderLabel, item.addressText),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = item.bodyText,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("feed_body_${item.messageId}")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.feed_expires_in_fmt, formatRemainingDuration(remainingMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.extractedCode != null) {
                        Button(
                            onClick = { onCopy(item.extractedCode!!) },
                            modifier = Modifier.testTag("feed_copy_otp_${item.messageId}")
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(
                                text = stringResource(R.string.feed_copy_otp_fmt, item.extractedCode!!),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        FilledTonalButton(
                            onClick = { onCopy(item.bodyText) },
                            modifier = Modifier.testTag("feed_copy_body_${item.messageId}")
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.feed_copy_body))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WindowsTab(
    consent: ConsentUiSnapshot,
    nowWallMs: Long,
    consentCapturedAtMs: Long,
    busy: Boolean,
    onSyncNow: () -> Unit,
    onOpenOrExtend: (String, Long) -> Unit,
    onToggleAlwaysOn: (String, Boolean) -> Unit,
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
            Text(stringResource(R.string.windows_title), style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = onSyncNow, modifier = Modifier.testTag("sync_now_button")) {
                Text(stringResource(R.string.action_sync_now))
            }
        }

        if (consent.peers.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().testTag("consent_empty_peers")) {
                Text(
                    text = stringResource(R.string.windows_no_peers),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            val elapsedSinceSnapshotMs = maxOf(0L, nowWallMs - consentCapturedAtMs)
            for (peerView in consent.peers) {
                SenderConsentCard(
                    view = peerView,
                    elapsedSinceSnapshotMs = elapsedSinceSnapshotMs,
                    busy = busy,
                    onOpenOrExtend = onOpenOrExtend,
                    onToggleAlwaysOn = onToggleAlwaysOn,
                    onCloseWindow = onCloseWindow
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SenderConsentCard(
    view: PeerConsentView,
    elapsedSinceSnapshotMs: Long,
    busy: Boolean,
    onOpenOrExtend: (String, Long) -> Unit,
    onToggleAlwaysOn: (String, Boolean) -> Unit,
    onCloseWindow: (String) -> Unit
) {
    val containerColor = when {
        view.isAlwaysOn -> MaterialTheme.colorScheme.secondaryContainer
        view.isOpen -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth().testTag("consent_card_${view.peer.id}"),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(view.peer.label, style = MaterialTheme.typography.titleMedium)
                if (view.isOpen) {
                    val liveRemainingMs = if (view.isAlwaysOn) {
                        view.remainingMs
                    } else {
                        maxOf(0L, view.remainingMs - elapsedSinceSnapshotMs)
                    }
                    Text(
                        text = if (view.isAlwaysOn) stringResource(R.string.windows_status_always_on)
                        else stringResource(R.string.windows_status_open_fmt, formatRemainingDuration(liveRemainingMs)),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("consent_open_timer_${view.peer.id}")
                    )
                } else {
                    Text(
                        text = stringResource(R.string.windows_status_closed),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.testTag("consent_closed_status_${view.peer.id}")
                    )
                }
            }

            if (view.isOpen) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (view.ackReceived) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = stringResource(if (view.ackReceived) R.string.windows_ack_yes else R.string.windows_ack_no),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.windows_always_on_label), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.windows_always_on_desc),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = view.isAlwaysOn,
                    enabled = !busy,
                    onCheckedChange = { enable -> onToggleAlwaysOn(view.peer.id, enable) },
                    modifier = Modifier.testTag("always_on_switch_${view.peer.id}")
                )
            }

            if (!view.isAlwaysOn) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (durMs in ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS) {
                        val labelText = when (durMs) {
                            5 * 60_000L -> stringResource(R.string.windows_dur_5m)
                            15 * 60_000L -> stringResource(R.string.windows_dur_15m)
                            60 * 60_000L -> stringResource(R.string.windows_dur_1h)
                            else -> stringResource(R.string.windows_dur_24h)
                        }
                        FilledTonalButton(
                            enabled = !busy,
                            onClick = { onOpenOrExtend(view.peer.id, durMs) },
                            modifier = Modifier.testTag("open_${durMs}_${view.peer.id}")
                        ) {
                            Text(if (view.isOpen) "+$labelText" else labelText)
                        }
                    }
                }
            }

            if (view.isOpen) {
                Button(
                    onClick = { onCloseWindow(view.peer.id) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("close_window_${view.peer.id}")
                ) {
                    Text(stringResource(R.string.windows_close_now), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ReceiverPairTab(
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
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when (pairingUi) {
            PairingUiState.Idle,
            is PairingUiState.Failed -> {
                if (pairingUi is PairingUiState.Failed) {
                    Text(
                        text = errorCodeText(pairingUi.code),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("pair_error_text")
                    )
                }
                Button(
                    onClick = onStartScan,
                    modifier = Modifier.fillMaxWidth().testTag("pair_scan_button")
                ) {
                    Text(stringResource(R.string.receiver_pair_scan_sender_qr))
                }
                Text(stringResource(R.string.receiver_pair_title), style = MaterialTheme.typography.titleMedium)
                if (pairedPeers.isEmpty()) {
                    Text(stringResource(R.string.receiver_pair_none), style = MaterialTheme.typography.bodyMedium)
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
                                    Text(peer.words, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                    Text(
                                        stringResource(R.string.pair_fp_prefix, peer.digits),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                OutlinedButton(
                                    onClick = { confirmUnpairPeer = peer },
                                    modifier = Modifier.testTag("unpair_${peer.id}")
                                ) {
                                    Text(stringResource(R.string.sender_unpair_btn))
                                }
                            }
                        }
                    }
                }
            }

            PairingUiState.ScanningSenderQr -> {
                Text(stringResource(R.string.receiver_pair_scanning_hint), style = MaterialTheme.typography.titleMedium)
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
                    Text(stringResource(R.string.action_cancel))
                }
            }

            is PairingUiState.ComparingFingerprints -> {
                Text(stringResource(R.string.receiver_pair_compare_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.receiver_pair_compare_instruction), style = MaterialTheme.typography.bodyMedium)

                val bmp = remember(pairingUi.receiverQrEncoded) {
                    QrCodeSupport.generateQrBitmap(pairingUi.receiverQrEncoded, 440).asImageBitmap()
                }
                Image(
                    bitmap = bmp,
                    contentDescription = stringResource(R.string.receiver_pair_compare_title),
                    modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally).testTag("receiver_qr_image")
                )

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.receiver_pair_self_fp_label), fontWeight = FontWeight.Bold)
                        Text(pairingUi.selfFp.words, fontFamily = FontFamily.Monospace)
                        Text(pairingUi.selfFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.receiver_pair_peer_fp_label, pairingUi.senderQr.label),
                            fontWeight = FontWeight.Bold
                        )
                        Text(pairingUi.peerFp.words, fontFamily = FontFamily.Monospace)
                        Text(pairingUi.peerFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }

                pairingUi.recoverableError?.let { code ->
                    Text(errorCodeText(code), color = MaterialTheme.colorScheme.error)
                }

                Button(
                    enabled = !busy && !pairingUi.isConfirming,
                    onClick = onConfirmPairing,
                    modifier = Modifier.fillMaxWidth().testTag("confirm_pair_button")
                ) {
                    Text(stringResource(R.string.receiver_pair_confirm_match))
                }
                OutlinedButton(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_cancel))
                }
            }

            is PairingUiState.AwaitingRouteApproval -> {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Text(
                        text = stringResource(R.string.receiver_pair_awaiting_admin, pairingUi.senderLabel),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(16.dp).testTag("pair_awaiting_approval_text")
                    )
                }
                Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_done))
                }
            }
        }
    }

    confirmUnpairPeer?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmUnpairPeer = null },
            title = { Text(stringResource(R.string.receiver_pair_unpair_confirm_title, target.label)) },
            text = { Text(stringResource(R.string.receiver_pair_unpair_confirm_body, target.label)) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = target.id
                    confirmUnpairPeer = null
                    onUnpair(sid)
                }) {
                    Text(stringResource(R.string.sender_unpair_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnpairPeer = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun ReceiverStatusTab(
    status: ReceiverStatusSnapshot,
    isAlwaysOnActive: Boolean,
    onCheckHealth: () -> Unit,
    onSyncNow: () -> Unit,
    onRefreshPushToken: () -> Unit,
    onRequestSwitchRole: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(stringResource(R.string.receiver_status_title), style = MaterialTheme.typography.titleLarge)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReceiverStatusRow(
                    stringResource(R.string.status_relay_label),
                    when (status.relayReachable) {
                        true -> stringResource(R.string.status_yes)
                        false -> stringResource(R.string.status_no)
                        null -> stringResource(R.string.status_unknown)
                    },
                    tag = "status_relay"
                )
                ReceiverStatusRow(
                    stringResource(R.string.status_cred_label),
                    stringResource(if (status.credentialValid) R.string.status_yes else R.string.status_no),
                    tag = "status_credential"
                )
                ReceiverStatusRow(stringResource(R.string.status_backing_label), status.keyBacking, tag = "status_backing")
                ReceiverStatusRow(
                    stringResource(R.string.status_push_label),
                    stringResource(if (status.pushTokenRegistered) R.string.status_yes else R.string.status_no),
                    tag = "status_push"
                )
                ReceiverStatusRow(
                    stringResource(R.string.status_windows_label),
                    if (isAlwaysOnActive) "${status.openWindowsCount} (Always On)" else status.openWindowsCount.toString(),
                    tag = "status_windows"
                )
                ReceiverStatusRow(stringResource(R.string.status_wakes_label), status.fcmWakeCount.toString(), tag = "status_wakes")
                ReceiverStatusRow(
                    stringResource(R.string.status_delivered_label),
                    "${status.deliveredCount} / ${status.rejectedCount}",
                    tag = "status_delivered"
                )
                ReceiverStatusRow(stringResource(R.string.status_last_error_label), errorCodeText(status.lastErrorCode), tag = "status_last_error")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onCheckHealth, modifier = Modifier.weight(1f).testTag("status_health_button")) {
                Text(stringResource(R.string.status_check_relay))
            }
            OutlinedButton(onClick = onSyncNow, modifier = Modifier.weight(1f).testTag("status_sync_button")) {
                Text(stringResource(R.string.action_sync_now))
            }
        }

        if (!status.pushTokenRegistered) {
            OutlinedButton(onClick = onRefreshPushToken, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.diag_register_push_btn))
            }
        }

        Text(
            text = stringResource(R.string.about_version_fmt, BuildConfig.VERSION_NAME),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedButton(
            onClick = onRequestSwitchRole,
            modifier = Modifier.fillMaxWidth().testTag("switch_role_btn")
        ) {
            Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.reset_switch_role_button))
        }
    }
}

@Composable
private fun ReceiverStatusRow(label: String, value: String, tag: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag(tag))
    }
}
