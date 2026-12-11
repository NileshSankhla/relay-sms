package relay

import java.io.IOException

enum class ForwardingPauseReason {
    NONE,
    DISABLED_BY_OWNER,
    NOT_ENROLLED,
    NO_PAIRED_RECEIVER,
    SMS_ROLE_LOST,
    AUTOMATIC_TIME_OFF,
    CLOCK_JUMP_DETECTED,
    KEY_MISSING_REPAIR,
    STATE_CORRUPT_OR_ROLLBACK,
    OUTBOX_CAP_REACHED,
    RELAY_UNREACHABLE,
    RELAY_AUTH_ERROR,
    NO_ACTIVE_WINDOW
}

data class ForwardingDecision(
    val eligible: Boolean,
    val reason: String
)

/**
 * Pure local forwarding gate evaluated after Telephony persistence.
 * Enforces ONLY owner toggle, enablement watermark (newer than enable time), and SIM scope.
 * Intentionally has ZERO content filter and ZERO address rules: while a window is open,
 * every incoming eligible SMS is forwarded.
 */
object ForwardingGatePolicy {
    fun evaluate(
        forwardingEnabled: Boolean,
        enabledWatermarkMs: Long,
        simScopeSubId: Int?,
        subscriptionId: Int,
        receivedAtMs: Long
    ): ForwardingDecision {
        if (!forwardingEnabled) {
            return ForwardingDecision(eligible = false, reason = "disabled")
        }
        if (enabledWatermarkMs <= 0L || receivedAtMs <= enabledWatermarkMs) {
            return ForwardingDecision(eligible = false, reason = "before_watermark")
        }
        if (simScopeSubId != null && subscriptionId != simScopeSubId) {
            return ForwardingDecision(eligible = false, reason = "sim_scope")
        }
        return ForwardingDecision(eligible = true, reason = "eligible")
    }
}

/**
 * Isolates incoming-SMS relay hook execution so no relay, crypto, or storage exception
 * ever escapes back to Telephony persistence or notification paths.
 */
object SafeHookRunner {
    inline fun run(
        onFailure: () -> Unit = {},
        block: () -> Boolean
    ): Boolean = try {
        block()
    } catch (_: Throwable) {
        try {
            onFailure()
        } catch (_: Throwable) {
        }
        false
    }
}

sealed interface SenderPairingUiState {
    data object Idle : SenderPairingUiState
    data class ShowingSenderQr(
        val senderQr: PairQr,
        val senderQrEncoded: ByteArray,
        val selfFp: FormattedFingerprint,
        val scanningReceiverQr: Boolean = false
    ) : SenderPairingUiState
    data class ComparingFingerprints(
        val receiverQr: PairQr,
        val selfFp: FormattedFingerprint,
        val peerFp: FormattedFingerprint,
        val isConfirming: Boolean = false,
        val pendingRelayConfirmation: Confirmation? = null,
        val recoverableError: ReceiverErrorCode? = null
    ) : SenderPairingUiState
    data class AwaitingRouteApproval(
        val receiverId: String,
        val receiverLabel: String,
        val peerFp: FormattedFingerprint
    ) : SenderPairingUiState
    data class Failed(val code: ReceiverErrorCode) : SenderPairingUiState
}

/**
 * Pure state machine driving sender-side bilateral QR pairing (`start()` -> scan receiver reply -> confirm).
 * Reuses [PairQr], [Pairing], [FingerprintFormatter], and [PairedPeerInfo] without duplicating protocol logic.
 */
