package `in`.relaysms.v2.sender

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.concurrent.Executors
import org.fossify.messages.R
import relay.SenderStatusSnapshot

class RelayStatusActivity : ComponentActivity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = RelaySenderRuntime.getInstance(this)
        setContent {
            var status by remember { mutableStateOf(runtime.statusSnapshot()) }
            var settingsSnap by remember { mutableStateOf(runtime.settings().snapshot()) }
            var busy by remember { mutableStateOf(false) }
            var showResetDialog by remember { mutableStateOf(false) }

            DisposableEffect(runtime) {
                val listener = {
                    runOnUiThread {
                        status = runtime.statusSnapshot()
                        settingsSnap = runtime.settings().snapshot()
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
                    topBar = { TopAppBar(title = { Text(stringResource(R.string.relay_status_title)) }) }
                ) { padding ->
                    StatusBody(
                        modifier = Modifier
                            .padding(padding)
                            .padding(16.dp),
                        status = status,
                        hookAttempts = settingsSnap.hookAttemptCount,
                        busy = busy,
                        onSyncAndCheck = {
                            busy = true
                            ioExecutor.execute {
                                runtime.checkHealthNow()
                                runtime.syncAndFlushNow()
                                runOnUiThread {
                                    status = runtime.statusSnapshot()
                                    settingsSnap = runtime.settings().snapshot()
                                    busy = false
                                }
                            }
                        },
                        onOpenWizard = {
                            startActivity(Intent(this, RelaySetupWizardActivity::class.java))
                        },
                        onRequestReset = { showResetDialog = true },
                        onClose = { finish() }
                    )

                    if (showResetDialog) {
                        AlertDialog(
                            onDismissRequest = { showResetDialog = false },
                            title = { Text(stringResource(R.string.relay_status_reset_confirm_title)) },
                            text = { Text(stringResource(R.string.relay_status_reset_confirm_body)) },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        showResetDialog = false
                                        runtime.resetForRePair()
                                        status = runtime.statusSnapshot()
                                        settingsSnap = runtime.settings().snapshot()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Text(stringResource(R.string.relay_status_reset_btn))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showResetDialog = false }) {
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
private fun StatusBody(
    modifier: Modifier = Modifier,
    status: SenderStatusSnapshot,
    hookAttempts: Long,
    busy: Boolean,
    onSyncAndCheck: () -> Unit,
    onOpenWizard: () -> Unit,
    onRequestReset: () -> Unit,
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

        if (status.isRepairRequired || status.isFailed) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.relay_status_key_repair_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        text = stringResource(
                            R.string.relay_status_key_repair_body,
                            stringResource(senderErrorStringRes(status.lastErrorCode))
                        ),
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Button(
                        onClick = onRequestReset,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text(stringResource(R.string.relay_status_reset_btn))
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
                    text = stringResource(R.string.relay_pause_reason_fmt, stringResource(pauseReasonStringRes(status.pauseReason))),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                StatusRow(stringResource(R.string.relay_status_enrolled), yesNo(status.enrolled))
                StatusRow(
                    stringResource(R.string.relay_status_relay_reachable),
                    when (status.relayReachable) {
                        true -> stringResource(R.string.relay_yes)
                        false -> stringResource(R.string.relay_no)
                        null -> stringResource(R.string.relay_unknown)
                    }
                )
                StatusRow(stringResource(R.string.relay_status_credential_valid), yesNo(status.credentialValid))
                StatusRow(stringResource(R.string.relay_status_key_backing), status.keyBacking)
                StatusRow(stringResource(R.string.relay_status_push_token), yesNo(status.pushTokenRegistered))
                StatusRow(stringResource(R.string.relay_status_sms_role), yesNo(status.smsRoleHeld))
                StatusRow(stringResource(R.string.relay_status_auto_time), yesNo(status.automaticTimeEnabled))
                StatusRow(
                    stringResource(R.string.relay_active_windows_fmt, status.activeWindowsCount),
                    "${status.pairedReceiversCount} paired"
                )
                StatusRow(
                    stringResource(R.string.relay_status_hook_stats),
                    "$hookAttempts / ${status.hookFailureCount}"
                )
                Text(
                    text = stringResource(
                        R.string.relay_outbox_stats_fmt,
                        status.queuedCount,
                        status.droppedCount,
                        status.permanentFailureCount
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                StatusRow(
                    stringResource(R.string.relay_status_last_error),
                    stringResource(senderErrorStringRes(status.lastErrorCode))
                )
            }
        }

        Button(
            onClick = onSyncAndCheck,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.relay_sync_flush_btn))
        }
        OutlinedButton(
            onClick = onOpenWizard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.relay_menu_setup_wizard))
        }
        if (status.enrolled && !status.isRepairRequired && !status.isFailed) {
            OutlinedButton(
                onClick = onRequestReset,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.relay_status_reset_btn))
            }
        }
        OutlinedButton(
            onClick = onClose,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.relay_close))
        }
    }
}

@Composable
private fun yesNo(flag: Boolean): String =
    stringResource(if (flag) R.string.relay_yes else R.string.relay_no)

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(text = value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
