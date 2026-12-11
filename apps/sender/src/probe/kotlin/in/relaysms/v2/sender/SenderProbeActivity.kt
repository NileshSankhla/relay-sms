package `in`.relaysms.v2.sender

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import relay.InstanceConfig
import relay.SetupInvitePayload

/**
 * Debug/r8Verify-only harness helper (excluded from `release` APK) to verify runtime
 * FirebaseOptions initialization and FCM token retrieval on :sender without `google-services.json`.
 */
class SenderProbeActivity : Activity() {
    private val bg = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phase = intent.getStringExtra("phase").orEmpty()
        val runtime = RelaySenderRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()

        when (phase) {
            "configure_instance" -> {
                bg.execute {
                    val setupPayload = intent.getStringExtra("setup_payload").orEmpty()
                    val cfg = if (setupPayload.isNotBlank()) {
                        SetupInvitePayload.parse(setupPayload, expectedRole = "sender").instanceConfig
                    } else {
                        InstanceConfig.fromFields(
                            relayUrl = intent.getStringExtra("relay_url").orEmpty(),
                            supabaseUrl = intent.getStringExtra("supabase_url").orEmpty(),
                            supabasePublishableKey = intent.getStringExtra("supabase_key").orEmpty(),
                            firebaseApiKey = intent.getStringExtra("firebase_api_key").orEmpty(),
                            firebaseAppId = intent.getStringExtra("firebase_app_id").orEmpty(),
                            firebaseSenderId = intent.getStringExtra("firebase_sender_id").orEmpty(),
                            firebaseProjectId = intent.getStringExtra("firebase_project_id").orEmpty()
                        )
                    }
                    runtime.saveInstanceConfig(cfg)
                    val initialized = FirebaseApp.getApps(applicationContext)
                        .any { it.name == FirebaseApp.DEFAULT_APP_NAME }
                    Log.i(TAG, "SENDER_CONFIG_OK firebaseInitialized=$initialized")
                    finish()
                }
            }

            "test_runtime_fcm" -> {
                bg.execute {
                    val initialized = runtime.ensureFirebaseInitialized()
                    val tok = if (initialized) {
                        runCatching {
                            Tasks.await(FirebaseMessaging.getInstance().deleteToken(), 10, TimeUnit.SECONDS)
                        }
                        runCatching {
                            Tasks.await(FirebaseMessaging.getInstance().token, 15, TimeUnit.SECONDS)
                        }.getOrNull()
                    } else {
                        null
                    }
                    Log.i(
                        TAG,
                        "SENDER_RUNTIME_FCM initialized=$initialized tokenPresent=${!tok.isNullOrBlank()} tokenLen=${tok?.length ?: 0}"
                    )
                    finish()
                }
            }

            else -> finish()
        }
    }

    override fun onDestroy() {
        bg.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SenderProbe"
    }
}
