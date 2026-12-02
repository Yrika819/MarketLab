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
import com.yrika819.marketlab.core.virtualledger.LEDGER_POLICY_VERSION
import com.yrika819.marketlab.core.virtualledger.LEDGER_SCHEMA_VERSION
import com.yrika819.marketlab.core.virtualledger.LedgerEntry
import com.yrika819.marketlab.core.virtualledger.LedgerCommitOutcome
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshot
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCodec
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCommitter
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotPolicyValidator
import com.yrika819.marketlab.core.virtualledger.LedgerInputRecord
import com.yrika819.marketlab.core.virtualledger.LedgerInputPayload
import com.yrika819.marketlab.core.virtualledger.LedgerInputResult
import com.yrika819.marketlab.core.virtualledger.LedgerInputCommitState
import com.yrika819.marketlab.core.virtualledger.stableType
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
    val lastInputSequence: Long,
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
    tableName = "ledger_input_journal",
    primaryKeys = ["accountId", "sequence"],
    indices = [Index(value = ["accountId", "inputId"], unique = true)],
)
data class LedgerInputEntity(
    val accountId: String,
    val sequence: Long,
    val inputId: String,
    val inputKind: String,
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

    @Query("UPDATE ledger_checkpoint SET policyVersion = :policyVersion, revision = :newRevision, lastSequence = :lastSequence, lastInputSequence = :lastInputSequence, snapshotJson = :snapshotJson WHERE accountId = :accountId AND revision = :expectedRevision")
    fun updateCheckpointIfRevision(
        accountId: String,
        expectedRevision: Long,
        newRevision: Long,
        policyVersion: String,
        lastSequence: Long,
        lastInputSequence: Long,
        snapshotJson: String,
    ): Int

    @Insert
    fun insertJournal(values: List<LedgerJournalEntity>)

    @Query("SELECT * FROM ledger_input_journal WHERE accountId = :accountId ORDER BY sequence")
    fun inputs(accountId: String): List<LedgerInputEntity>

    @Insert
    fun insertInputs(values: List<LedgerInputEntity>)
}

