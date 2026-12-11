package relay

import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Pure Kotlin models and state machines for the Receiver app (Stage 4c-R).
 * Zero Android dependencies, zero plaintext persistence, fail-closed error tracking.
 */
enum class ReceiverErrorCode {
    NONE,
    BIOMETRIC_STRONG_UNAVAILABLE,
    BIOMETRIC_CANCELLED,
    KEY_INVALIDATED,
    KEY_MISSING,
    ROLLBACK_OR_CORRUPT_STATE,
    AUTH_REQUIRED,
    CLOCK_OR_AUTOMATIC_TIME,
    CLOCK_JUMP,
    INVITE_INVALID_FORMAT,
    RELAY_HTTP_401,
    RELAY_HTTP_403,
    RELAY_HTTP_429,
    RELAY_HTTP_5XX,
    RELAY_NETWORK_IO,
    QR_INVALID,
    QR_WRONG_ORIGIN,
    QR_WRONG_ROLE,
    QR_SELF_ID,
    PEER_RETIRED,
    QR_STALE_OR_MISMATCH,
    SESSION_CAP_REACHED,
    UNKNOWN_INTERNAL;

    companion object {
        fun fromHttpStatus(status: Int): ReceiverErrorCode = when (status) {
            401 -> RELAY_HTTP_401
            403 -> RELAY_HTTP_403
            429 -> RELAY_HTTP_429
            in 500..599 -> RELAY_HTTP_5XX
            else -> RELAY_NETWORK_IO
        }

        fun fromVerificationReject(cause: String): ReceiverErrorCode = when (cause) {
            "clock_or_role" -> CLOCK_OR_AUTOMATIC_TIME
            "clock_jump" -> CLOCK_JUMP
            "storage_or_key" -> ROLLBACK_OR_CORRUPT_STATE
            else -> UNKNOWN_INTERNAL
        }
    }
}

data class FormattedFingerprint(val hex: String, val words: String, val digits: String)

object FingerprintFormatter {
    // 256 unambiguous lowercase words (1 byte per word) for in-person verbal fingerprint comparison.
    private val WORDS: List<String> = listOf(
        "acorn", "agate", "alder", "amber", "anchor", "angel", "anvil", "apple",
        "apron", "arbor", "arrow", "aspen", "atlas", "attic", "audio", "auger",
        "azure", "badge", "bagel", "baker", "bamboo", "banjo", "barge", "baron",
        "basil", "basin", "batch", "beacon", "beech", "berry", "bison", "blade",
        "blaze", "bloom", "board", "boulder", "brace", "braid", "brass", "bread",
        "brick", "bride", "brief", "brook", "broom", "brush", "bucket", "bugle",
        "cabin", "cable", "cactus", "cairn", "camel", "canal", "candle", "candy",
        "canoe", "canyon", "caper", "cargo", "carol", "carpet", "cedar", "cello",
        "chalk", "champ", "charm", "chart", "chase", "cheek", "chess", "chest",
        "chime", "china", "chisel", "chord", "cider", "cigar", "civic", "clamp",
        "clasp", "clear", "cliff", "climb", "cloak", "clock", "cloth", "cloud",
        "clover", "coach", "coast", "cobra", "cocoa", "comet", "comic", "coral",
        "cornet", "couch", "court", "craft", "crane", "crate", "creek", "crest",
        "crisp", "crown", "crumb", "crust", "cubic", "cupid", "curry", "curve",
        "cycle", "daisy", "dance", "datum", "dawn", "decor", "delta", "denim",
        "depot", "derby", "desk", "diner", "dingo", "disco", "ditch", "diver",
        "dodge", "donor", "donut", "draft", "drain", "drake", "drama", "drawn",
        "dream", "dress", "drift", "drill", "drink", "drive", "drone", "drum",
        "duvet", "dwarf", "eagle", "early", "earth", "easel", "ebony", "echo",
        "elbow", "elder", "ember", "emoji", "empty", "enamel", "entry", "equal",
        "equip", "erase", "error", "essay", "ether", "event", "every", "exact",
        "extra", "fable", "facet", "fairy", "faith", "fancy", "feast", "fence",
        "ferry", "fever", "fiber", "field", "fifth", "fifty", "finch", "first",
        "fjord", "flame", "flash", "flask", "fleet", "flint", "float", "flock",
        "floor", "flora", "floss", "flour", "flute", "focal", "focus", "foggy",
        "folks", "forge", "forte", "forum", "fossil", "frame", "frank", "fresh",
        "frost", "fruit", "fudge", "gauge", "gavel", "gecko", "genie", "ghost",
        "giant", "ginger", "glade", "glass", "gleam", "glide", "globe", "gloom",
        "glory", "glove", "gnome", "goods", "goose", "gorge", "grace", "grade",
        "grain", "grand", "grape", "graph", "grasp", "grass", "gravy", "graze",
        "green", "greet", "grief", "grill", "grind", "groan", "groom", "grove",
        "growl", "gruff", "grunt", "guard", "guess", "guest", "guide", "guild"
    ).also { require(it.size == 256 && it.toSet().size == 256) { "Expected 256 unique words, got ${it.size}/${it.toSet().size}" } }

