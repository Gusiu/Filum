package pl.wspa.filum.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface PairedServerDao {

    @Query("SELECT * FROM paired_server WHERE id = :id")
    suspend fun get(id: Long = PairedServerEntity.SINGLETON_ID): PairedServerEntity?

    @Query("SELECT * FROM paired_server WHERE id = :id")
    fun observe(id: Long = PairedServerEntity.SINGLETON_ID): Flow<PairedServerEntity?>

    @Upsert
    suspend fun save(server: PairedServerEntity)

    @Query("DELETE FROM paired_server")
    suspend fun clear()
}

@Dao
interface EndpointDao {

    /**
     * Routes in probing order: the ones that worked most recently first, and among those
     * the fastest. The race checks all of them in parallel anyway (§4.2), but the order
     * decides a tie and reads sensibly in the journal.
     */
    @Query(
        """
        SELECT * FROM endpoint
        ORDER BY (lastOkAt IS NULL), lastOkAt DESC, (lastRttMillis IS NULL), lastRttMillis ASC
        """
    )
    suspend fun all(): List<EndpointEntity>

    @Upsert
    suspend fun upsert(endpoints: List<EndpointEntity>)

    @Query("UPDATE endpoint SET lastOkAt = :at, lastRttMillis = :rtt WHERE host = :host AND port = :port")
    suspend fun markReached(host: String, port: Int, at: Long, rtt: Long)

    @Query("UPDATE endpoint SET lastFailureAt = :at WHERE host = :host AND port = :port")
    suspend fun markFailed(host: String, port: Int, at: Long)

    @Delete
    suspend fun delete(endpoint: EndpointEntity)

    @Query("DELETE FROM endpoint")
    suspend fun clear()
}

@Dao
interface FileEntryDao {

    @Upsert
    suspend fun upsert(entries: List<FileEntryEntity>)

    @Query("SELECT * FROM file_entry WHERE path = :path")
    suspend fun get(path: String): FileEntryEntity?

    /**
     * The next batch to send. Oldest entries first, so that a file which once lost its
     * place in a batch does not wait forever.
     *
     * The three waiting states must be the same in every query below. A state missing from
     * one hides its files: without IN_PROGRESS, a file cut off mid-transfer would wait for
     * the next full scan.
     */
    @Query(
        """
        SELECT * FROM file_entry
        WHERE state IN ('PENDING', 'IN_PROGRESS', 'FAILED_TRANSIENT')
        ORDER BY updatedAt ASC
        LIMIT :limit
        """
    )
    suspend fun nextBatch(limit: Int): List<FileEntryEntity>

    @Query("SELECT COUNT(*) FROM file_entry WHERE state = :state")
    suspend fun countByState(state: FileState): Int

    @Query("SELECT COUNT(*) FROM file_entry WHERE state IN ('PENDING', 'IN_PROGRESS', 'FAILED_TRANSIENT')")
    fun observePending(): Flow<Int>

    @Query("SELECT COALESCE(SUM(size - bytesSent), 0) FROM file_entry WHERE state IN ('PENDING', 'IN_PROGRESS', 'FAILED_TRANSIENT')")
    suspend fun remainingBytes(): Long

    @Query("SELECT COUNT(*) FROM file_entry WHERE state IN ('PENDING', 'IN_PROGRESS', 'FAILED_TRANSIENT')")
    suspend fun countWaiting(): Int

    @Query("UPDATE file_entry SET state = :state, bytesSent = :bytesSent, updatedAt = :at WHERE path = :path")
    suspend fun updateProgress(path: String, state: FileState, bytesSent: Long, at: Long)

    @Query(
        """
        UPDATE file_entry
        SET state = :state, attempts = attempts + 1, lastError = :error, updatedAt = :at
        WHERE path = :path
        """
    )
    suspend fun markFailed(path: String, state: FileState, error: String, at: Long)

    /**
     * Takes what waits at or under a newly excluded [path] - a directory or a single file - out
     * of the queue. The upload sends whatever waits there, scanned this cycle or not.
     *
     * The path is compared with substr, not LIKE: LIKE reads `_` and `%` in a name as wildcards
     * and ignores the case of ASCII letters, so it would also catch paths beside the excluded
     * one. The comparison is the one the scan applies (`ExclusionRules.covers`).
     */
    @Query(
        """
        UPDATE file_entry SET state = 'SKIPPED', updatedAt = :at
        WHERE state IN ('PENDING', 'IN_PROGRESS', 'FAILED_TRANSIENT')
            AND (path = :path OR substr(path, 1, length(:path) + 1) = :path || '/')
        """
    )
    suspend fun skipWaitingUnder(path: String, at: Long): Int

    /**
     * Cleans up successfully finished entries older than the given moment.
     *
     * The queue is not an archive - the history lives in the journal and in the sessions.
     * Without it the table would grow by every one of a hundred thousand files and never shrink.
     */
    @Query("DELETE FROM file_entry WHERE state = 'DONE' AND updatedAt < :before")
    suspend fun pruneCompleted(before: Long): Int

