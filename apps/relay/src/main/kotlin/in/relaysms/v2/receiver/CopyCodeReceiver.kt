package `in`.relaysms.v2.receiver

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

class CopyCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getStringExtra(Notifications.EXTRA_CODE_TEXT) ?: return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("Verification Code", code)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "Code copied: $code", Toast.LENGTH_SHORT).show()
    }
}
