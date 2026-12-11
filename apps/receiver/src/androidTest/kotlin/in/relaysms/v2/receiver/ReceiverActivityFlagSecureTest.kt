package `in`.relaysms.v2.receiver

import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiverActivityFlagSecureTest {
    @Test
    fun mainActivityWindowEnforcesFlagSecure() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val flags = activity.window.attributes.flags
                assertNotEquals(
                    "MainActivity must set FLAG_SECURE to protect OTPs and safety codes (R4)",
                    0,
                    flags and WindowManager.LayoutParams.FLAG_SECURE
                )
            }
        }
    }
}
