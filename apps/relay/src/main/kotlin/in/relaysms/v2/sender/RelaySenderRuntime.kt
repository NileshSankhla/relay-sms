package `in`.relaysms.v2.sender

import android.content.Context
import android.provider.Settings
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.crypto.AndroidCredentialStore
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.DeviceCredentialMetadata
import `in`.relaysms.v2.crypto.WrappedKeyRole
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.platform.AndroidSmsRoleObserver
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import relay.ALWAYS_ON_EXPIRY
import relay.Confirmation
import relay.Crypto
import relay.DeviceApi
import relay.FlushResult
import relay.ForwardingGatePolicy
import relay.ForwardingPauseReason
import relay.HttpsControlApi
import relay.KeyMissingException
import relay.MailList
import relay.MailMetadata
import relay.MessageBuilder
import relay.OUTBOX_CAP_PER_RECEIVER
import relay.Outbox
import relay.PairedPeerInfo
import relay.Protocol
import relay.ReceiverErrorCode
import relay.ReceiverStatusTracker
import relay.RelayHttpError
import relay.SafeHookRunner
import relay.SenderPairingModel
import relay.SenderStatusSnapshot
import relay.Signal
import relay.SignalRequest
import relay.generateIdentity

enum class SenderPhase {
    UNENROLLED,
    READY,
    KEY_MISSING,
    ROLLBACK_OR_CORRUPT
}

data class SenderSyncSummary(
    val windowsAccepted: Int,
    val controlsApplied: Int,
    val outboxSent: Int,
    val outboxDeferred: Int,
    val outboxPurged: Int,
    val outboxPermanentFailed: Int,
    val protocolFailed: Boolean,
    val errorCode: ReceiverErrorCode
)

data class SenderPeerGrantView(
    val peer: PairedPeerInfo,
    val isActive: Boolean,
    val isAlwaysOn: Boolean,
    val expiresAtMs: Long?,
    val queuedCount: Int,
    val droppedCount: Long,
    val permanentFailures: Long
)

/**
 * Coordinates Sender enrollment, non-biometric Keystore wrapping (background SMS capture while locked),
 * state rollback detection, bounded 7,000 ms cold-sync SMS hook capture, outbox flush, Always-On & Timed
 * grant inspection, and bilateral QR pairing.
 */