class SenderPairingModel(
    private val selfPeer: Peer,
    private val origin: String,
    private val selfLabel: String,
    private val store: StateStore,
    private val crypto: Crypto,
    private val protocol: Protocol
) {
    init {
        require(selfPeer.role == "sender")
    }

    private val lock = Any()

    @Volatile
    private var state: SenderPairingUiState = SenderPairingUiState.Idle
    private var activePairing: Pairing? = null

    fun state(): SenderPairingUiState = synchronized(lock) { state }

    fun reset() {
        synchronized(lock) {
            activePairing = null
            state = SenderPairingUiState.Idle
        }
    }

    fun startPairing(): SenderPairingUiState = synchronized(lock) {
        val seedQr = PairQr(selfPeer, origin, selfLabel, ByteArray(16).hex())
        val pairing = Pairing(seedQr, store, crypto)
        val challengeQr = pairing.start()
        val selfFmt = FingerprintFormatter.format(selfPeer.fingerprint(crypto))
        activePairing = pairing
        SenderPairingUiState.ShowingSenderQr(
            senderQr = challengeQr,
            senderQrEncoded = challengeQr.encode(),
            selfFp = selfFmt,
            scanningReceiverQr = false
        ).also { state = it }
    }

    fun beginScanReply(): SenderPairingUiState = synchronized(lock) {
        val cur = state as? SenderPairingUiState.ShowingSenderQr ?: return@synchronized state
        cur.copy(scanningReceiverQr = true).also { state = it }
    }

    fun cancelScanReply(): SenderPairingUiState = synchronized(lock) {
        val cur = state as? SenderPairingUiState.ShowingSenderQr ?: return@synchronized state
        cur.copy(scanningReceiverQr = false).also { state = it }
    }

    fun onReceiverQrScanned(rawBytes: ByteArray): SenderPairingUiState = synchronized(lock) {
        val pairing = activePairing
            ?: return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_STALE_OR_MISMATCH).also { state = it }
        val qr = try {
            PairQr.decode(rawBytes)
        } catch (_: Exception) {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_INVALID).also { state = it }
        }
        if (qr.origin != origin) {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ORIGIN).also { state = it }
        }
        if (qr.peer.id == selfPeer.id) {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_SELF_ID).also { state = it }
        }
        if (qr.peer.role != "receiver") {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ROLE).also { state = it }
        }
        val retired = store.atomic { s -> "retired/${qr.peer.id}" in s }
        if (retired) {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.PEER_RETIRED).also { state = it }
        }

        val inspected = try {
            pairing.inspect(rawBytes)
        } catch (_: Exception) {
            return@synchronized SenderPairingUiState.Failed(ReceiverErrorCode.QR_STALE_OR_MISMATCH).also { state = it }
        }
        val selfFmt = FingerprintFormatter.format(selfPeer.fingerprint(crypto))
        val peerFmt = FingerprintFormatter.format(inspected.peer.fingerprint(crypto))
        SenderPairingUiState.ComparingFingerprints(
            receiverQr = inspected,
            selfFp = selfFmt,
            peerFp = peerFmt
        ).also { state = it }
    }

    fun confirmMatch(api: DeviceApi): SenderPairingUiState {
        val cmp = synchronized(lock) {
            val cur = state as? SenderPairingUiState.ComparingFingerprints ?: return@confirmMatch state
            state = cur.copy(isConfirming = true, recoverableError = null)
            cur
        }

        val confirmation = cmp.pendingRelayConfirmation ?: try {
            val pairing = synchronized(lock) { activePairing }
                ?: return synchronized(lock) {
                    SenderPairingUiState.Failed(ReceiverErrorCode.QR_STALE_OR_MISMATCH).also { state = it }
                }
            val (_, conf) = pairing.confirm(cmp.peerFp.hex)
            store.atomic { s -> s["label/${cmp.receiverQr.peer.id}"] = cmp.receiverQr.label }
            conf
        } catch (_: KeyMissingException) {
            return synchronized(lock) { SenderPairingUiState.Failed(ReceiverErrorCode.KEY_MISSING).also { state = it } }
        } catch (_: KeyInvalidatedException) {
            return synchronized(lock) { SenderPairingUiState.Failed(ReceiverErrorCode.KEY_INVALIDATED).also { state = it } }
        } catch (_: Exception) {
            return synchronized(lock) { SenderPairingUiState.Failed(ReceiverErrorCode.QR_STALE_OR_MISMATCH).also { state = it } }
        }

        return try {
            api.confirm(cmp.receiverQr.peer.id, confirmation)
            synchronized(lock) {
                activePairing = null
                SenderPairingUiState.AwaitingRouteApproval(
                    receiverId = cmp.receiverQr.peer.id,
                    receiverLabel = cmp.receiverQr.label,
                    peerFp = cmp.peerFp
                ).also { state = it }
            }
        } catch (http: RelayHttpError) {
            val code = ReceiverErrorCode.fromHttpStatus(http.status)
            synchronized(lock) {
                val cur = state as? SenderPairingUiState.ComparingFingerprints
                (cur?.copy(isConfirming = false, pendingRelayConfirmation = confirmation, recoverableError = code)
                    ?: SenderPairingUiState.Failed(code)).also { state = it }
            }
        } catch (_: IOException) {
            synchronized(lock) {
                val cur = state as? SenderPairingUiState.ComparingFingerprints
                (cur?.copy(
                    isConfirming = false,
                    pendingRelayConfirmation = confirmation,
                    recoverableError = ReceiverErrorCode.RELAY_NETWORK_IO
                ) ?: SenderPairingUiState.Failed(ReceiverErrorCode.RELAY_NETWORK_IO)).also { state = it }
            }
        }
    }

    fun listPairedReceivers(): List<PairedPeerInfo> {
        val pairs = store.atomic { s ->
            s.entries.filter { it.key.startsWith("pin/") }.mapNotNull { (k, v) ->
                val id = k.removePrefix("pin/")
                val parts = v.split(':')
                if (parts.size == 3 && parts[0] == "receiver" && hexField(id, 16)) {
                    val peer = Peer(id, parts[0], parts[1], parts[2])
                    val label = s["label/$id"] ?: id.take(8)
                    val fmt = FingerprintFormatter.format(peer.fingerprint(crypto))
                    PairedPeerInfo(id, label, fmt.hex, fmt.words, fmt.digits)
                } else null
            }
        }
        return pairs.sortedBy { it.label.lowercase() }
    }

    fun unpair(receiverId: String): Boolean {
        val ok = protocol.unpair(receiverId)
        if (ok) {
            store.atomic { s -> s.remove("label/$receiverId") }
        }
        return ok
    }
}

data class SenderStatusSnapshot(
    val enrolled: Boolean,
    val installationId: String?,
    val relayReachable: Boolean?,
    val credentialValid: Boolean,
    val keyBacking: String,
    val pushTokenRegistered: Boolean,
    val smsRoleHeld: Boolean,
    val automaticTimeEnabled: Boolean,
    val forwardingEnabled: Boolean,
    val simScopeSubId: Int?,
    val enabledWatermarkMs: Long,
    val lastForwardedAtMs: Long,
    val pairedReceiversCount: Int,
    val activeWindowsCount: Int,
    val queuedCount: Int,
    val droppedCount: Long,
    val permanentFailureCount: Long,
    val hookFailureCount: Long,
    val pauseReason: ForwardingPauseReason,
    val lastErrorCode: ReceiverErrorCode,
    val isFailed: Boolean,
    val isRepairRequired: Boolean
)