    fun format(fpHex: String): FormattedFingerprint {
        require(hexField(fpHex, 16)) { "Expected 32-hex fingerprint" }
        val bytes = fpHex.bytes()
        val words = (0 until 6).joinToString(" ") { idx -> WORDS[bytes[idx].toInt() and 0xFF] }
        val digits = (0 until 8).joinToString(" ") { pairIdx ->
            val hi = bytes[pairIdx * 2].toInt() and 0xFF
            val lo = bytes[pairIdx * 2 + 1].toInt() and 0xFF
            val num = (hi shl 8) or lo
            "%05d".format(num)
        }
        return FormattedFingerprint(hex = fpHex, words = words, digits = digits)
    }
}

data class PairedPeerInfo(
    val id: String,
    val label: String,
    val fpHex: String,
    val words: String,
    val digits: String
)

sealed interface PairingUiState {
    data object Idle : PairingUiState
    data object ScanningSenderQr : PairingUiState
    data class ComparingFingerprints(
        val senderQr: PairQr,
        val receiverQrEncoded: ByteArray,
        val selfFp: FormattedFingerprint,
        val peerFp: FormattedFingerprint,
        val isConfirming: Boolean = false,
        val pendingRelayConfirmation: Confirmation? = null,
        val recoverableError: ReceiverErrorCode? = null
    ) : PairingUiState
    data class AwaitingRouteApproval(
        val senderId: String,
        val senderLabel: String,
        val peerFp: FormattedFingerprint
    ) : PairingUiState
    data class Failed(val code: ReceiverErrorCode) : PairingUiState
}

/**
 * Pure state machine driving R2 bilateral QR pairing on the Receiver.
 * Strict QR validation delegates to [PairQr.decode] and [Pairing].
 */
