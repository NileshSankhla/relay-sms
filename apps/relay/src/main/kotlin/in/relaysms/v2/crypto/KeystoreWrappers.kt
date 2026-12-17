package `in`.relaysms.v2.crypto

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.widget.Toast
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.RelaySyncWorker
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.sender.RelayForwardingSettings
import `in`.relaysms.v2.sender.RelaySenderFlushWorker
import `in`.relaysms.v2.sender.RelaySenderRuntime
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import relay.ReceiverErrorCode
import relay.SetupConfigException
import relay.SetupInvitePayload

/**
 * Coordinates app-level BIOMETRIC_STRONG Keystore prompts, sensitive clipboard sanitization,
 * setup deep-link parsing, and full role-switch state/token resets across Sender and Receiver modes.
 */
object BiometricCryptoHelper {
    fun isStrongBiometricReady(context: Context): Boolean =
        ReceiverRuntime.isStrongBiometricReady(context)

    fun authenticateStrongWithCipher(
        activity: Activity,
        title: String,
        subtitle: String,
        cancelLabel: String,
        cipher: Cipher,
        onAuthenticated: (Cipher) -> Unit,
        onFailedOrCancelled: (ReceiverErrorCode) -> Unit
    ) {
        if (!isStrongBiometricReady(activity)) {
            onFailedOrCancelled(ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE)
            return
        }
        val cancel = CancellationSignal()
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(cancelLabel, activity.mainExecutor) { _, _ ->
                onFailedOrCancelled(ReceiverErrorCode.BIOMETRIC_CANCELLED)
            }
            .build()
        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            cancel,
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher != null) {
                        onAuthenticated(authedCipher)
                    } else {
                        onFailedOrCancelled(ReceiverErrorCode.AUTH_REQUIRED)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val mapped = when (errorCode) {
                        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                        BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
                            ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE
                        else -> ReceiverErrorCode.BIOMETRIC_CANCELLED
                    }
                    onFailedOrCancelled(mapped)
                }
            }
        )
    }

    fun errorCodeFromThrowable(t: Throwable): ReceiverErrorCode = when (t) {
        is relay.KeyInvalidatedException -> ReceiverErrorCode.KEY_INVALIDATED
        is relay.KeyMissingException -> ReceiverErrorCode.KEY_MISSING
        is relay.SigningAuthRequiredException -> ReceiverErrorCode.AUTH_REQUIRED
        is relay.RelayHttpError -> ReceiverErrorCode.fromHttpStatus(t.status)
        is java.io.IOException -> ReceiverErrorCode.RELAY_NETWORK_IO
        else -> ReceiverErrorCode.entries.find { it.name == t.message } ?: ReceiverErrorCode.UNKNOWN_INTERNAL
    }

    fun fetchFcmTokenQuietly(context: Context): String? = runCatching {
        if (!AndroidInstanceConfigStore.ensureFirebaseInitialized(context)) return null
        com.google.android.gms.tasks.Tasks.await(
            FirebaseMessaging.getInstance().token,
            5,
            TimeUnit.SECONDS
        )
    }.getOrNull()
}

object ClipboardSecurityHelper {
    fun copySensitive(context: Context, label: String, text: String, toastMessage: String) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    }
}

object SetupDeepLinkHelper {
    fun extractSetupUri(intent: Intent?): String? {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return null
        val data = intent.data ?: return null
        if (!"relaysms".equals(data.scheme, ignoreCase = true)) return null
        return data.toString()
    }

    fun tryParseSetup(raw: String, expectedRole: String? = null): Result<SetupInvitePayload> = try {
        Result.success(SetupInvitePayload.parse(raw, expectedRole))
    } catch (ex: SetupConfigException) {
        Result.failure(ex)
    } catch (t: Throwable) {
        Result.failure(t)
    }
}

object RoleResetHelper {
    /**
     * Erases Receiver and Sender keys, credentials, state/outbox/HWM, encrypted feed,
     * WorkManager schedules, instance config, FCM registration, and active device role.
     * Intended strictly after explicit user confirmation on Reset & Switch Role.
     */
    fun resetAllAndSwitchRole(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            WindowForegroundService.syncServiceForOpenWindows(
                appContext,
                0,
                hasTimedOpen = false,
                isAlwaysOnActive = false
            )
        }
        runCatching { Notifications.cancelCodeNotification(appContext) }
        runCatching { RelaySyncWorker.cancelAll(appContext) }
        runCatching { RelaySenderFlushWorker.cancelAll(appContext) }

        runCatching { ReceiverRuntime.getInstance(appContext).resetAllStateForRePair() }
        runCatching { RelaySenderRuntime.getInstance(appContext).resetForRePair() }
        runCatching { RelayForwardingSettings(appContext).clearAll() }

        runCatching {
            if (FirebaseApp.getApps(appContext).isNotEmpty()) {
                com.google.android.gms.tasks.Tasks.await(
                    FirebaseMessaging.getInstance().deleteToken(),
                    3,
                    TimeUnit.SECONDS
                )
            }
        }
        runCatching { AndroidInstanceConfigStore(appContext).delete() }
        runCatching { AndroidRoleStore(appContext).setMode(AppMode.UNCONFIGURED) }
    }
}