    @Query("DELETE FROM file_entry")
    suspend fun clear()
}

@Dao
interface SyncSessionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun start(session: SyncSessionEntity)

    @Upsert
    suspend fun save(session: SyncSessionEntity)

    @Query("SELECT * FROM sync_session WHERE id = :id")
    suspend fun get(id: String): SyncSessionEntity?

    @Query("SELECT * FROM sync_session ORDER BY startedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 20): Flow<List<SyncSessionEntity>>

    @Query("SELECT * FROM sync_session ORDER BY startedAt DESC LIMIT 1")
    suspend fun latest(): SyncSessionEntity?
}

@Dao
interface ScanStateDao {

    @Query("SELECT * FROM scan_state WHERE volume = :volume")
    suspend fun get(volume: String): ScanStateEntity?

    @Upsert
    suspend fun save(state: ScanStateEntity)

    /**
     * Moves the MediaStore counter on after an incremental scan and leaves the time of the last
     * full scan alone, so a full scan asked for while the cycle ran stays due.
     */
    @Query("UPDATE scan_state SET lastGeneration = :generation WHERE volume = :volume")
    suspend fun recordGeneration(volume: String, generation: Long)

    /**
     * Makes the next cycle walk the whole tree. Files under an exclusion just lifted have not
     * changed, so the MediaStore delta would never list them.
     */
    @Query("UPDATE scan_state SET lastFullScanAt = NULL")
    suspend fun requireFullScan()

    @Query("DELETE FROM scan_state")
    suspend fun clear()
}

@Dao
interface ExclusionDao {

    @Query("SELECT * FROM exclusion ORDER BY pathPrefix")
    fun observeAll(): Flow<List<ExclusionEntity>>

    @Query("SELECT * FROM exclusion WHERE enabled = 1")
    suspend fun active(): List<ExclusionEntity>

    @Upsert
    suspend fun save(exclusion: ExclusionEntity)

    @Delete
    suspend fun delete(exclusion: ExclusionEntity)
}

@Dao
interface BudgetDao {

    @Query("SELECT COALESCE(SUM(secondsUsed), 0) FROM budget_window WHERE hourBucket >= :since")
    suspend fun secondsUsedSince(since: Long): Long

    @Query(
        """
        INSERT INTO budget_window (hourBucket, secondsUsed) VALUES (:bucket, :seconds)
        ON CONFLICT(hourBucket) DO UPDATE SET secondsUsed = secondsUsed + :seconds
        """
    )
    suspend fun add(bucket: Long, seconds: Long)

    @Query("DELETE FROM budget_window WHERE hourBucket < :before")
    suspend fun prune(before: Long)
}

@Dao
interface LogEventDao {

    @Insert
    suspend fun insert(event: LogEventEntity)

    @Query("SELECT * FROM log_event ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = LogEventDao.RETENTION): Flow<List<LogEventEntity>>

    @Query("SELECT * FROM log_event ORDER BY at DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int = LogEventDao.RETENTION): List<LogEventEntity>

    /**
     * The newest event of the given kinds - what the home screen says about the ledger and about
     * files changed in one cycle.
     */
    @Query("SELECT * FROM log_event WHERE code IN (:codes) ORDER BY at DESC, id DESC LIMIT 1")
    fun observeLatestOf(codes: List<String>): Flow<LogEventEntity?>

    /**
     * Trims the journal to the last [RETENTION] events. The log screen shows that many
     * anyway, and across a hundred thousand files an unbounded journal would grow faster
     * than the data itself.
     *
     * A warning that many files changed in one cycle (`mass_change`, written by the sync
     * engine) and the person's acknowledgement of it (`mass_change_seen`) stay whatever their
     * age. The home screen shows the newest warning until it is acknowledged, and one trimmed
     * away unseen would vanish from the screen as well. Both are rare.
     */
    @Query(
        """
        DELETE FROM log_event WHERE code NOT IN ('mass_change', 'mass_change_seen') AND id NOT IN (
            SELECT id FROM log_event ORDER BY at DESC, id DESC LIMIT :keep
        )
        """
    )
    suspend fun trim(keep: Int = RETENTION)

    @Query("DELETE FROM log_event")
    suspend fun clear()

    companion object {
        const val RETENTION = 200
    }
}

/**
 * The heads this phone witnessed. There is no delete: a head the phone stops vouching for
 * would no longer be evidence of anything.
 */
@Dao
interface WitnessedHeadDao {

    @Insert
    suspend fun add(head: WitnessedHeadEntity)

    @Query("SELECT * FROM witnessed_head WHERE serverPin = :serverPin ORDER BY id DESC LIMIT 1")
    suspend fun latest(serverPin: String): WitnessedHeadEntity?

    @Query("SELECT * FROM witnessed_head ORDER BY id DESC LIMIT 1")
    fun observeLatest(): Flow<WitnessedHeadEntity?>
}
