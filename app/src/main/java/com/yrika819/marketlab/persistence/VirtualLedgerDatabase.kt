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

    @androidx.room.Update
    fun updateCheckpoint(value: LedgerCheckpointEntity)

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

/**
 * Commits immutable ledger suffixes and the exact checkpoint in one SQLite transaction. The
 * core publishes its candidate snapshot only after this method returns successfully.
 */
class RoomLedgerSnapshotCommitter(private val database: VirtualLedgerDatabase) : LedgerSnapshotCommitter {
    private val dao = database.ledgerDao()
    private val entryJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "recordType" }
    private val inputJson = Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "eventType" }

    @Synchronized
    override fun commit(snapshot: LedgerSnapshot) {
        require(snapshot.accountId.isNotBlank())
        database.runInTransaction {
            val old = dao.checkpoint(snapshot.accountId)
            val oldSnapshot = old?.let {
                require(it.schemaVersion == LEDGER_SCHEMA_VERSION) { "unsupported ledger schema version" }
                require(it.policyVersion == LEDGER_POLICY_VERSION) { "unsupported ledger policy version" }
                LedgerSnapshotCodec.decode(it.snapshotJson)
            }
            val oldEntries = oldSnapshot?.entries.orEmpty()
            require(snapshot.entries.size >= oldEntries.size) { "ledger journal cannot shrink" }
            require(snapshot.entries.take(oldEntries.size) == oldEntries) { "ledger journal prefix changed" }
            require(old?.lastSequence == null || old.lastSequence == oldEntries.size.toLong()) {
                "checkpoint sequence does not match its journal prefix"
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
            val oldEvents = oldSnapshot?.processedMarketEvents.orEmpty()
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
            val checkpoint = LedgerCheckpointEntity(
                accountId = snapshot.accountId,
                schemaVersion = LEDGER_SCHEMA_VERSION,
                policyVersion = LEDGER_POLICY_VERSION,
                lastSequence = snapshot.entries.size.toLong(),
                snapshotJson = LedgerSnapshotCodec.encode(snapshot),
            )
            if (old == null) dao.insertCheckpoint(checkpoint) else dao.updateCheckpoint(checkpoint)
        }
    }

    /** Loads only when journal rows and snapshot projection agree exactly. */
    fun load(accountId: String): LedgerSnapshot? = database.runInTransaction(Callable {
        val checkpoint = dao.checkpoint(accountId) ?: return@Callable null
        require(checkpoint.schemaVersion == LEDGER_SCHEMA_VERSION) { "unsupported ledger schema version" }
        require(checkpoint.policyVersion == LEDGER_POLICY_VERSION) { "unsupported ledger policy version" }
        val snapshot = LedgerSnapshotCodec.decode(checkpoint.snapshotJson)
        require(snapshot.accountId == accountId)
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