class RelaySenderRuntime(
    context: Context,
    private val defaultRelayUrl: String = "",
    private val storeName: String = DEFAULT_STORE_NAME,
    private val credDirName: String = DEFAULT_CRED_DIR,
    private val credAliasName: String = DEFAULT_CRED_ALIAS,
    private val keyDirName: String = DEFAULT_KEY_DIR,
    private val keyAliasPrefix: String = DEFAULT_KEY_ALIAS,
    private val configDirName: String = DEFAULT_CONFIG_DIR,
    private val crypto: Crypto = AndroidCrypto,
    private val apiFactory: (URI, () -> ByteArray) -> DeviceApi = { uri, cred -> HttpsControlApi(uri, cred) }
) {
    private val appContext: Context = context.applicationContext ?: context
    private val lifecycleLock = Any()
    private val syncLock = Any()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()
    private val syncExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val flushExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val settings = RelayForwardingSettings(appContext)
    private val credentialStore = AndroidCredentialStore(appContext, credDirName, credAliasName)
    private val keyWrapper = AndroidKeystoreKeyWrapper(appContext, keyDirName, keyAliasPrefix)
    private val instanceConfigStore = AndroidInstanceConfigStore(appContext, configDirName)
    private val roleObserver = AndroidSmsRoleObserver(appContext)
    private val clock = AndroidClock(appContext, roleObserver)
    val statusTracker = ReceiverStatusTracker()

    private var stateStore: AndroidStateStore? = null
    private var meta: DeviceCredentialMetadata? = null
    private var protocol: Protocol? = null
    private var builder: MessageBuilder? = null
    private var outbox: Outbox? = null
    private var pairingModel: SenderPairingModel? = null

    @Volatile
    private var phase: SenderPhase = SenderPhase.UNENROLLED

    init {
        initializeFromDisk()
    }

    fun addChangeListener(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    fun notifyChanged() {
        for (l in changeListeners) {
            runCatching { l() }
        }
    }

    fun settings(): RelayForwardingSettings = settings

    fun phase(): SenderPhase = synchronized(lifecycleLock) { phase }

    fun currentInstanceConfig(): relay.InstanceConfig? = instanceConfigStore.loadOrNull()

    fun saveInstanceConfig(config: relay.InstanceConfig) {
        instanceConfigStore.save(config)
        instanceConfigStore.ensureFirebaseInitialized(appContext, config)
        notifyChanged()
    }

    fun ensureFirebaseInitialized(): Boolean =
        instanceConfigStore.ensureFirebaseInitialized(appContext)

    fun currentMetadata(): DeviceCredentialMetadata? = synchronized(lifecycleLock) { meta }

    fun currentMountUrl(): String = synchronized(lifecycleLock) {
        meta?.origin ?: instanceConfigStore.loadOrNull()?.relayUrl ?: defaultRelayUrl
    }

    fun isSmsRoleHeld(): Boolean = roleObserver.isSmsRoleHeld()

    fun isAutomaticTimeEnabled(): Boolean = try {
        Settings.Global.getInt(appContext.contentResolver, Settings.Global.AUTO_TIME, 0) == 1
    } catch (_: Throwable) {
        false
    }

    fun pairingModel(): SenderPairingModel? = synchronized(lifecycleLock) { pairingModel }

    fun pairedReceivers(): List<PairedPeerInfo> = synchronized(lifecycleLock) {
        runCatching { pairingModel?.listPairedReceivers().orEmpty() }.getOrDefault(emptyList())
    }

    fun reloadHealthCheck(): SenderPhase {
        var changed = false
        val current = synchronized(lifecycleLock) {
            if (phase != SenderPhase.READY) return@synchronized phase
            if (protocol?.isRepairRequired == true) {
                phase = SenderPhase.KEY_MISSING
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                changed = true
                return@synchronized phase
            }
            if (stateStore?.isFailed == true || protocol?.isFailed == true) {
                phase = SenderPhase.ROLLBACK_OR_CORRUPT
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                changed = true
            }
            phase
        }
        if (changed) notifyChanged()
        return current
    }

    private fun initializeFromDisk() {
        synchronized(lifecycleLock) {
            instanceConfigStore.ensureFirebaseInitialized(appContext)
            val hasCred = credentialStore.hasCredentialFile()
            val hasState = AndroidStateStore.hasAnyStateFiles(appContext, storeName)
            if (!hasCred && !hasState) {
                meta = null
                stateStore = null
                protocol = null
                builder = null
                outbox = null
                pairingModel = null
                phase = SenderPhase.UNENROLLED
                return
            }
            if (!hasCred && hasState) {
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = SenderPhase.ROLLBACK_OR_CORRUPT
                return
            }
            val loadedMeta = try {
                credentialStore.loadMetadata()
            } catch (_: KeyMissingException) {
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = SenderPhase.KEY_MISSING
                return
            } catch (_: Exception) {
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = SenderPhase.ROLLBACK_OR_CORRUPT
                return
            }
            meta = loadedMeta

            val store = try {
                AndroidStateStore(appContext, storeName, initialize = false)
            } catch (_: KeyMissingException) {
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = SenderPhase.KEY_MISSING
                return
            } catch (_: Exception) {
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = SenderPhase.ROLLBACK_OR_CORRUPT
                return
            }

            stateStore = store
            val proto = try {
                Protocol(loadedMeta.selfPeer, keyWrapper, store, clock, crypto)
            } catch (_: KeyMissingException) {
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = SenderPhase.KEY_MISSING
                return
            } catch (_: Exception) {
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = SenderPhase.ROLLBACK_OR_CORRUPT
                return
            }

            val b = MessageBuilder(loadedMeta.selfPeer, keyWrapper, store, proto, clock, crypto)
            val ob = Outbox(loadedMeta.selfPeer, b, store, proto)
            val originForQr = ReceiverRuntime.qrOriginFrom(ReceiverRuntime.apiMountUri(loadedMeta.origin))
            val pm = SenderPairingModel(loadedMeta.selfPeer, originForQr, loadedMeta.label, store, crypto, proto)

            protocol = proto
            builder = b
            outbox = ob
            pairingModel = pm

            val signMeta = keyWrapper.metadataFor(loadedMeta.deviceId, WrappedKeyRole.SIGNING)
            val boxMeta = keyWrapper.metadataFor(loadedMeta.deviceId, WrappedKeyRole.BOX)
            if (signMeta == null || boxMeta == null) {
                proto.noteRepairError()
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = SenderPhase.KEY_MISSING
                return
            }

            statusTracker.setEnrolled(loadedMeta.deviceId, signMeta.backing.name)
            statusTracker.setPushTokenRegistered(loadedMeta.pushTokenRegistered)
            phase = SenderPhase.READY
        }
    }

    fun enroll(
        inviteHex: String,
        label: String,
        relayUrlInput: String = currentMountUrl(),
        pushToken: String? = null
    ): Result<DeviceCredentialMetadata> {
        val cleanInvite = inviteHex.trim().lowercase()
        val cleanLabel = label.trim()
        if (!cleanInvite.matches(Regex("[0-9a-f]{64}"))) {
            statusTracker.recordError(ReceiverErrorCode.INVITE_INVALID_FORMAT)
            return Result.failure(IllegalArgumentException(ReceiverErrorCode.INVITE_INVALID_FORMAT.name))
        }
        val cp = cleanLabel.codePointCount(0, cleanLabel.length)
        if (cp !in 1..32 || cleanLabel.codePoints().anyMatch { Character.isISOControl(it) || it in 0xd800..0xdfff }) {
            return Result.failure(IllegalArgumentException("Invalid device label"))
        }
        val mountUri = try {
            ReceiverRuntime.apiMountUri(relayUrlInput)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        val qrOrig = ReceiverRuntime.qrOriginFrom(mountUri)

        val rawCred = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val credHashHex = MessageDigest.getInstance("SHA-256").digest(rawCred).joinToString("") { "%02x".format(it) }

        val deviceId = try {
            apiFactory(mountUri) { ByteArray(32) }.enroll(cleanInvite, credHashHex)
        } catch (http: RelayHttpError) {
            rawCred.fill(0)
            val code = ReceiverErrorCode.fromHttpStatus(http.status)
            statusTracker.recordRelayReachable(false, code)
            return Result.failure(http)
        } catch (io: IOException) {
            rawCred.fill(0)
            statusTracker.recordRelayReachable(false, ReceiverErrorCode.RELAY_NETWORK_IO)
            return Result.failure(io)
        } catch (t: Throwable) {
            rawCred.fill(0)
            statusTracker.recordError(ReceiverErrorCode.UNKNOWN_INTERNAL)
            return Result.failure(t)
        }
        statusTracker.recordRelayReachable(true)

        val enrolledResult: Result<DeviceCredentialMetadata> = synchronized(lifecycleLock) {
            try {
                val peer = generateIdentity(deviceId, "sender", keyWrapper, crypto)
                val credMeta = DeviceCredentialMetadata(
                    deviceId = peer.id,
                    role = peer.role,
                    label = cleanLabel,
                    origin = mountUri.toString(),
                    selfPeer = peer,
                    pushTokenRegistered = false,
                    lastErrorName = ReceiverErrorCode.NONE.name
                )
                credentialStore.saveInitial(credMeta, rawCred)
                rawCred.fill(0)
                val store = AndroidStateStore(appContext, storeName, initialize = true)
                val proto = Protocol(peer, keyWrapper, store, clock, crypto)
                val b = MessageBuilder(peer, keyWrapper, store, proto, clock, crypto)
                val ob = Outbox(peer, b, store, proto)
                val pm = SenderPairingModel(peer, qrOrig, cleanLabel, store, crypto, proto)

                this.meta = credMeta
                this.stateStore = store
                this.protocol = proto
                this.builder = b
                this.outbox = ob
                this.pairingModel = pm

                val signMeta = keyWrapper.metadataFor(peer.id, WrappedKeyRole.SIGNING)
                statusTracker.setEnrolled(peer.id, signMeta?.backing?.name ?: store.stateKeyBacking?.name ?: "UNAVAILABLE")
                statusTracker.setPushTokenRegistered(false)
                phase = SenderPhase.READY
                Result.success(credMeta)
            } catch (t: Throwable) {
                rawCred.fill(0)
                runCatching { keyWrapper.deleteIdentityForReset(deviceId) }
                statusTracker.recordError(ReceiverErrorCode.UNKNOWN_INTERNAL)
                Result.failure(t)
            }
        }

        if (enrolledResult.isFailure) {
            return enrolledResult
        }

        if (!pushToken.isNullOrBlank()) {
            registerPushToken(pushToken)
        }
        notifyChanged()
        return Result.success(currentMetadata() ?: enrolledResult.getOrThrow())
    }

    /** Explicitly wipes local sender keys and state ONLY when the owner confirms reset/re-pair. */
    fun resetForRePair() {
        synchronized(lifecycleLock) {
            val prevId = meta?.deviceId
            if (prevId != null) {
                runCatching { keyWrapper.deleteIdentityForReset(prevId) }
            }
            meta = null
            stateStore = null
            protocol = null
            builder = null
            outbox = null
            pairingModel = null
            statusTracker.resetIdentity()
            settings.clearAll()
            AndroidCredentialStore.deleteAllForReset(appContext, credDirName, credAliasName)
            AndroidStateStore.deleteAllForReset(appContext, storeName)
            phase = SenderPhase.UNENROLLED
        }
        notifyChanged()
    }

    fun registerPushToken(token: String): Boolean {
        if (token.isBlank()) return false
        val expectedMeta = synchronized(lifecycleLock) { meta } ?: return false
        val api = observedApi() ?: return false
        return try {
            api.pushToken(token)
            synchronized(lifecycleLock) {
                if (meta?.deviceId != expectedMeta.deviceId || !credentialStore.hasCredentialFile()) {
                    return false
                }
                meta = credentialStore.updateStatus(pushTokenRegistered = true, lastErrorName = ReceiverErrorCode.NONE.name)
                statusTracker.setPushTokenRegistered(true)
            }
            notifyChanged()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun startPairing(): relay.SenderPairingUiState? {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return null
        return pm.startPairing().also { notifyChanged() }
    }

    fun beginScanReplyQr(): relay.SenderPairingUiState? {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return null
        return pm.beginScanReply().also { notifyChanged() }
    }

    fun cancelScanReplyQr(): relay.SenderPairingUiState? {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return null
        return pm.cancelScanReply().also { notifyChanged() }
    }

    fun onReceiverQrScanned(rawBytes: ByteArray): relay.SenderPairingUiState? {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return null
        return pm.onReceiverQrScanned(rawBytes).also { notifyChanged() }
    }

    fun resetPairing() {
        synchronized(lifecycleLock) { pairingModel?.reset() }
        notifyChanged()
    }

    fun confirmPairingMatch(): relay.SenderPairingUiState? {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return null
        val api = observedApi() ?: return null
        return pm.confirmMatch(api).also { notifyChanged() }
    }

    fun unpair(receiverId: String): Boolean {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return false
        val ok = pm.unpair(receiverId)
        if (ok) {
            settings.setReceiverForwardingEnabled(receiverId, true)
            if (pairedReceivers().size <= 1) {
                settings.clearDisabledReceivers()
            }
        }
        reloadHealthCheck()
        notifyChanged()
        return ok
    }

    fun checkHealthNow(): Boolean {
        val api = observedApi()
        val ok = if (api != null) {
            try {
                api.checkHealth()
            } catch (_: Exception) {
                false
            }
        } else {
            val uri = try {
                ReceiverRuntime.apiMountUri(currentMountUrl())
            } catch (_: Exception) {
                return false
            }
            try {
                HttpsControlApi(uri) { ByteArray(32) }.checkHealth().also {
                    statusTracker.recordRelayReachable(it)
                }
            } catch (_: Exception) {
                statusTracker.recordRelayReachable(false, ReceiverErrorCode.RELAY_NETWORK_IO)
                false
            }
        }
        notifyChanged()
        return ok
    }

    /**
     * SMS hook invoked strictly after local Telephony insertion & notification.
     * Uses persisted Always-On or Timed grants immediately from `Protocol` when cached;
     * if no grant is cached locally, performs a bounded 7,000 ms cold-sync inside `goAsync()`,
     * seals into `Outbox`, enqueues `RelaySenderFlushWorker.enqueueExpedited`, and sends immediately.
     */
    fun onIncomingSmsPersisted(
        address: String,
        body: String,
        subscriptionId: Int,
        timestampMs: Long
    ): Boolean {
        val snap = settings.snapshot()
        val gate = ForwardingGatePolicy.evaluate(
            forwardingEnabled = snap.forwardingEnabled,
            enabledWatermarkMs = snap.enabledWatermarkMs,
            simScopeSubId = snap.simScopeSubId,
            subscriptionId = subscriptionId,
            receivedAtMs = timestampMs
        )
        if (!gate.eligible) return false

        settings.incrementHookAttempt()
        return SafeHookRunner.run(onFailure = { settings.incrementHookFailure() }) {
            val currentPhase = reloadHealthCheck()
            if (currentPhase != SenderPhase.READY) return@run false
            val proto = synchronized(lifecycleLock) { protocol } ?: return@run false
            val ob = synchronized(lifecycleLock) { outbox } ?: return@run false
            val peers = pairedReceivers()
            if (peers.isEmpty() || !roleObserver.isSmsRoleHeld()) return@run false
            if (peers.size == 1) {
                if (settings.disabledReceivers().isNotEmpty()) {
                    settings.clearDisabledReceivers()
                }
            } else if (peers.none { settings.isReceiverForwardingEnabled(it.id) }) {
                return@run false
            }

            fun readyEnabledIds(): List<String> = resolveEligibleReadyReceivers(
                totalPairedCount = peers.size,
                readyIds = peers.filter { proto.ready(it.id) }.map { it.id },
                disabledReceivers = settings.disabledReceivers()
            )

            var readyIds = readyEnabledIds()
            if (readyIds.isEmpty()) {
                runCatching {
                    CompletableFuture.supplyAsync({ syncControlsAndWindowsOnly() }, syncExecutor)
                        .get(COLD_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                if (reloadHealthCheck() != SenderPhase.READY) return@run false
                readyIds = readyEnabledIds()
            }
            if (readyIds.isEmpty()) return@run false

            var queuedAny = false
            for (receiverId in readyIds) {
                val res = ob.capture(receiverId = receiverId, address = address, body = body)
                if (res.accepted) {
                    queuedAny = true
                }
            }
            if (queuedAny) {
                settings.recordLastForwarded(System.currentTimeMillis())
                RelaySenderFlushWorker.enqueueExpedited(appContext)
                flushExecutor.execute { runCatching { syncAndFlushNow(syncControlsFirst = false) } }
                notifyChanged()
            }
            queuedAny
        }
    }

    fun syncControlsAndWindowsOnly(): SenderSyncSummary =
        syncAndFlushNow(syncControlsFirst = true, flushOutbox = false)

    fun syncAndFlushNow(
        syncControlsFirst: Boolean = true,
        flushOutbox: Boolean = true
    ): SenderSyncSummary = synchronized(syncLock) {
        val currentPhase = reloadHealthCheck()
        if (currentPhase != SenderPhase.READY) {
            val base = statusTracker.snapshot(0, true, currentPhase == SenderPhase.KEY_MISSING)
            return@synchronized SenderSyncSummary(
                0, 0, 0, 0, 0, 0,
                protocolFailed = true,
                errorCode = base.lastErrorCode
            )
        }
        val proto = synchronized(lifecycleLock) { protocol }
            ?: return@synchronized SenderSyncSummary(0, 0, 0, 0, 0, 0, true, ReceiverErrorCode.UNKNOWN_INTERNAL)
        val ob = synchronized(lifecycleLock) { outbox }
            ?: return@synchronized SenderSyncSummary(0, 0, 0, 0, 0, 0, true, ReceiverErrorCode.UNKNOWN_INTERNAL)
        val api = observedApi()
            ?: return@synchronized SenderSyncSummary(0, 0, 0, 0, 0, 0, true, ReceiverErrorCode.KEY_MISSING)

        var controlsApplied = 0
        var windowsAccepted = 0
        if (syncControlsFirst && !proto.isFailed) {
            try {
                val listing = api.list()
                for (batch in listing.controls.chunked(50)) {
                    val applied = batch.filter { proto.control(it) }.map { it.id }
                    if (proto.isFailed) break
                    if (applied.isNotEmpty()) {
                        api.acknowledge(applied)
                        controlsApplied += applied.size
                    }
                }
                if (!proto.isFailed) {
                    for (metaItem in listing.blobs) {
                        if (proto.isFailed) break
                        if (metaItem.kind != "window") continue
                        val fetched = try {
                            api.fetch(metaItem)
                        } catch (http: RelayHttpError) {
                            if (http.status == 404) continue
                            continue
                        } catch (_: IOException) {
                            continue
                        }
                        val blobBytes = try {
                            hexToBytes(fetched.blobHex)
                        } catch (_: IllegalArgumentException) {
                            runCatching { api.ack(metaItem.id) }
                            continue
                        }
                        val verificationResult = proto.verify("window", blobBytes)
                        if (verificationResult == "accept") {
                            windowsAccepted++
                            proto.readinessSignal(metaItem.from)?.let { ackReq ->
                                runCatching { api.send(ackReq) }
                            }
                        }
                        if (verificationResult != "storage_or_key") {
                            runCatching { api.ack(metaItem.id) }
                        }
                    }
                }
            } catch (http: RelayHttpError) {
                statusTracker.recordRelayReachable(false, ReceiverErrorCode.fromHttpStatus(http.status))
            } catch (_: IOException) {
                statusTracker.recordRelayReachable(false, ReceiverErrorCode.RELAY_NETWORK_IO)
            }
        }

        val flushRes = if (flushOutbox && !proto.isFailed) {
            ob.flush(api)
        } else {
            FlushResult(0, 0, 0, proto.isFailed)
        }
        reloadHealthCheck()
        notifyChanged()
        val snap = statusTracker.snapshot(0, proto.isFailed, proto.isRepairRequired)
        SenderSyncSummary(
            windowsAccepted = windowsAccepted,
            controlsApplied = controlsApplied,
            outboxSent = flushRes.sent,
            outboxDeferred = flushRes.deferred,
            outboxPurged = flushRes.purged,
            outboxPermanentFailed = flushRes.permanentFailed,
            protocolFailed = proto.isFailed,
            errorCode = snap.lastErrorCode
        )
    }

    /** Returns live grant mode (`Always On`, timed `expiresAtMs`, or inactive) and outbox stats per paired receiver. */
    fun peerGrantViews(): List<SenderPeerGrantView> = synchronized(lifecycleLock) {
        val peers = runCatching { pairingModel?.listPairedReceivers().orEmpty() }.getOrDefault(emptyList())
        val proto = protocol
        val ob = outbox
        val store = stateStore
        if (proto == null || ob == null || store == null || phase != SenderPhase.READY || store.isFailed) {
            return@synchronized peers.map { p ->
                SenderPeerGrantView(p, isActive = false, isAlwaysOn = false, expiresAtMs = null, 0, 0L, 0L)
            }
        }
        val persistedGrants = runCatching {
            store.atomic { s ->
                peers.associate { p ->
                    val encoded = s["active-grant/${p.id}"]
                    val parts = encoded?.split(':')
                    if (parts != null && parts.size == 8) {
                        val expiry = parts[5].toLongOrNull()
                        val alwaysOn = parts[6] == "1" || expiry == ALWAYS_ON_EXPIRY
                        p.id to (alwaysOn to expiry)
                    } else {
                        p.id to (false to null)
                    }
                }
            }
        }.getOrDefault(emptyMap())

        peers.map { p ->
            val active = runCatching { proto.ready(p.id) }.getOrDefault(false)
            val (alwaysOnFlag, expiry) = persistedGrants[p.id] ?: (false to null)
            val st = runCatching { ob.status(p.id) }.getOrNull()
            SenderPeerGrantView(
                peer = p,
                isActive = active,
                isAlwaysOn = active && alwaysOnFlag,
                expiresAtMs = if (active && !alwaysOnFlag) expiry else null,
                queuedCount = st?.queued ?: 0,
                droppedCount = st?.dropped ?: 0L,
                permanentFailures = st?.permanentFailures ?: 0L
            )
        }
    }

    fun statusSnapshot(): SenderStatusSnapshot = synchronized(lifecycleLock) {
        val settingsSnap = settings.snapshot()
        val peers = runCatching { pairingModel?.listPairedReceivers().orEmpty() }.getOrDefault(emptyList())
        val smsRole = isSmsRoleHeld()
        val autoTime = isAutomaticTimeEnabled()
        val proto = protocol
        val ob = outbox
        var activeWindows = 0
        var queued = 0
        var dropped = 0L
        var permFailed = 0L
        if (proto != null && ob != null && phase == SenderPhase.READY) {
            for (p in peers) {
                if (runCatching { proto.ready(p.id) }.getOrDefault(false)) {
                    activeWindows++
                }
                val st = runCatching { ob.status(p.id) }.getOrNull()
                if (st != null) {
                    queued += st.queued
                    dropped += st.dropped
                    permFailed += st.permanentFailures
                }
            }
        }
        val base = statusTracker.snapshot(
            openWindowsCount = activeWindows,
            isFailed = proto?.isFailed ?: (phase == SenderPhase.ROLLBACK_OR_CORRUPT),
            isRepairRequired = (proto?.isRepairRequired == true) || phase == SenderPhase.KEY_MISSING
        )
        val pause = computePauseReason(
            base = base,
            smsRoleHeld = smsRole,
            autoTime = autoTime,
            forwardingEnabled = settingsSnap.forwardingEnabled,
            pairedCount = peers.size,
            queuedMaxed = queued >= OUTBOX_CAP_PER_RECEIVER && activeWindows > 0,
            activeWindows = activeWindows
        )
        SenderStatusSnapshot(
            enrolled = base.enrolled,
            installationId = base.installationId,
            relayReachable = base.relayReachable,
            credentialValid = base.credentialValid,
            keyBacking = base.keyBacking,
            pushTokenRegistered = base.pushTokenRegistered,
            smsRoleHeld = smsRole,
            automaticTimeEnabled = autoTime,
            forwardingEnabled = settingsSnap.forwardingEnabled,
            simScopeSubId = settingsSnap.simScopeSubId,
            enabledWatermarkMs = settingsSnap.enabledWatermarkMs,
            lastForwardedAtMs = settingsSnap.lastForwardedAtMs,
            pairedReceiversCount = peers.size,
            activeWindowsCount = activeWindows,
            queuedCount = queued,
            droppedCount = dropped,
            permanentFailureCount = permFailed,
            hookFailureCount = settingsSnap.hookFailureCount,
            pauseReason = pause,
            lastErrorCode = base.lastErrorCode,
            isFailed = base.isFailed,
            isRepairRequired = base.isRepairRequired
        )
    }

    private fun computePauseReason(
        base: relay.ReceiverStatusSnapshot,
        smsRoleHeld: Boolean,
        autoTime: Boolean,
        forwardingEnabled: Boolean,
        pairedCount: Int,
        queuedMaxed: Boolean,
        activeWindows: Int
    ): ForwardingPauseReason = when {
        phase == SenderPhase.KEY_MISSING || base.isRepairRequired -> ForwardingPauseReason.KEY_MISSING_REPAIR
        phase == SenderPhase.ROLLBACK_OR_CORRUPT || base.isFailed -> ForwardingPauseReason.STATE_CORRUPT_OR_ROLLBACK
        !base.enrolled -> ForwardingPauseReason.NOT_ENROLLED
        !smsRoleHeld -> ForwardingPauseReason.SMS_ROLE_LOST
        !autoTime -> ForwardingPauseReason.AUTOMATIC_TIME_OFF
        base.lastErrorCode == ReceiverErrorCode.CLOCK_JUMP -> ForwardingPauseReason.CLOCK_JUMP_DETECTED
        !forwardingEnabled -> ForwardingPauseReason.DISABLED_BY_OWNER
        pairedCount == 0 -> ForwardingPauseReason.NO_PAIRED_RECEIVER
        queuedMaxed -> ForwardingPauseReason.OUTBOX_CAP_REACHED
        base.lastErrorCode == ReceiverErrorCode.RELAY_HTTP_401 ||
            base.lastErrorCode == ReceiverErrorCode.RELAY_HTTP_403 -> ForwardingPauseReason.RELAY_AUTH_ERROR
        base.relayReachable == false -> ForwardingPauseReason.RELAY_UNREACHABLE
        activeWindows == 0 -> ForwardingPauseReason.NO_ACTIVE_WINDOW
        else -> ForwardingPauseReason.NONE
    }

    private fun observedApi(): DeviceApi? {
        val m = synchronized(lifecycleLock) { meta } ?: return null
        val mount = try {
            ReceiverRuntime.apiMountUri(m.origin)
        } catch (_: Exception) {
            return null
        }
        val delegate = apiFactory(mount) { credentialStore.unwrapRawCredential() }
        return ObservedDeviceApi(delegate, statusTracker) {
            synchronized(lifecycleLock) {
                protocol?.noteRepairError()
                phase = SenderPhase.KEY_MISSING
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
            }
            notifyChanged()
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private class ObservedDeviceApi(
        private val delegate: DeviceApi,
        private val status: ReceiverStatusTracker,
        private val onCredentialKeyMissing: () -> Unit
    ) : DeviceApi {
        private inline fun <T> track(block: () -> T): T = try {
            val out = block()
            status.recordRelayReachable(true)
            out
        } catch (miss: KeyMissingException) {
            onCredentialKeyMissing()
            throw miss
        } catch (http: RelayHttpError) {
            status.recordRelayReachable(false, ReceiverErrorCode.fromHttpStatus(http.status))
            throw http
        } catch (io: IOException) {
            status.recordRelayReachable(false, ReceiverErrorCode.RELAY_NETWORK_IO)
            throw io
        }

        override fun enroll(invite: String, credentialHash: String): String =
            track { delegate.enroll(invite, credentialHash) }

        override fun pushToken(token: String) = track { delegate.pushToken(token) }

        override fun confirm(peerId: String, confirmation: Confirmation) =
            track { delegate.confirm(peerId, confirmation) }

        override fun list(): MailList = track { delegate.list() }

        override fun fetch(metadata: MailMetadata): Signal = track { delegate.fetch(metadata) }

        override fun ack(id: String) = track { delegate.ack(id) }

        override fun acknowledge(ids: List<String>) = track { delegate.acknowledge(ids) }

        override fun send(signal: SignalRequest) = track { delegate.send(signal) }

        override fun checkHealth(): Boolean = track { delegate.checkHealth() }
    }

    companion object {
        const val COLD_SYNC_TIMEOUT_MS = 7_000L
        const val DEFAULT_STORE_NAME = "relay_sender_state"
        const val DEFAULT_CRED_DIR = "relay_sender_cred"
        const val DEFAULT_CRED_ALIAS = "relaysms.v2.sender.cred.aes"
        const val DEFAULT_KEY_DIR = "relay_sender_keywrap"
        const val DEFAULT_KEY_ALIAS = "relaysms.v2.sender.wrap"
        const val DEFAULT_CONFIG_DIR = AndroidInstanceConfigStore.DEFAULT_DIR_NAME

        @Volatile
        private var instance: RelaySenderRuntime? = null

        fun getInstance(context: Context, defaultRelayUrl: String = ""): RelaySenderRuntime =
            instance ?: synchronized(this) {
                instance ?: RelaySenderRuntime(context.applicationContext, defaultRelayUrl).also { instance = it }
            }

        fun initializeApp(context: Context) {
            if (!AndroidRoleStore(context).mode().includesSender()) return
            val rt = getInstance(context)
            rt.ensureFirebaseInitialized()
            RelaySenderFlushWorker.ensurePeriodicMaintenance(context.applicationContext)
            if (rt.phase() == SenderPhase.READY && rt.settings().isForwardingEnabled()) {
                RelaySenderFlushWorker.enqueueExpedited(context.applicationContext)
            }
        }
    }
}
