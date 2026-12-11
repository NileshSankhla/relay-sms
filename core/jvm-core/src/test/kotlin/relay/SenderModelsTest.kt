package relay

import org.junit.Assert.*
import org.junit.Test

class SenderModelsTest {
    private fun memVault(): KeyWrapper = object : KeyWrapper {
        private val keys = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
            keys[peer.id] = signingSecret.copyOf() to boxSecret.copyOf()
        }
        override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T =
            operation(keys.getValue(peer.id).first.copyOf())
        override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T =
            operation(keys.getValue(peer.id).second.copyOf())
    }

    @Test
    fun forwardingGateEnforcesWatermarkSimScopeAndAllContent() {
        val t0 = 1_760_000_000_000L
        assertFalse(
            ForwardingGatePolicy.evaluate(
                forwardingEnabled = false,
                enabledWatermarkMs = t0,
                simScopeSubId = null,
                subscriptionId = 1,
                receivedAtMs = t0 + 1_000L
            ).eligible
        )
        // Old inbox messages arriving at or before watermark must never be forwarded.
        val before = ForwardingGatePolicy.evaluate(
            forwardingEnabled = true,
            enabledWatermarkMs = t0,
            simScopeSubId = null,
            subscriptionId = 1,
            receivedAtMs = t0
        )
        assertFalse(before.eligible)
        assertEquals("before_watermark", before.reason)

        // Messages strictly newer than watermark with All-SIM scope are eligible regardless of content.
        assertTrue(
            ForwardingGatePolicy.evaluate(
                forwardingEnabled = true,
                enabledWatermarkMs = t0,
                simScopeSubId = null,
                subscriptionId = 2,
                receivedAtMs = t0 + 1L
            ).eligible
        )

        // Single-SIM scope filters mismatched subscription ids cleanly.
        val simMismatch = ForwardingGatePolicy.evaluate(
            forwardingEnabled = true,
            enabledWatermarkMs = t0,
            simScopeSubId = 3,
            subscriptionId = 2,
            receivedAtMs = t0 + 500L
        )
        assertFalse(simMismatch.eligible)
        assertEquals("sim_scope", simMismatch.reason)

        assertTrue(
            ForwardingGatePolicy.evaluate(
                forwardingEnabled = true,
                enabledWatermarkMs = t0,
                simScopeSubId = 3,
                subscriptionId = 3,
                receivedAtMs = t0 + 500L
            ).eligible
        )
    }

    @Test
    fun safeHookRunnerIsolatesFailuresWithoutPropagating() {
        var failures = 0
        val ok = SafeHookRunner.run(onFailure = { failures++ }) {
            throw RuntimeException("simulated relay/keystore failure")
        }
        assertFalse(ok)
        assertEquals(1, failures)
    }

    @Test
    fun senderPairingModelHandshakeRejectsBadRolesAndSupportsUnpair() {
        val origin = "https://example.invalid"
        val nowMs = 1_760_000_000_000L
        val relay = MemoryRelay(now = { nowMs })
        val clock = TestClock(ClockSample(nowMs, 10_000L, "boot-1", true, true))

        val sClient = relay.Client()
        val rClient = relay.Client()
        val sRelId = sClient.enroll(relay.invitation("sender"), "11".repeat(32))
        val rRelId = rClient.enroll(relay.invitation("receiver"), "22".repeat(32))

        val sVault = memVault()
        val rVault = memVault()
        val senderPeer = generateIdentity(sRelId, "sender", sVault, LazysodiumCrypto)
        val receiverPeer = generateIdentity(rRelId, "receiver", rVault, LazysodiumCrypto)
        val sStore = Memory()
        val rStore = Memory()
        val sProto = Protocol(senderPeer, sVault, sStore, clock, LazysodiumCrypto)
        val rProto = Protocol(receiverPeer, rVault, rStore, clock, LazysodiumCrypto)

        val senderModel = SenderPairingModel(senderPeer, origin, "Sender Phone 1", sStore, LazysodiumCrypto, sProto)
        val started = senderModel.startPairing() as SenderPairingUiState.ShowingSenderQr

        // Scanning another sender QR must fail with QR_WRONG_ROLE.
        val otherSender = generateIdentity("cc".repeat(16), "sender", memVault(), LazysodiumCrypto)
        val wrongRoleQr = PairQr(otherSender, origin, "Other", started.senderQr.nonce).encode()
        assertEquals(
            SenderPairingUiState.Failed(ReceiverErrorCode.QR_WRONG_ROLE),
            senderModel.onReceiverQrScanned(wrongRoleQr)
        )

        // Fresh handshake with real receiver QR succeeds, confirms on relay, lists receiver, and unpairs cleanly.
        val step1 = senderModel.startPairing() as SenderPairingUiState.ShowingSenderQr
        val recvModel = PairingStateModel(receiverPeer, origin, "Receiver Phone 1", rStore, LazysodiumCrypto, rProto)
        val step2 = recvModel.onQrScanned(step1.senderQrEncoded) as PairingUiState.ComparingFingerprints
        assertEquals(step1.selfFp.hex, step2.peerFp.hex)

        val step3 = senderModel.onReceiverQrScanned(step2.receiverQrEncoded) as SenderPairingUiState.ComparingFingerprints
        assertEquals(step2.selfFp.hex, step3.peerFp.hex)

        val rDone = recvModel.confirmMatch(rClient)
        val sDone = senderModel.confirmMatch(sClient)
        assertTrue(rDone is PairingUiState.AwaitingRouteApproval)
        assertTrue(sDone is SenderPairingUiState.AwaitingRouteApproval)
        assertEquals(listOf(rRelId), senderModel.listPairedReceivers().map { it.id })
        assertEquals("Receiver Phone 1", senderModel.listPairedReceivers().single().label)

        assertTrue(senderModel.unpair(rRelId))
        assertTrue(senderModel.listPairedReceivers().isEmpty())
    }
}
