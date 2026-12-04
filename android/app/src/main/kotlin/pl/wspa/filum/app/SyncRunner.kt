package pl.wspa.filum.app

import android.util.Log
import pl.wspa.filum.crypto.DeviceIdentity
import pl.wspa.filum.crypto.FilumTls
import pl.wspa.filum.crypto.KeyPin
import pl.wspa.filum.data.PairedServerEntity
import pl.wspa.filum.data.ScanStateEntity
import pl.wspa.filum.data.SettingsEntity
import pl.wspa.filum.data.SyncSessionEntity
import pl.wspa.filum.net.EndpointKind
import pl.wspa.filum.net.EndpointRacer
import pl.wspa.filum.net.FilumApiClient
import pl.wspa.filum.net.FilumHttpClients
import pl.wspa.filum.net.MdnsDiscovery
import pl.wspa.filum.net.RaceOutcome
import pl.wspa.filum.net.ServerEndpoint
import pl.wspa.filum.protocol.ManifestRequest
import pl.wspa.filum.scan.ExclusionRules
import pl.wspa.filum.scan.FilesystemScanner
import pl.wspa.filum.scan.MediaStoreScanner
import pl.wspa.filum.scan.ScannedFile
import pl.wspa.filum.sync.Deadline
import pl.wspa.filum.sync.JournalLevel
import pl.wspa.filum.sync.SyncConfig
import pl.wspa.filum.sync.SyncEngine
import pl.wspa.filum.sync.SyncOutcome
import java.io.File
import java.util.UUID

sealed interface CycleResult {
    data class Done(val outcome: SyncOutcome, val endpoint: ServerEndpoint) : CycleResult
    data class NotPaired(val message: String = "The application is not paired with a server.") : CycleResult
    data class NoRoute(val failures: List<String>) : CycleResult
}

/**
 * One full cycle: find the server, scan, agree the manifest, upload.
 *
 * The order matters. The route is chosen **before** the scan, because a scan with nobody
 * to receive is wasted battery; and the ping response refreshes the route set on the way (§4.4).
 */
class SyncRunner(private val container: AppContainer) {

    /**
     * What a measurement replaces in one cycle - used by the qa build's bench only. Everything
     * else, from the route race to the queue and the HTTP client, stays the code the phone
     * runs for a real backup, which is what makes the numbers worth reporting.
     */
    data class Override(
        /** The directory to scan instead of the shared storage. */
        val root: File,
        val parallelTransfers: Int,
    )