class PairingStateModel(
    private val selfPeer: Peer,
    private val origin: String,
    private val selfLabel: String,
    private val store: StateStore,
    private val crypto: Crypto,
    private val protocol: Protocol
) {
    init {
        require(selfPeer.role == "receiver")
    }

    @Volatile
    private var state: PairingUiState = PairingUiState.Idle
    private val lock = Any()

    fun state(): PairingUiState = synchronized(lock) { state }

    fun reset() {
        synchronized(lock) { state = PairingUiState.Idle }
    }

    fun startScan(): PairingUiState = synchronized(lock) {
        PairingUiState.ScanningSenderQr.also { state = it }
    }

    fun onQrScanned(rawBytes: ByteArray): PairingUiState = synchronized(lock) {
        val qr = try {
            PairQr.decode(rawBytes)
        } catch (_: Exception) {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.QR_INVALID).also { state = it }
        }
        if (qr.origin != origin) {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ORIGIN).also { state = it }
        }
        if (qr.peer.id == selfPeer.id) {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.QR_SELF_ID).also { state = it }
        }
        if (qr.peer.role != "sender") {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ROLE).also { state = it }
        }
        val retired = store.atomic { s -> "retired/${qr.peer.id}" in s }
        if (retired) {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.PEER_RETIRED).also { state = it }
        }

        val pairing = Pairing(PairQr(selfPeer, origin, selfLabel, qr.nonce), store, crypto)
        val inspected = try {
            pairing.inspect(rawBytes)
        } catch (_: Exception) {
            return@synchronized PairingUiState.Failed(ReceiverErrorCode.QR_INVALID).also { state = it }
        }
        val replyQr = PairQr(selfPeer, origin, selfLabel, inspected.nonce).encode()
        val selfFmt = FingerprintFormatter.format(selfPeer.fingerprint(crypto))
        val peerFmt = FingerprintFormatter.format(inspected.peer.fingerprint(crypto))
        PairingUiState.ComparingFingerprints(
            senderQr = inspected,
            receiverQrEncoded = replyQr,
            selfFp = selfFmt,
            peerFp = peerFmt
        ).also { state = it }
    }

    fun confirmMatch(api: DeviceApi): PairingUiState {
        val cmp = synchronized(lock) {
            val cur = state as? PairingUiState.ComparingFingerprints ?: return@confirmMatch state
            state = cur.copy(isConfirming = true, recoverableError = null)
            cur
        }

        val confirmation = cmp.pendingRelayConfirmation ?: try {
            val pairing = Pairing(PairQr(selfPeer, origin, selfLabel, cmp.senderQr.nonce), store, crypto)
            pairing.inspect(cmp.senderQr.encode())
            val (_, conf) = pairing.confirm(cmp.peerFp.hex)
            store.atomic { s -> s["label/${cmp.senderQr.peer.id}"] = cmp.senderQr.label }
            conf
        } catch (_: KeyMissingException) {
            return synchronized(lock) { PairingUiState.Failed(ReceiverErrorCode.KEY_MISSING).also { state = it } }
        } catch (_: KeyInvalidatedException) {
            return synchronized(lock) { PairingUiState.Failed(ReceiverErrorCode.KEY_INVALIDATED).also { state = it } }
        } catch (_: Exception) {
            return synchronized(lock) { PairingUiState.Failed(ReceiverErrorCode.QR_STALE_OR_MISMATCH).also { state = it } }
        }

        return try {
            api.confirm(cmp.senderQr.peer.id, confirmation)
            synchronized(lock) {
                PairingUiState.AwaitingRouteApproval(
                    senderId = cmp.senderQr.peer.id,
                    senderLabel = cmp.senderQr.label,
                    peerFp = cmp.peerFp
                ).also { state = it }
            }
        } catch (http: RelayHttpError) {
            val code = ReceiverErrorCode.fromHttpStatus(http.status)
            synchronized(lock) {
                val cur = state as? PairingUiState.ComparingFingerprints
                (cur?.copy(isConfirming = false, pendingRelayConfirmation = confirmation, recoverableError = code)
                    ?: PairingUiState.Failed(code)).also { state = it }
            }
        } catch (_: IOException) {
            synchronized(lock) {
                val cur = state as? PairingUiState.ComparingFingerprints
                (cur?.copy(
                    isConfirming = false,
                    pendingRelayConfirmation = confirmation,
                    recoverableError = ReceiverErrorCode.RELAY_NETWORK_IO
                ) ?: PairingUiState.Failed(ReceiverErrorCode.RELAY_NETWORK_IO)).also { state = it }
            }
        }
    }

    fun listPairedPeers(): List<PairedPeerInfo> {
        val pairs = store.atomic { s ->
            s.entries.filter { it.key.startsWith("pin/") }.mapNotNull { (k, v) ->
                val id = k.removePrefix("pin/")
                val parts = v.split(':')
                if (parts.size == 3 && parts[0] == "sender" && hexField(id, 16)) {
                    val peer = Peer(id, parts[0], parts[1], parts[2])
                    val label = s["label/$id"] ?: id.take(8)
                    val fmt = FingerprintFormatter.format(peer.fingerprint(crypto))
                    PairedPeerInfo(id, label, fmt.hex, fmt.words, fmt.digits)
                } else null
            }
        }
        return pairs.sortedBy { it.label.lowercase() }
    }

    fun unpair(senderId: String): Boolean {
        val ok = protocol.unpair(senderId)
        if (ok) {
            store.atomic { s ->
                s.remove("label/$senderId")
                s.remove("session-start/$senderId")
                s.remove("pending_win/$senderId")
            }
        }
        return ok
    }
}

data class PendingWindowSignal(
    val senderId: String,
    val clientMsgId: String,
    val blobHex: String,
    val expiresAtMs: Long,
    val isClose: Boolean
) {
    fun encode(): String = "$clientMsgId:$blobHex:$expiresAtMs:${if (isClose) 1 else 0}"

    fun toSignalRequest(): SignalRequest = SignalRequest(senderId, SignalKind.WINDOW, clientMsgId, blobHex)

    companion object {
        fun decode(senderId: String, packed: String): PendingWindowSignal? {
            val parts = packed.split(':')
            if (parts.size != 4) return null
            val cid = parts[0]
            val blob = parts[1]
            val exp = parts[2].toLongOrNull() ?: return null
            val close = parts[3] == "1"
            return PendingWindowSignal(senderId, cid, blob, exp, close)
        }
    }
}

