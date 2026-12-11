package `in`.relaysms.v2.sender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import org.fossify.messages.R
import relay.PairedPeerInfo
import relay.SenderPairingUiState

class RelayPairActivity : ComponentActivity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = RelaySenderRuntime.getInstance(this)

        setContent {
            var phase by remember { mutableStateOf(runtime.phase()) }
            var pairingState by remember {
                mutableStateOf(runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle)
            }
            var paired by remember { mutableStateOf(runtime.pairedReceivers()) }
            var hasCamera by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var busy by remember { mutableStateOf(false) }
            var pendingUnpair by remember { mutableStateOf<PairedPeerInfo?>(null) }

            val cameraLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasCamera = granted
            }

            DisposableEffect(runtime) {
                val listener = {
                    runOnUiThread {
                        phase = runtime.phase()
                        pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                        paired = runtime.pairedReceivers()
                    }
                }
                runtime.addChangeListener(listener)
                onDispose { runtime.removeChangeListener(listener) }
            }

            RelaySenderTheme {
                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding(),
                    topBar = { TopAppBar(title = { Text(stringResource(R.string.relay_pair_title)) }) }
                ) { padding ->
                    PairScreenBody(
                        modifier = Modifier
                            .padding(padding)
                            .padding(16.dp),
                        phase = phase,
                        pairingState = pairingState,
                        pairedReceivers = paired,
                        hasCameraPermission = hasCamera,
                        busy = busy,
                        onRequestCamera = { cameraLauncher.launch(Manifest.permission.CAMERA) },
                        onStartPairing = {
                            runtime.startPairing()
                            pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                        },
                        onBeginScanReply = {
                            runtime.beginScanReplyQr()
                            pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                        },
                        onReceiverQrDecoded = { bytes ->
                            runtime.onReceiverQrScanned(bytes)
                            pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                        },
                        onCancelPairing = {
                            runtime.resetPairing()
                            pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                        },
                        onConfirmMatch = {
                            busy = true
                            ioExecutor.execute {
                                runtime.confirmPairingMatch()
                                runOnUiThread {
                                    pairingState = runtime.pairingModel()?.state() ?: SenderPairingUiState.Idle
                                    paired = runtime.pairedReceivers()
                                    busy = false
                                }
                            }
                        },
                        onAskUnpair = { peer -> pendingUnpair = peer },
                        onOpenStatus = { startActivity(Intent(this, RelayStatusActivity::class.java)) },
                        onOpenWizard = { startActivity(Intent(this, RelaySetupWizardActivity::class.java)) },
                        onClose = { finish() }
                    )

                    pendingUnpair?.let { target ->
                        AlertDialog(
                            onDismissRequest = { pendingUnpair = null },
                            title = { Text(stringResource(R.string.relay_unpair_confirm_title, target.label)) },
                            text = { Text(stringResource(R.string.relay_unpair_confirm_body)) },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        runtime.unpair(target.id)
                                        pendingUnpair = null
                                        paired = runtime.pairedReceivers()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Text(stringResource(R.string.relay_unpair_btn))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { pendingUnpair = null }) {
                                    Text(stringResource(R.string.relay_cancel))
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PairScreenBody(
    modifier: Modifier = Modifier,
    phase: SenderPhase,
    pairingState: SenderPairingUiState,
    pairedReceivers: List<PairedPeerInfo>,
    hasCameraPermission: Boolean,
    busy: Boolean,
    onRequestCamera: () -> Unit,
    onStartPairing: () -> Unit,
    onBeginScanReply: () -> Unit,
    onReceiverQrDecoded: (ByteArray) -> Unit,
    onCancelPairing: () -> Unit,
    onConfirmMatch: () -> Unit,
    onAskUnpair: (PairedPeerInfo) -> Unit,
    onOpenStatus: () -> Unit,
    onOpenWizard: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        if (phase != SenderPhase.READY) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(
                            if (phase == SenderPhase.UNENROLLED) R.string.pause_not_enrolled
                            else R.string.relay_status_key_repair_title
                        ),
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onOpenWizard) {
                            Text(stringResource(R.string.relay_menu_setup_wizard))
                        }
                        OutlinedButton(onClick = onOpenStatus) {
                            Text(stringResource(R.string.relay_menu_status))
                        }
                    }
                }
            }
        } else {
            when (pairingState) {
                SenderPairingUiState.Idle -> {
                    Button(
                        onClick = onStartPairing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.relay_pair_start_btn))
                    }
                }

                is SenderPairingUiState.ShowingSenderQr -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.relay_pair_show_qr_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            val qrBmp = remember(pairingState.senderQrEncoded) {
                                QrCodeSupport.generateQrBitmap(pairingState.senderQrEncoded, 512)
                            }
                            Image(
                                bitmap = qrBmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.relay_pair_show_qr_title),
                                modifier = Modifier.size(220.dp)
                            )
                            Text(stringResource(R.string.relay_pair_self_fp), fontWeight = FontWeight.SemiBold)
                            Text(pairingState.selfFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.selfFp.digits, fontFamily = FontFamily.Monospace)

                            if (!pairingState.scanningReceiverQr) {
                                Button(
                                    onClick = onBeginScanReply,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.relay_pair_scan_reply_btn))
                                }
                            } else if (!hasCameraPermission) {
                                Text(stringResource(R.string.relay_pair_camera_permission_needed))
                                Button(
                                    onClick = onRequestCamera,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.relay_pair_grant_camera))
                                }
                            } else {
                                Text(stringResource(R.string.relay_pair_scanning_hint))
                                SenderCameraScannerBox(onQrBytes = onReceiverQrDecoded)
                            }

                            OutlinedButton(
                                onClick = onCancelPairing,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.relay_cancel))
                            }
                        }
                    }
                }

                is SenderPairingUiState.ComparingFingerprints -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.relay_pair_compare_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(stringResource(R.string.relay_pair_compare_hint))
                            Text(stringResource(R.string.relay_pair_self_fp), fontWeight = FontWeight.SemiBold)
                            Text(pairingState.selfFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.selfFp.digits, fontFamily = FontFamily.Monospace)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.relay_pair_peer_fp, pairingState.receiverQr.label),
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(pairingState.peerFp.words, fontFamily = FontFamily.Monospace)
                            Text(pairingState.peerFp.digits, fontFamily = FontFamily.Monospace)

                            pairingState.recoverableError?.let { err ->
                                Text(
                                    text = stringResource(senderErrorStringRes(err)),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }

                            Button(
                                onClick = onConfirmMatch,
                                enabled = !busy && !pairingState.isConfirming,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    stringResource(
                                        if (pairingState.pendingRelayConfirmation != null) R.string.relay_pair_retry_confirm
                                        else R.string.relay_pair_confirm_btn
                                    )
                                )
                            }
                            OutlinedButton(
                                onClick = onCancelPairing,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.relay_cancel))
                            }
                        }
                    }
                }

                is SenderPairingUiState.AwaitingRouteApproval -> {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.relay_pair_awaiting_admin_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(stringResource(R.string.relay_pair_awaiting_admin_body, pairingState.receiverLabel))
                            Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.relay_done))
                            }
                        }
                    }
                }

                is SenderPairingUiState.Failed -> {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(senderErrorStringRes(pairingState.code)),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.Bold
                            )
                            Button(onClick = onCancelPairing, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.relay_back))
                            }
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.relay_paired_list_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (pairedReceivers.isEmpty()) {
                    Text(
                        text = stringResource(R.string.relay_paired_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    for (peer in pairedReceivers) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(peer.label, fontWeight = FontWeight.SemiBold)
                                Text(peer.words, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                Text(peer.digits, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                            OutlinedButton(onClick = { onAskUnpair(peer) }) {
                                Text(stringResource(R.string.relay_unpair_btn))
                            }
                        }
                    }
                }
            }
        }

        OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.relay_close))
        }
    }
}

@Composable
internal fun SenderCameraScannerBox(onQrBytes: (ByteArray) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val analyzer = remember {
        QrCodeSupport.CameraQrAnalyzer { bytes ->
            ContextCompat.getMainExecutor(context).execute { onQrBytes(bytes) }
        }
    }
    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }
    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
                val preview = Preview.Builder().build().apply {
                    surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .apply { setAnalyzer(executor, analyzer) }
                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
    )
}
