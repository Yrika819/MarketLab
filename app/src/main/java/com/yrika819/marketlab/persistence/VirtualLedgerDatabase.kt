package com.yrika819.marketlab.persistence

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import com.yrika819.marketlab.core.virtualledger.LEDGER_POLICY_VERSION
import com.yrika819.marketlab.core.virtualledger.LEDGER_SCHEMA_VERSION
import com.yrika819.marketlab.core.virtualledger.LedgerEntry
import com.yrika819.marketlab.core.virtualledger.LedgerCommitOutcome
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshot
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCodec
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCommitter
import com.yrika819.marketlab.core.marketdata.FreshnessPolicy
import com.yrika819.marketlab.core.virtualledger.VirtualInstrument
import com.yrika819.marketlab.core.virtualledger.VirtualLedger
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.Callable

@Entity(tableName = "ledger_checkpoint")
data class LedgerCheckpointEntity(
    @PrimaryKey val accountId: String,
    val schemaVersion: Int,
    val policyVersion: String,
    val revision: Long,
    val lastSequence: Long,
    val snapshotJson: String,
)

@Entity(
    tableName = "ledger_journal",
    primaryKeys = ["accountId", "sequence"],
    indices = [Index(value = ["accountId", "eventId"], unique = true)],
)
data class LedgerJournalEntity(
    val accountId: String,
    val sequence: Long,
    val eventId: String,
    val schemaVersion: Int,
    val policyVersion: String,
    val payloadJson: String,
)

@Entity(
    tableName = "synthetic_input_journal",
    primaryKeys = ["accountId", "sequence"],
    indices = [Index(value = ["accountId", "eventId"], unique = true)],
)
data class SyntheticInputEntity(
    val accountId: String,
    val sequence: Long,
    val eventId: String,
    val schemaVersion: Int,
    val policyVersion: String,
    val payloadJson: String,
)

@Dao
interface VirtualLedgerDao {
    @Query("SELECT * FROM ledger_checkpoint WHERE accountId = :accountId")
    fun checkpoint(accountId: String): LedgerCheckpointEntity?

    @Query("SELECT * FROM ledger_journal WHERE accountId = :accountId ORDER BY sequence")
    fun journal(accountId: String): List<LedgerJournalEntity>

    @Insert
    fun insertCheckpoint(value: LedgerCheckpointEntity)

    @Query("UPDATE ledger_checkpoint SET policyVersion = :policyVersion, revision = :newRevision, lastSequence = :lastSequence, snapshotJson = :snapshotJson WHERE accountId = :accountId AND revision = :expectedRevision")
    fun updateCheckpointIfRevision(
        accountId: String,
        expectedRevision: Long,
        newRevision: Long,
        policyVersion: String,
        lastSequence: Long,
        snapshotJson: String,
    ): Int

    @Insert
    fun insertJournal(values: List<LedgerJournalEntity>)

    @Query("SELECT * FROM synthetic_input_journal WHERE accountId = :accountId ORDER BY sequence")
    fun inputs(accountId: String): List<SyntheticInputEntity>

    @Insert
    fun insertInputs(values: List<SyntheticInputEntity>)
}

