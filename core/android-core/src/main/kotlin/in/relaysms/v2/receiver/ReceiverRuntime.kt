package `in`.relaysms.v2.receiver

import android.content.Context
import android.hardware.biometrics.BiometricManager
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.crypto.AndroidCredentialStore
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.DeviceCredentialMetadata
import `in`.relaysms.v2.crypto.WrappedKeyRole
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.platform.SmsRoleObserver
import `in`.relaysms.v2.storage.AndroidStateStore
import `in`.relaysms.v2.storage.RelayedFeedStore
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import relay.Confirmation
import relay.ConsentStateModel
import relay.ConsentUiSnapshot
import relay.Crypto
import relay.DeviceApi
import relay.HttpsControlApi
import relay.KeyInvalidatedException
import relay.KeyMissingException
import relay.KeyWrapper
import relay.MailList
import relay.MailMetadata
import relay.PairedPeerInfo
import relay.PairingStateModel
import relay.Protocol
import relay.ReceiverErrorCode
import relay.ReceiverPipeline
import relay.ReceiverStatusSnapshot
import relay.ReceiverStatusTracker
import relay.ReceiverSyncResult
import relay.RelayHttpError
import relay.RelayedFeedModel
import relay.RelayedMessageItem
import relay.Signal
import relay.SignalRequest
import relay.PlaintextSink

enum class RuntimePhase {
    UNENROLLED,
    BIOMETRIC_BLOCKED,
    READY,
    KEY_INVALIDATED,
    KEY_MISSING,
    ROLLBACK_OR_CORRUPT
}

data class SyncOutcome(
    val syncResult: ReceiverSyncResult,
    val deliveredOtp: Boolean,
    val openWindowsCount: Int,
    val errorCode: ReceiverErrorCode
)

fun shouldClearReceiverFeedOnSync(openCount: Int, feedItemCount: Int): Boolean =
    openCount <= 0 && feedItemCount > 0

class PendingEnrollment internal constructor(
    val deviceId: String,
    val label: String,
    val mountOrigin: String,
    val qrOrigin: String,
    val signingInstall: AndroidKeystoreKeyWrapper.PendingSigningInstall,
    internal val rawCredential: ByteArray
)

/**
 * Coordinates Receiver enrollment, Keystore Option B authentication, state rollback checks,
 * mailbox sync, timed and Always-On consent window tracking, and Keystore-encrypted multi-SMS
 * feed persistence on Android.
 * Holds no SMS permissions or sender logic.
 */
