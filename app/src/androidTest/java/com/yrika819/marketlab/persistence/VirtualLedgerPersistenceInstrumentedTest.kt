package com.yrika819.marketlab.persistence

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yrika819.marketlab.core.marketdata.ConnectionState
import com.yrika819.marketlab.core.marketdata.CurrencyPair
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import com.yrika819.marketlab.core.marketdata.MarketQuote
import com.yrika819.marketlab.core.marketdata.MarketStatus
import com.yrika819.marketlab.core.marketdata.QuoteSource
import com.yrika819.marketlab.core.virtualledger.LedgerEntry
import com.yrika819.marketlab.core.virtualledger.LedgerEventCursor
import com.yrika819.marketlab.core.virtualledger.VirtualInstrument
import com.yrika819.marketlab.core.virtualledger.VirtualLedger
import com.yrika819.marketlab.core.virtualledger.VirtualOrder
import com.yrika819.marketlab.core.virtualledger.OrderAction
import com.yrika819.marketlab.core.virtualledger.OrderStatus
import com.yrika819.marketlab.core.virtualledger.PositionSide
import com.yrika819.marketlab.core.virtualledger.LedgerResult
import com.yrika819.marketlab.core.virtualledger.LedgerCommitOutcome
import com.yrika819.marketlab.core.virtualledger.LedgerAccountCreationException
import com.yrika819.marketlab.core.virtualledger.LedgerInputPayload
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshot
import com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCommitter
import com.yrika819.marketlab.core.virtualledger.MarketEventResult
import com.yrika819.marketlab.core.virtualledger.VirtualOrderKind
import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VirtualLedgerPersistenceInstrumentedTest {
    @Test
    fun isolatedRoomMigrationMissingAndFailureProtectOriginalDatabase() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (injectFailure in listOf(false, true)) {
            val name = "migration-failure-$injectFailure-${System.nanoTime()}.db"
            val v1 = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
            var ddlReached = false
            try {
                val ledger = VirtualLedger("migration-account", VirtualInstrument(CurrencyPair.of("EUR", "JPY"), BigDecimal("0.001")), BigDecimal("100000"), snapshotCommitter = RoomLedgerSnapshotCommitter(v1))
                populateMigrationFixture(ledger, "failure-$injectFailure")
                val before = ledger.snapshot()
                val checkpoint = v1.ledgerDao().checkpoint("migration-account")
                val inputs = v1.ledgerDao().inputs("migration-account")
                val journal = v1.ledgerDao().journal("migration-account")
                val oldHash = v1.openHelper.writableDatabase.query("SELECT identity_hash FROM room_master_table WHERE id=42").use { it.moveToFirst(); it.getString(0) }
                v1.close()
                val builder = Room.databaseBuilder(context, TestMigrationDatabase::class.java, name).allowMainThreadQueries()
                if (injectFailure) builder.addMigrations(object : androidx.room.migration.Migration(1, 2) {
                    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE migration_test_metadata (id INTEGER NOT NULL PRIMARY KEY)")
                        ddlReached = db.query("SELECT COUNT(*) FROM sqlite_master WHERE name='migration_test_metadata'").use { it.moveToFirst(); it.getInt(0) == 1 }
                        throw IllegalStateException("intentional migration failure after DDL")
                    }
                })
                val v2 = builder.build()
                val failure = try { runCatching { v2.openHelper.writableDatabase }.exceptionOrNull() } finally { v2.close() }
                assertNotNull(failure)
                if (injectFailure) assertTrue(ddlReached) else assertTrue(failure.toString().contains("migration", ignoreCase = true))
                val restored = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
                try {
                    val sql = restored.openHelper.writableDatabase
                    assertEquals(1L, sql.query("PRAGMA user_version").use { it.moveToFirst(); it.getLong(0) })
                    assertEquals(0L, sql.query("SELECT COUNT(*) FROM sqlite_master WHERE name='migration_test_metadata'").use { it.moveToFirst(); it.getLong(0) })
                    assertEquals(oldHash, sql.query("SELECT identity_hash FROM room_master_table WHERE id=42").use { it.moveToFirst(); it.getString(0) })
                    assertEquals(checkpoint, restored.ledgerDao().checkpoint("migration-account"))
                    assertEquals(inputs, restored.ledgerDao().inputs("migration-account"))
                    assertEquals(journal, restored.ledgerDao().journal("migration-account"))
                    val loaded = RoomLedgerSnapshotCommitter(restored).load("migration-account")!!
                    assertEquals(before, loaded)
                    assertTrue(VirtualLedger.replay(loaded).valid)
                    assertTrue(RoomLedgerSnapshotCommitter(restored).restoreLedger("migration-account")!!.audit().valid)
                    android.util.Log.i("MarketLabMigration", "PASS injected=$injectFailure ddlReached=$ddlReached error=$failure version=1 revision=${loaded.commitRevision} sequence=${loaded.inputJournal.last().sequence} replay=true audit=true")
                } finally { restored.close() }
            } finally { v1.close(); context.deleteDatabase(name) }
        }
    }
    @Test
    fun isolatedRoomForwardMigrationPreservesLedgerRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-success-${System.nanoTime()}.db"
        val v1 = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            val pair = CurrencyPair.of("EUR", "JPY")
            val store = RoomLedgerSnapshotCommitter(v1)
            val ledger = VirtualLedger("migration-account", VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("100000"), snapshotCommitter = store)
            val feed = MatrixSyntheticFeed(ledger, pair, "migration-session")
            feed.connectAndQuote("150.000", "150.002")
            assertTrue(feed.accept(openOrder("migration-open", "1000", PositionSide.LONG)) is LedgerResult.Accepted)
            feed.publishQuote("150.003", "150.005")
            assertTrue(feed.accept(openOrder("migration-open-two", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
            feed.publishQuote("150.010", "150.012")
            assertTrue(feed.accept(VirtualOrder("migration-close", pair, OrderAction.CLOSE, PositionSide.LONG, BigDecimal("1500"))) is LedgerResult.Accepted)
            feed.publishQuote("150.020", "150.022")
            assertTrue(feed.accept(openOrder("migration-pending", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
            assertTrue(feed.accept(openOrder("migration-cancel", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
            assertTrue(ledger.cancelOrder("migration-cancel", "migration-cancel-command", feed.now, requireNotNull(ledger.currentEventCursor())) is LedgerResult.Cancelled)
            val before = ledger.snapshot()
            val checkpoint = v1.ledgerDao().checkpoint("migration-account")
            val journal = v1.ledgerDao().journal("migration-account")
            val inputs = v1.ledgerDao().inputs("migration-account")
            val oldSql = v1.openHelper.writableDatabase
            val oldVersion = oldSql.query("PRAGMA user_version").use { it.moveToFirst(); it.getLong(0) }
            assertEquals(1L, oldVersion)
            val oldIndexes = migrationIndexDefinitions(oldSql)
            v1.close()
            val v2 = Room.databaseBuilder(context, TestMigrationDatabase::class.java, name)
                .addMigrations(TEST_MIGRATION_1_2).allowMainThreadQueries().build()
            try {
                val sql = v2.openHelper.writableDatabase
                assertEquals(2L, sql.query("PRAGMA user_version").use { it.moveToFirst(); it.getLong(0) })
                val newIndexes = migrationIndexDefinitions(sql)
                assertEquals(oldIndexes, newIndexes)
                assertEquals(1L, sql.query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='migration_test_metadata'").use { it.moveToFirst(); it.getLong(0) })
                assertEquals(checkpoint, v2.ledgerDao().checkpoint("migration-account"))
                assertEquals(journal, v2.ledgerDao().journal("migration-account"))
                assertEquals(inputs, v2.ledgerDao().inputs("migration-account"))
                val actual = com.yrika819.marketlab.core.virtualledger.LedgerSnapshotCodec.decode(v2.ledgerDao().checkpoint("migration-account")!!.snapshotJson)
                assertEquals(before, actual)
                val json = kotlinx.serialization.json.Json { encodeDefaults = true; explicitNulls = true; classDiscriminator = "recordType" }
                val entries = v2.ledgerDao().journal("migration-account").map { json.decodeFromString(LedgerEntry.serializer(), it.payloadJson) }
                val records = v2.ledgerDao().inputs("migration-account").map { json.decodeFromString(com.yrika819.marketlab.core.virtualledger.LedgerInputRecord.serializer(), it.payloadJson) }
                assertEquals(actual.entries, entries)
                assertEquals(actual.inputJournal, records)
                val replay = VirtualLedger.replay(actual)
                assertTrue(replay.errors.toString(), replay.valid && replay.errors.isEmpty())
                val audit = requireNotNull(replay.audit)
                assertTrue(audit.errors.toString(), audit.valid && audit.errors.isEmpty())
                assertEquals(actual, replay.rebuiltSnapshot)
                android.util.Log.i("MarketLabMigration", "SUCCESS api=${android.os.Build.VERSION.SDK_INT} testId=$name version=$oldVersion->2 indexes=$newIndexes revision=${actual.commitRevision} sequence=${actual.inputJournal.last().sequence} entries=${entries.size} inputs=${records.size} replay=${replay.valid} audit=${audit.valid} auditErrors=${audit.errors}")
            } finally { v2.close() }
        } finally {
            v1.close()
            context.deleteDatabase(name)
        }
    }

    private fun migrationIndexDefinitions(db: androidx.sqlite.db.SupportSQLiteDatabase): List<String> {
        val result = mutableListOf<String>()
        for (table in listOf("ledger_checkpoint", "ledger_journal", "ledger_input_journal")) {
            db.query("PRAGMA index_list('$table')").use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    val unique = cursor.getInt(cursor.getColumnIndexOrThrow("unique"))
                    val origin = cursor.getString(cursor.getColumnIndexOrThrow("origin"))
                    val definition = db.query("SELECT sql FROM sqlite_master WHERE type='index' AND name=?", arrayOf(name)).use { c ->
                        check(c.moveToFirst()); if (c.isNull(0)) null else c.getString(0)
                    }
                    val columns = mutableListOf<String>()
                    db.query("PRAGMA index_info('${name.replace("'", "''")}')").use { c ->
                        while (c.moveToNext()) columns.add("${c.getInt(0)}:${c.getInt(1)}:${c.getString(2)}")
                    }
                    result.add("$table|$name|unique=$unique|origin=$origin|sql=$definition|columns=$columns")
                }
            }
        }
        return result.sorted()
    }

    private fun populateMigrationFixture(ledger: VirtualLedger, session: String) {
        val pair = CurrencyPair.of("EUR", "JPY")
        val feed = MatrixSyntheticFeed(ledger, pair, session)
        feed.connectAndQuote("150.000", "150.002")
        assertTrue(feed.accept(openOrder("open-one", "1000", PositionSide.LONG)) is LedgerResult.Accepted)
        feed.publishQuote("150.003", "150.005")
        assertTrue(feed.accept(openOrder("open-two", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
        feed.publishQuote("150.010", "150.012")
        assertTrue(feed.accept(VirtualOrder("close", pair, OrderAction.CLOSE, PositionSide.LONG, BigDecimal("1500"))) is LedgerResult.Accepted)
        feed.publishQuote("150.020", "150.022")
        assertTrue(feed.accept(openOrder("pending", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        assertTrue(feed.accept(openOrder("cancel", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        assertTrue(ledger.cancelOrder("cancel", "cancel-command", feed.now, requireNotNull(ledger.currentEventCursor())) is LedgerResult.Cancelled)
    }
    @Test
    fun osFilePermissionsDenyWritesAndPreserveSyntheticLedger() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.io.File(context.filesDir, "permission-test-${System.nanoTime()}")
        assertTrue(dir.mkdir())
        val file = java.io.File(dir, "isolated.db")
        fun openDb() = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, file.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE).allowMainThreadQueries().build()
        var db: VirtualLedgerDatabase? = null
        var originalMode = -1
        try {
            db = openDb()
            val store = RoomLedgerSnapshotCommitter(db)
            val pair = CurrencyPair.of("EUR", "JPY")
            var delegate: LedgerSnapshotCommitter = store
            val switchingCommitter = object : LedgerSnapshotCommitter {
                override fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome = delegate.commit(expectedRevision, snapshot)
            }
            val ledger = VirtualLedger("permission-account", VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("75000"), snapshotCommitter = switchingCommitter)
            val feed = MatrixSyntheticFeed(ledger, pair, "permission-session")
            feed.connectAndQuote("150.000", "150.002")
            assertTrue(feed.accept(openOrder("permission-open", "1000", PositionSide.LONG)) is LedgerResult.Accepted)
            feed.publishQuote("150.003", "150.005")
            val before = ledger.snapshot()
            db.close()
            db = null
            originalMode = android.system.Os.stat(file.absolutePath).st_mode and 0x1ff
            val directoryMode = android.system.Os.stat(dir.absolutePath).st_mode and 0x1ff
            android.system.Os.chmod(file.absolutePath, originalMode and 0x16d)
            val restrictedMode = android.system.Os.stat(file.absolutePath).st_mode and 0x1ff
            assertEquals(0, restrictedMode and 0x92)
            val denied = assertThrows(android.system.ErrnoException::class.java) {
                android.system.Os.open(file.absolutePath, android.system.OsConstants.O_WRONLY, 0).also { android.system.Os.close(it) }
            }
            assertEquals(android.system.OsConstants.EACCES, denied.errno)
            android.util.Log.i("MarketLabOsPermission", "OS_DENIED api=${android.os.Build.VERSION.SDK_INT} uid=${android.os.Process.myUid()} dirMode=$directoryMode beforeMode=$originalMode restrictedMode=$restrictedMode operation=O_WRONLY errno=${denied.errno} revision=${before.commitRevision} sequence=${before.inputJournal.last().sequence} cash=${before.cashBalanceJpy} lots=${before.lots}")
            val roomAttempt = runCatching {
                db = openDb()
                val reopened = RoomLedgerSnapshotCommitter(db!!)
                delegate = reopened
                val update = feed.nextQuote("150.006", "150.008")
                val result = ledger.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at)
                assertTrue("restricted update must fail closed: $result", result is MarketEventResult.IntegrityFailure)
                assertTrue("failed update must halt ledger", ledger.snapshot().halted)
                assertEquals(before, ledger.snapshot().copy(halted = before.halted))
                val restored = reopened.restoreLedger("permission-account")
                check(restored != null && !restored.snapshot().halted) { "Room recovery could not write under restricted permissions" }
            }
            assertNotNull("Room must reject access under OS permission restriction", roomAttempt.exceptionOrNull())
            assertTrue("expected a database access failure: ${roomAttempt.exceptionOrNull()}", roomAttempt.exceptionOrNull() is LedgerAccountUnavailableException || roomAttempt.exceptionOrNull() is SQLiteException)
            android.util.Log.i("MarketLabOsPermission", "ROOM_ATTEMPT result=${roomAttempt.exceptionOrNull()?.let { it.javaClass.name + ": " + it.message } ?: "unexpectedly writable"}")
            db?.close()
            db = null
            android.system.Os.chmod(file.absolutePath, originalMode)
            assertEquals(originalMode, android.system.Os.stat(file.absolutePath).st_mode and 0x1ff)
            db = openDb()
            val after = RoomLedgerSnapshotCommitter(db!!).load("permission-account")!!
            assertEquals(before, after)
            assertTrue(VirtualLedger.replay(after).valid)
            val restored = RoomLedgerSnapshotCommitter(db!!).restoreLedger("permission-account")!!
            assertTrue(restored.audit().valid)
            android.util.Log.i("MarketLabOsPermission", "RESTORED mode=$originalMode revision=${after.commitRevision} sequence=${after.inputJournal.last().sequence} cash=${after.cashBalanceJpy} lots=${after.lots} replay=true audit=true")
        } finally {
            db?.close()
            if (originalMode >= 0 && file.exists()) android.system.Os.chmod(file.absolutePath, originalMode)
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }
    @Test
    fun operationSpecificSqliteCommitBoundariesAreAtomicAndIdempotent() {
        val cases = listOf("order-acceptance", "market-limit-stop-fill", "fifo-partial-close", "cancel", "expire", "expire-fill-race")
        for (case in cases) {
            for (boundary in LedgerCommitBoundary.entries) {
                verifyOperationBoundary(case, boundary)
            }
        }
    }

    @Test
    fun recoveryCancellationResumesAfterEverySqliteCommitBoundary() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for ((recoveryTarget, transactionIndex) in listOf("recovery-cancel" to 3, "recovery-complete" to 4)) {
          for (boundary in LedgerCommitBoundary.entries) {
            val name = "ledger-$recoveryTarget-${boundary.name.lowercase()}-${System.nanoTime()}.db"
            val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
                .allowMainThreadQueries()
                .build()
            try {
                val accountId = "$recoveryTarget-${boundary.name}"
                val fault = CommitFaultPlan()
                val store = RoomLedgerSnapshotCommitter.withFaultInjector(database, fault::observe)
                val pair = CurrencyPair.of("EUR", "JPY")
                val feed = MatrixSyntheticFeed(null, pair, "$recoveryTarget-${boundary.name}")
                val ledger = VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("100000"), snapshotCommitter = store)
                feed.attach(ledger)
                feed.connectAndQuote("150.000", "150.002")
                feed.accept(openOrder("pending-a", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000"))
                feed.accept(openOrder("pending-b", "1000", PositionSide.SHORT, VirtualOrderKind.STOP, "151.000"))
                val before = ledger.snapshot()
                assertEquals(2, before.orders.count { it.status == OrderStatus.WORKING })

                fault.arm(boundary, transactionIndex = transactionIndex)
                val firstRestore = store.restoreLedger(accountId)
                assertTrue("fault injector did not reach $recoveryTarget at $boundary", fault.injected)
                val partial = store.load(accountId)!!
                assertTrue(VirtualLedger.replay(partial).valid)
                if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                    assertNotNull(firstRestore)
                    assertTrue(firstRestore!!.persistenceCommitFailure() == null)
                    assertEquals(0, partial.orders.count { it.status == OrderStatus.WORKING })
                    assertEquals(1, partial.inputJournal.count { it.payload is LedgerInputPayload.RecoveryCompleted })
                } else {
                    assertNotNull(firstRestore)
                    assertTrue(firstRestore!!.snapshot().halted)
                    assertEquals((transactionIndex - 1).toLong(), partial.commitRevision - before.commitRevision)
                    assertEquals((transactionIndex - 2), partial.orders.count { it.status == OrderStatus.CANCELLED })
                    assertEquals(2 - (transactionIndex - 2), partial.orders.count { it.status == OrderStatus.WORKING })
                    assertTrue(partial.inputJournal.last().payload is LedgerInputPayload.RecoveryCancellation)
                    assertEquals(0, partial.inputJournal.count { it.payload is LedgerInputPayload.RecoveryCompleted })
                }

                val resumed = if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                    requireNotNull(firstRestore)
                } else {
                    RoomLedgerSnapshotCommitter(database).restoreLedger(accountId)!!
                }
                val recovered = resumed.snapshot()
                assertEquals(0, recovered.orders.count { it.status == OrderStatus.WORKING })
                assertEquals(setOf("pending-a", "pending-b"), recovered.orders.filter { it.status == OrderStatus.CANCELLED }.map { it.order.orderId }.toSet())
                val recoveryCancels = recovered.inputJournal.mapNotNull { it.payload as? LedgerInputPayload.RecoveryCancellation }
                assertEquals(2, recoveryCancels.size)
                assertEquals(2, recoveryCancels.map { it.orderId }.distinct().size)
                assertEquals(2, recoveryCancels.map { it.commandId }.distinct().size)
                assertEquals(1, recovered.inputJournal.count { it.payload is LedgerInputPayload.RecoveryCompleted })
                assertEquals(before.cashBalanceJpy, recovered.cashBalanceJpy)
                assertEquals(before.lots, recovered.lots)
                assertTrue(VirtualLedger.replay(recovered).valid)
                assertTrue(resumed.audit().valid)
                android.util.Log.i("MarketLabFaultMatrix", "PASS operation=$recoveryTarget boundary=$boundary injected=true beforeRevision=${before.commitRevision} afterRevision=${recovered.commitRevision} cancellations=${recoveryCancels.size}")
            } finally {
                database.close()
                context.deleteDatabase(name)
            }
          }
        }
    }

    @Test
    fun isolatedMaxPageCountProducesSqliteFullForAccountCreationAndUpdate() {
        verifySqliteFullDuringAccountCreation()
        verifySqliteFullDuringExistingAccountUpdate()
    }

    @Test
    fun readOnlySqliteConnectionRejectsLedgerCommitWithoutMemoryOrDurableAdvance() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-read-only-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        try {
            val pair = CurrencyPair.of("EUR", "JPY")
            val accountId = "read-only-account"
            val durableStore = RoomLedgerSnapshotCommitter(database)
            val readOnlyStore = ReadOnlyProbeCommitter(durableStore, context.getDatabasePath(name).absolutePath)
            val ledger = VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("75000"), snapshotCommitter = readOnlyStore)
            val feed = MatrixSyntheticFeed(ledger, pair, "read-only-session")
            feed.connectAndQuote("150.000", "150.002")
            val before = ledger.snapshot()

            readOnlyStore.rejectWritesUsingReadOnlyConnection = true
            val update = feed.nextQuote("150.003", "150.005")
            val result = ledger.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at)
            assertTrue("read-only commit was not rejected: $result", result is MarketEventResult.IntegrityFailure)
            val actualFailure = requireNotNull(readOnlyStore.sqliteFailure)
            assertTrue("expected a SQLite read-only error, got ${actualFailure.message}",
                actualFailure.message.orEmpty().contains("read-only", ignoreCase = true) || actualFailure.message.orEmpty().contains("readonly", ignoreCase = true))
            assertTrue(ledger.persistenceCommitFailure() is LedgerCommitOutcome.NotCommitted)
            assertTrue(ledger.snapshot().halted)
            assertEquals(before, ledger.snapshot().copy(halted = before.halted))
            assertEquals(before, durableStore.load(accountId))
            assertTrue(VirtualLedger.replay(durableStore.load(accountId)!!).valid)

            readOnlyStore.rejectWritesUsingReadOnlyConnection = false
            val restored = durableStore.restoreLedger(accountId)!!
            assertTrue(restored.audit().valid)
            assertTrue(VirtualLedger.replay(restored.snapshot()).valid)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun unsupportedLedgerMetadataAndFutureRoomVersionFailClosedWithoutReset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (column in listOf("schemaVersion", "policyVersion")) {
            val name = "ledger-unsupported-$column-${System.nanoTime()}.db"
            val accountId = "unsupported-$column"
            val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
            try {
                val store = RoomLedgerSnapshotCommitter(database)
                val ledger = VirtualLedger(accountId, VirtualInstrument(CurrencyPair.of("EUR", "JPY"), BigDecimal("0.001")), BigDecimal("80000"), snapshotCommitter = store)
                val original = ledger.snapshot()
                if (column == "schemaVersion") {
                    database.openHelper.writableDatabase.execSQL("UPDATE ledger_checkpoint SET schemaVersion = 2 WHERE accountId = ?", arrayOf<Any>(accountId))
                } else {
                    database.openHelper.writableDatabase.execSQL("UPDATE ledger_checkpoint SET policyVersion = 'future-policy-v99' WHERE accountId = ?", arrayOf<Any>(accountId))
                }
                val result = store.loadResult(accountId)
                assertTrue("unsupported $column was exposed as a normal account: $result", result is LedgerAccountLoadResult.Corrupt || result is LedgerAccountLoadResult.Unavailable)
                assertTrue("unsupported $column was misclassified as missing", result !is LedgerAccountLoadResult.NotFound)
                val creation = assertThrows(LedgerAccountCreationException::class.java) {
                    VirtualLedger(accountId, original.accountConfiguration.instrument, original.initialCashJpy, snapshotCommitter = store)
                }
                assertTrue(creation.outcome is LedgerCommitOutcome.Conflict)
                val checkpoint = requireNotNull(database.ledgerDao().checkpoint(accountId))
                assertEquals(if (column == "schemaVersion") 2 else 1, checkpoint.schemaVersion)
                if (column == "policyVersion") assertEquals("future-policy-v99", checkpoint.policyVersion)
                assertEquals(1, database.ledgerDao().inputs(accountId).size)
            } finally {
                database.close()
                context.deleteDatabase(name)
            }
        }

        val futureName = "ledger-future-room-version-${System.nanoTime()}.db"
        val futureAccount = "future-room-account"
        val first = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, futureName).allowMainThreadQueries().build()
        try {
            VirtualLedger(futureAccount, VirtualInstrument(CurrencyPair.of("EUR", "JPY"), BigDecimal("0.001")), BigDecimal("90000"), snapshotCommitter = RoomLedgerSnapshotCommitter(first))
            first.openHelper.writableDatabase.execSQL("PRAGMA user_version = 2")
        } finally {
            first.close()
        }
        val unsupportedOpen = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, futureName).allowMainThreadQueries().build()
        val openFailure = runCatching { unsupportedOpen.openHelper.writableDatabase }.exceptionOrNull()
        unsupportedOpen.close()
        assertNotNull("Room opened a future schema without an explicit migration", openFailure)
        val raw = SQLiteDatabase.openDatabase(context.getDatabasePath(futureName).absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            assertEquals(2L, raw.rawQuery("PRAGMA user_version", null).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) })
            raw.execSQL("PRAGMA user_version = 1") // restore the isolated test fixture, not a product database
        } finally {
            raw.close()
        }
        val recovered = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, futureName).allowMainThreadQueries().build()
        try {
            assertTrue(RoomLedgerSnapshotCommitter(recovered).loadResult(futureAccount) is LedgerAccountLoadResult.Loaded)
        } finally {
            recovered.close()
            context.deleteDatabase(futureName)
        }
    }

    @Test
    fun sqliteCheckpointAndJournalCorruptionNeverBecomesMissingOrFreshAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtures = listOf("checkpoint-missing", "financial-row-missing", "financial-sequence-gap", "input-sequence-gap", "revision-mismatch", "snapshot-invalid-json")
        for (fixture in fixtures) {
            val name = "ledger-corrupt-$fixture-${System.nanoTime()}.db"
            val accountId = "corrupt-$fixture"
            val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
            try {
                val pair = CurrencyPair.of("EUR", "JPY")
                val store = RoomLedgerSnapshotCommitter(database)
                val ledger = VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("60000"), snapshotCommitter = store)
                val feed = MatrixSyntheticFeed(ledger, pair, fixture)
                feed.connectAndQuote("150.000", "150.002")
                assertTrue(feed.accept(openOrder("corruption-fill", "1000", PositionSide.LONG)) is LedgerResult.Accepted)
                feed.publishQuote("150.002", "150.004")
                assertTrue(database.ledgerDao().journal(accountId).isNotEmpty())
                val beforeMutation = requireNotNull(database.ledgerDao().checkpoint(accountId))
                val inputCount = database.ledgerDao().inputs(accountId).size
                when (fixture) {
                    "checkpoint-missing" -> database.openHelper.writableDatabase.execSQL("DELETE FROM ledger_checkpoint WHERE accountId = ?", arrayOf<Any>(accountId))
                    "financial-row-missing" -> database.openHelper.writableDatabase.execSQL("DELETE FROM ledger_journal WHERE accountId = ? AND sequence = 1", arrayOf<Any>(accountId))
                    "financial-sequence-gap" -> database.openHelper.writableDatabase.execSQL("UPDATE ledger_journal SET sequence = 99 WHERE accountId = ? AND sequence = 1", arrayOf<Any>(accountId))
                    "input-sequence-gap" -> database.openHelper.writableDatabase.execSQL("UPDATE ledger_input_journal SET sequence = 99 WHERE accountId = ? AND sequence = 2", arrayOf<Any>(accountId))
                    "revision-mismatch" -> database.openHelper.writableDatabase.execSQL("UPDATE ledger_checkpoint SET revision = revision + 1 WHERE accountId = ?", arrayOf<Any>(accountId))
                    "snapshot-invalid-json" -> database.openHelper.writableDatabase.execSQL("UPDATE ledger_checkpoint SET snapshotJson = '{' WHERE accountId = ?", arrayOf<Any>(accountId))
                }
                val load = store.loadResult(accountId)
                assertTrue("$fixture corruption was not rejected: $load", load is LedgerAccountLoadResult.Corrupt || load is LedgerAccountLoadResult.Unavailable)
                assertTrue("$fixture corruption was incorrectly treated as missing", load !is LedgerAccountLoadResult.NotFound)
                assertTrue("$fixture corruption was exposed as a healthy account", load !is LedgerAccountLoadResult.Loaded)
                val createFailure = assertThrows(LedgerAccountCreationException::class.java) {
                    VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("60000"), snapshotCommitter = store)
                }
                assertTrue("existing corrupt account must not be initialized: ${createFailure.outcome}",
                    createFailure.outcome is LedgerCommitOutcome.Conflict || createFailure.outcome is LedgerCommitOutcome.CorruptAccount)
                assertEquals(inputCount, database.ledgerDao().inputs(accountId).size)
                if (fixture == "checkpoint-missing") {
                    assertNull(database.ledgerDao().checkpoint(accountId))
                    assertTrue(database.ledgerDao().journal(accountId).isNotEmpty())
                } else {
                    val afterMutation = requireNotNull(database.ledgerDao().checkpoint(accountId))
                    assertEquals(beforeMutation.revision + if (fixture == "revision-mismatch") 1 else 0, afterMutation.revision)
                    assertTrue(database.ledgerDao().inputs(accountId).isNotEmpty())
                }
                android.util.Log.i("MarketLabStorageFault", "PASS fixture=$fixture load=${load::class.java.simpleName} outcome=${createFailure.outcome::class.java.simpleName}")
            } finally {
                database.close()
                context.deleteDatabase(name)
            }
        }
    }

    private fun verifySqliteFullDuringAccountCreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-full-create-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        try {
            val fullFailure = exhaustIsolatedSqliteCapacity(database)
            val store = RoomLedgerSnapshotCommitter(database)
            val pair = CurrencyPair.of("EUR", "JPY")
            var failedAccountId: String? = null
            var sqliteReason = ""
            for (index in 0 until 100) {
                val accountId = "capacity-account-$index"
                try {
                    VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("50000"), snapshotCommitter = store)
                } catch (failure: LedgerAccountCreationException) {
                    val outcome = failure.outcome as? LedgerCommitOutcome.NotCommitted
                        ?: throw AssertionError("capacity failure had ambiguous/non-not-committed outcome: ${failure.outcome}", failure)
                    sqliteReason = outcome.reason
                    failedAccountId = accountId
                    break
                }
            }
            val failedId = requireNotNull(failedAccountId) { "isolated DB never produced SQLITE_FULL during account creation" }
            assertTrue(store.loadResult(failedId) is LedgerAccountLoadResult.NotFound)
            assertNull(database.ledgerDao().checkpoint(failedId))
            assertTrue(database.ledgerDao().inputs(failedId).isEmpty())
            android.util.Log.i("MarketLabStorageFault", "PASS case=account-create fixtureError=${fullFailure.message} commitOutcome=NotCommitted commitError=$sqliteReason failedAccount=$failedId durableRows=0")
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun verifySqliteFullDuringExistingAccountUpdate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-full-update-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        try {
            val pair = CurrencyPair.of("EUR", "JPY")
            val accountId = "capacity-update-account"
            val store = RoomLedgerSnapshotCommitter(database)
            val ledger = VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("125000"), snapshotCommitter = store)
            val feed = MatrixSyntheticFeed(ledger, pair, "capacity-update-session")
            feed.connectAndQuote("150.000", "150.002")
            val fullFailure = exhaustIsolatedSqliteCapacity(database)

            var failedBefore: LedgerSnapshot? = null
            var sqliteReason = ""
            var failedUpdate: FeedUpdate? = null
            for (index in 0 until 100) {
                val update = feed.nextQuote("150.000", "150.002")
                val before = store.load(accountId)!!
                val result = ledger.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at)
                if (result is MarketEventResult.IntegrityFailure) {
                    val outcome = ledger.persistenceCommitFailure() as? LedgerCommitOutcome.NotCommitted
                        ?: throw AssertionError("update failure was not NotCommitted: ${ledger.persistenceCommitFailure()}")
                    sqliteReason = outcome.reason
                    failedBefore = before
                    failedUpdate = update
                    assertEquals(before, store.load(accountId))
                    assertEquals(before, ledger.snapshot().copy(halted = before.halted))
                    assertTrue(ledger.snapshot().halted)
                    assertTrue(VirtualLedger.replay(before).valid)
                    assertTrue(ledger.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at) is MarketEventResult.IntegrityFailure)
                    assertEquals(before, store.load(accountId))
                    break
                }
                assertTrue("unexpected non-applied update while filling the isolated database: $result", result is MarketEventResult.Applied)
            }
            val beforeFailure = requireNotNull(failedBefore) { "isolated DB never produced SQLITE_FULL during existing-account update" }
            requireNotNull(failedUpdate)
            val sqlite = database.openHelper.writableDatabase
            val cappedPageLimit = sqlite.query("PRAGMA max_page_count").use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0)
            }
            val releasedPageLimit = sqlite.query("PRAGMA max_page_count = 1073741823").use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0)
            }
            assertTrue("isolated SQLite capacity limit was not released", releasedPageLimit > cappedPageLimit)
            assertTrue("the failed writer must remain halted after capacity is released", ledger.snapshot().halted)
            val restored = store.restoreLedger(accountId)!!
            assertTrue(VirtualLedger.replay(restored.snapshot()).valid)
            assertTrue(restored.audit().valid)
            assertTrue("the restored account should be usable only after replay and audit", !restored.snapshot().halted)
            assertEquals(beforeFailure.cashBalanceJpy, restored.snapshot().cashBalanceJpy)
            assertEquals(beforeFailure.lots, restored.snapshot().lots)
            android.util.Log.i("MarketLabStorageFault", "PASS case=existing-account-update fixtureError=${fullFailure.message} commitOutcome=NotCommitted commitError=$sqliteReason revision=${beforeFailure.commitRevision} inputSequence=${beforeFailure.inputJournal.last().sequence}")
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun exhaustIsolatedSqliteCapacity(database: VirtualLedgerDatabase): SQLiteFullException {
        val sqlite = database.openHelper.writableDatabase
        sqlite.execSQL("CREATE TABLE isolated_capacity_fill (payload BLOB NOT NULL)")
        val pageCount = sqlite.query("PRAGMA page_count").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        val requestedLimit = pageCount + 2
        val appliedLimit = sqlite.query("PRAGMA max_page_count = $requestedLimit").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        assertEquals(requestedLimit, appliedLimit)
        val payload = ByteArray(8192) { (it % 251).toByte() }
        var full: SQLiteFullException? = null
        for (index in 0 until 32) {
            try {
                sqlite.execSQL("INSERT INTO isolated_capacity_fill(payload) VALUES(?)", arrayOf<Any>(payload))
            } catch (failure: SQLiteFullException) {
                full = failure
                break
            }
        }
        val actual = requireNotNull(full) { "bounded test DB did not emit SQLiteFullException before configured max_page_count" }
        assertTrue("SQLiteFullException lacked a full-storage diagnostic: ${actual.message}", actual.message.orEmpty().contains("full", ignoreCase = true))
        assertEquals(appliedLimit, sqlite.query("PRAGMA max_page_count").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) })
        android.util.Log.i("MarketLabStorageFault", "fixture reached real SQLITE_FULL pageCount=${sqlite.query("PRAGMA page_count").use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }} maxPageCount=$appliedLimit")
        return actual
    }

    @Test
    fun sqliteTransactionBoundariesRollbackBeforeCommitAndResolveLostResponseAfterCommit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (boundary in LedgerCommitBoundary.entries) {
            val name = "ledger-fault-${boundary.name.lowercase()}-${System.nanoTime()}.db"
            val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
                .allowMainThreadQueries()
                .build()
            try {
                var armed = false
                var injected = false
                val store = RoomLedgerSnapshotCommitter.withFaultInjector(database) { observed ->
                    if (armed && !injected && observed == boundary) {
                        injected = true
                        throw IllegalStateException("injected $boundary")
                    }
                }
                val pair = CurrencyPair.of("EUR", "JPY")
                val source = QuoteSource.Synthetic("fault-${boundary.name}", 71L)
                val now = Instant.parse("2026-04-01T00:00:00Z")
                val ledger = VirtualLedger(
                    accountId = "fault-${boundary.name}",
                    instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                    initialCashJpy = BigDecimal("100000"),
                    snapshotCommitter = store,
                )
                val before = ledger.snapshot()
                val event = MarketDataEvent.ConnectionChanged(
                    state = ConnectionState.CONNECTING,
                    source = source,
                    pair = pair,
                    sessionId = "fault-session",
                    eventOrdinal = 0,
                    at = now,
                    elapsedNanos = 10,
                )

                armed = true
                val result = ledger.onMarketEvent(event, now, 10, now)

                assertTrue("fault injector did not reach $boundary", injected)
                if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                    assertTrue("committed response-loss must resolve as applied: $result", result is MarketEventResult.Applied)
                    assertEquals(2L, ledger.snapshot().commitRevision)
                    assertEquals(2, database.ledgerDao().inputs(ledger.accountId).size)
                    assertEquals(ledger.snapshot(), store.load(ledger.accountId))
                    assertTrue(ledger.onMarketEvent(event, now, 10, now) is MarketEventResult.Ignored)
                    assertEquals(2L, ledger.snapshot().commitRevision)
                    assertEquals(2, database.ledgerDao().inputs(ledger.accountId).size)
                } else {
                    assertTrue("pre-commit failure must halt: $result", result is MarketEventResult.IntegrityFailure)
                    assertEquals(before.commitRevision, ledger.snapshot().commitRevision)
                    assertEquals(before, store.load(ledger.accountId))
                    assertEquals(1, database.ledgerDao().inputs(ledger.accountId).size)
                    assertTrue(database.ledgerDao().journal(ledger.accountId).isEmpty())
                }

                if (boundary == LedgerCommitBoundary.AFTER_FINANCIAL_JOURNAL_WRITE) {
                    android.util.Log.i("MarketLabFaultMatrix", "N/A operation=account-create boundary=$boundary reason=no-financial-write")
                    continue
                }
                var createArmed = false
                var createInjected = false
                val createAccountId = "create-fault-${boundary.name}"
                val createStore = RoomLedgerSnapshotCommitter.withFaultInjector(database) { observed ->
                    if (createArmed && !createInjected && observed == boundary) {
                        createInjected = true
                        throw IllegalStateException("injected account creation $boundary")
                    }
                }
                createArmed = true
                val createdLedger = try {
                    VirtualLedger(
                        accountId = createAccountId,
                        instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                        initialCashJpy = BigDecimal("250000"),
                        snapshotCommitter = createStore,
                    )
                } catch (failure: LedgerAccountCreationException) {
                    assertTrue("account creation failure must remain explicit", failure.outcome is LedgerCommitOutcome.NotCommitted)
                    null
                }
                assertTrue("account creation fault injector did not reach $boundary", createInjected)
                if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                    assertNotNull("committed account creation must resolve after response loss", createdLedger)
                    val durable = createStore.loadResult(createAccountId)
                    assertTrue(durable is LedgerAccountLoadResult.Loaded)
                    assertEquals(1, database.ledgerDao().inputs(createAccountId).size)
                } else {
                    assertNull("uncommitted account must not appear in memory", createdLedger)
                    assertTrue(createStore.loadResult(createAccountId) is LedgerAccountLoadResult.NotFound)
                    assertNull(database.ledgerDao().checkpoint(createAccountId))
                    assertTrue(database.ledgerDao().inputs(createAccountId).isEmpty())
                }
            } finally {
                database.close()
                context.deleteDatabase(name)
            }
        }
    }

    @Test
    fun accountCreationAndStateChangingInputsShareOneDurableSequence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-input-log-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            val source = QuoteSource.Synthetic("input-log-test", 23L)
            val pair = CurrencyPair.of("EUR", "JPY")
            val now = Instant.parse("2026-02-01T00:00:00Z")
            val store = RoomLedgerSnapshotCommitter(database)
            val ledger = VirtualLedger(
                accountId = "input-log-account",
                instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                initialCashJpy = BigDecimal("50000"),
                snapshotCommitter = store,
            )
            val event = MarketDataEvent.ConnectionChanged(
                state = ConnectionState.CONNECTING,
                source = source,
                pair = pair,
                sessionId = "input-log-session",
                eventOrdinal = 1,
                at = now,
                elapsedNanos = 10,
            )
            ledger.onMarketEvent(event, now, 10, now)
            val snapshot = ledger.snapshot()
            val durable = database.ledgerDao().inputs("input-log-account")

            assertEquals(snapshot.inputJournal.size, durable.size)
            assertEquals(snapshot.inputJournal.map { it.sequence }, durable.map { it.sequence })
            assertEquals("AccountCreated", durable.first().inputKind)
            assertEquals("SyntheticMarketEvent", durable.last().inputKind)
            assertTrue(snapshot.inputJournal.first().payload is LedgerInputPayload.AccountCreated)
            assertEquals(snapshot, store.load("input-log-account"))
            assertTrue(com.yrika819.marketlab.core.virtualledger.VirtualLedger.replay(snapshot).valid)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun missingUnifiedInputRowIsClassifiedAsCorruptAndCannotBeOverwritten() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-input-gap-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            val pair = CurrencyPair.of("EUR", "JPY")
            val source = QuoteSource.Synthetic("input-gap", 31L)
            val now = Instant.parse("2026-02-02T00:00:00Z")
            val ledger = VirtualLedger(
                accountId = "input-gap-account",
                instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                initialCashJpy = BigDecimal("1000"),
                snapshotCommitter = store,
            )
            ledger.onMarketEvent(
                MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, "gap-session", 0, now, 10),
                now,
                10,
                now,
            )
            database.openHelper.writableDatabase.execSQL(
                "DELETE FROM ledger_input_journal WHERE accountId = ? AND sequence = ?",
                arrayOf<Any>("input-gap-account", 2),
            )
            assertTrue(store.loadResult("input-gap-account") is LedgerAccountLoadResult.Corrupt)
            val nextEvent = MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, "gap-session", 1, now.plusSeconds(1), 20)
            val result = ledger.onMarketEvent(nextEvent, now.plusSeconds(1), 20, now.plusSeconds(1))
            assertTrue("writer must halt instead of appending over a missing input row: $result", result is MarketEventResult.IntegrityFailure)
            assertEquals(2L, database.ledgerDao().checkpoint("input-gap-account")?.revision)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun syntheticInputAndExactJpyCheckpointSurviveDatabaseCloseAndReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-reopen-${System.nanoTime()}.db"
        val source = QuoteSource.Synthetic("room-reopen-test", 17L)
        val pair = CurrencyPair.of("USD", "JPY")
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            val committer = RoomLedgerSnapshotCommitter(database)
            val ledger = VirtualLedger(
                accountId = "room-reopen-test",
                instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                initialCashJpy = BigDecimal("1234567890"),
                snapshotCommitter = committer,
            )
            val event = MarketDataEvent.ConnectionChanged(
                state = ConnectionState.CONNECTING,
                source = source,
                pair = pair,
                sessionId = "process-1",
                eventOrdinal = 0,
                at = now,
                elapsedNanos = 10,
            )
            ledger.onMarketEvent(event, now, 10, now)
            val expected = ledger.snapshot()
            assertEquals(1, expected.processedMarketEvents.size)
            database.close()

            val reopened = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
                .allowMainThreadQueries()
                .build()
            try {
                val store = RoomLedgerSnapshotCommitter(reopened)
                val restored = store.load("room-reopen-test")
                assertNotNull(restored)
                assertEquals(expected, restored)
                assertEquals(BigDecimal("1234567890"), restored!!.cashBalanceJpy)
                assertEquals(event, restored.processedMarketEvents.values.single())
                val ledger = store.restoreLedger("room-reopen-test")!!
                assertTrue(ledger.audit().valid)
                val postRestart = ledger.acceptOrder(
                    VirtualOrder("must-wait-for-fresh-feed", pair, OrderAction.OPEN, PositionSide.LONG, BigDecimal.ONE),
                    now.plusSeconds(1),
                    20,
                    now.plusSeconds(1),
                )
                assertTrue(postRestart is LedgerResult.Rejected)
            } finally {
                reopened.close()
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun roomCommitterRejectsUnmanagedSnapshotBeforeAnyDatabaseWrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-policy-gate-${System.nanoTime()}.db"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            var rejectedCopies = 0
            val guardedStore = object : LedgerSnapshotCommitter {
                override fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome {
                    if (expectedRevision != null) {
                        val checkpointBefore = database.ledgerDao().checkpoint(snapshot.accountId)
                        val inputsBefore = database.ledgerDao().inputs(snapshot.accountId)
                        val journalsBefore = database.ledgerDao().journal(snapshot.accountId)
                        val copied = snapshot.copy()
                        val rejected = store.commit(expectedRevision, copied)
                        assertTrue("copied snapshot must be rejected before Room writes: $rejected", rejected is LedgerCommitOutcome.NotCommitted)
                        assertEquals(checkpointBefore, database.ledgerDao().checkpoint(snapshot.accountId))
                        assertEquals(inputsBefore, database.ledgerDao().inputs(snapshot.accountId))
                        assertEquals(journalsBefore, database.ledgerDao().journal(snapshot.accountId))
                        rejectedCopies++
                    }
                    return store.commit(expectedRevision, snapshot)
                }
            }
            val pair = CurrencyPair.of("EUR", "JPY")
            val ledger = VirtualLedger(
                accountId = "policy-gate-account",
                instrument = VirtualInstrument(pair, BigDecimal("0.001")),
                initialCashJpy = BigDecimal("50000"),
                snapshotCommitter = guardedStore,
            )
            val now = Instant.parse("2026-08-01T00:00:00Z")
            val result = ledger.onMarketEvent(
                MarketDataEvent.ConnectionChanged(
                    state = ConnectionState.CONNECTING,
                    source = QuoteSource.Synthetic("normal", 7L),
                    pair = pair,
                    sessionId = "policy-gate-session",
                    eventOrdinal = 0,
                    at = now,
                    elapsedNanos = 10,
                ),
                now,
                10,
                now,
            )
            assertTrue("the unmodified managed snapshot should commit: $result", result is MarketEventResult.Applied)
            assertEquals(1, rejectedCopies)
            val persisted = requireNotNull(store.load("policy-gate-account"))
            assertEquals(2L, persisted.commitRevision)
            assertEquals(2L, persisted.inputJournal.last().sequence)
            assertEquals(ledger.snapshot().cashBalanceJpy, persisted.cashBalanceJpy)
            assertTrue(VirtualLedger.replay(persisted).valid)
            assertTrue(store.restoreLedger("policy-gate-account")!!.audit().valid)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun revisionCasRejectsStaleWriterAcrossRoomInstancesAndSeparatesMissingFromCorrupt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-cas-${System.nanoTime()}.db"
        val dbA = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
        val dbB = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name).allowMainThreadQueries().build()
        try {
            val storeA = RoomLedgerSnapshotCommitter(dbA)
            val storeB = RoomLedgerSnapshotCommitter(dbB)
            assertTrue(storeA.loadResult("absent-account") is LedgerAccountLoadResult.NotFound)
            val ledger = VirtualLedger(
                accountId = "cas-account",
                instrument = VirtualInstrument(CurrencyPair.of("USD", "JPY"), BigDecimal("0.001")),
                initialCashJpy = BigDecimal("100000"),
                snapshotCommitter = storeA,
            )
            val revisionOne = ledger.snapshot()
            assertEquals(1L, revisionOne.commitRevision)
            val competingLedger = requireNotNull(storeB.restoreLedger("cas-account"))
            val now = Instant.parse("2026-03-01T00:00:00Z")
            val competingRevisionBeforeCommit = competingLedger.snapshot().commitRevision
            val competingCommit = competingLedger.onMarketEvent(
                MarketDataEvent.ConnectionChanged(
                    state = ConnectionState.CONNECTING,
                    source = QuoteSource.Synthetic("cas-competing-writer", 2L),
                    pair = CurrencyPair.of("USD", "JPY"),
                    sessionId = "cas-competing-session",
                    eventOrdinal = 0,
                    at = now,
                    elapsedNanos = 20,
                ),
                now,
                20,
                now,
            )
            assertTrue("the second canonical ledger must commit normally: $competingCommit", competingCommit is MarketEventResult.Applied)
            assertEquals(competingRevisionBeforeCommit + 1L, competingLedger.snapshot().commitRevision)
            val durableBeforeConflict = requireNotNull(storeA.load("cas-account"))
            val checkpointBeforeConflict = requireNotNull(dbA.ledgerDao().checkpoint("cas-account"))
            val inputsBeforeConflict = dbA.ledgerDao().inputs("cas-account")
            val journalBeforeConflict = dbA.ledgerDao().journal("cas-account")
            assertEquals(durableBeforeConflict.commitRevision, checkpointBeforeConflict.revision)
            assertTrue("the restored writer must advance the shared revision", checkpointBeforeConflict.revision > revisionOne.commitRevision)
            assertEquals(checkpointBeforeConflict.revision, competingLedger.snapshot().commitRevision)

            val normalEvent = MarketDataEvent.ConnectionChanged(
                state = ConnectionState.CONNECTING,
                source = QuoteSource.Synthetic("cas-account", 1L),
                pair = CurrencyPair.of("USD", "JPY"),
                sessionId = "cas-session",
                eventOrdinal = 0,
                at = now,
                elapsedNanos = 10,
            )
            val staleLedgerBefore = ledger.snapshot()
            val rejected = ledger.onMarketEvent(
                normalEvent,
                now,
                10,
                now,
            )
            assertTrue("the stale canonical writer must stop safely: $rejected", rejected is MarketEventResult.IntegrityFailure)
            val conflict = ledger.persistenceCommitFailure() as? LedgerCommitOutcome.Conflict
                ?: throw AssertionError("normal ledger operation must reach revision CAS and report Conflict")
            assertEquals(staleLedgerBefore.commitRevision, conflict.expectedRevision)
            assertEquals(checkpointBeforeConflict.revision, conflict.actualRevision)
            assertTrue(requireNotNull(conflict.actualRevision) > requireNotNull(conflict.expectedRevision))

            val staleLedgerAfter = ledger.snapshot()
            assertTrue(staleLedgerAfter.halted)
            assertEquals(staleLedgerBefore.commitRevision, staleLedgerAfter.commitRevision)
            assertEquals(staleLedgerBefore.cashBalanceJpy, staleLedgerAfter.cashBalanceJpy)
            assertEquals(staleLedgerBefore.lots, staleLedgerAfter.lots)
            assertEquals(staleLedgerBefore.orders, staleLedgerAfter.orders)
            assertEquals(staleLedgerBefore.entries, staleLedgerAfter.entries)
            assertEquals(staleLedgerBefore.inputJournal, staleLedgerAfter.inputJournal)

            assertEquals(checkpointBeforeConflict, dbA.ledgerDao().checkpoint("cas-account"))
            assertEquals(inputsBeforeConflict, dbA.ledgerDao().inputs("cas-account"))
            assertEquals(journalBeforeConflict, dbA.ledgerDao().journal("cas-account"))
            assertEquals(durableBeforeConflict, storeB.load("cas-account"))
            val replay = VirtualLedger.replay(durableBeforeConflict)
            assertTrue(replay.errors.toString(), replay.valid)
            assertTrue(replay.audit?.errors.toString(), replay.audit?.valid == true)
            assertTrue(competingLedger.audit().valid)

            val duplicateCreate = assertThrows(LedgerAccountCreationException::class.java) {
                VirtualLedger(
                    "cas-account",
                    VirtualInstrument(CurrencyPair.of("USD", "JPY"), BigDecimal("0.001")),
                    BigDecimal("100000"),
                    snapshotCommitter = storeB,
                )
            }
            val createConflict = duplicateCreate.outcome as? LedgerCommitOutcome.Conflict
                ?: throw AssertionError("canonical create-only attempt must report Conflict")
            assertNull(createConflict.expectedRevision)
            assertEquals(checkpointBeforeConflict.revision, createConflict.actualRevision)
            assertEquals(checkpointBeforeConflict, dbB.ledgerDao().checkpoint("cas-account"))
            assertEquals(inputsBeforeConflict, dbB.ledgerDao().inputs("cas-account"))
            assertEquals(journalBeforeConflict, dbB.ledgerDao().journal("cas-account"))

            dbB.openHelper.writableDatabase.execSQL(
                "UPDATE ledger_checkpoint SET snapshotJson = 'not-json' WHERE accountId = 'cas-account'",
            )
            assertTrue(storeA.loadResult("cas-account") is LedgerAccountLoadResult.Corrupt)

            dbA.ledgerDao().insertJournal(
                listOf(
                    LedgerJournalEntity(
                        accountId = "orphan-account",
                        sequence = 1,
                        eventId = "orphan-event",
                        schemaVersion = 1,
                        policyVersion = "virtual-ledger-v1",
                        payloadJson = "{}",
                    ),
                ),
            )
            assertTrue(storeB.loadResult("orphan-account") is LedgerAccountLoadResult.Corrupt)
            val orphanCreation = assertThrows(LedgerAccountCreationException::class.java) {
                VirtualLedger(
                    "orphan-account",
                    VirtualInstrument(CurrencyPair.of("USD", "JPY"), BigDecimal("0.001")),
                    BigDecimal("100000"),
                    snapshotCommitter = storeB,
                )
            }
            assertTrue(orphanCreation.outcome is LedgerCommitOutcome.CorruptAccount)
            assertNull(dbA.ledgerDao().checkpoint("orphan-account"))
        } finally {
            dbA.close()
            dbB.close()
            context.deleteDatabase(name)
        }
    }

    private fun verifyOperationBoundary(case: String, boundary: LedgerCommitBoundary) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "ledger-matrix-$case-${boundary.name.lowercase()}-${System.nanoTime()}.db"
        val accountId = "matrix-$case-${boundary.name}"
        val database = Room.databaseBuilder(context, VirtualLedgerDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            val pair = CurrencyPair.of("EUR", "JPY")
            val fault = CommitFaultPlan()
            var baselineInputs = -1
            var baselineEntries = -1
            var observedBoundary = false
            val store = RoomLedgerSnapshotCommitter.withFaultInjector(database) { observed ->
                if (case == "market-limit-stop-fill" && observed == boundary && baselineInputs >= 0 &&
                    (boundary == LedgerCommitBoundary.AFTER_INPUT_JOURNAL_WRITE || boundary == LedgerCommitBoundary.AFTER_FINANCIAL_JOURNAL_WRITE)) {
                    val inputs = database.ledgerDao().inputs(accountId).size
                    val entries = database.ledgerDao().journal(accountId).size
                    assertEquals(baselineInputs + 1, inputs)
                    if (boundary == LedgerCommitBoundary.AFTER_INPUT_JOURNAL_WRITE) assertEquals(baselineEntries, entries)
                    else assertTrue("financial write must exist at C", entries > baselineEntries)
                    observedBoundary = true
                    android.util.Log.i("MarketLabFaultMatrix", "BOUNDARY_STATE boundary=$boundary inputs=$inputs financial=$entries baselineInputs=$baselineInputs baselineFinancial=$baselineEntries")
                }
                fault.observe(observed)
            }
            val ledger = VirtualLedger(accountId, VirtualInstrument(pair, BigDecimal("0.001")), BigDecimal("250000"), snapshotCommitter = store)
            val feed = MatrixSyntheticFeed(ledger, pair, "matrix-$case-${boundary.name}")
            feed.connectAndQuote("150.000", "150.002")
            val scenario = prepareOperationScenario(case, ledger, feed)
            val before = ledger.snapshot()
            baselineInputs = before.inputJournal.size
            baselineEntries = before.entries.size

            fault.arm(boundary)
            val result = scenario.execute(ledger)
            assertTrue("$case did not reach injected boundary $boundary", fault.injected)
            if (case == "market-limit-stop-fill" && (boundary == LedgerCommitBoundary.AFTER_INPUT_JOURNAL_WRITE || boundary == LedgerCommitBoundary.AFTER_FINANCIAL_JOURNAL_WRITE)) assertTrue(observedBoundary)
            val durable = store.load(accountId)!!
            if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                assertTrue("$case did not resolve its committed result: $result", scenario.isSuccess(result))
                assertEquals(before.commitRevision + 1, durable.commitRevision)
                assertEquals(durable.inputJournal.last().sequence, durable.commitRevision)
                scenario.verify(before, durable)
                assertEquals(durable, ledger.snapshot())
                val revisionAfterCommit = durable.commitRevision
                val inputCountAfterCommit = durable.inputJournal.size
                val retryResult = scenario.execute(ledger)
                assertTrue("$case retry unexpectedly failed: $retryResult", retryResult !is LedgerResult.IntegrityFailure && retryResult !is MarketEventResult.IntegrityFailure)
                assertEquals(revisionAfterCommit, ledger.snapshot().commitRevision)
                assertEquals(inputCountAfterCommit, ledger.snapshot().inputJournal.size)
                assertEquals(durable, ledger.snapshot())
                assertEquals(durable, store.load(accountId))
                assertTrue(VirtualLedger.replay(durable).valid)
                assertTrue(ledger.audit().valid)
            } else {
                assertTrue("$case pre-commit failure was not classified as integrity failure: $result",
                    result is LedgerResult.IntegrityFailure || result is MarketEventResult.IntegrityFailure)
                assertTrue("$case failure did not preserve NotCommitted outcome: ${ledger.persistenceCommitFailure()}",
                    ledger.persistenceCommitFailure() is LedgerCommitOutcome.NotCommitted)
                assertTrue(ledger.snapshot().halted)
                assertEquals(before, durable)
                assertEquals(before, ledger.snapshot().copy(halted = before.halted))
                assertTrue(VirtualLedger.replay(durable).valid)
            }
            android.util.Log.i("MarketLabFaultMatrix", "PASS operation=$case boundary=$boundary injected=true beforeRevision=${before.commitRevision} afterRevision=${durable.commitRevision} inputSequence=${durable.inputJournal.last().sequence}")
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun prepareOperationScenario(case: String, ledger: VirtualLedger, feed: MatrixSyntheticFeed): OperationScenario {
        return when (case) {
            "order-acceptance" -> {
                val order = openOrder("accept-once", "1200", PositionSide.LONG)
                OperationScenario(
                    execute = { it.acceptOrder(order, feed.now, feed.elapsedNanos, feed.now) },
                    isSuccess = { it is LedgerResult.Accepted },
                    verify = { before, after ->
                        assertEquals(1, after.orders.count { it.order.orderId == order.orderId })
                        assertEquals(OrderStatus.ACCEPTED, after.orders.single { it.order.orderId == order.orderId }.status)
                        assertEquals(before.nextAcceptanceOrdinal + 1, after.nextAcceptanceOrdinal)
                        assertTrue(after.inputJournal.last().payload is LedgerInputPayload.OrderSubmitted)
                    },
                )
            }
            "market-limit-stop-fill" -> {
                listOf(
                    openOrder("fill-market", "1000", PositionSide.LONG),
                    openOrder("fill-limit", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.010"),
                    openOrder("fill-stop", "1000", PositionSide.LONG, VirtualOrderKind.STOP, "150.005"),
                ).forEach { assertTrue(feed.accept(it) is LedgerResult.Accepted) }
                val update = feed.nextQuote("150.005", "150.007")
                OperationScenario(
                    execute = { it.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at) },
                    isSuccess = { it is MarketEventResult.Applied && it.filledOrderIds.toSet() == setOf("fill-market", "fill-limit", "fill-stop") },
                    verify = { before, after ->
                        assertEquals(before.orders.size, after.orders.size)
                        assertTrue(after.orders.filter { it.order.orderId.startsWith("fill-") }.all { it.status == OrderStatus.FILLED })
                        val fills = after.entries.filterIsInstance<LedgerEntry.Fill>().drop(before.entries.filterIsInstance<LedgerEntry.Fill>().size)
                        assertEquals(3, fills.size)
                        assertTrue(after.inputJournal.last().result is com.yrika819.marketlab.core.virtualledger.LedgerInputResult.MarketEventApplied)
                    },
                )
            }
            "fifo-partial-close" -> {
                assertTrue(feed.accept(openOrder("fifo-lot-loss", "1000", PositionSide.LONG)) is LedgerResult.Accepted)
                feed.publishQuote("150.028", "150.030")
                assertTrue(feed.accept(openOrder("fifo-lot-profit", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
                feed.publishQuote("150.010", "150.012")
                val close = VirtualOrder("fifo-close", feed.pair, OrderAction.CLOSE, PositionSide.LONG, BigDecimal("1500"))
                assertTrue(feed.accept(close) is LedgerResult.Accepted)
                val update = feed.nextQuote("150.020", "150.022")
                OperationScenario(
                    execute = { it.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at) },
                    isSuccess = { it is MarketEventResult.Applied && "fifo-close" in it.filledOrderIds },
                    verify = { before, after ->
                        val settlements = after.entries.filterIsInstance<LedgerEntry.Settlement>().drop(before.entries.filterIsInstance<LedgerEntry.Settlement>().size)
                        assertEquals(1, settlements.size)
                        val allocations = after.entries.filterIsInstance<LedgerEntry.Allocation>().drop(before.entries.filterIsInstance<LedgerEntry.Allocation>().size)
                        assertEquals(2, allocations.size)
                        assertEquals(2, allocations.map { it.lotId }.distinct().size)
                        assertTrue("FIFO close must allocate one profitable lot", allocations.any { it.unroundedProfitLoss.signum() > 0 })
                        assertTrue("FIFO close must allocate one losing lot", allocations.any { it.unroundedProfitLoss.signum() < 0 })
                        assertEquals(BigDecimal("-6"), settlements.single().roundedAmount)
                        assertEquals(allocations.fold(BigDecimal.ZERO) { total, entry -> total.add(entry.unroundedProfitLoss) }, settlements.single().unroundedAmount)
                        assertEquals(BigDecimal("1500"), after.lots.filter { it.side == PositionSide.LONG }.fold(BigDecimal.ZERO) { total, lot -> total.add(lot.remainingQuantity) })
                        assertEquals(1, after.inputJournal.count { (it.payload as? LedgerInputPayload.SyntheticMarketEvent)?.event == update.event })
                        val settlementTotal = settlements.fold(BigDecimal.ZERO) { total, entry -> total.add(entry.roundedAmount) }
                        assertEquals(before.cashBalanceJpy.add(settlementTotal), after.cashBalanceJpy)
                    },
                )
            }
            "cancel" -> {
                val order = openOrder("cancel-target", "900", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")
                assertTrue(feed.accept(order) is LedgerResult.Accepted)
                val cursor = requireNotNull(ledger.currentEventCursor())
                val command = "cancel-matrix"
                OperationScenario(
                    execute = { it.cancelOrder(order.orderId, command, feed.now, cursor) },
                    isSuccess = { it is LedgerResult.Cancelled },
                    verify = { before, after ->
                        assertEquals(OrderStatus.CANCELLED, after.orders.single { it.order.orderId == order.orderId }.status)
                        assertEquals(before.inputJournal.size + 1, after.inputJournal.size)
                        assertTrue(after.inputJournal.last().payload is LedgerInputPayload.OrderCancellationRequested)
                    },
                )
            }
            "expire" -> {
                val deadlines = listOf(5L, 5L, 7L, 8L)
                val orders = deadlines.mapIndexed { index, seconds ->
                    openOrder("expire-$index", "100", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", feed.now.plusSeconds(seconds))
                }
                orders.forEach { assertTrue(feed.accept(it) is LedgerResult.Accepted) }
                val cursor = requireNotNull(ledger.currentEventCursor())
                val target = feed.now.plusSeconds(7)
                OperationScenario(
                    execute = { it.advanceVirtualTime("expire-matrix", target, cursor) },
                    isSuccess = { it is LedgerResult.Expired && it.orderIds.toSet() == setOf("expire-0", "expire-1", "expire-2") },
                    verify = { _, after ->
                        assertEquals(3, after.orders.count { it.status == OrderStatus.EXPIRED })
                        assertEquals(OrderStatus.WORKING, after.orders.single { it.order.orderId == "expire-3" }.status)
                        assertTrue(after.inputJournal.last().payload is LedgerInputPayload.VirtualTimeAdvanced)
                    },
                )
            }
            "expire-fill-race" -> {
                val order = openOrder(
                    "expire-before-fill",
                    "1000",
                    PositionSide.LONG,
                    VirtualOrderKind.LIMIT,
                    "150.010",
                    feed.now.plusSeconds(1),
                )
                assertTrue(feed.accept(order) is LedgerResult.Accepted)
                val update = feed.nextQuote("150.003", "150.005")
                OperationScenario(
                    execute = { it.onMarketEvent(update.event, update.at, update.elapsedNanos, update.at) },
                    isSuccess = { it is MarketEventResult.Applied && it.filledOrderIds.isEmpty() },
                    verify = { _, after ->
                        assertEquals(OrderStatus.EXPIRED, after.orders.single { it.order.orderId == order.orderId }.status)
                        assertTrue(after.entries.none { it is LedgerEntry.Fill && it.orderId == order.orderId })
                        assertTrue(after.inputJournal.last().result is com.yrika819.marketlab.core.virtualledger.LedgerInputResult.MarketEventApplied)
                    },
                )
            }
            else -> error("unknown operation fault scenario: $case")
        }
    }

    private fun openOrder(
        id: String,
        quantity: String,
        side: PositionSide,
        kind: VirtualOrderKind = VirtualOrderKind.MARKET,
        trigger: String? = null,
        expiresAt: Instant? = null,
    ) = VirtualOrder(id, CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, side, BigDecimal(quantity), kind, trigger?.let(::BigDecimal), expiresAt)

    private data class OperationScenario(
        val execute: (VirtualLedger) -> Any,
        val isSuccess: (Any) -> Boolean,
        val verify: (LedgerSnapshot, LedgerSnapshot) -> Unit,
    )

    private data class FeedUpdate(val event: MarketDataEvent.QuoteReceived, val at: Instant, val elapsedNanos: Long)

    private class CommitFaultPlan {
        private var boundary: LedgerCommitBoundary? = null
        private var transactionIndex = 0
        private var targetTransactionIndex = 1
        private var armed = false
        var injected: Boolean = false
            private set

        fun arm(targetBoundary: LedgerCommitBoundary, transactionIndex: Int = 1) {
            boundary = targetBoundary
            targetTransactionIndex = transactionIndex
            this.transactionIndex = 0
            injected = false
            armed = true
        }

        fun observe(observed: LedgerCommitBoundary) {
            if (observed == LedgerCommitBoundary.BEFORE_TRANSACTION) transactionIndex += 1
            if (armed && !injected && transactionIndex == targetTransactionIndex && observed == boundary) {
                injected = true
                throw IllegalStateException("injected ${boundary} at transaction $transactionIndex")
            }
        }
    }

    private class ReadOnlyProbeCommitter(
        private val writableDelegate: LedgerSnapshotCommitter,
        private val databasePath: String,
    ) : LedgerSnapshotCommitter {
        var rejectWritesUsingReadOnlyConnection: Boolean = false
        var sqliteFailure: SQLiteException? = null
            private set

        override fun commit(expectedRevision: Long?, snapshot: LedgerSnapshot): LedgerCommitOutcome {
            if (!rejectWritesUsingReadOnlyConnection) return writableDelegate.commit(expectedRevision, snapshot)
            val readOnly = SQLiteDatabase.openDatabase(databasePath, null, SQLiteDatabase.OPEN_READONLY)
            try {
                readOnly.beginTransaction()
                readOnly.execSQL(
                    "UPDATE ledger_checkpoint SET revision = revision WHERE accountId = ?",
                    arrayOf(snapshot.accountId),
                )
                readOnly.setTransactionSuccessful()
                return LedgerCommitOutcome.NotCommitted("read-only SQLite connection unexpectedly accepted a write")
            } catch (failure: SQLiteException) {
                sqliteFailure = failure
                return LedgerCommitOutcome.NotCommitted("read-only SQLite connection rejected commit: ${failure.message}")
            } finally {
                if (readOnly.inTransaction()) runCatching { readOnly.endTransaction() }
                readOnly.close()
            }
        }
    }

    private class MatrixSyntheticFeed(
        private var ledger: VirtualLedger?,
        val pair: CurrencyPair,
        session: String,
    ) {
        private val source = QuoteSource.Synthetic(session, 83L)
        private val sessionId = session
        private var ordinal = 0L
        private var sequence = 0L
        var elapsedNanos = 0L
            private set
        var now = Instant.parse("2026-07-01T00:00:00Z")
            private set

        fun attach(value: VirtualLedger) { ledger = value }

        private fun apply(event: MarketDataEvent, at: Instant, elapsed: Long = elapsedNanos) {
            val result = requireNotNull(ledger).onMarketEvent(event, at, elapsed, at)
            assertTrue("synthetic setup event not applied: $result", result is MarketEventResult.Applied)
        }

        fun connectAndQuote(bid: String, ask: String) {
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, sessionId, ordinal++, now, elapsedNanos), now)
            tick()
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, sessionId, ordinal++, now, elapsedNanos), now)
            tick()
            apply(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, pair, sessionId, ordinal++, now, elapsedNanos), now)
            tick()
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, sessionId, ordinal++, now, elapsedNanos), now)
            publishQuote(bid, ask)
        }

        fun accept(order: VirtualOrder): LedgerResult = requireNotNull(ledger).acceptOrder(order, now, elapsedNanos, now)

        fun publishQuote(bid: String, ask: String) {
            val update = nextQuote(bid, ask)
            apply(update.event, update.at, update.elapsedNanos)
        }

        fun nextQuote(bid: String, ask: String): FeedUpdate {
            tick()
            val quote = MarketQuote.create(
                pair, BigDecimal(bid), BigDecimal(ask), now, now, elapsedNanos, source,
                sequence = ++sequence, marketStatus = MarketStatus.OPEN, priceIncrement = BigDecimal("0.001"),
                generatedAt = now, sessionId = sessionId, eventOrdinal = ordinal++,
            )
            return FeedUpdate(MarketDataEvent.QuoteReceived(quote), now, elapsedNanos)
        }

        private fun tick() {
            now = now.plusSeconds(1)
            elapsedNanos += 1_000_000_000L
        }
    }
}
