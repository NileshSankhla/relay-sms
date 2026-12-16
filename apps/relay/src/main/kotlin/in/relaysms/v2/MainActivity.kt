package `in`.relaysms.v2

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.crypto.BiometricCryptoHelper
import `in`.relaysms.v2.crypto.ClipboardSecurityHelper
import `in`.relaysms.v2.crypto.RoleResetHelper
import `in`.relaysms.v2.crypto.SetupDeepLinkHelper
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverAppRoot
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.ReceiverTab
import `in`.relaysms.v2.receiver.RelaySyncWorker
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.receiver.WindowServicePolicy
import `in`.relaysms.v2.sender.ComposeSmsActivity
import `in`.relaysms.v2.sender.ContactSuggestion
import `in`.relaysms.v2.sender.ConversationSummary
import `in`.relaysms.v2.sender.RelaySenderFlushWorker
import `in`.relaysms.v2.sender.RelaySenderRuntime
import `in`.relaysms.v2.sender.SenderAppRoot
import `in`.relaysms.v2.sender.SenderPermissionsState
import `in`.relaysms.v2.sender.SenderPhase
import `in`.relaysms.v2.sender.SenderTab
import `in`.relaysms.v2.sender.SimChoiceUi
import `in`.relaysms.v2.sender.SmsDispatcher
import `in`.relaysms.v2.sender.TelephonyRepository
import `in`.relaysms.v2.sender.ThreadMessage
import `in`.relaysms.v2.ui.OnboardingScreen
import `in`.relaysms.v2.ui.RelayTheme
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import relay.InstanceConfig
import relay.PairingUiState
import relay.ReceiverErrorCode
import relay.SenderPairingUiState
import relay.SetupInvitePayload