data class PeerConsentView(
    val peer: PairedPeerInfo,
    val isOpen: Boolean,
    val activeGrantId: String?,
    val remainingMs: Long,
    val sessionRemainingMs: Long,
    val availableOpenDurationsMs: List<Long>,
    val availableExtendDurationsMs: List<Long>,
    val ackReceived: Boolean
)

data class ConsentUiSnapshot(
    val peers: List<PeerConsentView>,
    val isAnyWindowOpen: Boolean,
    val openCount: Int,
    val soonestExpiryMs: Long?,
    val isFailed: Boolean,
    val isRepairRequired: Boolean
)

/**
 * Pure R3 consent state machine backed directly by persisted [GrantLedger] entries in [store],
 * so process death preserves active window countdowns and 30-minute continuous session bounds.
 */
class ConsentStateModel(
    private val receiver: Peer,
    private val store: StateStore,
    private val clock: Clock,
    private val crypto: Crypto,
    private val protocol: Protocol
) {
    companion object {
        const val SESSION_CAP_MS = 30 * 60 * 1000L
        val ALLOWED_OPEN_DURATIONS_MS = listOf(5 * 60 * 1000L, 10 * 60 * 1000L, 15 * 60 * 1000L)
    }

    init {
        require(receiver.role == "receiver")
    }

    fun snapshot(nowWall: Long = clock.sample().wall): ConsentUiSnapshot {
        val (peers, grantsBySender, sessionStarts, ackGrants) = store.atomic { s ->
            val pList = s.entries.filter { it.key.startsWith("pin/") }.mapNotNull { (k, v) ->
                val id = k.removePrefix("pin/")
                val parts = v.split(':')
                if (parts.size == 3 && parts[0] == "sender" && hexField(id, 16)) {
                    val fmt = FingerprintFormatter.format(Peer(id, parts[0], parts[1], parts[2]).fingerprint(crypto))
                    PairedPeerInfo(id, s["label/$id"] ?: id.take(8), fmt.hex, fmt.words, fmt.digits)
                } else null
            }.sortedBy { it.label.lowercase() }

            val activeGrants = mutableMapOf<String, Grant>()
            val starts = mutableMapOf<String, Long>()
            val acks = mutableSetOf<String>()

            for ((k, v) in s) {
                when {
                    k.startsWith("grant/") -> {
                        val g = Grant.unpack(k.removePrefix("grant/"), v)
                        if (g.receiver == receiver.id && g.closed == null && nowWall < g.expires) {
                            val prev = activeGrants[g.sender]
                            if (prev == null || g.seq > prev.seq) activeGrants[g.sender] = g
                        }
                    }
                    k.startsWith("session-start/") -> {
                        v.toLongOrNull()?.let { starts[k.removePrefix("session-start/")] = it }
                    }
                    k.startsWith("ack/") -> {
                        // key format: ack/<sender>/<gid>/<seq>
                        val parts = k.split('/')
                        if (parts.size >= 4) acks.add("${parts[1]}/${parts[2]}")
                    }
                }
            }
            Quad(pList, activeGrants, starts, acks)
        }

        var openCount = 0
        var soonest: Long? = null
        val views = peers.map { p ->
            val g = grantsBySender[p.id]
            if (g != null) {
                openCount++
                val rem = maxOf(0L, g.expires - nowWall)
                val prevSoonest = soonest
                soonest = if (prevSoonest == null) g.expires else minOf(prevSoonest, g.expires)
                val sessionStart = sessionStarts[p.id]?.takeIf { it <= g.issued } ?: g.issued
                val sessionRem = maxOf(0L, (sessionStart + SESSION_CAP_MS) - nowWall)
                val extendDurations = ALLOWED_OPEN_DURATIONS_MS.filter { it <= sessionRem }
                PeerConsentView(
                    peer = p,
                    isOpen = true,
                    activeGrantId = g.id,
                    remainingMs = rem,
                    sessionRemainingMs = sessionRem,
                    availableOpenDurationsMs = emptyList(),
                    availableExtendDurationsMs = extendDurations,
                    ackReceived = "${p.id}/${g.id}" in ackGrants
                )
            } else {
                PeerConsentView(
                    peer = p,
                    isOpen = false,
                    activeGrantId = null,
                    remainingMs = 0L,
                    sessionRemainingMs = SESSION_CAP_MS,
                    availableOpenDurationsMs = ALLOWED_OPEN_DURATIONS_MS,
                    availableExtendDurationsMs = emptyList(),
                    ackReceived = false
                )
            }
        }
        return ConsentUiSnapshot(
            peers = views,
            isAnyWindowOpen = openCount > 0,
            openCount = openCount,
            soonestExpiryMs = soonest,
            isFailed = protocol.isFailed,
            isRepairRequired = protocol.isRepairRequired
        )
    }

    /**
     * Open or extend a consent window for [senderId] using an already biometric-authenticated [authedKeys].
     * Enforces 5/10/15-minute discrete options and the 30-minute continuous session cap across process restarts.
     */
    fun openOrExtendWithAuthenticatedKeys(
        senderId: String,
        durationMs: Long,
        authedKeys: KeyWrapper,
        api: DeviceApi?,
        random: SecureRandom = SecureRandom()
    ): Result<SignalRequest> {
        if (durationMs !in ALLOWED_OPEN_DURATIONS_MS) {
            return Result.failure(IllegalArgumentException("Duration must be 5, 10, or 15 minutes"))
        }
        val sample = clock.sample()
        if (!sample.automatic || sample.wall !in 0 until MAX_TIME) {
            return Result.failure(IllegalStateException("CLOCK_OR_AUTOMATIC_TIME"))
        }
        val now = sample.wall

        val snap = snapshot(now)
        val existing = snap.peers.find { it.peer.id == senderId }
            ?: return Result.failure(IllegalStateException("PEER_NOT_PINNED"))

        val sessionStart = if (existing.isOpen) {
            if (durationMs > existing.sessionRemainingMs) {
                return Result.failure(IllegalStateException("SESSION_CAP_REACHED"))
            }
            store.atomic { s -> s["session-start/$senderId"]?.toLongOrNull() ?: now }
        } else {
            store.atomic { s -> s["session-start/$senderId"] = now.toString() }
            now
        }

        val windows = ReceiverWindows(receiver, authedKeys, store, clock, crypto, { sessionStart }, random)
        val unauthedFallbackWindows = ReceiverWindows(receiver, NoOpUnavailableKeyWrapper, store, clock, crypto, { sessionStart }, random)

        val signal = try {
            windows.openOrExtend(senderId, durationMs)
        } catch (inv: KeyInvalidatedException) {
            // Roll back local uncommitted open so UI never shows an un-signed ghost window.
            runCatching { unauthedFallbackWindows.closeLocal(senderId) }
            protocol.noteRepairError()
            return Result.failure(inv)
        } catch (miss: KeyMissingException) {
            runCatching { unauthedFallbackWindows.closeLocal(senderId) }
            protocol.noteRepairError()
            return Result.failure(miss)
        } catch (auth: SigningAuthRequiredException) {
            runCatching { unauthedFallbackWindows.closeLocal(senderId) }
            return Result.failure(auth)
        } catch (t: Throwable) {
            runCatching { unauthedFallbackWindows.closeLocal(senderId) }
            return Result.failure(t)
        }

        val pending = PendingWindowSignal(senderId, signal.clientMsgId, signal.blobHex, now + durationMs, isClose = false)
        store.atomic { s -> s["pending_win/$senderId"] = pending.encode() }
        if (api != null) {
            try {
                api.send(signal)
                store.atomic { s -> s.remove("pending_win/$senderId") }
            } catch (http: RelayHttpError) {
                if (http.status in listOf(400, 401, 403, 404, 413)) {
                    store.atomic { s -> s.remove("pending_win/$senderId") }
                }
            } catch (_: IOException) {
                // Keep pending_win for retry by ForegroundService / WorkManager.
            }
        }
        return Result.success(signal)
    }

    /**
     * Close the consent window for [senderId]:
     * 1) Immediately close local GrantLedger without any Keystore key.
     * 2) Best-effort send a signed close envelope if [authedCloseKeys] is provided.
     */
    fun closeWindow(
        senderId: String,
        unauthedKeys: KeyWrapper,
        authedCloseKeys: KeyWrapper? = null,
        api: DeviceApi? = null,
        random: SecureRandom = SecureRandom()
    ): ReceiverErrorCode {
        val now = clock.sample().wall
        val localWindows = ReceiverWindows(receiver, unauthedKeys, store, clock, crypto, { null }, random)
        localWindows.closeLocal(senderId)
        store.atomic { s ->
            s.remove("session-start/$senderId")
            s.remove("pending_win/$senderId")
        }

        if (authedCloseKeys == null) return ReceiverErrorCode.NONE

        val signedWindows = ReceiverWindows(receiver, authedCloseKeys, store, clock, crypto, { now }, random)
        val signal = try {
            signedWindows.close(senderId)
        } catch (_: KeyInvalidatedException) {
            protocol.noteRepairError()
            return ReceiverErrorCode.KEY_INVALIDATED
        } catch (_: KeyMissingException) {
            protocol.noteRepairError()
            return ReceiverErrorCode.KEY_MISSING
        } catch (_: SigningAuthRequiredException) {
            return ReceiverErrorCode.AUTH_REQUIRED
        } catch (_: Throwable) {
            return ReceiverErrorCode.UNKNOWN_INTERNAL
        }

        val pending = PendingWindowSignal(senderId, signal.clientMsgId, signal.blobHex, now + 30 * 60_000L, isClose = true)
        store.atomic { s -> s["pending_win/close_$senderId"] = pending.encode() }
        if (api != null) {
            try {
                api.send(signal)
                store.atomic { s -> s.remove("pending_win/close_$senderId") }
            } catch (http: RelayHttpError) {
                if (http.status in listOf(400, 401, 403, 404, 413)) {
                    store.atomic { s -> s.remove("pending_win/close_$senderId") }
                }
                return ReceiverErrorCode.fromHttpStatus(http.status)
            } catch (_: IOException) {
                return ReceiverErrorCode.RELAY_NETWORK_IO
            }
        }
        return ReceiverErrorCode.NONE
    }

    fun hasPendingSignals(): Boolean = store.atomic { s ->
        s.keys.any { it.startsWith("pending_win/") }
    }

    fun flushPendingSignals(api: DeviceApi, nowWall: Long = clock.sample().wall): Int {
        val pendingKeys = store.atomic { s ->
            s.entries.filter { it.key.startsWith("pending_win/") }.mapNotNull { (k, v) ->
                val sid = k.removePrefix("pending_win/").removePrefix("close_")
                PendingWindowSignal.decode(sid, v)?.let { k to it }
            }
        }
        var sent = 0
        for ((key, req) in pendingKeys) {
            if (nowWall >= req.expiresAtMs) {
                store.atomic { s -> s.remove(key) }
                continue
            }
            try {
                api.send(req.toSignalRequest())
                store.atomic { s -> s.remove(key) }
                sent++
            } catch (http: RelayHttpError) {
                if (http.status in listOf(400, 401, 403, 404, 413)) {
                    store.atomic { s -> s.remove(key) }
                }
            } catch (_: IOException) {
                // Retry later.
            }
        }
        return sent
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private object NoOpUnavailableKeyWrapper : KeyWrapper {
        override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
            throw UnsupportedOperationException()
        }
        override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T {
            throw SigningAuthRequiredException("Unavailable")
        }
        override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T {
            throw SigningAuthRequiredException("Unavailable")
        }
    }
}

