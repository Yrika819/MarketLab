package com.yrika819.marketlab.persistence

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yrika819.marketlab.core.marketdata.ConnectionState
import com.yrika819.marketlab.core.marketdata.CurrencyPair
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import com.yrika819.marketlab.core.marketdata.QuoteSource
import com.yrika819.marketlab.core.virtualledger.VirtualInstrument
import com.yrika819.marketlab.core.virtualledger.VirtualLedger
import com.yrika819.marketlab.core.virtualledger.VirtualOrder
import com.yrika819.marketlab.core.virtualledger.OrderAction
import com.yrika819.marketlab.core.virtualledger.PositionSide
import com.yrika819.marketlab.core.virtualledger.LedgerResult
import com.yrika819.marketlab.core.virtualledger.LedgerCommitOutcome
import com.yrika819.marketlab.core.virtualledger.LedgerAccountCreationException
import com.yrika819.marketlab.core.virtualledger.LedgerInputPayload
import com.yrika819.marketlab.core.virtualledger.MarketEventResult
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
            val now = Instant.parse("2026-03-01T00:00:00Z")
            ledger.onMarketEvent(
                MarketDataEvent.ConnectionChanged(
                    state = ConnectionState.CONNECTING,
                    source = QuoteSource.Synthetic("cas-account", 1L),
                    pair = CurrencyPair.of("USD", "JPY"),
                    sessionId = "cas-session",
                    eventOrdinal = 0,
                    at = now,
                    elapsedNanos = 10,
                ),
                now,
                10,
                now,
            )
            val revisionTwo = ledger.snapshot()
            assertEquals(2L, revisionTwo.commitRevision)
            assertTrue(storeB.commit(1, revisionTwo) is LedgerCommitOutcome.Conflict)
            assertTrue(storeB.commit(null, revisionOne) is LedgerCommitOutcome.Conflict)
            assertEquals(revisionTwo, storeB.load("cas-account"))
            assertThrows(LedgerAccountCreationException::class.java) {
                VirtualLedger(
                    "cas-account",
                    VirtualInstrument(CurrencyPair.of("USD", "JPY"), BigDecimal("0.001")),
                    BigDecimal("100000"),
                    snapshotCommitter = storeB,
                )
            }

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
}
