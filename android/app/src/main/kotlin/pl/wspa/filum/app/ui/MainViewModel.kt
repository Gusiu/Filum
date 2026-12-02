package pl.wspa.filum.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.wspa.filum.app.AppContainer
import pl.wspa.filum.app.PairingResult
import pl.wspa.filum.app.VerificationResult
import pl.wspa.filum.app.work.SyncActivity
import pl.wspa.filum.app.work.SyncScheduler
import pl.wspa.filum.data.LogEventEntity
import pl.wspa.filum.data.PairedServerEntity
import pl.wspa.filum.data.Schedule
import pl.wspa.filum.protocol.IntegrityPolicy
import pl.wspa.filum.data.ExclusionEntity
import pl.wspa.filum.data.SettingsEntity
import pl.wspa.filum.data.SyncSessionEntity
import pl.wspa.filum.data.WitnessedHeadEntity
import pl.wspa.filum.scan.Environment
import pl.wspa.filum.scan.ExclusionRules
import pl.wspa.filum.sync.JournalLevel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Screen { HOME, PAIRING, LOG, FOLDERS }

/**
 * The journal codes that decide what the home screen says about the ledger. A check that could
 * not be made says nothing either way, so it is left out: a moment without the server must not
 * clear an alarm about a rewritten ledger.
 */
private val LEDGER_EVENTS = listOf("ledger_witnessed", "ledger_rewritten")

/**
 * A warning that many files already in the backup changed in one cycle, and the person's word
 * that they have seen it. The warning is about an event, not a state the next cycle checks
 * again, so it lasts until acknowledged rather than until the next cycle.
 */
private val MASS_CHANGE_EVENTS = listOf("mass_change", "mass_change_seen")

data class UiState(
    val screen: Screen = Screen.HOME,
    val server: PairedServerEntity? = null,
    val settings: SettingsEntity = SettingsEntity(),
    val hasStorageAccess: Boolean = false,
    val pairing: Boolean = false,
    val pendingFiles: Int = 0,
    val lastSession: SyncSessionEntity? = null,
    /** The newest head this phone witnessed of the server's ledger (protocol §9.5). */
    val witnessedHead: WitnessedHeadEntity? = null,
    /** Set while the newest check of the ledger found it rewritten. */
    val ledgerAlarm: String? = null,
    /** Set from a warning that many files changed in one cycle until the person acknowledges it. */
    val massChangeAlarm: String? = null,
    val lastError: String? = null,
    val verifying: Boolean = false,
    val verification: String? = null,
    val folders: List<FolderChoice> = emptyList(),
    val foldersLoading: Boolean = false,
)

class MainViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val log: StateFlow<List<LogEventEntity>> =
        container.database.log().observeRecent()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * What the background sync is doing. The state comes from WorkManager, not from a field
     * in this class: the work outlives the screen, so we ask about it where it actually lives.
     */
    val activity: StateFlow<SyncActivity> =
        SyncScheduler.observeActivity(container.context)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SyncActivity.Idle)

    init {
        refresh()
        followProgress()
    }

    /**
     * Keeps the last session, the queue size and what is known of the server's ledger current
     * while the screen is open.
     *
     * A cycle runs in the background and records all of it in the database. Following those
     * tables updates the screen when the cycle ends, without the screen having to be told.
     */
    private fun followProgress() {
        viewModelScope.launch {
            combine(
                container.database.sessions().observeRecent(limit = 1),
                container.database.files().observePending(),
                container.database.witnessedHeads().observeLatest(),
                container.database.log().observeLatestOf(LEDGER_EVENTS),
                container.database.log().observeLatestOf(MASS_CHANGE_EVENTS),
            ) { sessions, pending, head, ledgerEvent, massChangeEvent ->
                // Every later cycle checks again, so the alarm lasts exactly as long as the
                // newest check keeps finding the ledger rewritten.
                Progress(
                    sessions.firstOrNull(), pending, head,
                    ledgerEvent?.takeIf { it.code == "ledger_rewritten" }?.message,
                    massChangeEvent?.takeIf { it.code == "mass_change" }?.message,
                )
            }
                .collect { progress ->
                    _state.value = _state.value.copy(
                        lastSession = progress.session,
                        pendingFiles = progress.pending,
                        witnessedHead = progress.head,
                        ledgerAlarm = progress.ledgerAlarm,
                        massChangeAlarm = progress.massChangeAlarm,
                    )
                }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            val (server, settings) = withContext(Dispatchers.IO) {
                Snapshot(
                    server = container.database.pairedServers().get(),
                    settings = container.settings(),
                )
            }

            _state.value = _state.value.copy(
                server = server,
                settings = settings,
                hasStorageAccess = Environment.hasFullStorageAccess(),
                screen = if (server == null) Screen.PAIRING else _state.value.screen,
            )
        }
    }

    fun show(screen: Screen) {
        _state.value = _state.value.copy(screen = screen, lastError = null)
    }

    fun pair(code: String, label: String) {
        if (_state.value.pairing) return

        viewModelScope.launch {
            _state.value = _state.value.copy(pairing = true, lastError = null)

            val result = withContext(Dispatchers.IO) { container.pairing.pair(code, label) }

            _state.value = when (result) {
                is PairingResult.Paired -> _state.value.copy(pairing = false, screen = Screen.HOME)
                is PairingResult.Rejected -> _state.value.copy(pairing = false, lastError = result.message)
            }
            refresh()
        }
    }

    /**
     * A manual cycle takes the same road as a nightly one - through WorkManager.
     *
     * A separate "right now" path would mean a second implementation of the same thing, tested
     * incidentally, and a certainty that sooner or later one of them would start behaving
     * differently.
     */
    fun syncNow() {
        viewModelScope.launch { SyncScheduler.runNow(container.context) }
    }

    /**
     * Asks the running cycle to stop. It ends at a point of its choosing, as when the budget runs
     * out: transfers under way finish and the rest waits in the queue for the next cycle.
     */
    fun stopSync() {
        container.cycleStop.request()
    }

    /**
     * Checks a sample of files (§5.5). Only on the user's request: the server hashes its own
     * copies while doing it, so the operation is expensive on both sides.
     */
    fun verify() {
        if (_state.value.verifying) return

        viewModelScope.launch {
            _state.value = _state.value.copy(verifying = true, verification = null)

            val result = withContext(Dispatchers.IO) { container.verification.verifySample() }

            _state.value = _state.value.copy(
                verifying = false,
                verification = when (result) {
                    is VerificationResult.Done -> when {
                        result.corrupted.isNotEmpty() ->
                            "Corrupted copies: ${result.corrupted.size} of ${result.checked}. " +
                                "They will be re-sent at the next full sync."

                        result.missing.isNotEmpty() ->
                            "${result.missing.size} of ${result.checked} files are missing; " +
                                "they will arrive at the next sync."

                        else -> "Checked ${result.checked} files - all matching."
                    }

                    is VerificationResult.Failed -> "The check could not be run: ${result.reason}"
                },
            )
        }
    }

    /**
     * Loads the top-level directories along with the current exclusions.
     *
     * The item count comes from a single `list()` call, not from walking the tree: the screen
     * is to open at once, and nobody needs the exact number of files in Download to make a
     * decision.
     */
    fun openFolders() {
        _state.value = _state.value.copy(screen = Screen.FOLDERS, foldersLoading = true)

        viewModelScope.launch {
            val folders = withContext(Dispatchers.IO) { readFolders() }
            _state.value = _state.value.copy(folders = folders, foldersLoading = false)
        }
    }

    fun setExcluded(path: String, excluded: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val dao = container.database.exclusions()
                if (excluded) dao.save(ExclusionEntity(path)) else dao.delete(ExclusionEntity(path))
            }

            _state.value = _state.value.copy(
                folders = _state.value.folders.map {
                    if (it.path == path) it.copy(excluded = excluded) else it
                },
            )
        }
    }

    private suspend fun readFolders(): List<FolderChoice> {
        val excluded = container.database.exclusions().active().map { it.pathPrefix }.toSet()
        val root = File(Environment.externalStorageRootPath())

        val directories = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            ?: return emptyList()

        return directories.map { directory ->
            FolderChoice(
                path = directory.name,
                excluded = directory.name in excluded,
                fileCount = directory.list()?.size ?: -1,
                suggested = directory.name in ExclusionRules.SUGGESTED_FOR_EXCLUSION,
            )
        }
    }

    fun setIntegrityPolicy(policy: IntegrityPolicy) {
        viewModelScope.launch {
            val updated = _state.value.settings.copy(integrityPolicy = policy)
            withContext(Dispatchers.IO) { container.database.settings().save(updated) }
            _state.value = _state.value.copy(settings = updated)
        }
    }

    /** Records that the person has seen the warning about files changed in one cycle, which clears it. */
    fun acknowledgeMassChange() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                container.journal.record(
                    JournalLevel.INFO, "mass_change_seen",
                    "The warning about files changed in one cycle was acknowledged.",
                )
            }
        }
    }

    fun setSchedule(schedule: Schedule) {
        viewModelScope.launch {
            val updated = _state.value.settings.copy(schedule = schedule)
            withContext(Dispatchers.IO) {
                container.database.settings().save(updated)
                SyncScheduler.apply(container.context, updated)
            }
            _state.value = _state.value.copy(settings = updated)
        }
    }

    fun unpair() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                SyncScheduler.cancelAll(container.context)
                container.pairing.unpair()
            }
            _state.value = UiState(screen = Screen.PAIRING)
            refresh()
        }
    }

    private data class Snapshot(
        val server: PairedServerEntity?,
        val settings: SettingsEntity,
    )

    private data class Progress(
        val session: SyncSessionEntity?,
        val pending: Int,
        val head: WitnessedHeadEntity?,
        val ledgerAlarm: String?,
        val massChangeAlarm: String?,
    )

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel(container) as T
    }
}

fun formatBytes(bytes: Long): String {
    val units = listOf("B", "kB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0

    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }

    return if (unit == 0) "$bytes B" else String.format("%.1f %s", value, units[unit])
}

/** Hours and minutes are enough: WorkManager caps a retry delay at five hours. */
fun formatTime(epochMillis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis))

fun describe(session: SyncSessionEntity?): String = when {
    session == null -> "Not synced yet."
    session.endedAt == null -> "A cycle is in progress…"
    // Most cycles after the first find nothing new; "0 files, 0 B" would read as a fault.
    session.result?.startsWith("completed") == true && session.filesDone == 0 ->
        "Last run: nothing new to send."

    session.result?.startsWith("completed") == true ->
        "Last run: ${session.filesDone} files, ${formatBytes(session.bytesSent)}."

    session.result?.startsWith("interrupted:stopped") == true ->
        "Stopped after ${session.filesDone} files, ${formatBytes(session.bytesSent)}."

    session.result?.startsWith("interrupted") == true ->
        "Interrupted after ${session.filesDone} files, ${formatBytes(session.bytesSent)}."

    else -> "The last attempt did not succeed."
}
