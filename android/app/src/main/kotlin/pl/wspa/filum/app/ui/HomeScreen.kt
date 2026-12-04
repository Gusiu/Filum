package pl.wspa.filum.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import pl.wspa.filum.app.work.StopOffer
import pl.wspa.filum.app.work.SyncActivity
import pl.wspa.filum.data.Schedule
import pl.wspa.filum.data.WitnessedHeadEntity
import pl.wspa.filum.protocol.IntegrityPolicy

@Composable
fun HomeScreen(
    state: UiState,
    activity: SyncActivity,
    stopOffer: StopOffer,
    onSyncNow: () -> Unit,
    onStop: () -> Unit,
    onVerify: () -> Unit,
    onMassChangeSeen: () -> Unit,
    onScheduleChange: (Schedule) -> Unit,
    onIntegrityPolicyChange: (IntegrityPolicy) -> Unit,
    onOpenLog: () -> Unit,
    onOpenFolders: () -> Unit,
    onRequestStorageAccess: () -> Unit,
    onUnpair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Filum", style = MaterialTheme.typography.headlineMedium)
        Text(
            "A backup of this phone on your computer. The server never deletes anything.",
            style = MaterialTheme.typography.bodyMedium,
        )

        state.server?.let { server ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(server.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Server key: ${server.serverPin.take(12)}…",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text("Queued: ${state.pendingFiles} files", style = MaterialTheme.typography.bodyMedium)
                    Text(describe(state.lastSession), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        if (!state.hasStorageAccess) {
            // Without full access the scan sees only the media directories, so documents
            // and downloads would never reach the backup (ADR-013).
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("No access to files", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Filum needs access to all storage so the backup can cover documents " +
                            "and downloads too, not only photos.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = onRequestStorageAccess) { Text("Grant access") }
                }
            }
        }

        ScheduleSelector(state.settings.schedule, onScheduleChange)

        val running = activity == SyncActivity.Running

        Button(
            onClick = onSyncNow,
            enabled = !running && state.server != null && state.hasStorageAccess,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (running) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("  Working…")
            } else {
                Text("Sync now")
            }
        }

        // Offered by the cycle itself rather than by WorkManager, which shows a cycle started by
        // hand as running before it begins, when a request to stop would reach nothing.
        if (stopOffer != StopOffer.NONE) {
            val stopping = stopOffer == StopOffer.STOPPING
            OutlinedButton(
                onClick = onStop,
                enabled = !stopping,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (stopping) "Stopping…" else "Stop")
            }
        }

        if (activity is SyncActivity.RetryScheduled) {
            // Without this line a failed cycle is invisible until the journal is opened.
            Text(
                "The last attempt did not reach the server. " +
                    (activity.atMillis?.let { "Next try at ${formatTime(it)}. " } ?: "") +
                    "Details are in the journal.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        state.lastError?.let { error ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Details", style = MaterialTheme.typography.titleSmall)
                    Text(error, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }

        state.massChangeAlarm?.let { MassChangeCard(it, onMassChangeSeen) }

        LedgerWitnessCard(state.witnessedHead, state.ledgerAlarm)

        HorizontalDivider()

        IntegrityPolicySelector(state.settings.integrityPolicy, onIntegrityPolicyChange)

        HorizontalDivider()

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Integrity check", style = MaterialTheme.typography.titleSmall)
            Text(
                "Checks whether the copies on the computer still match the files on the phone. " +
                    "A random sample, started by hand - checking the whole library would mean " +
                    "reading all the storage on both sides.",
                style = MaterialTheme.typography.bodySmall,
            )

            OutlinedButton(onClick = onVerify, enabled = !state.verifying && state.server != null) {
                Text(if (state.verifying) "Checking…" else "Check a sample")
            }

            // The result appears below the button, which on a phone is often below the edge
            // of the screen. Without scrolling it into view the check seems to end silently.
            val result = remember { BringIntoViewRequester() }
            LaunchedEffect(state.verification) {
                if (state.verification != null) result.bringIntoView()
            }

            state.verification?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.bringIntoViewRequester(result),
                )
            }
        }

        HorizontalDivider()

        var confirmingUnpair by remember { mutableStateOf(false) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenFolders) { Text("Folders") }
            OutlinedButton(onClick = onOpenLog) { Text("Journal") }
            TextButton(onClick = { confirmingUnpair = true }) { Text("Unpair") }
        }

        if (confirmingUnpair) {
            UnpairDialog(
                serverLabel = state.server?.label ?: "the server",
                onConfirm = {
                    confirmingUnpair = false
                    onUnpair()
                },
                onDismiss = { confirmingUnpair = false },
            )
        }
    }
}

