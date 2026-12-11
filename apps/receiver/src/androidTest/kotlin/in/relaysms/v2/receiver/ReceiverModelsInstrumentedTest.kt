package `in`.relaysms.v2.receiver

import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCredentialStore
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.DeviceCredentialMetadata
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import relay.Clock
import relay.ClockSample
import relay.Confirmation
import relay.ConsentStateModel
import relay.ConsentUiSnapshot
import relay.DeviceApi
import relay.KeyWrapper
import relay.MailList
import relay.MailMetadata
import relay.MessageBuilder
import relay.OneShotOtpModel
import relay.PairQr
import relay.PairedPeerInfo
import relay.Pairing
import relay.PairingStateModel
import relay.PairingUiState
import relay.Peer
import relay.PeerConsentView
import relay.Protocol
import relay.ReceiverErrorCode
import relay.ReceiverPipeline
import relay.ReceiverStatusTracker
import relay.Signal
import relay.SignalRequest
import relay.StateStore
import relay.generateIdentity

@RunWith(AndroidJUnit4::class)
class ReceiverModelsInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class InMemoryStore : StateStore {
        private var map = mapOf<String, String>()
        @Synchronized override fun <T> atomic(operation: (MutableMap<String, String>) -> T): T {
            val copy = map.toMutableMap()
            val res = operation(copy)
            map = copy.toMap()
            return res
        }
    }

    private class InMemoryKeyWrapper : KeyWrapper {
        private val keys = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
            keys[peer.id] = signingSecret.copyOf() to boxSecret.copyOf()
        }
        override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T {
            val s = keys.getValue(peer.id).first.copyOf()
            return try { operation(s) } finally { s.fill(0) }
        }
        override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T {
            val b = keys.getValue(peer.id).second.copyOf()
            return try { operation(b) } finally { b.fill(0) }
        }
    }

    private class MutableTestClock(initialWall: Long) : Clock {
        var now = ClockSample(initialWall, 10_000L, "emu-boot-1", automatic = true, hasRole = true)
        override fun sample(): ClockSample = now
        fun advanceTo(wall: Long) {
            now = now.copy(elapsed = now.elapsed + (wall - now.wall), wall = wall)
        }
    }

    private fun testApi(
        onConfirm: (String, Confirmation) -> Unit = { _, _ -> },
        onSend: (SignalRequest) -> Unit = {},
        onHealth: () -> Boolean = { true }
    ): DeviceApi = object : DeviceApi {
        override fun enroll(invite: String, credentialHash: String): String = "30".repeat(16)
        override fun pushToken(token: String) = Unit
        override fun confirm(peerId: String, confirmation: Confirmation) = onConfirm(peerId, confirmation)
        override fun list(): MailList = MailList(emptyList(), emptyList())
        override fun fetch(metadata: MailMetadata): Signal = error("Unused")
        override fun ack(id: String) = Unit
        override fun acknowledge(ids: List<String>) = Unit
        override fun send(signal: SignalRequest) = onSend(signal)
        override fun checkHealth(): Boolean = onHealth()
    }

    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return pfd.use { ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText().trim() }
    }

    private fun deleteAlias(alias: String) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    @Test
    fun t1_pairingStateMachine_qrBitmapRoundTrip_strictValidation_andUnpair() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val storeName = "t1_pair_state_$suffix"
        val origAuto = shell("settings get global auto_time")
        try {
            shell("settings put global auto_time 1")
            val rStore = AndroidStateStore(ctx, storeName, initialize = true)
            val rVault = InMemoryKeyWrapper()
            val sVault = InMemoryKeyWrapper()
            val sStore = InMemoryStore()
            val clock = MutableTestClock(1_700_000_000_000L)
            val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, AndroidCrypto)
            val sPeer = generateIdentity("10".repeat(16), "sender", sVault, AndroidCrypto)
            val origin = "https://relay.invalid"
            val proto = Protocol(rPeer, rVault, rStore, clock, AndroidCrypto)
            val model = PairingStateModel(rPeer, origin, "Receiver-Emu", rStore, AndroidCrypto, proto)

            val sPairing = Pairing(PairQr(sPeer, origin, "Sender-Emu", "0".repeat(32)), sStore, AndroidCrypto)
            val senderQr = sPairing.start()

            // Round-trip through real ZXing Bitmap encoder/decoder (R2).
            val qrBmp = QrCodeSupport.generateQrBitmap(senderQr.encode(), 400)
            val decodedBytes = QrCodeSupport.decodeQrFromBitmap(qrBmp)
            assertNotNull(decodedBytes)

            // Reject malformed / wrong-origin QR before valid scan.
            model.startScan()
            assertEquals(PairingUiState.Failed(ReceiverErrorCode.QR_INVALID), model.onQrScanned("not-json".toByteArray()))
            assertEquals(
                PairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ORIGIN),
                model.onQrScanned(senderQr.copy(origin = "https://other.invalid").encode())
            )

            val compared = model.onQrScanned(decodedBytes!!) as PairingUiState.ComparingFingerprints
            assertEquals("Sender-Emu", compared.senderQr.label)
            assertNotNull(QrCodeSupport.decodeQrFromBitmap(QrCodeSupport.generateQrBitmap(compared.receiverQrEncoded, 400)))

            // Retry after offline network error keeps confirmation ready.
            val retryState = model.confirmMatch(testApi(onConfirm = { _, _ -> throw IOException("offline") }))
            assertTrue(retryState is PairingUiState.ComparingFingerprints)
            assertEquals(ReceiverErrorCode.RELAY_NETWORK_IO, (retryState as PairingUiState.ComparingFingerprints).recoverableError)

            val done = model.confirmMatch(testApi())
            assertTrue(done is PairingUiState.AwaitingRouteApproval)
            assertEquals(1, model.listPairedPeers().size)
            assertTrue(model.unpair(sPeer.id))
            assertTrue(model.listPairedPeers().isEmpty())
        } finally {
            AndroidStateStore.deleteAllForReset(ctx, storeName)
            shell("settings put global auto_time ${if (origAuto == "0") "0" else "1"}")
        }
    }

    @Test
    fun t1_consentStateMachine_processDeathMidWindow_extensionCap_localClose_andExpiry() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val storeName = "t1_consent_state_$suffix"
        val origAuto = shell("settings get global auto_time")
        val baseWall = 1_700_000_000_000L
        try {
            shell("settings put global auto_time 1")
            val rVault = InMemoryKeyWrapper()
            val sVault = InMemoryKeyWrapper()
            val sStore = InMemoryStore()
            val clock = MutableTestClock(baseWall)
            val rStore1 = AndroidStateStore(ctx, storeName, initialize = true)
            val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, AndroidCrypto)
            val sPeer = generateIdentity("10".repeat(16), "sender", sVault, AndroidCrypto)
            val sp = Pairing(PairQr(sPeer, "https://relay.invalid", "Sender-2", "0".repeat(32)), sStore, AndroidCrypto)
            val rp = Pairing(PairQr(rPeer, "https://relay.invalid", "Receiver-1", "0".repeat(32)), rStore1, AndroidCrypto)
            val q1 = sp.start()
            val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
            sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))
            rStore1.atomic { it["label/${sPeer.id}"] = "Sender 2" }

            val proto1 = Protocol(rPeer, rVault, rStore1, clock, AndroidCrypto)
            val consent1 = ConsentStateModel(rPeer, rStore1, clock, AndroidCrypto, proto1)
            assertTrue(consent1.openOrExtendWithAuthenticatedKeys(sPeer.id, 900_000L, rVault, testApi()).isSuccess)

            // Process death at +10m: reopen persisted AndroidStateStore with initialize = false.
            clock.advanceTo(baseWall + 600_000L)
            val rStore2 = AndroidStateStore(ctx, storeName, initialize = false)
            val proto2 = Protocol(rPeer, rVault, rStore2, clock, AndroidCrypto)
            val consent2 = ConsentStateModel(rPeer, rStore2, clock, AndroidCrypto, proto2)
            val snapMid = consent2.snapshot(clock.sample().wall)
            assertTrue(snapMid.isAnyWindowOpen)
            assertEquals(300_000L, snapMid.peers.single().remainingMs)
            assertEquals(1_200_000L, snapMid.peers.single().sessionRemainingMs)

            // Extend +15m -> 30m session cap allows 5m only when 22m elapsed.
            assertTrue(consent2.openOrExtendWithAuthenticatedKeys(sPeer.id, 900_000L, rVault, testApi()).isSuccess)
            clock.advanceTo(baseWall + 1_320_000L)
            val snapLate = consent2.snapshot(clock.sample().wall)
            assertEquals(listOf(300_000L), snapLate.peers.single().availableExtendDurationsMs)

            // Local Close immediately stops consent even with no Keystore key.
            consent2.closeWindow(sPeer.id, rVault, authedCloseKeys = null, api = null)
            assertFalse(consent2.snapshot(clock.sample().wall).isAnyWindowOpen)

            // Fresh open 5m expires naturally at +5m.
            clock.advanceTo(baseWall + 2_000_000L)
            assertTrue(consent2.openOrExtendWithAuthenticatedKeys(sPeer.id, 300_000L, rVault, testApi()).isSuccess)
            assertFalse(consent2.snapshot(baseWall + 2_300_000L).isAnyWindowOpen)
        } finally {
            AndroidStateStore.deleteAllForReset(ctx, storeName)
            shell("settings put global auto_time ${if (origAuto == "0") "0" else "1"}")
        }
    }

    @Test
    fun t1_oneShotOtpScreen_sensitiveClipboard_45sAutoClear_andZeroHistory() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = ctx.getSystemService(ClipboardManager::class.java)!!

        // Feed a real verified OTP into OneShotOtpModel and mount ReceiverAppRoot on Code tab.
        var fakeElapsed by mutableLongStateOf(50_000L)
        val base = 1_700_000_000_000L
        val clock = MutableTestClock(base)
        val otpModel = OneShotOtpModel(
            senderLabelLookup = { "Sender-1" },
            elapsedMsProvider = { fakeElapsed },
            wallMsProvider = { clock.sample().wall }
        )
        val rVault = InMemoryKeyWrapper()
        val sVault = InMemoryKeyWrapper()
        val rStore = InMemoryStore()
        val sStore = InMemoryStore()
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, AndroidCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, AndroidCrypto)
        val sp = Pairing(PairQr(sPeer, "https://relay.invalid", "Sender-1", "0".repeat(32)), sStore, AndroidCrypto)
        val rp = Pairing(PairQr(rPeer, "https://relay.invalid", "Receiver-1", "0".repeat(32)), rStore, AndroidCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))
        val rProto = Protocol(rPeer, rVault, rStore, clock, AndroidCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, AndroidCrypto)
        val grant = relay.ReceiverWindows(rPeer, rVault, rStore, clock, AndroidCrypto, { base }).openOrExtend(sPeer.id, 300_000L)
        assertEquals("accept", sProto.verify("window", grant.blobHex.bytes()))
        val msg = MessageBuilder(sPeer, sVault, sStore, sProto, clock, AndroidCrypto)
            .build(rPeer.id, "HDFCBK", "OTP is 654321").request!!
        assertEquals("accept", rProto.receiveMessage(msg.blobHex.bytes(), otpModel))

        var uiOtp by mutableStateOf(otpModel.markViewed(fakeElapsed))

        composeRule.setContent {
            ReceiverAppRoot(
                phase = RuntimePhase.READY,
                currentInstanceConfig = null,
                busy = false,
                lastUiError = null,
                selectedTab = ReceiverTab.CODE,
                hasCameraPermission = true,
                hasNotificationPermission = true,
                consent = ConsentUiSnapshot(emptyList(), false, 0, null, isFailed = false, isRepairRequired = false),
                otpState = uiOtp,
                pairingUi = PairingUiState.Idle,
                pairedPeers = emptyList(),
                status = ReceiverStatusTracker().snapshot(0, false, false),
                onSelectTab = {},
                onRetryBiometricGate = {},
                onRequestNotifications = {},
                onRequestCamera = {},
                onEnroll = { _, _, _ -> },
                onEmergencyCloseAll = {},
                onConfirmResetForRePair = {},
                onStartScan = {},
                onQrBytesScanned = {},
                onCancelPairing = {},
                onConfirmPairing = {},
                onUnpair = {},
                onOpenOrExtend = { _, _ -> },
                onCloseWindow = {},
                onCopyOtp = { text ->
                    val clip = android.content.ClipData.newPlainText("code", text).apply {
                        description.extras = android.os.PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    cm.setPrimaryClip(clip)
                },
                onClearOtpNow = {
                    otpModel.clear()
                    uiOtp = otpModel.state(fakeElapsed)
                },
                onSyncNow = {},
                onCheckHealth = {}
            )
        }

        composeRule.onNodeWithTag("code_card").assertIsDisplayed()
        composeRule.onNodeWithTag("code_body_text").assertIsDisplayed()
        composeRule.onNodeWithTag("code_copy_button").performClick()
        assertEquals(true, cm.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))

        // After 45s from view, sink auto-clears with zero retained history.
        fakeElapsed += 45_000L
        uiOtp = otpModel.state(fakeElapsed)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("code_empty_text").assertIsDisplayed()
        composeRule.onNodeWithTag("code_card").assertDoesNotExist()
        assertNull(otpModel.state(fakeElapsed).item)
    }

    @Test
    fun t1_invalidatedKeyScreen_preservesState_andAllowsEmergencyLocalClose() {
        var emergencyCloses = 0
        var confirmedReset = 0
        val samplePeer = PairedPeerInfo("10".repeat(16), "Sender-1", "aa".repeat(16), "acorn agate", "00001")
        val openConsent = ConsentUiSnapshot(
            peers = listOf(
                PeerConsentView(
                    peer = samplePeer,
                    isOpen = true,
                    activeGrantId = "22".repeat(16),
                    remainingMs = 120_000L,
                    sessionRemainingMs = 600_000L,
                    availableOpenDurationsMs = emptyList(),
                    availableExtendDurationsMs = listOf(300_000L),
                    ackReceived = false
                )
            ),
            isAnyWindowOpen = true,
            openCount = 1,
            soonestExpiryMs = 1_700_000_120_000L,
            isFailed = true,
            isRepairRequired = true
        )

        composeRule.setContent {
            ReceiverAppRoot(
                phase = RuntimePhase.KEY_INVALIDATED,
                currentInstanceConfig = null,
                busy = false,
                lastUiError = ReceiverErrorCode.KEY_INVALIDATED,
                selectedTab = ReceiverTab.CONSENT,
                hasCameraPermission = false,
                hasNotificationPermission = true,
                consent = openConsent,
                otpState = otpStateEmpty(),
                pairingUi = PairingUiState.Idle,
                pairedPeers = listOf(samplePeer),
                status = ReceiverStatusTracker().snapshot(1, true, true),
                onSelectTab = {},
                onRetryBiometricGate = {},
                onRequestNotifications = {},
                onRequestCamera = {},
                onEnroll = { _, _, _ -> },
                onEmergencyCloseAll = { emergencyCloses++ },
                onConfirmResetForRePair = { confirmedReset++ },
                onStartScan = {},
                onQrBytesScanned = {},
                onCancelPairing = {},
                onConfirmPairing = {},
                onUnpair = {},
                onOpenOrExtend = { _, _ -> },
                onCloseWindow = {},
                onCopyOtp = {},
                onClearOtpNow = {},
                onSyncNow = {},
                onCheckHealth = {}
            )
        }

        composeRule.onNodeWithTag("invalidated_key_title").assertIsDisplayed()
        composeRule.onNodeWithTag("emergency_close_button").performClick()
        assertEquals(1, emergencyCloses)
        // Clicking reset opens confirmation dialog first; nothing wiped before confirmation.
        composeRule.onNodeWithTag("reset_repair_button").performClick()
        assertEquals(0, confirmedReset)
    }

    @Test
    fun t3_startupRollbackDetection_andRelayUnreachableMidWindow() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val storeName = "t3_rb_state_$suffix"
        val credDir = "t3_rb_cred_$suffix"
        val credAlias = "relaysms.v2.t3cred.$suffix"
        val keyDir = "t3_rb_key_$suffix"
        val keyPrefix = "relaysms.v2.t3wrap.$suffix"
        val origAuto = shell("settings get global auto_time")

        try {
            shell("settings put global auto_time 1")
            val rId = "20".repeat(16)
            val peer = Peer(rId, "receiver", "aa".repeat(32), "bb".repeat(32))
            val credStore = AndroidCredentialStore(ctx, credDir, credAlias)
            credStore.saveInitial(
                DeviceCredentialMetadata(
                    deviceId = rId,
                    role = "receiver",
                    label = "T3-Receiver",
                    origin = "https://relay.invalid/functions/v1/relay/",
                    selfPeer = peer,
                    pushTokenRegistered = true,
                    lastErrorName = "NONE"
                ),
                ByteArray(32) { 7 }
            )
            val store = AndroidStateStore(ctx, storeName, initialize = true)
            // Back up valid counter=1 snapshot before advancing state & HWM to counter=2.
            val snapCounter1 = Files.readAllBytes(store.stateDirectory.resolve("state.bin"))
            store.atomic { it["pin/test"] = "sender:${"cc".repeat(32)}:${"dd".repeat(32)}" }
            // Roll back only state.bin to older snapshot (simulating restored backup).
            Files.write(store.stateDirectory.resolve("state.bin"), snapCounter1)

            val runtime = ReceiverRuntime(
                context = ctx,
                defaultRelayUrl = "https://relay.invalid/functions/v1/relay/",
                storeName = storeName,
                credDirName = credDir,
                credAliasName = credAlias,
                keyDirName = keyDir,
                keyAliasPrefix = keyPrefix,
                biometricReadyCheck = { true },
                apiFactory = { _, _ -> testApi(onHealth = { throw IOException("network down") }) }
            )
            assertEquals(RuntimePhase.ROLLBACK_OR_CORRUPT, runtime.phase())
            assertTrue(runtime.statusSnapshot().isFailed)
            assertEquals(ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE, runtime.statusSnapshot().lastErrorCode)
            // Nothing silently deleted on rollback!
            assertTrue(AndroidStateStore.hasAnyStateFiles(ctx, storeName))
            assertTrue(AndroidCredentialStore.hasCredentialFiles(ctx, credDir))
            assertFalse(runtime.checkRelayHealth())
            assertEquals(ReceiverErrorCode.RELAY_NETWORK_IO, runtime.statusSnapshot().lastErrorCode)
        } finally {
            AndroidStateStore.deleteAllForReset(ctx, storeName)
            AndroidCredentialStore.deleteAllForReset(ctx, credDir, credAlias)
            deleteAlias("$keyPrefix.sign.${"20".repeat(16)}")
            deleteAlias("$keyPrefix.box.${"20".repeat(16)}")
            shell("settings put global auto_time ${if (origAuto == "0") "0" else "1"}")
        }
    }

    @Test
    fun fix2_unviewedCode_clearsAtEarlierDeadlineAndCancelsNotification() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            ctx.packageName,
            android.Manifest.permission.POST_NOTIFICATIONS
        )
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)!!
        Notifications.cancelCodeNotification(ctx)

        val baseWall = 1_700_000_000_000L
        var fakeWall = baseWall
        var fakeElapsed = 50_000L
        val clock = MutableTestClock(baseWall)
        val otpModel = OneShotOtpModel(
            senderLabelLookup = { "Sender-1" },
            elapsedMsProvider = { fakeElapsed },
            wallMsProvider = { fakeWall },
            onExpiredClear = { Notifications.cancelCodeNotification(ctx) }
        )
        val rVault = InMemoryKeyWrapper()
        val sVault = InMemoryKeyWrapper()
        val rStore = InMemoryStore()
        val sStore = InMemoryStore()
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, AndroidCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, AndroidCrypto)
        val sp = Pairing(PairQr(sPeer, "https://relay.invalid", "Sender-1", "0".repeat(32)), sStore, AndroidCrypto)
        val rp = Pairing(PairQr(rPeer, "https://relay.invalid", "Receiver-1", "0".repeat(32)), rStore, AndroidCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))
        val rProto = Protocol(rPeer, rVault, rStore, clock, AndroidCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, AndroidCrypto)
        val grant = relay.ReceiverWindows(rPeer, rVault, rStore, clock, AndroidCrypto, { fakeWall })
            .openOrExtend(sPeer.id, 900_000L)
        assertEquals("accept", sProto.verify("window", grant.blobHex.bytes()))
        val builder = MessageBuilder(sPeer, sVault, sStore, sProto, clock, AndroidCrypto)

        // 1) expires_at = 3 min (< 10 min) clears unviewed code and cancels NOTIF_ID_CODE.
        val shortMsg = builder.build(rPeer.id, "BANK", "Short OTP 123456", lifetimeMs = 3 * 60_000L).request!!
        assertEquals("accept", rProto.receiveMessage(shortMsg.blobHex.bytes(), otpModel))
        Notifications.postGenericCodeNotification(ctx, otpModel.unviewedRemainingMs())
        android.os.SystemClock.sleep(150)
        assertTrue(nm.activeNotifications.any { it.id == Notifications.NOTIF_ID_CODE })

        fakeWall += 3 * 60_000L
        fakeElapsed += 3 * 60_000L
        assertTrue(otpModel.pruneExpired())
        android.os.SystemClock.sleep(150)
        assertFalse(otpModel.hasPendingOrVisible())
        assertNull(otpModel.state().item)
        assertFalse(nm.activeNotifications.any { it.id == Notifications.NOTIF_ID_CODE })

        // 2) expires_at = 14 min (> 10 min) clears unviewed code at 10 min and cancels NOTIF_ID_CODE.
        val longMsg = builder.build(rPeer.id, "BANK", "Long OTP 789012", lifetimeMs = 14 * 60_000L).request!!
        assertEquals("accept", rProto.receiveMessage(longMsg.blobHex.bytes(), otpModel))
        Notifications.postGenericCodeNotification(ctx, otpModel.unviewedRemainingMs())
        android.os.SystemClock.sleep(150)
        assertTrue(nm.activeNotifications.any { it.id == Notifications.NOTIF_ID_CODE })

        fakeWall += 10 * 60_000L
        fakeElapsed += 10 * 60_000L
        assertFalse(otpModel.hasPendingOrVisible())
        android.os.SystemClock.sleep(150)
        assertNull(otpModel.state().item)
        assertFalse(nm.activeNotifications.any { it.id == Notifications.NOTIF_ID_CODE })
    }

    private fun otpStateEmpty() = OneShotOtpModel({ "" }, { 0L }).state(0L)

    private fun String.bytes(): ByteArray {
        check(length % 2 == 0)
        return ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