class ReceiverRuntime(
    context: Context,
    private val defaultRelayUrl: String = "",
    private val storeName: String = DEFAULT_STORE_NAME,
    private val credDirName: String = DEFAULT_CRED_DIR,
    private val credAliasName: String = DEFAULT_CRED_ALIAS,
    private val keyDirName: String = DEFAULT_KEY_DIR,
    private val keyAliasPrefix: String = DEFAULT_KEY_ALIAS,
    private val configDirName: String = AndroidInstanceConfigStore.DEFAULT_DIR_NAME,
    private val crypto: Crypto = AndroidCrypto,
    private val biometricReadyCheck: (Context) -> Boolean = Companion::isStrongBiometricReady,
    private val apiFactory: (URI, () -> ByteArray) -> DeviceApi = { uri, cred -> HttpsControlApi(uri, cred) },
    private val feedDirName: String = DEFAULT_FEED_DIR,
    private val feedAliasName: String = DEFAULT_FEED_ALIAS
) {
    private val appContext: Context = context.applicationContext ?: context
    private val lifecycleLock = Any()
    private val syncLock = Any()
    private val feedPersistLock = Any()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var onCodeClearedListener: (() -> Unit)? = null

    private val credentialStore = AndroidCredentialStore(appContext, credDirName, credAliasName)
    private val keyWrapper = AndroidKeystoreKeyWrapper(appContext, keyDirName, keyAliasPrefix)
    private val instanceConfigStore = AndroidInstanceConfigStore(appContext, configDirName)
    private val feedStore = RelayedFeedStore(appContext, feedDirName, feedAliasName)
    private val clock = AndroidClock(appContext, SmsRoleObserver { true })
    val statusTracker = ReceiverStatusTracker()

    private var stateStore: AndroidStateStore? = null
    private var meta: DeviceCredentialMetadata? = null
    private var protocol: Protocol? = null
    private var pairingModel: PairingStateModel? = null
    private var consentModel: ConsentStateModel? = null

    private val suppressOnChangedPersist = ThreadLocal.withInitial { false }
    private val suppressOnChangedNotify = ThreadLocal.withInitial { false }
    private var closeAllEpoch: Long = 0L
    private val senderCloseEpochs = HashMap<String, Long>()

    @Volatile
    private var feedModel: RelayedFeedModel = createFeedModel(null)

    @Volatile
    private var phase: RuntimePhase = RuntimePhase.UNENROLLED

    init {
        initializeFromDisk()
    }

    fun addChangeListener(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    fun setOnCodeClearedListener(listener: () -> Unit) {
        onCodeClearedListener = listener
    }

    fun notifyChanged() {
        for (l in changeListeners) {
            runCatching { l() }
        }
    }

    fun phase(): RuntimePhase = synchronized(lifecycleLock) { phase }

    fun currentMetadata(): DeviceCredentialMetadata? = synchronized(lifecycleLock) { meta }

    fun currentOriginForQr(): String? = synchronized(lifecycleLock) {
        meta?.origin?.let { qrOriginFrom(apiMountUri(it)) }
    }

    fun currentInstanceConfig(): relay.InstanceConfig? = instanceConfigStore.loadOrNull()

    fun saveInstanceConfig(config: relay.InstanceConfig) {
        instanceConfigStore.save(config)
        instanceConfigStore.ensureFirebaseInitialized(appContext, config)
        notifyChanged()
    }

    fun ensureFirebaseInitialized(): Boolean =
        instanceConfigStore.ensureFirebaseInitialized(appContext)

    fun currentMountUrl(): String = synchronized(lifecycleLock) {
        meta?.origin ?: instanceConfigStore.loadOrNull()?.relayUrl ?: defaultRelayUrl
    }

    fun feedModel(): RelayedFeedModel = feedModel

    fun currentFeed(): List<RelayedMessageItem> = feedModel.items()

    fun clearFeed() {
        mutateAndPersistFeed { it.clearAll() }
        notifyChanged()
    }

    fun clearFeedIfNoOpenWindows(): Boolean {
        val snap = consentSnapshot()
        if (snap.isFailed || snap.isAnyWindowOpen) return false
        if (feedModel.items().isEmpty()) return false
        val cleared = mutateAndPersistFeed(bumpCloseAllEpoch = true) { it.clearAll() }
        if (!cleared) {
            invokeCodeCleared()
        }
        notifyChanged()
        return true
    }

    fun statusSnapshot(): ReceiverStatusSnapshot = synchronized(lifecycleLock) {
        val openCount = consentModel?.let { cm ->
            runCatching { cm.snapshot(clock.sample().wall).openCount }.getOrDefault(0)
        } ?: 0
        statusTracker.snapshot(
            openWindowsCount = openCount,
            isFailed = protocol?.isFailed ?: (phase == RuntimePhase.ROLLBACK_OR_CORRUPT),
            isRepairRequired = (protocol?.isRepairRequired == true) ||
                phase == RuntimePhase.KEY_INVALIDATED ||
                phase == RuntimePhase.KEY_MISSING
        )
    }

    fun consentSnapshot(): ConsentUiSnapshot {
        val cm = synchronized(lifecycleLock) { consentModel }
            ?: return ConsentUiSnapshot(
                peers = emptyList(),
                isAnyWindowOpen = false,
                openCount = 0,
                soonestExpiryMs = null,
                isFailed = protocol?.isFailed ?: (phase == RuntimePhase.ROLLBACK_OR_CORRUPT),
                isRepairRequired = phase == RuntimePhase.KEY_INVALIDATED || phase == RuntimePhase.KEY_MISSING
            )
        return runCatching {
            val wall = clock.sample().wall
            cm.snapshot(wall)
        }.getOrElse {
            ConsentUiSnapshot(
                peers = emptyList(),
                isAnyWindowOpen = false,
                openCount = 0,
                soonestExpiryMs = null,
                isFailed = true,
                isRepairRequired = phase == RuntimePhase.KEY_INVALIDATED || phase == RuntimePhase.KEY_MISSING
            )
        }
    }

    fun pairingUiModel(): PairingStateModel? = synchronized(lifecycleLock) { pairingModel }

    fun pairedPeers(): List<PairedPeerInfo> = synchronized(lifecycleLock) {
        runCatching { pairingModel?.listPairedPeers().orEmpty() }.getOrDefault(emptyList())
    }

    fun reloadHealthCheck(): RuntimePhase {
        val resultPhase = synchronized(lifecycleLock) {
            if (phase != RuntimePhase.READY && phase != RuntimePhase.BIOMETRIC_BLOCKED) {
                return@synchronized phase
            }
            val m = meta ?: return@synchronized phase
            if (stateStore?.isFailed == true || (protocol?.isFailed == true && protocol?.isRepairRequired != true)) {
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                notifyChanged()
                return@synchronized phase
            }
            when (keyWrapper.checkReceiverSigningKeyHealth(m.selfPeer)) {
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.INVALIDATED -> {
                    protocol?.noteRepairError()
                    phase = RuntimePhase.KEY_INVALIDATED
                    statusTracker.recordError(ReceiverErrorCode.KEY_INVALIDATED)
                    notifyChanged()
                }
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.MISSING -> {
                    protocol?.noteRepairError()
                    phase = RuntimePhase.KEY_MISSING
                    statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                    notifyChanged()
                }
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.HEALTHY,
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.AUTH_REQUIRED_OR_LOCKED -> Unit
            }
            phase
        }
        if (resultPhase == RuntimePhase.READY) {
            feedModel.pruneExpired()
        }
        return resultPhase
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
                pairingModel = null
                consentModel = null
                synchronized(feedPersistLock) {
                    feedModel = createFeedModel(null)
                    runCatching { feedStore.clear() }
                }
                phase = if (biometricReadyCheck(appContext)) {
                    RuntimePhase.UNENROLLED
                } else {
                    statusTracker.recordError(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
                    RuntimePhase.BIOMETRIC_BLOCKED
                }
                return
            }

            if (!hasCred && hasState) {
                // Credential file missing while state exists: fail closed cleanly without silent wipe.
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                return
            }

            val loadedMeta = try {
                credentialStore.loadMetadata()
            } catch (_: KeyMissingException) {
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = RuntimePhase.KEY_MISSING
                return
            } catch (_: Exception) {
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                return
            }

            meta = loadedMeta
            val store = try {
                AndroidStateStore(appContext, storeName, initialize = false)
            } catch (_: KeyMissingException) {
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                phase = RuntimePhase.KEY_MISSING
                return
            } catch (_: Exception) {
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                return
            }

            stateStore = store
            val proto = try {
                Protocol(loadedMeta.selfPeer, keyWrapper, store, clock, crypto)
            } catch (_: Exception) {
                synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                return
            }
            protocol = proto

            val signMeta = keyWrapper.metadataFor(loadedMeta.deviceId, WrappedKeyRole.SIGNING)
            statusTracker.setEnrolled(
                loadedMeta.deviceId,
                signMeta?.backing?.name ?: store.stateKeyBacking?.name ?: "UNAVAILABLE"
            )
            statusTracker.setPushTokenRegistered(loadedMeta.pushTokenRegistered)

            val originForQr = qrOriginFrom(apiMountUri(loadedMeta.origin))
            pairingModel = PairingStateModel(loadedMeta.selfPeer, originForQr, loadedMeta.label, store, crypto, proto)
            consentModel = ConsentStateModel(loadedMeta.selfPeer, store, clock, crypto, proto)

            when (keyWrapper.checkReceiverSigningKeyHealth(loadedMeta.selfPeer)) {
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.INVALIDATED -> {
                    synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                    proto.noteRepairError()
                    statusTracker.recordError(ReceiverErrorCode.KEY_INVALIDATED)
                    phase = RuntimePhase.KEY_INVALIDATED
                }
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.MISSING -> {
                    synchronized(feedPersistLock) { feedModel = createFeedModel(null) }
                    proto.noteRepairError()
                    statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                    phase = RuntimePhase.KEY_MISSING
                }
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.HEALTHY,
                AndroidKeystoreKeyWrapper.ReceiverKeyHealth.AUTH_REQUIRED_OR_LOCKED -> {
                    val model = createFeedModel(store)
                    synchronized(feedPersistLock) {
                        feedModel = model
                        restorePersistedFeedLocked(model)
                    }
                    if (!biometricReadyCheck(appContext)) {
                        statusTracker.recordError(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
                        phase = RuntimePhase.BIOMETRIC_BLOCKED
                    } else {
                        phase = RuntimePhase.READY
                    }
                }
            }
        }
    }

    /**
     * Step 1 of R1 enrollment: checks BIOMETRIC_STRONG, validates invite & label,
     * generates 32-byte device entropy, enrolls over HTTPS, and creates the Keystore
     * signing wrapping key + Cipher for BiometricPrompt.CryptoObject.
     */
    fun beginEnrollment(
        inviteHex: String,
        label: String,
        relayUrlInput: String = currentMountUrl()
    ): Result<PendingEnrollment> {
        if (!biometricReadyCheck(appContext)) {
            statusTracker.recordError(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
            return Result.failure(IllegalStateException(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE.name))
        }
        val cleanInvite = inviteHex.trim().lowercase()
        val cleanLabel = label.trim()
        if (!cleanInvite.matches(Regex("[0-9a-f]{64}"))) {
            statusTracker.recordError(ReceiverErrorCode.INVITE_INVALID_FORMAT)
            return Result.failure(IllegalArgumentException(ReceiverErrorCode.INVITE_INVALID_FORMAT.name))
        }
        val cp = cleanLabel.codePointCount(0, cleanLabel.length)
        if (cp !in 1..32 || cleanLabel.codePoints().anyMatch { Character.isISOControl(it) || it in 0xd800..0xdfff }) {
            return Result.failure(IllegalArgumentException("Invalid label"))
        }

        val mountUri = try {
            apiMountUri(relayUrlInput)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        val qrOrig = qrOriginFrom(mountUri)

        val rawCred = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val credHashHex = MessageDigest.getInstance("SHA-256").digest(rawCred).joinToString("") { "%02x".format(it) }

        val deviceId = try {
            val api = apiFactory(mountUri) { ByteArray(32) }
            api.enroll(cleanInvite, credHashHex)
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

        return try {
            val pendingInstall = keyWrapper.prepareReceiverSigningInstall(deviceId)
            Result.success(
                PendingEnrollment(
                    deviceId = deviceId,
                    label = cleanLabel,
                    mountOrigin = mountUri.toString(),
                    qrOrigin = qrOrig,
                    signingInstall = pendingInstall,
                    rawCredential = rawCred
                )
            )
        } catch (t: Throwable) {
            rawCred.fill(0)
            statusTracker.recordError(ReceiverErrorCode.UNKNOWN_INTERNAL)
            Result.failure(t)
        }
    }

    fun abortEnrollment(pending: PendingEnrollment) {
        pending.rawCredential.fill(0)
        keyWrapper.abortReceiverSigningInstall(pending.signingInstall)
    }

    /**
     * Step 2 of R1 enrollment after BiometricPrompt confirms the strong biometric CryptoObject:
     * generates/wraps identity keys, wraps credential under Keystore, initializes StateStore, and
     * optionally registers FCM push token.
     */
    fun completeEnrollment(
        pending: PendingEnrollment,
        authenticatedCipher: Cipher,
        pushToken: String? = null
    ): Result<DeviceCredentialMetadata> {
        val enrolledResult: Result<DeviceCredentialMetadata> = synchronized(lifecycleLock) {
            try {
                val peer = keyWrapper.generateReceiverIdentityWithCipher(
                    id = pending.deviceId,
                    crypto = crypto,
                    pending = pending.signingInstall,
                    authenticatedCipher = authenticatedCipher
                )
                val credMeta = DeviceCredentialMetadata(
                    deviceId = peer.id,
                    role = peer.role,
                    label = pending.label,
                    origin = pending.mountOrigin,
                    selfPeer = peer,
                    pushTokenRegistered = false,
                    lastErrorName = ReceiverErrorCode.NONE.name
                )
                credentialStore.saveInitial(credMeta, pending.rawCredential)
                pending.rawCredential.fill(0)
                val store = AndroidStateStore(appContext, storeName, initialize = true)
                val proto = Protocol(peer, keyWrapper, store, clock, crypto)

                this.meta = credMeta
                this.stateStore = store
                this.protocol = proto
                this.pairingModel = PairingStateModel(peer, pending.qrOrigin, pending.label, store, crypto, proto)
                this.consentModel = ConsentStateModel(peer, store, clock, crypto, proto)
                synchronized(feedPersistLock) {
                    closeAllEpoch++
                    senderCloseEpochs.clear()
                    this.feedModel = createFeedModel(store)
                    runCatching { feedStore.clear() }
                }

                statusTracker.setEnrolled(peer.id, pending.signingInstall.backing.name)
                statusTracker.setPushTokenRegistered(false)
                phase = RuntimePhase.READY
                Result.success(credMeta)
            } catch (t: Throwable) {
                pending.rawCredential.fill(0)
                runCatching { keyWrapper.abortReceiverSigningInstall(pending.signingInstall) }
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

    /** Registers or updates the device's FCM wake token outside `lifecycleLock`. */
    fun registerPushToken(token: String): Boolean {
        if (token.isBlank()) return false
        val expectedMeta = synchronized(lifecycleLock) { meta } ?: return false
        val api = observedApiFor(expectedMeta)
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

    fun prepareSigningCipher(): Cipher {
        val m = synchronized(lifecycleLock) { meta }
            ?: throw KeyMissingException("Receiver not enrolled")
        return try {
            keyWrapper.prepareSigningCipher(m.selfPeer)
        } catch (inv: KeyInvalidatedException) {
            synchronized(lifecycleLock) {
                protocol?.noteRepairError()
                phase = RuntimePhase.KEY_INVALIDATED
                statusTracker.recordError(ReceiverErrorCode.KEY_INVALIDATED)
            }
            notifyChanged()
            throw inv
        } catch (miss: KeyMissingException) {
            synchronized(lifecycleLock) {
                protocol?.noteRepairError()
                phase = RuntimePhase.KEY_MISSING
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
            }
            notifyChanged()
            throw miss
        }
    }

    fun openOrExtendWindow(
        senderId: String,
        durationMs: Long,
        authenticatedCipher: Cipher
    ): Result<SignalRequest> = executeAuthenticatedWindowAction(authenticatedCipher) { cm, authedKeys, api ->
        cm.openOrExtendWithAuthenticatedKeys(
            senderId = senderId,
            durationMs = durationMs,
            authedKeys = authedKeys,
            api = api
        )
    }

    fun openAlwaysOn(
        senderId: String,
        authenticatedCipher: Cipher
    ): Result<SignalRequest> = executeAuthenticatedWindowAction(authenticatedCipher) { cm, authedKeys, api ->
        cm.openAlwaysOnWithAuthenticatedKeys(
            senderId = senderId,
            authedKeys = authedKeys,
            api = api
        )
    }

    private fun executeAuthenticatedWindowAction(
        authenticatedCipher: Cipher,
        action: (ConsentStateModel, KeyWrapper, DeviceApi?) -> Result<SignalRequest>
    ): Result<SignalRequest> {
        val (m, cm) = synchronized(lifecycleLock) {
            if (phase != RuntimePhase.READY) {
                return Result.failure(IllegalStateException("Receiver not ready: $phase"))
            }
            meta to consentModel
        }
        if (m == null || cm == null) {
            return Result.failure(IllegalStateException("Not enrolled"))
        }
        val authedWrapper = try {
            keyWrapper.singleUseSigningWrapper(m.selfPeer, authenticatedCipher)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        val res = action(cm, authedWrapper, observedApi())
        res.onFailure { err ->
            when (err) {
                is KeyInvalidatedException -> {
                    synchronized(lifecycleLock) {
                        phase = RuntimePhase.KEY_INVALIDATED
                        statusTracker.recordError(ReceiverErrorCode.KEY_INVALIDATED)
                    }
                }
                is KeyMissingException -> {
                    synchronized(lifecycleLock) {
                        phase = RuntimePhase.KEY_MISSING
                        statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
                    }
                }
            }
        }
        notifyChanged()
        return res
    }

    /** Immediate local grant closure (no Keystore key or biometric required); clears relayed items for [senderId]. */
    fun closeWindowLocally(senderId: String) {
        val cm = synchronized(lifecycleLock) { consentModel } ?: return
        runCatching { cm.closeWindow(senderId, keyWrapper, authedCloseKeys = null, api = null) }
        mutateAndPersistFeed(bumpSenderCloseEpoch = senderId) { it.clearSender(senderId) }
        notifyChanged()
    }

    /** Emergency local closure of all open grants even when signing key is invalidated; wipes feed memory & disk store. */
    fun closeAllWindowsLocally() {
        val cm = synchronized(lifecycleLock) { consentModel }
        if (cm != null) {
            val snap = consentSnapshot()
            for (peer in snap.peers) {
                if (peer.isOpen) {
                    runCatching { cm.closeWindow(peer.peer.id, keyWrapper, authedCloseKeys = null, api = null) }
                }
            }
        }
        mutateAndPersistFeed(bumpCloseAllEpoch = true) { it.clearAll() }
        notifyChanged()
    }

    /** Sends best-effort signed close using an authenticated signing cipher after local closure. */
    fun sendSignedClose(senderId: String, authenticatedCipher: Cipher): ReceiverErrorCode {
        val (m, cm) = synchronized(lifecycleLock) { meta to consentModel }
        if (m == null || cm == null) return ReceiverErrorCode.KEY_MISSING
        val wrapper = keyWrapper.singleUseSigningWrapper(m.selfPeer, authenticatedCipher)
        val code = cm.closeWindow(
            senderId = senderId,
            unauthedKeys = keyWrapper,
            authedCloseKeys = wrapper,
            api = observedApi()
        )
        if (code == ReceiverErrorCode.KEY_INVALIDATED) {
            synchronized(lifecycleLock) {
                phase = RuntimePhase.KEY_INVALIDATED
                statusTracker.recordError(ReceiverErrorCode.KEY_INVALIDATED)
            }
        } else if (code != ReceiverErrorCode.NONE) {
            statusTracker.recordError(code)
        }
        notifyChanged()
        return code
    }

    fun confirmPairingOnRelay(): RelayPairOutcome {
        val pm = synchronized(lifecycleLock) { pairingModel }
            ?: return RelayPairOutcome(false, ReceiverErrorCode.KEY_MISSING)
        val api = observedApi()
            ?: return RelayPairOutcome(false, ReceiverErrorCode.KEY_MISSING)
        val ui = pm.confirmMatch(api)
        notifyChanged()
        return when (ui) {
            is relay.PairingUiState.AwaitingRouteApproval -> RelayPairOutcome(true, ReceiverErrorCode.NONE)
            is relay.PairingUiState.ComparingFingerprints -> RelayPairOutcome(false, ui.recoverableError ?: ReceiverErrorCode.RELAY_NETWORK_IO)
            is relay.PairingUiState.Failed -> RelayPairOutcome(false, ui.code)
            else -> RelayPairOutcome(false, ReceiverErrorCode.UNKNOWN_INTERNAL)
        }
    }

    fun unpairPeer(senderId: String): Boolean {
        val pm = synchronized(lifecycleLock) { pairingModel } ?: return false
        val removed = pm.unpair(senderId)
        if (removed) {
            mutateAndPersistFeed(bumpSenderCloseEpoch = senderId) { it.clearSender(senderId) }
        }
        notifyChanged()
        return removed
    }

    fun hasPendingWindowSignals(): Boolean = synchronized(lifecycleLock) {
        consentModel?.hasPendingSignals() == true
    }

    fun checkRelayHealth(): Boolean {
        val api = observedApi() ?: return false
        return try {
            val ok = api.checkHealth()
            statusTracker.recordRelayReachable(ok, if (ok) null else ReceiverErrorCode.RELAY_HTTP_5XX)
            notifyChanged()
            ok
        } catch (io: IOException) {
            statusTracker.recordRelayReachable(false, ReceiverErrorCode.RELAY_NETWORK_IO)
            notifyChanged()
            false
        } catch (http: RelayHttpError) {
            statusTracker.recordRelayReachable(false, ReceiverErrorCode.fromHttpStatus(http.status))
            notifyChanged()
            false
        }
    }

    private class SyncStateSnapshot(
        val protocol: Protocol?,
        val consentModel: ConsentStateModel?,
        val meta: DeviceCredentialMetadata?,
        val phase: RuntimePhase,
        val stateStoreFailed: Boolean,
        val activeFeedModel: RelayedFeedModel
    )

    fun syncNow(fromPushWake: Boolean = false): SyncOutcome = synchronized(syncLock) {
        if (fromPushWake) {
            statusTracker.incrementFcmWake()
        }
        val stateSnap = synchronized(lifecycleLock) {
            SyncStateSnapshot(
                protocol = protocol,
                consentModel = consentModel,
                meta = meta,
                phase = phase,
                stateStoreFailed = stateStore?.isFailed == true,
                activeFeedModel = feedModel
            )
        }
        val proto = stateSnap.protocol
        val cm = stateSnap.consentModel
        val m = stateSnap.meta
        val currentPhase = stateSnap.phase
        val repairOrCorrupt = currentPhase == RuntimePhase.KEY_INVALIDATED ||
            currentPhase == RuntimePhase.KEY_MISSING ||
            currentPhase == RuntimePhase.ROLLBACK_OR_CORRUPT ||
            stateSnap.stateStoreFailed ||
            proto?.isFailed == true ||
            proto?.isRepairRequired == true
        if (proto == null || cm == null || m == null || currentPhase == RuntimePhase.UNENROLLED || repairOrCorrupt) {
            val openCount = if (cm != null && !repairOrCorrupt) {
                runCatching { cm.snapshot(clock.sample().wall).openCount }.getOrDefault(0)
            } else {
                0
            }
            val isFailed = (proto?.isFailed == true) ||
                stateSnap.stateStoreFailed ||
                currentPhase == RuntimePhase.ROLLBACK_OR_CORRUPT
            val isRepairRequired = (proto?.isRepairRequired == true) ||
                currentPhase == RuntimePhase.KEY_INVALIDATED ||
                currentPhase == RuntimePhase.KEY_MISSING
            val snap = statusTracker.snapshot(openCount, isFailed, isRepairRequired)
            return@synchronized SyncOutcome(
                syncResult = ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = isFailed),
                deliveredOtp = false,
                openWindowsCount = openCount,
                errorCode = snap.lastErrorCode
            )
        }

        val api = observedApiFor(m)
        runCatching { cm.flushPendingSignals(api) }
        val postFlushPhase = synchronized(lifecycleLock) { phase }
        if (postFlushPhase == RuntimePhase.KEY_INVALIDATED ||
            postFlushPhase == RuntimePhase.KEY_MISSING ||
            postFlushPhase == RuntimePhase.ROLLBACK_OR_CORRUPT
        ) {
            val isFailed = proto.isFailed || postFlushPhase == RuntimePhase.ROLLBACK_OR_CORRUPT
            val isRepairRequired = proto.isRepairRequired ||
                postFlushPhase == RuntimePhase.KEY_INVALIDATED ||
                postFlushPhase == RuntimePhase.KEY_MISSING
            val snap = statusTracker.snapshot(0, isFailed, isRepairRequired)
            return@synchronized SyncOutcome(
                syncResult = ReceiverSyncResult(0, 0, 0, 0, 0, protocolFailed = isFailed),
                deliveredOtp = false,
                openWindowsCount = 0,
                errorCode = snap.lastErrorCode
            )
        }
        val activeFeedModel = stateSnap.activeFeedModel
        val (startCloseAllEpoch, startSenderEpochs) = synchronized(feedPersistLock) {
            closeAllEpoch to HashMap(senderCloseEpochs)
        }
        var acceptedIntoFeed = false
        val guardedSink = PlaintextSink { msg ->
            var deliveredToFeed = false
            synchronized(feedPersistLock) {
                val sameModel = feedModel === activeFeedModel
                val closeAllUnchanged = closeAllEpoch == startCloseAllEpoch
                val senderUnchanged = (senderCloseEpochs[msg.senderId] ?: 0L) == (startSenderEpochs[msg.senderId] ?: 0L)
                if (sameModel && closeAllUnchanged && senderUnchanged) {
                    suppressOnChangedPersist.set(true)
                    suppressOnChangedNotify.set(true)
                    try {
                        activeFeedModel.accept(msg)
                    } finally {
                        suppressOnChangedNotify.set(false)
                        suppressOnChangedPersist.set(false)
                    }
                    persistFeedSnapshotLocked(activeFeedModel)
                    deliveredToFeed = true
                    acceptedIntoFeed = true
                }
            }
            if (deliveredToFeed) {
                notifyChanged()
            }
        }
        val res = ReceiverPipeline(api, proto).syncWithAcks(null, guardedSink)
        statusTracker.recordSyncCounts(res.delivered, res.rejected)
        if (res.delivered == 0 && !proto.isFailed) {
            activeFeedModel.pruneExpired()
        }
        if (proto.isFailed) {
            synchronized(lifecycleLock) {
                phase = RuntimePhase.ROLLBACK_OR_CORRUPT
                statusTracker.recordError(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE)
            }
        }
        val openCountSnapshot = runCatching { cm.snapshot(clock.sample().wall).openCount }
        val openCount = openCountSnapshot.getOrDefault(0)
        if (openCountSnapshot.isSuccess && !proto.isFailed &&
            shouldClearReceiverFeedOnSync(openCount, activeFeedModel.items().size)
        ) {
            val cleared = mutateAndPersistFeed(bumpCloseAllEpoch = true) { it.clearAll() }
            if (!cleared) {
                invokeCodeCleared()
            }
        }
        val snap = statusTracker.snapshot(openCount, proto.isFailed, proto.isRepairRequired)
        notifyChanged()
        SyncOutcome(
            syncResult = res,
            deliveredOtp = acceptedIntoFeed && activeFeedModel.items().isNotEmpty(),
            openWindowsCount = openCount,
            errorCode = snap.lastErrorCode
        )
    }

    /**
     * Destroys all enrolled keys, credential file, state/outbox/HWM files, encrypted feed store, and in-memory
     * feed ONLY after explicit user confirmation on the Invalidated Key / Re-Pair / Rollback screen.
     */
    fun resetAllStateForRePair() {
        synchronized(syncLock) {
            synchronized(lifecycleLock) {
                synchronized(feedPersistLock) {
                    closeAllEpoch++
                    senderCloseEpochs.clear()
                    val previousFeed = feedModel
                    suppressOnChangedPersist.set(true)
                    suppressOnChangedNotify.set(true)
                    try {
                        previousFeed.clearAll()
                    } finally {
                        suppressOnChangedNotify.set(false)
                        suppressOnChangedPersist.set(false)
                    }
                    feedModel = createFeedModel(null)
                    runCatching { feedStore.clear() }
                }
                val deviceIdToDelete = meta?.deviceId
                meta = null
                stateStore = null
                protocol = null
                pairingModel = null
                consentModel = null
                deviceIdToDelete?.let { id ->
                    runCatching { keyWrapper.deleteIdentityForReset(id) }
                }
                runCatching { AndroidStateStore.deleteAllForReset(appContext, storeName) }
                runCatching { AndroidCredentialStore.deleteAllForReset(appContext, credDirName, credAliasName) }
                runCatching { RelayedFeedStore.deleteAllForReset(appContext, feedDirName, feedAliasName) }
                statusTracker.resetIdentity()
                phase = if (biometricReadyCheck(appContext)) {
                    RuntimePhase.UNENROLLED
                } else {
                    statusTracker.recordError(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
                    RuntimePhase.BIOMETRIC_BLOCKED
                }
            }
        }
        invokeCodeCleared()
        notifyChanged()
    }

    fun observedApi(): DeviceApi? {
        val m = synchronized(lifecycleLock) { meta } ?: return null
        return observedApiFor(m)
    }

    private fun observedApiFor(m: DeviceCredentialMetadata): DeviceApi {
        val mount = apiMountUri(m.origin)
        val delegate = apiFactory(mount) { credentialStore.unwrapRawCredential() }
        return ObservedDeviceApi(delegate, statusTracker) {
            synchronized(lifecycleLock) {
                phase = RuntimePhase.KEY_MISSING
                statusTracker.recordError(ReceiverErrorCode.KEY_MISSING)
            }
            notifyChanged()
        }
    }

    private fun createFeedModel(store: AndroidStateStore?): RelayedFeedModel {
        lateinit var model: RelayedFeedModel
        model = RelayedFeedModel(
            senderLabelLookup = { senderId ->
                if (store == null || store.isFailed) {
                    senderId.take(8)
                } else {
                    runCatching {
                        store.atomic { s -> s["label/$senderId"] ?: senderId.take(8) }
                    }.getOrDefault(senderId.take(8))
                }
            },
            wallMsProvider = { System.currentTimeMillis() },
            onChanged = {
                var becameEmpty = false
                if (!suppressOnChangedPersist.get()) {
                    becameEmpty = synchronized(feedPersistLock) { persistFeedSnapshotLocked(model) }
                }
                if (!suppressOnChangedNotify.get()) {
                    if (becameEmpty) {
                        invokeCodeCleared()
                    }
                    notifyChanged()
                }
            }
        )
        return model
    }

    private fun restorePersistedFeedLocked(model: RelayedFeedModel) {
        val saved = feedStore.load() ?: return
        if (feedModel !== model) return
        suppressOnChangedPersist.set(true)
        suppressOnChangedNotify.set(true)
        try {
            val restored = runCatching { model.restoreSnapshot(saved) }.isSuccess
            if (!restored) {
                runCatching { feedStore.clear() }
                return
            }
            val currentEncoded = model.encodeSnapshot()
            if (currentEncoded == EMPTY_FEED_SNAPSHOT) {
                runCatching { feedStore.clear() }
            } else if (currentEncoded != saved) {
                runCatching { feedStore.save(currentEncoded) }
            }
        } finally {
            suppressOnChangedNotify.set(false)
            suppressOnChangedPersist.set(false)
        }
    }

    private fun persistFeedSnapshotLocked(model: RelayedFeedModel): Boolean {
        if (feedModel !== model) return false
        val encoded = model.encodeSnapshot()
        return if (encoded == EMPTY_FEED_SNAPSHOT) {
            if (RelayedFeedStore.hasFeedFile(appContext, feedDirName)) {
                runCatching { feedStore.clear() }
            }
            true
        } else {
            runCatching { feedStore.save(encoded) }
            false
        }
    }

    private fun mutateAndPersistFeed(
        bumpCloseAllEpoch: Boolean = false,
        bumpSenderCloseEpoch: String? = null,
        mutation: (RelayedFeedModel) -> Unit
    ): Boolean {
        val isEmpty = synchronized(feedPersistLock) {
            if (bumpCloseAllEpoch) {
                closeAllEpoch++
            }
            if (bumpSenderCloseEpoch != null) {
                senderCloseEpochs[bumpSenderCloseEpoch] =
                    (senderCloseEpochs[bumpSenderCloseEpoch] ?: 0L) + 1L
            }
            val model = feedModel
            suppressOnChangedPersist.set(true)
            suppressOnChangedNotify.set(true)
            try {
                mutation(model)
            } finally {
                suppressOnChangedNotify.set(false)
                suppressOnChangedPersist.set(false)
            }
            persistFeedSnapshotLocked(model)
        }
        if (isEmpty) {
            invokeCodeCleared()
        }
        return isEmpty
    }

    private fun invokeCodeCleared() {
        runCatching { onCodeClearedListener?.invoke() }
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

        override fun enroll(invite: String, credentialHash: String): String = track {
            delegate.enroll(invite, credentialHash)
        }

        override fun pushToken(token: String) = track {
            delegate.pushToken(token)
        }

        override fun confirm(peerId: String, confirmation: Confirmation) = track {
            delegate.confirm(peerId, confirmation)
        }

        override fun list(): MailList = track { delegate.list() }

        override fun fetch(metadata: MailMetadata): Signal = track { delegate.fetch(metadata) }

        override fun ack(id: String) = track { delegate.ack(id) }

        override fun acknowledge(ids: List<String>) = track { delegate.acknowledge(ids) }

        override fun send(signal: SignalRequest) = track { delegate.send(signal) }

        override fun checkHealth(): Boolean = track { delegate.checkHealth() }
    }

    data class RelayPairOutcome(val succeeded: Boolean, val errorCode: ReceiverErrorCode)

    companion object {
        const val DEFAULT_STORE_NAME = "relay_state"
        const val DEFAULT_CRED_DIR = "relay_cred"
        const val DEFAULT_CRED_ALIAS = "relaysms.v2.cred.aes"
        const val DEFAULT_KEY_DIR = "relay_keywrap"
        const val DEFAULT_KEY_ALIAS = "relaysms.v2.wrap"
        const val DEFAULT_FEED_DIR = RelayedFeedStore.DEFAULT_DIR_NAME
        const val DEFAULT_FEED_ALIAS = RelayedFeedStore.DEFAULT_ALIAS_NAME
        private const val EMPTY_FEED_SNAPSHOT = """{"v":${RelayedFeedModel.SNAPSHOT_VERSION},"items":[]}"""

        @Volatile
        private var instance: ReceiverRuntime? = null

        fun getInstance(context: Context, defaultRelayUrl: String = ""): ReceiverRuntime =
            instance ?: synchronized(this) {
                instance ?: ReceiverRuntime(context.applicationContext, defaultRelayUrl).also { instance = it }
            }

        fun isStrongBiometricReady(context: Context): Boolean {
            val bm = context.getSystemService(BiometricManager::class.java) ?: return false
            return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                BiometricManager.BIOMETRIC_SUCCESS
        }

        fun apiMountUri(rawUrl: String): URI {
            val trimmed = rawUrl.trim()
            val u = URI(trimmed)
            require(u.scheme == "https" && !u.host.isNullOrBlank()) { "HTTPS relay origin required" }
            val path = when {
                u.rawPath.isNullOrEmpty() || u.rawPath == "/" -> "/functions/v1/relay/"
                u.rawPath.endsWith("/") -> u.rawPath
                else -> "${u.rawPath}/"
            }
            return URI(u.scheme, null, u.host, u.port, path, null, null)
        }

        fun qrOriginFrom(mountUri: URI): String =
            URI(mountUri.scheme, null, mountUri.host, mountUri.port, "", null, null).toString()
    }
}
