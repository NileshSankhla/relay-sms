package relay

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

enum class SetupErrorKind {
    INVALID_FORMAT,
    WRONG_VERSION,
    WRONG_ROLE,
    INVALID_URL,
    INVALID_FIREBASE_CONFIG,
    INVALID_INVITE
}

class SetupConfigException(val kind: SetupErrorKind, message: String) : IllegalArgumentException(message)

/**
 * Public, per-instance deployment configuration supplied at first run (or via Admin setup QR).
 * Contains only public Supabase & Firebase parameters and the user-chosen relay endpoint URL;
 * never carries service-role keys, admin secrets, or device credentials.
 */
data class InstanceConfig(
    val relayUrl: String,
    val supabaseUrl: String,
    val supabasePublishableKey: String,
    val firebaseApiKey: String,
    val firebaseAppId: String,
    val firebaseSenderId: String,
    val firebaseProjectId: String
) {
    init {
        if (relayUrl != normalizeRelayUrl(relayUrl)) {
            throw SetupConfigException(SetupErrorKind.INVALID_URL, "relayUrl must be canonical HTTPS mount URL")
        }
        if (supabaseUrl != normalizeSupabaseOrigin(supabaseUrl)) {
            throw SetupConfigException(SetupErrorKind.INVALID_URL, "supabaseUrl must be canonical HTTPS origin")
        }
        if (supabasePublishableKey.length !in 16..512 || !supabasePublishableKey.all { it in '!'..'~' }) {
            throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Invalid Supabase publishable key")
        }
        validateFirebaseFields(firebaseApiKey, firebaseAppId, firebaseSenderId, firebaseProjectId)
    }

    fun qrOrigin(): String {
        val u = URI(relayUrl)
        val portPart = if (u.port != -1 && u.port != 443) ":${u.port}" else ""
        return "https://${u.host.lowercase()}$portPart"
    }

    fun toJson(): String {
        val sw = StringWriter()
        JsonWriter(sw).use { w ->
            w.beginObject()
            w.name("v").value(SCHEMA_VERSION)
            w.name("relayUrl").value(relayUrl)
            w.name("supabaseUrl").value(supabaseUrl)
            w.name("supabasePublishableKey").value(supabasePublishableKey)
            w.name("firebaseApiKey").value(firebaseApiKey)
            w.name("firebaseAppId").value(firebaseAppId)
            w.name("firebaseSenderId").value(firebaseSenderId)
            w.name("firebaseProjectId").value(firebaseProjectId)
            w.endObject()
        }
        return sw.toString()
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromFields(
            relayUrl: String,
            supabaseUrl: String,
            supabasePublishableKey: String,
            firebaseApiKey: String,
            firebaseAppId: String,
            firebaseSenderId: String,
            firebaseProjectId: String
        ): InstanceConfig {
            val cleanRelay = normalizeRelayUrl(relayUrl)
            val cleanSupabase = normalizeSupabaseOrigin(supabaseUrl.ifBlank { qrOriginFrom(cleanRelay) })
            return InstanceConfig(
                relayUrl = cleanRelay,
                supabaseUrl = cleanSupabase,
                supabasePublishableKey = supabasePublishableKey.trim(),
                firebaseApiKey = firebaseApiKey.trim(),
                firebaseAppId = firebaseAppId.trim(),
                firebaseSenderId = firebaseSenderId.trim(),
                firebaseProjectId = firebaseProjectId.trim()
            )
        }

        fun normalizeRelayUrl(raw: String): String {
            val trimmed = raw.trim()
            val u = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw SetupConfigException(SetupErrorKind.INVALID_URL, "Malformed relay URL")
            }
            if (!"https".equals(u.scheme, ignoreCase = true) || u.host.isNullOrBlank() ||
                u.userInfo != null || u.query != null || u.fragment != null
            ) {
                throw SetupConfigException(SetupErrorKind.INVALID_URL, "Relay URL must be HTTPS without userinfo/query/fragment")
            }
            val path = when {
                u.rawPath.isNullOrEmpty() || u.rawPath == "/" -> "/functions/v1/relay/"
                u.rawPath.endsWith("/") -> u.rawPath
                else -> "${u.rawPath}/"
            }
            return URI("https", null, u.host.lowercase(), u.port, path, null, null).toString()
        }

        fun normalizeSupabaseOrigin(raw: String): String {
            val trimmed = raw.trim()
            val u = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw SetupConfigException(SetupErrorKind.INVALID_URL, "Malformed Supabase URL")
            }
            if (!"https".equals(u.scheme, ignoreCase = true) || u.host.isNullOrBlank() ||
                u.userInfo != null || u.query != null || u.fragment != null ||
                (!u.rawPath.isNullOrEmpty() && u.rawPath != "/")
            ) {
                throw SetupConfigException(SetupErrorKind.INVALID_URL, "Supabase URL must be an HTTPS origin")
            }
            val portPart = if (u.port != -1 && u.port != 443) ":${u.port}" else ""
            return "https://${u.host.lowercase()}$portPart"
        }

        fun qrOriginFrom(rawRelayUrl: String): String {
            val u = URI(normalizeRelayUrl(rawRelayUrl))
            val portPart = if (u.port != -1 && u.port != 443) ":${u.port}" else ""
            return "https://${u.host.lowercase()}$portPart"
        }

        fun parseJson(rawJson: String): InstanceConfig {
            val obj = parseStrictObject(rawJson)
            val version = requireIntField(obj, "v")
            if (version != SCHEMA_VERSION) {
                throw SetupConfigException(SetupErrorKind.WRONG_VERSION, "Unsupported instance config version $version")
            }
            return extractInstanceConfig(obj, role = null)
        }

        private fun validateFirebaseFields(
            apiKey: String,
            appId: String,
            senderId: String,
            projectId: String
        ) {
            if (apiKey.length !in 16..256 || !apiKey.all { it in '!'..'~' }) {
                throw SetupConfigException(SetupErrorKind.INVALID_FIREBASE_CONFIG, "Invalid Firebase API key")
            }
            if (appId.length !in 12..256 || !appId.contains(":") || !appId.all { it in '!'..'~' }) {
                throw SetupConfigException(SetupErrorKind.INVALID_FIREBASE_CONFIG, "Invalid Firebase App ID")
            }
            if (senderId.length !in 4..32 || !senderId.all { it in '0'..'9' }) {
                throw SetupConfigException(SetupErrorKind.INVALID_FIREBASE_CONFIG, "Invalid Firebase Sender ID")
            }
            if (projectId.length !in 4..128 || !projectId.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) {
                throw SetupConfigException(SetupErrorKind.INVALID_FIREBASE_CONFIG, "Invalid Firebase Project ID")
            }
        }
    }
}