data class OtpDisplayItem(
    val messageId: String,
    val senderId: String,
    val senderLabel: String,
    val createdAtMs: Long,
    val addressText: String,
    val bodyText: String,
    val viewedAtElapsedMs: Long? = null,
    val expiresDisplayAtElapsedMs: Long? = null,
    val expiresAtWallMs: Long = Long.MAX_VALUE,
    val unviewedDeadlineElapsedMs: Long = Long.MAX_VALUE
)

data class OtpDisplayState(
    val item: OtpDisplayItem?,
    val remainingSeconds: Int
)

/**
 * In-memory one-shot PlaintextSink display model (R4 / FIX-2).
 * Never persists content, retains zero history after clear, clears unviewed messages at
 * min(message.expires_at, arrival + 10 min), and clears viewed messages 45 seconds after display starts.
 */
class OneShotOtpModel(
    private val senderLabelLookup: (String) -> String,
    private val elapsedMsProvider: () -> Long,
    private val wallMsProvider: () -> Long = { System.currentTimeMillis() },
    private val maxDisplayMs: Long = OTP_DISPLAY_TIMEOUT_MS,
    private val maxUnviewedMs: Long = UNVIEWED_MAX_LIFETIME_MS,
    private val onExpiredClear: () -> Unit = {}
) : PlaintextSink {
    companion object {
        const val OTP_DISPLAY_TIMEOUT_MS = 45_000L
        const val UNVIEWED_MAX_LIFETIME_MS = 10 * 60_000L
    }

    private val lock = Any()
    private var current: OtpDisplayItem? = null

    override fun accept(message: ReceivedMessage) {
        val body = strictText(message.body)
        val addr = strictText(message.address)
        val label = senderLabelLookup(message.senderId)
        val nowElapsed = elapsedMsProvider()
        val nowWall = wallMsProvider()
        val clearedImmediately = synchronized(lock) {
            current = OtpDisplayItem(
                messageId = message.messageId,
                senderId = message.senderId,
                senderLabel = label,
                createdAtMs = message.createdAtMs,
                addressText = addr,
                bodyText = body,
                viewedAtElapsedMs = null,
                expiresDisplayAtElapsedMs = null,
                expiresAtWallMs = message.expiresAtMs,
                unviewedDeadlineElapsedMs = nowElapsed + maxUnviewedMs
            )
            pruneLocked(nowElapsed, nowWall)
        }
        if (clearedImmediately) {
            onExpiredClear()
        }
    }

    fun hasPendingOrVisible(): Boolean {
        var cleared = false
        val present = synchronized(lock) {
            cleared = pruneLocked(elapsedMsProvider(), wallMsProvider())
            current != null
        }
        if (cleared) onExpiredClear()
        return present
    }

    fun pruneExpired(
        nowElapsedMs: Long = elapsedMsProvider(),
        nowWallMs: Long = wallMsProvider()
    ): Boolean {
        val cleared = synchronized(lock) { pruneLocked(nowElapsedMs, nowWallMs) }
        if (cleared) onExpiredClear()
        return cleared
    }

    fun unviewedRemainingMs(
        nowElapsedMs: Long = elapsedMsProvider(),
        nowWallMs: Long = wallMsProvider()
    ): Long? {
        var cleared = false
        val remaining = synchronized(lock) {
            cleared = pruneLocked(nowElapsedMs, nowWallMs)
            val cur = current
            if (cur == null || cur.viewedAtElapsedMs != null) {
                null
            } else {
                minOf(
                    maxOf(0L, cur.expiresAtWallMs - nowWallMs),
                    maxOf(0L, cur.unviewedDeadlineElapsedMs - nowElapsedMs)
                )
            }
        }
        if (cleared) onExpiredClear()
        return remaining
    }

    fun markViewed(
        nowElapsedMs: Long = elapsedMsProvider(),
        nowWallMs: Long = wallMsProvider()
    ): OtpDisplayState {
        var cleared = false
        val out = synchronized(lock) {
            cleared = pruneLocked(nowElapsedMs, nowWallMs)
            val cur = current
            if (cur != null && cur.viewedAtElapsedMs == null) {
                current = cur.copy(
                    viewedAtElapsedMs = nowElapsedMs,
                    expiresDisplayAtElapsedMs = nowElapsedMs + maxDisplayMs
                )
            }
            snapshotLocked(nowElapsedMs, nowWallMs)
        }
        if (cleared) onExpiredClear()
        return out
    }

    fun state(
        nowElapsedMs: Long = elapsedMsProvider(),
        nowWallMs: Long = wallMsProvider()
    ): OtpDisplayState {
        var cleared = false
        val out = synchronized(lock) {
            cleared = pruneLocked(nowElapsedMs, nowWallMs)
            snapshotLocked(nowElapsedMs, nowWallMs)
        }
        if (cleared) onExpiredClear()
        return out
    }

    fun clear() {
        synchronized(lock) {
            current = null
        }
    }

    private fun pruneLocked(nowElapsedMs: Long, nowWallMs: Long): Boolean {
        val cur = current ?: return false
        val expired = if (cur.viewedAtElapsedMs == null) {
            nowWallMs >= cur.expiresAtWallMs || nowElapsedMs >= cur.unviewedDeadlineElapsedMs
        } else {
            val dispExp = cur.expiresDisplayAtElapsedMs
            dispExp != null && nowElapsedMs >= dispExp
        }
        if (expired) {
            current = null
            return true
        }
        return false
    }

    private fun snapshotLocked(nowElapsedMs: Long, nowWallMs: Long): OtpDisplayState {
        val cur = current ?: return OtpDisplayState(null, 0)
        val remMs = if (cur.viewedAtElapsedMs == null) {
            minOf(
                maxOf(0L, cur.expiresAtWallMs - nowWallMs),
                maxOf(0L, cur.unviewedDeadlineElapsedMs - nowElapsedMs)
            )
        } else {
            val exp = cur.expiresDisplayAtElapsedMs ?: (nowElapsedMs + maxDisplayMs)
            maxOf(0L, exp - nowElapsedMs)
        }
        val remSec = ((remMs + 999L) / 1000L).toInt()
        return OtpDisplayState(cur, remSec)
    }
}