class MainActivity : ComponentActivity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val roleStore by lazy { AndroidRoleStore(applicationContext) }
    private val configStore by lazy { AndroidInstanceConfigStore(applicationContext) }
    private val receiverRuntime by lazy { ReceiverRuntime.getInstance(applicationContext) }
    private val senderRuntime by lazy { RelaySenderRuntime.getInstance(applicationContext) }
    private val telephonyRepo by lazy { TelephonyRepository(applicationContext) }

    private var appMode by mutableStateOf(AppMode.UNCONFIGURED)
    private var onboardingRoleChoice by mutableStateOf<AppMode?>(null)
    private var pendingSetupPayload by mutableStateOf<SetupInvitePayload?>(null)
    private var stateGeneration by mutableIntStateOf(0)
    private var busy by mutableStateOf(false)
    private var lastUiError by mutableStateOf<ReceiverErrorCode?>(null)

    // Receiver UI navigation & permissions
    private var receiverTab by mutableStateOf(ReceiverTab.FEED)
    private var hasCameraPermission by mutableStateOf(false)
    private var hasNotifPermission by mutableStateOf(false)

    // Sender UI navigation & permissions (ONLY requested in SENDER mode)
    private var senderTab by mutableStateOf(SenderTab.MESSAGES)
    private var activeThreadId by mutableStateOf<Long?>(null)
    private var composeDraft by mutableStateOf<Pair<String, String>?>(null)
    private var searchQuery by mutableStateOf("")
    private var conversations by mutableStateOf<List<ConversationSummary>>(emptyList())
    private var threadMessages by mutableStateOf<List<ThreadMessage>>(emptyList())
    private var threadTitle by mutableStateOf("")
    private var threadRecipient by mutableStateOf("")
    private var simChoices by mutableStateOf<List<SimChoiceUi>>(emptyList())
    private var contactSuggestions by mutableStateOf<List<ContactSuggestion>>(emptyList())
    private var hasSmsPermissions by mutableStateOf(false)
    private var hasPhoneStatePermission by mutableStateOf(false)
    private var hasContactsPermission by mutableStateOf(false)
    private var batteryUnrestricted by mutableStateOf(false)

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted
    }

    private val phoneStateLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPhoneStatePermission = granted
        if (appMode == AppMode.SENDER && granted) refreshSenderTelephonyAsync()
    }

    private val contactsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasContactsPermission = granted
        if (appMode == AppMode.SENDER && granted) refreshSenderTelephonyAsync()
    }

    private val smsPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionsState()
        if (appMode == AppMode.SENDER) refreshSenderTelephonyAsync()
    }

    private val smsRoleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        stateGeneration++
        if (appMode == AppMode.SENDER) {
            refreshPermissionsState()
            refreshSenderTelephonyAsync()
            senderRuntime.notifyChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Notifications.ensureChannels(this)
        appMode = roleStore.mode()
        applyWindowSecurity(appMode)
        handleIncomingIntent(intent)
        refreshPermissionsState()

        if (appMode == AppMode.RECEIVER) {
            receiverRuntime.ensureFirebaseInitialized()
            receiverRuntime.setOnCodeClearedListener {
                Notifications.cancelCodeNotification(applicationContext)
            }
            WindowForegroundService.syncServiceForOpenWindows(
                applicationContext,
                receiverRuntime.consentSnapshot()
            )
        } else if (appMode == AppMode.SENDER) {
            RelaySenderRuntime.initializeApp(applicationContext)
            refreshSenderTelephonyAsync()
        }

        setContent {
            RelayTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val lifecycleOwner = LocalLifecycleOwner.current

                    LaunchedEffect(appMode) {
                        applyWindowSecurity(appMode)
                    }

                    when (appMode) {
                        AppMode.UNCONFIGURED -> {
                            OnboardingScreen(
                                pendingSetupPayload = pendingSetupPayload,
                                initialRoleChoice = onboardingRoleChoice,
                                initialConfig = configStore.loadOrNull(),
                                hasCameraPermission = hasCameraPermission,
                                busy = busy,
                                errorCode = lastUiError,
                                onRequestCamera = { cameraPermLauncher.launch(Manifest.permission.CAMERA) },
                                onClearPendingSetup = { pendingSetupPayload = null },
                                onConfirmRoleAndEnroll = { mode, cfg, invite, label ->
                                    if (mode == AppMode.SENDER) {
                                        startSenderEnrollment(cfg, invite, label, switchModeOnStart = true)
                                    } else {
                                        startReceiverEnrollment(cfg, invite, label, switchModeOnStart = true)
                                    }
                                },
                                onChooseRoleOnly = { mode ->
                                    switchActiveMode(mode)
                                }
                            )
                        }

                        AppMode.RECEIVER -> {
                            var phase by remember { mutableStateOf(receiverRuntime.phase()) }
                            var consent by remember { mutableStateOf(receiverRuntime.consentSnapshot()) }
                            var consentCapturedAtMs by remember {
                                mutableLongStateOf(System.currentTimeMillis())
                            }
                            var feedItems by remember { mutableStateOf(receiverRuntime.currentFeed()) }
                            var pairingUi by remember {
                                mutableStateOf(receiverRuntime.pairingUiModel()?.state() ?: PairingUiState.Idle)
                            }
                            var peers by remember { mutableStateOf(receiverRuntime.pairedPeers()) }
                            var status by remember { mutableStateOf(receiverRuntime.statusSnapshot()) }
                            var nowWallMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

                            fun refreshReceiverAsync(reloadHealth: Boolean = false) {
                                ioExecutor.execute {
                                    val nextPhase =
                                        if (reloadHealth) receiverRuntime.reloadHealthCheck()
                                        else receiverRuntime.phase()
                                    val nextConsent = receiverRuntime.consentSnapshot()
                                    val capturedAt = System.currentTimeMillis()
                                    val nextFeed = receiverRuntime.currentFeed()
                                    val nextPairingUi =
                                        receiverRuntime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                    val nextPeers = receiverRuntime.pairedPeers()
                                    val nextStatus = receiverRuntime.statusSnapshot()
                                    if (reloadHealth && nextFeed.isNotEmpty()) {
                                        Notifications.cancelCodeNotification(applicationContext)
                                    }
                                    WindowForegroundService.syncServiceForOpenWindows(
                                        applicationContext,
                                        nextConsent
                                    )
                                    runOnUiThread {
                                        phase = nextPhase
                                        consent = nextConsent
                                        consentCapturedAtMs = capturedAt
                                        feedItems = nextFeed
                                        pairingUi = nextPairingUi
                                        peers = nextPeers
                                        status = nextStatus
                                        nowWallMs = capturedAt
                                    }
                                }
                            }

                            LaunchedEffect(receiverRuntime, stateGeneration) {
                                refreshReceiverAsync(reloadHealth = false)
                            }

                            DisposableEffect(receiverRuntime) {
                                val listener = { refreshReceiverAsync(reloadHealth = false) }
                                receiverRuntime.addChangeListener(listener)
                                onDispose { receiverRuntime.removeChangeListener(listener) }
                            }

                            DisposableEffect(lifecycleOwner) {
                                val obs = LifecycleEventObserver { _, event ->
                                    if (event == Lifecycle.Event.ON_RESUME && appMode == AppMode.RECEIVER) {
                                        refreshPermissionsState()
                                        refreshReceiverAsync(reloadHealth = true)
                                    }
                                }
                                lifecycleOwner.lifecycle.addObserver(obs)
                                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                            }

                            val hasTimedOpen = WindowServicePolicy.hasTimedOpenWindow(consent)
                            LaunchedEffect(hasTimedOpen, feedItems.isNotEmpty(), consentCapturedAtMs) {
                                if (!hasTimedOpen && feedItems.isEmpty()) return@LaunchedEffect
                                while (true) {
                                    delay(1_000L)
                                    val now = System.currentTimeMillis()
                                    nowWallMs = now
                                    val elapsedSinceConsent = maxOf(0L, now - consentCapturedAtMs)
                                    val timedBoundaryReached = hasTimedOpen && consent.peers.any { peer ->
                                        peer.isOpen && !peer.isAlwaysOn && peer.remainingMs <= elapsedSinceConsent
                                    }
                                    if (timedBoundaryReached) {
                                        val refreshed = withContext(Dispatchers.IO) {
                                            receiverRuntime.consentSnapshot()
                                        }
                                        val refreshedAt = System.currentTimeMillis()
                                        consent = refreshed
                                        consentCapturedAtMs = refreshedAt
                                        nowWallMs = refreshedAt
                                        WindowForegroundService.syncServiceForOpenWindows(
                                            applicationContext,
                                            refreshed
                                        )
                                    }
                                    if (feedItems.any { it.expiresAtMs <= now }) {
                                        val updatedFeed = withContext(Dispatchers.IO) {
                                            receiverRuntime.feedModel().pruneExpired()
                                            receiverRuntime.currentFeed()
                                        }
                                        feedItems = updatedFeed
                                    }
                                }
                            }

                            ReceiverAppRoot(
                                phase = phase,
                                currentInstanceConfig = receiverRuntime.currentInstanceConfig(),
                                pendingSetupPayload = pendingSetupPayload?.takeIf { it.role == "receiver" },
                                busy = busy,
                                lastUiError = lastUiError,
                                selectedTab = receiverTab,
                                nowWallMs = nowWallMs,
                                consentCapturedAtMs = consentCapturedAtMs,
                                hasCameraPermission = hasCameraPermission,
                                hasNotificationPermission = hasNotifPermission,
                                consent = consent,
                                feedItems = feedItems,
                                pairingUi = pairingUi,
                                pairedPeers = peers,
                                status = status,
                                onSelectTab = { tab ->
                                    receiverTab = tab
                                    if (tab == ReceiverTab.FEED) {
                                        Notifications.cancelCodeNotification(applicationContext)
                                    }
                                },
                                onRetryBiometricGate = {
                                    lastUiError = null
                                    phase = receiverRuntime.phase()
                                    stateGeneration++
                                },
                                onRequestNotifications = {
                                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                },
                                onRequestCamera = {
                                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                },
                                onEnroll = { cfg, invite, label ->
                                    startReceiverEnrollment(cfg, invite, label, switchModeOnStart = false)
                                },
                                onEmergencyCloseAll = {
                                    ioExecutor.execute {
                                        receiverRuntime.closeAllWindowsLocally()
                                        runOnUiThread {
                                            WindowForegroundService.syncServiceForOpenWindows(
                                                applicationContext,
                                                0,
                                                hasTimedOpen = false,
                                                isAlwaysOnActive = false
                                            )
                                            stateGeneration++
                                        }
                                    }
                                },
                                onConfirmResetForRePair = {
                                    ioExecutor.execute {
                                        receiverRuntime.resetAllStateForRePair()
                                        WindowForegroundService.syncServiceForOpenWindows(
                                            applicationContext,
                                            0,
                                            hasTimedOpen = false,
                                            isAlwaysOnActive = false
                                        )
                                        runOnUiThread {
                                            lastUiError = null
                                            receiverTab = ReceiverTab.WINDOWS
                                            stateGeneration++
                                        }
                                    }
                                },
                                onConfirmResetAndSwitchRole = { performRoleReset() },
                                onStartScan = {
                                    receiverRuntime.pairingUiModel()?.startScan()
                                    pairingUi = receiverRuntime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                },
                                onQrBytesScanned = { bytes ->
                                    receiverRuntime.pairingUiModel()?.onQrScanned(bytes)?.let { next ->
                                        pairingUi = next
                                    }
                                },
                                onCancelPairing = {
                                    receiverRuntime.pairingUiModel()?.reset()
                                    pairingUi = PairingUiState.Idle
                                },
                                onConfirmPairing = {
                                    busy = true
                                    ioExecutor.execute {
                                        val res = receiverRuntime.confirmPairingOnRelay()
                                        val nextPairingUi = receiverRuntime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                        val nextPeers = receiverRuntime.pairedPeers()
                                        val nextConsent = receiverRuntime.consentSnapshot()
                                        val capturedAt = System.currentTimeMillis()
                                        runOnUiThread {
                                            busy = false
                                            lastUiError = if (res.succeeded) null else res.errorCode
                                            pairingUi = nextPairingUi
                                            peers = nextPeers
                                            consent = nextConsent
                                            consentCapturedAtMs = capturedAt
                                        }
                                    }
                                },
                                onUnpair = { senderId ->
                                    ioExecutor.execute {
                                        receiverRuntime.unpairPeer(senderId)
                                    }
                                },
                                onOpenOrExtend = { senderId, durationMs ->
                                    startOpenOrExtendWindow(senderId, durationMs)
                                },
                                onToggleAlwaysOn = { senderId, enable ->
                                    if (enable) startOpenAlwaysOn(senderId)
                                    else startCloseWindowFlow(senderId)
                                },
                                onCloseWindow = { senderId ->
                                    startCloseWindowFlow(senderId)
                                },
                                onCopyText = { text ->
                                    ClipboardSecurityHelper.copySensitive(
                                        context = this,
                                        label = getString(R.string.feed_title),
                                        text = text,
                                        toastMessage = getString(R.string.feed_copied_toast)
                                    )
                                },
                                onClearFeedNow = {
                                    ioExecutor.execute {
                                        receiverRuntime.clearFeed()
                                        Notifications.cancelCodeNotification(applicationContext)
                                    }
                                },
                                onSyncNow = {
                                    busy = true
                                    ioExecutor.execute {
                                        receiverRuntime.syncNow(fromPushWake = false)
                                        val nextFeed = receiverRuntime.currentFeed()
                                        val nextConsent = receiverRuntime.consentSnapshot()
                                        val capturedAt = System.currentTimeMillis()
                                        runOnUiThread {
                                            busy = false
                                            feedItems = nextFeed
                                            consent = nextConsent
                                            consentCapturedAtMs = capturedAt
                                        }
                                    }
                                },
                                onCheckHealth = {
                                    busy = true
                                    ioExecutor.execute {
                                        receiverRuntime.checkRelayHealth()
                                        runOnUiThread { busy = false }
                                    }
                                },
                                onRefreshPushToken = {
                                    busy = true
                                    ioExecutor.execute {
                                        val tok = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
                                        if (!tok.isNullOrBlank()) receiverRuntime.registerPushToken(tok)
                                        runOnUiThread { busy = false }
                                    }
                                }
                            )
                        }

                        AppMode.SENDER -> {
                            var phase by remember { mutableStateOf(senderRuntime.phase()) }
                            var status by remember { mutableStateOf(senderRuntime.statusSnapshot()) }
                            var settingsSnap by remember { mutableStateOf(senderRuntime.settings().snapshot()) }
                            var peerGrants by remember { mutableStateOf(senderRuntime.peerGrantViews()) }
                            var pairingState by remember {
                                mutableStateOf(senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle)
                            }
                            var paired by remember { mutableStateOf(senderRuntime.pairedReceivers()) }
                            var nowWallMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

                            fun refreshSenderAsync(reloadHealth: Boolean = false) {
                                ioExecutor.execute {
                                    val nextPhase =
                                        if (reloadHealth) senderRuntime.reloadHealthCheck()
                                        else senderRuntime.phase()
                                    val nextStatus = senderRuntime.statusSnapshot()
                                    val nextSettings = senderRuntime.settings().snapshot()
                                    val nextPeerGrants = senderRuntime.peerGrantViews()
                                    val nextPairing =
                                        senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                    val nextPaired = senderRuntime.pairedReceivers()
                                    val now = System.currentTimeMillis()
                                    runOnUiThread {
                                        phase = nextPhase
                                        status = nextStatus
                                        settingsSnap = nextSettings
                                        peerGrants = nextPeerGrants
                                        pairingState = nextPairing
                                        paired = nextPaired
                                        nowWallMs = now
                                    }
                                }
                            }

                            LaunchedEffect(senderRuntime, stateGeneration) {
                                refreshSenderAsync(reloadHealth = false)
                            }

                            DisposableEffect(senderRuntime) {
                                val listener = { refreshSenderAsync(reloadHealth = false) }
                                senderRuntime.addChangeListener(listener)
                                onDispose { senderRuntime.removeChangeListener(listener) }
                            }

                            DisposableEffect(telephonyRepo) {
                                val listener = { refreshSenderTelephonyAsync() }
                                TelephonyRepository.addChangeListener(listener)
                                onDispose { TelephonyRepository.removeChangeListener(listener) }
                            }

                            DisposableEffect(lifecycleOwner) {
                                val obs = LifecycleEventObserver { _, event ->
                                    if (event == Lifecycle.Event.ON_RESUME && appMode == AppMode.SENDER) {
                                        refreshPermissionsState()
                                        refreshSenderAsync(reloadHealth = true)
                                        refreshSenderTelephonyAsync()
                                    }
                                }
                                lifecycleOwner.lifecycle.addObserver(obs)
                                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                            }

                            val hasTimedSenderGrant = peerGrants.any { it.isActive && !it.isAlwaysOn }
                            LaunchedEffect(hasTimedSenderGrant, peerGrants) {
                                if (!hasTimedSenderGrant) return@LaunchedEffect
                                while (true) {
                                    delay(1_000L)
                                    val now = System.currentTimeMillis()
                                    nowWallMs = now
                                    val timedBoundaryReached = peerGrants.any { grant ->
                                        grant.isActive &&
                                            !grant.isAlwaysOn &&
                                            grant.expiresAtMs != null &&
                                            grant.expiresAtMs <= now
                                    }
                                    if (timedBoundaryReached) {
                                        val (nextGrants, nextStatus) = withContext(Dispatchers.IO) {
                                            senderRuntime.peerGrantViews() to senderRuntime.statusSnapshot()
                                        }
                                        peerGrants = nextGrants
                                        status = nextStatus
                                    }
                                }
                            }

                            SenderAppRoot(
                                phase = phase,
                                currentInstanceConfig = senderRuntime.currentInstanceConfig(),
                                pendingSetupPayload = pendingSetupPayload?.takeIf { it.role == "sender" },
                                selectedTab = senderTab,
                                activeThreadId = activeThreadId,
                                composeDraft = composeDraft,
                                busy = busy,
                                nowWallMs = nowWallMs,
                                lastUiError = lastUiError,
                                permissions = SenderPermissionsState(
                                    hasSmsPermissions = hasSmsPermissions,
                                    hasNotifications = hasNotifPermission,
                                    hasPhoneState = hasPhoneStatePermission,
                                    hasContacts = hasContactsPermission,
                                    hasCamera = hasCameraPermission,
                                    batteryUnrestricted = batteryUnrestricted
                                ),
                                status = status,
                                settingsSnap = settingsSnap,
                                peerGrants = peerGrants,
                                simChoices = simChoices,
                                conversations = conversations,
                                searchQuery = searchQuery,
                                threadMessages = threadMessages,
                                threadTitle = threadTitle,
                                threadRecipient = threadRecipient,
                                contactSuggestions = contactSuggestions,
                                pairingState = pairingState,
                                pairedReceivers = paired,
                                onSelectTab = { senderTab = it },
                                onSearchQueryChange = { q ->
                                    searchQuery = q
                                    refreshSenderTelephonyAsync()
                                },
                                onOpenThread = { tid ->
                                    activeThreadId = tid
                                    composeDraft = null
                                    loadThreadAsync(tid)
                                },
                                onCloseThread = {
                                    activeThreadId = null
                                    threadMessages = emptyList()
                                    refreshSenderTelephonyAsync()
                                },
                                onOpenCompose = { addr, body ->
                                    activeThreadId = null
                                    composeDraft = addr to body
                                    refreshSenderTelephonyAsync()
                                },
                                onCloseCompose = { composeDraft = null },
                                onSendSms = { addr, body, subId ->
                                    ioExecutor.execute {
                                        val res = SmsDispatcher.sendMessage(applicationContext, addr, body, subId)
                                        res.onSuccess { tid ->
                                            runOnUiThread {
                                                composeDraft = null
                                                activeThreadId = tid
                                                loadThreadAsync(tid)
                                                refreshSenderTelephonyAsync()
                                            }
                                        }.onFailure { err ->
                                            runOnUiThread {
                                                Toast.makeText(
                                                    this,
                                                    err.message ?: getString(R.string.sender_msg_failed),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }
                                },
                                onDeleteMessage = { msgId, isMms ->
                                    val tid = activeThreadId
                                    ioExecutor.execute {
                                        telephonyRepo.deleteMessage(msgId, isMms)
                                        if (tid != null) loadThreadAsync(tid)
                                    }
                                },
                                onDeleteThread = { tid ->
                                    ioExecutor.execute {
                                        telephonyRepo.deleteThread(tid)
                                        refreshSenderTelephonyAsync()
                                    }
                                },
                                onToggleForwarding = { enabled ->
                                    senderRuntime.settings().setForwardingEnabled(enabled)
                                    senderRuntime.notifyChanged()
                                    if (enabled) RelaySenderFlushWorker.enqueueExpedited(applicationContext)
                                },
                                onSelectSimScope = { subId ->
                                    senderRuntime.settings().setSimScopeSubId(subId)
                                    senderRuntime.notifyChanged()
                                },
                                onConfirmRcsOff = { confirmed ->
                                    senderRuntime.settings().setRcsDisabledConfirmed(confirmed)
                                    senderRuntime.notifyChanged()
                                },
                                onSyncNow = {
                                    busy = true
                                    ioExecutor.execute {
                                        senderRuntime.syncAndFlushNow()
                                        runOnUiThread { busy = false }
                                    }
                                },
                                onCheckHealth = {
                                    busy = true
                                    ioExecutor.execute {
                                        senderRuntime.checkHealthNow()
                                        senderRuntime.syncAndFlushNow()
                                        runOnUiThread { busy = false }
                                    }
                                },
                                onRefreshPushToken = {
                                    busy = true
                                    ioExecutor.execute {
                                        val tok = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
                                        if (!tok.isNullOrBlank()) senderRuntime.registerPushToken(tok)
                                        runOnUiThread { busy = false }
                                    }
                                },
                                onEnroll = { cfg, invite, label ->
                                    startSenderEnrollment(cfg, invite, label, switchModeOnStart = false)
                                },
                                onRequestDefaultSmsRole = { requestDefaultSmsRole() },
                                onRequestSmsPermissions = {
                                    smsPermLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.READ_SMS,
                                            Manifest.permission.RECEIVE_SMS,
                                            Manifest.permission.SEND_SMS,
                                            Manifest.permission.RECEIVE_MMS
                                        )
                                    )
                                },
                                onRequestNotifications = {
                                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                },
                                onRequestPhoneState = {
                                    phoneStateLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                                },
                                onRequestContacts = {
                                    contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                                },
                                onRequestCamera = {
                                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                },
                                onOpenBatterySettings = { openBatteryOptimizationSettings() },
                                onOpenAutoTimeSettings = {
                                    runCatching { startActivity(Intent(Settings.ACTION_DATE_SETTINGS)) }
                                },
                                onStartPairing = {
                                    senderRuntime.startPairing()
                                    pairingState = senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                },
                                onBeginScanReply = {
                                    senderRuntime.beginScanReplyQr()
                                    pairingState = senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                },
                                onReceiverQrScanned = { bytes ->
                                    senderRuntime.onReceiverQrScanned(bytes)
                                    pairingState = senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                },
                                onCancelPairing = {
                                    senderRuntime.resetPairing()
                                    pairingState = SenderPairingUiState.Idle
                                },
                                onConfirmPairingMatch = {
                                    busy = true
                                    ioExecutor.execute {
                                        senderRuntime.confirmPairingMatch()
                                        runOnUiThread {
                                            busy = false
                                            pairingState = senderRuntime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                            paired = senderRuntime.pairedReceivers()
                                        }
                                    }
                                },
                                onUnpair = { receiverId ->
                                    ioExecutor.execute { senderRuntime.unpair(receiverId) }
                                },
                                onConfirmResetForRePair = {
                                    busy = true
                                    ioExecutor.execute {
                                        senderRuntime.resetForRePair()
                                        runOnUiThread {
                                            busy = false
                                            lastUiError = null
                                            stateGeneration++
                                        }
                                    }
                                },
                                onConfirmResetAndSwitchRole = { performRoleReset() }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
        stateGeneration++
    }

    private fun applyWindowSecurity(mode: AppMode) {
        if (mode == AppMode.RECEIVER) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun switchActiveMode(mode: AppMode) {
        roleStore.setMode(mode)
        appMode = mode
        applyWindowSecurity(mode)
        lastUiError = null
        refreshPermissionsState()
        if (mode == AppMode.SENDER) {
            RelaySenderRuntime.initializeApp(applicationContext)
            refreshSenderTelephonyAsync()
        } else if (mode == AppMode.RECEIVER) {
            receiverRuntime.reloadHealthCheck()
        }
        stateGeneration++
    }

    private fun performRoleReset() {
        busy = true
        ioExecutor.execute {
            RoleResetHelper.resetAllAndSwitchRole(applicationContext)
            runOnUiThread {
                busy = false
                lastUiError = null
                pendingSetupPayload = null
                onboardingRoleChoice = null
                activeThreadId = null
                composeDraft = null
                conversations = emptyList()
                threadMessages = emptyList()
                appMode = AppMode.UNCONFIGURED
                applyWindowSecurity(AppMode.UNCONFIGURED)
                stateGeneration++
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        // 1. Setup QR / deep-link URI (relaysms://setup#c=...)
        SetupDeepLinkHelper.extractSetupUri(intent)?.let { rawUri ->
            SetupDeepLinkHelper.tryParseSetup(rawUri).onSuccess { payload ->
                when (appMode) {
                    AppMode.UNCONFIGURED -> {
                        pendingSetupPayload = payload
                        onboardingRoleChoice = if (payload.role == "sender") AppMode.SENDER else AppMode.RECEIVER
                    }
                    AppMode.SENDER -> {
                        if (senderRuntime.phase() == SenderPhase.UNENROLLED && payload.role == "sender") {
                            pendingSetupPayload = payload
                            senderTab = SenderTab.DIAGNOSTICS
                        } else if (senderRuntime.phase() != SenderPhase.UNENROLLED) {
                            Toast.makeText(this, getString(R.string.role_switch_deeplink_blocked), Toast.LENGTH_LONG).show()
                        }
                    }
                    AppMode.RECEIVER -> {
                        if (receiverRuntime.phase() == RuntimePhase.UNENROLLED && payload.role == "receiver") {
                            pendingSetupPayload = payload
                        } else if (receiverRuntime.phase() != RuntimePhase.UNENROLLED) {
                            Toast.makeText(this, getString(R.string.role_switch_deeplink_blocked), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        // 2. Notification & ComposeSmsActivity intents
        if (appMode == AppMode.RECEIVER && intent.getStringExtra(Notifications.EXTRA_OPEN_TAB) == Notifications.TAB_FEED) {
            receiverTab = ReceiverTab.FEED
        } else if (appMode == AppMode.SENDER) {
            val tid = intent.getLongExtra(Notifications.EXTRA_THREAD_ID, 0L)
            if (tid > 0L) {
                senderTab = SenderTab.MESSAGES
                activeThreadId = tid
                loadThreadAsync(tid)
            }
            val composeAddr = intent.getStringExtra(ComposeSmsActivity.EXTRA_COMPOSE_ADDRESS)
            val composeBody = intent.getStringExtra(ComposeSmsActivity.EXTRA_COMPOSE_BODY)
            if (composeAddr != null || composeBody != null) {
                senderTab = SenderTab.MESSAGES
                activeThreadId = null
                composeDraft = (composeAddr.orEmpty()) to (composeBody.orEmpty())
            }
        }
    }

    private fun refreshPermissionsState() {
        hasCameraPermission = hasPermission(Manifest.permission.CAMERA)
        hasNotifPermission = hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        if (appMode == AppMode.SENDER) {
            hasSmsPermissions = telephonyRepo.hasSmsPermissions()
            hasPhoneStatePermission = telephonyRepo.hasPhoneStatePermission()
            hasContactsPermission = telephonyRepo.hasContactsPermission()
            val pm = getSystemService(PowerManager::class.java)
            batteryUnrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        } else {
            // Never probe or hold SMS/Contacts/Phone permissions state in non-SENDER mode.
            hasSmsPermissions = false
            hasPhoneStatePermission = false
            hasContactsPermission = false
            batteryUnrestricted = false
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun refreshSenderTelephonyAsync() {
        if (appMode != AppMode.SENDER) return
        val querySnapshot = searchQuery
        ioExecutor.execute {
            val sims = telephonyRepo.loadActiveSims()
            val convs = telephonyRepo.loadConversations(querySnapshot)
            val suggestions = telephonyRepo.loadContactSuggestions()
            val tid = activeThreadId
            val msgs = if (tid != null) telephonyRepo.loadThreadMessages(tid) else emptyList()
            val recipients = if (tid != null) telephonyRepo.resolveThreadRecipients(tid) else emptyList()
            val recAddr = recipients.joinToString(";")
            val recTitle = if (recipients.isNotEmpty()) {
                recipients.joinToString(", ") { telephonyRepo.resolveContactName(it) }
            } else {
                ""
            }
            runOnUiThread {
                simChoices = sims
                conversations = convs
                contactSuggestions = suggestions
                if (tid != null && activeThreadId == tid) {
                    threadMessages = msgs
                    threadRecipient = recAddr
                    threadTitle = recTitle
                }
            }
        }
    }

    private fun loadThreadAsync(threadId: Long) {
        if (appMode != AppMode.SENDER) return
        ioExecutor.execute {
            telephonyRepo.markThreadRead(threadId)
            val msgs = telephonyRepo.loadThreadMessages(threadId)
            val recipients = telephonyRepo.resolveThreadRecipients(threadId)
            val recAddr = recipients.joinToString(";")
            val recTitle = if (recipients.isNotEmpty()) {
                recipients.joinToString(", ") { telephonyRepo.resolveContactName(it) }
            } else {
                ""
            }
            val sims = telephonyRepo.loadActiveSims()
            runOnUiThread {
                if (activeThreadId == threadId) {
                    simChoices = sims
                    threadMessages = msgs
                    threadRecipient = recAddr
                    threadTitle = recTitle
                }
            }
        }
    }

    private fun requestDefaultSmsRole() {
        if (appMode != AppMode.SENDER) return
        val rm = getSystemService(RoleManager::class.java) ?: return
        if (rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
            smsRoleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun startSenderEnrollment(
        config: InstanceConfig,
        invite: String,
        label: String,
        switchModeOnStart: Boolean
    ) {
        if (busy) return
        busy = true
        lastUiError = null
        ioExecutor.execute {
            senderRuntime.saveInstanceConfig(config)
            val tok = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
            val res = senderRuntime.enroll(invite, label, config.relayUrl, tok)
            runOnUiThread {
                busy = false
                if (res.isSuccess) {
                    pendingSetupPayload = null
                    if (switchModeOnStart || appMode != AppMode.SENDER) {
                        switchActiveMode(AppMode.SENDER)
                        senderTab = SenderTab.DIAGNOSTICS
                    } else {
                        RelaySenderFlushWorker.ensurePeriodicMaintenance(applicationContext)
                        stateGeneration++
                    }
                } else {
                    lastUiError = res.exceptionOrNull()?.let { BiometricCryptoHelper.errorCodeFromThrowable(it) }
                        ?: senderRuntime.statusSnapshot().lastErrorCode
                    stateGeneration++
                }
            }
        }
    }

    private fun startReceiverEnrollment(
        config: InstanceConfig,
        invite: String,
        label: String,
        switchModeOnStart: Boolean
    ) {
        if (busy) return
        busy = true
        lastUiError = null
        ioExecutor.execute {
            receiverRuntime.saveInstanceConfig(config)
            val beginRes = receiverRuntime.beginEnrollment(invite, label, config.relayUrl)
            beginRes.onFailure { err ->
                runOnUiThread {
                    busy = false
                    lastUiError = BiometricCryptoHelper.errorCodeFromThrowable(err)
                    stateGeneration++
                }
            }.onSuccess { pending ->
                runOnUiThread {
                    BiometricCryptoHelper.authenticateStrongWithCipher(
                        activity = this,
                        title = getString(R.string.prompt_enroll_title),
                        subtitle = getString(R.string.prompt_enroll_subtitle),
                        cancelLabel = getString(R.string.action_cancel),
                        cipher = pending.signingInstall.cipher,
                        onAuthenticated = { authedCipher ->
                            ioExecutor.execute {
                                val tok = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
                                val doneRes = receiverRuntime.completeEnrollment(pending, authedCipher, tok)
                                runOnUiThread {
                                    busy = false
                                    if (doneRes.isSuccess) {
                                        pendingSetupPayload = null
                                        if (switchModeOnStart || appMode != AppMode.RECEIVER) {
                                            switchActiveMode(AppMode.RECEIVER)
                                        }
                                        RelaySyncWorker.ensurePeriodicMaintenance(applicationContext)
                                        lastUiError = null
                                    } else {
                                        lastUiError = doneRes.exceptionOrNull()?.let {
                                            BiometricCryptoHelper.errorCodeFromThrowable(it)
                                        }
                                    }
                                    stateGeneration++
                                }
                            }
                        },
                        onFailedOrCancelled = { errCode ->
                            receiverRuntime.abortEnrollment(pending)
                            busy = false
                            lastUiError = errCode
                            stateGeneration++
                        }
                    )
                }
            }
        }
    }

    private fun startOpenOrExtendWindow(senderId: String, durationMs: Long) {
        if (busy) return
        val cipher = try {
            receiverRuntime.prepareSigningCipher()
        } catch (t: Throwable) {
            lastUiError = BiometricCryptoHelper.errorCodeFromThrowable(t)
            stateGeneration++
            return
        }
        BiometricCryptoHelper.authenticateStrongWithCipher(
            activity = this,
            title = getString(R.string.prompt_open_window_title),
            subtitle = getString(R.string.prompt_open_window_subtitle),
            cancelLabel = getString(R.string.action_cancel),
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                busy = true
                ioExecutor.execute {
                    val res = receiverRuntime.openOrExtendWindow(senderId, durationMs, authedCipher)
                    val snap = receiverRuntime.consentSnapshot()
                    runOnUiThread {
                        busy = false
                        lastUiError = res.exceptionOrNull()?.let { BiometricCryptoHelper.errorCodeFromThrowable(it) }
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                        if (receiverRuntime.hasPendingWindowSignals()) {
                            RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                        }
                        stateGeneration++
                    }
                }
            },
            onFailedOrCancelled = { errCode ->
                lastUiError = errCode
                stateGeneration++
            }
        )
    }

    private fun startOpenAlwaysOn(senderId: String) {
        if (busy) return
        val cipher = try {
            receiverRuntime.prepareSigningCipher()
        } catch (t: Throwable) {
            lastUiError = BiometricCryptoHelper.errorCodeFromThrowable(t)
            stateGeneration++
            return
        }
        BiometricCryptoHelper.authenticateStrongWithCipher(
            activity = this,
            title = getString(R.string.prompt_always_on_title),
            subtitle = getString(R.string.prompt_always_on_subtitle),
            cancelLabel = getString(R.string.action_cancel),
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                busy = true
                ioExecutor.execute {
                    val res = receiverRuntime.openAlwaysOn(senderId, authedCipher)
                    val snap = receiverRuntime.consentSnapshot()
                    runOnUiThread {
                        busy = false
                        lastUiError = res.exceptionOrNull()?.let { BiometricCryptoHelper.errorCodeFromThrowable(it) }
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                        if (receiverRuntime.hasPendingWindowSignals()) {
                            RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                        }
                        stateGeneration++
                    }
                }
            },
            onFailedOrCancelled = { errCode ->
                lastUiError = errCode
                stateGeneration++
            }
        )
    }

    private fun startCloseWindowFlow(senderId: String) {
        // Immediate local grant closure & feed clear without requiring biometric prompt.
        ioExecutor.execute {
            receiverRuntime.closeWindowLocally(senderId)
            val snap = receiverRuntime.consentSnapshot()
            runOnUiThread {
                WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                val cipher = runCatching { receiverRuntime.prepareSigningCipher() }.getOrNull() ?: return@runOnUiThread
                BiometricCryptoHelper.authenticateStrongWithCipher(
                    activity = this,
                    title = getString(R.string.prompt_signed_close_title),
                    subtitle = getString(R.string.prompt_signed_close_subtitle),
                    cancelLabel = getString(R.string.action_cancel),
                    cipher = cipher,
                    onAuthenticated = { authedCipher ->
                        ioExecutor.execute {
                            val code = receiverRuntime.sendSignedClose(senderId, authedCipher)
                            if (receiverRuntime.hasPendingWindowSignals()) {
                                RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                            }
                            runOnUiThread {
                                lastUiError = if (code == ReceiverErrorCode.NONE) null else code
                                stateGeneration++
                            }
                        }
                    },
                    onFailedOrCancelled = {
                        // Local close already completed; cancelling optional signed close is non-fatal.
                        stateGeneration++
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
