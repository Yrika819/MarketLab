package com.yrika819.marketlab.persistence

import android.content.Context
import android.os.Process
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
import com.yrika819.marketlab.core.virtualledger.stableType
import java.math.BigDecimal
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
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
        requireRunStage("prepare")
        val accountId = accountId("portfolio")
        createScenario(accountId)
        val db = database(accountId)
        try {
            val snapshot = RoomLedgerSnapshotCommitter(db).load(accountId)!!
            writeEvidence("prepare", accountId, snapshot)
        } finally {
            db.close()
        }
    }

    @Test
    fun restoreAfterProcessDeathAndResumeSyntheticSession() {
        requireRunStage("restart")
        val accountId = accountId("portfolio")
        val priorProcess = readEvidence("prepare", accountId)
        assertNewProcess(priorProcess, "normal restore")
        val database = database(accountId)
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            val before = store.load(accountId)!!
            assertEquals(priorProcess.getLong("commitRevision"), before.commitRevision)
            assertEquals(priorProcess.getLong("inputSequence"), before.inputJournal.last().sequence)
            val restored = store.restoreLedger(accountId)!!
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

            feedNewSyntheticSession(restored, "normal-restore")
            assertEquals(OrderStatus.FILLED, restored.snapshot().orders.single { it.order.orderId == "post-restart-open" }.status)
            val afterFreshSession = restored.snapshot()
            assertTrue(VirtualLedger.replay(afterFreshSession).valid)
            assertTrue(restored.audit().valid)
            writeEvidence("restart-completed", accountId, afterFreshSession)
        } finally {
            database.close()
        }
    }

    @Test
    fun prepareInterruptedRecoverySnapshot() {
        requireRunStage("interrupt-prepare")
        val accountId = accountId("interrupted")
        createScenario(accountId)
        val db = database(accountId)
        try {
            val snapshot = RoomLedgerSnapshotCommitter(db).load(accountId)!!
            writeEvidence("interrupt-prepare", accountId, snapshot)
        } finally {
            db.close()
        }
    }

    @Test
    fun pauseAfterRecoveryStartForHostProcessTermination() {
        requireRunStage("interrupt")
        val accountId = accountId("interrupted")
        android.util.Log.i("MarketLabRecovery", "HOST_INTERRUPT_STAGE_ENTER run=${runId()} account=$accountId pid=${Process.myPid()}")
        val previousProcess = readEvidence("interrupt-prepare", accountId)
        assertNewProcess(previousProcess, "interrupted recovery start")
        val pid = Process.myPid()
        val startTicks = processStartTicks(pid)
        val db = database(accountId)
        val store = RoomLedgerSnapshotCommitter.withFaultInjector(db) { boundary ->
            if (boundary == LedgerCommitBoundary.AFTER_TRANSACTION_COMMIT) {
                android.util.Log.i("MarketLabRecovery", "RECOVERY_COMMIT_BOUNDARY_ENTER run=${runId()} account=$accountId pid=$pid")
                // Reopen the database through an independent Room instance after commit. This
                // proves the RecoveryStarted row is durable before the test process is killed.
                val verificationDb = database(accountId)
                val snapshot = try {
                    val result = RoomLedgerSnapshotCommitter(verificationDb).loadResult(accountId)
                    assertTrue("committed recovery checkpoint is not independently readable: $result",
                        result is LedgerAccountLoadResult.Loaded)
                    (result as LedgerAccountLoadResult.Loaded).snapshot
                } finally {
                    verificationDb.close()
                }
                android.util.Log.i("MarketLabRecovery", "RECOVERY_COMMIT_INDEPENDENT_READ_OK run=${runId()} account=$accountId")
                val record = snapshot.inputJournal.lastOrNull()
                val recovery = record?.payload as? com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted
                if (recovery != null) {
                    assertEquals(snapshot.commitRevision, record.sequence)
                    assertEquals(snapshot.lastEventCursor, record.context.eventCursor)
                    assertEquals(record.context.executionGeneration, record.context.eventCursor?.executionGeneration)
                    assertTrue("recovery ID must bind this unique account/run: ${recovery.recoveryId}",
                        recovery.recoveryId.contains(runId()))
                    writeEvidence(
                        stage = "recovery-start-committed",
                        accountId = accountId,
                        snapshot = snapshot,
                        pid = pid,
                        processStart = startTicks,
                        recoveryId = recovery.recoveryId,
                        recoveryGeneration = requireNotNull(record.context.executionGeneration) {
                            "RecoveryStarted input lacks execution generation"
                        },
                    )
                    android.util.Log.i("MarketLabRecovery", "RECOVERY_MARKER_PUBLISHED run=${runId()} account=$accountId pid=$pid")
                    android.util.Log.i("MarketLabRecovery", "MARKETLAB_RECOVERY_START_COMMITTED run=${runId()} account=$accountId pid=$pid revision=${snapshot.commitRevision} sequence=${record.sequence}")
                    // Keep the target alive at the exact post-commit/pre-memory-update boundary.
                    // The host verifies this PID is still running, then explicitly force-stops
                    // the app and records that intentional termination separately from a crash.
                    android.util.Log.i("MarketLabRecovery", "RECOVERY_WAITING_FOR_HOST_TERMINATION run=${runId()} pid=$pid")
                    check(CountDownLatch(1).await(240, TimeUnit.SECONDS)) {
                        "host did not terminate the process at the committed recovery boundary"
                    }
                }
            }
        }
        store.restoreLedger(accountId)
        db.close()
        throw AssertionError("recovery did not pause after its durable RecoveryStarted input")
    }

    @Test
    fun resumeRecoveryAfterSecondProcessDeath() {
        requireRunStage("resume")
        val accountId = accountId("interrupted")
        val committedEvidence = readEvidence("recovery-start-committed", accountId)
        assertNewProcess(committedEvidence, "interrupted recovery resume")
        val database = database(accountId)
        try {
            val store = RoomLedgerSnapshotCommitter(database)
            val snapshot = store.load(accountId)!!
            val recoveryStarted = snapshot.inputJournal.last()
            assertTrue(recoveryStarted.payload is com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted)
            assertEquals(committedEvidence.getLong("commitRevision"), snapshot.commitRevision)
            assertEquals(committedEvidence.getLong("inputSequence"), recoveryStarted.sequence)
            assertEquals(committedEvidence.getJSONArray("settlementEventIds").toString(), settlementsJson(snapshot).toString())
            assertEquals(committedEvidence.getJSONArray("pendingOrders").toString(), pendingOrdersJson(snapshot).toString())
            assertEquals(committedEvidence.getString("recoveryId"),
                (recoveryStarted.payload as com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted).recoveryId)
            assertEquals(committedEvidence.getString("cashBalanceJpy"), snapshot.cashBalanceJpy.toPlainString())
            assertEquals(committedEvidence.getJSONArray("lots").toString(), lotsJson(snapshot).toString())

            val recoveryId = (recoveryStarted.payload as com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryStarted).recoveryId
            val restored = store.restoreLedger(accountId)!!
            val recovered = restored.snapshot()
            assertEquals(OrderStatus.CANCELLED, recovered.orders.single { it.order.orderId == "pending-limit" }.status)
            assertEquals(OrderStatus.CANCELLED, recovered.orders.single { it.order.orderId == "pending-stop" }.status)
            assertEquals(committedEvidence.getString("cashBalanceJpy"), recovered.cashBalanceJpy.toPlainString())
            assertEquals(committedEvidence.getJSONArray("lots").toString(), lotsJson(recovered).toString())
            assertEquals(committedEvidence.getJSONArray("settlementEventIds").toString(), settlementsJson(recovered).toString())
            assertTrue("recovery must cancel every order carried by the stale session", pendingOrdersJson(recovered).length() == 0)
            val recoveryCancellations = recovered.inputJournal.mapNotNull {
                it.payload as? com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryCancellation
            }.filter { it.recoveryId == recoveryId }
            assertEquals(2, recoveryCancellations.size)
            assertEquals(2, recoveryCancellations.map { it.commandId }.distinct().size)
            val completed = recovered.inputJournal.mapNotNull {
                it.payload as? com.yrika819.marketlab.core.virtualledger.LedgerInputPayload.RecoveryCompleted
            }.single { it.recoveryId == recoveryId }
            assertEquals(recoveryId, completed.recoveryId)
            assertTrue(restored.audit().valid)
            assertTrue(VirtualLedger.replay(recovered).valid)
            assertTrue(restored.accountValuation(Instant.parse("2026-06-01T00:01:00Z"), Long.MAX_VALUE) is
                com.yrika819.marketlab.core.virtualledger.AccountValuation.Unavailable)
            feedNewSyntheticSession(restored, "interrupted-resume")
            assertEquals(OrderStatus.FILLED, restored.snapshot().orders.single { it.order.orderId == "post-restart-open" }.status)
            assertTrue(VirtualLedger.replay(restored.snapshot()).valid)
            assertTrue(restored.audit().valid)
            writeEvidence("resume-completed", accountId, restored.snapshot(), recoveryId = recoveryId)
        } finally {
            database.close()
        }
    }

    private fun requireRunStage(expected: String) {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("host process stage '$expected' is not selected", arguments.getString("marketlab_process_stage") == expected)
        require(runId().matches(Regex("[A-Za-z0-9._-]{1,100}"))) { "invalid Formal run ID" }
        require(apiLevel() in setOf("26", "36")) { "unsupported Formal API: ${apiLevel()}" }
    }

    private fun runId(): String = requireNotNull(InstrumentationRegistry.getArguments().getString("marketlab_formal_run_id"))
    private fun apiLevel(): String = requireNotNull(InstrumentationRegistry.getArguments().getString("marketlab_api_level"))
    private fun accountId(scenario: String) = "formal-$scenario-${runId()}"
    private fun evidenceName(stage: String) = "marketlab-formal-${runId()}-$stage.json"

    private fun assertNewProcess(previous: JSONObject, label: String) {
        assertEquals(runId(), previous.getString("testRunId"))
        assertEquals(apiLevel(), previous.getString("apiLevel"))
        assertNotEquals("$label must run under a new PID", previous.getInt("pid"), Process.myPid())
        assertNotEquals("$label must have a distinct process start identity", previous.getString("processStartTicks"), processStartTicks(Process.myPid()))
        assertEquals("$label must stay on the same emulator boot", previous.getString("bootId"), bootId())
    }

    private fun readEvidence(stage: String, accountId: String): JSONObject {
        val evidence = JSONObject(targetContext.openFileInput(evidenceName(stage)).bufferedReader().use { it.readText() })
        assertEquals(runId(), evidence.getString("testRunId"))
        assertEquals(apiLevel(), evidence.getString("apiLevel"))
        assertEquals(stage, evidence.getString("stage"))
        assertEquals(accountId, evidence.getString("accountId"))
        return evidence
    }

    private fun writeEvidence(
        stage: String,
        accountId: String,
        snapshot: com.yrika819.marketlab.core.virtualledger.LedgerSnapshot,
        pid: Int = Process.myPid(),
        processStart: String = processStartTicks(pid),
        recoveryId: String? = null,
        recoveryGeneration: Long? = null,
    ) {
        val evidence = JSONObject()
            .put("testRunId", runId())
            .put("githubRunId", InstrumentationRegistry.getArguments().getString("marketlab_github_run_id", "local"))
            .put("runAttempt", InstrumentationRegistry.getArguments().getString("marketlab_run_attempt", "1"))
            .put("headSha", InstrumentationRegistry.getArguments().getString("marketlab_head_sha", "local"))
            .put("apiLevel", apiLevel())
            .put("stage", stage)
            .put("accountId", accountId)
            .put("pid", pid)
            .put("processStartTicks", processStart)
            .put("bootId", bootId())
            .put("commitRevision", snapshot.commitRevision)
            .put("inputSequence", snapshot.inputJournal.last().sequence)
            .put("inputPayloadType", snapshot.inputJournal.last().payload.stableType())
            .put("executionGeneration", snapshot.lastEventCursor?.executionGeneration ?: 0L)
            .put("cashBalanceJpy", snapshot.cashBalanceJpy.toPlainString())
            .put("lots", lotsJson(snapshot))
            .put("settlementEventIds", settlementsJson(snapshot))
            .put("pendingOrders", pendingOrdersJson(snapshot))
            .put("halted", snapshot.halted)
        if (recoveryId != null) evidence.put("recoveryId", recoveryId)
        if (recoveryGeneration != null) evidence.put("recoveryGeneration", recoveryGeneration)
        val evidenceFile = File(targetContext.filesDir, evidenceName(stage))
        val pendingFile = File(targetContext.filesDir, "${evidenceFile.name}.tmp")
        targetContext.openFileOutput(pendingFile.name, Context.MODE_PRIVATE).use { output ->
            output.write(evidence.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(pendingFile.renameTo(evidenceFile)) { "cannot publish complete Formal marker for stage=$stage" }
    }

    private fun lotsJson(snapshot: com.yrika819.marketlab.core.virtualledger.LedgerSnapshot) = JSONArray().apply {
        snapshot.lots.sortedBy { it.lotId }.forEach { lot ->
            put(JSONObject()
                .put("lotId", lot.lotId)
                .put("side", lot.side.name)
                .put("remainingQuantity", lot.remainingQuantity.toPlainString())
                .put("entryPrice", lot.entryPrice.toPlainString()))
        }
    }

    private fun settlementsJson(snapshot: com.yrika819.marketlab.core.virtualledger.LedgerSnapshot) = JSONArray().apply {
        snapshot.entries.filterIsInstance<com.yrika819.marketlab.core.virtualledger.LedgerEntry.Settlement>()
            .forEach { put(it.eventId) }
    }

    private fun pendingOrdersJson(snapshot: com.yrika819.marketlab.core.virtualledger.LedgerSnapshot) = JSONArray().apply {
        snapshot.orders.filter { it.status in setOf(OrderStatus.ACCEPTED, OrderStatus.WORKING, OrderStatus.TRIGGERED) }
            .sortedBy { it.acceptanceOrdinal }
            .forEach { put(it.order.orderId) }
    }

    private fun processStartTicks(pid: Int): String {
        val stat = File("/proc/$pid/stat").readText()
        val closeParen = stat.lastIndexOf(')')
        require(closeParen > 0) { "cannot parse process stat for pid=$pid" }
        return stat.substring(closeParen + 1).trim().split(Regex("\\s+"))[19]
    }

    private fun bootId(): String = requireNotNull(
        InstrumentationRegistry.getArguments().getString("marketlab_boot_id")
    ) { "host did not provide the observed emulator boot identity" }.also {
        require(it.isNotBlank()) { "host provided an empty emulator boot identity" }
    }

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

    private fun feedNewSyntheticSession(ledger: VirtualLedger, scenario: String) {
        val pair = ledger.instrument.pair
        val base = Instant.parse("2026-06-01T00:02:00Z")
        val session = "session-${runId()}-$scenario"
        val source = QuoteSource.Synthetic("process-recovery-${runId()}", 99L)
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
