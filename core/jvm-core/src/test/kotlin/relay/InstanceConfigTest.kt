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

    @Test
    fun parsesUnifiedFirebaseAppIdAndLegacySenderReceiverAppIds() {
        val invite = "c3".repeat(32)
        val unifiedSetupJson = """
            {
              "v": 1,
              "role": "sender",
              "relayUrl": "https://example.supabase.co/functions/v1/relay/",
              "supabaseUrl": "https://example.supabase.co",
              "supabasePublishableKey": "sb_publishable_example_public_key_12345",
              "firebase": {
                "apiKey": "AIzaSyExamplePublicApiKey1234567890",
                "appId": "1:123456789012:android:unified01234567",
                "senderId": "123456789012",
                "projectId": "example-project-123"
              },
              "inviteToken": "$invite"
            }
        """.trimIndent()
        val parsedUnified = SetupInvitePayload.parse(unifiedSetupJson)
        assertEquals("sender", parsedUnified.role)
        assertEquals("1:123456789012:android:unified01234567", parsedUnified.instanceConfig.firebaseAppId)

        val unifiedInstanceJson = """
            {
              "v": 1,
              "relayUrl": "https://example.supabase.co/functions/v1/relay/",
              "supabaseUrl": "https://example.supabase.co",
              "supabasePublishableKey": "sb_publishable_example_public_key_12345",
              "firebase": {
                "apiKey": "AIzaSyExamplePublicApiKey1234567890",
                "appId": "1:123456789012:android:unified01234567",
                "senderId": "123456789012",
                "projectId": "example-project-123"
              }
            }
        """.trimIndent()
        assertEquals(
            "1:123456789012:android:unified01234567",
            InstanceConfig.parseJson(unifiedInstanceJson).firebaseAppId
        )

        val legacyFlatSenderJson = """
            {
              "v": 1,
              "role": "sender",
              "relayUrl": "https://example.supabase.co/functions/v1/relay/",
              "supabaseUrl": "https://example.supabase.co",
              "supabasePublishableKey": "sb_publishable_example_public_key_12345",
              "firebaseApiKey": "AIzaSyExamplePublicApiKey1234567890",
              "senderAppId": "1:123456789012:android:legacy_sender_11",
              "receiverAppId": "1:123456789012:android:legacy_recv_22",
              "firebaseSenderId": "123456789012",
              "firebaseProjectId": "example-project-123",
              "inviteToken": "$invite"
            }
        """.trimIndent()
        assertEquals(
            "1:123456789012:android:legacy_sender_11",
            SetupInvitePayload.parse(legacyFlatSenderJson, expectedRole = "sender").instanceConfig.firebaseAppId
        )

        val legacyNestedReceiverJson = """
            {
              "v": 1,
              "role": "receiver",
              "relayUrl": "https://example.supabase.co/functions/v1/relay/",
              "supabaseUrl": "https://example.supabase.co",
              "supabasePublishableKey": "sb_publishable_example_public_key_12345",
              "firebase": {
                "apiKey": "AIzaSyExamplePublicApiKey1234567890",
                "senderAppId": "1:123456789012:android:legacy_sender_11",
                "receiverAppId": "1:123456789012:android:legacy_recv_22",
                "senderId": "123456789012",
                "projectId": "example-project-123"
              },
              "inviteToken": "$invite"
            }
        """.trimIndent()
        assertEquals(
            "1:123456789012:android:legacy_recv_22",
            SetupInvitePayload.parse(legacyNestedReceiverJson).instanceConfig.firebaseAppId
        )

        val missingAppIdJson = """
            {
              "v": 1,
              "role": "sender",
              "relayUrl": "https://example.supabase.co/functions/v1/relay/",
              "supabaseUrl": "https://example.supabase.co",
              "supabasePublishableKey": "sb_publishable_example_public_key_12345",
              "firebaseApiKey": "AIzaSyExamplePublicApiKey1234567890",
              "firebaseSenderId": "123456789012",
              "firebaseProjectId": "example-project-123",
              "inviteToken": "$invite"
            }
        """.trimIndent()
        val missingErr = assertThrows(SetupConfigException::class.java) {
            SetupInvitePayload.parse(missingAppIdJson)
        }
        assertEquals(SetupErrorKind.INVALID_FORMAT, missingErr.kind)
    }
}
