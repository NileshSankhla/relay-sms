package `in`.relaysms.v2.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.sender.RelaySenderRuntime
import java.util.concurrent.Executors
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.databinding.ActivityRelayPairBinding
import org.fossify.messages.databinding.ItemRelayPairedPeerBinding
import relay.FormattedFingerprint
import relay.PairedPeerInfo
import relay.PairingUiState
import relay.SenderPairingUiState

/**
 * Bilateral 2-step QR pairing and paired-device management screen across SENDER, RECEIVER, and BOTH roles.
 */
class RelayPairActivity : SimpleActivity() {
    private enum class PairSlotMode {
        RECEIVE_FROM_SENDER,
        SEND_TO_RECEIVER
    }

    private val binding by viewBinding(ActivityRelayPairBinding::inflate)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val roleStore by lazy { AndroidRoleStore(applicationContext) }
    private val receiverRuntime by lazy { ReceiverRuntime.getInstance(applicationContext) }
    private val senderRuntime by lazy { RelaySenderRuntime.getInstance(applicationContext) }

    private var activeSlotMode: PairSlotMode = PairSlotMode.RECEIVE_FROM_SENDER
    private var confirmBusy = false
    private var currentQrBitmap: Bitmap? = null
    private var currentQrBytesKey: ByteArray? = null

