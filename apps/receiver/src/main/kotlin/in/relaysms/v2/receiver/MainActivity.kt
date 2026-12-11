package `in`.relaysms.v2.receiver

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.Executors
import javax.crypto.Cipher
import kotlinx.coroutines.delay
import relay.ConsentUiSnapshot
import relay.OtpDisplayState
import relay.PairedPeerInfo
import relay.PairingUiState
import relay.ReceiverErrorCode
import relay.ReceiverStatusSnapshot

enum class ReceiverTab { CONSENT, CODE, PAIR, STATUS }

class MainActivity : ComponentActivity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private lateinit var runtime: ReceiverRuntime

    private var selectedTab by mutableStateOf(ReceiverTab.CONSENT)
    private var hasCameraPermission by mutableStateOf(false)
    private var hasNotifPermission by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var lastUiError by mutableStateOf<ReceiverErrorCode?>(null)
    private var stateGeneration by mutableIntStateOf(0)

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // R4: Protect code display, safety codes, and consent state from screenshots and Recents snapshots.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        Notifications.ensureChannels(this)
        runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()
        runtime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }
        if (!runtime.otpModel().hasPendingOrVisible()) {
            Notifications.cancelCodeNotification(applicationContext)
        }
        WindowForegroundService.syncServiceForOpenWindows(
            applicationContext,
            runtime.consentSnapshot().openCount
        )
        handleIncomingIntent(intent)
        refreshPermissionFlags()

        setContent {
            MaterialTheme {
                Surface {
                    val lifecycleOwner = LocalLifecycleOwner.current
                    var phase by remember(stateGeneration) { mutableStateOf(runtime.phase()) }
                    var consent by remember(stateGeneration) { mutableStateOf(runtime.consentSnapshot()) }
                    var otpState by remember(stateGeneration) { mutableStateOf(runtime.otpState()) }
                    var pairingUi by remember(stateGeneration) {
                        mutableStateOf(runtime.pairingUiModel()?.state() ?: PairingUiState.Idle)
                    }
                    var peers by remember(stateGeneration) { mutableStateOf(runtime.pairedPeers()) }
                    var status by remember(stateGeneration) { mutableStateOf(runtime.statusSnapshot()) }
                    var nowWallMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

                    DisposableEffect(runtime) {
                        val listener = {
                            runOnUiThread {
                                phase = runtime.phase()
                                consent = runtime.consentSnapshot()
                                val nextOtp = runtime.otpState()
                                if (nextOtp.item != null && nextOtp.item!!.viewedAtElapsedMs == null &&
                                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                                ) {
                                    otpState = runtime.otpModel().markViewed(SystemClock.elapsedRealtime())
                                    selectedTab = ReceiverTab.CODE
                                    Notifications.cancelCodeNotification(applicationContext)
                                } else {
                                    otpState = nextOtp
                                }
                                pairingUi = runtime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                peers = runtime.pairedPeers()
                                status = runtime.statusSnapshot()
                                WindowForegroundService.syncServiceForOpenWindows(
                                    applicationContext,
                                    consent.openCount
                                )
                            }
                        }
                        runtime.addChangeListener(listener)
                        onDispose { runtime.removeChangeListener(listener) }
                    }

                    DisposableEffect(lifecycleOwner) {
                        val obs = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                refreshPermissionFlags()
                                val updatedPhase = runtime.reloadHealthCheck()
                                phase = updatedPhase
                                if (runtime.otpModel().hasPendingOrVisible()) {
                                    otpState = runtime.otpModel().markViewed(SystemClock.elapsedRealtime())
                                    selectedTab = ReceiverTab.CODE
                                    Notifications.cancelCodeNotification(applicationContext)
                                } else {
                                    otpState = runtime.otpState()
                                }
                                consent = runtime.consentSnapshot()
                                pairingUi = runtime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                peers = runtime.pairedPeers()
                                status = runtime.statusSnapshot()
                                WindowForegroundService.syncServiceForOpenWindows(
                                    applicationContext,
                                    consent.openCount
                                )
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(obs)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
                    }

                    LaunchedEffect(consent.isAnyWindowOpen, otpState.item != null, selectedTab) {
                        while (consent.isAnyWindowOpen || otpState.item != null) {
                            delay(1_000L)
                            nowWallMs = System.currentTimeMillis()
                            consent = runtime.consentSnapshot()
                            runtime.otpModel().pruneExpired()
                            if (selectedTab == ReceiverTab.CODE && runtime.otpModel().hasPendingOrVisible()) {
                                otpState = runtime.otpModel().markViewed(SystemClock.elapsedRealtime())
                                Notifications.cancelCodeNotification(applicationContext)
                            } else {
                                otpState = runtime.otpState()
                            }
                        }
                    }

                    val activeTab = if (otpState.item != null && selectedTab == ReceiverTab.CODE) {
                        ReceiverTab.CODE
                    } else {
                        selectedTab
                    }

                    ReceiverAppRoot(
                        phase = phase,
                        currentInstanceConfig = runtime.currentInstanceConfig(),
                        busy = busy,
                        lastUiError = lastUiError,
                        selectedTab = activeTab,
                        hasCameraPermission = hasCameraPermission,
                        hasNotificationPermission = hasNotifPermission,
                        consent = consent,
                        otpState = otpState,
                        pairingUi = pairingUi,
                        pairedPeers = peers,
                        status = status,
                        onSelectTab = { tab ->
                            selectedTab = tab
                            if (tab == ReceiverTab.CODE && runtime.otpModel().hasPendingOrVisible()) {
                                otpState = runtime.otpModel().markViewed(SystemClock.elapsedRealtime())
                                Notifications.cancelCodeNotification(applicationContext)
                            }
                        },
                        onRetryBiometricGate = {
                            lastUiError = null
                            phase = runtime.phase()
                            stateGeneration++
                        },
                        onRequestNotifications = {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                        onRequestCamera = {
                            cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onEnroll = { config, invite, label ->
                            startEnrollmentFlow(config, invite, label)
                        },
                        onEmergencyCloseAll = {
                            ioExecutor.execute {
                                runtime.closeAllWindowsLocally()
                            }
                        },
                        onConfirmResetForRePair = {
                            ioExecutor.execute {
                                runtime.resetAllStateForRePair()
                                WindowForegroundService.syncServiceForOpenWindows(applicationContext, 0)
                                runOnUiThread {
                                    lastUiError = null
                                    selectedTab = ReceiverTab.CONSENT
                                    stateGeneration++
                                }
                            }
                        },
                        onStartScan = {
                            runtime.pairingUiModel()?.startScan()
                            pairingUi = runtime.pairingUiModel()?.state() ?: PairingUiState.Idle
                        },
                        onQrBytesScanned = { bytes ->
                            val next = runtime.pairingUiModel()?.onQrScanned(bytes)
                            if (next != null) {
                                pairingUi = next
                            }
                        },
                        onCancelPairing = {
                            runtime.pairingUiModel()?.reset()
                            pairingUi = PairingUiState.Idle
                        },
                        onConfirmPairing = {
                            busy = true
                            ioExecutor.execute {
                                val res = runtime.confirmPairingOnRelay()
                                runOnUiThread {
                                    busy = false
                                    if (!res.succeeded) {
                                        lastUiError = res.errorCode
                                    } else {
                                        lastUiError = null
                                    }
                                    pairingUi = runtime.pairingUiModel()?.state() ?: PairingUiState.Idle
                                    peers = runtime.pairedPeers()
                                    consent = runtime.consentSnapshot()
                                }
                            }
                        },
                        onUnpair = { senderId ->
                            ioExecutor.execute {
                                runtime.unpairPeer(senderId)
                            }
                        },
                        onOpenOrExtend = { senderId, durationMs ->
                            startOpenOrExtendFlow(senderId, durationMs)
                        },
                        onCloseWindow = { senderId ->
                            startCloseWindowFlow(senderId)
                        },
                        onCopyOtp = { text ->
                            copyOtpSensitive(text)
                        },
                        onClearOtpNow = {
                            runtime.otpModel().clear()
                            otpState = runtime.otpState()
                            Notifications.cancelCodeNotification(applicationContext)
                        },
                        onSyncNow = {
                            ioExecutor.execute {
                                val outcome = runtime.syncNow(fromPushWake = false)
                                runOnUiThread {
                                    if (outcome.deliveredOtp) {
                                        otpState = runtime.otpModel().markViewed(SystemClock.elapsedRealtime())
                                        selectedTab = ReceiverTab.CODE
                                    }
                                }
                            }
                        },
                        onCheckHealth = {
                            ioExecutor.execute {
                                runtime.checkRelayHealth()
                            }
                        }
                    )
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

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getStringExtra(Notifications.EXTRA_OPEN_TAB) == Notifications.TAB_CODE) {
            selectedTab = ReceiverTab.CODE
        }
    }

    private fun refreshPermissionFlags() {
        hasCameraPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        hasNotifPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun startEnrollmentFlow(config: relay.InstanceConfig, invite: String, label: String) {
        if (busy) return
        busy = true
        lastUiError = null
        ioExecutor.execute {
            runtime.saveInstanceConfig(config)
            val beginRes = runtime.beginEnrollment(invite, label, config.relayUrl)
            beginRes.onFailure { err ->
                runOnUiThread {
                    busy = false
                    lastUiError = errorCodeFromThrowable(err)
                    stateGeneration++
                }
            }.onSuccess { pending ->
                runOnUiThread {
                    authenticateStrongWithCipher(
                        titleRes = R.string.prompt_enroll_title,
                        subtitleRes = R.string.prompt_enroll_subtitle,
                        cipher = pending.signingInstall.cipher,
                        onAuthenticated = { authedCipher ->
                            ioExecutor.execute {
                                val fcmToken = fetchFcmTokenQuietly()
                                val doneRes = runtime.completeEnrollment(pending, authedCipher, fcmToken)
                                if (doneRes.isSuccess) {
                                    RelaySyncWorker.ensurePeriodicMaintenance(applicationContext)
                                }
                                runOnUiThread {
                                    busy = false
                                    lastUiError = doneRes.exceptionOrNull()?.let { errorCodeFromThrowable(it) }
                                    stateGeneration++
                                }
                            }
                        },
                        onFailedOrCancelled = { errCode ->
                            runtime.abortEnrollment(pending)
                            busy = false
                            lastUiError = errCode
                            stateGeneration++
                        }
                    )
                }
            }
        }
    }

    private fun startOpenOrExtendFlow(senderId: String, durationMs: Long) {
        if (busy) return
        val cipher = try {
            runtime.prepareSigningCipher()
        } catch (t: Throwable) {
            lastUiError = errorCodeFromThrowable(t)
            stateGeneration++
            return
        }
        authenticateStrongWithCipher(
            titleRes = R.string.prompt_open_window_title,
            subtitleRes = R.string.prompt_open_window_subtitle,
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                busy = true
                ioExecutor.execute {
                    val res = runtime.openOrExtendWindow(senderId, durationMs, authedCipher)
                    runOnUiThread {
                        busy = false
                        lastUiError = res.exceptionOrNull()?.let { errorCodeFromThrowable(it) }
                        val openCount = runtime.consentSnapshot().openCount
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, openCount)
                        if (runtime.hasPendingWindowSignals()) {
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
        // R3 rule: Step 1 — close local ledger immediately (no biometric/Keystore needed).
        ioExecutor.execute {
            runtime.closeWindowLocally(senderId)
            runOnUiThread {
                val openCount = runtime.consentSnapshot().openCount
                WindowForegroundService.syncServiceForOpenWindows(applicationContext, openCount)
                val cipher = runCatching { runtime.prepareSigningCipher() }.getOrNull() ?: return@runOnUiThread
                // Step 2 — best-effort signed close notice for the sender.
                authenticateStrongWithCipher(
                    titleRes = R.string.prompt_signed_close_title,
                    subtitleRes = R.string.prompt_signed_close_subtitle,
                    cipher = cipher,
                    onAuthenticated = { authedCipher ->
                        ioExecutor.execute {
                            val code = runtime.sendSignedClose(senderId, authedCipher)
                            if (runtime.hasPendingWindowSignals()) {
                                RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                            }
                            runOnUiThread {
                                lastUiError = if (code == ReceiverErrorCode.NONE) null else code
                                stateGeneration++
                            }
                        }
                    },
                    onFailedOrCancelled = {
                        // Local close already succeeded; cancelled biometric on signed close is non-fatal.
                        stateGeneration++
                    }
                )
            }
        }
    }

    private fun authenticateStrongWithCipher(
        titleRes: Int,
        subtitleRes: Int,
        cipher: Cipher,
        onAuthenticated: (Cipher) -> Unit,
        onFailedOrCancelled: (ReceiverErrorCode) -> Unit
    ) {
        if (!ReceiverRuntime.isStrongBiometricReady(this)) {
            onFailedOrCancelled(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
            return
        }
        val cancel = CancellationSignal()
        val prompt = BiometricPrompt.Builder(this)
            .setTitle(getString(titleRes))
            .setSubtitle(getString(subtitleRes))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(getString(R.string.prompt_cancel), mainExecutor) { _, _ ->
                onFailedOrCancelled(ReceiverErrorCode.BIOMETRIC_CANCELLED)
            }
            .build()
        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            cancel,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher != null) {
                        onAuthenticated(authedCipher)
                    } else {
                        onFailedOrCancelled(ReceiverErrorCode.AUTH_REQUIRED)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val mapped = when (errorCode) {
                        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                        BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
                            ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE
                        else -> ReceiverErrorCode.BIOMETRIC_CANCELLED
                    }
                    onFailedOrCancelled(mapped)
                }
            }
        )
    }

    private fun copyOtpSensitive(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(getString(R.string.code_title), text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, getString(R.string.code_copied_toast), Toast.LENGTH_SHORT).show()
    }

    private fun fetchFcmTokenQuietly(): String? = runCatching {
        if (!runtime.ensureFirebaseInitialized()) return null
        com.google.android.gms.tasks.Tasks.await(
            FirebaseMessaging.getInstance().token,
            5,
            java.util.concurrent.TimeUnit.SECONDS
        )
    }.getOrNull()

    private fun errorCodeFromThrowable(t: Throwable): ReceiverErrorCode = when (t) {
        is relay.KeyInvalidatedException -> ReceiverErrorCode.KEY_INVALIDATED
        is relay.KeyMissingException -> ReceiverErrorCode.KEY_MISSING
        is relay.SigningAuthRequiredException -> ReceiverErrorCode.AUTH_REQUIRED
        is relay.RelayHttpError -> ReceiverErrorCode.fromHttpStatus(t.status)
        is java.io.IOException -> ReceiverErrorCode.RELAY_NETWORK_IO
        else -> ReceiverErrorCode.entries.find { it.name == t.message } ?: ReceiverErrorCode.UNKNOWN_INTERNAL
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