/**
 * Parsed Admin setup payload for single-role (`sender` / `receiver`) or compound dual-role (`both`) enrollment.
 */
data class SetupInvitePayload(
    val version: Int = InstanceConfig.SCHEMA_VERSION,
    val role: String,
    val instanceConfig: InstanceConfig,
    val inviteToken: String = "",
    val senderInviteToken: String? = null,
    val receiverInviteToken: String? = null
) {
    init {
        if (version != InstanceConfig.SCHEMA_VERSION) {
            throw SetupConfigException(SetupErrorKind.WRONG_VERSION, "Unsupported setup payload version $version")
        }
        if (role !in VALID_ROLES) {
            throw SetupConfigException(SetupErrorKind.WRONG_ROLE, "Setup payload role must be sender, receiver, or both")
        }
        if (role == ROLE_BOTH) {
            if (senderInviteToken == null || !senderInviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Sender invite token must be 64 hex chars")
            }
            if (receiverInviteToken == null || !receiverInviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Receiver invite token must be 64 hex chars")
            }
            if (senderInviteToken == receiverInviteToken) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Sender and receiver invite tokens must be distinct")
            }
            if (inviteToken.isNotEmpty() && !inviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Invite token must be 64 hex chars")
            }
        } else {
            if (!inviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Invite token must be 64 hex chars")
            }
            if (senderInviteToken != null && !senderInviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Sender invite token must be 64 hex chars")
            }
            if (receiverInviteToken != null && !receiverInviteToken.matches(INVITE_HEX_RE)) {
                throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Receiver invite token must be 64 hex chars")
            }
        }
    }

    /** Returns true when this setup payload provisions both Sender and Receiver roles. */
    fun isBothRole(): Boolean = role == ROLE_BOTH

    /** Returns the invite token for the Sender slot when this payload includes Sender, or null otherwise. */
    fun effectiveSenderInvite(): String? = when (role) {
        ROLE_SENDER -> inviteToken
        ROLE_BOTH -> senderInviteToken
        else -> null
    }

    /** Returns the invite token for the Receiver slot when this payload includes Receiver, or null otherwise. */
    fun effectiveReceiverInvite(): String? = when (role) {
        ROLE_RECEIVER -> inviteToken
        ROLE_BOTH -> receiverInviteToken
        else -> null
    }

    fun toCompactJson(): String {
        val sw = StringWriter()
        JsonWriter(sw).use { w ->
            w.beginObject()
            w.name("v").value(version)
            w.name("role").value(role)
            w.name("relayUrl").value(instanceConfig.relayUrl)
            w.name("supabaseUrl").value(instanceConfig.supabaseUrl)
            w.name("supabasePublishableKey").value(instanceConfig.supabasePublishableKey)
            w.name("firebaseApiKey").value(instanceConfig.firebaseApiKey)
            w.name("firebaseAppId").value(instanceConfig.firebaseAppId)
            w.name("firebaseSenderId").value(instanceConfig.firebaseSenderId)
            w.name("firebaseProjectId").value(instanceConfig.firebaseProjectId)
            if (inviteToken.isNotEmpty()) {
                w.name("inviteToken").value(inviteToken)
            }
            if (senderInviteToken != null) {
                w.name("senderInviteToken").value(senderInviteToken)
            }
            if (receiverInviteToken != null) {
                w.name("receiverInviteToken").value(receiverInviteToken)
            }
            w.endObject()
        }
        return sw.toString()
    }

    fun toSetupUri(): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(toCompactJson().toByteArray(StandardCharsets.UTF_8))
        return "relaysms://setup#c=$encoded"
    }

    companion object {
        private const val ROLE_SENDER = "sender"
        private const val ROLE_RECEIVER = "receiver"
        private const val ROLE_BOTH = "both"
        private val VALID_ROLES = setOf(ROLE_SENDER, ROLE_RECEIVER, ROLE_BOTH)
        private val INVITE_HEX_RE = Regex("^[0-9a-f]{64}$")

        fun parse(rawInput: String, expectedRole: String? = null): SetupInvitePayload {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty() || trimmed.length > 8192) {
                throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Setup payload empty or too large")
            }
            val jsonText = when {
                trimmed.startsWith("{") -> trimmed
                trimmed.startsWith("relaysms://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> {
                    extractEncodedSetupJson(trimmed)
                }
                else -> throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Expected setup JSON or relaysms://setup link")
            }

            val obj = parseStrictObject(jsonText)
            val version = requireIntField(obj, "v")
            if (version != InstanceConfig.SCHEMA_VERSION) {
                throw SetupConfigException(SetupErrorKind.WRONG_VERSION, "Unsupported setup version $version")
            }
            val role = requireStringField(obj, "role").trim().lowercase()
            if (role !in VALID_ROLES) {
                throw SetupConfigException(SetupErrorKind.WRONG_ROLE, "Invalid role in setup payload")
            }
            val normalizedExpected = expectedRole?.trim()?.lowercase()
            if (normalizedExpected != null && role != normalizedExpected) {
                throw SetupConfigException(
                    SetupErrorKind.WRONG_ROLE,
                    "Setup payload is for $role, expected $normalizedExpected"
                )
            }
            val config = extractInstanceConfig(obj, role = role)
            return if (role == ROLE_BOTH) {
                val senderInviteToken = optionalStringField(obj, "senderInviteToken")?.trim()?.lowercase()
                if (senderInviteToken == null || !senderInviteToken.matches(INVITE_HEX_RE)) {
                    throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Sender invite token must be 64 hex chars")
                }
                val receiverInviteToken = optionalStringField(obj, "receiverInviteToken")?.trim()?.lowercase()
                if (receiverInviteToken == null || !receiverInviteToken.matches(INVITE_HEX_RE)) {
                    throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Receiver invite token must be 64 hex chars")
                }
                val optionalInvite = optionalStringField(obj, "inviteToken")?.trim()?.lowercase().orEmpty()
                SetupInvitePayload(
                    version = version,
                    role = role,
                    instanceConfig = config,
                    inviteToken = optionalInvite,
                    senderInviteToken = senderInviteToken,
                    receiverInviteToken = receiverInviteToken
                )
            } else {
                val inviteToken = requireStringField(obj, "inviteToken").trim().lowercase()
                if (!inviteToken.matches(INVITE_HEX_RE)) {
                    throw SetupConfigException(SetupErrorKind.INVALID_INVITE, "Invite token must be 64 hex chars")
                }
                val senderInviteToken = optionalStringField(obj, "senderInviteToken")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val receiverInviteToken = optionalStringField(obj, "receiverInviteToken")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                SetupInvitePayload(
                    version = version,
                    role = role,
                    instanceConfig = config,
                    inviteToken = inviteToken,
                    senderInviteToken = senderInviteToken,
                    receiverInviteToken = receiverInviteToken
                )
            }
        }

        private fun extractEncodedSetupJson(uriText: String): String {
            val uri = try {
                URI(uriText)
            } catch (_: Exception) {
                throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Malformed setup link")
            }
            val candidateParams = sequenceOf(uri.rawFragment, uri.rawQuery)
                .filterNotNull()
                .flatMap { it.split('&').asSequence() }
            for (pair in candidateParams) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8)
                val value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                if (key == "c" || key == "relaysms_setup") {
                    val decoded = try {
                        Base64.getUrlDecoder().decode(value)
                    } catch (_: Exception) {
                        throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Invalid base64url setup payload")
                    }
                    return String(decoded, StandardCharsets.UTF_8)
                }
            }
            throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Setup link missing #c=... parameter")
        }
    }
}

