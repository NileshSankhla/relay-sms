package `in`.relaysms.v2.receiver

import android.app.Activity
import android.os.Bundle
import android.util.Base64
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import relay.PairingUiState

/**
 * Debug/r8Verify-only harness helper (excluded from `release` APK) for `tools/t2_synthetic_sender.mjs`.
 * Never logs message content, addresses, private keys, or bearer credentials.
 */
class T2HostedProbeActivity : Activity() {
    private val bg = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phase = intent.getStringExtra("phase").orEmpty()
        val runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()

        when (phase) {
            "configure_instance" -> {
                bg.execute {
                    val setupPayload = intent.getStringExtra("setup_payload").orEmpty()
                    val cfg = if (setupPayload.isNotBlank()) {
                        relay.SetupInvitePayload.parse(setupPayload, expectedRole = "receiver").instanceConfig
                    } else {
                        relay.InstanceConfig.fromFields(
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
                    val initialized = com.google.firebase.FirebaseApp.getApps(applicationContext)
                        .any { it.name == com.google.firebase.FirebaseApp.DEFAULT_APP_NAME }
                    Log.i(TAG, "T2_CONFIG_OK firebaseInitialized=$initialized project=${cfg.firebaseProjectId}")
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
                        "T2_RUNTIME_FCM initialized=$initialized tokenPresent=${!tok.isNullOrBlank()} tokenLen=${tok?.length ?: 0}"
                    )
                    finish()
                }
            }

            "reset" -> {
                bg.execute {
                    runtime.resetAllStateForRePair()
                    WindowForegroundService.syncServiceForOpenWindows(applicationContext, 0)
                    Log.i(TAG, "T2_RESET_OK phase=${runtime.phase()}")
                    finish()
                }
            }

            "scan_sender_qr" -> {
                val b64 = intent.getStringExtra("sender_qr_b64").orEmpty()
                val raw = Base64.decode(b64, Base64.DEFAULT)
                val bmp = QrCodeSupport.generateQrBitmap(raw, 480)
                val decoded = QrCodeSupport.decodeQrFromBitmap(bmp)
                bmp.recycle()
                if (decoded == null) {
                    Log.e(TAG, "T2_SCAN_FAIL zxing_decode_null")
                    finish()
                    return
                }
                val pm = runtime.pairingUiModel()
                if (pm == null) {
                    Log.e(TAG, "T2_SCAN_FAIL runtime_not_ready phase=${runtime.phase()}")
                    finish()
                    return
                }
                pm.startScan()
                val ui = pm.onQrScanned(decoded)
                runtime.notifyChanged()
                if (ui is PairingUiState.ComparingFingerprints) {
                    val replyB64 = Base64.encodeToString(ui.receiverQrEncoded, Base64.NO_WRAP)
                    Log.i(
                        TAG,
                        "T2_QR_READY receiver_id=${runtime.currentMetadata()?.deviceId} " +
                            "self_fp=${ui.selfFp.hex} peer_fp=${ui.peerFp.hex} reply_b64=$replyB64"
                    )
                } else {
                    Log.e(TAG, "T2_SCAN_FAIL state=$ui")
                }
                finish()
            }

            "sync_now" -> {
                bg.execute {
                    val out = runtime.syncNow(fromPushWake = false)
                    Log.i(
                        TAG,
                        "T2_SYNC_OK delivered=${out.syncResult.delivered} rejected=${out.syncResult.rejected} " +
                            "open=${out.openWindowsCount} err=${out.errorCode}"
                    )
                    finish()
                }
            }

            "repair_token" -> {
                bg.execute {
                    val tok = runCatching {
                        Tasks.await(FirebaseMessaging.getInstance().token, 8, TimeUnit.SECONDS)
                    }.getOrNull()
                    val ok = !tok.isNullOrBlank() && runtime.registerPushToken(tok)
                    Log.i(TAG, "T2_REPAIR_TOKEN ok=$ok registered=${runtime.statusSnapshot().pushTokenRegistered}")
                    finish()
                }
            }

            "dump_status" -> {
                val s = runtime.statusSnapshot()
                val c = runtime.consentSnapshot()
                val hasOtp = runtime.otpModel().hasPendingOrVisible()
                val nm = getSystemService(android.app.NotificationManager::class.java)
                val codeNotifPosted = nm?.activeNotifications?.any { it.id == Notifications.NOTIF_ID_CODE } == true
                Log.i(
                    TAG,
                    "T2_STATUS phase=${runtime.phase()} enrolled=${s.enrolled} backing=${s.keyBacking} " +
                        "push=${s.pushTokenRegistered} open=${c.openCount} wakes=${s.fcmWakeCount} " +
                        "delivered=${s.deliveredCount} rejected=${s.rejectedCount} " +
                        "codeNotif=$codeNotifPosted err=${s.lastErrorCode} failed=${s.isFailed} " +
                        "repair=${s.isRepairRequired} otpPending=$hasOtp"
                )
                finish()
            }

            "test_notif" -> {
                Notifications.postGenericCodeNotification(applicationContext)
                val nm = getSystemService(android.app.NotificationManager::class.java)
                val active = nm?.activeNotifications?.joinToString(";") {
                    val extras = it.notification.extras
                    "id=${it.id}:vis=${it.notification.visibility}:title=${extras.getString("android.title")}:text=${extras.getString("android.text")}"
                }.orEmpty()
                Log.i(TAG, "T2_TEST_NOTIF $active")
                finish()
            }

            else -> {
                Log.e(TAG, "T2_UNKNOWN_PHASE phase=$phase")
                finish()
            }
        }
    }

    override fun onDestroy() {
        bg.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RelayT2Probe"
    }
}