/**
 * Unpairing deletes the device key from the Keystore, and a key cannot be brought back. A
 * single tap next to "Journal" is too easy to hit by accident for an operation like that.
 */
@Composable
private fun UnpairDialog(serverLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unpair from $serverLabel?") },
        text = {
            Text(
                "The phone deletes its key and forgets this server. The copy on the computer " +
                    "stays as it is, but backing up again needs a new pairing, and the server " +
                    "will treat the phone as a new device with a new directory."
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Unpair") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ScheduleSelector(current: Schedule, onChange: (Schedule) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Schedule", style = MaterialTheme.typography.titleSmall)

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.selectableGroup(),
        ) {
            Schedule.entries.forEach { schedule ->
                FilterChip(
                    selected = schedule == current,
                    onClick = { onChange(schedule) },
                    label = { Text(label(schedule)) },
                )
            }
        }

        Text(
            when (current) {
                Schedule.MANUAL -> "A backup is made only when you press the button."
                Schedule.DAILY, Schedule.WEEKLY ->
                    "The automatic cycle starts while charging and on an unmetered network. " +
                        "It stops by itself before the daily background-work limit runs out."
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * Choosing the change-detection policy (ADR-016).
 *
 * The description says outright what fast mode will miss. Without that, the switch would be
 * a choice between "fast" and "slow", which is not the difference that matters here.
 */
@Composable
private fun IntegrityPolicySelector(current: IntegrityPolicy, onChange: (IntegrityPolicy) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Change detection", style = MaterialTheme.typography.titleSmall)

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.selectableGroup(),
        ) {
            IntegrityPolicy.entries.forEach { policy ->
                FilterChip(
                    selected = policy == current,
                    onClick = { onChange(policy) },
                    label = { Text(label(policy)) },
                )
            }
        }

        Text(
            when (current) {
                IntegrityPolicy.FAST ->
                    "A file counts as changed when its size or modification time changed. " +
                        "The scan does not read file contents, so it is fast - but a substitution " +
                        "that preserved those two values will go unnoticed."

                IntegrityPolicy.THOROUGH ->
                    "Every file is hashed on every scan and compared against the server's " +
                        "record. This detects a substitution that preserved the metadata. " +
                        "It costs reading the whole library every cycle, so it takes longer " +
                        "and uses more battery."
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun label(policy: IntegrityPolicy): String = when (policy) {
    IntegrityPolicy.FAST -> "Fast"
    IntegrityPolicy.THOROUGH -> "Thorough"
}

private fun label(schedule: Schedule): String = when (schedule) {
    Schedule.MANUAL -> "Manual"
    Schedule.DAILY -> "Daily"
    Schedule.WEEKLY -> "Weekly"
}

/**
 * What this phone can vouch for about the server's ledger (protocol §9.5): how much of it it
 * has witnessed, or - loudly - that the ledger no longer matches what it saw.
 */
@Composable
private fun LedgerWitnessCard(head: WitnessedHeadEntity?, alarm: String?) {
    when {
        alarm != null -> Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("The server's ledger has changed", style = MaterialTheme.typography.titleSmall)
                Text(
                    "It no longer matches what this phone witnessed, so the backup's history may " +
                        "have been altered on the computer. Details are in the journal.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        head != null -> Text(
            "Ledger witnessed: ${head.entries} entries, at ${formatTime(head.witnessedAt)}.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * Many files already in the backup changed in one cycle - possibly encryption by ransomware.
 * The card stays until the person says they have seen it: the next cycle, finding nothing new,
 * may well run before they look.
 */
@Composable
private fun MassChangeCard(message: String, onSeen: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Many files changed at once", style = MaterialTheme.typography.titleSmall)
            Text(message, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onSeen) { Text("I have seen this") }
        }
    }
}
