package relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InstanceConfigTest {
    private val sampleConfig = InstanceConfig.fromFields(
        relayUrl = "https://example.supabase.co/functions/v1/relay",
        supabaseUrl = "https://example.supabase.co/",
        supabasePublishableKey = "sb_publishable_example_public_key_12345",
        firebaseApiKey = "AIzaSyExamplePublicApiKey1234567890",
        firebaseAppId = "1:123456789012:android:0123456789abcdef",
        firebaseSenderId = "123456789012",
        firebaseProjectId = "example-project-123"
    )

    @Test
    fun canonicalizationAndJsonRoundTripPreserveValues() {
        assertEquals("https://example.supabase.co/functions/v1/relay/", sampleConfig.relayUrl)
        assertEquals("https://example.supabase.co", sampleConfig.supabaseUrl)
        assertEquals("https://example.supabase.co", sampleConfig.qrOrigin())

        val reparsed = InstanceConfig.parseJson(sampleConfig.toJson())
        assertEquals(sampleConfig, reparsed)
    }

    @Test
    fun setupInviteRoundTripsThroughCompactJsonAndSetupLink() {
        val invite = "a1".repeat(32)
        val payload = SetupInvitePayload(
            role = "receiver",
            instanceConfig = sampleConfig,
            inviteToken = invite
        )

        val fromJson = SetupInvitePayload.parse(payload.toCompactJson(), expectedRole = "receiver")
        assertEquals(payload, fromJson)

        val link = payload.toSetupUri()
        val fromLink = SetupInvitePayload.parse(link, expectedRole = "receiver")
        assertEquals(payload, fromLink)
    }

    @Test
    fun setupParserRejectsWrongRoleHttpAndBadVersion() {
        val invite = "b2".repeat(32)
        val senderPayload = SetupInvitePayload(
            role = "sender",
            instanceConfig = sampleConfig,
            inviteToken = invite
        )

        val roleErr = assertThrows(SetupConfigException::class.java) {
            SetupInvitePayload.parse(senderPayload.toSetupUri(), expectedRole = "receiver")
        }
        assertEquals(SetupErrorKind.WRONG_ROLE, roleErr.kind)

        val httpJson = senderPayload.toCompactJson().replace("https://", "http://")
        val httpErr = assertThrows(SetupConfigException::class.java) {
            SetupInvitePayload.parse(httpJson, expectedRole = "sender")
        }
        assertEquals(SetupErrorKind.INVALID_URL, httpErr.kind)

        val badVerJson = senderPayload.toCompactJson().replace("\"v\":1", "\"v\":2")
        val verErr = assertThrows(SetupConfigException::class.java) {
            SetupInvitePayload.parse(badVerJson, expectedRole = "sender")
        }
        assertEquals(SetupErrorKind.WRONG_VERSION, verErr.kind)
    }

    @Test
    fun setupParserRejectsBadFirebaseFieldsAndShortInvite() {
        val badSenderId = assertThrows(SetupConfigException::class.java) {
            InstanceConfig.fromFields(
                relayUrl = "https://example.supabase.co/functions/v1/relay/",
                supabaseUrl = "https://example.supabase.co",
                supabasePublishableKey = "sb_publishable_example_public_key_12345",
                firebaseApiKey = "AIzaSyExamplePublicApiKey1234567890",
                firebaseAppId = "1:123456789012:android:0123456789abcdef",
                firebaseSenderId = "not-digits",
                firebaseProjectId = "example-project-123"
            )
        }
        assertEquals(SetupErrorKind.INVALID_FIREBASE_CONFIG, badSenderId.kind)

        val badInvite = assertThrows(SetupConfigException::class.java) {
            SetupInvitePayload(role = "receiver", instanceConfig = sampleConfig, inviteToken = "short")
        }
        assertEquals(SetupErrorKind.INVALID_INVITE, badInvite.kind)
    }
}
