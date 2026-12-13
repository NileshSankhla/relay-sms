package `in`.relaysms.v2

import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.receiver.WindowServicePolicy
import `in`.relaysms.v2.receiver.WindowServiceSyncState
import `in`.relaysms.v2.sender.SmsIntentParser
import `in`.relaysms.v2.sender.shouldProcessSmsComponent
import `in`.relaysms.v2.ui.formatRemainingDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import relay.ConsentUiSnapshot
import relay.ForwardingGatePolicy
import relay.InstanceConfig
import relay.PairedPeerInfo
import relay.PeerConsentView
import relay.SetupInvitePayload

class RelayAppLogicTest {

    @Test
    fun roleGuardBlocksSmsProcessingOutsideSenderMode() {
        assertFalse(shouldProcessSmsComponent(AppMode.UNCONFIGURED))
        assertFalse(shouldProcessSmsComponent(AppMode.RECEIVER))
        assertTrue(shouldProcessSmsComponent(AppMode.SENDER))
    }

    @Test
    fun smsUriParserHandlesSingleAndMultiRecipientsAndBody() {
        val parsed = SmsIntentParser.parseSmsUriParts(
            scheme = "smsto",
            schemeSpecificPart = "+15551234567,+15559876543?body=Hello%20World",
            query = "body=Hello%20World"
        )
        assertEquals("Hello World" to "+15551234567;+15559876543", parsed)

        val percentAndPlus = SmsIntentParser.parseSmsUriParts(
            scheme = "sms",
            schemeSpecificPart = "%2B15550001234,+15557654321?body=1%2B1%20%E2%82%AC%20+tag",
            query = "body=1%2B1%20%E2%82%AC%20+tag"
        )
        assertEquals("1+1 € +tag" to "+15550001234;+15557654321", percentAndPlus)
        assertEquals("+1555%ZZ", SmsIntentParser.decodeUriPercentComponent("+1555%ZZ"))
        assertNull(SmsIntentParser.parseSmsUriParts("https", "//example.com", null))
    }

    @Test
    fun setupInviteUriRoundTripsUnifiedFirebaseAppIdForSenderAndReceiver() {
        val cfg = InstanceConfig.fromFields(
            relayUrl = "https://example.supabase.co",
            supabaseUrl = "https://example.supabase.co",
            supabasePublishableKey = "sb_publishable_test_00000000",
            firebaseApiKey = "firebase_test_key_00000000",
            firebaseAppId = "1:1234567890:android:abcdef0123456789",
            firebaseSenderId = "1234567890",
            firebaseProjectId = "relay-sms-demo"
        )
        for (role in listOf("sender", "receiver")) {
            val payload = SetupInvitePayload(role = role, instanceConfig = cfg, inviteToken = "a".repeat(64))
            val uri = payload.toSetupUri()
            assertTrue(uri.startsWith("relaysms://setup#c="))
            val reparsed = SetupInvitePayload.parse(uri)
            assertEquals(role, reparsed.role)
            assertEquals(cfg.firebaseAppId, reparsed.instanceConfig.firebaseAppId)
            assertEquals("a".repeat(64), reparsed.inviteToken)
        }
    }

    @Test
    fun durationFormattingAndSimScopeGateWorkCleanly() {
        assertEquals("05:00", formatRemainingDuration(300_000L))
        assertEquals("1h 00m", formatRemainingDuration(3_600_000L))
        assertEquals("24h 00m", formatRemainingDuration(86_400_000L))

        val allowed = ForwardingGatePolicy.evaluate(
            forwardingEnabled = true,
            enabledWatermarkMs = 1_000L,
            simScopeSubId = 2,
            subscriptionId = 2,
            receivedAtMs = 2_000L
        )
        assertTrue(allowed.eligible)

        val wrongSim = ForwardingGatePolicy.evaluate(
            forwardingEnabled = true,
            enabledWatermarkMs = 1_000L,
            simScopeSubId = 2,
            subscriptionId = 1,
            receivedAtMs = 2_000L
        )
        assertFalse(wrongSim.eligible)
    }