data class ReceiverStatusSnapshot(
    val enrolled: Boolean,
    val installationId: String?,
    val relayReachable: Boolean?,
    val credentialValid: Boolean,
    val keyBacking: String,
    val pushTokenRegistered: Boolean,
    val openWindowsCount: Int,
    val lastErrorCode: ReceiverErrorCode,
    val isFailed: Boolean,
    val isRepairRequired: Boolean,
    val fcmWakeCount: Int,
    val deliveredCount: Int = 0,
    val rejectedCount: Int = 0
)

/** Non-sensitive receiver health & security status tracker (R5). */
class ReceiverStatusTracker {
    private val lock = Any()
    private var enrolled = false
    private var installationId: String? = null
    private var relayReachable: Boolean? = null
    private var credentialValid = false
    private var keyBacking = "UNAVAILABLE"
    private var pushTokenRegistered = false
    private var lastErrorCode = ReceiverErrorCode.NONE
    private var fcmWakeCount = 0
    private var deliveredCount = 0
    private var rejectedCount = 0

    fun setEnrolled(id: String, backing: String) = synchronized(lock) {
        enrolled = true
        installationId = id
        credentialValid = true
        keyBacking = backing
    }

    fun setKeyBacking(backing: String) = synchronized(lock) {
        keyBacking = backing
    }

