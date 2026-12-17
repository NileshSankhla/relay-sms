package `in`.relaysms.v2.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.messages.BuildConfig
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.databinding.ActivityRelayAboutBinding

/**
 * Custom Relay SMS About screen displaying version, neutral description, future OTA update status,
 * and GPL-3.0 source repository link without third-party promotion or donation links.
 */
class RelayAboutActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityRelayAboutBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.aboutNestedScrollview))
        setupMaterialScrollListener(
            scrollingView = binding.aboutNestedScrollview,
            topAppBar = binding.aboutAppbar
        )

        binding.aboutAppVersion.text = getString(R.string.relay_about_version_format, BuildConfig.VERSION_NAME)

        binding.aboutCheckUpdatesHolder.setOnClickListener {
            ConfirmationDialog(
                activity = this,
                message = getString(R.string.relay_about_check_updates_message, BuildConfig.VERSION_NAME),
                positive = org.fossify.commons.R.string.ok,
                negative = 0,
                dialogTitle = getString(R.string.relay_about_check_updates)
            ) { }
        }

        binding.aboutLicenseHolder.setOnClickListener {
            val uri = Uri.parse(getString(R.string.relay_about_repo_url))
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }.onFailure {
                toast(R.string.relay_about_no_browser)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.aboutAppbar, NavigationIcon.Arrow)
        updateTextColors(binding.aboutNestedScrollview)
        binding.aboutUpdatesSectionLabel.setTextColor(getProperPrimaryColor())
    }
}
