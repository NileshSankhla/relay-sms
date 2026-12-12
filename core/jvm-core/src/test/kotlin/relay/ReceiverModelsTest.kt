package relay

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class ReceiverModelsTest {
    private val rigOrigin = "https://relay.invalid"

    private fun testKeyWrapper(): KeyWrapper = object : KeyWrapper {
        private val keys = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
            keys[peer.id] = signingSecret.copyOf() to boxSecret.copyOf()
        }
        override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T =
            operation(keys.getValue(peer.id).first.copyOf())
        override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T =
            operation(keys.getValue(peer.id).second.copyOf())
    }

    private fun fakeApi(
        onConfirm: (String, Confirmation) -> Unit = { _, _ -> },
        onSend: (SignalRequest) -> Unit = {}
    ): DeviceApi = object : DeviceApi {
        override fun enroll(invite: String, credentialHash: String) = "20".repeat(16)
        override fun pushToken(token: String) {}
        override fun confirm(peerId: String, confirmation: Confirmation) = onConfirm(peerId, confirmation)
        override fun list() = MailList(emptyList(), emptyList())
        override fun fetch(metadata: MailMetadata) = throw UnsupportedOperationException()
        override fun ack(id: String) {}
        override fun send(signal: SignalRequest) = onSend(signal)
        override fun acknowledge(ids: List<String>) {}
    }

    @Test fun fingerprintFormatterProducesIdenticalWordsAndDigits() {
        val a = FingerprintFormatter.format("0123456789abcdef0011223344556677")
        val b = FingerprintFormatter.format("0123456789abcdef0011223344556677")
        val c = FingerprintFormatter.format("0123456789abcdef0011223344556678")
        assertEquals(a, b)
        assertNotEquals(a.digits, c.digits)
        assertEquals(6, a.words.split(' ').size)
        assertEquals(8, a.digits.split(' ').size)
        assertThrows(IllegalArgumentException::class.java) { FingerprintFormatter.format("not-hex") }
    }

    @Test fun pairingStateMachineEnforcesStrictQrAndHandlesRetries() {
        val dir = Files.createTempDirectory("relay-pair-model")
        try {
            val store = FileState(dir, initialize = true)
            val clock = TestClock(ClockSample(T, 10000L, "boot-1", true, true))
            val rVault = testKeyWrapper()
            val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
            val rProto = Protocol(rPeer, rVault, store, clock, LazysodiumCrypto)
            val model = PairingStateModel(rPeer, rigOrigin, "Receiver-1", store, LazysodiumCrypto, rProto)

            val sStore = Memory()
            val sVault = testKeyWrapper()
            val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
            val sPairing = Pairing(PairQr(sPeer, rigOrigin, "Sender-1", "0".repeat(32)), sStore, LazysodiumCrypto)
            val sQr = sPairing.start()

            // Bad QRs rejected strictly.
            model.startScan()
            assertEquals(PairingUiState.Failed(ReceiverErrorCode.QR_INVALID), model.onQrScanned("{bad".toByteArray()))
            assertEquals(
                PairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ORIGIN),
                model.onQrScanned(sQr.copy(origin = "https://evil.invalid").encode())
            )
            assertEquals(
                PairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ROLE),
                model.onQrScanned(PairQr(rPeer.copy(id = "30".repeat(16)), rigOrigin, "OtherR", sQr.nonce).encode())
            )
            assertEquals(
                PairingUiState.Failed(ReceiverErrorCode.QR_SELF_ID),
                model.onQrScanned(PairQr(rPeer, rigOrigin, "Self", sQr.nonce).encode())
            )

            // Valid QR transitions to ComparingFingerprints with identical formatted fingerprints.
            val compared = model.onQrScanned(sQr.encode()) as PairingUiState.ComparingFingerprints
            assertEquals("Sender-1", compared.senderQr.label)
            assertEquals(FingerprintFormatter.format(sPeer.fingerprint(LazysodiumCrypto)), compared.peerFp)
            assertEquals(FingerprintFormatter.format(rPeer.fingerprint(LazysodiumCrypto)), compared.selfFp)
            val decodedReply = PairQr.decode(compared.receiverQrEncoded)
            assertEquals(sQr.nonce, decodedReply.nonce)

            // Network error on api.confirm keeps retryable ComparingFingerprints state without rescanning.
            val errState = model.confirmMatch(fakeApi(onConfirm = { _, _ -> throw IOException("offline") }))
            assertTrue(errState is PairingUiState.ComparingFingerprints)
            assertEquals(ReceiverErrorCode.RELAY_NETWORK_IO, (errState as PairingUiState.ComparingFingerprints).recoverableError)

            // Retry succeeds and moves to AwaitingRouteApproval; peer listed cleanly & unpair removes it.
            val confirmed = mutableListOf<String>()
            val okState = model.confirmMatch(fakeApi(onConfirm = { pid, _ -> confirmed.add(pid) }))
            assertTrue(okState is PairingUiState.AwaitingRouteApproval)
            assertEquals(listOf(sPeer.id), confirmed)
            assertEquals(1, model.listPairedPeers().size)
            assertEquals("Sender-1", model.listPairedPeers().first().label)
            assertTrue(model.unpair(sPeer.id))
            assertTrue(model.listPairedPeers().isEmpty())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun consentStateMachineEnforcesCapExpiryProcessDeathAndLocalClose() {
        val dir = Files.createTempDirectory("relay-consent-model")
        try {
            val rVault = testKeyWrapper()
            val sVault = testKeyWrapper()
            val store1 = FileState(dir, initialize = true)
            val clock = TestClock(ClockSample(T, 10000L, "boot-1", true, true))
            val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
            val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
            val sStore = Memory()
            val rProto1 = Protocol(rPeer, rVault, store1, clock, LazysodiumCrypto)
            val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)

            // Pair peers and store label.
            val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-2", "0".repeat(32)), sStore, LazysodiumCrypto)
            val rp = Pairing(PairQr(rPeer, rigOrigin, "Brother-A35", "0".repeat(32)), store1, LazysodiumCrypto)
            val q1 = sp.start()
            val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
            sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))
            store1.atomic { it["label/${sPeer.id}"] = "Sender-2" }

            val consent1 = ConsentStateModel(rPeer, store1, clock, LazysodiumCrypto, rProto1)
            // Disallow invalid durations (e.g. 7 min, 10 min).
            assertTrue(consent1.openOrExtendWithAuthenticatedKeys(sPeer.id, 7 * 60_000L, rVault, null).isFailure)
            assertTrue(consent1.openOrExtendWithAuthenticatedKeys(sPeer.id, 10 * 60_000L, rVault, null).isFailure)

            // Open 15 min window while relay is unreachable -> persisted locally & queued in pending_win.
            val open1 = consent1.openOrExtendWithAuthenticatedKeys(
                sPeer.id,
                15 * 60_000L,
                rVault,
                fakeApi(onSend = { throw IOException("offline") })
            )
            assertTrue(open1.isSuccess)
            assertTrue(consent1.snapshot().isAnyWindowOpen)

            // Recover briefly offline at T + 30s within 120s freshness window -> pending signal flushes cleanly.
            clock.at(T + 30_000L)
            val flushed = mutableListOf<SignalRequest>()
            assertEquals(1, consent1.flushPendingSignals(fakeApi(onSend = { flushed.add(it) })))
            assertEquals(1, flushed.size)
            assertEquals("accept", sProto.verify("window", flushed.single().blobHex.bytes()))

            // Simulate PROCESS DEATH mid-window at T + 10 min: recreate FileState, Protocol, and ConsentStateModel!
            clock.at(T + 10 * 60_000L)
            val store2 = FileState(dir, initialize = false)
            val rProto2 = Protocol(rPeer, rVault, store2, clock, LazysodiumCrypto)
            val consent2 = ConsentStateModel(rPeer, store2, clock, LazysodiumCrypto, rProto2)
            val snapMid = consent2.snapshot()
            assertTrue(snapMid.isAnyWindowOpen)
            assertEquals(1, snapMid.openCount)
            assertEquals(5 * 60_000L, snapMid.peers.single().remainingMs)
            assertFalse(snapMid.peers.single().isAlwaysOn)
            assertFalse(snapMid.isAlwaysOnActive)
            // 5m, 15m, 1h, 24h extensions are all allowed with 30m session cap removed.
            assertEquals(
                listOf(300_000L, 900_000L, 3_600_000L, 86_400_000L),
                snapMid.peers.single().availableExtendDurationsMs
            )

            // Extend 15 min at T + 10m -> expires T + 25m, then extend 24h at T + 22m (past old 30m cap).
            val ext1 = consent2.openOrExtendWithAuthenticatedKeys(sPeer.id, 15 * 60_000L, rVault, fakeApi())
            assertTrue(ext1.isSuccess)
            clock.at(T + 22 * 60_000L)
            val ext24h = consent2.openOrExtendWithAuthenticatedKeys(sPeer.id, 24 * 60 * 60_000L, rVault, fakeApi())
            assertTrue(ext24h.isSuccess)
            val snapLater = consent2.snapshot()
            assertEquals(24 * 60 * 60_000L, snapLater.peers.single().remainingMs)
            assertEquals(T + 22 * 60_000L + 24 * 60 * 60_000L, snapLater.soonestExpiryMs)

            // Close locally even without signing key -> immediately closed!
            val closeCode = consent2.closeWindow(sPeer.id, rVault, authedCloseKeys = null, api = null)
            assertEquals(ReceiverErrorCode.NONE, closeCode)
            assertFalse(consent2.snapshot().isAnyWindowOpen)

            // Natural expiry check: open 5m at T + 35m -> closed automatically in snapshot at T + 40m.
            clock.at(T + 35 * 60_000L)
            assertTrue(consent2.openOrExtendWithAuthenticatedKeys(sPeer.id, 5 * 60_000L, rVault, fakeApi()).isSuccess)
            assertTrue(consent2.snapshot(T + 39 * 60_000L).isAnyWindowOpen)
            assertFalse(consent2.snapshot(T + 40 * 60_000L).isAnyWindowOpen)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun oneShotOtpModelClearsAfter45SecondsAndRetainsZeroHistory() {
        var nowElapsed = 10_000L
        val clock = TestClock(ClockSample(T, 10000L, "boot-1", true, true))
        val sink = OneShotOtpModel(
            senderLabelLookup = { "Sender-1" },
            elapsedMsProvider = { nowElapsed },
            wallMsProvider = { clock.sample().wall }
        )
        assertNull(sink.state().item)

        val rVault = testKeyWrapper()
        val sVault = testKeyWrapper()
        val rStore = Memory()
        val sStore = Memory()
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
        val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-1", "0".repeat(32)), sStore, LazysodiumCrypto)
        val rp = Pairing(PairQr(rPeer, rigOrigin, "Receiver-1", "0".repeat(32)), rStore, LazysodiumCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))

        val rProto = Protocol(rPeer, rVault, rStore, clock, LazysodiumCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)
        val grant = ReceiverWindows(rPeer, rVault, rStore, clock, LazysodiumCrypto, { T }).openOrExtend(sPeer.id, 300_000L)
        assertEquals("accept", sProto.verify("window", grant.blobHex.bytes()))
        val msg = MessageBuilder(sPeer, sVault, sStore, sProto, clock, LazysodiumCrypto)
            .build(rPeer.id, "VK-OTP", "Your code is 482910").request!!

        assertEquals("accept", rProto.receiveMessage(msg.blobHex.bytes(), sink))
        assertTrue(sink.hasPendingOrVisible())
        // While still locked/unviewed inside lifetime, advances 60s without starting the 45s read countdown.
        nowElapsed += 60_000L
        clock.at(T + 60_000L)
        assertEquals("Your code is 482910", sink.markViewed(nowElapsed).item!!.bodyText)

        nowElapsed += 44_999L
        val justBefore = sink.state(nowElapsed)
        assertNotNull(justBefore.item)
        assertEquals(1, justBefore.remainingSeconds)

        nowElapsed += 1L
        val cleared = sink.state(nowElapsed)
        assertNull(cleared.item)
        assertEquals(0, cleared.remainingSeconds)
        assertFalse(sink.hasPendingOrVisible())
    }

    @Test fun unviewedCodeClearsAtEarlierOfExpiresAtAndTenMinutesWithFakeClock() {
        var fakeWall = T
        var fakeElapsed = 100_000L
        var clearedCallbacks = 0
        val clock = Clock { ClockSample(fakeWall, fakeElapsed, "boot-1", true, true) }
        val sink = OneShotOtpModel(
            senderLabelLookup = { "Sender-1" },
            elapsedMsProvider = { fakeElapsed },
            wallMsProvider = { fakeWall },
            onExpiredClear = { clearedCallbacks++ }
        )

        val rVault = testKeyWrapper()
        val sVault = testKeyWrapper()
        val rStore = Memory()
        val sStore = Memory()
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
        val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-1", "0".repeat(32)), sStore, LazysodiumCrypto)
        val rp = Pairing(PairQr(rPeer, rigOrigin, "Receiver-1", "0".repeat(32)), rStore, LazysodiumCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))

        val rProto = Protocol(rPeer, rVault, rStore, clock, LazysodiumCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)
        val grant = ReceiverWindows(rPeer, rVault, rStore, clock, LazysodiumCrypto, { fakeWall }).openOrExtend(sPeer.id, 900_000L)
        assertEquals("accept", sProto.verify("window", grant.blobHex.bytes()))
        val sBuilder = MessageBuilder(sPeer, sVault, sStore, sProto, clock, LazysodiumCrypto)

        // Case A: message lifetime 3 minutes (< 10 min cap) -> clears at expires_at.
        val shortMsg = sBuilder.build(rPeer.id, "SHORT", "Code 111222", lifetimeMs = 3 * 60_000L).request!!
        assertEquals("accept", rProto.receiveMessage(shortMsg.blobHex.bytes(), sink))
        assertEquals(3 * 60_000L, sink.unviewedRemainingMs())

        fakeWall += 179_999L
        fakeElapsed += 179_999L
        assertTrue(sink.hasPendingOrVisible())
        assertEquals(0, clearedCallbacks)

        fakeWall += 1L
        fakeElapsed += 1L
        assertFalse(sink.hasPendingOrVisible())
        assertEquals(1, clearedCallbacks)
        assertNull(sink.state().item)
        assertNull(sink.markViewed().item)
        assertNull(sink.unviewedRemainingMs())

        // Case B: message lifetime 14 minutes (> 10 min cap) -> clears at 10 minutes even before expires_at.
        val longMsg = sBuilder.build(rPeer.id, "LONG", "Code 333444", lifetimeMs = 14 * 60_000L).request!!
        assertEquals("accept", rProto.receiveMessage(longMsg.blobHex.bytes(), sink))
        assertEquals(10 * 60_000L, sink.unviewedRemainingMs())

        fakeWall += 599_999L
        fakeElapsed += 599_999L
        assertTrue(sink.hasPendingOrVisible())
        assertEquals(1, clearedCallbacks)

        fakeWall += 1L
        fakeElapsed += 1L
        assertTrue(sink.pruneExpired())
        assertEquals(2, clearedCallbacks)
        assertNull(sink.state().item)
        assertNull(sink.markViewed().item)
        assertNull(sink.unviewedRemainingMs())
    }

    @Test fun statusTrackerMaintainsCountersAndSanitizedErrorCodes() {
        val status = ReceiverStatusTracker()
        status.setEnrolled("20".repeat(16), "STRONGBOX")
        status.setPushTokenRegistered(true)
        status.incrementFcmWake()
        status.recordRelayReachable(false, ReceiverErrorCode.RELAY_HTTP_401)
        val snap = status.snapshot(openWindowsCount = 2, isFailed = true, isRepairRequired = true)
        assertTrue(snap.enrolled)
        assertFalse(snap.credentialValid)
        assertEquals("STRONGBOX", snap.keyBacking)
        assertEquals(ReceiverErrorCode.RELAY_HTTP_401, snap.lastErrorCode)
        assertEquals(1, snap.fcmWakeCount)
        assertEquals(2, snap.openWindowsCount)
        assertTrue(snap.isRepairRequired)
    }

    @Test fun consentStateMachineSupportsAlwaysOnAndAckAcrossProcessRestart() {
        val dir = Files.createTempDirectory("relay-consent-always-on")
        try {
            val rVault = testKeyWrapper()
            val sVault = testKeyWrapper()
            val store1 = FileState(dir, initialize = true)
            val clock = TestClock(ClockSample(T, 10000L, "boot-1", true, true))
            val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
            val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
            val sStore = Memory()
            val rProto1 = Protocol(rPeer, rVault, store1, clock, LazysodiumCrypto)
            val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)

            val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-AO", "0".repeat(32)), sStore, LazysodiumCrypto)
            val rp = Pairing(PairQr(rPeer, rigOrigin, "Receiver-AO", "0".repeat(32)), store1, LazysodiumCrypto)
            val q1 = sp.start()
            val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
            sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))
            store1.atomic { it["label/${sPeer.id}"] = "Sender-AO" }

            val consent1 = ConsentStateModel(rPeer, store1, clock, LazysodiumCrypto, rProto1)
            val sentSignals = mutableListOf<SignalRequest>()
            val alwaysOnRes = consent1.openAlwaysOnWithAuthenticatedKeys(
                sPeer.id,
                rVault,
                fakeApi(onSend = { sentSignals.add(it) })
            )
            assertTrue(alwaysOnRes.isSuccess)
            assertEquals("accept", sProto.verify("window", sentSignals.single().blobHex.bytes()))

            val snap1 = consent1.snapshot()
            assertTrue(snap1.isAnyWindowOpen)
            assertTrue(snap1.isAlwaysOnActive)
            assertEquals(1, snap1.openCount)
            assertNull(snap1.soonestExpiryMs)
            assertTrue(snap1.peers.single().isAlwaysOn)
            assertFalse(snap1.peers.single().ackReceived)

            // Sender ack is accepted for Always-On grant.
            val ack = sProto.acknowledgement(rPeer.id)!!
            assertEquals("accept", rProto1.verify("ack", ack))
            assertTrue(consent1.snapshot().peers.single().ackReceived)

            // Survives process death even 48 hours later.
            clock.at(T + 48 * 60 * 60_000L)
            val store2 = FileState(dir, initialize = false)
            val rProto2 = Protocol(rPeer, rVault, store2, clock, LazysodiumCrypto)
            val consent2 = ConsentStateModel(rPeer, store2, clock, LazysodiumCrypto, rProto2)
            val snap2 = consent2.snapshot()
            assertTrue(snap2.isAlwaysOnActive)
            assertTrue(snap2.peers.single().isAlwaysOn)
            assertTrue(snap2.peers.single().ackReceived)

            // Local close disables Always-On immediately.
            assertEquals(ReceiverErrorCode.NONE, consent2.closeWindow(sPeer.id, rVault, null, null))
            val snap3 = consent2.snapshot()
            assertFalse(snap3.isAlwaysOnActive)
            assertFalse(snap3.isAnyWindowOpen)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun relayedFeedModelPreservesMultipleMessagesExtractsOtpCaps50Expires24hAndRoundTrips() {
        var fakeWall = T
        var changeCalls = 0
        val feed = RelayedFeedModel(
            senderLabelLookup = { if (it == "10".repeat(16)) "Sender-1" else "Sender-2" },
            wallMsProvider = { fakeWall },
            onChanged = { changeCalls++ }
        )
        assertTrue(feed.items().isEmpty())

        // OTP extractor coverage.
        assertEquals("482910", extractOtpCode("OTP 482910 for login"))
        assertEquals("123456", extractOtpCode("G-123456 is your Google verification code."))
        assertEquals("938471", extractOtpCode("Txn 2026-12-12 Rs. 5000 debited, code 938471"))
        assertEquals("1234", extractOtpCode("PIN 1234"))
        assertEquals("87654321", extractOtpCode("Use 87654321 to verify"))
        assertNull(extractOtpCode("Hello world"))
        assertNull(extractOtpCode("Call 1234567890 or +15550199"))

        // Multiple distinct SMS delivered through real Protocol in the same Always-On window are all kept.
        val rVault = testKeyWrapper()
        val sVault = testKeyWrapper()
        val rStore = Memory()
        val sStore = Memory()
        val clock = Clock { ClockSample(fakeWall, fakeWall - T + 10_000L, "boot-1", true, true) }
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
        val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-1", "0".repeat(32)), sStore, LazysodiumCrypto)
        val rp = Pairing(PairQr(rPeer, rigOrigin, "Receiver-1", "0".repeat(32)), rStore, LazysodiumCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))

        val rProto = Protocol(rPeer, rVault, rStore, clock, LazysodiumCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)
        val grant = ReceiverWindows(rPeer, rVault, rStore, clock, LazysodiumCrypto, { fakeWall }).openAlwaysOn(sPeer.id)
        assertEquals("accept", sProto.verify("window", grant.blobHex.bytes()))
        val builder = MessageBuilder(sPeer, sVault, sStore, sProto, clock, LazysodiumCrypto)

        val texts = listOf(
            "OTP 482910",
            "G-123456 is your Google verification code.",
            "Txn 2026-12-12 Rs. 5000 debited, code 938471"
        )
        for ((idx, body) in texts.withIndex()) {
            fakeWall += idx * 1_000L
            val built = builder.build(rPeer.id, "BANK-$idx", body).request!!
            assertEquals("accept", rProto.receiveMessage(built.blobHex.bytes(), feed))
        }
        val current = feed.items()
        assertEquals(3, current.size)
        assertEquals(listOf("938471", "123456", "482910"), current.map { it.extractedCode })
        assertFalse(current.first().toString().contains("938471"))
        assertFalse(current.first().toString().contains("BANK"))

        // Snapshot encoding is deterministic and round-trips cleanly.
        val snapA = feed.encodeSnapshot()
        val snapB = feed.encodeSnapshot()
        assertEquals(snapA, snapB)
        val restored = RelayedFeedModel({ "Sender-1" }, { fakeWall })
        restored.restoreSnapshot(snapA)
        assertEquals(current, restored.items())
        assertThrows(IllegalArgumentException::class.java) { restored.restoreSnapshot("{invalid") }
        assertEquals(3, restored.items().size)

        // Cap at 50 items & expire at 24h.
        for (i in 1..55) {
            fakeWall += 10L
            val msg = ReceivedMessage(
                sPeer.id,
                "%032x".format(i + 100),
                "11".repeat(16),
                fakeWall,
                fakeWall + 300_000L,
                0,
                "ADDR".toByteArray(),
                "Msg $i code ${1000 + i}".toByteArray()
            )
            feed.accept(msg)
        }
        assertEquals(50, feed.items().size)
        assertEquals("Msg 55 code 1055", feed.items().first().bodyText)
        assertEquals("Msg 6 code 1006", feed.items().last().bodyText)

        // Advance to 1 ms before 24h expiry of the newest item -> newest still present; +1ms -> all expired.
        val lastReceived = feed.items().first().receivedAtMs
        fakeWall = lastReceived + 24 * 60 * 60_000L - 1L
        assertEquals(1, feed.items().size)
        fakeWall = lastReceived + 24 * 60 * 60_000L
        assertTrue(feed.items().isEmpty())

        // clearSender removes only the specified sender, clearAll removes all.
        val s2 = "30".repeat(16)
        feed.accept(ReceivedMessage(sPeer.id, "aa".repeat(16), "11".repeat(16), fakeWall, fakeWall + 60_000L, 0, "A".toByteArray(), "One 1111".toByteArray()))
        feed.accept(ReceivedMessage(s2, "bb".repeat(16), "11".repeat(16), fakeWall, fakeWall + 60_000L, 0, "B".toByteArray(), "Two 2222".toByteArray()))
        assertEquals(2, feed.items().size)
        feed.clearSender(sPeer.id)
        assertEquals(listOf(s2), feed.items().map { it.senderId })
        feed.clearAll()
        assertTrue(feed.items().isEmpty())
        assertTrue(changeCalls > 0)
    }

    @Test fun shorterTimedGrantDoesNotResurrectLongerTimedGrantAfterGrantLedgerPurge() {
        val rVault = testKeyWrapper()
        val sVault = testKeyWrapper()
        val rStore = Memory()
        val sStore = Memory()
        val clock = TestClock(ClockSample(T, 10_000L, "boot-1", true, true))
        val rPeer = generateIdentity("20".repeat(16), "receiver", rVault, LazysodiumCrypto)
        val sPeer = generateIdentity("10".repeat(16), "sender", sVault, LazysodiumCrypto)
        val sp = Pairing(PairQr(sPeer, rigOrigin, "Sender-1", "0".repeat(32)), sStore, LazysodiumCrypto)
        val rp = Pairing(PairQr(rPeer, rigOrigin, "Receiver-1", "0".repeat(32)), rStore, LazysodiumCrypto)
        val q1 = sp.start()
        val (q2, _) = rp.confirm(rp.inspect(q1.encode()).peer.fingerprint(LazysodiumCrypto))
        sp.confirm(sp.inspect(q2.encode()).peer.fingerprint(LazysodiumCrypto))
        rStore.atomic { it["label/${sPeer.id}"] = "Sender-1" }

        val rProto = Protocol(rPeer, rVault, rStore, clock, LazysodiumCrypto)
        val sProto = Protocol(sPeer, sVault, sStore, clock, LazysodiumCrypto)
        val consent = ConsentStateModel(rPeer, rStore, clock, LazysodiumCrypto, rProto)

        val sent = mutableListOf<SignalRequest>()
        val open24h = consent.openOrExtendWithAuthenticatedKeys(
            sPeer.id,
            MAX_TIMED_GRANT_MS,
            rVault,
            fakeApi(onSend = { sent.add(it) })
        )
        assertTrue(open24h.isSuccess)
        assertEquals("accept", sProto.verify("window", sent.single().blobHex.bytes()))
        assertTrue(consent.snapshot().isAnyWindowOpen)

        // Replace 24h (seq=1) with 5m (seq=2) at T+1s; do not deliver seq=2 to sender.
        clock.at(T + 1_000L)
        assertTrue(consent.openOrExtendWithAuthenticatedKeys(sPeer.id, 5 * 60_000L, rVault, fakeApi()).isSuccess)

        // Purge after seq=2 expires + 20m retention window (T+26m).
        val afterPurge = T + 26 * 60_000L
        clock.at(afterPurge)
        GrantLedger(rStore).purge(afterPurge)

        val snapAfterPurge = consent.snapshot()
        assertFalse(snapAfterPurge.isAnyWindowOpen)
        assertEquals(0, snapAfterPurge.openCount)
        assertFalse(snapAfterPurge.peers.single().isOpen)

        val msgUnderSeq1 = MessageBuilder(sPeer, sVault, sStore, sProto, clock, LazysodiumCrypto)
            .build(rPeer.id, "BANK", "STALE_SEQ1").request!!
        assertEquals("consent", rProto.verify("msg", msgUnderSeq1.blobHex.bytes()))
    }
}
