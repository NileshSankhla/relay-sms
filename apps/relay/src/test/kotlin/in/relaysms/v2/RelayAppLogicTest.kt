package `in`.relaysms.v2

import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.receiver.WindowServicePolicy
import `in`.relaysms.v2.receiver.WindowServiceSyncState
import `in`.relaysms.v2.receiver.shouldClearReceiverFeedOnSync
import `in`.relaysms.v2.sender.filterEnabledReceivers
import `in`.relaysms.v2.sender.isSmsHookEligible
import `in`.relaysms.v2.ui.formatRemainingDuration
import org.fossify.messages.activities.shouldPromptSmsRoleOnLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun smsHookEligibilityAllowsSenderAndBothOnly() {
        assertFalse(isSmsHookEligible(AppMode.UNCONFIGURED))
        assertFalse(isSmsHookEligible(AppMode.RECEIVER))
        assertTrue(isSmsHookEligible(AppMode.SENDER))
        assertTrue(isSmsHookEligible(AppMode.BOTH))
    }

    @Test
    fun perReceiverForwardingFilterExcludesDisabledReceiversOnly() {
        val readyIds = listOf("receiver_1", "receiver_2", "receiver_3")
        assertEquals(readyIds, filterEnabledReceivers(readyIds, emptySet()))
        assertEquals(listOf("receiver_1", "receiver_3"), filterEnabledReceivers(readyIds, setOf("receiver_2")))
        assertEquals(emptyList<String>(), filterEnabledReceivers(readyIds, readyIds.toSet()))
    }

    @Test
    fun smsRolePromptSkippedInReceiverModeAndWhenRoleAlreadyHeld() {
        assertFalse(shouldPromptSmsRoleOnLaunch(AppMode.RECEIVER, hasRole = false))
        assertFalse(shouldPromptSmsRoleOnLaunch(AppMode.RECEIVER, hasRole = true))
        assertTrue(shouldPromptSmsRoleOnLaunch(AppMode.UNCONFIGURED, hasRole = false))
        assertTrue(shouldPromptSmsRoleOnLaunch(AppMode.SENDER, hasRole = false))
        assertTrue(shouldPromptSmsRoleOnLaunch(AppMode.BOTH, hasRole = false))
        assertFalse(shouldPromptSmsRoleOnLaunch(AppMode.UNCONFIGURED, hasRole = true))
        assertFalse(shouldPromptSmsRoleOnLaunch(AppMode.SENDER, hasRole = true))
        assertFalse(shouldPromptSmsRoleOnLaunch(AppMode.BOTH, hasRole = true))
    }

    @Test
    fun receiverFeedAutoClearsWhenSyncFindsZeroOpenWindows() {
        assertTrue(shouldClearReceiverFeedOnSync(openCount = 0, feedItemCount = 1))
        assertTrue(shouldClearReceiverFeedOnSync(openCount = 0, feedItemCount = 4))
        assertFalse(shouldClearReceiverFeedOnSync(openCount = 0, feedItemCount = 0))
        assertFalse(shouldClearReceiverFeedOnSync(openCount = 1, feedItemCount = 2))
        assertFalse(shouldClearReceiverFeedOnSync(openCount = 2, feedItemCount = 0))
    }
}