@Database(
    entities = [LedgerCheckpointEntity::class, LedgerJournalEntity::class, SyntheticInputEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class VirtualLedgerDatabase : RoomDatabase() {
    abstract fun ledgerDao(): VirtualLedgerDao

    companion object {
        /** Example explicit migration slot; later versions must add and test concrete migrations. */
        val MIGRATIONS: Array<Migration> = emptyArray()
    }
}

sealed interface LedgerAccountLoadResult {
    data object NotFound : LedgerAccountLoadResult
    data class Loaded(val snapshot: LedgerSnapshot) : LedgerAccountLoadResult
    data class Corrupt(val reason: String) : LedgerAccountLoadResult
    data class Unavailable(val reason: String) : LedgerAccountLoadResult
}

class LedgerAccountCorruptionException(message: String) : IllegalStateException(message)
class LedgerAccountUnavailableException(message: String) : IllegalStateException(message)

/**
 * Commits immutable ledger suffixes and the exact checkpoint in one SQLite transaction. The
 * core publishes its candidate snapshot only after this method returns successfully.
 */
class RoomLedgerSnapshotCommitter(private val database: VirtualLedgerDatabase) : LedgerSnapshotCommitter {
    private val dao = database.ledgerDao()
    private val entryJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "recordType" }
    private val inputJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "eventType" }

    override fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome {
        if (snapshot.accountId.isBlank()) return LedgerCommitOutcome.NotCommitted("account ID is blank")
        val nextRevision = try {
            Math.addExact(expectedRevision ?: 0L, 1L)
        } catch (_: ArithmeticException) {
            return LedgerCommitOutcome.NotCommitted("account revision is exhausted")
        }
        if (snapshot.commitRevision != nextRevision) {
            return LedgerCommitOutcome.NotCommitted("snapshot revision ${snapshot.commitRevision} does not match expected next revision $nextRevision")
        }
        if (expectedRevision == null &&
            (snapshot.entries.isNotEmpty() || snapshot.orders.isNotEmpty() || snapshot.lots.isNotEmpty() ||
                snapshot.cashBalanceJpy.compareTo(snapshot.initialCashJpy) != 0 || snapshot.halted ||
                snapshot.lastEventCursor != null || snapshot.lastEventAt != null || snapshot.latestVirtualTime != null ||
                snapshot.processedMarketEvents.isNotEmpty() || snapshot.processedEventFingerprints.isNotEmpty() ||
                snapshot.commandFingerprints.isNotEmpty() || snapshot.commandResults.isNotEmpty() ||
                snapshot.seenSessionIds.isNotEmpty() || snapshot.nextAcceptanceOrdinal != 1L || snapshot.nextExecutionGeneration != 1L)
        ) return LedgerCommitOutcome.NotCommitted("account creation must contain only initial state")

        val snapshotJson = try {
            LedgerSnapshotCodec.encode(snapshot)
        } catch (failure: Exception) {
            return LedgerCommitOutcome.NotCommitted("snapshot serialization failed: ${failure.message}")
        }
        return try {
            database.runInTransaction {
                val old = dao.checkpoint(snapshot.accountId)
                if (expectedRevision == null) {
                    if (old != null) throw RevisionConflict("account already exists", actual = old.revision)
                    if (dao.journal(snapshot.accountId).isNotEmpty() || dao.inputs(snapshot.accountId).isNotEmpty()) {
                        throw CorruptAccountState("orphan journal rows exist without an account checkpoint")
                    }
                    dao.insertCheckpoint(
                        LedgerCheckpointEntity(
                            accountId = snapshot.accountId,
                            schemaVersion = LEDGER_SCHEMA_VERSION,
                            policyVersion = LEDGER_POLICY_VERSION,
                            revision = 1,
                            lastSequence = 0,
                            snapshotJson = snapshotJson,
                        ),
                    )
                } else {
                    if (old == null) throw RevisionConflict("account does not exist", actual = null)
                    if (old.schemaVersion != LEDGER_SCHEMA_VERSION || old.policyVersion != LEDGER_POLICY_VERSION) {
                        throw IllegalStateException("existing account uses unsupported schema or policy")
                    }
                    if (old.revision != expectedRevision) throw RevisionConflict("stale account writer", actual = old.revision)
                    val oldSnapshot = LedgerSnapshotCodec.decode(old.snapshotJson)
                    require(oldSnapshot.commitRevision == old.revision) { "checkpoint revision differs from stored snapshot" }
                    val oldEntries = oldSnapshot.entries
                    require(snapshot.entries.size >= oldEntries.size) { "ledger journal cannot shrink" }
                    require(snapshot.entries.take(oldEntries.size) == oldEntries) { "ledger journal prefix changed" }
                    require(old.lastSequence == oldEntries.size.toLong()) { "checkpoint sequence does not match its journal prefix" }

                    val suffix = snapshot.entries.drop(oldEntries.size).mapIndexed { index, entry ->
                        LedgerJournalEntity(
                            accountId = snapshot.accountId,
                            sequence = oldEntries.size.toLong() + index + 1,
                            eventId = entry.eventId,
                            schemaVersion = LEDGER_SCHEMA_VERSION,
                            policyVersion = LEDGER_POLICY_VERSION,
                            payloadJson = entryJson.encodeToString(LedgerEntry.serializer(), entry),
                        )
                    }
                    val oldEvents = oldSnapshot.processedMarketEvents
                    val orderedEvents = snapshot.processedMarketEvents.entries.toList()
                    val oldOrderedEvents = oldEvents.entries.toList()
                    require(orderedEvents.size >= oldOrderedEvents.size) { "synthetic input journal cannot shrink" }
                    require(orderedEvents.take(oldOrderedEvents.size) == oldOrderedEvents) { "synthetic input journal prefix changed" }
                    val inputSuffix = orderedEvents.drop(oldOrderedEvents.size).mapIndexed { index, (eventId, event) ->
                        SyntheticInputEntity(
                            accountId = snapshot.accountId,
                            sequence = oldOrderedEvents.size.toLong() + index + 1,
                            eventId = eventId,
                            schemaVersion = LEDGER_SCHEMA_VERSION,
                            policyVersion = LEDGER_POLICY_VERSION,
                            payloadJson = inputJson.encodeToString(MarketDataEvent.serializer(), event),
                        )
                    }
                    if (suffix.isNotEmpty()) dao.insertJournal(suffix)
                    if (inputSuffix.isNotEmpty()) dao.insertInputs(inputSuffix)
                    val updates = dao.updateCheckpointIfRevision(
                        accountId = snapshot.accountId,
                        expectedRevision = expectedRevision,
                        newRevision = nextRevision,
                        policyVersion = LEDGER_POLICY_VERSION,
                        lastSequence = snapshot.entries.size.toLong(),
                        snapshotJson = snapshotJson,
                    )
                    if (updates != 1) throw RevisionConflict("revision compare-and-swap failed", actual = dao.checkpoint(snapshot.accountId)?.revision)
                }
            }
            LedgerCommitOutcome.Committed(nextRevision)
        } catch (failure: Exception) {
            resolveCommitOutcome(expectedRevision, nextRevision, snapshot, failure)
        }
    }

    private fun resolveCommitOutcome(
        expectedRevision: Long?,
        nextRevision: Long,
        attempted: LedgerSnapshot,
        failure: Exception,
    ): LedgerCommitOutcome {
        if (failure is CorruptAccountState) return LedgerCommitOutcome.CorruptAccount(failure.message ?: "orphan account data")
        if (failure is RevisionConflict) return LedgerCommitOutcome.Conflict(expectedRevision, failure.actual)
        val current = try {
            database.runInTransaction(Callable { dao.checkpoint(attempted.accountId) })
        } catch (probeFailure: Exception) {
            return LedgerCommitOutcome.OutcomeUnknown("commit failed (${failure.message}); revision probe failed (${probeFailure.message})")
        }
        if (expectedRevision == null) {
            if (current == null) return LedgerCommitOutcome.NotCommitted(failure.message ?: "account creation transaction failed")
            if (current.revision == nextRevision) {
                val committedSnapshot = try { LedgerSnapshotCodec.decode(current.snapshotJson) } catch (_: Exception) { null }
                if (committedSnapshot == attempted) return LedgerCommitOutcome.Committed(nextRevision)
            }
            return LedgerCommitOutcome.Conflict(null, current.revision)
        }
        if (current?.revision == nextRevision) {
            val committedSnapshot = try { LedgerSnapshotCodec.decode(current.snapshotJson) } catch (failure: Exception) {
                return LedgerCommitOutcome.OutcomeUnknown("revision advanced but committed snapshot cannot be decoded: ${failure.message}")
            }
            return if (committedSnapshot == attempted) LedgerCommitOutcome.Committed(nextRevision)
            else LedgerCommitOutcome.Conflict(expectedRevision, current.revision)
        }
        if (current?.revision == expectedRevision) return LedgerCommitOutcome.NotCommitted(failure.message ?: "database transaction failed before commit")
        return LedgerCommitOutcome.Conflict(expectedRevision, current?.revision)
    }

    private class RevisionConflict(message: String, val actual: Long?) : IllegalStateException(message)
    private class CorruptAccountState(message: String) : IllegalStateException(message)

    /** Missing accounts, corrupt state, and transient database failures have distinct results. */
    fun loadResult(accountId: String): LedgerAccountLoadResult = try {
        val loaded = database.runInTransaction(Callable {
            val checkpoint = dao.checkpoint(accountId) ?: run {
                require(dao.journal(accountId).isEmpty() && dao.inputs(accountId).isEmpty()) {
                    "account checkpoint is missing while persisted journal records remain"
                }
                return@Callable null
            }
            require(checkpoint.schemaVersion == LEDGER_SCHEMA_VERSION) { "unsupported ledger schema version ${checkpoint.schemaVersion}" }
            require(checkpoint.policyVersion == LEDGER_POLICY_VERSION) { "unsupported ledger policy version ${checkpoint.policyVersion}" }
            require(checkpoint.revision > 0) { "checkpoint revision must be positive" }
            val snapshot = LedgerSnapshotCodec.decode(checkpoint.snapshotJson)
            require(snapshot.accountId == accountId)
            require(snapshot.commitRevision == checkpoint.revision) { "checkpoint and snapshot revisions disagree" }
            val rows = dao.journal(accountId)
            require(checkpoint.lastSequence == snapshot.entries.size.toLong())
            require(rows.size.toLong() == checkpoint.lastSequence) { "journal sequence is incomplete" }
            val entries = rows.mapIndexed { index, row ->
                require(row.sequence == index + 1L)
                require(row.schemaVersion == LEDGER_SCHEMA_VERSION && row.policyVersion == LEDGER_POLICY_VERSION)
                val entry = entryJson.decodeFromString(LedgerEntry.serializer(), row.payloadJson)
                require(entry.eventId == row.eventId)
                entry
            }
            require(entries == snapshot.entries) { "checkpoint snapshot disagrees with append-only journal" }
            val inputRows = dao.inputs(accountId)
            val eventRows = snapshot.processedMarketEvents.entries.toList()
            require(inputRows.size == eventRows.size) { "synthetic input journal is incomplete" }
            inputRows.forEachIndexed { index, row ->
                require(row.sequence == index + 1L)
                require(row.schemaVersion == LEDGER_SCHEMA_VERSION && row.policyVersion == LEDGER_POLICY_VERSION)
                val (expectedId, expectedEvent) = eventRows[index]
                require(row.eventId == expectedId)
                require(inputJson.decodeFromString(MarketDataEvent.serializer(), row.payloadJson) == expectedEvent)
            }
            snapshot
        })
        if (loaded == null) LedgerAccountLoadResult.NotFound else LedgerAccountLoadResult.Loaded(loaded)
    } catch (failure: IllegalArgumentException) {
        LedgerAccountLoadResult.Corrupt(failure.message ?: "persisted account failed validation")
    } catch (failure: Exception) {
        LedgerAccountLoadResult.Unavailable(failure.message ?: failure::class.java.simpleName)
    }

    /** Nullable compatibility helper: corruption remains an exception, never an empty account. */
    fun load(accountId: String): LedgerSnapshot? = when (val result = loadResult(accountId)) {
        LedgerAccountLoadResult.NotFound -> null
        is LedgerAccountLoadResult.Loaded -> result.snapshot
        is LedgerAccountLoadResult.Corrupt -> throw LedgerAccountCorruptionException(result.reason)
        is LedgerAccountLoadResult.Unavailable -> throw LedgerAccountUnavailableException(result.reason)
    }

    /** Load, row-check and independently audit before exposing a restored ledger instance. */
    fun restoreLedger(
        accountId: String,
        instrument: VirtualInstrument,
        freshnessPolicy: FreshnessPolicy = FreshnessPolicy(),
    ): VirtualLedger? {
        val snapshot = load(accountId) ?: return null
        return VirtualLedger.restore(snapshot, instrument, freshnessPolicy, this)
    }
}
