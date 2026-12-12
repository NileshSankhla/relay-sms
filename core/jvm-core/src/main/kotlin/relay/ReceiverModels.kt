package relay

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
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
    val ackReceived: Boolean,
    val isAlwaysOn: Boolean = false
)

data class ConsentUiSnapshot(
    val peers: List<PeerConsentView>,
    val isAnyWindowOpen: Boolean,
    val openCount: Int,
    val soonestExpiryMs: Long?,
    val isFailed: Boolean,
    val isRepairRequired: Boolean,
    val isAlwaysOnActive: Boolean = peers.any { it.isAlwaysOn }
)

/**
 * Pure R3 consent state machine backed directly by persisted [GrantLedger] entries in [store],
 * supporting timed windows (5m, 15m, 1h, 24h) and continuous Always-On grants across process restarts.
 */
class ConsentStateModel(
    private val receiver: Peer,
    private val store: StateStore,
    private val clock: Clock,
    private val crypto: Crypto,
    private val protocol: Protocol
) {
    companion object {
        val ALLOWED_OPEN_DURATIONS_MS = listOf(
            5 * 60 * 1000L,
            15 * 60 * 1000L,
            60 * 60 * 1000L,
            24 * 60 * 60 * 1000L
        )
    }

    init {
        require(receiver.role == "receiver")
    }

    fun snapshot(nowWall: Long = clock.sample().wall): ConsentUiSnapshot {
        val (peers, latestGrantsBySender, ackGrants) = store.atomic { s ->
            val pList = s.entries.filter { it.key.startsWith("pin/") }.mapNotNull { (k, v) ->
                val id = k.removePrefix("pin/")
                val parts = v.split(':')
                if (parts.size == 3 && parts[0] == "sender" && hexField(id, 16)) {
                    val fmt = FingerprintFormatter.format(Peer(id, parts[0], parts[1], parts[2]).fingerprint(crypto))
                    PairedPeerInfo(id, s["label/$id"] ?: id.take(8), fmt.hex, fmt.words, fmt.digits)
                } else null
            }.sortedBy { it.label.lowercase() }

            val latestGrants = mutableMapOf<String, Grant>()
            val acks = mutableSetOf<String>()

            for ((k, v) in s) {
                when {
                    k.startsWith("grant/") -> {
                        val g = Grant.unpack(k.removePrefix("grant/"), v)
                        if (g.receiver == receiver.id) {
                            val prev = latestGrants[g.sender]
                            if (prev == null || g.seq > prev.seq) latestGrants[g.sender] = g
                        }
                    }
                    k.startsWith("ack/") -> {
                        // key format: ack/<sender>/<gid>/<seq>
                        val parts = k.split('/')
                        if (parts.size >= 4) acks.add("${parts[1]}/${parts[2]}")
                    }
                }
            }
            Triple(pList, latestGrants, acks)
        }

        var openCount = 0
        var soonest: Long? = null
        val views = peers.map { p ->
            val g = latestGrantsBySender[p.id]?.takeIf { it.closed == null && nowWall < it.expires }
            if (g != null) {
                openCount++
                val alwaysOn = g.isAlwaysOn
                val rem = if (alwaysOn) Long.MAX_VALUE else maxOf(0L, g.expires - nowWall)
                if (!alwaysOn) {
                    val prevSoonest = soonest
                    soonest = if (prevSoonest == null) g.expires else minOf(prevSoonest, g.expires)
                }
                PeerConsentView(
                    peer = p,
                    isOpen = true,
                    activeGrantId = g.id,
                    remainingMs = rem,
                    sessionRemainingMs = if (alwaysOn) Long.MAX_VALUE else MAX_TIMED_GRANT_MS,
                    availableOpenDurationsMs = emptyList(),
                    availableExtendDurationsMs = if (alwaysOn) emptyList() else ALLOWED_OPEN_DURATIONS_MS,
                    ackReceived = "${p.id}/${g.id}" in ackGrants,
                    isAlwaysOn = alwaysOn
                )
            } else {
                PeerConsentView(
                    peer = p,
                    isOpen = false,
                    activeGrantId = null,
                    remainingMs = 0L,
                    sessionRemainingMs = MAX_TIMED_GRANT_MS,
                    availableOpenDurationsMs = ALLOWED_OPEN_DURATIONS_MS,
                    availableExtendDurationsMs = emptyList(),
                    ackReceived = false,
                    isAlwaysOn = false
                )
            }
        }
        return ConsentUiSnapshot(
            peers = views,
            isAnyWindowOpen = openCount > 0,
            openCount = openCount,
            soonestExpiryMs = soonest,
            isFailed = protocol.isFailed,
            isRepairRequired = protocol.isRepairRequired,
            isAlwaysOnActive = views.any { it.isAlwaysOn }
        )
    }

    /**
     * Open or extend a timed consent window (5m, 15m, 1h, 24h) for [senderId]
     * using already biometric-authenticated [authedKeys].
     */
    fun openOrExtendWithAuthenticatedKeys(
        senderId: String,
        durationMs: Long,
        authedKeys: KeyWrapper,
        api: DeviceApi?,
        random: SecureRandom = SecureRandom()
    ): Result<SignalRequest> {
        if (durationMs !in ALLOWED_OPEN_DURATIONS_MS) {
            return Result.failure(IllegalArgumentException("Duration must be 5m, 15m, 1h, or 24h"))
        }
        return openGrantWithAuthenticatedKeys(
            senderId = senderId,
            pendingExpiryFromWall = { now -> now + minOf(durationMs, 30 * 60_000L) },
            authedKeys = authedKeys,
            api = api,
            random = random
        ) { windows -> windows.openOrExtend(senderId, durationMs) }
    }

    /**
     * Open a continuous Always-On (`type = 3`) grant for [senderId]
     * using already biometric-authenticated [authedKeys].
     */
    fun openAlwaysOnWithAuthenticatedKeys(
        senderId: String,
        authedKeys: KeyWrapper,
        api: DeviceApi?,
        random: SecureRandom = SecureRandom()
    ): Result<SignalRequest> = openGrantWithAuthenticatedKeys(
        senderId = senderId,
        pendingExpiryFromWall = { ALWAYS_ON_EXPIRY },
        authedKeys = authedKeys,
        api = api,
        random = random
    ) { windows -> windows.openAlwaysOn(senderId) }

    private fun openGrantWithAuthenticatedKeys(
        senderId: String,
        pendingExpiryFromWall: (Long) -> Long,
        authedKeys: KeyWrapper,
        api: DeviceApi?,
        random: SecureRandom,
        issueFn: (ReceiverWindows) -> SignalRequest
    ): Result<SignalRequest> {
        val sample = clock.sample()
        if (!sample.automatic || sample.wall !in 0 until MAX_TIME) {
            return Result.failure(IllegalStateException("CLOCK_OR_AUTOMATIC_TIME"))
        }
        val now = sample.wall

        val snap = snapshot(now)
        if (snap.peers.none { it.peer.id == senderId }) {
            return Result.failure(IllegalStateException("PEER_NOT_PINNED"))
        }

        val windows = ReceiverWindows(receiver, authedKeys, store, clock, crypto, { now }, random)
        val unauthedFallbackWindows = ReceiverWindows(receiver, NoOpUnavailableKeyWrapper, store, clock, crypto, { now }, random)

        val signal = try {
            issueFn(windows)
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

        val pending = PendingWindowSignal(senderId, signal.clientMsgId, signal.blobHex, pendingExpiryFromWall(now), isClose = false)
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

private val OTP_CANDIDATE_RE = Regex("(?<![0-9])([0-9]{4,8})(?![0-9])")
private val OTP_KEYWORD_RE = Regex("\\b(otp|code|pin|passcode|verification|verify|pass|token|secret|auth)\\b", RegexOption.IGNORE_CASE)
private val CURRENCY_PREFIX_RE = Regex("(?:\\$|€|£|₹|¥|\\brs\\.?|\\binr|\\busd|\\beur)\\s*$", RegexOption.IGNORE_CASE)

/** Extracts the most likely 4–8 digit verification code from an SMS body, ignoring phone numbers, dates, and currency amounts. */
fun extractOtpCode(body: String): String? {
    var bestCode: String? = null
    var bestScore = Int.MIN_VALUE
    var prevCandidateEnd = 0
    for (match in OTP_CANDIDATE_RE.findAll(body)) {
        val digits = match.groupValues[1]
        val start = match.range.first
        val end = match.range.last + 1
        val prev = if (start > 0) body[start - 1] else null
        val prev2 = if (start > 1) body[start - 2] else null
        val next = if (end < body.length) body[end] else null
        val next2 = if (end + 1 < body.length) body[end + 1] else null

        val isDateOrTimePart = ((prev == '-' || prev == '/' || prev == ':') && prev2?.isDigit() == true) ||
            ((next == '-' || next == '/' || next == ':') && next2?.isDigit() == true)
        val isDecimalPart = (prev == '.' && prev2?.isDigit() == true) || (next == '.' && next2?.isDigit() == true)
        val isPhonePrefix = prev == '+'
        val beforeCurrency = body.substring(maxOf(0, start - 8), start)
        val isCurrency = CURRENCY_PREFIX_RE.containsMatchIn(beforeCurrency)

        if (isDateOrTimePart || isDecimalPart || isPhonePrefix || isCurrency) {
            prevCandidateEnd = end
            continue
        }

        val beforeWin = body.substring(maxOf(prevCandidateEnd, start - 28), start).substringAfterLast('\n')
        val afterWin = body.substring(end, minOf(body.length, end + 28)).substringBefore('\n')
        var score = if (digits.length == 6) 20 else 10
        if (OTP_KEYWORD_RE.containsMatchIn(beforeWin)) score += 100
        if (OTP_KEYWORD_RE.containsMatchIn(afterWin)) score += 60
        if (score > bestScore) {
            bestScore = score
            bestCode = digits
        }
        prevCandidateEnd = end
    }
    return bestCode
}

data class RelayedMessageItem(
    val messageId: String,
    val senderId: String,
    val senderLabel: String,
    val createdAtMs: Long,
    val receivedAtMs: Long,
    val expiresAtMs: Long,
    val addressText: String,
    val bodyText: String,
    val extractedCode: String?
) {
    override fun toString(): String =
        "RelayedMessageItem(id=${messageId.take(8)}, sender=${senderId.take(8)}, receivedAtMs=$receivedAtMs, expiresAtMs=$expiresAtMs)"
}

/**
 * Multi-SMS Receiver PlaintextSink retaining up to [maxItems] messages for [itemTtlMs] (default 24h)
 * with deterministic JSON snapshot encoding/decoding for Keystore-encrypted persistence.
 */
class RelayedFeedModel(
    private val senderLabelLookup: (String) -> String,
    private val wallMsProvider: () -> Long,
    private val maxItems: Int = DEFAULT_MAX_ITEMS,
    private val itemTtlMs: Long = DEFAULT_ITEM_TTL_MS,
    private val onChanged: () -> Unit = {}
) : PlaintextSink {
    companion object {
        const val SNAPSHOT_VERSION = 1
        const val DEFAULT_MAX_ITEMS = 50
        const val DEFAULT_ITEM_TTL_MS = 24 * 60 * 60 * 1000L
    }

    init {
        require(maxItems in 1..500) { "maxItems must be in 1..500" }
        require(itemTtlMs > 0L) { "itemTtlMs must be positive" }
    }

    private val lock = Any()
    private val entries = mutableListOf<RelayedMessageItem>()

    override fun accept(message: ReceivedMessage) {
        val body = strictText(message.body)
        val addr = strictText(message.address)
        val label = senderLabelLookup(message.senderId)
        val nowWall = wallMsProvider()
        val item = RelayedMessageItem(
            messageId = message.messageId,
            senderId = message.senderId,
            senderLabel = label,
            createdAtMs = message.createdAtMs,
            receivedAtMs = nowWall,
            expiresAtMs = nowWall + itemTtlMs,
            addressText = addr,
            bodyText = body,
            extractedCode = extractOtpCode(body)
        )
        synchronized(lock) {
            pruneLocked(nowWall)
            entries.removeAll { it.messageId == item.messageId }
            entries.add(0, item)
            while (entries.size > maxItems) {
                entries.removeAt(entries.lastIndex)
            }
        }
        onChanged()
    }

    fun items(): List<RelayedMessageItem> = synchronized(lock) {
        pruneLocked(wallMsProvider())
        entries.toList()
    }

    fun pruneExpired(nowWallMs: Long = wallMsProvider()): Boolean {
        val changed = synchronized(lock) { pruneLocked(nowWallMs) }
        if (changed) onChanged()
        return changed
    }

    fun clearSender(senderId: String) {
        val changed = synchronized(lock) {
            val pruned = pruneLocked(wallMsProvider())
            val removed = entries.removeAll { it.senderId == senderId }
            pruned || removed
        }
        if (changed) onChanged()
    }

    fun clearAll() {
        val hadItems = synchronized(lock) {
            val nonEmpty = entries.isNotEmpty()
            entries.clear()
            nonEmpty
        }
        if (hadItems) onChanged()
    }

    fun encodeSnapshot(): String {
        val snapshotItems = synchronized(lock) {
            pruneLocked(wallMsProvider())
            entries.toList()
        }
        val sw = StringWriter()
        JsonWriter(sw).use { w ->
            w.beginObject()
            w.name("v").value(SNAPSHOT_VERSION)
            w.name("items").beginArray()
            for (item in snapshotItems) {
                w.beginObject()
                w.name("messageId").value(item.messageId)
                w.name("senderId").value(item.senderId)
                w.name("senderLabel").value(item.senderLabel)
                w.name("createdAtMs").value(item.createdAtMs)
                w.name("receivedAtMs").value(item.receivedAtMs)
                w.name("expiresAtMs").value(item.expiresAtMs)
                w.name("addressText").value(item.addressText)
                w.name("bodyText").value(item.bodyText)
                w.name("extractedCode")
                if (item.extractedCode != null) w.value(item.extractedCode) else w.nullValue()
                w.endObject()
            }
            w.endArray()
            w.endObject()
        }
        return sw.toString()
    }

    fun restoreSnapshot(encoded: String) {
        val parsed = parseSnapshot(encoded)
        val nowWall = wallMsProvider()
        synchronized(lock) {
            entries.clear()
            val seenIds = HashSet<String>(parsed.size)
            for (item in parsed) {
                if (nowWall >= item.expiresAtMs) continue
                if (!seenIds.add(item.messageId)) continue
                entries.add(item)
                if (entries.size >= maxItems) break
            }
        }
        onChanged()
    }

    private fun pruneLocked(nowWall: Long): Boolean {
        return entries.removeAll { nowWall >= it.expiresAtMs }
    }

    private fun parseSnapshot(encoded: String): List<RelayedMessageItem> {
        return try {
            JsonReader(StringReader(encoded)).use { r ->
                r.strictness = Strictness.STRICT
                var version: Int? = null
                var items: List<RelayedMessageItem>? = null
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "v" -> {
                            require(version == null && r.peek() == JsonToken.NUMBER)
                            version = r.nextInt()
                        }
                        "items" -> {
                            require(items == null && r.peek() == JsonToken.BEGIN_ARRAY)
                            val list = mutableListOf<RelayedMessageItem>()
                            r.beginArray()
                            while (r.hasNext()) {
                                list.add(readSnapshotItem(r))
                            }
                            r.endArray()
                            items = list
                        }
                        else -> throw IllegalArgumentException("Unexpected feed snapshot field")
                    }
                }
                r.endObject()
                require(r.peek() == JsonToken.END_DOCUMENT && version == SNAPSHOT_VERSION && items != null)
                items!!
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid relayed feed snapshot")
        }
    }

    private fun readSnapshotItem(r: JsonReader): RelayedMessageItem {
        var messageId: String? = null
        var senderId: String? = null
        var senderLabel: String? = null
        var createdAtMs: Long? = null
        var receivedAtMs: Long? = null
        var expiresAtMs: Long? = null
        var addressText: String? = null
        var bodyText: String? = null
        var extractedCode: String? = null
        var sawCode = false

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "messageId" -> { require(messageId == null && r.peek() == JsonToken.STRING); messageId = r.nextString() }
                "senderId" -> { require(senderId == null && r.peek() == JsonToken.STRING); senderId = r.nextString() }
                "senderLabel" -> { require(senderLabel == null && r.peek() == JsonToken.STRING); senderLabel = r.nextString() }
                "createdAtMs" -> { require(createdAtMs == null && r.peek() == JsonToken.NUMBER); createdAtMs = r.nextLong() }
                "receivedAtMs" -> { require(receivedAtMs == null && r.peek() == JsonToken.NUMBER); receivedAtMs = r.nextLong() }
                "expiresAtMs" -> { require(expiresAtMs == null && r.peek() == JsonToken.NUMBER); expiresAtMs = r.nextLong() }
                "addressText" -> { require(addressText == null && r.peek() == JsonToken.STRING); addressText = r.nextString() }
                "bodyText" -> { require(bodyText == null && r.peek() == JsonToken.STRING); bodyText = r.nextString() }
                "extractedCode" -> {
                    require(!sawCode)
                    sawCode = true
                    if (r.peek() == JsonToken.NULL) {
                        r.nextNull()
                        extractedCode = null
                    } else {
                        require(r.peek() == JsonToken.STRING)
                        extractedCode = r.nextString()
                    }
                }
                else -> throw IllegalArgumentException("Unexpected item field")
            }
        }
        r.endObject()

        val mid = requireNotNull(messageId).also { require(hexField(it, 16)) }
        val sid = requireNotNull(senderId).also { require(hexField(it, 16)) }
        val lbl = requireNotNull(senderLabel)
        val created = requireNotNull(createdAtMs).also { require(it in 0 until MAX_TIME) }
        val received = requireNotNull(receivedAtMs).also { require(it in 0 until MAX_TIME) }
        val expires = requireNotNull(expiresAtMs).also { require(it in received until MAX_TIME) }
        val addr = requireNotNull(addressText)
        val body = requireNotNull(bodyText)
        require(extractedCode == null || (extractedCode.length in 4..8 && extractedCode.all { it in '0'..'9' }))
        return RelayedMessageItem(mid, sid, lbl, created, received, expires, addr, body, extractedCode)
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
