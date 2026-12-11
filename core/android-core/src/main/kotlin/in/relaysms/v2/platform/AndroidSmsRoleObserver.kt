package `in`.relaysms.v2.platform

import android.app.role.RoleManager
import android.content.Context

fun interface SmsRoleObserver {
    fun isSmsRoleHeld(): Boolean
}

/**
 * Observes Android's default SMS role (`RoleManager.ROLE_SMS`) for sender consent enforcement.
 * Fails closed (`false`) if the role service is unavailable or role ownership is revoked.
 */
class AndroidSmsRoleObserver(context: Context) : SmsRoleObserver {
    private val roleManager: RoleManager? = context.getSystemService(RoleManager::class.java)

    override fun isSmsRoleHeld(): Boolean {
        val mgr = roleManager ?: return false
        return try {
            mgr.isRoleAvailable(RoleManager.ROLE_SMS) && mgr.isRoleHeld(RoleManager.ROLE_SMS)
        } catch (_: Throwable) {
            false
        }
    }
}