    suspend fun runOnce(
        mode: String = ManifestRequest.MODE_DELTA,
        deadline: Deadline = Deadline { false },
        override: Override? = null,
    ): CycleResult {
        val server = container.database.pairedServers().get()
            ?: return CycleResult.NotPaired()

        val identity = DeviceIdentity.loadOrCreate(server.keyAlias)
        val clients = FilumHttpClients(
            tls = FilumTls.bundle(server.serverPin, identity),
            binder = container.networkBinder,
        )
        val racer = EndpointRacer(
            probe = { endpoint -> FilumApiClient(clients.forProbe(endpoint)).ping(endpoint) }
        )

        // Stored routes first - in the vast majority of cycles one of them answers and
        // there is no reason to pay for discovery.
        var race = racer.fastest(clients.routesFor(loadCandidates(server)))

        if (race !is RaceOutcome.Reached) {
            if (race is RaceOutcome.AllFailed) {
                Log.i(TAG, "Stored routes failed, trying discovery: ${race.reasons().joinToString("; ")}")
            }

            // No stored route worked. This is the one situation in which the route set's
            // self-update (§4.4) has nothing to bootstrap from: the phone was away from home
            // across a router change and has no overlay network.
            val discovered = MdnsDiscovery(container.context).findByPin(server.serverPin)

            if (discovered.isNotEmpty()) {
                journalDiscovery(discovered)
                race = racer.fastest(clients.routesFor(discovered))
            }
        }

        val reached = when (race) {
            is RaceOutcome.Reached -> race
            is RaceOutcome.AllFailed -> return noRoute(race.reasons())
            RaceOutcome.NoCandidates -> return noRoute(listOf("No stored routes."))
        }

        rememberRoutes(reached)

        val journal = RoomJournal(container.database.log())
        journal.record(
            JournalLevel.INFO, "route_selected",
            "Connected over ${reached.endpoint} in ${reached.elapsedMillis} ms.",
        )

        // Default settings until the user changes anything - the first cycle after
        // installation has no row in the database yet.
        val settings = container.database.settings().get() ?: SettingsEntity()

        val sessionId = UUID.randomUUID().toString()
        container.database.sessions().start(
            SyncSessionEntity(sessionId, mode, startedAt = System.currentTimeMillis())
        )

        val api = FilumApiClient(clients.forEndpoint(reached.endpoint))
        val engine = SyncEngine(
            transport = ApiSyncTransport(api, reached.endpoint),
            queue = container.queue,
            journal = journal,
            // The limits come from the ping response; the client assumes none of its own (§5.1).
            // The integrity policy is the exception - that is the device user's decision, not
            // the server's, because it is their time and battery that pay for it.
            config = SyncConfig(
                manifestBatch = reached.ping.limits.manifestBatch,
                smallFileThreshold = reached.ping.limits.smallFileThreshold.toLong(),
                bundleMaxBytes = reached.ping.limits.bundleMaxBytes.toLong(),
                bundleMaxCount = reached.ping.limits.bundleMaxCount,
                integrityPolicy = settings.integrityPolicy,
                parallelTransfers = override?.parallelTransfers ?: SyncConfig().parallelTransfers,
            ),
        )

        // A measurement walks its own directory and leaves the scan state of the shared
        // storage alone, so the next real cycle neither skips nor repeats anything.
        val scan = if (override != null) {
            Scan(FilesystemScanner(override.root).walk(), usedDelta = false, state = null)
        } else {
            collectFiles(mode)
        }
        val outcome = engine.run(
            sessionId, if (scan.usedDelta) mode else ManifestRequest.MODE_FULL, scan.files, deadline,
            onManifestAgreed = { scan.state?.let { recordScan(it, scan.usedDelta, scan.excluded) } },
        )

        finishSession(sessionId, outcome, scan.usedDelta)

        // The ledger is held up to the head this phone witnessed last (§9.5) - after a cycle
        // that completed. One cut short by the network would only add a failed check to the
        // journal, and one cut short by the budget has no time left for it; neither loses
        // anything, because the next check covers every line since the last head.
        if (outcome is SyncOutcome.Completed) {
            LedgerWitnessing(container.database.witnessedHeads(), journal).witness(
                read = { from -> api.ledger(reached.endpoint, from) },
                serverPin = server.serverPin,
                devicePin = KeyPin.of(identity.certificate),
                deadline = deadline,
            )
        }

        return CycleResult.Done(outcome, reached.endpoint)
    }

    /**
     * Records why the cycle found no server. From the outside a server that is switched off,
     * a firewall dropping the port and a VPN swallowing local traffic all look alike; only
     * the per-route reasons tell them apart, and only the phone sees them.
     */
    private suspend fun noRoute(reasons: List<String>): CycleResult.NoRoute {
        val message = "No route to the server answered: ${reasons.joinToString("; ")}"
        Log.w(TAG, message)
        RoomJournal(container.database.log()).record(JournalLevel.WARN, "no_route", message)
        return CycleResult.NoRoute(reasons)
    }

    private suspend fun journalDiscovery(discovered: List<ServerEndpoint>) {
        RoomJournal(container.database.log()).record(
            JournalLevel.INFO, "mdns_found",
            "Found the server on the local network: ${discovered.joinToString { it.toString() }}",
        )

        // Stored immediately: on the next cycle the route is already among the
        // candidates and discovery will not be needed.
        val dao = container.database.endpoints()
        dao.upsert(RouteBook.merge(dao.all(), discovered))
    }

    // --- routes ---

    private suspend fun loadCandidates(server: PairedServerEntity): List<ServerEndpoint> {
        val stored = container.database.endpoints().all().mapNotNull { entity ->
            val kind = runCatching { EndpointKind.valueOf(entity.kind) }.getOrDefault(EndpointKind.MANUAL)
            ServerEndpoint(entity.host, entity.port, kind)
        }

        Log.d(TAG, "Route candidates: ${stored.size} (server ${server.label})")
        return stored
    }