private fun parseStrictObject(rawJson: String): JsonObject {
    return try {
        val reader = JsonReader(StringReader(rawJson)).apply {
            strictness = Strictness.STRICT
        }
        val elem = JsonParser.parseReader(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT || !elem.isJsonObject) {
            throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Setup payload must be a strict JSON object")
        }
        elem.asJsonObject
    } catch (e: SetupConfigException) {
        throw e
    } catch (_: Exception) {
        throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Malformed JSON in setup payload")
    }
}

private fun extractInstanceConfig(obj: JsonObject, role: String?): InstanceConfig {
    val fbObj = obj.get("firebase")?.let { el ->
        if (!el.isJsonObject) {
            throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Field 'firebase' must be an object")
        }
        el.asJsonObject
    }
    val legacyAppKeys = when (role) {
        "sender", "both" -> listOf("senderAppId", "firebaseSenderAppId", "receiverAppId", "firebaseReceiverAppId")
        "receiver" -> listOf("receiverAppId", "firebaseReceiverAppId", "senderAppId", "firebaseSenderAppId")
        else -> listOf("senderAppId", "firebaseSenderAppId", "receiverAppId", "firebaseReceiverAppId")
    }
    val appIdCandidates = buildList {
        add(obj to "firebaseAppId")
        add(obj to "appId")
        if (fbObj != null) {
            add(fbObj to "appId")
            add(fbObj to "firebaseAppId")
        }
        for (k in legacyAppKeys) {
            add(obj to k)
            if (fbObj != null) add(fbObj to k)
        }
    }
    val apiKeyCandidates = firebaseFieldCandidates(obj, fbObj, "firebaseApiKey", "apiKey")
    val senderIdCandidates = firebaseFieldCandidates(obj, fbObj, "firebaseSenderId", "senderId")
    val projectIdCandidates = firebaseFieldCandidates(obj, fbObj, "firebaseProjectId", "projectId")
    return InstanceConfig.fromFields(
        relayUrl = requireStringField(obj, "relayUrl"),
        supabaseUrl = requireStringField(obj, "supabaseUrl"),
        supabasePublishableKey = resolveStringCandidate(
            listOf(obj to "supabasePublishableKey", obj to "publishableKey"),
            "supabasePublishableKey"
        ),
        firebaseApiKey = resolveStringCandidate(apiKeyCandidates, "firebaseApiKey"),
        firebaseAppId = resolveStringCandidate(appIdCandidates, "firebaseAppId"),
        firebaseSenderId = resolveStringCandidate(senderIdCandidates, "firebaseSenderId"),
        firebaseProjectId = resolveStringCandidate(projectIdCandidates, "firebaseProjectId")
    )
}

