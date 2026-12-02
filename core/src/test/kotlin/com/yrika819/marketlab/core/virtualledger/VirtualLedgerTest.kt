package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.time.Instant

private fun bd(value: String) = BigDecimal(value)

class VirtualLedgerTest {
    private class Harness(
        val initialBalance: BigDecimal = bd("1000"),
        val pair: CurrencyPair = CurrencyPair.of("EUR", "JPY"),
        val source: QuoteSource = QuoteSource.Synthetic("golden", 42L),
        val session: String = "session-1",
        val priceIncrement: BigDecimal = bd("0.001"),
        committer: LedgerSnapshotCommitter? = null,
    ) {
        val ledger = VirtualLedger("account-1", VirtualInstrument(pair, priceIncrement), initialBalance, snapshotCommitter = committer)
        val marketTime = Instant.parse("2025-01-02T10:00:00Z")
        private var ordinal = 0L
        private var sequence = 0L
        private var elapsed = 1_000_000_000L
        private var lastQuote: MarketQuote? = null
        private val quoteHistory = mutableListOf<MarketQuote>()

        init {
            connection(ConnectionState.CONNECTING)
            connection(ConnectionState.CONNECTED_NO_DATA)
            marketStatus(MarketStatus.OPEN)
            connection(ConnectionState.CONNECTED)
            quote("149.999", "150.001")
        }

        fun accept(
            order: VirtualOrder,
            at: Instant = marketTime,
            elapsedNanos: Long = elapsed,
            virtualAt: Instant = at,
        ) = ledger.acceptOrder(order, at, elapsedNanos, virtualAt)

        fun quote(bid: String, ask: String, at: Instant = marketTime, sessionId: String = session): MarketEventResult {
            ordinal += 1
            sequence += 1
            elapsed += 1_000_000_000L
            val quote = MarketQuote.create(
                pair = pair,
                bid = bd(bid),
                ask = bd(ask),
                marketTime = at,
                generatedAt = at,
                receivedAt = at,
                receivedElapsedNanos = elapsed,
                source = source,
                sequence = sequence,
                sessionId = sessionId,
                eventOrdinal = ordinal,
                marketStatus = MarketStatus.OPEN,
                priceIncrement = priceIncrement,
            )
            lastQuote = quote
            quoteHistory += quote
            return ledger.onMarketEvent(MarketDataEvent.QuoteReceived(quote), at, elapsed, at)
        }

        fun replayLastQuote(): MarketEventResult {
            val quote = requireNotNull(lastQuote)
            return ledger.onMarketEvent(MarketDataEvent.QuoteReceived(quote), quote.receivedAt, quote.receivedElapsedNanos, quote.marketTime ?: quote.receivedAt)
        }

        fun replayQuote(index: Int): MarketEventResult {
            val quote = quoteHistory[index]
            return ledger.onMarketEvent(MarketDataEvent.QuoteReceived(quote), quote.receivedAt, quote.receivedElapsedNanos, quote.marketTime ?: quote.receivedAt)
        }

        fun gap(reason: GapReason = GapReason.MISSING_UPDATE): MarketEventResult {
            ordinal += 1
            elapsed += 1_000_000_000L
            return ledger.onMarketEvent(
                MarketDataEvent.Gap(source, pair, session, ordinal, marketTime, elapsed, reason),
                marketTime,
                elapsed,
                marketTime,
            )
        }

        fun marketStatus(status: MarketStatus, sessionId: String = session) {
            ordinal += 1
            elapsed += 1_000_000_000L
            ledger.onMarketEvent(
                MarketDataEvent.MarketStatusChanged(status, source, pair, sessionId, ordinal, marketTime, elapsed),
                marketTime,
                elapsed,
                marketTime,
            )
        }

        fun connection(state: ConnectionState, sessionId: String = session) {
            ordinal += 1
            elapsed += 1_000_000_000L
            if (state == ConnectionState.CONNECTING && sessionId != session) ordinal = 1L
            ledger.onMarketEvent(
                MarketDataEvent.ConnectionChanged(state, source, pair, sessionId, ordinal, marketTime, elapsed),
                marketTime,
                elapsed,
                marketTime,
            )
        }

        fun currentElapsed() = elapsed
        fun currentOrdinal() = ordinal
        fun currentCursor() = requireNotNull(ledger.currentEventCursor())
    }

