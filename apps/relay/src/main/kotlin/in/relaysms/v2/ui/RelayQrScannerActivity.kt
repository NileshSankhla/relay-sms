package `in`.relaysms.v2.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import `in`.relaysms.v2.config.AndroidRoleStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.databinding.ActivityRelayQrScannerBinding

/**
 * Native Fossify-themed CameraX QR scanner returning decoded payload bytes and UTF-8 text.
 */
class RelayQrScannerActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityRelayQrScannerBinding::inflate)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var startedCamera = false

    private val analyzer = QrCodeSupport.CameraQrAnalyzer { bytes ->
        runOnUiThread {
            val result = Intent().apply {
                putExtra(EXTRA_QR_BYTES, bytes)
                putExtra(EXTRA_QR_TEXT, String(bytes, Charsets.UTF_8))
            }
            setResult(RESULT_OK, result)
            finish()
        }
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                binding.qrPermissionHolder.beGone()
                binding.qrPreviewView.beVisible()
                binding.qrScannerHint.beVisible()
                startCamera()
            } else {
                showPermissionPrompt()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        if (AndroidRoleStore(applicationContext).mode().includesReceiver()) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        }

        setupEdgeToEdge(padBottomSystem = listOf(binding.qrScannerHint, binding.qrPermissionHolder))

        intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let { title ->
            binding.qrScannerToolbar.title = title
        }
        intent.getStringExtra(EXTRA_SUBTITLE)?.takeIf { it.isNotBlank() }?.let { subtitle ->
            binding.qrScannerHint.text = subtitle
        }

        binding.qrGrantPermissionBtn.setOnClickListener {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        ensureCameraAndStart()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.qrScannerAppbar, NavigationIcon.Arrow)
        updateTextColors(binding.qrPermissionHolder)
        binding.qrGrantPermissionBtn.applyFossifyPrimaryStyle(getProperPrimaryColor())
        if (!startedCamera && hasCameraPermission()) {
            binding.qrPermissionHolder.beGone()
            binding.qrPreviewView.beVisible()
            binding.qrScannerHint.beVisible()
            startCamera()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensureCameraAndStart() {
        if (hasCameraPermission()) {
            startCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showPermissionPrompt() {
        binding.qrPreviewView.beGone()
        binding.qrScannerHint.beGone()
        binding.qrPermissionHolder.beVisible()
    }

    private fun startCamera() {
        if (startedCamera) return
        startedCamera = true
        analyzer.reset()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener(
            {
                if (isDestroyed || isFinishing) {
                    startedCamera = false
                    return@addListener
                }
                val provider = runCatching { future.get() }.getOrNull()
                if (provider == null) {
                    startedCamera = false
                    toast(R.string.relay_scan_qr_camera_error)
                    return@addListener
                }
                if (isDestroyed || isFinishing) {
                    startedCamera = false
                    return@addListener
                }
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = binding.qrPreviewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, analyzer) }
                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }.onFailure {
                    startedCamera = false
                    if (!isDestroyed && !isFinishing) {
                        toast(R.string.relay_scan_qr_camera_error)
                    }
                }
            },
            ContextCompat.getMainExecutor(this)
        )
    }

    override fun onDestroy() {
        runCatching { cameraProvider?.unbindAll() }
        analysisExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_QR_BYTES = "extra_qr_bytes"
        const val EXTRA_QR_TEXT = "extra_qr_text"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
    }
}
