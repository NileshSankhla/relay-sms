package `in`.relaysms.v2

import android.content.ClipDescription
import android.content.ClipboardManager
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.crypto.ClipboardSecurityHelper
import `in`.relaysms.v2.crypto.SetupDeepLinkHelper
import `in`.relaysms.v2.sender.isSmsHookEligible
import `in`.relaysms.v2.ui.RelaySectionActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.InstanceConfig
import relay.SetupInvitePayload

@RunWith(AndroidJUnit4::class)
class RelayAppInstrumentedTest {

    @Test
    fun relaySectionEnforcesFlagSecureForReceiverAndBothAndNotSender() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val roleStore = AndroidRoleStore(ctx)
        val prior = roleStore.mode()
        try {
            roleStore.setMode(AppMode.RECEIVER)
            assertFalse(isSmsHookEligible(AppMode.RECEIVER))
            ActivityScenario.launch(RelaySectionActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertNotEquals(
                        "RelaySectionActivity must enforce FLAG_SECURE in RECEIVER mode",
                        0,
                        flags and WindowManager.LayoutParams.FLAG_SECURE
                    )
                }
            }

            roleStore.setMode(AppMode.BOTH)
            assertTrue(isSmsHookEligible(AppMode.BOTH))
            ActivityScenario.launch(RelaySectionActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertNotEquals(
                        "RelaySectionActivity must enforce FLAG_SECURE in BOTH mode",
                        0,
                        flags and WindowManager.LayoutParams.FLAG_SECURE
                    )
                }
            }

            roleStore.setMode(AppMode.SENDER)
            assertTrue(isSmsHookEligible(AppMode.SENDER))
            ActivityScenario.launch(RelaySectionActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val flags = activity.window.attributes.flags
                    assertEquals(
                        "RelaySectionActivity should not keep FLAG_SECURE in SENDER mode",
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
    fun clipboardSecurityHelperMarksCopiedSecretAsSensitive() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val cm = ctx.getSystemService(ClipboardManager::class.java)!!
        instrumentation.runOnMainSync {
            ClipboardSecurityHelper.copySensitive(
                context = ctx,
                label = "Relayed SMS",
                text = "492817",
                toastMessage = "Copied"
            )
        }
        assertEquals(true, cm.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals("492817", cm.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun setupInvitePayloadBothRoundTripAndRoleTokens() {
        val cfg = InstanceConfig.fromFields(
            relayUrl = "https://example.supabase.co",
            supabaseUrl = "https://example.supabase.co",
            supabasePublishableKey = "sb_publishable_test_00000000",
            firebaseApiKey = "firebase_test_key_00000000",
            firebaseAppId = "1:1234567890:android:abcdef0123456789",
            firebaseSenderId = "1234567890",
            firebaseProjectId = "relay-sms-demo"
        )
        val payload = SetupInvitePayload(
            role = "both",
            instanceConfig = cfg,
            senderInviteToken = "a".repeat(64),
            receiverInviteToken = "b".repeat(64)
        )
        val uri = payload.toSetupUri()
        val parsed = SetupDeepLinkHelper.tryParseSetup(uri).getOrThrow()
        assertTrue(parsed.isBothRole())
        assertEquals("a".repeat(64), parsed.effectiveSenderInvite())
        assertEquals("b".repeat(64), parsed.effectiveReceiverInvite())
    }
}
