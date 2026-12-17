package `in`.relaysms.v2

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import `in`.relaysms.v2.config.AndroidRoleStore

/** Debug/r8Verify-only test probe host excluded from release manifests. */
class RelayProbeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AndroidRoleStore(applicationContext).mode().includesReceiver()) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }
    }
}