    /**
     * Stores the winning route and adds the addresses the server reported about itself.
     *
     * This is the mechanism from §4.4: one successful connection by any road refreshes all the
     * others, so changing the home router needs no user interaction at all.
     */
    private suspend fun rememberRoutes(reached: RaceOutcome.Reached) {
        val dao = container.database.endpoints()

        val advertised = reached.ping.endpoints.mapNotNull { raw ->
            ServerEndpoint.parse(raw, EndpointKind.MANUAL)?.classified()
        }

        if (advertised.isNotEmpty()) {
            dao.upsert(RouteBook.merge(dao.all(), advertised))
        }

        // After the merge, which would otherwise be the last word on the winner's row.
        dao.markReached(
            reached.endpoint.host, reached.endpoint.port,
            at = System.currentTimeMillis(), rtt = reached.elapsedMillis,
        )
    }

    // --- scan ---

    /**
     * The files of one cycle, whether the fast path could be used, the scan state to record
     * once the manifest is agreed - none for a measurement, which leaves the scan state alone -
     * and the person's exclusions the scan applied.
     */
    private class Scan(
        val files: Sequence<ScannedFile>,
        val usedDelta: Boolean,
        val state: ScanStateEntity?,
        val excluded: List<String> = emptyList(),
    )

    private suspend fun collectFiles(mode: String): Scan {
        val excluded = container.database.exclusions().active().map { it.pathPrefix }

        // The upload sends whatever waits in the queue, scanned this cycle or not. Excluding
        // something takes its files out of the queue at once, but a cycle running at that
        // moment may queue some of them again; they are set aside here.
        val now = System.currentTimeMillis()
        excluded.forEach { container.database.files().skipWaitingUnder(it, now) }

        val exclusions = ExclusionRules(userPrefixes = excluded)
        val scanState = container.database.scanState().get(VOLUME)

        if (mode == ManifestRequest.MODE_DELTA && scanState != null && scanState.lastFullScanAt != null) {
            val media = MediaStoreScanner(container.context, exclusions)
            // Read before the query: a file changed after it is then listed again next time.
            // Read after, the counter could pass a change the query did not see, and the delta
            // would never list that file.
            val generation = media.generationToRemember()
            val changed = media.changedSince(scanState.lastGeneration)

            if (changed != null) {
                return Scan(
                    changed.asSequence(), usedDelta = true,
                    state = scanState.copy(lastGeneration = generation),
                    excluded = excluded,
                )
            }
            // null means the counter went backwards, i.e. the MediaStore index was rebuilt -
            // the delta would be partial, so we drop to a full tree walk.
        }

        val root = File(pl.wspa.filum.scan.Environment.externalStorageRootPath())
        val generation = runCatching { MediaStoreScanner(container.context).generationToRemember() }.getOrDefault(0)

        return Scan(
            FilesystemScanner(root, exclusions).walk(), usedDelta = false,
            state = ScanStateEntity(VOLUME, generation, lastFullScanAt = System.currentTimeMillis()),
            excluded = excluded,
        )
    }

    /**
     * Records the scan as done. An incremental scan moves only the counter on: saving the whole
     * state it read at the start would undo a full scan that lifting an exclusion asked for
     * meanwhile. An exclusion lifted while this cycle ran left its files out of the scan, so
     * then the next cycle has to walk the whole tree after all. The check comes after the save,
     * and lifting an exclusion deletes it before asking for a full scan, so a full scan stays
     * due whichever way the two interleave.
     */
    private suspend fun recordScan(state: ScanStateEntity, usedDelta: Boolean, excluded: List<String>) {
        val database = container.database
        if (usedDelta) {
            database.scanState().recordGeneration(state.volume, state.lastGeneration)
        } else {
            database.scanState().save(state)
        }

        val stillExcluded = database.exclusions().active().map { it.pathPrefix }
        if (!stillExcluded.containsAll(excluded)) database.scanState().requireFullScan()
    }

    private suspend fun finishSession(sessionId: String, outcome: SyncOutcome, usedDelta: Boolean) {
        val session = container.database.sessions().get(sessionId) ?: return

        container.database.sessions().save(
            SessionRecords.finished(session, outcome, usedDelta, endedAt = System.currentTimeMillis())
        )
    }

    private companion object {
        const val TAG = "FilumSync"
        const val VOLUME = "external_primary"
    }
}
