package `in`.relaysms.v2.sender

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import org.fossify.messages.R
import relay.SenderStatusSnapshot

data class SimChoiceUi(
    val subscriptionId: Int,
    val slotNumber: Int,
    val displayName: String
)

class RelayForwardingActivity : ComponentActivity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = RelaySenderRuntime.getInstance(this)

        setContent {
            var status by remember { mutableStateOf(runtime.statusSnapshot()) }
            var settingsSnap by remember { mutableStateOf(runtime.settings().snapshot()) }
            var simChoices by remember { mutableStateOf(loadSimChoices()) }
            var showNoticeDialog by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }

            DisposableEffect(runtime) {
                val listener = {
                    runOnUiThread {
                        status = runtime.statusSnapshot()
                        settingsSnap = runtime.settings().snapshot()
                        simChoices = loadSimChoices()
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
                    topBar = { TopAppBar(title = { Text(stringResource(R.string.relay_forwarding_title)) }) }
                ) { padding ->
                    ForwardingScreenBody(
                        modifier = Modifier
                            .padding(padding)
                            .padding(16.dp),
                        status = status,
                        settingsSnap = settingsSnap,
                        simChoices = simChoices,
                        busy = busy,
                        onToggleForwarding = { target ->
                            if (target && !settingsSnap.allSmsNoticeAccepted) {
                                showNoticeDialog = true
                            } else {
                                runtime.settings().setForwardingEnabled(target)
                                status = runtime.statusSnapshot()
                                settingsSnap = runtime.settings().snapshot()
                                runtime.notifyChanged()
                            }
                        },
                        onSelectSim = { subId ->
                            runtime.settings().setSimScopeSubId(subId)
                            status = runtime.statusSnapshot()
                            settingsSnap = runtime.settings().snapshot()
                            runtime.notifyChanged()
                        },
                        onSyncNow = {
                            busy = true
                            ioExecutor.execute {
                                runtime.syncAndFlushNow()
                                runOnUiThread {
                                    status = runtime.statusSnapshot()
                                    settingsSnap = runtime.settings().snapshot()
                                    busy = false
                                }
                            }
                        },
                        onOpenPairing = { startActivity(Intent(this, RelayPairActivity::class.java)) },
                        onOpenStatus = { startActivity(Intent(this, RelayStatusActivity::class.java)) },
                        onClose = { finish() }
                    )

                    if (showNoticeDialog) {
                        AlertDialog(
                            onDismissRequest = { showNoticeDialog = false },
                            title = { Text(stringResource(R.string.relay_forwarding_notice_title)) },
                            text = { Text(stringResource(R.string.relay_forwarding_notice_body)) },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        showNoticeDialog = false
                                        runtime.settings().setForwardingEnabled(true)
                                        status = runtime.statusSnapshot()
                                        settingsSnap = runtime.settings().snapshot()
                                        runtime.notifyChanged()
                                    }
                                ) {
                                    Text(stringResource(R.string.relay_forwarding_notice_confirm))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showNoticeDialog = false }) {
                                    Text(stringResource(R.string.relay_cancel))
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadSimChoices(): List<SimChoiceUi> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val mgr = getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val list: List<SubscriptionInfo> = try {
            mgr.activeSubscriptionInfoList.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        return list.map { info ->
            SimChoiceUi(
                subscriptionId = info.subscriptionId,
                slotNumber = info.simSlotIndex + 1,
                displayName = info.displayName?.toString()?.takeIf { it.isNotBlank() } ?: "SIM"
            )
        }
    }
}

@Composable
private fun ForwardingScreenBody(
    modifier: Modifier = Modifier,
    status: SenderStatusSnapshot,
    settingsSnap: ForwardingSettingsSnapshot,
    simChoices: List<SimChoiceUi>,
    busy: Boolean,
    onToggleForwarding: (Boolean) -> Unit,
    onSelectSim: (Int?) -> Unit,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenStatus: () -> Unit,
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

        if (status.activeWindowsCount > 0) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.relay_forwarding_banner_active),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = stringResource(R.string.relay_forwarding_toggle_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.relay_forwarding_toggle_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settingsSnap.forwardingEnabled,
                    onCheckedChange = onToggleForwarding
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.relay_sim_scope_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectSim(null) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = settingsSnap.simScopeSubId == null,
                        onClick = { onSelectSim(null) }
                    )
                    Text(stringResource(R.string.relay_sim_all))
                }
                for (sim in simChoices) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectSim(sim.subscriptionId) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settingsSnap.simScopeSubId == sim.subscriptionId,
                            onClick = { onSelectSim(sim.subscriptionId) }
                        )
                        Text(
                            stringResource(
                                R.string.relay_sim_slot_label,
                                sim.slotNumber,
                                sim.displayName,
                                sim.subscriptionId
                            )
                        )
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.relay_status_summary_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stringResource(
                        R.string.relay_pause_reason_fmt,
                        stringResource(pauseReasonStringRes(status.pauseReason))
                    ),
                    fontWeight = FontWeight.Medium
                )
                val formattedLast = if (status.lastForwardedAtMs > 0L) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                        .format(Date(status.lastForwardedAtMs))
                } else {
                    stringResource(R.string.relay_never)
                }
                Text(stringResource(R.string.relay_last_forwarded_fmt, formattedLast))
                Text(stringResource(R.string.relay_active_windows_fmt, status.activeWindowsCount))
                Text(
                    stringResource(
                        R.string.relay_outbox_stats_fmt,
                        status.queuedCount,
                        status.droppedCount,
                        status.permanentFailureCount
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Button(
            onClick = onSyncNow,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.relay_sync_flush_btn))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onOpenPairing,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.relay_menu_pair))
            }
            OutlinedButton(
                onClick = onOpenStatus,
                modifier = Modifier.weight(1f)
            ) {
                Text(stringResource(R.string.relay_menu_status))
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
