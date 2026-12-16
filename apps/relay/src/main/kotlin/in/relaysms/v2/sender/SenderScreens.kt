package `in`.relaysms.v2.sender

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Message
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import `in`.relaysms.v2.BuildConfig
import `in`.relaysms.v2.R
import `in`.relaysms.v2.ui.InstanceFieldsBlock
import `in`.relaysms.v2.ui.QrCodeSupport
import `in`.relaysms.v2.ui.QrScannerCameraPreview
import `in`.relaysms.v2.ui.ResetRoleConfirmDialog
import `in`.relaysms.v2.ui.errorCodeText
import `in`.relaysms.v2.ui.formatRemainingDuration
import `in`.relaysms.v2.ui.pauseReasonText
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.util.Date
import relay.ForwardingPauseReason
import relay.InstanceConfig
import relay.PairedPeerInfo
import relay.ReceiverErrorCode
import relay.SenderPairingUiState
import relay.SenderStatusSnapshot
import relay.SetupConfigException
import relay.SetupErrorKind
import relay.SetupInvitePayload

enum class SenderTab { MESSAGES, RELAY, PAIR, DIAGNOSTICS }

data class SenderPermissionsState(
    val hasSmsPermissions: Boolean,
    val hasNotifications: Boolean,
    val hasPhoneState: Boolean,
    val hasContacts: Boolean,
    val hasCamera: Boolean,
    val batteryUnrestricted: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SenderAppRoot(
    phase: SenderPhase,
    currentInstanceConfig: InstanceConfig?,
    pendingSetupPayload: SetupInvitePayload?,
    selectedTab: SenderTab,
    activeThreadId: Long?,
    composeDraft: Pair<String, String>?,
    busy: Boolean,
    nowWallMs: Long,
    lastUiError: ReceiverErrorCode?,
    permissions: SenderPermissionsState,
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    peerGrants: List<SenderPeerGrantView>,
    simChoices: List<SimChoiceUi>,
    conversations: List<ConversationSummary>,
    searchQuery: String,
    threadMessages: List<ThreadMessage>,
    threadTitle: String,
    threadRecipient: String,
    contactSuggestions: List<ContactSuggestion>,
    pairingState: SenderPairingUiState,
    pairedReceivers: List<PairedPeerInfo>,
    onSelectTab: (SenderTab) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onOpenThread: (Long) -> Unit,
    onCloseThread: () -> Unit,
    onOpenCompose: (address: String, body: String) -> Unit,
    onCloseCompose: () -> Unit,
    onSendSms: (address: String, body: String, subId: Int?) -> Unit,
    onDeleteMessage: (id: Long, isMms: Boolean) -> Unit,
    onDeleteThread: (threadId: Long) -> Unit,
    onToggleForwarding: (Boolean) -> Unit,
    onSelectSimScope: (Int?) -> Unit,
    onConfirmRcsOff: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit,
    onRefreshPushToken: () -> Unit,
    onEnroll: (InstanceConfig, String, String) -> Unit,
    onRequestDefaultSmsRole: () -> Unit,
    onRequestSmsPermissions: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestPhoneState: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestCamera: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenAutoTimeSettings: () -> Unit,
    onStartPairing: () -> Unit,
    onBeginScanReply: () -> Unit,
    onReceiverQrScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmPairingMatch: () -> Unit,
    onUnpair: (String) -> Unit,
    onConfirmResetForRePair: () -> Unit,
    onConfirmResetAndSwitchRole: () -> Unit
) {
    var askResetRole by remember { mutableStateOf(false) }
    var askResetForRePair by remember { mutableStateOf(false) }
    var showForwardingNotice by remember { mutableStateOf(false) }

    if (activeThreadId != null) {
        BackHandler { onCloseThread() }
        SenderThreadScreen(
            threadId = activeThreadId,
            title = threadTitle,
            recipientAddress = threadRecipient,
            messages = threadMessages,
            simChoices = simChoices,
            onBack = onCloseThread,
            onSendReply = { body, subId -> onSendSms(threadRecipient, body, subId) },
            onDeleteMessage = onDeleteMessage,
            onDeleteThread = {
                onDeleteThread(activeThreadId)
                onCloseThread()
            }
        )
        return
    }

    if (composeDraft != null) {
        BackHandler { onCloseCompose() }
        SenderComposeScreen(
            initialAddress = composeDraft.first,
            initialBody = composeDraft.second,
            simChoices = simChoices,
            contactSuggestions = contactSuggestions,
            onBack = onCloseCompose,
            onSend = { addr, body, subId -> onSendSms(addr, body, subId) }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    if (selectedTab == SenderTab.MESSAGES && permissions.hasSmsPermissions) {
                        IconButton(onClick = { onOpenCompose("", "") }) {
                            Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.sender_new_message))
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (selectedTab == SenderTab.MESSAGES) {
                FloatingActionButton(
                    onClick = { onOpenCompose("", "") },
                    modifier = Modifier.testTag("sender_compose_fab")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.sender_new_message))
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == SenderTab.MESSAGES,
                    onClick = { onSelectTab(SenderTab.MESSAGES) },
                    icon = { Icon(Icons.Rounded.Message, contentDescription = null) },
                    label = { Text(stringResource(R.string.sender_tab_messages)) },
                    modifier = Modifier.testTag("sender_tab_messages")
                )
                NavigationBarItem(
                    selected = selectedTab == SenderTab.RELAY,
                    onClick = { onSelectTab(SenderTab.RELAY) },
                    icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                    label = { Text(stringResource(R.string.sender_tab_relay)) },
                    modifier = Modifier.testTag("sender_tab_relay")
                )
                NavigationBarItem(
                    selected = selectedTab == SenderTab.PAIR,
                    onClick = { onSelectTab(SenderTab.PAIR) },
                    icon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) },
                    label = { Text(stringResource(R.string.sender_tab_pair)) },
                    modifier = Modifier.testTag("sender_tab_pair")
                )
                NavigationBarItem(
                    selected = selectedTab == SenderTab.DIAGNOSTICS,
                    onClick = { onSelectTab(SenderTab.DIAGNOSTICS) },
                    icon = { Icon(Icons.Rounded.HealthAndSafety, contentDescription = null) },
                    label = { Text(stringResource(R.string.sender_tab_diagnostics)) },
                    modifier = Modifier.testTag("sender_tab_diagnostics")
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (lastUiError != null && lastUiError != ReceiverErrorCode.NONE) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = errorCodeText(lastUiError),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            when (selectedTab) {
                SenderTab.MESSAGES -> SenderMessagesTab(
                    phase = phase,
                    status = status,
                    settingsSnap = settingsSnap,
                    peerGrants = peerGrants,
                    nowWallMs = nowWallMs,
                    permissions = permissions,
                    conversations = conversations,
                    searchQuery = searchQuery,
                    onSearchQueryChange = onSearchQueryChange,
                    onOpenThread = onOpenThread,
                    onRequestDefaultSmsRole = onRequestDefaultSmsRole,
                    onRequestSmsPermissions = onRequestSmsPermissions,
                    onConfirmRcsOff = { onConfirmRcsOff(true) },
                    onToggleForwarding = { target ->
                        if (target && !settingsSnap.allSmsNoticeAccepted) {
                            showForwardingNotice = true
                        } else {
                            onToggleForwarding(target)
                        }
                    },
                    onOpenRelayTab = { onSelectTab(SenderTab.RELAY) },
                    onOpenDiagnosticsTab = { onSelectTab(SenderTab.DIAGNOSTICS) }
                )

                SenderTab.RELAY -> SenderRelayTab(
                    status = status,
                    settingsSnap = settingsSnap,
                    peerGrants = peerGrants,
                    simChoices = simChoices,
                    nowWallMs = nowWallMs,
                    busy = busy,
                    onToggleForwarding = { target ->
                        if (target && !settingsSnap.allSmsNoticeAccepted) {
                            showForwardingNotice = true
                        } else {
                            onToggleForwarding(target)
                        }
                    },
                    onSelectSimScope = onSelectSimScope,
                    onSyncNow = onSyncNow,
                    onGoToPair = { onSelectTab(SenderTab.PAIR) },
                    onGoToDiagnostics = { onSelectTab(SenderTab.DIAGNOSTICS) }
                )

                SenderTab.PAIR -> SenderPairTab(
                    phase = phase,
                    pairingState = pairingState,
                    pairedReceivers = pairedReceivers,
                    hasCameraPermission = permissions.hasCamera,
                    busy = busy,
                    onRequestCamera = onRequestCamera,
                    onStartPairing = onStartPairing,
                    onBeginScanReply = onBeginScanReply,
                    onReceiverQrScanned = onReceiverQrScanned,
                    onCancelPairing = onCancelPairing,
                    onConfirmMatch = onConfirmPairingMatch,
                    onUnpair = onUnpair,
                    onOpenDiagnostics = { onSelectTab(SenderTab.DIAGNOSTICS) }
                )

                SenderTab.DIAGNOSTICS -> SenderDiagnosticsTab(
                    phase = phase,
                    currentInstanceConfig = currentInstanceConfig,
                    pendingSetupPayload = pendingSetupPayload,
                    busy = busy,
                    permissions = permissions,
                    status = status,
                    settingsSnap = settingsSnap,
                    onRequestCamera = onRequestCamera,
                    onEnroll = onEnroll,
                    onRequestDefaultSmsRole = onRequestDefaultSmsRole,
                    onRequestSmsPermissions = onRequestSmsPermissions,
                    onRequestNotifications = onRequestNotifications,
                    onRequestPhoneState = onRequestPhoneState,
                    onRequestContacts = onRequestContacts,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onOpenAutoTimeSettings = onOpenAutoTimeSettings,
                    onToggleRcsConfirmed = onConfirmRcsOff,
                    onCheckHealth = onCheckHealth,
                    onRefreshPushToken = onRefreshPushToken,
                    onRequestResetForRePair = { askResetForRePair = true },
                    onRequestSwitchRole = { askResetRole = true }
                )
            }
        }
    }

    if (showForwardingNotice) {
        AlertDialog(
            onDismissRequest = { showForwardingNotice = false },
            title = { Text(stringResource(R.string.sender_forwarding_notice_title)) },
            text = { Text(stringResource(R.string.sender_forwarding_notice_body)) },
            confirmButton = {
                Button(onClick = {
                    showForwardingNotice = false
                    onToggleForwarding(true)
                }) {
                    Text(stringResource(R.string.sender_forwarding_notice_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showForwardingNotice = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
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

    if (askResetForRePair) {
        AlertDialog(
            onDismissRequest = { askResetForRePair = false },
            title = { Text(stringResource(R.string.diag_sender_repair_confirm_title)) },
            text = { Text(stringResource(R.string.diag_sender_repair_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        askResetForRePair = false
                        onConfirmResetForRePair()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.reset_switch_role_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askResetForRePair = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SenderMessagesTab(
    phase: SenderPhase,
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    peerGrants: List<SenderPeerGrantView>,
    nowWallMs: Long,
    permissions: SenderPermissionsState,
    conversations: List<ConversationSummary>,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onOpenThread: (Long) -> Unit,
    onRequestDefaultSmsRole: () -> Unit,
    onRequestSmsPermissions: () -> Unit,
    onConfirmRcsOff: () -> Unit,
    onToggleForwarding: (Boolean) -> Unit,
    onOpenRelayTab: () -> Unit,
    onOpenDiagnosticsTab: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Pinned Inbox Relay Status Strip
        PinnedInboxStatusStrip(
            phase = phase,
            status = status,
            settingsSnap = settingsSnap,
            peerGrants = peerGrants,
            nowWallMs = nowWallMs,
            onToggleForwarding = onToggleForwarding,
            onClick = {
                if (phase != SenderPhase.READY || !status.smsRoleHeld || !status.automaticTimeEnabled) {
                    onOpenDiagnosticsTab()
                } else {
                    onOpenRelayTab()
                }
            }
        )

        if (!status.smsRoleHeld) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth().testTag("default_sms_banner")
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(R.string.sender_sms_role_banner_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(stringResource(R.string.sender_sms_role_banner_body), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onRequestDefaultSmsRole) {
                            Text(stringResource(R.string.sender_set_default_sms_btn))
                        }
                        if (!permissions.hasSmsPermissions) {
                            OutlinedButton(onClick = onRequestSmsPermissions) {
                                Text(stringResource(R.string.action_allow))
                            }
                        }
                    }
                }
            }
        } else if (!settingsSnap.rcsDisabledConfirmed) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth().testTag("rcs_reminder_banner")
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(R.string.sender_rcs_banner_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(stringResource(R.string.sender_rcs_banner_body), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onConfirmRcsOff) {
                        Text(stringResource(R.string.sender_rcs_confirm_btn))
                    }
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = { Text(stringResource(R.string.sender_search_hint)) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                    }
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("sender_search_input")
        )

        if (conversations.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.sender_inbox_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(18.dp)
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(conversations, key = { it.threadId }) { conv ->
                    ConversationRow(conv = conv, onClick = { onOpenThread(conv.threadId) })
                }
            }
        }
    }
}

@Composable
private fun PinnedInboxStatusStrip(
    phase: SenderPhase,
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    peerGrants: List<SenderPeerGrantView>,
    nowWallMs: Long,
    onToggleForwarding: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val activeAlwaysOn = peerGrants.any { it.isActive && it.isAlwaysOn }
    val soonestTimedExpiry = peerGrants
        .filter { it.isActive && !it.isAlwaysOn && it.expiresAtMs != null }
        .minOfOrNull { it.expiresAtMs!! }

    val isForwardingHealthy = phase == SenderPhase.READY && status.pauseReason == ForwardingPauseReason.NONE
    val isReadyWaiting = phase == SenderPhase.READY && status.pauseReason == ForwardingPauseReason.NO_ACTIVE_WINDOW

    val containerColor = when {
        isForwardingHealthy -> MaterialTheme.colorScheme.secondaryContainer
        isReadyWaiting -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = when {
        isForwardingHealthy -> MaterialTheme.colorScheme.onSecondaryContainer
        isReadyWaiting -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onTertiaryContainer
    }

    val badgeLabel = when {
        isForwardingHealthy && activeAlwaysOn -> stringResource(R.string.sender_status_always_on)
        isForwardingHealthy && soonestTimedExpiry != null -> stringResource(
            R.string.sender_status_window_open,
            formatRemainingDuration(soonestTimedExpiry - nowWallMs)
        )
        isReadyWaiting -> stringResource(R.string.sender_status_ready)
        else -> stringResource(R.string.sender_status_action_needed)
    }

    val subtitle = when {
        isForwardingHealthy && activeAlwaysOn -> stringResource(R.string.sender_strip_always_on_sub)
        isForwardingHealthy -> stringResource(R.string.sender_strip_window_sub)
        isReadyWaiting -> stringResource(R.string.sender_strip_ready_sub)
        else -> pauseReasonText(status.pauseReason)
    }

    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth().testTag("sender_status_strip")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = when {
                            isForwardingHealthy && activeAlwaysOn -> Icons.Rounded.AllInclusive
                            isForwardingHealthy -> Icons.Rounded.Timer
                            isReadyWaiting -> Icons.Rounded.CheckCircle
                            else -> Icons.Rounded.Warning
                        },
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = contentColor
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(
                checked = settingsSnap.forwardingEnabled,
                onCheckedChange = onToggleForwarding
            )
        }
    }
}

@Composable
private fun ConversationRow(conv: ConversationSummary, onClick: () -> Unit) {
    val timeLabel = remember(conv.timestampMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(conv.timestampMs))
    }
    val initial = conv.displayName.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#"

    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag("conv_row_${conv.threadId}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = initial,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = conv.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (conv.unreadCount > 0) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = conv.snippet.ifBlank { stringResource(R.string.sender_msg_mms_placeholder) },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (conv.unreadCount > 0) {
                        Spacer(Modifier.size(8.dp))
                        Badge { Text(conv.unreadCount.toString()) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SenderThreadScreen(
    threadId: Long,
    title: String,
    recipientAddress: String,
    messages: List<ThreadMessage>,
    simChoices: List<SimChoiceUi>,
    onBack: () -> Unit,
    onSendReply: (body: String, subId: Int?) -> Unit,
    onDeleteMessage: (id: Long, isMms: Boolean) -> Unit,
    onDeleteThread: () -> Unit
) {
    var draftBody by remember(threadId) { mutableStateOf("") }
    var selectedSimIndex by remember { mutableStateOf(0) }
    var askDeleteThread by remember { mutableStateOf(false) }
    var askDeleteMsg by remember { mutableStateOf<ThreadMessage?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.scrollToItem(messages.lastIndex)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = {
                    Column {
                        Text(title.ifBlank { recipientAddress }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (title.isNotBlank() && title != recipientAddress) {
                            Text(
                                recipientAddress,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { askDeleteThread = true }) {
                        Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.sender_delete_confirm))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages, key = { "${it.isMms}_${it.id}" }) { msg ->
                    val simLabel = simChoices.firstOrNull { it.subscriptionId == msg.subscriptionId }?.let {
                        "SIM ${it.slotNumber}"
                    }
                    val timeStr = remember(msg.timestampMs) {
                        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(msg.timestampMs))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (msg.isOutgoing) Arrangement.End else Arrangement.Start
                    ) {
                        Surface(
                            color = if (msg.isOutgoing) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .widthIn(max = 310.dp)
                                .clickable { askDeleteMsg = msg }
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = msg.body.ifBlank { stringResource(R.string.sender_msg_mms_placeholder) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (msg.isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = buildString {
                                            append(timeStr)
                                            if (simLabel != null) append(" · $simLabel")
                                            if (msg.isFailed) append(" · Failed")
                                            else if (msg.isPending) append(" · Sending")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (msg.isFailed) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (simChoices.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    simChoices.forEachIndexed { idx, sim ->
                        FilterChip(
                            selected = selectedSimIndex == idx,
                            onClick = { selectedSimIndex = idx },
                            leadingIcon = { Icon(Icons.Rounded.SimCard, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text(stringResource(R.string.sender_sim_picker_fmt, sim.slotNumber, sim.displayName)) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = draftBody,
                    onValueChange = { draftBody = it },
                    placeholder = { Text(stringResource(R.string.sender_message_label)) },
                    modifier = Modifier.weight(1f),
                    maxLines = 4
                )
                val activeSubId = simChoices.getOrNull(selectedSimIndex)?.subscriptionId
                Button(
                    onClick = {
                        val txt = draftBody
                        draftBody = ""
                        onSendReply(txt, activeSubId)
                    },
                    enabled = draftBody.isNotBlank() && recipientAddress.isNotBlank()
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = stringResource(R.string.sender_send_btn))
                }
            }
        }
    }

    if (askDeleteThread) {
        AlertDialog(
            onDismissRequest = { askDeleteThread = false },
            title = { Text(stringResource(R.string.sender_delete_thread_title)) },
            text = { Text(stringResource(R.string.sender_delete_thread_body)) },
            confirmButton = {
                TextButton(onClick = { askDeleteThread = false; onDeleteThread() }) {
                    Text(stringResource(R.string.sender_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askDeleteThread = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    askDeleteMsg?.let { target ->
        AlertDialog(
            onDismissRequest = { askDeleteMsg = null },
            title = { Text(stringResource(R.string.sender_delete_msg_title)) },
            text = { Text(stringResource(R.string.sender_delete_msg_body)) },
            confirmButton = {
                TextButton(onClick = {
                    askDeleteMsg = null
                    onDeleteMessage(target.id, target.isMms)
                }) {
                    Text(stringResource(R.string.sender_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askDeleteMsg = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SenderComposeScreen(
    initialAddress: String,
    initialBody: String,
    simChoices: List<SimChoiceUi>,
    contactSuggestions: List<ContactSuggestion>,
    onBack: () -> Unit,
    onSend: (address: String, body: String, subId: Int?) -> Unit
) {
    var recipient by remember(initialAddress) { mutableStateOf(initialAddress) }
    var body by remember(initialBody) { mutableStateOf(initialBody) }
    var selectedSimIndex by remember { mutableStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                title = { Text(stringResource(R.string.sender_compose_title)) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = recipient,
                onValueChange = { recipient = it },
                label = { Text(stringResource(R.string.sender_recipient_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (simChoices.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    simChoices.forEachIndexed { idx, sim ->
                        FilterChip(
                            selected = selectedSimIndex == idx,
                            onClick = { selectedSimIndex = idx },
                            leadingIcon = { Icon(Icons.Rounded.SimCard, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text(stringResource(R.string.sender_sim_picker_fmt, sim.slotNumber, sim.displayName)) }
                        )
                    }
                }
            }
            OutlinedTextField(
                value = body,
                onValueChange = { body = it },
                label = { Text(stringResource(R.string.sender_message_label)) },
                minLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            val activeSubId = simChoices.getOrNull(selectedSimIndex)?.subscriptionId
            Button(
                onClick = { onSend(recipient, body, activeSubId) },
                enabled = recipient.isNotBlank() && body.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.sender_send_btn))
            }

            if (contactSuggestions.isNotEmpty()) {
                HorizontalDivider()
                Text(stringResource(R.string.sender_contacts_suggestions), style = MaterialTheme.typography.titleSmall)
                for (contact in contactSuggestions.take(10)) {
                    Card(
                        onClick = { recipient = contact.phoneNumber },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(contact.name, fontWeight = FontWeight.Medium)
                            Text(contact.phoneNumber, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SenderRelayTab(
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    peerGrants: List<SenderPeerGrantView>,
    simChoices: List<SimChoiceUi>,
    nowWallMs: Long,
    busy: Boolean,
    onToggleForwarding: (Boolean) -> Unit,
    onSelectSimScope: (Int?) -> Unit,
    onSyncNow: () -> Unit,
    onGoToPair: () -> Unit,
    onGoToDiagnostics: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.sender_relay_title), style = MaterialTheme.typography.titleLarge)

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        stringResource(R.string.sender_forwarding_toggle_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        stringResource(R.string.sender_forwarding_toggle_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settingsSnap.forwardingEnabled,
                    onCheckedChange = onToggleForwarding,
                    modifier = Modifier.testTag("sender_forwarding_switch")
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.sender_pause_reason_fmt, pauseReasonText(status.pauseReason)), fontWeight = FontWeight.SemiBold)
                val lastFmt = if (status.lastForwardedAtMs > 0L) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(status.lastForwardedAtMs))
                } else {
                    stringResource(R.string.status_never)
                }
                Text(stringResource(R.string.sender_last_forwarded_fmt, lastFmt), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.sender_outbox_stats_fmt, status.queuedCount, status.droppedCount, status.permanentFailureCount),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.sender_sim_scope_title), style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onSelectSimScope(null) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = settingsSnap.simScopeSubId == null, onClick = { onSelectSimScope(null) })
                    Text(stringResource(R.string.sender_sim_all))
                }
                for (sim in simChoices) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelectSimScope(sim.subscriptionId) }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settingsSnap.simScopeSubId == sim.subscriptionId,
                            onClick = { onSelectSimScope(sim.subscriptionId) }
                        )
                        Text(stringResource(R.string.sender_sim_slot_label, sim.slotNumber, sim.displayName, sim.subscriptionId))
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sender_paired_routes_title), style = MaterialTheme.typography.titleMedium)
                if (peerGrants.isEmpty()) {
                    Text(stringResource(R.string.sender_paired_empty), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onGoToPair) {
                        Text(stringResource(R.string.sender_pair_title))
                    }
                } else {
                    for (view in peerGrants) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(view.peer.label, fontWeight = FontWeight.SemiBold)
                            val grantText = when {
                                view.isActive && view.isAlwaysOn -> stringResource(R.string.sender_route_always_on)
                                view.isActive && view.expiresAtMs != null -> stringResource(
                                    R.string.sender_route_timed_fmt,
                                    formatRemainingDuration(view.expiresAtMs - nowWallMs)
                                )
                                else -> stringResource(R.string.sender_route_waiting)
                            }
                            Text(
                                text = grantText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (view.isActive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (view.isActive) FontWeight.Bold else FontWeight.Normal
                            )
                            Text(
                                text = stringResource(R.string.sender_outbox_stats_fmt, view.queuedCount, view.droppedCount, view.permanentFailures),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            HorizontalDivider(modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onSyncNow, enabled = !busy, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.sender_test_sync_btn))
            }
            OutlinedButton(onClick = onGoToDiagnostics, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.sender_tab_diagnostics))
            }
        }
    }
}

@Composable
private fun SenderPairTab(
    phase: SenderPhase,
    pairingState: SenderPairingUiState,
    pairedReceivers: List<PairedPeerInfo>,
    hasCameraPermission: Boolean,
    busy: Boolean,
    onRequestCamera: () -> Unit,
    onStartPairing: () -> Unit,
    onBeginScanReply: () -> Unit,
    onReceiverQrScanned: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmMatch: () -> Unit,
    onUnpair: (String) -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    var pendingUnpair by remember { mutableStateOf<PairedPeerInfo?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.sender_pair_title), style = MaterialTheme.typography.titleLarge)

        if (phase != SenderPhase.READY) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            if (phase == SenderPhase.UNENROLLED) R.string.pause_not_enrolled
                            else R.string.diag_sender_repair_title
                        ),
                        fontWeight = FontWeight.Bold
                    )
                    Button(onClick = onOpenDiagnostics) {
                        Text(stringResource(R.string.sender_tab_diagnostics))
                    }
                }
            }
        } else {
            when (pairingState) {
                SenderPairingUiState.Idle -> {
                    Button(onClick = onStartPairing, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.sender_pair_start_btn))
                    }
                }

                is SenderPairingUiState.ShowingSenderQr -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(stringResource(R.string.sender_pair_show_qr_title), style = MaterialTheme.typography.titleMedium)
                            val bmp = remember(pairingState.senderQrEncoded) {
                                QrCodeSupport.generateQrBitmap(pairingState.senderQrEncoded, 480)
                            }
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.sender_pair_show_qr_title),
                                modifier = Modifier.size(220.dp)
                            )
                            Text(stringResource(R.string.sender_pair_self_fp), fontWeight = FontWeight.SemiBold)
                            Text(pairingState.selfFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.selfFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

                            if (!pairingState.scanningReceiverQr) {
                                Button(onClick = onBeginScanReply, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.sender_pair_scan_reply_btn))
                                }
                            } else if (!hasCameraPermission) {
                                Text(stringResource(R.string.pair_camera_rationale))
                                Button(onClick = onRequestCamera, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.pair_grant_camera))
                                }
                            } else {
                                Text(stringResource(R.string.sender_pair_scanning_hint))
                                QrScannerCameraPreview(
                                    onQrBytesScanned = onReceiverQrScanned,
                                    modifier = Modifier.fillMaxWidth().height(260.dp)
                                )
                            }

                            OutlinedButton(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    }
                }

                is SenderPairingUiState.ComparingFingerprints -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.sender_pair_compare_title), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.sender_pair_compare_hint))
                            Text(stringResource(R.string.sender_pair_self_fp), fontWeight = FontWeight.SemiBold)
                            Text(pairingState.selfFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.selfFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(4.dp))
                            Text(stringResource(R.string.sender_pair_peer_fp, pairingState.receiverQr.label), fontWeight = FontWeight.SemiBold)
                            Text(pairingState.peerFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.peerFp.digits, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

                            pairingState.recoverableError?.let { err ->
                                Text(errorCodeText(err), color = MaterialTheme.colorScheme.error)
                            }
                            Button(
                                onClick = onConfirmMatch,
                                enabled = !busy && !pairingState.isConfirming,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    stringResource(
                                        if (pairingState.pendingRelayConfirmation != null) R.string.sender_pair_retry_confirm
                                        else R.string.sender_pair_confirm_btn
                                    )
                                )
                            }
                            OutlinedButton(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    }
                }

                is SenderPairingUiState.AwaitingRouteApproval -> {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.sender_pair_awaiting_admin_title), fontWeight = FontWeight.Bold)
                            Text(stringResource(R.string.sender_pair_awaiting_admin_body, pairingState.receiverLabel))
                            Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.action_done))
                            }
                        }
                    }
                }

                is SenderPairingUiState.Failed -> {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(errorCodeText(pairingState.code), fontWeight = FontWeight.Bold)
                            Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.action_back))
                            }
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sender_paired_list_title), style = MaterialTheme.typography.titleMedium)
                if (pairedReceivers.isEmpty()) {
                    Text(stringResource(R.string.sender_paired_empty), style = MaterialTheme.typography.bodySmall)
                } else {
                    for (peer in pairedReceivers) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(peer.label, fontWeight = FontWeight.SemiBold)
                                Text(peer.words, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                Text(peer.digits, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                            OutlinedButton(onClick = { pendingUnpair = peer }) {
                                Text(stringResource(R.string.sender_unpair_btn))
                            }
                        }
                    }
                }
            }
        }
    }

    pendingUnpair?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingUnpair = null },
            title = { Text(stringResource(R.string.sender_unpair_confirm_title, target.label)) },
            text = { Text(stringResource(R.string.sender_unpair_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingUnpair = null
                        onUnpair(target.id)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.sender_unpair_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUnpair = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@Composable
private fun SenderDiagnosticsTab(
    phase: SenderPhase,
    currentInstanceConfig: InstanceConfig?,
    pendingSetupPayload: SetupInvitePayload?,
    busy: Boolean,
    permissions: SenderPermissionsState,
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    onRequestCamera: () -> Unit,
    onEnroll: (InstanceConfig, String, String) -> Unit,
    onRequestDefaultSmsRole: () -> Unit,
    onRequestSmsPermissions: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestPhoneState: () -> Unit,
    onRequestContacts: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenAutoTimeSettings: () -> Unit,
    onToggleRcsConfirmed: (Boolean) -> Unit,
    onCheckHealth: () -> Unit,
    onRefreshPushToken: () -> Unit,
    onRequestResetForRePair: () -> Unit,
    onRequestSwitchRole: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.sender_diag_title), style = MaterialTheme.typography.titleLarge)

        if (phase == SenderPhase.KEY_MISSING || phase == SenderPhase.ROLLBACK_OR_CORRUPT) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.diag_sender_repair_title), fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.diag_sender_repair_body, errorCodeText(status.lastErrorCode)))
                    Button(
                        onClick = onRequestResetForRePair,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.testTag("sender_reset_repair_button")
                    ) {
                        Text(stringResource(R.string.reset_repair_button))
                    }
                }
            }
        }

        if (phase == SenderPhase.UNENROLLED) {
            SenderInlineEnrollmentCard(
                initialConfig = currentInstanceConfig,
                pendingSetupPayload = pendingSetupPayload,
                hasCameraPermission = permissions.hasCamera,
                busy = busy,
                onRequestCamera = onRequestCamera,
                onEnroll = onEnroll
            )
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ChecklistRow(
                    label = stringResource(R.string.diag_default_sms_role),
                    ok = status.smsRoleHeld,
                    actionLabel = stringResource(R.string.sender_set_default_sms_btn),
                    onAction = onRequestDefaultSmsRole
                )
                if (!permissions.hasSmsPermissions) {
                    ChecklistRow(
                        label = "SMS Runtime Permissions",
                        ok = false,
                        actionLabel = stringResource(R.string.action_allow),
                        onAction = onRequestSmsPermissions
                    )
                }
                ChecklistRow(
                    label = stringResource(R.string.diag_notifications),
                    ok = permissions.hasNotifications,
                    actionLabel = stringResource(R.string.action_allow),
                    onAction = onRequestNotifications
                )
                ChecklistRow(
                    label = stringResource(R.string.diag_phone_state),
                    ok = permissions.hasPhoneState,
                    actionLabel = stringResource(R.string.action_allow),
                    onAction = onRequestPhoneState
                )
                ChecklistRow(
                    label = stringResource(R.string.diag_contacts),
                    ok = permissions.hasContacts,
                    actionLabel = stringResource(R.string.action_allow),
                    onAction = onRequestContacts
                )
                ChecklistRow(
                    label = stringResource(R.string.diag_battery_unrestricted),
                    ok = permissions.batteryUnrestricted,
                    actionLabel = stringResource(R.string.action_open_settings),
                    onAction = onOpenBatterySettings
                )
                ChecklistRow(
                    label = stringResource(R.string.diag_auto_time),
                    ok = status.automaticTimeEnabled,
                    actionLabel = stringResource(R.string.action_open_settings),
                    onAction = onOpenAutoTimeSettings
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.diag_rcs_off), modifier = Modifier.weight(1f))
                    Checkbox(checked = settingsSnap.rcsDisabledConfirmed, onCheckedChange = onToggleRcsConfirmed)
                }
                HorizontalDivider()
                InfoRow(
                    stringResource(R.string.diag_relay_health),
                    when (status.relayReachable) {
                        true -> stringResource(R.string.status_yes)
                        false -> stringResource(R.string.status_no)
                        null -> stringResource(R.string.status_unknown)
                    }
                )
                InfoRow(
                    stringResource(R.string.diag_fcm_token),
                    stringResource(if (status.pushTokenRegistered) R.string.status_yes else R.string.status_no)
                )
                InfoRow(stringResource(R.string.diag_keystore_backing), status.keyBacking)
                InfoRow(stringResource(R.string.diag_hook_stats), "${settingsSnap.hookAttemptCount} / ${status.hookFailureCount}")
                InfoRow(stringResource(R.string.diag_last_error), errorCodeText(status.lastErrorCode))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onCheckHealth, enabled = !busy, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.diag_check_health_btn))
            }
            if (phase == SenderPhase.READY && !status.pushTokenRegistered) {
                OutlinedButton(onClick = onRefreshPushToken, enabled = !busy, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(stringResource(R.string.diag_register_push_btn))
                }
            }
        }

        Text(
            text = stringResource(R.string.about_version_fmt, BuildConfig.VERSION_NAME),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedButton(onClick = onRequestSwitchRole, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.reset_switch_role_button))
        }
    }
}