    @Test
    fun respondViaMessageExtractsExtraTextWithoutRequiringMimeType() {
        val quickReplyNoMime = SmsIntentParser.parseIntentParts(
            action = SmsIntentParser.ACTION_RESPOND_VIA_MESSAGE,
            scheme = "smsto",
            schemeSpecificPart = "+15551234567",
            query = null,
            mimeType = null,
            extraAddress = null,
            extraEmail = null,
            extraSmsBody = null,
            extraText = "I am in a meeting, call back soon."
        )
        assertEquals("I am in a meeting, call back soon." to "+15551234567", quickReplyNoMime)

        val quickReplySmsBody = SmsIntentParser.parseIntentParts(
            action = SmsIntentParser.ACTION_RESPOND_VIA_MESSAGE,
            scheme = "sms",
            schemeSpecificPart = "+15557654321",
            query = null,
            mimeType = null,
            extraAddress = null,
            extraEmail = null,
            extraSmsBody = "On my way",
            extraText = "Fallback ignored"
        )
        assertEquals("On my way" to "+15557654321", quickReplySmsBody)

        val sendToWithoutPlainMimeIgnoresExtraText = SmsIntentParser.parseIntentParts(
            action = "android.intent.action.SENDTO",
            scheme = "smsto",
            schemeSpecificPart = "+15551234567",
            query = null,
            mimeType = null,
            extraAddress = null,
            extraEmail = null,
            extraSmsBody = null,
            extraText = "Not plain text"
        )
        assertEquals("" to "+15551234567", sendToWithoutPlainMimeIgnoresExtraText)
    }

    @Test
    fun windowServicePolicyTracksTimedVsAlwaysOnCadenceAndOpenCountChanges() {
        assertEquals(15L, WindowServicePolicy.pollIntervalSeconds(hasTimedOpen = true))
        assertEquals(60L, WindowServicePolicy.pollIntervalSeconds(hasTimedOpen = false))

        val stopped = WindowServiceSyncState(running = false)
        assertTrue(WindowServicePolicy.shouldStartOrUpdate(stopped, openWindowsCount = 1, hasTimedOpen = false, isAlwaysOnActive = true))
        assertFalse(WindowServicePolicy.shouldStartOrUpdate(stopped, openWindowsCount = 0, hasTimedOpen = false, isAlwaysOnActive = false))

        // Always On active on Peer A -> adding Timed Window on Peer B MUST trigger update + 15s polling
        val alwaysOnOnly = WindowServiceSyncState(
            running = true,
            openWindowsCount = 1,
            hasTimedOpen = false,
            isAlwaysOnActive = true
        )
        assertFalse(
            WindowServicePolicy.shouldStartOrUpdate(alwaysOnOnly, openWindowsCount = 1, hasTimedOpen = false, isAlwaysOnActive = true)
        )
        assertTrue(
            WindowServicePolicy.shouldStartOrUpdate(alwaysOnOnly, openWindowsCount = 2, hasTimedOpen = true, isAlwaysOnActive = true)
        )

        // Opening a second Timed Window must update count notification even though isAlwaysOnActive stayed false
        val oneTimed = WindowServiceSyncState(
            running = true,
            openWindowsCount = 1,
            hasTimedOpen = true,
            isAlwaysOnActive = false
        )
        assertTrue(
            WindowServicePolicy.shouldStartOrUpdate(oneTimed, openWindowsCount = 2, hasTimedOpen = true, isAlwaysOnActive = false)
        )

        val peerA = PairedPeerInfo("aa".repeat(16), "Phone A", "bb".repeat(16), "acorn", "00001")
        val peerB = PairedPeerInfo("cc".repeat(16), "Phone B", "dd".repeat(16), "birch", "00002")
        val alwaysOnSnap = ConsentUiSnapshot(
            peers = listOf(PeerConsentView(peerA, true, "g1", Long.MAX_VALUE, Long.MAX_VALUE, emptyList(), emptyList(), true, isAlwaysOn = true)),
            isAnyWindowOpen = true,
            openCount = 1,
            soonestExpiryMs = null,
            isFailed = false,
            isRepairRequired = false,
            isAlwaysOnActive = true
        )
        assertFalse(WindowServicePolicy.hasTimedOpenWindow(alwaysOnSnap))

        val mixedSnap = ConsentUiSnapshot(
            peers = listOf(
                PeerConsentView(peerA, true, "g1", Long.MAX_VALUE, Long.MAX_VALUE, emptyList(), emptyList(), true, isAlwaysOn = true),
                PeerConsentView(peerB, true, "g2", 300_000L, 300_000L, emptyList(), emptyList(), false, isAlwaysOn = false)
            ),
            isAnyWindowOpen = true,
            openCount = 2,
            soonestExpiryMs = 300_000L,
            isFailed = false,
            isRepairRequired = false,
            isAlwaysOnActive = true
        )
        assertTrue(WindowServicePolicy.hasTimedOpenWindow(mixedSnap))
        assertEquals(WindowForegroundService.TIMED_POLL_INTERVAL_SECONDS, WindowServicePolicy.pollIntervalSeconds(WindowServicePolicy.hasTimedOpenWindow(mixedSnap)))
    }
}
