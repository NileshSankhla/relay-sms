package `in`.relaysms.v2.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.chip.Chip
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.crypto.BiometricCryptoHelper
import `in`.relaysms.v2.crypto.ClipboardSecurityHelper
import `in`.relaysms.v2.crypto.RoleResetHelper
import `in`.relaysms.v2.crypto.SetupDeepLinkHelper
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.RelaySyncWorker
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.receiver.WindowServicePolicy
import `in`.relaysms.v2.sender.RelaySenderRuntime
import `in`.relaysms.v2.sender.SenderPhase
import java.util.concurrent.Executors
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.adjustAlpha
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.isQPlus
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.databinding.ActivityRelaySectionBinding
import org.fossify.messages.databinding.ItemRelayFeedMessageBinding
import org.fossify.messages.databinding.ItemRelayReceiverToggleBinding
import relay.ConsentStateModel
import relay.ConsentUiSnapshot
import relay.PairedPeerInfo
import relay.ReceiverErrorCode
import relay.SetupConfigException
import relay.SetupInvitePayload

internal data class ReceiverTickerAction(
    val clearExpiredFeedAndSync: Boolean,
    val refreshReceiverUi: Boolean
)

internal fun evaluateReceiverTickerTick(
    snap: ConsentUiSnapshot,
    nowWallMs: Long,
    displayedOpenCount: Int,
    uiShowsActiveOrFeed: Boolean,
    hasFeedItems: Boolean,
    hasExpiredFeedItems: Boolean
): ReceiverTickerAction {
    val soonestExpiryMs = snap.soonestExpiryMs
    val expiredNow = (!snap.isAnyWindowOpen && (uiShowsActiveOrFeed || hasFeedItems)) ||
        (soonestExpiryMs != null && nowWallMs >= soonestExpiryMs)
    val openCountChanged = snap.openCount != displayedOpenCount
    return ReceiverTickerAction(
        clearExpiredFeedAndSync = expiredNow,
        refreshReceiverUi = expiredNow || openCountChanged || hasExpiredFeedItems
    )
}

/**
 * Main native Fossify XML control center for Relay SMS across UNCONFIGURED, SENDER, RECEIVER, and BOTH roles.
 */
class RelaySectionActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityRelaySectionBinding::inflate)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val roleStore by lazy { AndroidRoleStore(applicationContext) }
    private val receiverRuntime by lazy { ReceiverRuntime.getInstance(applicationContext) }
    private val senderRuntime by lazy { RelaySenderRuntime.getInstance(applicationContext) }

    private var pendingSetupPayload: SetupInvitePayload? = null
    private var addingSecondRole = false
    private var setupBusy = false
    private var setupRcsConfirmed = false
    private var setupErrorMessage: String? = null

    private var selectedDurationMs: Long = ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[0]
    private val selectedSenderIds = LinkedHashSet<String>()
    private var senderSelectionInitialized = false
    private var receivingOpBusy = false
    private var lastDisplayedOpenCount = 0
    private var tickerClearInFlight = false

    private val tickHandler = Handler(Looper.getMainLooper())
    private var tickerRunning = false
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!tickerRunning || isDestroyed || isFinishing) return
            val mode = roleStore.mode()
            if (!mode.includesReceiver()) {
                stopTicker()
                return
            }
            val snap = receiverRuntime.consentSnapshot()
            val now = System.currentTimeMillis()
            val feed = receiverRuntime.currentFeed()
            val action = evaluateReceiverTickerTick(
                snap = snap,
                nowWallMs = now,
                displayedOpenCount = lastDisplayedOpenCount,
                uiShowsActiveOrFeed = binding.relayReceiverMasterSwitch.isChecked || binding.relayFeedSection.isVisible,
                hasFeedItems = feed.isNotEmpty(),
                hasExpiredFeedItems = feed.any { it.expiresAtMs <= now }
            )
            when {
                action.clearExpiredFeedAndSync -> {
                    if (!tickerClearInFlight) {
                        tickerClearInFlight = true
                        ioExecutor.execute {
                            receiverRuntime.clearFeedIfNoOpenWindows()
                            val refreshed = receiverRuntime.consentSnapshot()
                            runOnUiThread {
                                tickerClearInFlight = false
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                WindowForegroundService.syncServiceForOpenWindows(applicationContext, refreshed)
                                refreshReceiverSection()
                                syncTickerState()
                            }
                        }
                    }
                }
                action.refreshReceiverUi -> {
                    if (feed.any { it.expiresAtMs <= now }) {
                        ioExecutor.execute {
                            receiverRuntime.feedModel().pruneExpired(now)
                            val refreshed = receiverRuntime.consentSnapshot()
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                WindowForegroundService.syncServiceForOpenWindows(applicationContext, refreshed)
                                refreshReceiverSection()
                                syncTickerState()
                            }
                        }
                    } else {
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                        refreshReceiverSection()
                        syncTickerState()
                    }
                }
                else -> {
                    updateReceiverCountdownSubtitle(snap, now)
                }
            }
            if (tickerRunning) {
                tickHandler.postDelayed(this, 1_000L)
            }
        }
    }

    private val runtimeChangedListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                refreshAllSections()
            }
        }
    }

    private val scanSetupQrLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val raw = res.data?.getStringExtra(RelayQrScannerActivity.EXTRA_QR_TEXT)
                    ?: res.data?.getByteArrayExtra(RelayQrScannerActivity.EXTRA_QR_BYTES)?.toString(Charsets.UTF_8)
                if (!raw.isNullOrBlank()) {
                    applySetupInput(raw)
                }
            }
        }

    private val smsRoleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshAllSections()
        }

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshAllSections()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.relayNestedScrollview))
        setupMaterialScrollListener(
            scrollingView = binding.relayNestedScrollview,
            topAppBar = binding.relayAppbar
        )
        setupOptionsMenu()
        bindInteractions()
        updateSecureWindowFlag()

        receiverRuntime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }

        handleDeepLinkIntent(intent)
        refreshAllSections()
        handleNotificationOpenIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
        refreshAllSections()
        handleNotificationOpenIntent(intent)
    }

    private fun handleNotificationOpenIntent(intent: Intent?) {
        if (intent?.getStringExtra(Notifications.EXTRA_OPEN_TAB) == Notifications.TAB_FEED) {
            Notifications.cancelCodeNotification(applicationContext)
            binding.relayNestedScrollview.post {
                if (binding.relayFeedSection.visibility == android.view.View.VISIBLE) {
                    binding.relayNestedScrollview.smoothScrollTo(0, binding.relayFeedSection.top)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        receiverRuntime.addChangeListener(runtimeChangedListener)
        senderRuntime.addChangeListener(runtimeChangedListener)
        syncTickerState()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.relayAppbar, NavigationIcon.Arrow)
        updateSecureWindowFlag()
        refreshMenuItems()
        refreshAllSections()
        syncTickerState()
    }

    override fun onStop() {
        stopTicker()
        receiverRuntime.removeChangeListener(runtimeChangedListener)
        senderRuntime.removeChangeListener(runtimeChangedListener)
        super.onStop()
    }

    override fun onDestroy() {
        stopTicker()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun setupOptionsMenu() {
        binding.relayToolbar.inflateMenu(R.menu.menu_relay_section)
        binding.relayToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.relay_pair_devices -> {
                    startActivity(Intent(this, RelayPairActivity::class.java))
                    true
                }
                R.id.relay_add_second_role -> {
                    addingSecondRole = true
                    setupErrorMessage = null
                    refreshAllSections()
                    binding.relayNestedScrollview.post {
                        binding.relayNestedScrollview.smoothScrollTo(0, 0)
                    }
                    true
                }
                R.id.relay_reset_setup -> {
                    confirmResetSetup()
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshMenuItems() {
        val mode = roleStore.mode()
        binding.relayToolbar.menu.apply {
            findItem(R.id.relay_pair_devices)?.isVisible = mode != AppMode.UNCONFIGURED
            findItem(R.id.relay_add_second_role)?.isVisible =
                mode == AppMode.SENDER || mode == AppMode.RECEIVER
            findItem(R.id.relay_reset_setup)?.isVisible = mode != AppMode.UNCONFIGURED
        }
    }

    private fun updateSecureWindowFlag() {
        if (roleStore.mode().includesReceiver()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val uriText = SetupDeepLinkHelper.extractSetupUri(intent) ?: return
        applySetupInput(uriText)
    }

    private fun bindInteractions() {
        binding.relayScanSetupQrBtn.setOnClickListener {
            if (setupBusy) return@setOnClickListener
            val i = Intent(this, RelayQrScannerActivity::class.java).apply {
                putExtra(RelayQrScannerActivity.EXTRA_TITLE, getString(R.string.relay_setup_scan_qr))
            }
            scanSetupQrLauncher.launch(i)
        }

        binding.relayApplySetupLinkBtn.setOnClickListener {
            if (setupBusy) return@setOnClickListener
            val raw = binding.relaySetupInput.text?.toString().orEmpty()
            applySetupInput(raw)
        }

        binding.relaySetupCancelBtn.setOnClickListener {
            if (setupBusy) return@setOnClickListener
            addingSecondRole = false
            pendingSetupPayload = null
            setupErrorMessage = null
            refreshAllSections()
        }

        binding.relaySetupRcsHolder.setOnClickListener {
            if (setupBusy) return@setOnClickListener
            setupRcsConfirmed = !setupRcsConfirmed
            binding.relaySetupRcsSwitch.isChecked = setupRcsConfirmed
            setupErrorMessage = null
            binding.relaySetupError.beGone()
        }

        binding.relaySetupDefaultSmsBtn.setOnClickListener {
            requestDefaultSmsRole()
        }

        binding.relaySetupSecuritySettingsBtn.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
        }

        binding.relayFinishSetupBtn.setOnClickListener {
            startEnrollmentFromPreview()
        }

        binding.relaySenderSetDefaultSmsBtn.setOnClickListener {
            requestDefaultSmsRole()
        }

        binding.relaySenderPairDeviceBtn.setOnClickListener {
            startActivity(Intent(this, RelayPairActivity::class.java))
        }

        binding.relayReceiverPairDeviceBtn.setOnClickListener {
            startActivity(Intent(this, RelayPairActivity::class.java))
        }

        binding.relaySenderMasterHolder.setOnClickListener {
            handleSenderMasterToggle()
        }

        binding.relayReceiverDurationChips.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            selectedDurationMs = when (id) {
                R.id.chip_duration_5m -> ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[0]
                R.id.chip_duration_15m -> ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[1]
                R.id.chip_duration_1h -> ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[2]
                R.id.chip_duration_24h -> ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[3]
                R.id.chip_duration_always_on -> DURATION_ALWAYS_ON
                else -> ConsentStateModel.ALLOWED_OPEN_DURATIONS_MS[0]
            }
            applyReceiverThemeColors()
        }

        binding.relayReceiverMasterHolder.setOnClickListener {
            handleReceiverMasterToggle()
        }

        binding.relayFeedClearBtn.setOnClickListener {
            ioExecutor.execute {
                receiverRuntime.clearFeed()
                Notifications.cancelCodeNotification(applicationContext)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) refreshReceiverSection()
                }
            }
        }
    }

    private fun applySetupInput(raw: String) {
        val currentMode = roleStore.mode()
        val parsed = SetupDeepLinkHelper.tryParseSetup(raw).getOrElse { err ->
            val msg = (err as? SetupConfigException)?.message
                ?: getString(R.string.relay_setup_invalid_link)
            setupErrorMessage = msg
            refreshSetupSection()
            toast(msg)
            return
        }

        if (currentMode == AppMode.BOTH) {
            val msg = getString(R.string.relay_setup_already_both)
            toast(msg)
            return
        }

        if (currentMode == AppMode.SENDER && parsed.effectiveReceiverInvite() == null) {
            val msg = getString(R.string.relay_setup_already_role_format, getString(R.string.relay_setup_role_sender))
            toast(msg)
            return
        }

        if (currentMode == AppMode.RECEIVER && parsed.effectiveSenderInvite() == null) {
            val msg = getString(R.string.relay_setup_already_role_format, getString(R.string.relay_setup_role_receiver))
            toast(msg)
            return
        }

        if (currentMode != AppMode.UNCONFIGURED) {
            val existingCfg = receiverRuntime.currentInstanceConfig() ?: senderRuntime.currentInstanceConfig()
            if (existingCfg != null &&
                (existingCfg.qrOrigin() != parsed.instanceConfig.qrOrigin() ||
                    existingCfg.firebaseProjectId != parsed.instanceConfig.firebaseProjectId)
            ) {
                val msg = getString(R.string.relay_setup_wrong_instance)
                setupErrorMessage = msg
                if (addingSecondRole) refreshSetupSection()
                toast(msg)
                return
            }
            addingSecondRole = true
        }

        pendingSetupPayload = parsed
        setupErrorMessage = null
        setupRcsConfirmed = false
        binding.relaySetupInput.setText(raw)
        if (binding.relayDeviceNameInput.text.isNullOrBlank()) {
            val existingLabel = senderRuntime.currentMetadata()?.label
                ?: receiverRuntime.currentMetadata()?.label
                ?: Build.MODEL.orEmpty().trim().take(32).ifBlank { "Phone" }
            binding.relayDeviceNameInput.setText(existingLabel)
        }
        refreshAllSections()
    }

    private fun startEnrollmentFromPreview() {
        if (setupBusy) return
        val payload = pendingSetupPayload ?: return
        val currentMode = roleStore.mode()

        val label = binding.relayDeviceNameInput.text?.toString()?.trim().orEmpty()
        val cp = label.codePointCount(0, label.length)
        if (cp !in 1..32 || label.codePoints().anyMatch { Character.isISOControl(it) || it in 0xd800..0xdfff }) {
            setupErrorMessage = getString(R.string.relay_setup_invalid_name)
            refreshSetupSection()
            return
        }

        val needReceiver = !currentMode.includesReceiver() && payload.effectiveReceiverInvite() != null
        val needSender = !currentMode.includesSender() && payload.effectiveSenderInvite() != null
        if (!needReceiver && !needSender) {
            toast(R.string.relay_setup_already_both)
            return
        }

        if (currentMode != AppMode.UNCONFIGURED) {
            val existingCfg = receiverRuntime.currentInstanceConfig() ?: senderRuntime.currentInstanceConfig()
            if (existingCfg != null &&
                (existingCfg.qrOrigin() != payload.instanceConfig.qrOrigin() ||
                    existingCfg.firebaseProjectId != payload.instanceConfig.firebaseProjectId)
            ) {
                setupErrorMessage = getString(R.string.relay_setup_wrong_instance)
                refreshSetupSection()
                return
            }
        }

        val receiverInvite = payload.effectiveReceiverInvite()
        val senderInvite = payload.effectiveSenderInvite()

        if (needReceiver && (receiverInvite == null || !receiverInvite.matches(INVITE_HEX_RE))) {
            setupErrorMessage = getString(R.string.relay_err_invite)
            refreshSetupSection()
            return
        }
        if (needSender && (senderInvite == null || !senderInvite.matches(INVITE_HEX_RE))) {
            setupErrorMessage = getString(R.string.relay_err_invite)
            refreshSetupSection()
            return
        }
        if (needReceiver && !BiometricCryptoHelper.isStrongBiometricReady(this)) {
            setupErrorMessage = getString(R.string.relay_setup_biometric_needed)
            refreshSetupSection()
            return
        }
        if (needSender && !setupRcsConfirmed) {
            setupErrorMessage = getString(R.string.relay_setup_rcs_required)
            refreshSetupSection()
            return
        }

        setupBusy = true
        setupErrorMessage = null
        refreshSetupSection()

        if (needReceiver) {
            beginReceiverEnrollmentStep(
                payload = payload,
                receiverInvite = receiverInvite!!,
                senderInviteIfNeeded = if (needSender) senderInvite else null,
                label = label
            )
        } else {
            enrollSenderSlotOnly(
                payload = payload,
                senderInvite = senderInvite!!,
                label = label,
                isSecondRoleUpgrade = currentMode.includesReceiver()
            )
        }
    }

    private fun beginReceiverEnrollmentStep(
        payload: SetupInvitePayload,
        receiverInvite: String,
        senderInviteIfNeeded: String?,
        label: String
    ) {
        ioExecutor.execute {
            receiverRuntime.saveInstanceConfig(payload.instanceConfig)
            val fcmToken = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
            val beginRes = receiverRuntime.beginEnrollment(
                inviteHex = receiverInvite,
                label = label,
                relayUrlInput = payload.instanceConfig.relayUrl
            )
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (beginRes.isFailure) {
                    setupBusy = false
                    val code = BiometricCryptoHelper.errorCodeFromThrowable(beginRes.exceptionOrNull()!!)
                    setupErrorMessage = formatRelayError(this, code)
                    refreshSetupSection()
                    return@runOnUiThread
                }
                val pending = beginRes.getOrThrow()
                BiometricCryptoHelper.authenticateStrongWithCipher(
                    activity = this,
                    title = getString(R.string.relay_setup_title),
                    subtitle = getString(R.string.relay_setup_biometric_ready),
                    cancelLabel = getString(R.string.relay_setup_cancel),
                    cipher = pending.signingInstall.cipher,
                    onAuthenticated = { authedCipher ->
                        ioExecutor.execute {
                            val completeRes = receiverRuntime.completeEnrollment(pending, authedCipher, fcmToken)
                            if (completeRes.isFailure) {
                                val code = BiometricCryptoHelper.errorCodeFromThrowable(completeRes.exceptionOrNull()!!)
                                runOnUiThread {
                                    if (isDestroyed || isFinishing) return@runOnUiThread
                                    setupBusy = false
                                    setupErrorMessage = formatRelayError(this, code)
                                    refreshSetupSection()
                                }
                                return@execute
                            }

                            val priorMode = roleStore.mode()
                            roleStore.setMode(priorMode.withAddedRole(AppMode.RECEIVER))
                            receiverRuntime.setOnCodeClearedListener {
                                Notifications.cancelCodeNotification(applicationContext)
                            }
                            RelaySyncWorker.ensurePeriodicMaintenance(applicationContext)

                            if (senderInviteIfNeeded == null) {
                                runOnUiThread {
                                    if (isDestroyed || isFinishing) return@runOnUiThread
                                    finishEnrollmentSuccess(
                                        if (priorMode.includesSender()) R.string.relay_setup_upgraded_both
                                        else R.string.relay_setup_enrolled_receiver
                                    )
                                }
                                return@execute
                            }

                            val senderRes = senderRuntime.enroll(
                                inviteHex = senderInviteIfNeeded,
                                label = label,
                                relayUrlInput = payload.instanceConfig.relayUrl,
                                pushToken = fcmToken
                            )
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                if (senderRes.isSuccess) {
                                    senderRuntime.settings().setRcsDisabledConfirmed(true)
                                    roleStore.setMode(roleStore.mode().withAddedRole(AppMode.SENDER))
                                    RelaySenderRuntime.initializeApp(applicationContext)
                                    finishEnrollmentSuccess(R.string.relay_setup_enrolled_both)
                                } else {
                                    val errCode = BiometricCryptoHelper.errorCodeFromThrowable(senderRes.exceptionOrNull()!!)
                                    val errText = formatRelayError(this, errCode)
                                    setupBusy = false
                                    addingSecondRole = true
                                    pendingSetupPayload = SetupInvitePayload(
                                        role = "sender",
                                        instanceConfig = payload.instanceConfig,
                                        inviteToken = senderInviteIfNeeded
                                    )
                                    setupErrorMessage = getString(R.string.relay_setup_both_partial_failure, errText)
                                    updateSecureWindowFlag()
                                    refreshMenuItems()
                                    refreshAllSections()
                                }
                            }
                        }
                    },
                    onFailedOrCancelled = { errCode ->
                        ioExecutor.execute { receiverRuntime.abortEnrollment(pending) }
                        setupBusy = false
                        setupErrorMessage = formatRelayError(this, errCode)
                        refreshSetupSection()
                    }
                )
            }
        }
    }

    private fun enrollSenderSlotOnly(
        payload: SetupInvitePayload,
        senderInvite: String,
        label: String,
        isSecondRoleUpgrade: Boolean
    ) {
        ioExecutor.execute {
            senderRuntime.saveInstanceConfig(payload.instanceConfig)
            val fcmToken = BiometricCryptoHelper.fetchFcmTokenQuietly(applicationContext)
            val senderRes = senderRuntime.enroll(
                inviteHex = senderInvite,
                label = label,
                relayUrlInput = payload.instanceConfig.relayUrl,
                pushToken = fcmToken
            )
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (senderRes.isSuccess) {
                    senderRuntime.settings().setRcsDisabledConfirmed(true)
                    roleStore.setMode(roleStore.mode().withAddedRole(AppMode.SENDER))
                    RelaySenderRuntime.initializeApp(applicationContext)
                    finishEnrollmentSuccess(
                        if (isSecondRoleUpgrade) R.string.relay_setup_upgraded_both
                        else R.string.relay_setup_enrolled_sender
                    )
                } else {
                    setupBusy = false
                    val errCode = BiometricCryptoHelper.errorCodeFromThrowable(senderRes.exceptionOrNull()!!)
                    setupErrorMessage = formatRelayError(this, errCode)
                    refreshSetupSection()
                }
            }
        }
    }

    private fun finishEnrollmentSuccess(toastResId: Int) {
        setupBusy = false
        addingSecondRole = false
        pendingSetupPayload = null
        setupErrorMessage = null
        binding.relaySetupInput.setText("")
        updateSecureWindowFlag()
        refreshMenuItems()
        refreshAllSections()
        syncTickerState()
        toast(toastResId)
        maybeRequestNotificationPermission()
    }

    private fun maybeRequestNotificationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun handleSenderMasterToggle() {
        val settings = senderRuntime.settings()
        val snap = settings.snapshot()
        if (snap.forwardingEnabled) {
            settings.setForwardingEnabled(false)
            senderRuntime.notifyChanged()
            return
        }

        if (!snap.allSmsNoticeAccepted || !snap.rcsDisabledConfirmed) {
            ConfirmationDialog(
                activity = this,
                message = getString(R.string.relay_sender_disclosure_message),
                positive = R.string.relay_sender_disclosure_enable,
                negative = org.fossify.commons.R.string.cancel,
                dialogTitle = getString(R.string.relay_sender_disclosure_title)
            ) {
                settings.setRcsDisabledConfirmed(true)
                settings.setForwardingEnabled(true)
                RelaySenderRuntime.initializeApp(applicationContext)
                senderRuntime.notifyChanged()
            }
        } else {
            settings.setForwardingEnabled(true)
            RelaySenderRuntime.initializeApp(applicationContext)
            senderRuntime.notifyChanged()
        }
    }

    private fun handleReceiverMasterToggle() {
        if (receivingOpBusy) return
        val snap = receiverRuntime.consentSnapshot()
        if (snap.isAnyWindowOpen) {
            val openSenders = snap.peers.filter { it.isOpen }.map { it.peer }
            receivingOpBusy = true
            ioExecutor.execute {
                receiverRuntime.closeAllWindowsLocally()
                val afterSnap = receiverRuntime.consentSnapshot()
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    receivingOpBusy = false
                    WindowForegroundService.syncServiceForOpenWindows(applicationContext, afterSnap)
                    Notifications.cancelCodeNotification(applicationContext)
                    refreshReceiverSection()
                    syncTickerState()
                    if (openSenders.size == 1) {
                        offerOptionalSignedClose(openSenders[0])
                    }
                }
            }
            return
        }

        if (!BiometricCryptoHelper.isStrongBiometricReady(this)) {
            toast(R.string.relay_err_biometric_unavailable)
            return
        }
        val phase = receiverRuntime.reloadHealthCheck()
        if (phase != RuntimePhase.READY) {
            refreshReceiverSection()
            return
        }

        val paired = receiverRuntime.pairedPeers()
        if (paired.isEmpty()) return

        val targets = if (paired.size == 1) {
            listOf(paired[0])
        } else {
            paired.filter { it.id in selectedSenderIds }
        }
        if (targets.isEmpty()) {
            toast(R.string.relay_receiving_select_sender)
            return
        }

        val toOpen = targets.filter { peer -> snap.peers.none { it.peer.id == peer.id && it.isOpen } }
        if (toOpen.isEmpty()) {
            refreshReceiverSection()
            return
        }

        openNextReceiverWindow(toOpen, index = 0, durationMs = selectedDurationMs)
    }

    private fun openNextReceiverWindow(
        targets: List<PairedPeerInfo>,
        index: Int,
        durationMs: Long
    ) {
        if (index >= targets.size) {
            triggerBackgroundSyncAfterOpen()
            return
        }
        val peer = targets[index]
        val cipher = try {
            receiverRuntime.prepareSigningCipher()
        } catch (t: Throwable) {
            toast(formatRelayError(this, BiometricCryptoHelper.errorCodeFromThrowable(t)))
            refreshReceiverSection()
            return
        }

        val subtitle = if (targets.size > 1) {
            getString(R.string.relay_receiving_prompt_multi, peer.label, index + 1, targets.size)
        } else {
            getString(R.string.relay_receiving_prompt_single, peer.label)
        }

        BiometricCryptoHelper.authenticateStrongWithCipher(
            activity = this,
            title = getString(R.string.relay_receiving_prompt_title),
            subtitle = subtitle,
            cancelLabel = getString(org.fossify.commons.R.string.cancel),
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                receivingOpBusy = true
                ioExecutor.execute {
                    val res = if (durationMs == DURATION_ALWAYS_ON) {
                        receiverRuntime.openAlwaysOn(peer.id, authedCipher)
                    } else {
                        receiverRuntime.openOrExtendWindow(peer.id, durationMs, authedCipher)
                    }
                    val updatedSnap = receiverRuntime.consentSnapshot()
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        receivingOpBusy = false
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, updatedSnap)
                        if (receiverRuntime.hasPendingWindowSignals()) {
                            RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                        }
                        res.exceptionOrNull()?.let { err ->
                            val code = BiometricCryptoHelper.errorCodeFromThrowable(err)
                            toast(formatRelayError(this, code))
                        }
                        refreshReceiverSection()
                        syncTickerState()
                        openNextReceiverWindow(targets, index + 1, durationMs)
                    }
                }
            },
            onFailedOrCancelled = { errCode ->
                if (index > 0) {
                    toast(R.string.relay_receiving_partial_cancelled)
                    triggerBackgroundSyncAfterOpen()
                } else if (errCode != ReceiverErrorCode.BIOMETRIC_CANCELLED) {
                    toast(formatRelayError(this, errCode))
                }
                refreshReceiverSection()
                syncTickerState()
            }
        )
    }

    private fun triggerBackgroundSyncAfterOpen() {
        ioExecutor.execute {
            val outcome = receiverRuntime.syncNow(fromPushWake = false)
            val snap = receiverRuntime.consentSnapshot()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                if (outcome.deliveredOtp) {
                    val newest = receiverRuntime.currentFeed().firstOrNull()
                    val ttl = newest?.let { maxOf(1_000L, it.expiresAtMs - System.currentTimeMillis()) }
                    Notifications.postGenericCodeNotification(applicationContext, newest, ttl)
                }
                refreshReceiverSection()
                syncTickerState()
            }
        }
    }

    private fun offerOptionalSignedClose(peer: PairedPeerInfo) {
        val cipher = runCatching { receiverRuntime.prepareSigningCipher() }.getOrNull() ?: return
        BiometricCryptoHelper.authenticateStrongWithCipher(
            activity = this,
            title = getString(R.string.relay_receiving_signed_close_title),
            subtitle = getString(R.string.relay_receiving_signed_close_subtitle, peer.label),
            cancelLabel = getString(org.fossify.commons.R.string.cancel),
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                ioExecutor.execute {
                    receiverRuntime.sendSignedClose(peer.id, authedCipher)
                    if (receiverRuntime.hasPendingWindowSignals()) {
                        RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                    }
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) refreshReceiverSection()
                    }
                }
            },
            onFailedOrCancelled = {
                // Local closure and feed wipe already succeeded; optional signed close cancellation is non-fatal.
            }
        )
    }

    private fun confirmResetSetup() {
        ConfirmationDialog(
            activity = this,
            message = getString(R.string.relay_reset_confirm_message),
            positive = R.string.relay_menu_reset_setup,
            negative = org.fossify.commons.R.string.cancel,
            dialogTitle = getString(R.string.relay_reset_confirm_title)
        ) {
            ioExecutor.execute {
                RoleResetHelper.resetAllAndSwitchRole(applicationContext)
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    addingSecondRole = false
                    pendingSetupPayload = null
                    setupErrorMessage = null
                    setupRcsConfirmed = false
                    selectedSenderIds.clear()
                    senderSelectionInitialized = false
                    updateSecureWindowFlag()
                    refreshMenuItems()
                    refreshAllSections()
                    syncTickerState()
                    toast(R.string.relay_reset_done)
                }
            }
        }
    }

    private fun requestDefaultSmsRole() {
        if (isQPlus()) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                smsRoleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
            }
        } else {
            val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            }
            smsRoleLauncher.launch(intent)
        }
    }

    private fun isDefaultSmsAppHeld(): Boolean = if (isQPlus()) {
        val rm = getSystemService(RoleManager::class.java)
        rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && rm.isRoleHeld(RoleManager.ROLE_SMS)
    } else {
        Telephony.Sms.getDefaultSmsPackage(this) == packageName
    }

    private fun refreshAllSections() {
        val mode = roleStore.mode()
        val showSetup = mode == AppMode.UNCONFIGURED || addingSecondRole
        val showSender = mode.includesSender()
        val showReceiver = mode.includesReceiver()

        binding.relaySetupContainer.beVisibleIf(showSetup)
        binding.relaySetupDivider.beVisibleIf(showSetup && (showSender || showReceiver))
        binding.relaySenderContainer.beVisibleIf(showSender)
        binding.relayRolesDivider.beVisibleIf(showSender && showReceiver)
        binding.relayReceiverContainer.beVisibleIf(showReceiver)

        if (showSetup) refreshSetupSection()
        if (showSender) refreshSenderSection()
        if (showReceiver) refreshReceiverSection()
    }

    private fun refreshSetupSection() {
        val mode = roleStore.mode()
        val isAddSecond = mode != AppMode.UNCONFIGURED && addingSecondRole
        binding.relaySetupSectionLabel.setText(
            if (isAddSecond) R.string.relay_setup_add_role_title else R.string.relay_setup_title
        )
        binding.relaySetupSubtitle.setText(
            if (isAddSecond) R.string.relay_setup_add_role_subtitle else R.string.relay_setup_subtitle
        )
        binding.relaySetupCancelBtn.beVisibleIf(isAddSecond)
        binding.relaySetupProgress.beVisibleIf(setupBusy)
        binding.relayScanSetupQrBtn.isEnabled = !setupBusy
        binding.relayApplySetupLinkBtn.isEnabled = !setupBusy
        binding.relaySetupCancelBtn.isEnabled = !setupBusy

        val err = setupErrorMessage
        binding.relaySetupError.beVisibleIf(!err.isNullOrBlank())
        binding.relaySetupError.text = err.orEmpty()

        val payload = pendingSetupPayload
        binding.relaySetupPreviewHolder.beVisibleIf(payload != null)
        if (payload != null) {
            val addsReceiver = !mode.includesReceiver() && payload.effectiveReceiverInvite() != null
            val addsSender = !mode.includesSender() && payload.effectiveSenderInvite() != null
            val roleTitle = when {
                addsReceiver && addsSender -> getString(R.string.relay_setup_role_both)
                addsSender -> getString(R.string.relay_setup_role_sender)
                addsReceiver -> getString(R.string.relay_setup_role_receiver)
                else -> payload.role
            }
            binding.relaySetupRoleSummary.text = getString(
                if (isAddSecond) R.string.relay_setup_adding_summary_format else R.string.relay_setup_summary_format,
                roleTitle,
                payload.instanceConfig.qrOrigin()
            )

            binding.relaySetupRcsHolder.beVisibleIf(addsSender)
            binding.relaySetupRcsSwitch.isChecked = setupRcsConfirmed
            binding.relaySetupDefaultSmsBtn.beVisibleIf(addsSender && !isDefaultSmsAppHeld())

            val bioReady = BiometricCryptoHelper.isStrongBiometricReady(this)
            binding.relaySetupBiometricStatus.beVisibleIf(addsReceiver)
            binding.relaySetupBiometricStatus.setText(
                if (bioReady) R.string.relay_setup_biometric_ready else R.string.relay_setup_biometric_needed
            )
            binding.relaySetupSecuritySettingsBtn.beVisibleIf(addsReceiver && !bioReady)
            binding.relayFinishSetupBtn.isEnabled = !setupBusy && (!addsReceiver || bioReady)
        }
        applySetupThemeColors()
    }

    private fun refreshSenderSection() {
        val phase = senderRuntime.reloadHealthCheck()
        val hasHealthError = phase == SenderPhase.KEY_MISSING || phase == SenderPhase.ROLLBACK_OR_CORRUPT
        binding.relaySenderErrorBanner.beVisibleIf(hasHealthError)
        if (hasHealthError) {
            binding.relaySenderErrorBanner.setText(R.string.relay_sender_error_repair)
        }

        val smsRoleHeld = isDefaultSmsAppHeld()
        val pairedReceivers = senderRuntime.pairedReceivers()
        val showSmsPrompt = !smsRoleHeld
        val showPairPrompt = pairedReceivers.isEmpty()

        binding.relaySenderSmsRoleRow.beVisibleIf(showSmsPrompt)
        binding.relaySenderReadinessGap.beVisibleIf(showSmsPrompt && showPairPrompt)
        binding.relaySenderPairRow.beVisibleIf(showPairPrompt)
        binding.relaySenderReadinessHolder.beVisibleIf(showSmsPrompt || showPairPrompt)

        val settings = senderRuntime.settings()
        if (pairedReceivers.size <= 1 && settings.disabledReceivers().isNotEmpty()) {
            settings.clearDisabledReceivers()
        }
        val snap = settings.snapshot()
        binding.relaySenderMasterSwitch.isChecked = snap.forwardingEnabled

        when {
            pairedReceivers.size == 1 -> {
                binding.relaySenderMasterSubtitle.beVisible()
                binding.relaySenderMasterSubtitle.text = getString(
                    R.string.relay_sending_to_single,
                    pairedReceivers[0].label
                )
                binding.relaySenderReceiversContainer.beGone()
                binding.relaySenderReceiversContainer.removeAllViews()
            }
            pairedReceivers.size >= 2 -> {
                val enabledCount = pairedReceivers.count { settings.isReceiverForwardingEnabled(it.id) }
                binding.relaySenderMasterSubtitle.beVisible()
                binding.relaySenderMasterSubtitle.text = if (snap.forwardingEnabled) {
                    getString(R.string.relay_sending_to_count, enabledCount, pairedReceivers.size)
                } else {
                    getString(R.string.relay_sending_off_subtitle)
                }
                binding.relaySenderReceiversContainer.beVisible()
                populateSenderReceiverToggles(pairedReceivers)
            }
            else -> {
                binding.relaySenderMasterSubtitle.beVisible()
                binding.relaySenderMasterSubtitle.text = if (snap.forwardingEnabled) {
                    getString(R.string.relay_sender_needs_pair)
                } else {
                    getString(R.string.relay_sending_off_subtitle)
                }
                binding.relaySenderReceiversContainer.beGone()
                binding.relaySenderReceiversContainer.removeAllViews()
            }
        }
        applySenderThemeColors()
    }

    private fun populateSenderReceiverToggles(pairedReceivers: List<PairedPeerInfo>) {
        val settings = senderRuntime.settings()
        val grantViews = senderRuntime.peerGrantViews().associateBy { it.peer.id }
        binding.relaySenderReceiversContainer.removeAllViews()
        for (peer in pairedReceivers) {
            val rowBinding = ItemRelayReceiverToggleBinding.inflate(
                layoutInflater,
                binding.relaySenderReceiversContainer,
                false
            )
            rowBinding.receiverToggleSwitch.text = getString(R.string.relay_send_to_peer_format, peer.label)
            rowBinding.receiverToggleSwitch.isChecked = settings.isReceiverForwardingEnabled(peer.id)
            val gv = grantViews[peer.id]
            if (gv != null && gv.isActive) {
                rowBinding.receiverToggleStatus.beVisible()
                rowBinding.receiverToggleStatus.text = if (gv.isAlwaysOn) {
                    getString(R.string.relay_duration_always_on)
                } else {
                    val rem = gv.expiresAtMs?.let { maxOf(0L, it - System.currentTimeMillis()) }
                    if (rem != null) formatRemainingDuration(rem) else ""
                }
            } else {
                rowBinding.receiverToggleStatus.beGone()
            }
            rowBinding.receiverToggleHolder.setOnClickListener {
                val next = !settings.isReceiverForwardingEnabled(peer.id)
                settings.setReceiverForwardingEnabled(peer.id, next)
                rowBinding.receiverToggleSwitch.isChecked = next
                senderRuntime.notifyChanged()
            }
            binding.relaySenderReceiversContainer.addView(rowBinding.root)
        }
    }

    private fun refreshReceiverSection() {
        val phase = receiverRuntime.reloadHealthCheck()
        val showErrorBanner = phase == RuntimePhase.KEY_INVALIDATED ||
            phase == RuntimePhase.KEY_MISSING ||
            phase == RuntimePhase.ROLLBACK_OR_CORRUPT ||
            phase == RuntimePhase.BIOMETRIC_BLOCKED
        binding.relayReceiverErrorBanner.beVisibleIf(showErrorBanner)
        if (showErrorBanner) {
            binding.relayReceiverErrorBanner.setText(
                when (phase) {
                    RuntimePhase.KEY_INVALIDATED -> R.string.relay_receiver_error_invalidated
                    RuntimePhase.BIOMETRIC_BLOCKED -> R.string.relay_setup_biometric_needed
                    else -> R.string.relay_receiver_error_corrupt
                }
            )
        }

        val pairedSenders = receiverRuntime.pairedPeers()
        val hasPeers = pairedSenders.isNotEmpty()
        binding.relayReceiverEmptyPairHolder.beVisibleIf(!hasPeers)
        binding.relayReceiverControlsHolder.beVisibleIf(hasPeers)

        if (!hasPeers) {
            lastDisplayedOpenCount = 0
            binding.relayFeedSection.beGone()
            binding.relayFeedListContainer.removeAllViews()
            applyReceiverThemeColors()
            return
        }

        val consent = receiverRuntime.consentSnapshot()
        val isOpen = consent.isAnyWindowOpen
        lastDisplayedOpenCount = consent.openCount

        if (pairedSenders.size == 1) {
            selectedSenderIds.clear()
            selectedSenderIds.add(pairedSenders[0].id)
            senderSelectionInitialized = true
            binding.relayReceiverSingleSenderLabel.beVisible()
            binding.relayReceiverSingleSenderLabel.text = getString(
                R.string.relay_receiver_from_single,
                pairedSenders[0].label
            )
            binding.relayReceiverFromPhonesLabel.beGone()
            binding.relayReceiverSenderChips.beGone()
            binding.relayReceiverSenderChips.removeAllViews()
        } else {
            val validIds = pairedSenders.map { it.id }.toSet()
            selectedSenderIds.retainAll(validIds)
            if (!senderSelectionInitialized || isOpen) {
                val activeIds = consent.peers.filter { it.isOpen }.map { it.peer.id }
                if (activeIds.isNotEmpty()) {
                    selectedSenderIds.clear()
                    selectedSenderIds.addAll(activeIds)
                } else if (!senderSelectionInitialized) {
                    selectedSenderIds.addAll(validIds)
                }
                senderSelectionInitialized = true
            }
            binding.relayReceiverSingleSenderLabel.beGone()
            binding.relayReceiverFromPhonesLabel.beVisible()
            binding.relayReceiverSenderChips.beVisible()
            populateReceiverSenderChips(pairedSenders, locked = isOpen)
        }

        if (isOpen && consent.isAlwaysOnActive && !WindowServicePolicy.hasTimedOpenWindow(consent)) {
            selectedDurationMs = DURATION_ALWAYS_ON
            binding.chipDurationAlwaysOn.isChecked = true
        }
        for (i in 0 until binding.relayReceiverDurationChips.childCount) {
            val child = binding.relayReceiverDurationChips.getChildAt(i)
            child.isEnabled = !isOpen
            child.alpha = if (isOpen) 0.6f else 1f
        }

        binding.relayReceiverMasterSwitch.isChecked = isOpen
        updateReceiverCountdownSubtitle(consent, System.currentTimeMillis())

        // Live Received Messages section strictly visible ONLY while at least one consent window is open.
        binding.relayFeedSection.beVisibleIf(isOpen)
        if (isOpen) {
            val feedItems = receiverRuntime.currentFeed()
            binding.relayFeedClearBtn.beVisibleIf(feedItems.isNotEmpty())
            binding.relayFeedEmptyText.beVisibleIf(feedItems.isEmpty())
            binding.relayFeedListContainer.removeAllViews()
            for (item in feedItems) {
                val itemBinding = ItemRelayFeedMessageBinding.inflate(
                    layoutInflater,
                    binding.relayFeedListContainer,
                    false
                )
                itemBinding.feedItemMeta.text = getString(
                    R.string.relay_feed_meta_format,
                    item.senderLabel,
                    item.addressText,
                    formatRelayedTime(this, item.receivedAtMs)
                )
                itemBinding.feedItemBody.text = item.bodyText
                val code = item.extractedCode
                if (code != null) {
                    itemBinding.feedItemCopyBtn.text = getString(R.string.relay_copy_code_format, code)
                    itemBinding.feedItemCopyBtn.setOnClickListener {
                        ClipboardSecurityHelper.copySensitive(
                            context = this,
                            label = getString(R.string.relay_sms_menu_title),
                            text = code,
                            toastMessage = getString(R.string.relay_copied_sensitive)
                        )
                    }
                } else {
                    itemBinding.feedItemCopyBtn.setText(R.string.relay_copy_message)
                    itemBinding.feedItemCopyBtn.setOnClickListener {
                        ClipboardSecurityHelper.copySensitive(
                            context = this,
                            label = getString(R.string.relay_sms_menu_title),
                            text = item.bodyText,
                            toastMessage = getString(R.string.relay_copied_sensitive)
                        )
                    }
                }
                binding.relayFeedListContainer.addView(itemBinding.root)
            }
        } else {
            binding.relayFeedListContainer.removeAllViews()
        }
        applyReceiverThemeColors()
    }

    private fun populateReceiverSenderChips(pairedSenders: List<PairedPeerInfo>, locked: Boolean) {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        binding.relayReceiverSenderChips.removeAllViews()
        for (peer in pairedSenders) {
            val chip = Chip(this).apply {
                text = peer.label
                isCheckable = true
                isCheckedIconVisible = true
                isChecked = peer.id in selectedSenderIds
                isEnabled = !locked
                alpha = if (locked) 0.6f else 1f
                styleChip(this, primary, textColor)
                setOnCheckedChangeListener { _, checked ->
                    if (locked) return@setOnCheckedChangeListener
                    if (checked) {
                        selectedSenderIds.add(peer.id)
                    } else {
                        selectedSenderIds.remove(peer.id)
                    }
                    styleChip(this, getProperPrimaryColor(), getProperTextColor())
                }
            }
            binding.relayReceiverSenderChips.addView(chip)
        }
    }

    private fun updateReceiverCountdownSubtitle(snap: ConsentUiSnapshot, nowWallMs: Long) {
        if (!snap.isAnyWindowOpen) {
            binding.relayReceiverMasterSubtitle.setText(R.string.relay_receiving_off_subtitle)
            return
        }
        val soonest = snap.soonestExpiryMs
        binding.relayReceiverMasterSubtitle.text = when {
            soonest == null && snap.isAlwaysOnActive ->
                getString(R.string.relay_receiving_always_on_subtitle)
            soonest != null && snap.openCount > 1 ->
                getString(
                    R.string.relay_receiving_mixed_subtitle,
                    snap.openCount,
                    formatRemainingDuration(soonest - nowWallMs)
                )
            soonest != null ->
                getString(
                    R.string.relay_receiving_timed_subtitle,
                    formatRemainingDuration(soonest - nowWallMs)
                )
            else ->
                getString(R.string.relay_receiving_always_on_subtitle)
        }
    }

    private fun syncTickerState() {
        val mode = roleStore.mode()
        if (!mode.includesReceiver()) {
            stopTicker()
            return
        }
        val snap = receiverRuntime.consentSnapshot()
        val uiShowsActiveOrFeed = binding.relayReceiverMasterSwitch.isChecked || binding.relayFeedSection.isVisible
        val needsTicker = WindowServicePolicy.hasTimedOpenWindow(snap) ||
            receiverRuntime.currentFeed().isNotEmpty() ||
            uiShowsActiveOrFeed
        if (needsTicker && !tickerRunning) {
            tickerRunning = true
            tickHandler.postDelayed(tickRunnable, 1_000L)
        } else if (!needsTicker && tickerRunning) {
            stopTicker()
        }
    }

    private fun stopTicker() {
        tickerRunning = false
        tickHandler.removeCallbacks(tickRunnable)
    }

    private fun applySetupThemeColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        updateTextColors(binding.relaySetupContainer)
        binding.relaySetupSectionLabel.setTextColor(primary)
        binding.relaySetupError.setTextColor(ContextCompat.getColor(this, org.fossify.commons.R.color.md_red_500))
        binding.relaySetupCard.applyFossifyCardBorder(textColor)
        binding.relayScanSetupQrBtn.applyFossifyPrimaryStyle(primary)
        binding.relayFinishSetupBtn.applyFossifyPrimaryStyle(primary)
        binding.relayApplySetupLinkBtn.applyFossifyOutlinedStyle(primary)
        binding.relaySetupDefaultSmsBtn.applyFossifyOutlinedStyle(primary)
        binding.relaySetupSecuritySettingsBtn.applyFossifyOutlinedStyle(primary)
        binding.relaySetupCancelBtn.setTextColor(primary)
        binding.relaySetupProgress.setIndicatorColor(primary)
    }

    private fun applySenderThemeColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        updateTextColors(binding.relaySenderContainer)
        binding.relaySenderSectionLabel.setTextColor(primary)
        binding.relaySenderErrorBanner.setTextColor(ContextCompat.getColor(this, org.fossify.commons.R.color.md_red_500))
        binding.relaySenderReadinessHolder.applyFossifyCardBorder(textColor)
        binding.relaySenderErrorBanner.applyFossifyCardBorder(textColor)
        binding.relaySenderSetDefaultSmsBtn.applyFossifyOutlinedStyle(primary)
        binding.relaySenderPairDeviceBtn.applyFossifyOutlinedStyle(primary)
    }

    private fun applyReceiverThemeColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        updateTextColors(binding.relayReceiverContainer)
        binding.relayReceiverSectionLabel.setTextColor(primary)
        binding.relayFeedSectionLabel.setTextColor(primary)
        binding.relayReceiverErrorBanner.setTextColor(ContextCompat.getColor(this, org.fossify.commons.R.color.md_red_500))
        binding.relayReceiverEmptyPairHolder.applyFossifyCardBorder(textColor)
        binding.relayReceiverErrorBanner.applyFossifyCardBorder(textColor)
        binding.relayReceiverPairDeviceBtn.applyFossifyOutlinedStyle(primary)
        binding.relayFeedClearBtn.setTextColor(primary)

        for (i in 0 until binding.relayReceiverSenderChips.childCount) {
            (binding.relayReceiverSenderChips.getChildAt(i) as? Chip)?.let {
                styleChip(it, primary, textColor)
            }
        }
        for (i in 0 until binding.relayReceiverDurationChips.childCount) {
            (binding.relayReceiverDurationChips.getChildAt(i) as? Chip)?.let {
                styleChip(it, primary, textColor)
            }
        }
        for (i in 0 until binding.relayFeedListContainer.childCount) {
            val child = binding.relayFeedListContainer.getChildAt(i)
            child.applyFossifyCardBorder(textColor)
            child.findViewById<com.google.android.material.button.MaterialButton>(R.id.feed_item_copy_btn)
                ?.applyFossifyOutlinedStyle(primary)
        }
    }

    private fun styleChip(chip: Chip, primary: Int, textColor: Int) {
        if (chip.isChecked) {
            val contrast = primary.getContrastColor()
            chip.chipBackgroundColor = ColorStateList.valueOf(primary)
            chip.setTextColor(contrast)
            chip.checkedIconTint = ColorStateList.valueOf(contrast)
            chip.chipStrokeWidth = 0f
        } else {
            chip.chipBackgroundColor = ColorStateList.valueOf(Color.TRANSPARENT)
            chip.setTextColor(textColor)
            chip.checkedIconTint = ColorStateList.valueOf(textColor)
            chip.chipStrokeColor = ColorStateList.valueOf(textColor.adjustAlpha(0.35f))
            chip.chipStrokeWidth = resources.displayMetrics.density * 1f
        }
    }

    companion object {
        private const val DURATION_ALWAYS_ON = -1L
        private val INVITE_HEX_RE = Regex("^[0-9a-f]{64}$")
    }
}
