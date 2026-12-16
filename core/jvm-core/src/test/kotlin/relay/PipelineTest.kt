package relay

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PipelineTest {
    private val senderId get() = fixtures["peers"].asJsonObject["A"].asJsonObject["id_hex"].asString
    private val receiverId get() = fixtures["peers"].asJsonObject["R"].asJsonObject["id_hex"].asString

    private fun deterministicRandom(vararg arrays: ByteArray): SecureRandom = object : SecureRandom() {
        var idx = 0
        override fun nextBytes(bytes: ByteArray) {
            if (idx < arrays.size && arrays[idx].size == bytes.size) {
                arrays[idx++].copyInto(bytes)
            } else {
                super.nextBytes(bytes)
            }
        }
    }

    private fun openWindowPair(
        senderRig: Rig,
        receiverRig: Rig,
        durationMs: Long = 300_000L,
        grantId: ByteArray? = null
    ): Pair<ReceiverWindows, SignalRequest> {
        val random = if (grantId != null) deterministicRandom(grantId) else SecureRandom()
        val windows = ReceiverWindows(receiverRig.local, receiverRig.vault, receiverRig.store, receiverRig.clock, LazysodiumCrypto, { T }, random)
        val grant = windows.openOrExtend(senderRig.local.id, durationMs)
        assertEquals("accept", senderRig.core.verify("window", grant.blobHex.bytes()))
        assertTrue(senderRig.core.ready(receiverRig.local.id))
        return windows to grant
    }

    private fun setupConnectedPair(relay: MemoryRelay, senderRig: Rig, receiverRig: Rig): Pair<MemoryRelay.Client, MemoryRelay.Client> {
        val sClient = relay.Client()
        val rClient = relay.Client()
        val sRelId = sClient.enroll(relay.invitation("sender"), "10".repeat(32))
        val rRelId = rClient.enroll(relay.invitation("receiver"), "20".repeat(32))
        rClient.confirm(sRelId, Confirmation("ab".repeat(32), "11".repeat(16), "22".repeat(16)))
        sClient.confirm(rRelId, Confirmation("ab".repeat(32), "22".repeat(16), "11".repeat(16)))
        relay.approve(sRelId, rRelId)
        return sClient to rClient
    }

    @Test fun messageBuilderMatchesFixturePayloadAndEnforcesLifetimeAndTruncation() {
        val sender = Rig(who = "A")
        val receiver = Rig()
        val grantBytes = obj("open")["payload_hex"].asString.bytes().copyOfRange(2, 18)
        openWindowPair(sender, receiver, 300_000L, grantBytes)

        assertEquals(900_000L, DEFAULT_MSG_LIFETIME_MS)
        assertEquals(120_000L, MIN_MSG_LIFETIME_MS)
        assertEquals(900_000L, MAX_MSG_LIFETIME_MS)
        assertThrows(IllegalArgumentException::class.java) {
            MessageBuilder(sender.local, sender.vault, sender.store, sender.core, sender.clock, LazysodiumCrypto, MIN_MSG_LIFETIME_MS - 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessageBuilder(sender.local, sender.vault, sender.store, sender.core, sender.clock, LazysodiumCrypto, MAX_MSG_LIFETIME_MS + 1)
        }

        sender.clock.at(T + 1000)
        val msgId = ByteArray(16) { (32 + it).toByte() }
        val builder = MessageBuilder(sender.local, sender.vault, sender.store, sender.core, sender.clock, LazysodiumCrypto)
        val built = builder.buildInternal(receiverId, "DEMO", "Fixture ✓", 600_000L, msgId, "01".repeat(16))
        assertTrue(built.accepted)
        val rawBlob = built.request!!.blobHex.bytes()
        assertEquals(2, rawBlob[0].toInt())
        val inner = receiver.vault.useBox(receiver.local) { sk ->
            LazysodiumCrypto.boxSealOpen(rawBlob.copyOfRange(1, rawBlob.size), receiver.local.boxPk.bytes(), sk)!!
        }
        val payloadHex = inner.copyOfRange(0, inner.size - 64).hex()
        assertEquals(obj("msg")["payload_hex"].asString, payloadHex)

        // Cross-check Kotlin MessageBuilder deterministic payload + Ed25519 signature against independent libsodium C vectors.
        for ((name, life, textPair) in listOf(
            Triple("default_5m_message", 300_000L, "DEMO" to "Fixture ✓"),
            Triple("truncated_utf8_message", 600_000L, ("a".repeat(63) + "✓") to ("b".repeat(8191) + "✓"))
        )) {
            val (addr, body) = textPair
            val fixtureObj = obj(name)
            val expectedPayloadHex = fixtureObj["payload_hex"].asString
            val expectedSigHex = fixtureObj["sig_hex"].asString
            val fixtureMsgId = expectedPayloadHex.bytes().copyOfRange(34, 50)
            val kotlinBuilt = builder.buildInternal(receiverId, addr, body, life, fixtureMsgId, "02".repeat(16))
            assertTrue(kotlinBuilt.accepted)
            val kotlinSealed = kotlinBuilt.request!!.blobHex.bytes().let { it.copyOfRange(1, it.size) }
            val kotlinInner = receiver.vault.useBox(receiver.local) { sk ->
                LazysodiumCrypto.boxSealOpen(kotlinSealed, receiver.local.boxPk.bytes(), sk)!!
            }
            assertEquals(expectedPayloadHex + expectedSigHex, kotlinInner.hex())
            assertEquals("accept", receiver.core.receiveMessage(kotlinBuilt.request.blobHex.bytes()) { m ->
                assertEquals(if (name == "truncated_utf8_message") 3 else 0, m.flags)
            })
        }

        // Independent of grant expiry (e.g. 3m grant can emit a 10m message; receiver verifies created_at).
        val shortSender = Rig(who = "A")
        val shortReceiver = Rig()
        openWindowPair(shortSender, shortReceiver, durationMs = 180_000L)
        shortSender.clock.at(T + 10_000)
        val shortBuilder = MessageBuilder(shortSender.local, shortSender.vault, shortSender.store, shortSender.core, shortSender.clock, LazysodiumCrypto)
        val independent = shortBuilder.build(receiverId, "DEMO", "Independent lifetime", lifetimeMs = 600_000L)
        assertTrue(independent.accepted)
        assertEquals(T + 610_000L, independent.expiresAtMs)

        // Code-point UTF-8 boundary truncation flags (bit 0 = body, bit 1 = address) and invalid surrogate refusal.
        val truncBuilt = shortBuilder.build(receiverId, "a".repeat(63) + "✓", "b".repeat(8191) + "✓")
        assertTrue(truncBuilt.accepted)
        var capturedFlags = -1
        var capturedAddr = ""
        var capturedBody = ""
        assertEquals("accept", shortReceiver.core.receiveMessage(truncBuilt.request!!.blobHex.bytes()) { msg ->
            capturedFlags = msg.flags
            capturedAddr = msg.address.decodeToString()
            capturedBody = msg.body.decodeToString()
        })
        assertEquals(3, capturedFlags)
        assertEquals("a".repeat(63), capturedAddr)
        assertEquals("b".repeat(8191), capturedBody)

        val loneSurrogate = "\uD800"
        val badUtf8 = shortBuilder.build(receiverId, "DEMO", loneSurrogate)
        assertFalse(badUtf8.accepted)
        assertEquals("utf8", badUtf8.cause)
    }

    @Test fun messageBuilderRefusesWhenNoValidWindowHeld() {
        val sender = Rig(who = "A")
        val builder = MessageBuilder(sender.local, sender.vault, sender.store, sender.core, sender.clock, LazysodiumCrypto)
        val refused = builder.build(receiverId, "DEMO", "TEST 123456")
        assertFalse(refused.accepted)
        assertEquals("no_window", refused.cause)
    }

    @Test fun outboxStoresOnlySealedBlobsRetriesSameIdAndSurvivesNaturalExpiry() {
        val dir = Files.createTempDirectory("relay-outbox-persist")
        try {
            val store = FileState(dir, initialize = true)
            val sender = Rig(store = store, who = "A")
            val receiver = Rig()
            openWindowPair(sender, receiver, durationMs = 180_000L)

            val builder = MessageBuilder(sender.local, sender.vault, store, sender.core, sender.clock, LazysodiumCrypto)
            val outbox = Outbox(sender.local, builder, store, sender.core, backoffMs = { 5_000L })
            sender.clock.at(T + 10_000)
            val queued = outbox.capture(receiverId, "+15550100", "TEST 998877")
            assertTrue(queued.accepted)

            // Verify zero plaintext appears anywhere in persisted state.properties or outbox.properties.
            val rawStateBytes = Files.readAllBytes(dir.resolve("state.properties"))
            val rawState = rawStateBytes.copyOfRange(32, rawStateBytes.size).decodeToString()
            assertFalse(rawState.contains("998877"))
            assertFalse(rawState.contains("5550100"))
            val rawOutboxBytes = Files.readAllBytes(dir.resolve("outbox.properties"))
            val rawOutbox = rawOutboxBytes.copyOfRange(32, rawOutboxBytes.size).decodeToString()
            assertFalse(rawOutbox.contains("998877"))
            assertFalse(rawOutbox.contains("5550100"))
            assertTrue(rawOutbox.contains("outbox"))

            val now = longArrayOf(T + 185_000L)
            val relay = MemoryRelay { now[0] }
            val (sApi, rApi) = setupConnectedPair(relay, sender, receiver)

            // Wrap sender API to capture retried requests and inject a 429 then an IO outage, after natural grant expiry.
            val sentAttempts = mutableListOf<Pair<String, String>>()
            val flakyApi = object : DeviceApi by sApi {
                var failMode = "429"
                override fun send(signal: SignalRequest) {
                    sentAttempts.add(signal.clientMsgId to signal.blobHex)
                    when (failMode) {
                        "429" -> throw RelayHttpError(429)
                        "io" -> throw IOException("offline")
                        else -> sApi.send(SignalRequest(rApi.id!!, signal.kind, signal.clientMsgId, signal.blobHex))
                    }
                }
            }

            // Grant expired naturally at T+180s, window is now closed, yet previously captured blob retries until expires_at!
            sender.clock.at(T + 185_000L)
            assertFalse(sender.core.ready(receiverId))
            assertFalse(outbox.capture(receiverId, "DEMO", "late sms").accepted)

            val firstFlush = outbox.flush(flakyApi)
            assertEquals(0, firstFlush.sent)
            assertEquals(1, firstFlush.deferred)
            assertFalse(sender.core.isFailed)
            assertEquals(1, outbox.status(receiverId).queued)

            // Backoff active -> skipped before 5s passes.
            sender.clock.at(T + 187_000L)
            outbox.flush(flakyApi)
            assertEquals(1, sentAttempts.size)

            // After 5s backoff -> retries with IO error (still preserves exact blobHex & clientMsgId).
            flakyApi.failMode = "io"
            sender.clock.at(T + 190_000L)
            assertEquals(1, outbox.flush(flakyApi).deferred)
            assertEquals(2, sentAttempts.size)

            // Process restart within same boot: same blob & same client_msg_id retry and succeed once relay recovers.
            val restartedStore = FileState(dir)
            val restartedCore = Protocol(sender.local, sender.vault, restartedStore, sender.clock, LazysodiumCrypto)
            val restartedOutbox = Outbox(
                sender.local,
                MessageBuilder(sender.local, sender.vault, restartedStore, restartedCore, sender.clock, LazysodiumCrypto),
                restartedStore,
                restartedCore,
                backoffMs = { 5_000L }
            )
            flakyApi.failMode = "ok"
            sender.clock.at(T + 201_000L)
            val finalFlush = restartedOutbox.flush(flakyApi)
            assertEquals(1, finalFlush.sent)
            assertEquals(0, restartedOutbox.status(receiverId).queued)
            assertEquals(3, sentAttempts.size)
            assertEquals(1, sentAttempts.map { it.first }.toSet().size)
            assertEquals(1, sentAttempts.map { it.second }.toSet().size)

            // Receiver sync delivers the pre-expiry SMS cleanly with buffer wipe.
            val received = mutableListOf<String>()
            val rPipeline = ReceiverPipeline(rApi, receiver.core)
            val sync = rPipeline.sync { msg ->
                received.add(msg.address.decodeToString() + ":" + msg.body.decodeToString())
            }
            assertEquals(1, sync.delivered)
            assertEquals(listOf("+15550100:TEST 998877"), received)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun outboxCap50RefusesToBuildCountsDropsAnd429ExpiresNaturally() {
        val calls = AtomicInteger(0)
        val sender = Rig(who = "A")
        val countingVault = object : KeyWrapper by sender.vault {
            override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T {
                calls.incrementAndGet()
                return sender.vault.useSigning(peer, operation)
            }
        }
        val core = Protocol(sender.local, countingVault, sender.store, sender.clock, LazysodiumCrypto)
        val receiver = Rig()
        val grant = ReceiverWindows(receiver.local, receiver.vault, receiver.store, receiver.clock, LazysodiumCrypto, { T })
            .openOrExtend(sender.local.id, 900_000L)
        assertEquals("accept", core.verify("window", grant.blobHex.bytes()))
        assertTrue(core.ready(receiverId))
        calls.set(0)

        val builder = MessageBuilder(sender.local, countingVault, sender.store, core, sender.clock, LazysodiumCrypto)
        val outbox = Outbox(sender.local, builder, sender.store, core, backoffMs = { 10_000L })

        for (i in 1..OUTBOX_CAP_PER_RECEIVER) {
            assertTrue("entry $i", outbox.capture(receiverId, "DEMO", "TEST $i").accepted)
        }
        val signCallsAtCap = calls.get()
        assertEquals(50, signCallsAtCap)

        // 51st must fail closed BEFORE calling vault/sealing, increment dropped, and expose in status.
        val over = outbox.capture(receiverId, "DEMO", "TEST 51")
        assertFalse(over.accepted)
        assertEquals("outbox_full", over.cause)
        assertEquals(signCallsAtCap, calls.get())
        assertEquals(OutboxStatus(50, 1L, protocolFailed = false), outbox.status(receiverId))

        // HTTP 429 keeps entry backed off until natural expires_at, then purges cleanly without dropping cap count.
        val relay = MemoryRelay { sender.clock.now.wall }
        val (sApi, _) = setupConnectedPair(relay, sender, receiver)
        val always429 = object : DeviceApi by sApi {
            override fun send(signal: SignalRequest): Unit = throw RelayHttpError(429)
        }
        val f1 = outbox.flush(always429)
        assertEquals(50, f1.deferred)
        assertEquals(50, outbox.status(receiverId).queued)

        sender.clock.at(T + DEFAULT_MSG_LIFETIME_MS)
        val f2 = outbox.flush(always429)
        assertEquals(50, f2.purged)
        assertEquals(OutboxStatus(0, 1L, protocolFailed = false), outbox.status(receiverId))
    }

    @Test fun allSevenOutboxDeletionEventsPurgeEntriesImmediately() {
        fun preparedScenario(): Triple<Rig, Rig, Outbox> {
            val sender = Rig(who = "A")
            val receiver = Rig()
            val (windows, _) = openWindowPair(sender, receiver, 600_000L)
            val builder = MessageBuilder(sender.local, sender.vault, sender.store, sender.core, sender.clock, LazysodiumCrypto)
            val outbox = Outbox(sender.local, builder, sender.store, sender.core)
            assertTrue(outbox.capture(receiverId, "DEMO", "TEST 1").accepted)
            assertEquals(1, outbox.status(receiverId).queued)
            // Keep ReceiverWindows seq high-water mark stored cleanly in receiver; attach to test via helper.
            sender.store.atomic { s -> s["test-next-seq"] = windows.javaClass.simpleName }
            return Triple(sender, receiver, outbox)
        }

        // 1. Signed close deletes unsent entries for that receiver.
        run {
            val s = Rig(who = "A"); val r = Rig()
            val (windows, _) = openWindowPair(s, r, 600_000L)
            val outbox = Outbox(s.local, MessageBuilder(s.local, s.vault, s.store, s.core, s.clock, LazysodiumCrypto), s.store, s.core)
            assertTrue(outbox.capture(receiverId, "DEMO", "TEST").accepted)
            r.clock.at(T + 10_000); s.clock.at(T + 10_000)
            val closeReq = windows.close(s.local.id)
            assertEquals("accept", s.core.verify("window", closeReq.blobHex.bytes()))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 2. Control close deletes unsent entries for that receiver.
        run {
            val (s, _, outbox) = preparedScenario()
            assertTrue(s.core.control(Control("1".repeat(32), "close", receiverId, T + 1_000)))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 3. Peer revoked deletes unsent entries for that receiver.
        run {
            val (s, _, outbox) = preparedScenario()
            assertTrue(s.core.control(Control("2".repeat(32), "peer_revoked", receiverId, T + 1_000)))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 4. Unpair deletes unsent entries (both direct local unpair and relay unpair -> peer_revoked).
        run {
            val (s, _, outbox) = preparedScenario()
            assertTrue(s.core.unpair(receiverId))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 5. Temporary loss of SMS role or automatic time pauses without deleting queued outbox entries; resumes once restored.
        run {
            val (s, r, outbox) = preparedScenario()
            val relay = MemoryRelay { s.clock.now.wall }
            val (sApi, rApi) = setupConnectedPair(relay, s, r)
            val routedApi = object : DeviceApi by sApi {
                override fun send(signal: SignalRequest) =
                    sApi.send(SignalRequest(rApi.id!!, signal.kind, signal.clientMsgId, signal.blobHex))
            }
            s.clock.now = s.clock.now.copy(hasRole = false)
            assertFalse(s.core.ready(receiverId))
            assertEquals("clock_or_role", outbox.capture(receiverId, "DEMO", "PAUSED").cause)
            assertEquals(0, outbox.flush(routedApi).sent)
            assertEquals(1, outbox.status(receiverId).queued)

            s.clock.now = s.clock.now.copy(hasRole = true)
            assertTrue(s.core.ready(receiverId))
            assertEquals(1, outbox.status(receiverId).queued)

            s.clock.now = s.clock.now.copy(automatic = false)
            assertFalse(s.core.ready(receiverId))
            assertEquals(1, outbox.status(receiverId).queued)
            s.clock.now = s.clock.now.copy(automatic = true)
            assertTrue(s.core.ready(receiverId))
            assertEquals(1, outbox.flush(routedApi).sent)
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 6. Clock-jump rejection deletes all unsent outbox entries.
        run {
            val (s, _, outbox) = preparedScenario()
            s.clock.now = s.clock.now.copy(wall = s.clock.now.wall + 2_001L)
            assertFalse(s.core.ready(receiverId))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 7a. Boot-id change in same process deletes unsent outbox entries.
        run {
            val (s, _, outbox) = preparedScenario()
            s.clock.now = s.clock.now.copy(boot = "boot-2", elapsed = 100L)
            assertFalse(s.core.ready(receiverId))
            assertEquals(0, outbox.status(receiverId).queued)
        }

        // 7b. Boot-id change across process restart deletes persisted entries storing old bootId.
        run {
            val dir = Files.createTempDirectory("relay-boot-restart")
            try {
                val store1 = FileState(dir, true)
                val s = Rig(store1, who = "A"); val r = Rig()
                openWindowPair(s, r, 600_000L)
                val outbox1 = Outbox(s.local, MessageBuilder(s.local, s.vault, store1, s.core, s.clock, LazysodiumCrypto), store1, s.core)
                assertTrue(outbox1.capture(receiverId, "DEMO", "TEST reboot").accepted)

                val store2 = FileState(dir)
                val newClock = TestClock(ClockSample(T + 5_000L, 50L, "boot-restarted", true, true))
                val core2 = Protocol(s.local, s.vault, store2, newClock, LazysodiumCrypto)
                val outbox2 = Outbox(s.local, MessageBuilder(s.local, s.vault, store2, core2, newClock, LazysodiumCrypto), store2, core2)
                assertEquals(0, outbox2.status(receiverId).queued)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }

    private data class LivePair(
        val relay: MemoryRelay,
        val sClient: MemoryRelay.Client,
        val rClient: MemoryRelay.Client,
        val sPeer: Peer,
        val rPeer: Peer,
        val sVault: FakeVault,
        val rVault: FakeVault,
        val sStore: Memory,
        val rStore: Memory,
        val sClock: TestClock,
        val rClock: TestClock,
        val sCore: Protocol,
        val rCore: Protocol,
        val windows: ReceiverWindows
    )

    private fun createLiveEnrolledPair(nowRef: LongArray): LivePair {
        val relay = MemoryRelay { nowRef[0] }
        val sClient = relay.Client()
        val rClient = relay.Client()
        val sId = sClient.enroll(relay.invitation("sender"), "10".repeat(32))
        val rId = rClient.enroll(relay.invitation("receiver"), "20".repeat(32))

        val sVault = FakeVault()
        val rVault = FakeVault()
        val sPeer = generateIdentity(sId, "sender", sVault, LazysodiumCrypto)
        val rPeer = generateIdentity(rId, "receiver", rVault, LazysodiumCrypto)
        val sStore = Memory()
        val rStore = Memory()
        val sClock = TestClock(ClockSample(nowRef[0], 10_000L, "boot-1", true, true))
        val rClock = TestClock(ClockSample(nowRef[0], 10_000L, "boot-1", true, true))
        val sCore = Protocol(sPeer, sVault, sStore, sClock, LazysodiumCrypto)
        val rCore = Protocol(rPeer, rVault, rStore, rClock, LazysodiumCrypto)

        val origin = "https://relay.invalid"
        val sPairing = Pairing(PairQr(sPeer, origin, "Sender1", "0".repeat(32)), sStore, LazysodiumCrypto)
        val rPairing = Pairing(PairQr(rPeer, origin, "Receiver1", "0".repeat(32)), rStore, LazysodiumCrypto)
        val reqQr = sPairing.start()
        val scannedByR = rPairing.inspect(reqQr.encode())
        val (respQr, rConfirm) = rPairing.confirm(scannedByR.peer.fingerprint)
        val scannedByS = sPairing.inspect(respQr.encode())
        val (_, sConfirm) = sPairing.confirm(scannedByS.peer.fingerprint)
        rClient.confirm(sId, rConfirm)
        sClient.confirm(rId, sConfirm)
        relay.approve(sId, rId)

        val windows = ReceiverWindows(rPeer, rVault, rStore, rClock, LazysodiumCrypto, { nowRef[0] })
        return LivePair(relay, sClient, rClient, sPeer, rPeer, sVault, rVault, sStore, rStore, sClock, rClock, sCore, rCore, windows)
    }

    @Test fun endToEndReceiverPipelineHandlesAllSevenOutcomesAndZeroesPlaintext() {
        // 1. Accepted + buffer wipe + one-shot sink + replay-only persistence.
        run {
            val now = longArrayOf(T)
            val env = createLiveEnrolledPair(now)
            val grantReq = env.windows.openOrExtend(env.sPeer.id, 300_000L)
            env.rClient.send(grantReq)
            env.sClient.list().blobs.single().let {
                val sig = env.sClient.fetch(it)
                assertEquals("accept", env.sCore.verify("window", sig.blobHex.bytes()))
                env.sClient.ack(it.id)
            }

            val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
            val outbox = Outbox(env.sPeer, builder, env.sStore, env.sCore)
            assertTrue(outbox.capture(env.rPeer.id, "+15550199", "OTP 482910").accepted)
            assertEquals(1, outbox.flush(env.sClient).sent)

            var capturedMsg: ReceivedMessage? = null
            var seenText = ""
            val calls = AtomicInteger(0)
            val rPipeline = ReceiverPipeline(env.rClient, env.rCore)
            val res = rPipeline.sync { msg ->
                calls.incrementAndGet()
                capturedMsg = msg
                seenText = msg.address.decodeToString() + "=" + msg.body.decodeToString()
            }
            assertEquals(1, res.delivered)
            assertEquals(1, calls.get())
            assertEquals("+15550199=OTP 482910", seenText)
            assertTrue(capturedMsg!!.address.all { it == 0.toByte() })
            assertTrue(capturedMsg.body.all { it == 0.toByte() })
            assertTrue(env.rClient.list().blobs.isEmpty())
            val persisted = env.rStore.atomic { it.toMap() }
            assertFalse(persisted.values.any { it.contains("482910") || it.contains("5550199") })
            assertTrue(persisted.keys.any { it.startsWith("seen/") })
        }

        // 2. Closed window + 3. Expired window + 4. Replayed messageId.
        run {
            val now = longArrayOf(T)
            val env = createLiveEnrolledPair(now)
            val grantReq = env.windows.openOrExtend(env.sPeer.id, 120_000L)
            env.rClient.send(grantReq)
            env.sClient.list().blobs.single().let {
                assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
                env.sClient.ack(it.id)
            }

            val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
            now[0] = T + 10_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
            val firstReq = builder.buildInternal(env.rPeer.id, "DEMO", "FIRST 111", 300_000L, ByteArray(16) { 7 }, "c1".repeat(16)).request!!
            val replayReq = SignalRequest(env.rPeer.id, SignalKind.MSG, "c2".repeat(16), firstReq.blobHex)
            env.sClient.send(firstReq)
            env.sClient.send(replayReq)

            // Receiver closes at T+20s unseen by sender; sender builds at T+21s -> rejected "consent" unseen.
            now[0] = T + 20_000L; env.rClock.at(now[0])
            env.windows.close(env.sPeer.id)
            now[0] = T + 21_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
            env.sClient.send(builder.build(env.rPeer.id, "DEMO", "AFTER_CLOSE").request!!)

            val delivered = mutableListOf<String>()
            val sync = ReceiverPipeline(env.rClient, env.rCore).sync { m -> delivered.add(m.body.decodeToString()) }
            assertEquals(1, sync.delivered)
            assertEquals(2, sync.rejected)
            assertEquals(listOf("FIRST 111"), delivered)

            // Expired grant: open new 100s grant, then clock passes expiry -> sender refuses build & expired upload rejected.
            now[0] = T + 30_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
            val secondWindows = ReceiverWindows(env.rPeer, env.rVault, env.rStore, env.rClock, LazysodiumCrypto, { now[0] })
            val expGrant = secondWindows.openOrExtend(env.sPeer.id, 100_000L)
            env.rClient.send(expGrant)
            env.sClient.list().blobs.single().let {
                assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
                env.sClient.ack(it.id)
            }
            val expGrantId = ByteBuffer.wrap(
                LazysodiumCrypto.boxSealOpen(
                    expGrant.blobHex.bytes().copyOfRange(1, 187),
                    env.sPeer.boxPk.bytes(),
                    env.sVault.useBox(env.sPeer) { sk -> sk.copyOf() }
                )!!
            ).let { buf -> ByteArray(16).also { buf.position(2); buf.get(it) } }.hex()

            now[0] = T + 130_001L; env.sClock.at(now[0]); env.rClock.at(now[0])
            assertFalse(builder.build(env.rPeer.id, "DEMO", "EXPIRED").accepted)
            val latePayload = ByteBuffer.allocate(105 + 4 + 4).apply {
                put(2).put(1).put(env.sPeer.id.bytes()).put(env.rPeer.id.bytes())
                put("d".repeat(32).bytes()).put(expGrantId.bytes())
                putLong(now[0]).putLong(now[0] + 300_000L)
                put(env.rPeer.fingerprint.bytes()).put(0).putShort(4).put("DEMO".toByteArray()).putInt(4).put("LATE".toByteArray())
            }.array()
            val lateSig = env.sVault.useSigning(env.sPeer) { sk -> LazysodiumCrypto.signDetached(domain("msg") + latePayload, sk) }
            val lateBlob = byteArrayOf(2) + LazysodiumCrypto.boxSeal(latePayload + lateSig, env.rPeer.boxPk.bytes())
            env.sClient.send(SignalRequest(env.rPeer.id, SignalKind.MSG, "e1".repeat(16), lateBlob.hex()))
            var expDelivered = 0
            val expRes = ReceiverPipeline(env.rClient, env.rCore).sync { expDelivered++ }
            assertEquals(0, expDelivered)
            assertEquals(1, expRes.rejected)
        }

        // 5. Tampered + 6. Wrong-recipient + 7. Revoked-peer (real relay control end-to-end) + transient network errors.
        run {
            val now = longArrayOf(T)
            val env = createLiveEnrolledPair(now)
            val grantReq = env.windows.openOrExtend(env.sPeer.id, 300_000L)
            env.rClient.send(grantReq)
            env.sClient.list().blobs.single().let {
                assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
                env.sClient.ack(it.id)
            }
            val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
            val msgReq = builder.build(env.rPeer.id, "DEMO", "TAMPER TEST").request!!

            // Tampered ciphertext wrapped in a proxy fetch response.
            val tamperedBlob = msgReq.blobHex.bytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }.hex()
            env.sClient.send(SignalRequest(env.rPeer.id, SignalKind.MSG, "f1".repeat(16), tamperedBlob))

            // Wrong-recipient blob injected on wire.
            val wrongVault = FakeVault()
            val wrongPeer = generateIdentity("b".repeat(32), "receiver", wrongVault, LazysodiumCrypto)
            val wrongSealed = byteArrayOf(2) + LazysodiumCrypto.boxSeal(ByteArray(170), wrongPeer.boxPk.bytes())
            env.sClient.send(SignalRequest(env.rPeer.id, SignalKind.MSG, "f2".repeat(16), wrongSealed.hex()))

            var delivered = 0
            val rPipeline = ReceiverPipeline(env.rClient, env.rCore)
            val badRes = rPipeline.sync { delivered++ }
            assertEquals(0, delivered)
            assertEquals(2, badRes.rejected)

            // Transient HTTP / IO errors keep Protocol.isFailed == false.
            val failingApi = object : DeviceApi by env.rClient {
                override fun list(): MailList = throw IOException("transient relay outage")
            }
            val offlineRes = ReceiverPipeline(failingApi, env.rCore).sync { delivered++ }
            assertFalse(offlineRes.protocolFailed)
            assertFalse(env.rCore.isFailed)

            // Queue a valid message, then revoke sender -> relay drops queued row & emits real peer_revoked control.
            val outbox = Outbox(env.sPeer, builder, env.sStore, env.sCore)
            assertTrue(outbox.capture(env.rPeer.id, "DEMO", "QUEUED BEFORE REVOKE").accepted)
            val validQueued = builder.build(env.rPeer.id, "DEMO", "ON RELAY").request!!
            env.sClient.send(validQueued)
            assertEquals(1, env.rClient.list().blobs.size)

            env.relay.revoke(env.sPeer.id)
            val afterRevoke = rPipeline.sync { delivered++ }
            assertEquals(0, afterRevoke.delivered)
            assertTrue(env.rClient.list().blobs.isEmpty())
            assertTrue(env.rClient.list().controls.isEmpty()) // peer_revoked was applied durably & control-acked!
            assertEquals("pin", env.rCore.verify("msg", validQueued.blobHex.bytes()))
            assertEquals(401, assertThrows(RelayHttpError::class.java) { env.sClient.list() }.status)
        }

        // 8. Unpair on relay delivers peer_revoked to sender and purges outbox via syncAndFlush.
        run {
            val now = longArrayOf(T)
            val env = createLiveEnrolledPair(now)
            env.rClient.send(env.windows.openOrExtend(env.sPeer.id, 300_000L))
            env.sClient.list().blobs.single().let {
                assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
                env.sClient.ack(it.id)
            }
            val outbox = Outbox(env.sPeer, MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto), env.sStore, env.sCore)
            assertTrue(outbox.capture(env.rPeer.id, "DEMO", "UNPAIR QUEUED").accepted)
            assertEquals(1, outbox.status(env.rPeer.id).queued)
            env.relay.unpair(env.sPeer.id, env.rPeer.id)
            val flushRes = outbox.syncAndFlush(env.sClient)
            assertEquals(0, flushRes.sent)
            assertEquals(0, outbox.status(env.rPeer.id).queued)
            assertTrue(env.sClient.list().controls.isEmpty())
            assertFalse(env.sCore.ready(env.rPeer.id))
        }
    }

    @Test fun flushDeletesPermanentClientErrorsAndRetriesOnlyTransientFailures() {
        val now = longArrayOf(T)
        val env = createLiveEnrolledPair(now)
        env.rClient.send(env.windows.openOrExtend(env.sPeer.id, 300_000L))
        env.sClient.list().blobs.single().let {
            assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
            env.sClient.ack(it.id)
        }
        val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
        val outbox = Outbox(env.sPeer, builder, env.sStore, env.sCore, backoffMs = { 1_000L })

        val permanentStatuses = listOf(400, 401, 403, 404, 409, 410, 413)
        var expectedPermCount = 0L
        for (status in permanentStatuses) {
            val captured = outbox.capture(env.rPeer.id, "DEMO", "PERM-$status")
            assertTrue(captured.accepted)
            val permApi = object : DeviceApi by env.sClient {
                override fun send(signal: SignalRequest) { throw RelayHttpError(status) }
            }
            val res = outbox.flush(permApi)
            expectedPermCount++
            assertEquals(0, res.sent)
            assertEquals(0, res.deferred)
            assertEquals(1, res.permanentFailed)
            assertFalse(res.failedStorage)
            val st = outbox.status(env.rPeer.id)
            assertEquals(0, st.queued)
            assertEquals(expectedPermCount, st.permanentFailures)

            // Confirm entry is permanently deleted and never retried.
            var retried = 0
            val countApi = object : DeviceApi by env.sClient {
                override fun send(signal: SignalRequest) { retried++; env.sClient.send(signal) }
            }
            assertEquals(0, outbox.flush(countApi).sent)
            assertEquals(0, retried)
        }

        val transientErrors: List<() -> Nothing> = listOf(
            { throw RelayHttpError(408) },
            { throw RelayHttpError(429) },
            { throw RelayHttpError(500) },
            { throw RelayHttpError(503) },
            { throw IOException("transient socket reset") }
        )
        for ((idx, errFactory) in transientErrors.withIndex()) {
            val captured = outbox.capture(env.rPeer.id, "DEMO", "TRANS-$idx")
            assertTrue(captured.accepted)
            val transientApi = object : DeviceApi by env.sClient {
                override fun send(signal: SignalRequest) { errFactory() }
            }
            val first = outbox.flush(transientApi)
            assertEquals(0, first.sent)
            assertEquals(1, first.deferred)
            assertEquals(0, first.permanentFailed)
            assertEquals(1, outbox.status(env.rPeer.id).queued)
            assertEquals(expectedPermCount, outbox.status(env.rPeer.id).permanentFailures)

            // Before backoff elapses, do not resend; once elapsed passes backoff, retry same clientMsgId.
            val sentIds = mutableListOf<String>()
            val recoverApi = object : DeviceApi by env.sClient {
                override fun send(signal: SignalRequest) {
                    sentIds.add(signal.clientMsgId)
                    env.sClient.send(signal)
                }
            }
            assertEquals(0, outbox.flush(recoverApi).sent)
            assertTrue(sentIds.isEmpty())

            now[0] += 2_000L
            env.sClock.at(now[0])
            val recovered = outbox.flush(recoverApi)
            assertEquals(1, recovered.sent)
            assertEquals(0, recovered.deferred)
            assertEquals(0, recovered.permanentFailed)
            assertEquals(listOf(captured.clientMsgId!!), sentIds)
            assertEquals(0, outbox.status(env.rPeer.id).queued)
        }
    }

    @Test fun throwingPlaintextSinkCountsSinkFailedAcksBlobAndContinues() {
        val now = longArrayOf(T)
        val env = createLiveEnrolledPair(now)
        env.rClient.send(env.windows.openOrExtend(env.sPeer.id, 300_000L))
        env.sClient.list().blobs.single().let {
            assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
            env.sClient.ack(it.id)
        }
        val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
        val m1 = builder.build(env.rPeer.id, "DEMO", "FIRST-OK").request!!
        now[0] += 100L; env.sClock.at(now[0]); env.rClock.at(now[0])
        val m2 = builder.build(env.rPeer.id, "DEMO", "SECOND-THROWS").request!!
        now[0] += 100L; env.sClock.at(now[0]); env.rClock.at(now[0])
        val m3 = builder.build(env.rPeer.id, "DEMO", "THIRD-OK").request!!
        env.sClient.send(m1)
        env.sClient.send(m2)
        env.sClient.send(m3)

        val delivered = mutableListOf<String>()
        var leakedMsg: ReceivedMessage? = null
        val syncRes = ReceiverPipeline(env.rClient, env.rCore).sync { msg ->
            val body = msg.body.decodeToString()
            if (body == "SECOND-THROWS") {
                leakedMsg = msg
                throw RuntimeException("SENSITIVE_BODY_SECOND-THROWS")
            }
            delivered.add(body)
        }
        assertEquals(2, syncRes.delivered)
        assertEquals(0, syncRes.acksAccepted)
        assertEquals(0, syncRes.rejected)
        assertEquals(1, syncRes.sinkFailed)
        assertEquals(0, syncRes.deferred)
        assertFalse(syncRes.protocolFailed)
        assertFalse(env.rCore.isFailed)
        assertEquals(listOf("FIRST-OK", "THIRD-OK"), delivered)
        assertTrue(env.rClient.list().blobs.isEmpty())
        assertNotNull(leakedMsg)
        val leakedRef = leakedMsg!!
        assertTrue(leakedRef.address.all { it == 0.toByte() })
        assertTrue(leakedRef.body.all { it == 0.toByte() })

        // Delivery is at-most-once: replay record already committed, so re-delivery is rejected as replay.
        assertEquals("replay", env.rCore.receiveMessage(m2.blobHex.bytes()) { fail("must not fire on replay") })

        // Verify Throwable (non-Exception Error) from sink is also isolated cleanly.
        now[0] += 100L; env.sClock.at(now[0]); env.rClock.at(now[0])
        val m4 = builder.build(env.rPeer.id, "DEMO", "FOURTH-ERROR").request!!
        var errMsg: ReceivedMessage? = null
        val verdict = env.rCore.receiveMessage(m4.blobHex.bytes()) { msg ->
            errMsg = msg
            throw AssertionError("SENSITIVE_ERROR")
        }
        assertEquals("sink_failed", verdict)
        assertFalse(env.rCore.isFailed)
        val errRef = errMsg!!
        assertTrue(errRef.address.all { it == 0.toByte() })
        assertTrue(errRef.body.all { it == 0.toByte() })
    }

    @Test fun splitVaultAllowsBoxDecryptWithoutSigningKeyAllowsLocalCloseAndFlagsMissingKey() {
        val now = longArrayOf(T)
        val env = createLiveEnrolledPair(now)

        // 1. Open window -> sender builds message while receiver's signing key is gated by auth,
        //    proving receiver box decryption (useBox) succeeds without touching the signing key (useSigning).
        env.rClient.send(env.windows.openOrExtend(env.sPeer.id, 300_000L))
        env.sClient.list().blobs.single().let {
            assertEquals("accept", env.sCore.verify("window", env.sClient.fetch(it).blobHex.bytes()))
            env.sClient.ack(it.id)
        }
        val gatedVault = object : KeyWrapper by env.rVault {
            override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T =
                throw SigningAuthRequiredException("User authentication required for signing key")
        }
        val lockedReceiverCore = Protocol(env.rPeer, gatedVault, env.rStore, env.rClock, LazysodiumCrypto)
        val builder = MessageBuilder(env.sPeer, env.sVault, env.sStore, env.sCore, env.sClock, LazysodiumCrypto)
        val msg = builder.build(env.rPeer.id, "DEMO", "UNLOCKED_BOX_ONLY").request!!
        var delivered = ""
        assertEquals("accept", lockedReceiverCore.receiveMessage(msg.blobHex.bytes()) { delivered = it.body.decodeToString() })
        assertEquals("UNLOCKED_BOX_ONLY", delivered)
        assertFalse(lockedReceiverCore.isFailed)

        // 2. Local close of ledger succeeds without touching any wrapping key (Q2),
        //    even when signing is auth-gated or invalidated.
        val gatedWindows = ReceiverWindows(env.rPeer, gatedVault, env.rStore, env.rClock, LazysodiumCrypto, { now[0] })
        now[0] += 1_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
        val afterLocalCloseMsg = builder.build(env.rPeer.id, "DEMO", "AFTER_LOCAL_CLOSE").request!!
        gatedWindows.closeLocal(env.sPeer.id)
        now[0] += 1_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
        val lateMsg = builder.build(env.rPeer.id, "DEMO", "TOO_LATE").request!!
        assertEquals("accept", lockedReceiverCore.receiveMessage(afterLocalCloseMsg.blobHex.bytes()) {})
        assertEquals("consent", lockedReceiverCore.receiveMessage(lateMsg.blobHex.bytes()) {})

        // 3. KeyMissingException drives Protocol into permanent isFailed + isRepairRequired (K2).
        var simulateMissing = false
        val flakedSenderVault = object : KeyWrapper by env.sVault {
            override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T =
                if (simulateMissing) throw KeyMissingException("Signing alias missing")
                else env.sVault.useSigning(peer, operation)
            override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T =
                if (simulateMissing) throw KeyMissingException("Box alias missing")
                else env.sVault.useBox(peer, operation)
        }
        val brokenSender = Protocol(env.sPeer, flakedSenderVault, env.sStore, env.sClock, LazysodiumCrypto)
        now[0] += 1_000L; env.sClock.at(now[0]); env.rClock.at(now[0])
        assertEquals("accept", brokenSender.verify("window", env.windows.openOrExtend(env.sPeer.id, 300_000L).blobHex.bytes()))
        assertTrue(brokenSender.ready(env.rPeer.id))
        simulateMissing = true
        val brokenBuilder = MessageBuilder(env.sPeer, flakedSenderVault, env.sStore, brokenSender, env.sClock, LazysodiumCrypto)
        val built = brokenBuilder.build(env.rPeer.id, "DEMO", "NO_KEY")
        assertFalse(built.accepted)
        assertEquals("key_missing", built.cause)
        assertTrue(brokenSender.isFailed)
        assertTrue(brokenSender.isRepairRequired)

        val brokenReceiver = Protocol(env.rPeer, flakedSenderVault, env.rStore, env.rClock, LazysodiumCrypto)
        assertEquals("storage_or_key", brokenReceiver.verify("msg", msg.blobHex.bytes()))
        assertTrue(brokenReceiver.isFailed)
        assertTrue(brokenReceiver.isRepairRequired)
    }

    @Test fun boundedReaderReplacesReadNBytes() {
        val exact = ByteArray(1_048_576) { 0x41 }
        assertArrayEquals(exact, readBoundedBytes(ByteArrayInputStream(exact), 1_048_576))
        val over = ByteArray(1_048_577) { 0x41 }
        assertThrows(IllegalArgumentException::class.java) {
            readBoundedBytes(ByteArrayInputStream(over), 1_048_576)
        }
    }

    @Test fun alwaysOnSurvivesSenderRestartRebootAndNtpJumpAndDeliversMultiSmsToRelayedFeed() {
        val sDir = Files.createTempDirectory("relay-ao-sender")
        val rDir = Files.createTempDirectory("relay-ao-receiver")
        try {
            val now = longArrayOf(T)
            val relay = MemoryRelay { now[0] }
            val sClient = relay.Client()
            val rClient = relay.Client()
            val sId = sClient.enroll(relay.invitation("sender"), "10".repeat(32))
            val rId = rClient.enroll(relay.invitation("receiver"), "20".repeat(32))

            val sVault = FakeVault()
            val rVault = FakeVault()
            val sPeer = generateIdentity(sId, "sender", sVault, LazysodiumCrypto)
            val rPeer = generateIdentity(rId, "receiver", rVault, LazysodiumCrypto)
            val sStore1 = FileState(sDir, initialize = true)
            val rStore = FileState(rDir, initialize = true)
            val sClock = TestClock(ClockSample(now[0], 10_000L, "boot-1", true, true))
            val rClock = TestClock(ClockSample(now[0], 10_000L, "boot-1", true, true))
            val sCore1 = Protocol(sPeer, sVault, sStore1, sClock, LazysodiumCrypto)
            val rCore = Protocol(rPeer, rVault, rStore, rClock, LazysodiumCrypto)

            val origin = "https://relay.invalid"
            val sPairing = Pairing(PairQr(sPeer, origin, "Sender1", "0".repeat(32)), sStore1, LazysodiumCrypto)
            val rPairing = Pairing(PairQr(rPeer, origin, "Receiver1", "0".repeat(32)), rStore, LazysodiumCrypto)
            val reqQr = sPairing.start()
            val scannedByR = rPairing.inspect(reqQr.encode())
            val (respQr, rConfirm) = rPairing.confirm(scannedByR.peer.fingerprint)
            val scannedByS = sPairing.inspect(respQr.encode())
            val (_, sConfirm) = sPairing.confirm(scannedByS.peer.fingerprint)
            rClient.confirm(sId, rConfirm)
            sClient.confirm(rId, sConfirm)
            relay.approve(sId, rId)

            val consent = ConsentStateModel(rPeer, rStore, rClock, LazysodiumCrypto, rCore)
            assertTrue(consent.openAlwaysOnWithAuthenticatedKeys(sId, rVault, rClient).isSuccess)

            // Delayed sender sync 15m later still accepts Always-On.
            now[0] += 15 * 60_000L
            sClock.at(now[0]); rClock.at(now[0])
            sClient.list().blobs.single().let {
                assertEquals("accept", sCore1.verify("window", sClient.fetch(it).blobHex.bytes()))
                sClient.ack(it.id)
            }
            sClient.send(sCore1.readinessSignal(rId)!!)
            val feed = RelayedFeedModel({ "Sender1" }, { now[0] })
            assertEquals(1, ReceiverPipeline(rClient, rCore).sync(feed).acksAccepted)
            assertTrue(consent.snapshot(now[0]).peers.single().ackReceived)

            // Sender process death + reboot + >2s NTP wall-clock jump.
            now[0] += 12_000L
            val rebootClock = TestClock(ClockSample(now[0], 50L, "boot-2", true, true))
            val sStore2 = FileState(sDir)
            val sCore2 = Protocol(sPeer, sVault, sStore2, rebootClock, LazysodiumCrypto)
            assertTrue(sCore2.ready(rId))
            rebootClock.now = rebootClock.now.copy(wall = now[0] + 8_000L)
            now[0] += 8_000L
            rClock.at(now[0])
            assertTrue(sCore2.ready(rId))

            val builder = MessageBuilder(sPeer, sVault, sStore2, sCore2, rebootClock, LazysodiumCrypto)
            val outbox = Outbox(sPeer, builder, sStore2, sCore2)
            assertTrue(outbox.capture(rId, "BANK", "First OTP 112233").accepted)
            now[0] += 1_000L; rebootClock.at(now[0]); rClock.at(now[0])
            assertTrue(outbox.capture(rId, "SHOP", "Second code 445566").accepted)
            assertEquals(2, outbox.flush(sClient).sent)

            val syncRes = ReceiverPipeline(rClient, rCore).sync(feed)
            assertEquals(2, syncRes.delivered)
            assertEquals(listOf("445566", "112233"), feed.items().map { it.extractedCode })

            // Close Always-On cleanly.
            assertEquals(ReceiverErrorCode.NONE, consent.closeWindow(sId, rVault, rVault, rClient))
            sClient.list().blobs.single().let {
                assertEquals("accept", sCore2.verify("window", sClient.fetch(it).blobHex.bytes()))
                sClient.ack(it.id)
            }
            assertFalse(sCore2.ready(rId))
        } finally {
            sDir.toFile().deleteRecursively()
            rDir.toFile().deleteRecursively()
        }
    }
}