    private val runtimeChangedListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                refreshAll()
            }
        }
    }

    private val qrScanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode != RESULT_OK) {
                if (activeSlotMode == PairSlotMode.SEND_TO_RECEIVER) {
                    senderRuntime.cancelScanReplyQr()
                    refreshAll()
                }
                return@registerForActivityResult
            }
            val rawBytes = res.data?.getByteArrayExtra(RelayQrScannerActivity.EXTRA_QR_BYTES)
                ?: res.data?.getStringExtra(RelayQrScannerActivity.EXTRA_QR_TEXT)?.toByteArray(Charsets.UTF_8)
                ?: return@registerForActivityResult

            if (activeSlotMode == PairSlotMode.RECEIVE_FROM_SENDER) {
                val pm = receiverRuntime.pairingUiModel()
                if (pm == null) {
                    toast(R.string.relay_receiver_error_corrupt)
                    return@registerForActivityResult
                }
                pm.startScan()
                pm.onQrScanned(rawBytes)
                receiverRuntime.notifyChanged()
            } else {
                senderRuntime.onReceiverQrScanned(rawBytes)
            }
            refreshAll()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        if (roleStore.mode().includesReceiver()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.pairNestedScrollview))
        setupMaterialScrollListener(
            scrollingView = binding.pairNestedScrollview,
            topAppBar = binding.pairAppbar
        )

        val mode = roleStore.mode()
        activeSlotMode = when (mode) {
            AppMode.SENDER -> PairSlotMode.SEND_TO_RECEIVER
            AppMode.RECEIVER, AppMode.BOTH, AppMode.UNCONFIGURED -> PairSlotMode.RECEIVE_FROM_SENDER
        }

        binding.pairRoleSelectorGroup.setOnCheckedChangeListener { _, checkedId ->
            if (confirmBusy) return@setOnCheckedChangeListener
            activeSlotMode = if (checkedId == R.id.pair_role_send_radio) {
                PairSlotMode.SEND_TO_RECEIVER
            } else {
                PairSlotMode.RECEIVE_FROM_SENDER
            }
            refreshAll()
        }

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        receiverRuntime.addChangeListener(runtimeChangedListener)
        senderRuntime.addChangeListener(runtimeChangedListener)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.pairAppbar, NavigationIcon.Arrow)
        if (roleStore.mode().includesReceiver()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        refreshAll()
    }

    override fun onStop() {
        receiverRuntime.removeChangeListener(runtimeChangedListener)
        senderRuntime.removeChangeListener(runtimeChangedListener)
        super.onStop()
    }

    override fun onDestroy() {
        binding.pairQrImage.setImageDrawable(null)
        currentQrBitmap?.recycle()
        currentQrBitmap = null
        currentQrBytesKey = null
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refreshAll() {
        val mode = roleStore.mode()
        val isBoth = mode == AppMode.BOTH
        binding.pairRoleSelectorGroup.beVisibleIf(isBoth)
        binding.pairRoleSelectorGroup.isEnabled = !confirmBusy
        binding.pairRoleReceiveRadio.isEnabled = !confirmBusy
        binding.pairRoleSendRadio.isEnabled = !confirmBusy
        if (mode == AppMode.SENDER) {
            activeSlotMode = PairSlotMode.SEND_TO_RECEIVER
        } else if (mode == AppMode.RECEIVER) {
            activeSlotMode = PairSlotMode.RECEIVE_FROM_SENDER
        }

        if (activeSlotMode == PairSlotMode.RECEIVE_FROM_SENDER) {
            renderReceiverPairingCard()
        } else {
            renderSenderPairingCard()
        }

        renderPairedDevices(mode)
        applyThemeColors()
    }

    private fun renderReceiverPairingCard() {
        val pm = receiverRuntime.pairingUiModel()
        val state = pm?.state() ?: PairingUiState.Idle
        binding.pairProgress.beVisibleIf(confirmBusy)

        when (state) {
            is PairingUiState.Idle,
            is PairingUiState.ScanningSenderQr -> {
                clearQrBitmap()
                binding.pairInstructionText.setText(R.string.relay_pair_receiver_idle_hint)
                binding.pairCompareHolder.beGone()
                binding.pairStatusError.beGone()
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = !confirmBusy && pm != null
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_scan_sender_qr)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    launchQrScanner(getString(R.string.relay_pair_scan_sender_qr))
                }
            }

            is PairingUiState.ComparingFingerprints -> {
                showQrBitmap(state.receiverQrEncoded)
                binding.pairInstructionText.setText(R.string.relay_pair_show_reply_hint)
                showSafetyComparison(state.selfFp, state.senderQr.label, state.peerFp)
                val err = state.recoverableError
                binding.pairStatusError.beVisibleIf(err != null)
                if (err != null) {
                    binding.pairStatusError.text = formatRelayError(this, err)
                }
                binding.pairSecondaryActionBtn.beGone()
                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = !confirmBusy && !state.isConfirming
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_confirm_match)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    if (confirmBusy) return@setOnClickListener
                    confirmBusy = true
                    refreshAll()
                    ioExecutor.execute {
                        receiverRuntime.confirmPairingOnRelay()
                        runOnUiThread {
                            if (isDestroyed || isFinishing) return@runOnUiThread
                            confirmBusy = false
                            refreshAll()
                        }
                    }
                }
                binding.pairCancelBtn.beVisible()
                binding.pairCancelBtn.isEnabled = !confirmBusy
                binding.pairCancelBtn.setOnClickListener {
                    pm?.reset()
                    refreshAll()
                }
            }

            is PairingUiState.AwaitingRouteApproval -> {
                clearQrBitmap()
                binding.pairInstructionText.text = getString(
                    R.string.relay_pair_awaiting_approval_body,
                    state.senderLabel
                )
                binding.pairCompareHolder.beVisible()
                binding.pairCompareTitle.setText(R.string.relay_pair_awaiting_approval_title)
                binding.pairSelfFpLabel.beGone()
                binding.pairSelfFpValue.beGone()
                binding.pairPeerFpLabel.beVisible()
                binding.pairPeerFpLabel.text = getString(R.string.relay_pair_peer_code_format, state.senderLabel)
                binding.pairPeerFpValue.beVisible()
                binding.pairPeerFpValue.text = "${state.peerFp.words}\n${state.peerFp.digits}"
                binding.pairStatusError.beGone()
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = true
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_done)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    pm?.reset()
                    refreshAll()
                }
            }

            is PairingUiState.Failed -> {
                clearQrBitmap()
                binding.pairInstructionText.setText(R.string.relay_pair_receiver_idle_hint)
                binding.pairCompareHolder.beGone()
                binding.pairStatusError.beVisible()
                binding.pairStatusError.text = formatRelayError(this, state.code)
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = true
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_retry)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    pm?.reset()
                    refreshAll()
                }
            }
        }
    }

    private fun renderSenderPairingCard() {
        val pm = senderRuntime.pairingModel()
        val state = pm?.state() ?: SenderPairingUiState.Idle
        binding.pairProgress.beVisibleIf(confirmBusy)

        when (state) {
            is SenderPairingUiState.Idle -> {
                clearQrBitmap()
                binding.pairInstructionText.setText(R.string.relay_pair_sender_idle_hint)
                binding.pairCompareHolder.beGone()
                binding.pairStatusError.beGone()
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = !confirmBusy && pm != null
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_start_sender)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    senderRuntime.startPairing()
                    refreshAll()
                }
            }

            is SenderPairingUiState.ShowingSenderQr -> {
                showQrBitmap(state.senderQrEncoded)
                binding.pairInstructionText.setText(R.string.relay_pair_sender_idle_hint)
                binding.pairCompareHolder.beVisible()
                binding.pairCompareTitle.setText(R.string.relay_pair_your_code)
                binding.pairSelfFpLabel.beGone()
                binding.pairSelfFpValue.beVisible()
                binding.pairSelfFpValue.text = "${state.selfFp.words}\n${state.selfFp.digits}"
                binding.pairPeerFpLabel.beGone()
                binding.pairPeerFpValue.beGone()
                binding.pairStatusError.beGone()
                binding.pairSecondaryActionBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = !confirmBusy
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_scan_reply_qr)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    senderRuntime.beginScanReplyQr()
                    launchQrScanner(getString(R.string.relay_pair_scan_reply_qr))
                }
                binding.pairCancelBtn.beVisible()
                binding.pairCancelBtn.isEnabled = !confirmBusy
                binding.pairCancelBtn.setOnClickListener {
                    senderRuntime.resetPairing()
                    refreshAll()
                }
            }

            is SenderPairingUiState.ComparingFingerprints -> {
                clearQrBitmap()
                binding.pairInstructionText.setText(R.string.relay_pair_verify_title)
                showSafetyComparison(state.selfFp, state.receiverQr.label, state.peerFp)
                val err = state.recoverableError
                binding.pairStatusError.beVisibleIf(err != null)
                if (err != null) {
                    binding.pairStatusError.text = formatRelayError(this, err)
                }
                binding.pairSecondaryActionBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = !confirmBusy && !state.isConfirming
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_confirm_match)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    if (confirmBusy) return@setOnClickListener
                    confirmBusy = true
                    refreshAll()
                    ioExecutor.execute {
                        senderRuntime.confirmPairingMatch()
                        runOnUiThread {
                            if (isDestroyed || isFinishing) return@runOnUiThread
                            confirmBusy = false
                            refreshAll()
                        }
                    }
                }
                binding.pairCancelBtn.beVisible()
                binding.pairCancelBtn.isEnabled = !confirmBusy
                binding.pairCancelBtn.setOnClickListener {
                    senderRuntime.resetPairing()
                    refreshAll()
                }
            }

            is SenderPairingUiState.AwaitingRouteApproval -> {
                clearQrBitmap()
                binding.pairInstructionText.text = getString(
                    R.string.relay_pair_awaiting_approval_body,
                    state.receiverLabel
                )
                binding.pairCompareHolder.beVisible()
                binding.pairCompareTitle.setText(R.string.relay_pair_awaiting_approval_title)
                binding.pairSelfFpLabel.beGone()
                binding.pairSelfFpValue.beGone()
                binding.pairPeerFpLabel.beVisible()
                binding.pairPeerFpLabel.text = getString(R.string.relay_pair_peer_code_format, state.receiverLabel)
                binding.pairPeerFpValue.beVisible()
                binding.pairPeerFpValue.text = "${state.peerFp.words}\n${state.peerFp.digits}"
                binding.pairStatusError.beGone()
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = true
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_done)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    senderRuntime.resetPairing()
                    refreshAll()
                }
            }

            is SenderPairingUiState.Failed -> {
                clearQrBitmap()
                binding.pairInstructionText.setText(R.string.relay_pair_sender_idle_hint)
                binding.pairCompareHolder.beGone()
                binding.pairStatusError.beVisible()
                binding.pairStatusError.text = formatRelayError(this, state.code)
                binding.pairSecondaryActionBtn.beGone()
                binding.pairCancelBtn.beGone()

                binding.pairPrimaryActionBtn.beVisible()
                binding.pairPrimaryActionBtn.isEnabled = true
                binding.pairPrimaryActionBtn.setText(R.string.relay_pair_retry)
                binding.pairPrimaryActionBtn.setOnClickListener {
                    senderRuntime.resetPairing()
                    refreshAll()
                }
            }
        }
    }

    private fun showSafetyComparison(
        selfFp: FormattedFingerprint,
        peerLabel: String,
        peerFp: FormattedFingerprint
    ) {
        binding.pairCompareHolder.beVisible()
        binding.pairCompareTitle.setText(R.string.relay_pair_verify_title)
        binding.pairSelfFpLabel.beVisible()
        binding.pairSelfFpValue.beVisible()
        binding.pairSelfFpValue.text = "${selfFp.words}\n${selfFp.digits}"
        binding.pairPeerFpLabel.beVisible()
        binding.pairPeerFpLabel.text = getString(R.string.relay_pair_peer_code_format, peerLabel)
        binding.pairPeerFpValue.beVisible()
        binding.pairPeerFpValue.text = "${peerFp.words}\n${peerFp.digits}"
    }

    private fun showQrBitmap(encoded: ByteArray) {
        binding.pairQrImage.beVisible()
        if (currentQrBitmap != null && currentQrBytesKey != null && currentQrBytesKey.contentEquals(encoded)) {
            return
        }
        val old = currentQrBitmap
        val bmp = QrCodeSupport.generateQrBitmap(encoded, 560)
        binding.pairQrImage.setImageBitmap(bmp)
        currentQrBitmap = bmp
        currentQrBytesKey = encoded.copyOf()
        old?.recycle()
    }

    private fun clearQrBitmap() {
        binding.pairQrImage.beGone()
        binding.pairQrImage.setImageDrawable(null)
        currentQrBitmap?.recycle()
        currentQrBitmap = null
        currentQrBytesKey = null
    }

    private fun launchQrScanner(title: String) {
        val intent = Intent(this, RelayQrScannerActivity::class.java).apply {
            putExtra(RelayQrScannerActivity.EXTRA_TITLE, title)
        }
        qrScanLauncher.launch(intent)
    }

    private fun renderPairedDevices(mode: AppMode) {
        val showReceiverPeers = mode.includesReceiver()
        val showSenderPeers = mode.includesSender()
        val receiverPeers = if (showReceiverPeers) receiverRuntime.pairedPeers() else emptyList()
        val senderPeers = if (showSenderPeers) senderRuntime.pairedReceivers() else emptyList()

        val isBoth = mode == AppMode.BOTH
        binding.pairReceivingGroupLabel.beVisibleIf(isBoth && receiverPeers.isNotEmpty())
        binding.pairReceivingListContainer.beVisibleIf(receiverPeers.isNotEmpty())
        binding.pairSendingGroupLabel.beVisibleIf(isBoth && senderPeers.isNotEmpty())
        binding.pairSendingListContainer.beVisibleIf(senderPeers.isNotEmpty())
        binding.pairEmptyDevicesText.beVisibleIf(receiverPeers.isEmpty() && senderPeers.isEmpty())

        binding.pairReceivingListContainer.removeAllViews()
        for (peer in receiverPeers) {
            val itemBinding = ItemRelayPairedPeerBinding.inflate(
                layoutInflater,
                binding.pairReceivingListContainer,
                false
            )
            itemBinding.peerItemLabel.text = peer.label
            itemBinding.peerItemFingerprint.text = "${peer.words} (${peer.digits})"
            itemBinding.peerItemUnpairBtn.setOnClickListener {
                confirmUnpairPeer(peer, isReceiverSlotPeer = true)
            }
            binding.pairReceivingListContainer.addView(itemBinding.root)
        }

        binding.pairSendingListContainer.removeAllViews()
        for (peer in senderPeers) {
            val itemBinding = ItemRelayPairedPeerBinding.inflate(
                layoutInflater,
                binding.pairSendingListContainer,
                false
            )
            itemBinding.peerItemLabel.text = peer.label
            itemBinding.peerItemFingerprint.text = "${peer.words} (${peer.digits})"
            itemBinding.peerItemUnpairBtn.setOnClickListener {
                confirmUnpairPeer(peer, isReceiverSlotPeer = false)
            }
            binding.pairSendingListContainer.addView(itemBinding.root)
        }
    }

    private fun confirmUnpairPeer(peer: PairedPeerInfo, isReceiverSlotPeer: Boolean) {
        ConfirmationDialog(
            activity = this,
            message = getString(R.string.relay_unpair_confirm_message, peer.label),
            positive = R.string.relay_unpair_action,
            negative = org.fossify.commons.R.string.cancel,
            dialogTitle = getString(R.string.relay_unpair_confirm_title, peer.label)
        ) {
            ioExecutor.execute {
                if (isReceiverSlotPeer) {
                    receiverRuntime.unpairPeer(peer.id)
                    val snap = receiverRuntime.consentSnapshot()
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        WindowForegroundService.syncServiceForOpenWindows(applicationContext, snap)
                        if (receiverRuntime.currentFeed().isEmpty()) {
                            Notifications.cancelCodeNotification(applicationContext)
                        }
                        toast(getString(R.string.relay_unpaired_toast, peer.label))
                        refreshAll()
                    }
                } else {
                    senderRuntime.unpair(peer.id)
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        toast(getString(R.string.relay_unpaired_toast, peer.label))
                        refreshAll()
                    }
                }
            }
        }
    }

    private fun applyThemeColors() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()

        updateTextColors(binding.pairNestedScrollview)

        binding.pairDevicesSectionLabel.setTextColor(primary)
        binding.pairStatusError.setTextColor(ContextCompat.getColor(this, org.fossify.commons.R.color.md_red_500))
        binding.pairWizardCard.applyFossifyCardBorder(textColor)
        binding.pairProgress.setIndicatorColor(primary)

        binding.pairPrimaryActionBtn.applyFossifyPrimaryStyle(primary)
        binding.pairSecondaryActionBtn.applyFossifyOutlinedStyle(primary)
        binding.pairCancelBtn.setTextColor(primary)

        stylePeerRows(binding.pairReceivingListContainer, primary, textColor)
        stylePeerRows(binding.pairSendingListContainer, primary, textColor)
    }

    private fun stylePeerRows(container: android.widget.LinearLayout, primary: Int, textColor: Int) {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            child.applyFossifyCardBorder(textColor)
            child.findViewById<com.google.android.material.button.MaterialButton>(R.id.peer_item_unpair_btn)
                ?.applyFossifyOutlinedStyle(primary)
        }
    }
}