private fun firebaseFieldCandidates(
    root: JsonObject,
    nested: JsonObject?,
    topKey: String,
    nestedKey: String
): List<Pair<JsonObject, String>> = buildList {
    add(root to topKey)
    if (nested != null) {
        add(nested to nestedKey)
        add(nested to topKey)
    }
}

private fun resolveStringCandidate(candidates: List<Pair<JsonObject, String>>, canonicalName: String): String {
    var firstPresent: String? = null
    for ((container, fieldName) in candidates) {
        val el = container.get(fieldName) ?: continue
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Field '$fieldName' must be a string")
        }
        val value = el.asString
        if (firstPresent == null) firstPresent = value
        if (value.isNotBlank()) return value
    }
    return firstPresent
        ?: throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Missing field '$canonicalName'")
}

private fun optionalStringField(obj: JsonObject, name: String): String? {
    val el = obj.get(name) ?: return null
    if (el.isJsonNull) return null
    if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
        throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Field '$name' must be a string")
    }
    return el.asString
}

private fun requireStringField(obj: JsonObject, name: String): String =
    resolveStringCandidate(listOf(obj to name), name)

private fun requireIntField(obj: JsonObject, name: String): Int {
    val el = obj.get(name)
        ?: throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Missing field '$name'")
    if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
        throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Field '$name' must be an integer")
    }
    return try {
        val bd = el.asBigDecimal
        bd.intValueExact()
    } catch (_: Exception) {
        throw SetupConfigException(SetupErrorKind.INVALID_FORMAT, "Field '$name' must be an exact integer")
    }
}
