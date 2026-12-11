package `in`.relaysms.v2.platform

import android.content.ContentResolver
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import relay.Clock
import relay.ClockSample

/**
 * Android clock and boot/role observer implementing [relay.Clock].
 * Wall clock (`System.currentTimeMillis`) and monotonic uptime (`SystemClock.elapsedRealtime`)
 * are sampled immediately back-to-back before querying OS settings.
 */
class AndroidClock(
    private val contentResolver: ContentResolver,
    private val roleObserver: SmsRoleObserver,
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() }
) : Clock {
    constructor(context: Context, roleObserver: SmsRoleObserver) : this(
        contentResolver = context.contentResolver,
        roleObserver = roleObserver
    )

    override fun sample(): ClockSample {
        // Back-to-back sample with no blocking I/O between wall and elapsed clock reads.
        val wall = wallClock()
        val elapsed = elapsedClock()

        val boot = try {
            val count = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (count >= 0) "boot-$count" else ""
        } catch (_: Throwable) {
            ""
        }

        val automatic = try {
            Settings.Global.getInt(contentResolver, Settings.Global.AUTO_TIME, 0) == 1
        } catch (_: Throwable) {
            false
        }

        val hasRole = try {
            roleObserver.isSmsRoleHeld()
        } catch (_: Throwable) {
            false
        }

        return ClockSample(
            wall = wall,
            elapsed = elapsed,
            boot = boot,
            automatic = automatic,
            hasRole = hasRole
        )
    }
}
