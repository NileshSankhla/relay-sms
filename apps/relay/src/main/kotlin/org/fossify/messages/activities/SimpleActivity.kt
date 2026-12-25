package org.fossify.messages.activities

import android.os.Bundle
import android.view.ViewGroup
import android.widget.TextView
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.baseConfig
import org.fossify.commons.extensions.beGone
import org.fossify.commons.helpers.SIDELOADING_FALSE
import org.fossify.messages.R

open class SimpleActivity : BaseSimpleActivity() {

    override fun getPackageName(): String {
        val realPkg = super.getPackageName()
        val stackTrace = Thread.currentThread().stackTrace
        for (element in stackTrace) {
            val method = element.methodName
            val cls = element.className
            if (method == "checkAppSideloading" ||
                method == "showModdedAppWarning" ||
                method == "isAppSideloaded" ||
                method == "showSideloadingDialog" ||
                method == "FakeVersionCheck" ||
                (cls.endsWith("BaseSimpleActivity") && method == "onCreate") ||
                (cls.endsWith("BaseSplashActivity") && method == "onCreate")
            ) {
                return "org.fossify.messages"
            }
        }
        return realPkg
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        baseConfig.appSideloadingStatus = SIDELOADING_FALSE
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        baseConfig.appSideloadingStatus = SIDELOADING_FALSE
        super.onResume()
        dismissFakeAppDialogs()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            dismissFakeAppDialogs()
        }
    }

    private fun dismissFakeAppDialogs() {
        try {
            val decorView = window?.decorView as? ViewGroup ?: return
            dismissFakeDialogsInView(decorView)
        } catch (_: Exception) {
        }
    }

    private fun dismissFakeDialogsInView(viewGroup: ViewGroup) {
        for (i in 0 until viewGroup.childCount) {
            val child = viewGroup.getChildAt(i)
            if (child is TextView && child.text?.toString()?.contains("fake version", ignoreCase = true) == true) {
                child.beGone()
                (child.parent as? ViewGroup)?.beGone()
            } else if (child is ViewGroup) {
                dismissFakeDialogsInView(child)
            }
        }
    }

    override fun getAppIconIDs() = arrayListOf(
        R.mipmap.ic_launcher_red,
        R.mipmap.ic_launcher_pink,
        R.mipmap.ic_launcher_purple,
        R.mipmap.ic_launcher_deep_purple,
        R.mipmap.ic_launcher_indigo,
        R.mipmap.ic_launcher_blue,
        R.mipmap.ic_launcher_light_blue,
        R.mipmap.ic_launcher_cyan,
        R.mipmap.ic_launcher_teal,
        R.mipmap.ic_launcher,
        R.mipmap.ic_launcher_light_green,
        R.mipmap.ic_launcher_lime,
        R.mipmap.ic_launcher_yellow,
        R.mipmap.ic_launcher_amber,
        R.mipmap.ic_launcher_orange,
        R.mipmap.ic_launcher_deep_orange,
        R.mipmap.ic_launcher_brown,
        R.mipmap.ic_launcher_blue_grey,
        R.mipmap.ic_launcher_grey_black
    )

    override fun getAppLauncherName() = getString(R.string.app_launcher_name)

    override fun getRepositoryName() = "Messages"
}
