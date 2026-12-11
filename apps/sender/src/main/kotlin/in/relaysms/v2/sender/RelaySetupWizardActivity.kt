package `in`.relaysms.v2.sender

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.fossify.messages.R
import relay.InstanceConfig
import relay.RelayHttpError
import relay.SetupConfigException
import relay.SetupErrorKind
import relay.SetupInvitePayload

class RelaySetupWizardActivity : ComponentActivity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = RelaySenderRuntime.getInstance(this)
        val settings = runtime.settings()
        val initialCfg = runtime.currentInstanceConfig()

        setContent {
            var step by remember { mutableIntStateOf(0) }
            var rcsConfirmed by remember { mutableStateOf(settings.snapshot().rcsDisabledConfirmed) }
            var smsRoleHeld by remember { mutableStateOf(runtime.isSmsRoleHeld()) }
            var cameraGranted by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var notifGranted by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var phoneStateGranted by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            var phase by remember { mutableStateOf(runtime.phase()) }
            var meta by remember { mutableStateOf(runtime.currentMetadata()) }
            var pairedCount by remember { mutableIntStateOf(runtime.pairedReceivers().size) }

            var setupInput by remember { mutableStateOf("") }
            var scanningSetupQr by remember { mutableStateOf(false) }
            var showAdvancedFields by remember { mutableStateOf(initialCfg == null) }
            var setupLoadedProject by remember { mutableStateOf<String?>(null) }

            var invite by remember { mutableStateOf("") }
            var label by remember { mutableStateOf("") }
            var relayUrl by remember { mutableStateOf(initialCfg?.relayUrl ?: runtime.currentMountUrl()) }
            var supabaseUrl by remember { mutableStateOf(initialCfg?.supabaseUrl.orEmpty()) }
            var supabaseKey by remember { mutableStateOf(initialCfg?.supabasePublishableKey.orEmpty()) }
            var firebaseApiKey by remember { mutableStateOf(initialCfg?.firebaseApiKey.orEmpty()) }
            var firebaseAppId by remember { mutableStateOf(initialCfg?.firebaseAppId.orEmpty()) }
            var firebaseSenderId by remember { mutableStateOf(initialCfg?.firebaseSenderId.orEmpty()) }
            var firebaseProjectId by remember { mutableStateOf(initialCfg?.firebaseProjectId.orEmpty()) }
            var busy by remember { mutableStateOf(false) }
            var feedback by remember { mutableStateOf<String?>(null) }

            fun applySetupText(raw: String) {
                try {
                    val payload = SetupInvitePayload.parse(raw, expectedRole = "sender")
                    val cfg = payload.instanceConfig
                    relayUrl = cfg.relayUrl
                    supabaseUrl = cfg.supabaseUrl
                    supabaseKey = cfg.supabasePublishableKey
                    firebaseApiKey = cfg.firebaseApiKey
                    firebaseAppId = cfg.firebaseAppId
                    firebaseSenderId = cfg.firebaseSenderId
                    firebaseProjectId = cfg.firebaseProjectId
                    invite = payload.inviteToken
                    setupLoadedProject = "${cfg.firebaseProjectId} (${cfg.qrOrigin()})"
                    scanningSetupQr = false
                    showAdvancedFields = false
                    feedback = null
                } catch (ex: SetupConfigException) {
                    feedback = if (ex.kind == SetupErrorKind.WRONG_ROLE) {
                        getString(R.string.relay_wizard_setup_wrong_role)
                    } else {
                        getString(R.string.relay_wizard_setup_invalid)
                    }
                }
            }

            val roleLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) {
                smsRoleHeld = runtime.isSmsRoleHeld()
            }
            val cameraLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                cameraGranted = granted
                if (granted) scanningSetupQr = true
            }
            val permLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) {
                notifGranted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                phoneStateGranted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.READ_PHONE_STATE
                ) == PackageManager.PERMISSION_GRANTED
            }

            DisposableEffect(runtime) {
                val listener = {
                    runOnUiThread {
                        phase = runtime.phase()
                        meta = runtime.currentMetadata()
                        pairedCount = runtime.pairedReceivers().size
                        smsRoleHeld = runtime.isSmsRoleHeld()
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
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(R.string.relay_wizard_title)) },
                            actions = {
                                TextButton(onClick = {
                                    settings.setSetupWizardCompleted(true)
                                    finish()
                                }) {
                                    Text(stringResource(R.string.relay_skip_for_now))
                                }
                            }
                        )
                    }
                ) { padding ->
                    Column(
                        modifier = Modifier
                            .padding(padding)
                            .padding(16.dp)
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.relay_wizard_step_counter, step + 1),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(
                            progress = { (step + 1) / 5f },
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (busy) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }

                        when (step) {
                            0 -> {
                                WizardStepCard(title = stringResource(R.string.relay_wizard_step1_title)) {
                                    Text(stringResource(R.string.relay_wizard_step1_body))
                                    Text(
                                        stringResource(R.string.relay_wizard_step1_safe),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            1 -> {
                                WizardStepCard(title = stringResource(R.string.relay_wizard_step2_title)) {
                                    Text(stringResource(R.string.relay_wizard_step2_body))
                                    Text(
                                        stringResource(R.string.relay_wizard_step2_steps),
                                        fontWeight = FontWeight.Medium
                                    )
                                    Card(
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                                        )
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                stringResource(R.string.relay_wizard_step2_rollback_title),
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                stringResource(R.string.relay_wizard_step2_rollback_body),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val nextVal = !rcsConfirmed
                                                rcsConfirmed = nextVal
                                                settings.setRcsDisabledConfirmed(nextVal)
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = rcsConfirmed,
                                            onCheckedChange = { checked ->
                                                rcsConfirmed = checked
                                                settings.setRcsDisabledConfirmed(checked)
                                            }
                                        )
                                        Text(stringResource(R.string.relay_wizard_step2_checkbox))
                                    }
                                }
                            }

                            2 -> {
                                WizardStepCard(title = stringResource(R.string.relay_wizard_step3_title)) {
                                    Text(stringResource(R.string.relay_wizard_step3_body))
                                    Text(
                                        text = stringResource(
                                            if (smsRoleHeld) R.string.relay_wizard_role_held
                                            else R.string.relay_wizard_role_missing
                                        ),
                                        fontWeight = FontWeight.Bold,
                                        color = if (smsRoleHeld) MaterialTheme.colorScheme.secondary
                                        else MaterialTheme.colorScheme.error
                                    )
                                    Button(
                                        onClick = {
                                            val rm = getSystemService(RoleManager::class.java)
                                            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                                                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(stringResource(R.string.relay_wizard_set_default_sms))
                                    }
                                    if (!notifGranted || !phoneStateGranted) {
                                        OutlinedButton(
                                            onClick = {
                                                permLauncher.launch(
                                                    arrayOf(
                                                        Manifest.permission.POST_NOTIFICATIONS,
                                                        Manifest.permission.READ_PHONE_STATE
                                                    )
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                if (!notifGranted) stringResource(R.string.relay_wizard_grant_notifications)
                                                else stringResource(R.string.relay_wizard_grant_phone_state)
                                            )
                                        }
                                    }
                                }
                            }

                            3 -> {
                                WizardStepCard(title = stringResource(R.string.relay_wizard_step4_title)) {
                                    if (phase == SenderPhase.READY && meta != null) {
                                        Text(
                                            stringResource(
                                                R.string.relay_wizard_step4_enrolled,
                                                meta!!.deviceId.take(12),
                                                runtime.statusSnapshot().keyBacking
                                            ),
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                    } else {
                                        Button(
                                            onClick = {
                                                if (cameraGranted) {
                                                    scanningSetupQr = !scanningSetupQr
                                                } else {
                                                    cameraLauncher.launch(Manifest.permission.CAMERA)
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                stringResource(
                                                    if (scanningSetupQr && cameraGranted) R.string.relay_wizard_stop_scan
                                                    else R.string.relay_wizard_scan_setup_qr
                                                )
                                            )
                                        }
                                        if (scanningSetupQr && cameraGranted) {
                                            Text(
                                                stringResource(R.string.relay_wizard_setup_scan_hint),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            SenderCameraScannerBox(
                                                onQrBytes = { bytes ->
                                                    applySetupText(String(bytes, StandardCharsets.UTF_8))
                                                }
                                            )
                                        }
                                        OutlinedTextField(
                                            value = setupInput,
                                            onValueChange = { setupInput = it },
                                            label = { Text(stringResource(R.string.relay_wizard_paste_setup_label)) },
                                            singleLine = false,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedButton(
                                            onClick = { applySetupText(setupInput) },
                                            enabled = !busy && setupInput.isNotBlank(),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(stringResource(R.string.relay_wizard_apply_setup_btn))
                                        }
                                        setupLoadedProject?.let { desc ->
                                            Text(
                                                stringResource(R.string.relay_wizard_setup_loaded_fmt, desc),
                                                color = MaterialTheme.colorScheme.secondary,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                        OutlinedTextField(
                                            value = invite,
                                            onValueChange = { invite = it },
                                            label = { Text(stringResource(R.string.relay_wizard_invite_label)) },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = label,
                                            onValueChange = { label = it },
                                            label = { Text(stringResource(R.string.relay_wizard_device_label)) },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        TextButton(onClick = { showAdvancedFields = !showAdvancedFields }) {
                                            Text(
                                                stringResource(
                                                    if (showAdvancedFields) R.string.relay_wizard_advanced_hide
                                                    else R.string.relay_wizard_advanced_show
                                                )
                                            )
                                        }
                                        if (showAdvancedFields) {
                                            OutlinedTextField(
                                                value = relayUrl,
                                                onValueChange = { relayUrl = it },
                                                label = { Text(stringResource(R.string.relay_wizard_url_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = supabaseUrl,
                                                onValueChange = { supabaseUrl = it },
                                                label = { Text(stringResource(R.string.relay_wizard_supabase_url_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = supabaseKey,
                                                onValueChange = { supabaseKey = it },
                                                label = { Text(stringResource(R.string.relay_wizard_supabase_key_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = firebaseApiKey,
                                                onValueChange = { firebaseApiKey = it },
                                                label = { Text(stringResource(R.string.relay_wizard_fb_api_key_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = firebaseAppId,
                                                onValueChange = { firebaseAppId = it },
                                                label = { Text(stringResource(R.string.relay_wizard_fb_app_id_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = firebaseSenderId,
                                                onValueChange = { firebaseSenderId = it },
                                                label = { Text(stringResource(R.string.relay_wizard_fb_sender_id_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            OutlinedTextField(
                                                value = firebaseProjectId,
                                                onValueChange = { firebaseProjectId = it },
                                                label = { Text(stringResource(R.string.relay_wizard_fb_project_id_label)) },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                val cfg = try {
                                                    InstanceConfig.fromFields(
                                                        relayUrl = relayUrl,
                                                        supabaseUrl = supabaseUrl,
                                                        supabasePublishableKey = supabaseKey,
                                                        firebaseApiKey = firebaseApiKey,
                                                        firebaseAppId = firebaseAppId,
                                                        firebaseSenderId = firebaseSenderId,
                                                        firebaseProjectId = firebaseProjectId
                                                    )
                                                } catch (ex: SetupConfigException) {
                                                    feedback = if (ex.kind == SetupErrorKind.WRONG_ROLE) {
                                                        getString(R.string.relay_wizard_setup_wrong_role)
                                                    } else {
                                                        getString(R.string.relay_wizard_setup_invalid)
                                                    }
                                                    return@Button
                                                }
                                                busy = true
                                                feedback = null
                                                ioExecutor.execute {
                                                    runtime.saveInstanceConfig(cfg)
                                                    val token = if (runtime.ensureFirebaseInitialized()) {
                                                        runCatching {
                                                            Tasks.await(FirebaseMessaging.getInstance().token, 5, TimeUnit.SECONDS)
                                                        }.getOrNull()
                                                    } else {
                                                        null
                                                    }
                                                    val res = runtime.enroll(invite, label, cfg.relayUrl, token)
                                                    runOnUiThread {
                                                        busy = false
                                                        if (res.isSuccess) {
                                                            phase = runtime.phase()
                                                            meta = runtime.currentMetadata()
                                                            invite = ""
                                                        } else {
                                                            val ex = res.exceptionOrNull()
                                                            feedback = when (ex) {
                                                                is RelayHttpError -> getString(R.string.relay_health_fail, "HTTP ${ex.status}")
                                                                else -> getString(senderErrorStringRes(runtime.statusSnapshot().lastErrorCode))
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            enabled = !busy && invite.isNotBlank() && label.isNotBlank() &&
                                                relayUrl.isNotBlank() && supabaseKey.isNotBlank() &&
                                                firebaseApiKey.isNotBlank() && firebaseAppId.isNotBlank() &&
                                                firebaseSenderId.isNotBlank() && firebaseProjectId.isNotBlank(),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(stringResource(R.string.relay_wizard_enroll_btn))
                                        }
                                    }
                                    feedback?.let { msg ->
                                        Text(msg, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }

                            else -> {
                                WizardStepCard(title = stringResource(R.string.relay_wizard_step5_title)) {
                                    Text(stringResource(R.string.relay_wizard_step5_body))
                                    Text(
                                        stringResource(R.string.relay_wizard_paired_count, pairedCount),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Button(
                                        onClick = { startActivity(Intent(this@RelaySetupWizardActivity, RelayPairActivity::class.java)) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(stringResource(R.string.relay_wizard_open_pairing))
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            busy = true
                                            feedback = null
                                            ioExecutor.execute {
                                                val ok = runtime.checkHealthNow()
                                                if (ok && runtime.phase() == SenderPhase.READY) {
                                                    runtime.syncAndFlushNow()
                                                }
                                                val snap = runtime.statusSnapshot()
                                                runOnUiThread {
                                                    busy = false
                                                    pairedCount = runtime.pairedReceivers().size
                                                    feedback = if (ok) getString(R.string.relay_health_ok)
                                                    else getString(R.string.relay_health_fail, snap.lastErrorCode.name)
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(stringResource(R.string.relay_wizard_test_sync))
                                    }
                                    OutlinedButton(
                                        onClick = { startActivity(Intent(this@RelaySetupWizardActivity, RelayForwardingActivity::class.java)) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(stringResource(R.string.relay_wizard_open_forwarding))
                                    }
                                    feedback?.let { msg ->
                                        Text(
                                            msg,
                                            color = if (msg == getString(R.string.relay_health_ok)) MaterialTheme.colorScheme.secondary
                                            else MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (step > 0) {
                                OutlinedButton(
                                    onClick = { feedback = null; step-- },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.relay_back))
                                }
                            }
                            if (step < 4) {
                                val nextEnabled = when (step) {
                                    1 -> rcsConfirmed
                                    else -> true
                                }
                                Button(
                                    onClick = { feedback = null; step++ },
                                    enabled = nextEnabled,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.relay_next))
                                }
                            } else {
                                Button(
                                    onClick = {
                                        settings.setSetupWizardCompleted(true)
                                        finish()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(stringResource(R.string.relay_wizard_finish))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WizardStepCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}
