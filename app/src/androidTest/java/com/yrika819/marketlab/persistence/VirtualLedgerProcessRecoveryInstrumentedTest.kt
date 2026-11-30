package com.yrika819.marketlab.persistence

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yrika819.marketlab.core.marketdata.ConnectionState
import com.yrika819.marketlab.core.marketdata.CurrencyPair
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import com.yrika819.marketlab.core.marketdata.MarketQuote
import com.yrika819.marketlab.core.marketdata.MarketStatus
import com.yrika819.marketlab.core.marketdata.QuoteSource
import com.yrika819.marketlab.core.virtualledger.LedgerResult
import com.yrika819.marketlab.core.virtualledger.OrderAction
import com.yrika819.marketlab.core.virtualledger.OrderStatus
import com.yrika819.marketlab.core.virtualledger.PositionSide
import com.yrika819.marketlab.core.virtualledger.VirtualInstrument
import com.yrika819.marketlab.core.virtualledger.VirtualLedger
import com.yrika819.marketlab.core.virtualledger.VirtualOrder
import com.yrika819.marketlab.core.virtualledger.VirtualOrderKind
import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Host-driven stages let Formal terminate and relaunch the actual app process between steps. */
@RunWith(AndroidJUnit4::class)
class VirtualLedgerProcessRecoveryInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val targetContext get() = instrumentation.targetContext

    @Test
    fun prepareProcessDeathSnapshot() {
        requireStage("prepare")
        createScenario("process-death-account")
        rememberPid("process-death-pid", android.os.Process.myPid())
    }

    @Test
    fun restoreAfterProcessDeathAndResumeSyntheticSession() {
        requireStage("restart")
        val oldPid = rememberedPid("process-death-pid")
        assertNotEquals("target process must have been replaced by the host runner", oldPid, android.os.Process.myPid())
        val database = database("process-death-account")
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            val before = store.load("process-death-account")!!
            val restored = store.restoreLedger("process-death-account")!!
            val recovered = restored.snapshot()
            assertEquals(before.cashBalanceJpy, recovered.cashBalanceJpy)
            assertEquals(before.lots, recovered.lots)
            assertEquals(before.entries.filter { it is com.yrika819.marketlab.core.virtualledger.LedgerEntry.Settlement },
                recovered.entries.filter { it is com.yrika819.marketlab.core.virtualledger.LedgerEntry.Settlement })
            assertEquals(OrderStatus.CANCELLED, recovered.orders.single { it.order.orderId == "pending-limit" }.status)
            assertEquals(OrderStatus.CANCELLED, recovered.orders.single { it.order.orderId == "pending-stop" }.status)
            assertEquals(OrderStatus.CANCELLED, recovered.orders.single { it.order.orderId == "cancelled-before-restart" }.status)
            assertEquals(OrderStatus.EXPIRED, recovered.orders.single { it.order.orderId == "expired-before-restart" }.status)
            assertEquals(BigDecimal("3000"), recovered.lots.single { it.side == PositionSide.LONG }.remainingQuantity)
            assertEquals(BigDecimal("1000"), recovered.lots.single { it.side == PositionSide.SHORT }.remainingQuantity)
            assertTrue(restored.audit().valid)
            assertTrue(VirtualLedger.replay(recovered).valid)
            assertTrue(restored.accountValuation(Instant.parse("2026-06-01T00:01:00Z"), Long.MAX_VALUE) is
                com.yrika819.marketlab.core.virtualledger.AccountValuation.Unavailable)

            feedNewSyntheticSession(restored)
            assertEquals(OrderStatus.FILLED, restored.snapshot().orders.single { it.order.orderId == "post-restart-open" }.status)
            assertTrue(VirtualLedger.replay(restored.snapshot()).valid)
        } finally {
            database.close()
        }
    }

    @Test
    fun prepareInterruptedRecoverySnapshot() {
        requireStage("interrupt-prepare")
        createScenario("interrupted-recovery-account")
    }

    @Test
    fun pauseAfterRecoveryStartForHostProcessTermination() {
        requireStage("interrupt")
        val pid = android.os.Process.myPid()
        rememberPid("interrupted-recovery-pid", pid)
        val database = database("interrupted-recovery-account")
        val store = RoomLedgerSnapshotCommitter.withFaultInjector(database) { boundary ->
            if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                val snapshot = RoomLedgerSnapshotCommitter(database).load("interrupted-recovery-account")!!
                if (snapshot.inputJournal.last().payload is com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted) {
                    android.util.Log.i("MarketLabRecovery", "MARKETLAB_RECOVERY_START_COMMITTED pid=$pid; terminating target process")
                    // Kill the target after SQLite commit but before VirtualLedger publishes the
                    // candidate in memory. Blocking here can trigger an Android ANR and obscure
                    // the intended durable-commit/process-death boundary.
                    android.os.Process.killProcess(pid)
                }
            }
        }
        store.restoreLedger("interrupted-recovery-account")
        database.close()
        throw AssertionError("recovery did not pause after its durable RecoveryStarted input")
    }

    @Test
    fun resumeRecoveryAfterSecondProcessDeath() {
        requireStage("resume")
        val oldPid = rememberedPid("interrupted-recovery-pid")
        assertNotEquals("interrupted recovery must resume in a new process", oldPid, android.os.Process.myPid())
        val database = database("interrupted-recovery-account")
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            val snapshot = store.load("interrupted-recovery-account")!!
            assertTrue(snapshot.inputJournal.last().payload is com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted)
            val restored = store.restoreLedger("interrupted-recovery-account")!!
            assertEquals(OrderStatus.CANCELLED, restored.snapshot().orders.single { it.order.orderId == "pending-limit" }.status)
            assertEquals(OrderStatus.CANCELLED, restored.snapshot().orders.single { it.order.orderId == "pending-stop" }.status)
            assertTrue(restored.audit().valid)
            assertTrue(VirtualLedger.replay(restored.snapshot()).valid)
            assertTrue(restored.snapshot().inputJournal.any {
                it.payload is com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryCompleted
            })
        } finally {
            database.close()
        }
    }

    private fun requireStage(expected: String) {
        assumeTrue("host process stage '$expected' is not selected", InstrumentationRegistry.getArguments().getString("marketlab_process_stage") == expected)
    }

    private fun rememberPid(key: String, pid: Int) {
        targetContext.getSharedPreferences("marketlab-process-recovery-test", Context.MODE_PRIVATE)
            .edit().putInt(key, pid).commit()
    }

    private fun rememberedPid(key: String): Int = targetContext
        .getSharedPreferences("marketlab-process-recovery-test", Context.MODE_PRIVATE)
        .getInt(key, -1)
        .also { assertTrue("missing recorded process ID for $key", it > 0) }

    private fun database(name: String) = Room.databaseBuilder(targetContext, VirtualLedgerDatabase::class.java, "$name.db")
        .allowMainThreadQueries()
        .build()

    private fun createScenario(accountId: String) {
        targetContext.deleteDatabase("$accountId.db")
        val database = database(accountId)
        try {
            val pair = CurrencyPair.of("EUR", "JPY")
            val instrument = VirtualInstrument(pair, BigDecimal("0.001"))
            val ledger = VirtualLedger(accountId, instrument, BigDecimal("1000000"), snapshotCommitter = RoomLedgerSnapshotCommitter(database))
            val feed = SyntheticFeed(ledger, pair, "process-session")
            feed.connect()
            feed.quote("150.000", "150.002")

            assertTrue(feed.accept(open("portfolio-long", "5000", PositionSide.LONG)) is LedgerResult.Accepted)
            feed.quote("150.002", "150.004")
            assertEquals(OrderStatus.FILLED, ledger.snapshot().orders.single { it.order.orderId == "portfolio-long" }.status)

            assertTrue(feed.accept(close("portfolio-partial-close", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
            feed.quote("150.122", "150.124")
            assertEquals(BigDecimal("3000"), ledger.snapshot().lots.single { it.side == PositionSide.LONG }.remainingQuantity)
            assertTrue(ledger.snapshot().entries.any { it is com.yrika819.marketlab.core.virtualledger.LedgerEntry.Settlement })

            assertTrue(feed.accept(open("portfolio-short", "1000", PositionSide.SHORT)) is LedgerResult.Accepted)
            feed.quote("150.120", "150.122")
            assertEquals(OrderStatus.FILLED, ledger.snapshot().orders.single { it.order.orderId == "portfolio-short" }.status)

            assertTrue(feed.accept(open("pending-limit", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
            assertTrue(feed.accept(open("pending-stop", "1000", PositionSide.SHORT, VirtualOrderKind.STOP, "149.000")) is LedgerResult.Accepted)
            assertTrue(feed.accept(open("cancelled-before-restart", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
            assertTrue(ledger.cancelOrder("cancelled-before-restart", "cancel-before-restart", feed.now, requireNotNull(ledger.currentEventCursor())) is LedgerResult.Cancelled)
            val expires = feed.now.plusSeconds(10)
            assertTrue(feed.accept(open("expired-before-restart", "1000", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", expires)) is LedgerResult.Accepted)
            assertTrue(ledger.advanceVirtualTime("expire-before-restart", expires, requireNotNull(ledger.currentEventCursor())) is LedgerResult.Expired)
            assertEquals(OrderStatus.WORKING, ledger.snapshot().orders.single { it.order.orderId == "pending-limit" }.status)
            assertEquals(OrderStatus.WORKING, ledger.snapshot().orders.single { it.order.orderId == "pending-stop" }.status)
            assertTrue(ledger.audit().valid)
            assertTrue(VirtualLedger.replay(ledger.snapshot()).valid)
        } finally {
            database.close()
        }
    }

    private fun feedNewSyntheticSession(ledger: VirtualLedger) {
        val pair = ledger.instrument.pair
        val base = Instant.parse("2026-06-01T00:02:00Z")
        val session = "post-restart-session"
        val source = QuoteSource.Synthetic("process-recovery", 99L)
        var ordinal = 0L
        var elapsed = 1_000_000_000L
        fun apply(event: MarketDataEvent, time: Instant) {
            assertTrue(ledger.onMarketEvent(event, time, elapsed, time) is com.yrika819.marketlab.core.virtualledger.MarketEventResult.Applied)
        }
        apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, session, ordinal++, base, elapsed), base)
        elapsed += 1_000_000_000L
        apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, session, ordinal++, base.plusSeconds(1), elapsed), base.plusSeconds(1))
        elapsed += 1_000_000_000L
        apply(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, pair, session, ordinal++, base.plusSeconds(2), elapsed), base.plusSeconds(2))
        elapsed += 1_000_000_000L
        apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, session, ordinal++, base.plusSeconds(3), elapsed), base.plusSeconds(3))
        elapsed += 1_000_000_000L
        val quoteTime = base.plusSeconds(4)
        val quote = MarketQuote.create(pair, BigDecimal("150.000"), BigDecimal("150.002"), quoteTime, quoteTime, elapsed, source,
            sequence = 1, marketStatus = MarketStatus.OPEN, priceIncrement = ledger.instrument.priceIncrement,
            generatedAt = quoteTime, sessionId = session, eventOrdinal = ordinal++)
        apply(MarketDataEvent.QuoteReceived(quote), quoteTime)
        val acceptAt = quoteTime.plusSeconds(1)
        elapsed += 1_000_000_000L
        val accepted = ledger.acceptOrder(open("post-restart-open", "1", PositionSide.LONG), acceptAt, elapsed, acceptAt)
        assertTrue("post-restart synthetic order was not accepted: $accepted", accepted is LedgerResult.Accepted)
        elapsed += 1_000_000_000L
        val fillTime = acceptAt.plusSeconds(1)
        val fillQuote = MarketQuote.create(pair, BigDecimal("150.003"), BigDecimal("150.005"), fillTime, fillTime, elapsed, source,
            sequence = 2, marketStatus = MarketStatus.OPEN, priceIncrement = ledger.instrument.priceIncrement,
            generatedAt = fillTime, sessionId = session, eventOrdinal = ordinal)
        assertTrue(ledger.onMarketEvent(MarketDataEvent.QuoteReceived(fillQuote), fillTime, elapsed, fillTime) is
            com.yrika819.marketlab.core.virtualledger.MarketEventResult.Applied)
    }

    private fun open(id: String, quantity: String, side: PositionSide, kind: VirtualOrderKind = VirtualOrderKind.MARKET,
        trigger: String? = null, expiresAt: Instant? = null) = VirtualOrder(
        id, CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, side, BigDecimal(quantity), kind, trigger?.let(::BigDecimal), expiresAt,
    )

    private fun close(id: String, quantity: String, side: PositionSide) = VirtualOrder(
        id, CurrencyPair.of("EUR", "JPY"), OrderAction.CLOSE, side, BigDecimal(quantity),
    )

    private class SyntheticFeed(private val ledger: VirtualLedger, private val pair: CurrencyPair, private val session: String) {
        private val source = QuoteSource.Synthetic("process-recovery", 41L)
        private var ordinal = 0L
        private var elapsed = 0L
        private var sequence = 0L
        var now = Instant.parse("2026-05-01T00:00:00Z")
            private set

        private fun nextTime(): Instant {
            now = now.plusSeconds(1)
            elapsed += 1_000_000_000L
            return now
        }

        private fun apply(event: MarketDataEvent, at: Instant) {
            val result = ledger.onMarketEvent(event, at, elapsed, at)
            assertTrue("synthetic setup event not applied: $result", result is com.yrika819.marketlab.core.virtualledger.MarketEventResult.Applied)
        }

        fun connect() {
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, session, ordinal++, nextTime(), elapsed), now)
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, session, ordinal++, nextTime(), elapsed), now)
            apply(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, pair, session, ordinal++, nextTime(), elapsed), now)
            apply(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, session, ordinal++, nextTime(), elapsed), now)
        }

        fun quote(bid: String, ask: String) {
            val at = nextTime()
            val quote = MarketQuote.create(pair, BigDecimal(bid), BigDecimal(ask), at, at, elapsed, source,
                sequence = ++sequence, marketStatus = MarketStatus.OPEN, priceIncrement = ledger.instrument.priceIncrement,
                generatedAt = at, sessionId = session, eventOrdinal = ordinal++)
            apply(MarketDataEvent.QuoteReceived(quote), at)
        }

        fun accept(order: VirtualOrder): LedgerResult = ledger.acceptOrder(order, now, elapsed, now)
    }
}