@Database(
    entities = [LedgerCheckpointEntity::class, LedgerJournalEntity::class, LedgerInputEntity::class],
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
enum class LedgerCommitBoundary {
    BEFORE_TRANSACTION,
    AFTER_INPUT_JOURNAL_WRITE,
    AFTER_FINANCIAL_JOURNAL_WRITE,
    AFTER_CHECKPOINT_WRITE,
    AFTER_TRANSACTION_COMMIT,
}

class RoomLedgerSnapshotCommitter private constructor(
    private val database: VirtualLedgerDatabase,
    private val faultInjector: ((LedgerCommitBoundary) -> Unit)?,
) : LedgerSnapshotCommitter {
    constructor(database: VirtualLedgerDatabase) : this(database, null)

    companion object {
        /** Fault hook is used only by persistence instrumentation; production construction has none. */
        fun withFaultInjector(
            database: VirtualLedgerDatabase,
            injector: (LedgerCommitBoundary) -> Unit,
        ) = RoomLedgerSnapshotCommitter(database, injector)
    }

    private val dao = database.ledgerDao()
    private val entryJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "recordType" }
    private val inputJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "recordType" }

    override fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome {
        LedgerSnapshotPolicyValidator.validate(snapshot)?.let { reason ->
            return LedgerCommitOutcome.NotCommitted(reason)
        }
        if (snapshot.accountId.isBlank()) return LedgerCommitOutcome.NotCommitted("account ID is blank")
        val nextRevision = try {
            Math.addExact(expectedRevision ?: 0L, 1L)
        } catch (_: ArithmeticException) {
            return LedgerCommitOutcome.NotCommitted("account revision is exhausted")
        }
        if (snapshot.commitRevision != nextRevision) {
            return LedgerCommitOutcome.NotCommitted("snapshot revision ${snapshot.commitRevision} does not match expected next revision $nextRevision")
        }
        if (snapshot.inputJournal.lastOrNull()?.sequence != snapshot.commitRevision) {
            return LedgerCommitOutcome.NotCommitted("input sequence and commit revision do not agree")
        }
        if (snapshot.accountConfiguration.accountId != snapshot.accountId ||
            snapshot.accountConfiguration.initialCashJpy.compareTo(snapshot.initialCashJpy) != 0
        ) return LedgerCommitOutcome.CorruptAccount("account configuration disagrees with checkpoint identity or initial balance")
        if (expectedRevision == null &&
            (snapshot.entries.isNotEmpty() || snapshot.orders.isNotEmpty() || snapshot.lots.isNotEmpty() ||
                snapshot.cashBalanceJpy.compareTo(snapshot.initialCashJpy) != 0 || snapshot.halted ||
                snapshot.lastEventCursor != null || snapshot.lastEventAt != null || snapshot.latestVirtualTime != null ||
                snapshot.processedMarketEvents.isNotEmpty() || snapshot.processedEventFingerprints.isNotEmpty() ||
                snapshot.commandFingerprints.isNotEmpty() || snapshot.commandResults.isNotEmpty() ||
                snapshot.seenSessionIds.isNotEmpty() || snapshot.nextAcceptanceOrdinal != 1L || snapshot.nextExecutionGeneration != 1L ||
                snapshot.inputJournal.size != 1 ||
                snapshot.inputJournal.singleOrNull()?.let { it.payload != LedgerInputPayload.AccountCreated(snapshot.accountConfiguration) || it.result != LedgerInputResult.AccountCreated } != false)
        ) return LedgerCommitOutcome.NotCommitted("account creation must contain only initial state")

        val snapshotJson = try {
            LedgerSnapshotCodec.encode(snapshot)
        } catch (failure: Exception) {
            return LedgerCommitOutcome.NotCommitted("snapshot serialization failed: ${failure.message}")
        }
        return try {
            faultInjector?.invoke(LedgerCommitBoundary.BEFORE_TRANSACTION)
            database.runInTransaction {
                val old = dao.checkpoint(snapshot.accountId)
                if (expectedRevision == null) {
                    if (old != null) throw RevisionConflict("account already exists", actual = old.revision)
                    if (dao.journal(snapshot.accountId).isNotEmpty() || dao.inputs(snapshot.accountId).isNotEmpty()) {
                        throw CorruptAccountState("orphan journal rows exist without an account checkpoint")
                    }
                    dao.insertInputs(listOf(inputEntity(snapshot.accountId, snapshot.inputJournal.single())))
                    faultInjector?.invoke(LedgerCommitBoundary.AFTER_INPUT_JOURNAL_WRITE)
                    // Account creation has no financial journal write; boundary C is not applicable.
                    dao.insertCheckpoint(
                        LedgerCheckpointEntity(
                            accountId = snapshot.accountId,
                            schemaVersion = LEDGER_SCHEMA_VERSION,
                            policyVersion = LEDGER_POLICY_VERSION,
                            revision = 1,
                            lastSequence = 0,
                            lastInputSequence = 1,
                            snapshotJson = snapshotJson,
                        ),
                    )
                    faultInjector?.invoke(LedgerCommitBoundary.AFTER_CHECKPOINT_WRITE)
                } else {
                    if (old == null) throw RevisionConflict("account does not exist", actual = null)
                    if (old.schemaVersion != LEDGER_SCHEMA_VERSION || old.policyVersion != LEDGER_POLICY_VERSION) {
                        throw IllegalStateException("existing account uses unsupported schema or policy")
                    }
                    if (old.revision != expectedRevision) throw RevisionConflict("stale account writer", actual = old.revision)
                    val oldSnapshot = LedgerSnapshotCodec.decode(old.snapshotJson)
                    require(oldSnapshot.commitRevision == old.revision) { "checkpoint revision differs from stored snapshot" }
                    require(snapshot.accountConfiguration == oldSnapshot.accountConfiguration) {
                        "immutable account configuration cannot be changed by an update"
                    }
                    val oldEntries = oldSnapshot.entries
                    require(snapshot.entries.size >= oldEntries.size) { "ledger journal cannot shrink" }
                    require(snapshot.entries.take(oldEntries.size) == oldEntries) { "ledger journal prefix changed" }
                    require(old.lastSequence == oldEntries.size.toLong()) { "checkpoint sequence does not match its journal prefix" }
                    val oldInputs = oldSnapshot.inputJournal
                    require(old.lastInputSequence == oldInputs.lastOrNull()?.sequence) { "checkpoint input sequence differs from its journal prefix" }
                    require(snapshot.inputJournal.size > oldInputs.size) { "committed update must append an input record" }
                    require(snapshot.inputJournal.take(oldInputs.size) == oldInputs) { "unified input journal prefix changed" }

                    val persistedEntries = dao.journal(snapshot.accountId)
                    try {
                        if (persistedEntries.size != oldEntries.size || persistedEntries.withIndex().any { (index, row) ->
                                row.sequence != index + 1L || row.schemaVersion != LEDGER_SCHEMA_VERSION || row.policyVersion != LEDGER_POLICY_VERSION ||
                                    entryJson.decodeFromString(LedgerEntry.serializer(), row.payloadJson) != oldEntries[index] ||
                                    row.eventId != oldEntries[index].eventId
                            }
                        ) throw CorruptAccountState("existing financial journal rows disagree with the saved checkpoint")
                    } catch (failure: CorruptAccountState) {
                        throw failure
                    } catch (failure: Exception) {
                        throw CorruptAccountState("existing financial journal rows cannot be decoded: ${failure.message}")
                    }
                    val persistedInputs = dao.inputs(snapshot.accountId)
                    try {
                        if (persistedInputs.size != oldInputs.size || persistedInputs.withIndex().any { (index, row) ->
                                row.sequence != index + 1L || row.schemaVersion != LEDGER_SCHEMA_VERSION || row.policyVersion != LEDGER_POLICY_VERSION ||
                                    row.inputId != oldInputs[index].inputId || row.inputKind != oldInputs[index].payload.stableType() ||
                                    inputJson.decodeFromString(LedgerInputRecord.serializer(), row.payloadJson) != oldInputs[index]
                            }
                        ) throw CorruptAccountState("existing unified input journal rows disagree with the saved checkpoint")
                    } catch (failure: CorruptAccountState) {
                        throw failure
                    } catch (failure: Exception) {
                        throw CorruptAccountState("existing unified input journal rows cannot be decoded: ${failure.message}")
                    }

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
                    val inputSuffix = snapshot.inputJournal.drop(oldInputs.size).map { inputEntity(snapshot.accountId, it) }
                    if (inputSuffix.isNotEmpty()) dao.insertInputs(inputSuffix)
                    faultInjector?.invoke(LedgerCommitBoundary.AFTER_INPUT_JOURNAL_WRITE)
                    if (suffix.isNotEmpty()) dao.insertJournal(suffix)
                    faultInjector?.invoke(LedgerCommitBoundary.AFTER_FINANCIAL_JOURNAL_WRITE)
                    val updates = dao.updateCheckpointIfRevision(
                        accountId = snapshot.accountId,
                        expectedRevision = expectedRevision,
                        newRevision = nextRevision,
                        policyVersion = LEDGER_POLICY_VERSION,
                        lastSequence = snapshot.entries.size.toLong(),
                        lastInputSequence = snapshot.inputJournal.last().sequence,
                        snapshotJson = snapshotJson,
                    )
                    if (updates != 1) throw RevisionConflict("revision compare-and-swap failed", actual = dao.checkpoint(snapshot.accountId)?.revision)
                    faultInjector?.invoke(LedgerCommitBoundary.AFTER_CHECKPOINT_WRITE)
                }
            }
            faultInjector?.invoke(LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT)
            LedgerCommitOutcome.Committed(nextRevision)
        } catch (failure: Exception) {
            resolveCommitOutcome(expectedRevision, nextRevision, snapshot, failure)
        }
    }

    private fun inputEntity(accountId: String, input: LedgerInputRecord) = LedgerInputEntity(
        accountId = accountId,
        sequence = input.sequence,
        inputId = input.inputId,
        inputKind = input.payload.stableType(),
        schemaVersion = LEDGER_SCHEMA_VERSION,
        policyVersion = input.policyVersion,
        payloadJson = inputJson.encodeToString(LedgerInputRecord.serializer(), input),
    )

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
            require(snapshot.inputJournal.lastOrNull()?.sequence == snapshot.commitRevision) { "input sequence and commit revision disagree" }
            require(snapshot.accountConfiguration.accountId == snapshot.accountId)
            require(snapshot.accountConfiguration.initialCashJpy.compareTo(snapshot.initialCashJpy) == 0)
            require(snapshot.inputJournal.firstOrNull()?.payload == LedgerInputPayload.AccountCreated(snapshot.accountConfiguration)) {
                "account-created input does not match immutable account configuration"
            }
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
            require(checkpoint.lastInputSequence == snapshot.inputJournal.size.toLong())
            require(inputRows.size == snapshot.inputJournal.size) { "unified input journal is incomplete" }
            require(snapshot.inputJournal.map { it.inputId }.distinct().size == snapshot.inputJournal.size) { "unified input IDs are duplicated" }
            inputRows.forEachIndexed { index, row ->
                require(row.sequence == index + 1L)
                require(row.schemaVersion == LEDGER_SCHEMA_VERSION && row.policyVersion == LEDGER_POLICY_VERSION)
                val expected = snapshot.inputJournal[index]
                require(expected.sequence == index + 1L)
                require(expected.commitState == LedgerInputCommitState.COMMITTED)
                require(row.inputId == expected.inputId)
                require(row.inputKind == expected.payload.stableType())
                val decoded = inputJson.decodeFromString(LedgerInputRecord.serializer(), row.payloadJson)
                require(decoded == expected) { "input journal row disagrees with checkpoint input sequence ${index + 1}" }
            }
            val eventProjection = snapshot.inputJournal.mapNotNull { record ->
                val payload = record.payload as? LedgerInputPayload.SyntheticMarketEvent ?: return@mapNotNull null
                if (record.result !is LedgerInputResult.MarketEventApplied) return@mapNotNull null
                record.inputId to payload.event
            }.toMap(LinkedHashMap())
            require(eventProjection == snapshot.processedMarketEvents) { "market-event projection disagrees with unified input journal" }
            require(snapshot.processedEventFingerprints.keys == eventProjection.keys) { "event fingerprint index disagrees with unified input journal" }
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
    ): VirtualLedger? {
        val snapshot = load(accountId) ?: return null
        return VirtualLedger.restore(snapshot, this)
    }

    fun restoreLedger(
        accountId: String,
        instrument: VirtualInstrument,
        freshnessPolicy: FreshnessPolicy = FreshnessPolicy(),
    ): VirtualLedger? {
        val snapshot = load(accountId) ?: return null
        return VirtualLedger.restore(snapshot, instrument, freshnessPolicy, this)
    }
}
