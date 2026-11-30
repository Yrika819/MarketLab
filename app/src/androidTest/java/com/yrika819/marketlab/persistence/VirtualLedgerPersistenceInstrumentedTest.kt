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
                val ledger = store.restoreLedger(
                    "room-reopen-test",
                    VirtualInstrument(pair, BigDecimal("0.001")),
                )!!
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

            val haltedRevisionTwo = revisionOne.copy(halted = true, commitRevision = 2)
            assertEquals(LedgerCommitOutcome.Committed(2), storeA.commit(1, haltedRevisionTwo))
            val staleClearHalt = revisionOne.copy(halted = false, commitRevision = 2)
            assertTrue(storeB.commit(1, staleClearHalt) is LedgerCommitOutcome.Conflict)
            assertTrue(storeB.commit(null, revisionOne) is LedgerCommitOutcome.Conflict)
            assertTrue(storeB.load("cas-account")!!.halted)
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
