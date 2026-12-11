package `in`.relaysms.v2.receiver

import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiverManifestIsolationTest {
    @Test
    fun installedReceiverApkContainsZeroSmsPermissionsAndZeroSmsComponents() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_SERVICES or
            PackageManager.GET_ACTIVITIES or
            PackageManager.GET_PROVIDERS
        val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, flags)
        val perms = pkg.requestedPermissions?.toSet().orEmpty()
        val forbiddenSms = setOf(
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.WRITE_SMS",
            "android.permission.RECEIVE_MMS",
            "android.permission.RECEIVE_WAP_PUSH",
            "android.permission.BROADCAST_SMS"
        )
        assertTrue("Receiver APK must hold zero SMS permissions: $perms", (perms intersect forbiddenSms).isEmpty())
        assertTrue(perms.contains("android.permission.INTERNET"))
        assertTrue(perms.contains("android.permission.POST_NOTIFICATIONS"))
        assertTrue(perms.contains("android.permission.USE_BIOMETRIC"))
        assertTrue(perms.contains("android.permission.CAMERA"))
        assertTrue(perms.contains("android.permission.FOREGROUND_SERVICE"))
        assertTrue(perms.contains("android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING"))
        assertFalse(pkg.applicationInfo!!.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val services = pkg.services?.associateBy { it.name }.orEmpty()
        val fgs = services["in.relaysms.v2.receiver.WindowForegroundService"]
        assertTrue("WindowForegroundService must be declared", fgs != null)
        assertFalse("WindowForegroundService must not be exported", fgs!!.exported)
        assertTrue(
            "WindowForegroundService must use remoteMessaging FGS type",
            (fgs.foregroundServiceType and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING) != 0
        )
        val fcm = services["in.relaysms.v2.receiver.RelayMessagingService"]
        assertTrue("RelayMessagingService must be declared", fcm != null)
        assertFalse("RelayMessagingService must not be exported", fcm!!.exported)
    }
}