    fun setPushTokenRegistered(registered: Boolean) = synchronized(lock) {
        pushTokenRegistered = registered
    }

    fun recordRelayReachable(ok: Boolean, errorCode: ReceiverErrorCode? = null) = synchronized(lock) {
        relayReachable = ok
        if (ok) {
            credentialValid = true
            if (lastErrorCode in setOf(
                    ReceiverErrorCode.RELAY_NETWORK_IO,
                    ReceiverErrorCode.RELAY_HTTP_5XX,
                    ReceiverErrorCode.RELAY_HTTP_429
                )
            ) {
                lastErrorCode = ReceiverErrorCode.NONE
            }
        } else if (errorCode != null) {
            if (errorCode == ReceiverErrorCode.RELAY_HTTP_401) credentialValid = false
            lastErrorCode = errorCode
        }
    }

    fun recordError(code: ReceiverErrorCode) = synchronized(lock) {
        if (code == ReceiverErrorCode.RELAY_HTTP_401) credentialValid = false
        lastErrorCode = code
    }

    fun clearError() = synchronized(lock) {
        lastErrorCode = ReceiverErrorCode.NONE
    }

    fun incrementFcmWake(): Int = synchronized(lock) {
        ++fcmWakeCount
    }

    fun recordSyncCounts(delivered: Int, rejected: Int) = synchronized(lock) {
        deliveredCount += delivered
        rejectedCount += rejected
    }

    fun resetIdentity() = synchronized(lock) {
        enrolled = false
        installationId = null
        credentialValid = false
        keyBacking = "UNAVAILABLE"
        pushTokenRegistered = false
        lastErrorCode = ReceiverErrorCode.NONE
        fcmWakeCount = 0
        deliveredCount = 0
        rejectedCount = 0
    }

    fun snapshot(
        openWindowsCount: Int,
        isFailed: Boolean,
        isRepairRequired: Boolean
    ): ReceiverStatusSnapshot = synchronized(lock) {
        ReceiverStatusSnapshot(
            enrolled = enrolled,
            installationId = installationId,
            relayReachable = relayReachable,
            credentialValid = credentialValid,
            keyBacking = keyBacking,
            pushTokenRegistered = pushTokenRegistered,
            openWindowsCount = openWindowsCount,
            lastErrorCode = lastErrorCode,
            isFailed = isFailed,
            isRepairRequired = isRepairRequired,
            fcmWakeCount = fcmWakeCount,
            deliveredCount = deliveredCount,
            rejectedCount = rejectedCount
        )
    }
}
