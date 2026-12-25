package org.fossify.commons.extensions

import android.app.Activity
import org.fossify.commons.activities.BaseSimpleActivity

fun checkAppSideloading(activity: Activity): Boolean {
    return false
}

fun isAppSideloaded(activity: Activity): Boolean {
    return false
}

fun showSideloadingDialog(activity: Activity) {
    // Suppressed: Relay SMS custom package build
}

fun showModdedAppWarning(activity: BaseSimpleActivity) {
    // Suppressed: Relay SMS custom package build
}
