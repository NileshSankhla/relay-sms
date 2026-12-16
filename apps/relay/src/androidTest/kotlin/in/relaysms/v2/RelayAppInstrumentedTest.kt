package `in`.relaysms.v2

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.crypto.ClipboardSecurityHelper
import `in`.relaysms.v2.receiver.ReceiverAppRoot
import `in`.relaysms.v2.receiver.ReceiverTab
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.sender.SmsIntentParser
import `in`.relaysms.v2.sender.isSenderModeActive
import `in`.relaysms.v2.ui.RelayTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import relay.ConsentUiSnapshot
import relay.PairedPeerInfo
import relay.PairingUiState
import relay.PeerConsentView
import relay.ReceiverStatusTracker
import relay.RelayedMessageItem

@RunWith(AndroidJUnit4::class)
class RelayAppInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun receiverModeEnforcesFlagSecureAndBlocksSenderModeGuard() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val roleStore = AndroidRoleStore(ctx)
        val prior = roleStore.mode()
        try {
            roleStore.setMode(AppMode.RECEIVER)
            assertFalse(isSenderModeActive(ctx))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertNotEquals(
                        "MainActivity must enforce FLAG_SECURE in RECEIVER mode",
                        0,
                        flags and WindowManager.LayoutParams.FLAG_SECURE
                    )
                }
            }

            roleStore.setMode(AppMode.SENDER)
            assertTrue(isSenderModeActive(ctx))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertEquals(
                        "MainActivity should not keep FLAG_SECURE in SENDER mode",
                        0,
                        flags and WindowManager.LayoutParams.FLAG_SECURE
                    )
                }
            }
        } finally {
            roleStore.setMode(prior)
        }
    }

    @Test
    fun receiverFeedDisplaysMultipleRelayedSmsAndSensitiveOtpCopy() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = ctx.getSystemService(ClipboardManager::class.java)!!
        val now = System.currentTimeMillis()
        val msg1 = RelayedMessageItem(
            messageId = "11".repeat(16),
            senderId = "aa".repeat(16),
            senderLabel = "Primary Phone",
            createdAtMs = now - 5_000L,
            receivedAtMs = now,
            expiresAtMs = now + 86_400_000L,
            addressText = "BANK-OTP",
            bodyText = "Your verification code is 492817",
            extractedCode = "492817"
        )
        val msg2 = RelayedMessageItem(
            messageId = "22".repeat(16),
            senderId = "aa".repeat(16),
            senderLabel = "Primary Phone",
            createdAtMs = now - 1_000L,
            receivedAtMs = now,
            expiresAtMs = now + 86_400_000L,
            addressText = "ALERTS",
            bodyText = "Login detected from new browser",
            extractedCode = null
        )

        var feed by mutableStateOf(listOf(msg2, msg1))
        val peer = PairedPeerInfo("aa".repeat(16), "Primary Phone", "bb".repeat(16), "acorn agate", "00001")
        val consent = ConsentUiSnapshot(
            peers = listOf(
                PeerConsentView(
                    peer = peer,
                    isOpen = true,
                    activeGrantId = "cc".repeat(16),
                    remainingMs = Long.MAX_VALUE,
                    sessionRemainingMs = Long.MAX_VALUE,
                    availableOpenDurationsMs = emptyList(),
                    availableExtendDurationsMs = emptyList(),
                    ackReceived = true,
                    isAlwaysOn = true
                )
            ),
            isAnyWindowOpen = true,
            openCount = 1,
            soonestExpiryMs = null,
            isFailed = false,
            isRepairRequired = false,
            isAlwaysOnActive = true
        )

        composeRule.setContent {
            RelayTheme {
                ReceiverAppRoot(
                    phase = RuntimePhase.READY,
                    currentInstanceConfig = null,
                    pendingSetupPayload = null,
                    busy = false,
                    lastUiError = null,
                    selectedTab = ReceiverTab.FEED,
                    nowWallMs = now,
                    hasCameraPermission = false,
                    hasNotificationPermission = true,
                    consent = consent,
                    feedItems = feed,
                    pairingUi = PairingUiState.Idle,
                    pairedPeers = listOf(peer),
                    status = ReceiverStatusTracker().snapshot(1, false, false),
                    onSelectTab = {},
                    onRetryBiometricGate = {},
                    onRequestNotifications = {},
                    onRequestCamera = {},
                    onEnroll = { _, _, _ -> },
                    onEmergencyCloseAll = {},
                    onConfirmResetForRePair = {},
                    onConfirmResetAndSwitchRole = {},
                    onStartScan = {},
                    onQrBytesScanned = {},
                    onCancelPairing = {},
                    onConfirmPairing = {},
                    onUnpair = {},
                    onOpenOrExtend = { _, _ -> },
                    onToggleAlwaysOn = { _, _ -> },
                    onCloseWindow = {},
                    onCopyText = { text ->
                        ClipboardSecurityHelper.copySensitive(ctx, "Relayed SMS", text, "Copied")
                    },
                    onClearFeedNow = { feed = emptyList() },
                    onSyncNow = {},
                    onCheckHealth = {},
                    onRefreshPushToken = {}
                )
            }
        }

        composeRule.onNodeWithTag("feed_card_${msg1.messageId}").assertIsDisplayed()
        composeRule.onNodeWithTag("feed_card_${msg2.messageId}").assertIsDisplayed()
        composeRule.onNodeWithTag("feed_copy_otp_${msg1.messageId}").performClick()
        assertEquals(true, cm.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))

        composeRule.onNodeWithTag("feed_clear_all_btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("feed_empty_card").assertIsDisplayed()
    }

    @Test
    fun respondViaMessageRealIntentParsesRecipientAndBodyWithoutMimeType() {
        val quickReply = Intent(
            SmsIntentParser.ACTION_RESPOND_VIA_MESSAGE,
            Uri.parse("smsto:+15550001234")
        ).apply {
            putExtra(Intent.EXTRA_TEXT, "Can't talk right now")
        }
        assertEquals("Can't talk right now" to "+15550001234", SmsIntentParser.parse(quickReply))
    }
}