@Composable
private fun SenderInlineEnrollmentCard(
    initialConfig: InstanceConfig?,
    pendingSetupPayload: SetupInvitePayload?,
    hasCameraPermission: Boolean,
    busy: Boolean,
    onRequestCamera: () -> Unit,
    onEnroll: (InstanceConfig, String, String) -> Unit
) {
    val seedCfg = pendingSetupPayload?.instanceConfig ?: initialConfig
    var setupInput by remember { mutableStateOf("") }
    var scanningQr by remember { mutableStateOf(false) }
    var showAdvanced by remember(seedCfg) { mutableStateOf(seedCfg == null) }
    var errMsg by remember { mutableStateOf<String?>(null) }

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
    val wrongRoleErr = stringResource(R.string.onboard_setup_err_wrong_role, "receiver", "sender")

    fun applyRaw(raw: String) {
        try {
            val payload = SetupInvitePayload.parse(raw, expectedRole = "sender")
            val cfg = payload.instanceConfig
            relayUrl = cfg.relayUrl
            supabaseUrl = cfg.supabaseUrl
            supabaseKey = cfg.supabasePublishableKey
            firebaseApiKey = cfg.firebaseApiKey
            firebaseAppId = cfg.firebaseAppId
            firebaseSenderId = cfg.firebaseSenderId
            firebaseProjectId = cfg.firebaseProjectId
            invite = payload.inviteToken
            errMsg = null
            scanningQr = false
            showAdvanced = false
        } catch (ex: SetupConfigException) {
            errMsg = if (ex.kind == SetupErrorKind.WRONG_ROLE) wrongRoleErr else invalidErr
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.onboard_enroll_sender_btn), style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = { if (hasCameraPermission) scanningQr = !scanningQr else onRequestCamera() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(if (scanningQr && hasCameraPermission) R.string.onboard_stop_scan else R.string.onboard_scan_qr))
            }
            if (scanningQr && hasCameraPermission) {
                QrScannerCameraPreview(
                    onQrBytesScanned = { applyRaw(String(it, StandardCharsets.UTF_8)) },
                    modifier = Modifier.fillMaxWidth().height(200.dp)
                )
            }
            OutlinedTextField(
                value = setupInput,
                onValueChange = { setupInput = it },
                label = { Text(stringResource(R.string.onboard_paste_link_label)) },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = { applyRaw(setupInput) },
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
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = invite,
                onValueChange = { invite = it },
                label = { Text(stringResource(R.string.onboard_invite_label)) },
                modifier = Modifier.fillMaxWidth()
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
            errMsg?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
                        errMsg = null
                        onEnroll(cfg, invite, label)
                    } catch (_: SetupConfigException) {
                        errMsg = invalidErr
                    }
                },
                enabled = !busy && invite.isNotBlank() && label.isNotBlank() && relayUrl.isNotBlank() &&
                    supabaseKey.isNotBlank() && firebaseApiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                    firebaseSenderId.isNotBlank() && firebaseProjectId.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.onboard_enroll_sender_btn))
            }
        }
    }
}

@Composable
private fun ChecklistRow(
    label: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        if (!ok) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