    @Test
    fun quantityMustBePositiveWholeBaseUnits() {
        assertTrue(VirtualOrder("scale", CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, PositionSide.LONG, bd("1.0")).quantity.compareTo(bd("1")) == 0)
        assertThrows(IllegalArgumentException::class.java) {
            VirtualOrder("fraction", CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, PositionSide.LONG, bd("1.5"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            VirtualOrder("zero", CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, PositionSide.LONG, bd("0"))
        }
    }

    @Test
    fun longUsesAskToOpenBidToCloseAndRoundsOneSettlementHalfUp() {
        val h = Harness()
        val open = open("long", "500", PositionSide.LONG)
        assertTrue(h.accept(open) is LedgerResult.Accepted)
        assertEquals(listOf("long"), applied(h.quote("150.001", "150.003")).filledOrderIds)
        assertEquals(bd("150.003"), h.ledger.snapshot().lots.single().entryPrice)
        assertEquals(ExecutionPriceSide.ASK, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().first().priceSide)

        assertTrue(h.accept(close("close-long", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        assertEquals(listOf("close-long"), applied(h.quote("150.004", "150.006")).filledOrderIds)

        val result = h.ledger.snapshot()
        val settlement = result.entries.filterIsInstance<LedgerEntry.Settlement>().single()
        assertEquals(bd("0.500"), settlement.unroundedAmount)
        assertEquals(bd("1"), settlement.roundedAmount)
        assertEquals(bd("1001"), result.cashBalanceJpy)
        assertEquals(bd("150.004"), result.entries.filterIsInstance<LedgerEntry.Fill>().last().price)
        assertEquals(ExecutionPriceSide.BID, result.entries.filterIsInstance<LedgerEntry.Fill>().last().priceSide)
        assertEquals("JPY-HALF_UP-SETTLEMENT-EVENT-v1", settlement.roundingRuleVersion)
    }

    @Test
    fun shortUsesBidToOpenAskToCloseAndDoesNotSubtractSpreadTwice() {
        val h = Harness()
        assertTrue(h.accept(open("short", "500", PositionSide.SHORT)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertEquals(bd("150.001"), h.ledger.snapshot().lots.single().entryPrice)
        assertEquals(ExecutionPriceSide.BID, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().first().priceSide)
        assertTrue(h.accept(close("cover", "500", PositionSide.SHORT)) is LedgerResult.Accepted)
        applied(h.quote("149.997", "149.999"))

        val entries = h.ledger.snapshot().entries
        assertEquals(bd("149.999"), entries.filterIsInstance<LedgerEntry.Fill>().last().price)
        assertEquals(ExecutionPriceSide.ASK, entries.filterIsInstance<LedgerEntry.Fill>().last().priceSide)
        assertEquals(bd("1.000"), entries.filterIsInstance<LedgerEntry.Settlement>().single().unroundedAmount)
        assertEquals(bd("1001"), h.ledger.snapshot().cashBalanceJpy)
    }

    @Test
    fun fifoPartialCloseAllocatesOldestLotsAndRoundsCombinedSettlementOnce() {
        val h = Harness()
        assertTrue(h.accept(open("lot-a", "250", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.000", "150.002"))
        assertTrue(h.accept(open("lot-b", "250", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("partial", "400", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))

        val snapshot = h.ledger.snapshot()
        val allocations = snapshot.entries.filterIsInstance<LedgerEntry.Allocation>()
        assertEquals(2, allocations.size)
        assertEquals(snapshot.lots[0].lotId, allocations[0].lotId)
        assertEquals(snapshot.lots[1].lotId, allocations[1].lotId)
        assertEquals(bd("250"), allocations[0].quantity)
        assertEquals(bd("150"), allocations[1].quantity)
        assertEquals(bd("0.650"), allocations.fold(BigDecimal.ZERO) { sum, row -> sum.add(row.unroundedProfitLoss) })
        assertEquals(1, snapshot.entries.filterIsInstance<LedgerEntry.Settlement>().size)
        assertEquals(bd("1"), snapshot.entries.filterIsInstance<LedgerEntry.Settlement>().single().roundedAmount)
        assertEquals(bd("1001"), snapshot.cashBalanceJpy)
        assertEquals(listOf(bd("0"), bd("100")), snapshot.lots.map { it.remainingQuantity })
    }

    @Test
    fun separatePartialCloseEventsRoundSeparatelyAsSpecified() {
        val h = Harness()
        assertTrue(h.accept(open("rounding-lot", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("round-half-a", "250", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))
        assertEquals(bd("1000"), h.ledger.snapshot().cashBalanceJpy) // 0.25 JPY rounds HALF_UP to 0
        assertTrue(h.accept(close("round-half-b", "250", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.005", "150.007"))
        assertEquals(bd("1001"), h.ledger.snapshot().cashBalanceJpy)
        assertEquals(listOf(bd("0.250"), bd("0.500")), h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Settlement>().map { it.unroundedAmount })
        assertEquals(listOf(bd("0"), bd("1")), h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Settlement>().map { it.roundedAmount })
    }

    @Test
    fun negativeHalfYenRoundsAwayFromZeroAndLargePrecisionRemainsExact() {
        val negativeHalf = Harness()
        assertTrue(negativeHalf.accept(open("negative-half", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(negativeHalf.quote("150.001", "150.003"))
        assertTrue(negativeHalf.accept(close("negative-half-close", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(negativeHalf.quote("150.002", "150.004"))
        val negativeSettlement = negativeHalf.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Settlement>().single()
        assertEquals(bd("-0.500"), negativeSettlement.unroundedAmount)
        assertEquals(bd("-1"), negativeSettlement.roundedAmount)
        assertEquals(bd("999"), negativeHalf.ledger.snapshot().cashBalanceJpy)

        val precise = Harness(priceIncrement = bd("0.00000001"))
        assertTrue(precise.accept(open("large-precise", "100000000000000000000", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(precise.quote("150.00000001", "150.00000002"))
        assertTrue(precise.accept(close("large-precise-close", "100000000000000000000", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(precise.quote("150.00000003", "150.00000004"))
        val exact = precise.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Settlement>().single().unroundedAmount
        assertEquals(0, bd("1000000000000").compareTo(exact))
        assertEquals(bd("1000000001000"), precise.ledger.snapshot().cashBalanceJpy)
    }

    @Test
    fun sameQuoteFillsMultipleOrdersAcceptedBeforeItsEvent() {
        val h = Harness()
        assertTrue(h.accept(open("first", "2", PositionSide.LONG)) is LedgerResult.Accepted)
        assertTrue(h.accept(open("second", "3", PositionSide.SHORT)) is LedgerResult.Accepted)
        val result = applied(h.quote("150.001", "150.003"))
        assertEquals(listOf("first", "second"), result.filledOrderIds)
        assertEquals(2, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().size)
        assertEquals(2, h.ledger.snapshot().lots.size)
    }

    @Test
    fun quoteMustBeAfterAcceptedEventAndMonotonicReceiptEvenAtSameWallTime() {
        val h = Harness()
        val accepted = h.accept(open("causal", "1", PositionSide.LONG)) as LedgerResult.Accepted
        assertEquals(h.currentOrdinal(), accepted.order.acceptedCursor.eventOrdinal)
        val filled = applied(h.quote("150.001", "150.003"))
        assertEquals(listOf("causal"), filled.filledOrderIds)
        val quote = h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().single().quote
        assertEquals(h.marketTime, quote.marketTime)
        assertTrue(quote.eventOrdinal > accepted.order.acceptedCursor.eventOrdinal)
        assertTrue(quote.receivedElapsedNanos > accepted.order.acceptedElapsedNanos)
    }

    @Test
    fun futurePriceBadIncrementAndClockRegressionCannotFillOrConsumeTheValidOrdinal() {
        val h = Harness()
        assertTrue(h.accept(open("valid-after-invalid", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        val nextOrdinal = h.currentOrdinal() + 1
        val elapsed = h.currentElapsed() + 1
        val future = MarketQuote.create(
            pair = h.pair, bid = bd("150.001"), ask = bd("150.003"), marketTime = h.marketTime.plusSeconds(10),
            generatedAt = h.marketTime.plusSeconds(10), receivedAt = h.marketTime.plusSeconds(10), receivedElapsedNanos = elapsed,
            source = h.source, sequence = 2, sessionId = h.session, eventOrdinal = nextOrdinal,
            marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
        )
        assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(future), h.marketTime, elapsed, h.marketTime) is MarketEventResult.Rejected)

        val wrongIncrement = MarketQuote.create(
            pair = h.pair, bid = bd("150.00"), ask = bd("150.01"), marketTime = h.marketTime,
            generatedAt = h.marketTime, receivedAt = h.marketTime, receivedElapsedNanos = elapsed,
            source = h.source, sequence = 2, sessionId = h.session, eventOrdinal = nextOrdinal,
            marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.01"),
        )
        assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(wrongIncrement), h.marketTime, elapsed, h.marketTime) is MarketEventResult.Rejected)
        assertTrue(h.accept(open("clock-regressed", "1", PositionSide.LONG), h.marketTime, h.currentElapsed() - 1) is LedgerResult.Rejected)
        assertEquals(listOf("valid-after-invalid"), applied(h.quote("150.001", "150.003")).filledOrderIds)
    }

    @Test
    fun duplicateFillQuoteCannotPostTwiceAndUnknownTimeDoesNotConsumeLaterOrdinal() {
        val h = Harness()
        assertTrue(h.accept(open("once", "100", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val beforeReplay = h.ledger.snapshot()
        assertTrue(h.replayLastQuote() is MarketEventResult.Ignored)
        assertEquals(beforeReplay, h.ledger.snapshot())

        val unknown = MarketQuote.create(
            pair = h.pair, bid = bd("150.002"), ask = bd("150.004"), marketTime = null,
            generatedAt = null, receivedAt = h.marketTime, receivedElapsedNanos = h.currentElapsed() + 1,
            source = h.source, sequence = 3, sessionId = h.session, eventOrdinal = h.currentOrdinal() + 1,
            marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
        )
        val rejected = h.ledger.onMarketEvent(
            MarketDataEvent.QuoteReceived(unknown), h.marketTime, h.currentElapsed() + 1, h.marketTime,
        )
        assertTrue(rejected is MarketEventResult.Rejected)
        assertEquals(beforeReplay, h.ledger.snapshot())
        assertTrue(applied(h.quote("150.002", "150.004")).filledOrderIds.isEmpty())
    }

    @Test
    fun sameMarketEventKeyWithDifferentPayloadHaltsWithoutSecondPosting() {
        val h = Harness()
        assertTrue(h.accept(open("one-fill", "100", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val before = h.ledger.snapshot()
        val changed = MarketQuote.create(
            pair = h.pair, bid = bd("150.002"), ask = bd("150.004"), marketTime = h.marketTime,
            generatedAt = h.marketTime, receivedAt = h.marketTime, receivedElapsedNanos = h.currentElapsed(),
            source = h.source, sequence = 2, sessionId = h.session, eventOrdinal = h.currentOrdinal(),
            marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
        )
        assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(changed), h.marketTime, h.currentElapsed(), h.marketTime) is MarketEventResult.IntegrityFailure)
        val after = h.ledger.snapshot()
        assertTrue(after.halted)
        assertEquals(before.cashBalanceJpy, after.cashBalanceJpy)
        assertEquals(before.lots, after.lots)
        assertEquals(1, after.entries.filterIsInstance<LedgerEntry.Fill>().size)
    }

    @Test
    fun sameEarlierMarketEventKeyIsIdempotentAfterLaterEvents() {
        val h = Harness()
        applied(h.quote("150.001", "150.003"))
        applied(h.quote("150.002", "150.004"))
        val before = h.ledger.snapshot()
        assertTrue(h.replayQuote(1) is MarketEventResult.Ignored)
        assertEquals(before, h.ledger.snapshot())
    }

    @Test
    fun staleCurrentQuoteIsReevaluatedAndCannotAcceptOrder() {
        val h = Harness()
        val staleAt = h.marketTime.plusSeconds(10)
        val result = h.accept(open("stale", "1", PositionSide.LONG), staleAt, h.currentElapsed() + 10_000_000_000L)
        assertTrue(result is LedgerResult.Rejected)
        assertTrue((result as LedgerResult.Rejected).reason.contains("not fresh"))
        assertTrue(h.ledger.snapshot().orders.isEmpty())
    }

    @Test
    fun gapCancelsOldOrdersAndRecoveryQuoteDoesNotFill() {
        val h = Harness()
        h.accept(open("before-gap", "1", PositionSide.LONG))
        assertTrue(h.gap() is MarketEventResult.Applied)
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single().status)
        assertTrue(applied(h.quote("150.001", "150.003")).filledOrderIds.isEmpty())
        assertTrue(h.accept(open("after-recovery", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        assertEquals(listOf("after-recovery"), applied(h.quote("150.002", "150.004")).filledOrderIds)
    }

    @Test
    fun marketCloseIsExplicitlyUnavailableAndRequiresANewQuoteAfterReopen() {
        val h = Harness()
        h.accept(open("cancel-on-close", "1", PositionSide.LONG))
        h.marketStatus(MarketStatus.CLOSED)
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single().status)
        assertTrue(h.accept(open("closed", "1", PositionSide.LONG)) is LedgerResult.Rejected)
        h.marketStatus(MarketStatus.OPEN)
        assertTrue(h.accept(open("needs-new-quote", "1", PositionSide.LONG)) is LedgerResult.Rejected)
        assertTrue(applied(h.quote("150.001", "150.003")).filledOrderIds.isEmpty())
        assertTrue(h.accept(open("reopened", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        assertEquals(listOf("reopened"), applied(h.quote("150.002", "150.004")).filledOrderIds)
    }

    @Test
    fun sessionChangeCancelsOldOrderAndRejectsOldSessionQuote() {
        val h = Harness()
        h.accept(open("old-session", "1", PositionSide.LONG))
        h.connection(ConnectionState.DISCONNECTED)
        h.connection(ConnectionState.CONNECTING, "session-2")
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single().status)
        val before = h.ledger.snapshot()
        val old = MarketQuote.create(
            pair = h.pair, bid = bd("150.010"), ask = bd("150.012"), marketTime = h.marketTime,
            generatedAt = h.marketTime, receivedAt = h.marketTime, receivedElapsedNanos = h.currentElapsed() + 1,
            source = h.source, sequence = 50, sessionId = "session-1", eventOrdinal = 99,
            marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
        )
        assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(old), h.marketTime, h.currentElapsed() + 1, h.marketTime) is MarketEventResult.Ignored)
        assertEquals(before.cashBalanceJpy, h.ledger.snapshot().cashBalanceJpy)
        assertEquals(before.lots, h.ledger.snapshot().lots)
    }

    @Test
    fun reconnectRequiresFreshQuoteBeforeNewOrderAndThenResumes() {
        val h = Harness()
        h.accept(open("cancel-on-disconnect", "1", PositionSide.LONG))
        h.connection(ConnectionState.DISCONNECTED)
        h.connection(ConnectionState.CONNECTING, "session-2")
        h.connection(ConnectionState.CONNECTED_NO_DATA, "session-2")
        h.marketStatus(MarketStatus.OPEN, "session-2")
        h.connection(ConnectionState.CONNECTED, "session-2")

        assertTrue(applied(h.quote("150.001", "150.003", sessionId = "session-2")).filledOrderIds.isEmpty())
        assertTrue(h.accept(open("post-reconnect", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        assertEquals(listOf("post-reconnect"), applied(h.quote("150.002", "150.004", sessionId = "session-2")).filledOrderIds)
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single { it.order.orderId == "cancel-on-disconnect" }.status)
    }

    @Test
    fun sourceIdentityChangeRequiresGapRecoveryQuoteBeforeOrdersResume() {
        val h = Harness()
        h.connection(ConnectionState.DISCONNECTED)
        val source = QuoteSource.Synthetic("new-process-replay", 99L)
        var time = h.marketTime.plusSeconds(1)
        var elapsed = h.currentElapsed() + 1_000_000_000L
        var ordinal = 0L
        fun event(value: MarketDataEvent) {
            val result = h.ledger.onMarketEvent(value, time, elapsed, time)
            assertTrue("new-source event rejected: $result", result is MarketEventResult.Applied)
            time = time.plusSeconds(1)
            elapsed += 1_000_000_000L
            ordinal++
        }
        event(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, h.pair, "new-session", ordinal, time, elapsed))
        event(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, h.pair, "new-session", ordinal, time, elapsed))
        event(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, h.pair, "new-session", ordinal, time, elapsed))
        event(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, h.pair, "new-session", ordinal, time, elapsed))

        fun quote(sequence: Long, bid: String, ask: String): MarketEventResult {
            val quote = MarketQuote.create(
                pair = h.pair, bid = bd(bid), ask = bd(ask), marketTime = time,
                generatedAt = time, receivedAt = time, receivedElapsedNanos = elapsed,
                source = source, sequence = sequence, sessionId = "new-session", eventOrdinal = ordinal,
                marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
            )
            val result = h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(quote), time, elapsed, time)
            time = time.plusSeconds(1)
            elapsed += 1_000_000_000L
            ordinal++
            return result
        }

        assertTrue(quote(1, "150.001", "150.003") is MarketEventResult.Applied)
        assertTrue("first fresh quote after source switch should clear the gap", h.ledger.acceptOrder(
            open("after-source-switch", "1", PositionSide.LONG), time, elapsed, time,
        ) is LedgerResult.Accepted)
        assertTrue(quote(2, "150.002", "150.004") is MarketEventResult.Applied)
        assertEquals(listOf("after-source-switch"), (quote(3, "150.003", "150.005") as MarketEventResult.Applied).filledOrderIds)
    }

    @Test
    fun closeCannotOverdrawLotsAndMultipleOrdersCommitIndependently() {
        val h = Harness()
        assertTrue(h.accept(open("position", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val tooLarge = h.accept(close("too-large", "501", PositionSide.LONG))
        assertTrue(tooLarge is LedgerResult.Rejected)
        val a = h.accept(close("close-a", "400", PositionSide.LONG))
        val b = h.accept(close("close-b", "400", PositionSide.LONG))
        assertTrue(a is LedgerResult.Accepted)
        assertTrue(b is LedgerResult.Accepted)

        val result = applied(h.quote("150.004", "150.006"))
        assertEquals(listOf("close-a"), result.filledOrderIds)
        val snapshot = h.ledger.snapshot()
        assertEquals(OrderStatus.REJECTED, snapshot.orders.single { it.order.orderId == "close-b" }.status)
        assertEquals(bd("100"), snapshot.lots.single().remainingQuantity)
        assertEquals(1, snapshot.entries.filterIsInstance<LedgerEntry.Settlement>().size)
        assertEquals(bd("1000"), snapshot.entries.filterIsInstance<LedgerEntry.Settlement>().single().balanceBefore)
    }

    @Test
    fun nonJpyAndNonSyntheticInputsAreRejectedWithoutLedgerMutation() {
        var commitCalls = 0
        val h = Harness(committer = LedgerSnapshotCommitter { _, snapshot ->
            commitCalls++
            LedgerCommitOutcome.Committed(snapshot.commitRevision)
        })
        val before = h.ledger.snapshot()
        val commitsBeforeRejection = commitCalls
        val nonJpy = VirtualOrder("usd-quote", CurrencyPair.of("EUR", "USD"), OrderAction.OPEN, PositionSide.LONG, bd("1"))
        assertTrue(h.accept(nonJpy) is LedgerResult.Rejected)
        assertEquals(commitsBeforeRejection, commitCalls)
        for (provider in listOf("tiingo", "ecb", "unregistered")) {
            val publicQuote = MarketQuote.create(
                pair = h.pair, bid = bd("150.001"), ask = bd("150.003"), marketTime = h.marketTime,
                generatedAt = h.marketTime, receivedAt = h.marketTime, receivedElapsedNanos = h.currentElapsed() + 1,
                source = QuoteSource.PublicProvider(provider), sequence = 1, sessionId = h.session,
                eventOrdinal = h.currentOrdinal() + 1, marketStatus = MarketStatus.OPEN, priceIncrement = bd("0.001"),
            )
            assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(publicQuote), h.marketTime, h.currentElapsed() + 1, h.marketTime) is MarketEventResult.Ignored)
            assertEquals(before, h.ledger.snapshot())
            assertEquals(commitsBeforeRejection, commitCalls)
        }
        assertTrue(h.ledger.onMarketEvent(MarketDataEvent.QuoteReceived(
            MarketQuote.create(
                pair = h.pair, bid = bd("150.002"), ask = bd("150.004"), marketTime = h.marketTime,
                generatedAt = h.marketTime, receivedAt = h.marketTime, receivedElapsedNanos = h.currentElapsed() + 1,
                source = h.source, sequence = h.currentOrdinal() + 1, sessionId = h.session,
                eventOrdinal = h.currentOrdinal() + 1, marketStatus = MarketStatus.OPEN, priceIncrement = h.priceIncrement,
            ),
        ), h.marketTime, h.currentElapsed() + 1, h.marketTime) is MarketEventResult.Applied)
        assertEquals(commitsBeforeRejection + 1, commitCalls)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun onlyTheExactManagedLedgerSnapshotCanCrossThePersistenceBoundary() {
        var canonicalCommitSnapshot: LedgerSnapshot? = null
        var canonicalCommitWasAuthorized = false
        var repeatedUseWasRejected = false
        var copiedSnapshotWasRejectedInScope = false
        var otherThreadWasRejected = false
        var nestedCommitWasRejectedAfterConsumption = false
        var checkedFirstScope = false
        val h = Harness(committer = LedgerSnapshotCommitter { _, snapshot ->
            canonicalCommitSnapshot = snapshot
            copiedSnapshotWasRejectedInScope = LedgerSnapshotPolicyValidator.validate(snapshot.copy()) != null
            if (!checkedFirstScope) {
                var threadResult: String? = null
                val otherThread = Thread {
                    threadResult = LedgerSnapshotPolicyValidator.validate(snapshot)
                }
                otherThread.start()
                otherThread.join()
                otherThreadWasRejected = threadResult != null
            }
            canonicalCommitWasAuthorized = LedgerSnapshotPolicyValidator.validate(snapshot) == null
            if (!checkedFirstScope) {
                repeatedUseWasRejected = LedgerSnapshotPolicyValidator.validate(snapshot) != null
                val nestedFailure = runCatching {
                    VirtualLedger(
                        accountId = "nested-scope",
                        instrument = VirtualInstrument(CurrencyPair.of("EUR", "JPY"), bd("0.001")),
                        initialCashJpy = bd("1000"),
                        snapshotCommitter = LedgerSnapshotCommitter { _, nestedSnapshot ->
                            LedgerSnapshotPolicyValidator.validate(nestedSnapshot)
                            LedgerCommitOutcome.Committed(nestedSnapshot.commitRevision)
                        },
                    )
                }.exceptionOrNull()
                nestedCommitWasRejectedAfterConsumption = nestedFailure is LedgerAccountCreationException &&
                    nestedFailure.outcome is LedgerCommitOutcome.OutcomeUnknown
                checkedFirstScope = true
            }
            LedgerCommitOutcome.Committed(snapshot.commitRevision)
        })
        assertTrue(h.accept(open("snapshot-permit", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        assertEquals(listOf("snapshot-permit"), applied(h.quote("150.002", "150.004")).filledOrderIds)
        val authorized = requireNotNull(canonicalCommitSnapshot)
        assertNotNull(LedgerSnapshotPolicyValidator.validate(authorized))
        assertTrue(canonicalCommitWasAuthorized)
        assertTrue(copiedSnapshotWasRejectedInScope)
        assertTrue(repeatedUseWasRejected)
        assertTrue(otherThreadWasRejected)
        assertTrue(nestedCommitWasRejectedAfterConsumption)
        assertEquals(authorized, h.ledger.snapshot())
        assertNotNull(LedgerSnapshotPolicyValidator.validate(h.ledger.snapshot()))
        assertNotNull(LedgerSnapshotPolicyValidator.validate(authorized.copy()))
        val decoded = LedgerSnapshotCodec.decode(LedgerSnapshotCodec.encode(authorized))
        assertEquals(authorized, decoded)
        assertNotNull(LedgerSnapshotPolicyValidator.validate(decoded))
        assertFalse(LedgerSnapshot::class.java.methods.any {
            it.name.contains("authorize", ignoreCase = true) || it.name.contains("issue", ignoreCase = true)
        })
        assertThrows(UnsupportedOperationException::class.java) {
            (authorized.inputJournal as MutableList).clear()
        }
        val fillInput = authorized.inputJournal.filter { it.result is LedgerInputResult.MarketEventApplied }
            .map { it.result as LedgerInputResult.MarketEventApplied }
            .last { it.filledOrderIds.isNotEmpty() }
        assertEquals(listOf("snapshot-permit"), fillInput.filledOrderIds)
        assertThrows(UnsupportedOperationException::class.java) {
            (fillInput.filledOrderIds as MutableList).clear()
        }
        assertFalse(LedgerSnapshotCodec.encode(authorized).contains("commitPermit"))
    }

    @Test
    fun commitScopeClearsAfterNormalAndExceptionalCompletion() {
        var normalIndependentCommitAuthorized = false
        val first = VirtualLedger(
            accountId = "normal-scope-end",
            instrument = VirtualInstrument(CurrencyPair.of("EUR", "JPY"), bd("0.001")),
            initialCashJpy = bd("1000"),
            snapshotCommitter = LedgerSnapshotCommitter { _, snapshot ->
                normalIndependentCommitAuthorized = LedgerSnapshotPolicyValidator.validate(snapshot) == null
                LedgerCommitOutcome.Committed(snapshot.commitRevision)
            },
        )
        assertTrue(normalIndependentCommitAuthorized)
        assertNotNull(LedgerSnapshotPolicyValidator.validate(first.snapshot()))

        var throwingScopeAuthorized = false
        var throwingSnapshot: LedgerSnapshot? = null
        val failure = assertThrows(LedgerAccountCreationException::class.java) {
            VirtualLedger(
                accountId = "exception-scope-end",
                instrument = VirtualInstrument(CurrencyPair.of("EUR", "JPY"), bd("0.001")),
                initialCashJpy = bd("1000"),
                snapshotCommitter = LedgerSnapshotCommitter { _, snapshot ->
                    throwingSnapshot = snapshot
                    throwingScopeAuthorized = LedgerSnapshotPolicyValidator.validate(snapshot) == null
                    throw IllegalStateException("injected committer failure")
                },
            )
        }
        assertTrue(failure.outcome is LedgerCommitOutcome.OutcomeUnknown)
        assertTrue(throwingScopeAuthorized)
        assertNotNull(LedgerSnapshotPolicyValidator.validate(requireNotNull(throwingSnapshot)))

        var nextIndependentCommitAuthorized = false
        VirtualLedger(
            accountId = "after-exception-scope-end",
            instrument = VirtualInstrument(CurrencyPair.of("EUR", "JPY"), bd("0.001")),
            initialCashJpy = bd("1000"),
            snapshotCommitter = LedgerSnapshotCommitter { _, snapshot ->
                nextIndependentCommitAuthorized = LedgerSnapshotPolicyValidator.validate(snapshot) == null
                LedgerCommitOutcome.Committed(snapshot.commitRevision)
            },
        )
        assertTrue(nextIndependentCommitAuthorized)
    }

    @Test
    fun legacySyntheticScenarioSnapshotDecodesReplaysAuditsAndRestores() {
        val legacy = Harness(source = QuoteSource.Synthetic("golden", 42L)).ledger.snapshot()
        val encoded = LedgerSnapshotCodec.encode(legacy)
        val decoded = LedgerSnapshotCodec.decode(encoded)
        assertEquals(legacy, decoded)
        assertNotNull(LedgerSnapshotPolicyValidator.validate(decoded))

        val replay = VirtualLedger.replay(decoded)
        assertTrue(replay.errors.toString(), replay.valid)
        assertTrue(replay.audit?.errors.toString(), replay.audit?.valid == true)
        assertEquals(decoded, replay.rebuiltSnapshot)

        val durableCommits = mutableListOf<LedgerSnapshot>()
        val durableCommitAuthorizations = mutableListOf<Boolean>()
        val restored = VirtualLedger.restore(decoded, LedgerSnapshotCommitter { _, snapshot ->
            durableCommits += snapshot
            durableCommitAuthorizations += LedgerSnapshotPolicyValidator.validate(snapshot) == null
            LedgerCommitOutcome.Committed(snapshot.commitRevision)
        })
        assertTrue(restored.audit().valid)
        assertTrue(durableCommits.isNotEmpty())
        assertTrue(durableCommitAuthorizations.all { it })
        assertTrue(durableCommits.all { LedgerSnapshotPolicyValidator.validate(it) != null })
        assertTrue(restored.snapshot().inputJournal.any { it.payload is LedgerInputPayload.RecoveryStarted })

        val previousCommitCount = durableCommits.size
        val cursor = requireNotNull(restored.currentEventCursor())
        val continuedAt = Instant.parse("2025-01-02T10:01:00Z")
        val continuedQuote = MarketQuote.create(
            pair = cursor.pair,
            bid = bd("149.998"),
            ask = bd("150.000"),
            marketTime = continuedAt,
            generatedAt = continuedAt,
            receivedAt = continuedAt,
            receivedElapsedNanos = 100_000_000_000L,
            source = cursor.source,
            sequence = cursor.eventOrdinal + 1,
            sessionId = cursor.sessionId,
            eventOrdinal = cursor.eventOrdinal + 1,
            marketStatus = MarketStatus.OPEN,
            priceIncrement = bd("0.001"),
        )
        assertTrue(
            restored.onMarketEvent(
                MarketDataEvent.QuoteReceived(continuedQuote), continuedAt, continuedQuote.receivedElapsedNanos, continuedAt,
            ) is MarketEventResult.Applied,
        )
        assertTrue(restored.audit().valid)
        assertTrue(durableCommits.size > previousCommitCount)
        assertTrue(durableCommitAuthorizations.drop(previousCommitCount).all { it })
    }

    @Test
    fun generatedSyntheticEventsUseTheManagedLedgerExecutionAndReplayPath() = runBlocking {
        val pair = CurrencyPair.of("EUR", "JPY")
        val start = Instant.parse("2026-10-01T00:00:00Z")
        val ledger = VirtualLedger("generated-source", VirtualInstrument(pair, bd("0.001")), bd("1000000"))
        val source = SyntheticMarketDataSource(
            SyntheticMarketConfig(
                pair = pair,
                seed = 42L,
                scenario = SyntheticScenario.NORMAL,
                startMarketTime = start,
                tickCount = 3,
            ),
        )
        var accepted: LedgerResult? = null
        var quoteCount = 0
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            source.events.collect { event ->
                val (at, elapsed) = when (event) {
                    is MarketDataEvent.ConnectionChanged -> event.at to event.elapsedNanos
                    is MarketDataEvent.MarketStatusChanged -> event.at to event.elapsedNanos
                    is MarketDataEvent.AvailabilityChanged -> event.evaluatedAt to event.evaluatedElapsedNanos
                    is MarketDataEvent.Gap -> event.detectedAt to event.elapsedNanos
                    is MarketDataEvent.QuoteReceived -> event.quote.receivedAt to event.quote.receivedElapsedNanos
                }
                val applied = ledger.onMarketEvent(event, at, elapsed, at)
                assertTrue("generated event was not applied: $event -> $applied", applied is MarketEventResult.Applied)
                if (event is MarketDataEvent.QuoteReceived) {
                    quoteCount++
                    if (accepted == null) {
                        accepted = ledger.acceptOrder(
                            VirtualOrder("generated-source-open", pair, OrderAction.OPEN, PositionSide.LONG, BigDecimal.ONE),
                            event.quote.receivedAt,
                            event.quote.receivedElapsedNanos,
                            event.quote.receivedAt,
                        )
                        assertTrue("order was not accepted after generated quote: $accepted", accepted is LedgerResult.Accepted)
                    }
                }
            }
        }
        source.start()
        collector.cancelAndJoin()

        val snapshot = ledger.snapshot()
        assertEquals(3, quoteCount)
        assertTrue(snapshot.orders.single().status == OrderStatus.FILLED)
        assertEquals(1, snapshot.entries.count { it is LedgerEntry.Fill })
        val replay = VirtualLedger.replay(snapshot)
        assertTrue(replay.errors.toString(), replay.valid)
        assertTrue(replay.audit?.errors.toString(), replay.audit?.valid == true)
        assertEquals(snapshot, replay.rebuiltSnapshot)
    }

    @Test
    fun duplicateOrderIsIdempotentButConflictingReuseHaltsWithoutPostingCash() {
        val h = Harness()
        val order = open("stable-id", "10", PositionSide.LONG)
        val first = h.accept(order) as LedgerResult.Accepted
        val replay = h.accept(open("stable-id", "10.0", PositionSide.LONG)) as LedgerResult.Accepted
        assertTrue(replay.idempotentReplay)
        assertEquals(first.order, replay.order)
        assertEquals(1, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderAccepted>().size)

        val conflict = h.accept(open("stable-id", "11", PositionSide.LONG))
        assertTrue(conflict is LedgerResult.IntegrityFailure)
        val halted = h.ledger.snapshot()
        assertTrue(halted.halted)
        assertEquals(bd("1000"), halted.cashBalanceJpy)
        assertTrue(h.accept(open("later", "1", PositionSide.LONG)) is LedgerResult.IntegrityFailure)
    }

    @Test
    fun unavailableValuationIsNotReportedAsZeroAndCurrentJpyValuationIsDerived() {
        val h = Harness()
        assertTrue(h.ledger.unrealizedValuation(h.marketTime.plusSeconds(10), h.currentElapsed() + 10_000_000_000L) is UnrealizedValuation.Unavailable)
        assertTrue(h.accept(open("marked", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val mark = h.ledger.unrealizedValuation(h.marketTime, h.currentElapsed())
        assertTrue(mark is UnrealizedValuation.Available)
        assertEquals(bd("-1.000"), (mark as UnrealizedValuation.Available).amountJpy)
        assertEquals(bd("1000"), h.ledger.snapshot().cashBalanceJpy) // unrealized amount is not cash
    }

    @Test
    fun confirmedLossMayMakeCashNegativeAndRemainsAnAuditableAccountingResult() {
        val h = Harness(initialBalance = bd("1000"))
        assertTrue(h.accept(open("oversized-loss", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("loss-close", "2000", PositionSide.LONG)) is LedgerResult.Accepted)
        val result = h.quote("149.003", "149.005")
        assertEquals(listOf("loss-close"), applied(result).filledOrderIds)
        val snapshot = h.ledger.snapshot()
        assertFalse(snapshot.halted)
        assertEquals(bd("-1000"), snapshot.cashBalanceJpy)
        assertEquals(bd("0"), snapshot.lots.single().remainingQuantity)
        assertEquals(bd("-2000"), snapshot.entries.filterIsInstance<LedgerEntry.Settlement>().single().roundedAmount)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun firstEligibleQuoteAfterHeldQuoteExpiresIsNotSkipped() {
        val h = Harness()
        assertTrue(h.accept(open("first-fresh", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        val firstEligible = h.marketTime.plusSeconds(6)
        val result = h.quote("150.001", "150.003", at = firstEligible)
        assertEquals(listOf("first-fresh"), applied(result).filledOrderIds)
        val fill = h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().single()
        assertEquals(bd("150.003"), fill.price)
        assertEquals(firstEligible, fill.quote.marketTime)
        assertTrue(applied(h.quote("150.004", "150.006", at = firstEligible.plusSeconds(1))).filledOrderIds.isEmpty())
    }

    @Test
    fun sameQuoteProcessesCloseOrdersByAcceptanceOrdinalNotOrderId() {
        val h = Harness()
        assertTrue(h.accept(open("position", "10", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val zFirst = h.accept(close("Z-first", "6", PositionSide.LONG)) as LedgerResult.Accepted
        val aSecond = h.accept(close("A-second", "6", PositionSide.LONG)) as LedgerResult.Accepted
        assertTrue(zFirst.order.acceptanceOrdinal < aSecond.order.acceptanceOrdinal)
        val result = applied(h.quote("150.004", "150.006"))
        assertEquals(listOf("Z-first"), result.filledOrderIds)
        assertEquals(OrderStatus.REJECTED, h.ledger.snapshot().orders.single { it.order.orderId == "A-second" }.status)
        assertEquals(bd("4"), h.ledger.snapshot().lots.single { it.orderId == "position" }.remainingQuantity)
    }

    @Test
    fun futureAndRegressedStateEventsDoNotChangeFeedOrConsumeOrdinal() {
        val h = Harness()
        val ordinal = h.currentOrdinal() + 1
        val elapsed = h.currentElapsed() + 1
        val future = MarketDataEvent.ConnectionChanged(
            ConnectionState.DISCONNECTED, h.source, h.pair, h.session, ordinal,
            h.marketTime.plusSeconds(1), elapsed,
        )
        assertTrue(h.ledger.onMarketEvent(future, h.marketTime, elapsed, h.marketTime) is MarketEventResult.Rejected)
        val reversed = MarketDataEvent.MarketStatusChanged(
            MarketStatus.CLOSED, h.source, h.pair, h.session, ordinal,
            h.marketTime.minusSeconds(1), elapsed,
        )
        assertTrue(h.ledger.onMarketEvent(reversed, h.marketTime, elapsed, h.marketTime) is MarketEventResult.Rejected)
        val clockReversed = MarketDataEvent.AvailabilityChanged(
            h.source, h.pair, h.session, ordinal, QuoteAvailability.DATA_UNAVAILABLE,
            h.marketTime, h.currentElapsed() - 1,
        )
        assertTrue(h.ledger.onMarketEvent(clockReversed, h.marketTime, h.currentElapsed(), h.marketTime) is MarketEventResult.Rejected)
        assertTrue(applied(h.quote("150.001", "150.003")).filledOrderIds.isEmpty())
        assertTrue(h.accept(open("valid-follow-up", "1", PositionSide.LONG)) is LedgerResult.Accepted)
    }

    @Test
    fun delayedConnectingFromEndedSessionCannotRestoreThatSession() {
        val h = Harness()
        h.connection(ConnectionState.DISCONNECTED)
        h.connection(ConnectionState.CONNECTING, "session-2")
        h.connection(ConnectionState.CONNECTED_NO_DATA, "session-2")
        h.connection(ConnectionState.DISCONNECTED, "session-2")
        val delayed = MarketDataEvent.ConnectionChanged(
            ConnectionState.CONNECTING, h.source, h.pair, "session-1", 10_000,
            h.marketTime, h.currentElapsed() + 1,
        )
        assertTrue(h.ledger.onMarketEvent(delayed, h.marketTime, h.currentElapsed() + 1, h.marketTime) is MarketEventResult.Rejected)
        assertTrue(h.ledger.acceptOrder(open("session-2-order", "1", PositionSide.LONG), h.marketTime, h.currentElapsed(), h.marketTime) is LedgerResult.Rejected)
    }

    @Test
    fun auditReconstructsCashOrdersLotsAndDetectsJournalCorruption() {
        val h = Harness()
        assertTrue(h.accept(open("audit-open", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("audit-close", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))
        val audit = h.ledger.audit()
        assertTrue(audit.errors.toString(), audit.valid)
        assertEquals(bd("1001"), audit.reconstructedCashJpy)
        assertEquals(bd("1"), audit.realizedProfitLossJpy)
        assertEquals(bd("0"), audit.reconstructedLots.single().remainingQuantity)

        val snap = h.ledger.snapshot()
        val altered = snap.entries.toMutableList()
        val settlementIndex = altered.indexOfFirst { it is LedgerEntry.Settlement }
        val settlement = altered[settlementIndex] as LedgerEntry.Settlement
        altered[settlementIndex] = settlement.copy(roundedAmount = bd("2"), balanceAfter = bd("1002"))
        val corrupted = LedgerAuditor.reconstruct(snap.initialCashJpy, altered, snap.cashBalanceJpy, snap.lots, snap.orders.associateBy { it.order.orderId })
        assertFalse(corrupted.valid)
        assertTrue(corrupted.errors.any { it.contains("rounding") || it.contains("balanceAfter") })
        val duplicated = snap.entries + settlement
        val duplicateAudit = LedgerAuditor.reconstruct(snap.initialCashJpy, duplicated, snap.cashBalanceJpy, snap.lots, snap.orders.associateBy { it.order.orderId })
        assertFalse(duplicateAudit.valid)
        assertTrue(duplicateAudit.errors.any { it.contains("duplicate") })
        val malformedOrderJournal = snap.entries.toMutableList()
        val acceptedIndex = malformedOrderJournal.indexOfFirst { it is LedgerEntry.OrderAccepted }
        val acceptedEntry = malformedOrderJournal[acceptedIndex] as LedgerEntry.OrderAccepted
        malformedOrderJournal[acceptedIndex] = acceptedEntry.copy(kind = VirtualOrderKind.LIMIT, triggerPrice = null)
        val malformedAudit = LedgerAuditor.reconstruct(
            snap.initialCashJpy, malformedOrderJournal, snap.cashBalanceJpy, snap.lots,
            snap.orders.associateBy { it.order.orderId },
        )
        assertFalse(malformedAudit.valid)
        assertTrue(malformedAudit.errors.any { it.contains("invalid accepted order") })
    }

    @Test
    fun accountValuationUsesOneSnapshotAndUnavailableMarksStayUnavailable() {
        val h = Harness()
        val empty = h.ledger.accountValuation(h.marketTime, h.currentElapsed()) as AccountValuation.Available
        assertEquals(bd("1000"), empty.initialCashJpy)
        assertEquals(bd("0"), empty.unrealizedProfitLossJpy)
        assertEquals(bd("1000"), empty.netAssetJpy)
        assertEquals(null, empty.quoteEventId)

        assertTrue(h.accept(open("marked-account", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val marked = h.ledger.accountValuation(h.marketTime, h.currentElapsed()) as AccountValuation.Available
        assertEquals(bd("-1.000"), marked.unrealizedProfitLossJpy)
        assertEquals(bd("999.000"), marked.netAssetJpy)
        assertNotNull(marked.quoteEventId)
        assertTrue(h.ledger.accountValuation(h.marketTime.plusSeconds(10), h.currentElapsed() + 10_000_000_000L) is AccountValuation.Unavailable)
    }

    @Test
    fun limitBuyWaitsForAskThresholdAndFillsAtObservedNoWorsePrice() {
        val h = Harness()
        assertTrue(h.accept(open("buy-limit", "10", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.000")) is LedgerResult.Accepted)
        assertEquals(OrderStatus.WORKING, h.ledger.snapshot().orders.single().status)
        assertTrue(applied(h.quote("149.998", "150.002")).filledOrderIds.isEmpty())
        assertTrue(applied(h.quote("149.997", "150.001")).filledOrderIds.isEmpty())
        assertEquals(listOf("buy-limit"), applied(h.quote("149.996", "149.998")).filledOrderIds)
        val fill = h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().single()
        assertEquals(ExecutionPriceSide.ASK, fill.priceSide)
        assertEquals(bd("149.998"), fill.price) // improvement comes from the observed synthetic Ask
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun sellLimitUsesBidAndFillsAtTheFirstQualifyingQuote() {
        val h = Harness()
        assertTrue(h.accept(open("sell-limit", "10", PositionSide.SHORT, VirtualOrderKind.LIMIT, "150.000")) is LedgerResult.Accepted)
        assertTrue(applied(h.quote("149.998", "150.002")).filledOrderIds.isEmpty())
        assertEquals(listOf("sell-limit"), applied(h.quote("150.000", "150.002")).filledOrderIds)
        val fill = h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().single()
        assertEquals(ExecutionPriceSide.BID, fill.priceSide)
        assertEquals(bd("150.000"), fill.price)
    }

    @Test
    fun buyStopRecordsTriggerSeparatelyAndFillsAtObservedAskAfterGapThrough() {
        val h = Harness()
        assertTrue(h.accept(open("buy-stop", "10", PositionSide.LONG, VirtualOrderKind.STOP, "150.010")) is LedgerResult.Accepted)
        assertTrue(applied(h.quote("150.007", "150.009")).filledOrderIds.isEmpty())
        assertEquals(listOf("buy-stop"), applied(h.quote("150.002", "150.011")).filledOrderIds)
        val entry = h.ledger.snapshot().entries
        val trigger = entry.filterIsInstance<LedgerEntry.OrderTriggered>().single()
        val fill = entry.filterIsInstance<LedgerEntry.Fill>().single()
        assertEquals(bd("150.010"), trigger.triggerLevel)
        assertEquals(bd("150.011"), trigger.observedTriggerPrice)
        assertEquals(bd("150.011"), fill.price) // never fabricated at the stop level
        assertEquals(trigger.quote.eventId, fill.quote.eventId)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun sellStopUsesBidAndWideSpreadCanTriggerBuyStop() {
        val sell = Harness()
        assertTrue(sell.accept(open("sell-stop", "1", PositionSide.SHORT, VirtualOrderKind.STOP, "149.990")) is LedgerResult.Accepted)
        assertTrue(applied(sell.quote("149.991", "150.005")).filledOrderIds.isEmpty())
        assertEquals(listOf("sell-stop"), applied(sell.quote("149.989", "150.020")).filledOrderIds)
        assertEquals(bd("149.989"), sell.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().single().price)

        val wide = Harness()
        assertTrue(wide.accept(open("spread-stop", "1", PositionSide.LONG, VirtualOrderKind.STOP, "150.005")) is LedgerResult.Accepted)
        assertEquals(listOf("spread-stop"), applied(wide.quote("149.997", "150.006")).filledOrderIds)
        assertEquals(ExecutionPriceSide.ASK, wide.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderTriggered>().single().priceSide)
    }

    @Test
    fun closeLimitAndCloseStopUseTheOppositePositionExecutionSides() {
        val long = Harness()
        assertTrue(long.accept(open("long-position", "2", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(long.quote("150.001", "150.003"))
        assertTrue(long.accept(close("long-limit-close", "2", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.010")) is LedgerResult.Accepted)
        assertTrue(applied(long.quote("150.009", "150.020")).filledOrderIds.isEmpty())
        assertEquals(listOf("long-limit-close"), applied(long.quote("150.011", "150.022")).filledOrderIds)
        assertEquals(ExecutionPriceSide.BID, long.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().last().priceSide)

        val short = Harness()
        assertTrue(short.accept(open("short-position", "2", PositionSide.SHORT)) is LedgerResult.Accepted)
        applied(short.quote("150.001", "150.003"))
        assertTrue(short.accept(close("short-stop-close", "2", PositionSide.SHORT, VirtualOrderKind.STOP, "150.010")) is LedgerResult.Accepted)
        assertTrue(applied(short.quote("150.004", "150.009")).filledOrderIds.isEmpty())
        assertEquals(listOf("short-stop-close"), applied(short.quote("150.002", "150.011")).filledOrderIds)
        assertEquals(ExecutionPriceSide.ASK, short.ledger.snapshot().entries.filterIsInstance<LedgerEntry.Fill>().last().priceSide)
        assertTrue(long.ledger.audit().valid)
        assertTrue(short.ledger.audit().valid)
    }

    @Test
    fun cancellationIsSerializedIdempotentAndPreventsLaterFill() {
        val h = Harness()
        assertTrue(h.accept(open("cancel-limit", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990")) is LedgerResult.Accepted)
        val cursor = h.currentCursor()
        val cancelled = h.ledger.cancelOrder("cancel-limit", "cancel-command-1", h.marketTime, cursor)
        assertEquals(LedgerResult.Cancelled("cancel-limit"), cancelled)
        assertEquals(LedgerResult.Cancelled("cancel-limit", idempotentReplay = true), h.ledger.cancelOrder("cancel-limit", "cancel-command-1", h.marketTime, cursor))
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single().status)
        assertTrue(applied(h.quote("149.980", "149.981")).filledOrderIds.isEmpty())
        assertEquals(1, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderCancelled>().size)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun cancellationAfterQuoteFillAndStaleCursorCannotRewriteOutcome() {
        val filled = Harness()
        assertTrue(filled.accept(open("filled-limit", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.010")) is LedgerResult.Accepted)
        val cursor = filled.currentCursor()
        assertEquals(listOf("filled-limit"), applied(filled.quote("150.001", "150.003")).filledOrderIds)
        assertTrue(filled.ledger.cancelOrder("filled-limit", "too-late", filled.marketTime, cursor) is LedgerResult.Rejected)
        assertEquals(0, filled.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderCancelled>().size)

        val stale = Harness()
        assertTrue(stale.accept(open("stale-cancel", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990")) is LedgerResult.Accepted)
        val oldCursor = stale.currentCursor()
        applied(stale.quote("149.998", "150.002"))
        assertTrue(stale.ledger.cancelOrder("stale-cancel", "stale-cursor", stale.marketTime, oldCursor) is LedgerResult.Rejected)
        assertEquals(OrderStatus.WORKING, stale.ledger.snapshot().orders.single().status)
    }

    @Test
    fun virtualExpiryAtEqualTimeWinsBeforeQuoteAndCannotRevive() {
        val h = Harness()
        val expires = h.marketTime.plusSeconds(5)
        assertTrue(h.accept(open("expires-on-touch", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990", expires)) is LedgerResult.Accepted)
        val result = h.quote("149.980", "149.981", at = expires)
        assertTrue(applied(result).filledOrderIds.isEmpty())
        assertEquals(OrderStatus.EXPIRED, h.ledger.snapshot().orders.single().status)
        assertEquals(expires, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderExpired>().single().virtualAt)
        assertTrue(applied(h.quote("149.970", "149.971", at = expires.plusSeconds(1))).filledOrderIds.isEmpty())
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun explicitVirtualTimeExpiryIsOrderedAndIdempotent() {
        val h = Harness()
        val expiry = h.marketTime.plusSeconds(5)
        assertTrue(h.accept(open("expire-z", "1", PositionSide.LONG, VirtualOrderKind.STOP, "151.000", expiry)) is LedgerResult.Accepted)
        assertTrue(h.accept(open("expire-a", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", expiry.plusSeconds(1))) is LedgerResult.Accepted)
        val cursor = h.currentCursor()
        assertEquals(LedgerResult.Expired(emptyList()), h.ledger.advanceVirtualTime("advance-before", expiry.minusNanos(1), cursor))
        assertTrue(h.ledger.snapshot().orders.all { it.status == OrderStatus.WORKING })
        val first = h.ledger.advanceVirtualTime("advance-command", expiry, cursor)
        assertEquals(LedgerResult.Expired(listOf("expire-z")), first)
        assertEquals(LedgerResult.Expired(listOf("expire-z"), idempotentReplay = true), h.ledger.advanceVirtualTime("advance-command", expiry, cursor))
        assertEquals(OrderStatus.EXPIRED, h.ledger.snapshot().orders.single { it.order.orderId == "expire-z" }.status)
        assertEquals(OrderStatus.WORKING, h.ledger.snapshot().orders.single { it.order.orderId == "expire-a" }.status)
        assertEquals(LedgerResult.Expired(listOf("expire-a")), h.ledger.advanceVirtualTime("advance-after", expiry.plusSeconds(1), cursor))
        assertEquals(3, h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.VirtualTimeAdvanced>().size)
        assertTrue(h.ledger.snapshot().orders.all { it.status == OrderStatus.EXPIRED })
        assertTrue(h.ledger.audit().valid)
        assertTrue(h.ledger.advanceVirtualTime("reused-command", expiry.plusSeconds(1), cursor) is LedgerResult.Expired)
        assertTrue(h.ledger.advanceVirtualTime("reused-command", expiry.plusSeconds(2), cursor) is LedgerResult.IntegrityFailure)
        assertTrue(h.ledger.snapshot().halted)
    }

    @Test
    fun gapCancelsWorkingOrderAndBadLimitIncrementIsRejected() {
        val h = Harness()
        val before = h.ledger.snapshot()
        assertTrue(h.accept(open("bad-limit", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.0005")) is LedgerResult.Rejected)
        assertEquals(before.entries, h.ledger.snapshot().entries)
        assertTrue(h.accept(open("gap-limit", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990")) is LedgerResult.Accepted)
        assertTrue(h.gap() is MarketEventResult.Applied)
        assertEquals(OrderStatus.CANCELLED, h.ledger.snapshot().orders.single().status)
        assertTrue(applied(h.quote("149.980", "149.981")).filledOrderIds.isEmpty())
    }

    @Test
    fun multipleWaitingLimitClosesUseAcceptanceOrderAndRejectTheWholeExcessOrder() {
        val h = Harness()
        assertTrue(h.accept(open("lots", "10", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("Z-first-close", "6", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.010")) is LedgerResult.Accepted)
        assertTrue(h.accept(close("A-second-close", "6", PositionSide.LONG, VirtualOrderKind.LIMIT, "150.010")) is LedgerResult.Accepted)
        val result = applied(h.quote("150.011", "150.020"))
        assertEquals(listOf("Z-first-close"), result.filledOrderIds)
        assertEquals(OrderStatus.FILLED, h.ledger.snapshot().orders.single { it.order.orderId == "Z-first-close" }.status)
        assertEquals(OrderStatus.REJECTED, h.ledger.snapshot().orders.single { it.order.orderId == "A-second-close" }.status)
        assertEquals(bd("4"), h.ledger.snapshot().lots.single().remainingQuantity)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun typedOrderReplayIsDeterministicAndConflictingOrderIdDoesNotChangeRequest() {
        fun replay(): LedgerSnapshot {
            val h = Harness()
            assertTrue(h.accept(open("replay-limit", "3", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990")) is LedgerResult.Accepted)
            applied(h.quote("149.980", "149.989"))
            assertTrue(h.accept(open("replay-stop", "2", PositionSide.SHORT, VirtualOrderKind.STOP, "149.970")) is LedgerResult.Accepted)
            applied(h.quote("149.969", "149.980"))
            return h.ledger.snapshot()
        }
        assertEquals(replay(), replay())

        val h = Harness()
        val accepted = h.accept(open("kind-conflict", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.990")) as LedgerResult.Accepted
        val conflict = h.accept(open("kind-conflict", "1", PositionSide.LONG, VirtualOrderKind.STOP, "149.990"))
        assertTrue(conflict is LedgerResult.IntegrityFailure)
        assertEquals(OrderStatus.WORKING, accepted.order.status)
        assertTrue(h.ledger.snapshot().halted)
    }

    @Test
    fun identicalReplayProducesIdenticalAppendOnlyLedgerAndBalances() {
        val first = Harness()
        val second = Harness()
        listOf(first, second).forEach { h ->
            h.accept(open("replay-open", "500", PositionSide.LONG))
            h.quote("150.001", "150.003")
            h.accept(close("replay-close", "500", PositionSide.LONG))
            h.quote("150.004", "150.006")
        }
        assertEquals(first.ledger.snapshot(), second.ledger.snapshot())
        assertEquals(bd("1001"), first.ledger.snapshot().cashBalanceJpy)
        assertEquals(first.ledger.snapshot().entries.map { it.eventId }.distinct().size, first.ledger.snapshot().entries.size)
    }

    @Test
    fun unifiedInputJournalReplaysAccountCreationMarketOrdersAndCancellationExactly() {
        val h = Harness()
        val initial = h.ledger.snapshot()
        assertEquals(LedgerInputPayload.AccountCreated(initial.accountConfiguration), initial.inputJournal.first().payload)
        assertEquals(1L, initial.inputJournal.first().sequence)

        assertTrue(h.accept(open("journal-open", "10", PositionSide.LONG)) is LedgerResult.Accepted)
        val afterSubmit = h.ledger.snapshot().inputJournal
        val idempotent = h.accept(open("journal-open", "10", PositionSide.LONG))
        assertTrue("same-context retry should return the committed acceptance: $idempotent", idempotent is LedgerResult.Accepted)
        assertEquals("idempotent command replay must not append a second committed input", afterSubmit, h.ledger.snapshot().inputJournal)
        val invalidTrigger = open("journal-rejected", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.9905")
        assertTrue(h.accept(invalidTrigger) is LedgerResult.Rejected)
        assertEquals("rejected command must not enter the committed state log", afterSubmit, h.ledger.snapshot().inputJournal)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("journal-partial-close", "4", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))
        assertTrue(h.accept(open("journal-pending", "1", PositionSide.SHORT, VirtualOrderKind.LIMIT, "151.000")) is LedgerResult.Accepted)
        val cursor = h.currentCursor()
        val virtualAt = h.marketTime.plusSeconds(10)
        assertTrue(h.ledger.cancelOrder("journal-pending", "journal-cancel", virtualAt, cursor) is LedgerResult.Cancelled)
        val expiresAt = h.marketTime.plusSeconds(20)
        val acceptAt = h.marketTime
        val acceptVirtualAt = virtualAt
        assertTrue(h.accept(
            open("journal-expiring", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", expiresAt),
            at = acceptAt,
            elapsedNanos = h.currentElapsed() + 1,
            virtualAt = acceptVirtualAt,
        ) is LedgerResult.Accepted)
        assertTrue(h.ledger.advanceVirtualTime("journal-expire", expiresAt, h.currentCursor()) is LedgerResult.Expired)

        val snapshot = h.ledger.snapshot()
        assertEquals(snapshot.inputJournal.indices.map { it + 1L }, snapshot.inputJournal.map { it.sequence })
        assertTrue(snapshot.inputJournal.any { it.payload is LedgerInputPayload.SyntheticMarketEvent })
        assertTrue(snapshot.inputJournal.any { it.payload is LedgerInputPayload.OrderSubmitted })
        assertTrue(snapshot.inputJournal.any { it.payload is LedgerInputPayload.OrderCancellationRequested })
        assertTrue(snapshot.inputJournal.any { it.payload is LedgerInputPayload.VirtualTimeAdvanced })
        val replay = VirtualLedger.replay(snapshot)
        assertTrue("replay errors: ${replay.errors}", replay.valid)
        assertEquals(snapshot, replay.rebuiltSnapshot)
        assertTrue(replay.audit?.valid == true)
    }

    @Test
    fun fullReplayRejectsInputSequencePayloadAndCheckpointTampering() {
        val h = Harness()
        assertTrue(h.accept(open("tamper-open", "2", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        val snapshot = h.ledger.snapshot()
        assertTrue(VirtualLedger.replay(snapshot).valid)

        val swapped = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            val second = records[1]
            records[1] = records[2]
            records[2] = second
        })
        assertFalse(VirtualLedger.replay(swapped).valid)

        val alteredInput = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            val index = records.indexOfFirst { it.payload is LedgerInputPayload.OrderSubmitted }
            val record = records[index]
            val submitted = record.payload as LedgerInputPayload.OrderSubmitted
            records[index] = record.copy(payload = submitted.copy(order = submitted.order.copy(quantity = bd("3"))))
        })
        assertFalse(VirtualLedger.replay(alteredInput).valid)

        assertFalse(VirtualLedger.replay(snapshot.copy(cashBalanceJpy = snapshot.cashBalanceJpy.add(BigDecimal.ONE))).valid)

        assertFalse(VirtualLedger.replay(snapshot.copy(inputJournal = snapshot.inputJournal.dropLast(1))).valid)
        assertFalse(VirtualLedger.replay(snapshot.copy(inputJournal = snapshot.inputJournal + snapshot.inputJournal.last())).valid)
        val duplicateSequence = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            records[2] = records[2].copy(sequence = records[1].sequence)
        })
        assertFalse(VirtualLedger.replay(duplicateSequence).valid)

        val changedTime = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            val index = records.indexOfFirst { it.payload is LedgerInputPayload.SyntheticMarketEvent }
            records[index] = records[index].copy(context = records[index].context.copy(virtualAt = records[index].context.virtualAt!!.plusSeconds(1)))
        })
        assertFalse(VirtualLedger.replay(changedTime).valid)

        val changedQuote = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            val index = records.indexOfFirst { record ->
                (record.payload as? LedgerInputPayload.SyntheticMarketEvent)?.event is MarketDataEvent.QuoteReceived
            }
            val record = records[index]
            val payload = record.payload as LedgerInputPayload.SyntheticMarketEvent
            val quote = (payload.event as MarketDataEvent.QuoteReceived).quote
            records[index] = record.copy(payload = payload.copy(event = MarketDataEvent.QuoteReceived(quote.copy(
                bid = quote.bid.add(quote.priceIncrement), ask = quote.ask.add(quote.priceIncrement),
            ))))
        })
        assertFalse(VirtualLedger.replay(changedQuote).valid)

        val changedResult = snapshot.copy(inputJournal = snapshot.inputJournal.toMutableList().also { records ->
            val index = records.indexOfFirst { it.payload is LedgerInputPayload.OrderSubmitted }
            records[index] = records[index].copy(result = LedgerInputResult.CommandCommitted(
                LedgerResult.Rejected("tampered", "tamper-open"),
            ))
        })
        assertFalse(VirtualLedger.replay(changedResult).valid)

        assertFalse(VirtualLedger.replay(snapshot.copy(entries = snapshot.entries.dropLast(1))).valid)
        val changedInitial = snapshot.accountConfiguration.copy(initialCashJpy = snapshot.initialCashJpy.add(BigDecimal.ONE))
        assertFalse(VirtualLedger.replay(snapshot.copy(
            initialCashJpy = changedInitial.initialCashJpy,
            accountConfiguration = changedInitial,
            inputJournal = snapshot.inputJournal.toMutableList().also { records ->
                val first = records.first()
                records[0] = first.copy(payload = LedgerInputPayload.AccountCreated(changedInitial))
            },
        )).valid)
        assertTrue(runCatching { snapshot.accountConfiguration.copy(ledgerPolicyVersion = "unsupported-policy") }.isFailure)
    }

    @Test
    fun virtualTimeIsIndependentAndAcceptanceAdvancesTimeAtomically() {
        val h = Harness()
        val expiry = h.marketTime.plusSeconds(5)
        assertTrue(h.accept(open("time-expiring", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", expiry)) is LedgerResult.Accepted)

        val beforeRegressedAcceptance = h.ledger.snapshot()
        assertTrue(h.accept(open("time-regressed", "1", PositionSide.LONG), virtualAt = h.marketTime.minusNanos(1)) is LedgerResult.Rejected)
        assertEquals(beforeRegressedAcceptance, h.ledger.snapshot())

        val acceptedAt = h.marketTime.plusSeconds(1)
        val acceptedElapsed = h.currentElapsed() + 1
        val advanced = h.ledger.acceptOrder(
            open("time-advance", "1", PositionSide.LONG), acceptedAt, acceptedElapsed,
            h.marketTime.plusSeconds(10),
        )
        assertTrue(advanced is LedgerResult.Accepted)
        assertEquals(OrderStatus.EXPIRED, h.ledger.snapshot().orders.single { it.order.orderId == "time-expiring" }.status)
        assertEquals(h.marketTime.plusSeconds(10), h.ledger.snapshot().entries.filterIsInstance<LedgerEntry.OrderExpired>().single().virtualAt)

        val beforeRejectedCancel = h.ledger.snapshot()
        assertTrue(h.ledger.cancelOrder("missing", "reject-without-partial", h.marketTime.plusSeconds(30), h.currentCursor()) is LedgerResult.Rejected)
        assertEquals(beforeRejectedCancel, h.ledger.snapshot())
        assertTrue(h.ledger.cancelOrder("time-advance", "regressed-command", h.marketTime.plusSeconds(9), h.currentCursor()) is LedgerResult.Rejected)
        assertEquals(beforeRejectedCancel, h.ledger.snapshot())
    }

    @Test
    fun delayedSyntheticQuoteUsesDistinctMarketReceiveAndSimulationClocks() {
        val h = Harness()
        val acceptedAt = h.marketTime.plusSeconds(1)
        val acceptedElapsed = h.currentElapsed() + 1
        assertTrue(h.accept(open("delayed-quote", "1", PositionSide.LONG), acceptedAt, acceptedElapsed, acceptedAt) is LedgerResult.Accepted)

        val delayed = MarketQuote.create(
            pair = h.pair,
            bid = bd("150.001"), ask = bd("150.003"),
            marketTime = h.marketTime.plusMillis(500),
            generatedAt = h.marketTime.plusMillis(1500),
            receivedAt = h.marketTime.plusSeconds(2),
            receivedElapsedNanos = acceptedElapsed + 1,
            source = h.source,
            sequence = 99,
            sessionId = h.session,
            eventOrdinal = h.currentOrdinal() + 1,
            marketStatus = MarketStatus.OPEN,
            priceIncrement = h.priceIncrement,
        )
        val applied = h.ledger.onMarketEvent(
            MarketDataEvent.QuoteReceived(delayed), delayed.receivedAt, delayed.receivedElapsedNanos,
            h.marketTime.plusSeconds(2),
        )
        assertEquals(listOf("delayed-quote"), (applied as MarketEventResult.Applied).filledOrderIds)
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun fullCursorRejectsPriorSessionWhenOrdinalIsReused() {
        val h = Harness()
        assertTrue(h.accept(open("old-session-order", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        val oldCursor = h.currentCursor()

        h.connection(ConnectionState.DISCONNECTED)
        h.connection(ConnectionState.CONNECTING, "session-2")
        h.connection(ConnectionState.CONNECTED_NO_DATA, "session-2")
        h.marketStatus(MarketStatus.OPEN, "session-2")
        h.connection(ConnectionState.CONNECTED, "session-2")
        h.quote("149.999", "150.001", sessionId = "session-2")
        val currentCursor = h.currentCursor()
        assertEquals(oldCursor.eventOrdinal, currentCursor.eventOrdinal)
        assertNotEquals(oldCursor.sessionId, currentCursor.sessionId)
        assertNotEquals(oldCursor.executionGeneration, currentCursor.executionGeneration)

        assertTrue(h.accept(open("new-session-order", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        val beforeOldOrderReplay = h.ledger.snapshot()
        assertTrue(h.accept(open("old-session-order", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Rejected)
        assertEquals(beforeOldOrderReplay, h.ledger.snapshot())
        assertTrue(h.ledger.cancelOrder("new-session-order", "old-session-cancel", h.marketTime, oldCursor) is LedgerResult.Rejected)
        assertTrue(h.ledger.advanceVirtualTime("old-session-time", h.marketTime.plusSeconds(1), oldCursor) is LedgerResult.Rejected)
        assertEquals(LedgerResult.Cancelled("new-session-order"), h.ledger.cancelOrder("new-session-order", "current-session-cancel", h.marketTime, currentCursor))
        assertTrue(h.ledger.audit().valid)
    }

    @Test
    fun auditorRejectsExitPnlAndQuoteTamperingAndMissingOrRepeatedRecords() {
        val h = Harness()
        assertTrue(h.accept(open("audit-open-strong", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("audit-close-strong", "500", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))
        val snapshot = h.ledger.snapshot()
        val valid = snapshot.entries.toMutableList()
        val allocationIndex = valid.indexOfFirst { it is LedgerEntry.Allocation }
        val allocation = valid[allocationIndex] as LedgerEntry.Allocation
        val settlementIndex = valid.indexOfFirst { it is LedgerEntry.Settlement }
        val settlement = valid[settlementIndex] as LedgerEntry.Settlement

        fun audit(entries: List<LedgerEntry>) = LedgerAuditor.reconstruct(
            snapshot.initialCashJpy, entries, snapshot.cashBalanceJpy, snapshot.lots,
            snapshot.orders.associateBy { it.order.orderId },
        )
        val changedExit = valid.toMutableList().also { it[allocationIndex] = allocation.copy(exitPrice = bd("150.005")) }
        assertFalse(audit(changedExit).valid)

        val changedExitAndPnl = valid.toMutableList().also {
            it[allocationIndex] = allocation.copy(exitPrice = bd("150.005"), unroundedProfitLoss = bd("2.000"))
        }
        assertFalse(audit(changedExitAndPnl).valid)

        val changedQuoteContents = valid.toMutableList().also {
            it[allocationIndex] = allocation.copy(quote = allocation.quote.copy(bid = bd("150.005")))
            it[settlementIndex] = settlement.copy(quote = settlement.quote.copy(receivedAt = settlement.quote.receivedAt.plusNanos(1)))
        }
        assertFalse(audit(changedQuoteContents).valid)
        assertFalse(audit(valid.filterIndexed { index, _ -> index != allocationIndex }).valid)
        assertFalse(audit(valid + allocation.copy(eventId = "allocation-duplicate-with-new-id")).valid)
        assertFalse(audit(valid.filterIndexed { index, _ -> index != settlementIndex }).valid)
        assertFalse(audit(valid + settlement.copy(eventId = "settlement-duplicate-with-new-id")).valid)
    }

    @Test
    fun auditorRequiresMatchingStateEvidenceForTriggerCancelExpireAndReject() {
        fun audit(snapshot: LedgerSnapshot, entries: List<LedgerEntry>) = LedgerAuditor.reconstruct(
            snapshot.initialCashJpy, entries, snapshot.cashBalanceJpy, snapshot.lots,
            snapshot.orders.associateBy { it.order.orderId },
        )

        val cancelled = Harness()
        assertTrue(cancelled.accept(open("evidence-cancel", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        cancelled.ledger.cancelOrder("evidence-cancel", "evidence-cancel-command", cancelled.marketTime, cancelled.currentCursor())
        val cancelledSnapshot = cancelled.ledger.snapshot()
        assertFalse(audit(cancelledSnapshot, cancelledSnapshot.entries.filterNot { it is LedgerEntry.OrderCancelled }).valid)

        val expired = Harness()
        val expiry = expired.marketTime.plusSeconds(5)
        assertTrue(expired.accept(open("evidence-expire", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000", expiry)) is LedgerResult.Accepted)
        expired.ledger.advanceVirtualTime("evidence-expire-command", expiry, expired.currentCursor())
        val expiredSnapshot = expired.ledger.snapshot()
        assertFalse(audit(expiredSnapshot, expiredSnapshot.entries.filterNot { it is LedgerEntry.OrderExpired }).valid)

        val triggered = Harness()
        assertTrue(triggered.accept(open("evidence-trigger", "1", PositionSide.LONG, VirtualOrderKind.STOP, "150.010")) is LedgerResult.Accepted)
        applied(triggered.quote("150.011", "150.012"))
        val triggeredSnapshot = triggered.ledger.snapshot()
        assertFalse(audit(triggeredSnapshot, triggeredSnapshot.entries.filterNot { it is LedgerEntry.OrderTriggered }).valid)

        val rejected = Harness()
        assertTrue(rejected.accept(open("evidence-position", "1", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(rejected.quote("150.001", "150.003"))
        assertTrue(rejected.accept(close("evidence-close-a", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "151.000")) is LedgerResult.Accepted)
        assertTrue(rejected.accept(close("evidence-close-b", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "151.000")) is LedgerResult.Accepted)
        applied(rejected.quote("151.001", "151.003"))
        val rejectedSnapshot = rejected.ledger.snapshot()
        assertFalse(audit(rejectedSnapshot, rejectedSnapshot.entries.filterNot { it is LedgerEntry.OrderRejected }).valid)
    }

    @Test
    fun auditorRejectsLateFillAndIllegalTerminalOrderTransitions() {
        val h = Harness()
        val expiry = h.marketTime.plusSeconds(5)
        assertTrue(h.accept(open("audit-late-fill", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "151.000", expiry)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003", at = h.marketTime.plusSeconds(1)))
        val snapshot = h.ledger.snapshot()
        val fillIndex = snapshot.entries.indexOfFirst { it is LedgerEntry.Fill }
        val transitionIndex = snapshot.entries.indexOfFirst {
            it is LedgerEntry.OrderStateTransition && it.to == OrderStatus.FILLED
        }
        val fill = snapshot.entries[fillIndex] as LedgerEntry.Fill
        val transition = snapshot.entries[transitionIndex] as LedgerEntry.OrderStateTransition
        val late = snapshot.entries.toMutableList().also {
            it[fillIndex] = fill.copy(virtualAt = expiry, cursor = fill.cursor.copy(eventOrdinal = fill.cursor.eventOrdinal + 1))
            it[transitionIndex] = transition.copy(virtualAt = expiry, cursor = transition.cursor?.copy(eventOrdinal = transition.cursor.eventOrdinal + 1))
        }
        fun audit(entries: List<LedgerEntry>) = LedgerAuditor.reconstruct(
            snapshot.initialCashJpy, entries, snapshot.cashBalanceJpy, snapshot.lots,
            snapshot.orders.associateBy { it.order.orderId },
        )
        assertFalse(audit(late).valid)

        val cancelledAfterFill = snapshot.entries.toMutableList().apply {
            add(LedgerEntry.OrderCancelled(
                eventId = "tampered-cancel-after-fill", orderId = fill.orderId,
                reason = "invalid post-fill cancellation", sourceEventId = fill.quote.eventId,
                commandId = "tampered-cancel-command", virtualAt = fill.virtualAt.plusSeconds(1),
                cursor = fill.cursor, balanceBefore = snapshot.cashBalanceJpy, balanceAfter = snapshot.cashBalanceJpy,
            ))
            add(LedgerEntry.OrderStateTransition(
                eventId = "tampered-transition-after-fill", orderId = fill.orderId,
                from = OrderStatus.FILLED, to = OrderStatus.CANCELLED, reason = "invalid transition",
                sourceEventId = fill.quote.eventId, commandId = "tampered-cancel-command",
                virtualAt = fill.virtualAt.plusSeconds(1), cursor = fill.cursor,
                balanceBefore = snapshot.cashBalanceJpy, balanceAfter = snapshot.cashBalanceJpy,
            ))
        }
        assertFalse(audit(cancelledAfterFill).valid)
    }

    @Test
    fun auditorRejectsOrderKindTransitionAndMismatchedTerminalEvidence() {
        fun audit(snapshot: LedgerSnapshot, entries: List<LedgerEntry>) = LedgerAuditor.reconstruct(
            snapshot.initialCashJpy, entries, snapshot.cashBalanceJpy, snapshot.lots,
            snapshot.orders.associateBy { it.order.orderId },
        )

        val stop = Harness()
        assertTrue(stop.accept(open("audit-stop-transition", "1", PositionSide.LONG, VirtualOrderKind.STOP, "151.000")) is LedgerResult.Accepted)
        val stopSnapshot = stop.ledger.snapshot()
        val workingIndex = stopSnapshot.entries.indexOfFirst {
            it is LedgerEntry.OrderStateTransition && it.to == OrderStatus.WORKING
        }
        val working = stopSnapshot.entries[workingIndex] as LedgerEntry.OrderStateTransition
        val illegalStopFill = stopSnapshot.entries.toMutableList().also {
            it[workingIndex] = working.copy(to = OrderStatus.FILLED)
        }
        assertFalse(audit(stopSnapshot, illegalStopFill).valid)

        val cancelled = Harness()
        assertTrue(cancelled.accept(open("audit-cancel-evidence", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "149.000")) is LedgerResult.Accepted)
        cancelled.ledger.cancelOrder("audit-cancel-evidence", "audit-cancel-command", cancelled.marketTime, cancelled.currentCursor())
        val cancelledSnapshot = cancelled.ledger.snapshot()
        val cancelledIndex = cancelledSnapshot.entries.indexOfFirst {
            it is LedgerEntry.OrderStateTransition && it.to == OrderStatus.CANCELLED
        }
        val cancelledTransition = cancelledSnapshot.entries[cancelledIndex] as LedgerEntry.OrderStateTransition
        val wrongCause = cancelledSnapshot.entries.toMutableList().also {
            it[cancelledIndex] = cancelledTransition.copy(commandId = "different-command")
        }
        assertFalse(audit(cancelledSnapshot, wrongCause).valid)
        val wrongTime = cancelledSnapshot.entries.toMutableList().also {
            it[cancelledIndex] = cancelledTransition.copy(virtualAt = cancelledTransition.virtualAt!!.plusNanos(1))
        }
        assertFalse(audit(cancelledSnapshot, wrongTime).valid)
    }

    @Test
    fun persistedSnapshotJsonRoundTripsExactFinancialValuesAndJournal() {
        val h = Harness()
        assertTrue(h.accept(open("persist-open", "7", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(close("persist-close", "7", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.004", "150.006"))

        val snapshot = h.ledger.snapshot()
        val encoded = LedgerSnapshotCodec.encode(snapshot)
        val restored = LedgerSnapshotCodec.decode(encoded)

        assertEquals(snapshot, restored)
        assertTrue(restored.entries.any { it is LedgerEntry.Allocation })
        assertTrue(restored.entries.any { it is LedgerEntry.Settlement })
        assertTrue(encoded.contains("150.006"))
        assertFalse(encoded.contains("150.006E"))
    }

    @Test
    fun failedDurableCommitKeepsFinancialStateAtPreviousCheckpointAndHalts() {
        var failWrites = false
        var durable: LedgerSnapshot? = null
        val committer = LedgerSnapshotCommitter { _, snapshot ->
            if (failWrites) return@LedgerSnapshotCommitter LedgerCommitOutcome.NotCommitted("injected storage failure")
            durable = snapshot
            LedgerCommitOutcome.Committed(snapshot.commitRevision)
        }
        val h = Harness(committer = committer)
        val before = requireNotNull(durable)
        failWrites = true

        val result = h.accept(open("storage-fail-order", "1", PositionSide.LONG))

        assertTrue(result is LedgerResult.IntegrityFailure)
        assertTrue(h.ledger.snapshot().halted)
        assertTrue(h.ledger.snapshot().orders.isEmpty())
        assertEquals(before.entries, h.ledger.snapshot().entries)
        assertEquals(before.entries, requireNotNull(durable).entries)
        assertTrue(h.ledger.persistenceCommitFailure() is LedgerCommitOutcome.NotCommitted)
    }

    @Test
    fun failedAccountCreationIsSurfacedInsteadOfReturningAnInMemoryOnlyLedger() {
        val failure = assertThrows(LedgerAccountCreationException::class.java) {
            VirtualLedger(
                accountId = "create-fail",
                instrument = VirtualInstrument(CurrencyPair.of("EUR", "JPY"), bd("0.001")),
                initialCashJpy = bd("1000"),
                snapshotCommitter = LedgerSnapshotCommitter { _, _ -> LedgerCommitOutcome.NotCommitted("disk write rejected") },
            )
        }

        assertTrue(failure.outcome is LedgerCommitOutcome.NotCommitted)
    }

    @Test
    fun ambiguousCommitOutcomeIsDistinctAndRequiresReload() {
        var uncertain = false
        var durable: LedgerSnapshot? = null
        val committer = LedgerSnapshotCommitter { _, snapshot ->
            if (uncertain) LedgerCommitOutcome.OutcomeUnknown("simulated lost commit response")
            else {
                durable = snapshot
                LedgerCommitOutcome.Committed(snapshot.commitRevision)
            }
        }
        val h = Harness(committer = committer)
        val prior = requireNotNull(durable)
        uncertain = true

        val result = h.accept(open("unknown-commit", "1", PositionSide.LONG))

        assertTrue(result is LedgerResult.IntegrityFailure)
        assertTrue(h.ledger.persistenceCommitFailure() is LedgerCommitOutcome.OutcomeUnknown)
        assertTrue(h.ledger.snapshot().halted)
        assertEquals(prior.commitRevision, h.ledger.snapshot().commitRevision)
        assertEquals(prior.entries, h.ledger.snapshot().entries)
    }

    @Test
    fun restoreAuditsJournalCancelsOldSessionOrdersAndStartsWithoutMarketData() {
        var durable: LedgerSnapshot? = null
        val committer = LedgerSnapshotCommitter { _, snapshot ->
            durable = snapshot
            LedgerCommitOutcome.Committed(snapshot.commitRevision)
        }
        val h = Harness(committer = committer)
        assertTrue(h.accept(open("restore-open", "5", PositionSide.LONG)) is LedgerResult.Accepted)
        applied(h.quote("150.001", "150.003"))
        assertTrue(h.accept(open("restore-pending", "1", PositionSide.LONG, VirtualOrderKind.LIMIT, "140.000")) is LedgerResult.Accepted)
        val checkpoint = requireNotNull(durable)

        val restored = VirtualLedger.restore(checkpoint, VirtualInstrument(h.pair, h.priceIncrement), committer = committer)

        assertTrue(restored.audit().valid)
        assertEquals(OrderStatus.FILLED, restored.snapshot().orders.single { it.order.orderId == "restore-open" }.status)
        assertEquals(OrderStatus.CANCELLED, restored.snapshot().orders.single { it.order.orderId == "restore-pending" }.status)
        assertEquals(bd("5"), restored.snapshot().lots.single().remainingQuantity)
        assertTrue(restored.accountValuation(h.marketTime.plusSeconds(1), h.currentElapsed() + 1) is AccountValuation.Unavailable)
        assertTrue(requireNotNull(durable).entries.any {
            it is LedgerEntry.OrderCancelled && it.commandId?.startsWith("recovery-cancel:") == true
        })
        val recoveredSnapshot = requireNotNull(durable)
        assertTrue("recovery input log must independently replay: ${VirtualLedger.replay(recoveredSnapshot).errors}", VirtualLedger.replay(recoveredSnapshot).valid)
    }

    @Test
    fun restoreRejectsSyntheticInputFingerprintMismatch() {
        val h = Harness()
        val checkpoint = h.ledger.snapshot()
        val firstEventId = checkpoint.processedEventFingerprints.keys.first()
        val corrupted = checkpoint.copy(
            processedEventFingerprints = checkpoint.processedEventFingerprints + (firstEventId to "tampered"),
        )

        assertThrows(IllegalArgumentException::class.java) {
            VirtualLedger.restore(
                corrupted,
                VirtualInstrument(h.pair, h.priceIncrement),
                committer = LedgerSnapshotCommitter { _, snapshot -> LedgerCommitOutcome.Committed(snapshot.commitRevision) },
            )
        }
    }

    private fun open(
        id: String,
        quantity: String,
        side: PositionSide,
        kind: VirtualOrderKind = VirtualOrderKind.MARKET,
        triggerPrice: String? = null,
        expiresAt: Instant? = null,
    ) = VirtualOrder(id, CurrencyPair.of("EUR", "JPY"), OrderAction.OPEN, side, bd(quantity), kind, triggerPrice?.let(::bd), expiresAt)

    private fun close(
        id: String,
        quantity: String,
        side: PositionSide,
        kind: VirtualOrderKind = VirtualOrderKind.MARKET,
        triggerPrice: String? = null,
        expiresAt: Instant? = null,
    ) = VirtualOrder(id, CurrencyPair.of("EUR", "JPY"), OrderAction.CLOSE, side, bd(quantity), kind, triggerPrice?.let(::bd), expiresAt)

    private fun applied(result: MarketEventResult): MarketEventResult.Applied = result as? MarketEventResult.Applied
        ?: error("expected applied market event, got $result")

}
