package com.yrika819.marketlab.core.marketdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class CandleAggregatorTest {
    private val pair = CurrencyPair.of("USD", "JPY")
    private val source = QuoteSource.Synthetic("candle-test", 1)
    private val session = "candle-session"
    private val origin = Instant.parse("2026-11-30T00:00:00Z")

    @Test fun midCandleUsesExactBidAskMidAndCorrectOhlc() {
        val aggregator = eventReadyAggregator(Timeframe.M1, PriceBasis.MID)
        aggregator.accept(quote(10, "150.000", "150.008"))
        val update = aggregator.accept(quote(40, "150.010", "150.018")).last() as CandleUpdate.Changed
        assertEquals(BigDecimal("150.004"), update.candle.open)
        assertEquals(BigDecimal("150.014"), update.candle.high)
        assertEquals(BigDecimal("150.004"), update.candle.low)
        assertEquals(BigDecimal("150.014"), update.candle.close)
        assertEquals(PriceBasis.MID, update.candle.basis)
        assertEquals(source, update.candle.source)
        assertEquals(session, update.candle.sessionId)
        assertFalse(update.candle.isFinal)
    }

    @Test fun bidAndAskBasesAreExplicitAndNoVolumeIsCreated() {
        val bidAggregator = eventReadyAggregator(Timeframe.M5, PriceBasis.BID)
        val askAggregator = eventReadyAggregator(Timeframe.M5, PriceBasis.ASK)
        val quote = quote(10, "150.000", "150.008")
        val bid = (bidAggregator.accept(quote).single() as CandleUpdate.Changed).candle
        val ask = (askAggregator.accept(quote).single() as CandleUpdate.Changed).candle
        assertEquals(PriceBasis.BID, bid.basis)
        assertEquals(BigDecimal("150.000"), bid.close)
        assertEquals(PriceBasis.ASK, ask.basis)
        assertEquals(BigDecimal("150.008"), ask.close)
        assertFalse(Candle::class.java.declaredFields.any { it.name.contains("volume", ignoreCase = true) })
    }

    @Test fun allTimeframesUseUtcEpochAlignedHalfOpenWindows() {
        val cases = listOf(
            Timeframe.M1 to 60L,
            Timeframe.M5 to 300L,
            Timeframe.M15 to 900L,
            Timeframe.H1 to 3_600L,
        )
        for ((timeframe, seconds) in cases) {
            val aggregator = eventReadyAggregator(timeframe)
            aggregator.accept(quote(seconds - 1, "150.000", "150.008"))
            val changes = aggregator.accept(quote(seconds, "150.001", "150.009"))
            val previous = changes.filterIsInstance<CandleUpdate.Changed>().first().candle
            assertTrue(previous.isFinal)
            assertEquals(origin, previous.start)
            assertEquals(origin.plusSeconds(seconds), previous.endExclusive)
            assertEquals(CandleFinalization.WATERMARK, previous.finalization)
        }
    }

    @Test fun emptyPeriodsAreReportedAfterWatermarkFinalizationWithoutBars() {
        val aggregator = eventReadyAggregator(Timeframe.M1)
        aggregator.accept(quote(10, "150.000", "150.008"))
        val final = aggregator.advanceWatermark(origin.plusSeconds(60))
        assertEquals(CandleFinalization.WATERMARK, (final.single() as CandleUpdate.Changed).candle.finalization)
        val gaps = aggregator.advanceWatermark(origin.plusSeconds(180))
        val missing = gaps.single() as CandleUpdate.MissingPeriod
        assertEquals(origin.plusSeconds(60), missing.fromInclusive)
        assertEquals(origin.plusSeconds(180), missing.toExclusive)
        assertEquals(MissingPeriodCause.NO_QUOTES, missing.cause)
        assertTrue(aggregator.advanceWatermark(origin.plusSeconds(180)).isEmpty())
        assertEquals(CandleRejectReason.WATERMARK_REVERSED,
            ((aggregator.advanceWatermark(origin.plusSeconds(179)).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.WINDOW_FINALIZED,
            ((aggregator.accept(quote(120, "150.001", "150.009")).single()) as CandleUpdate.Rejected).reason)
        val newPeriod = aggregator.accept(quote(180, "150.002", "150.010"))
        assertTrue(newPeriod.none { it is CandleUpdate.MissingPeriod })
    }

    @Test fun lateQuoteCannotMixIntoWatermarkedOrAlreadyClosedSessionWindow() {
        val aggregator = eventReadyAggregator(Timeframe.M1)
        aggregator.accept(quote(10, "150.000", "150.008"))
        aggregator.advanceWatermark(origin.plusSeconds(60))
        assertEquals(CandleRejectReason.WINDOW_FINALIZED,
            ((aggregator.accept(quote(59, "150.001", "150.009")).single()) as CandleUpdate.Rejected).reason)
    }

    @Test fun closeGapAndDisconnectHaveDifferentOutcomesAndDoNotSynthesizeBars() {
        val closedAggregator = eventReadyAggregator()
        val close = MarketDataEvent.MarketStatusChanged(MarketStatus.CLOSED, source, pair, session, 6, origin.plusSeconds(20), 20)
        closedAggregator.accept(quote(10, "150.000", "150.008", ordinal = 5))
        assertEquals(UnavailableReason.MARKET_CLOSED,
            ((closedAggregator.accept(close).last()) as CandleUpdate.Unavailable).reason)
        assertTrue(closedAggregator.accept(quote(30, "150.000", "150.008", ordinal = 7)).none { it is CandleUpdate.Changed })
        val closedMissing = closedAggregator.advanceWatermark(origin.plusSeconds(180)).filterIsInstance<CandleUpdate.MissingPeriod>().single()
        assertEquals(MissingPeriodCause.MARKET_CLOSED, closedMissing.cause)

        val gapAggregator = eventReadyAggregator()
        val gap = MarketDataEvent.Gap(source, pair, session, 5, origin.plusSeconds(20), 20, GapReason.MISSING_UPDATE)
        assertEquals(UnavailableReason.DATA_GAP,
            ((gapAggregator.accept(gap).last()) as CandleUpdate.Unavailable).reason)
        assertTrue(gapAggregator.accept(quote(30, "150.000", "150.008", ordinal = 6)).any { it is CandleUpdate.Changed })

        val disconnectedAggregator = eventReadyAggregator()
        val down = MarketDataEvent.ConnectionChanged(ConnectionState.DISCONNECTED, source, pair, session, 6, origin.plusSeconds(20), 20)
        disconnectedAggregator.accept(quote(10, "150.000", "150.008", ordinal = 5))
        assertEquals(UnavailableReason.DISCONNECTED,
            ((disconnectedAggregator.accept(down).last()) as CandleUpdate.Unavailable).reason)
        assertEquals(MissingPeriodCause.DISCONNECTED,
            disconnectedAggregator.advanceWatermark(origin.plusSeconds(180)).filterIsInstance<CandleUpdate.MissingPeriod>().single().cause)
    }

    @Test fun reconnectUsesNewSessionAndDoesNotCombineOldCandle() {
        val aggregator = eventReadyAggregator()
        aggregator.accept(quote(10, "150.000", "150.008", ordinal = 5))
        val down = MarketDataEvent.ConnectionChanged(ConnectionState.DISCONNECTED, source, pair, session, 6, origin.plusSeconds(15), 15)
        val interrupted = aggregator.accept(down).filterIsInstance<CandleUpdate.Changed>().single().candle
        assertEquals(CandleFinalization.SESSION_INTERRUPTED, interrupted.finalization)
        val newSession = "$session-reconnected"
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, newSession, 7, origin.plusSeconds(20), 20))
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, newSession, 8, origin.plusSeconds(20), 20))
        aggregator.accept(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, pair, newSession, 9, origin.plusSeconds(20), 20))
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, newSession, 10, origin.plusSeconds(20), 20))
        assertEquals(CandleRejectReason.WINDOW_FINALIZED,
            ((aggregator.accept(quote(30, "150.001", "150.009", sessionId = newSession, ordinal = 11)).single()) as CandleUpdate.Rejected).reason)
        val nextWindow = aggregator.accept(quote(70, "150.001", "150.009", sessionId = newSession, ordinal = 12))
        val candle = nextWindow.filterIsInstance<CandleUpdate.Changed>().single().candle
        assertEquals(newSession, candle.sessionId)
        assertEquals(origin.plusSeconds(60), candle.start)
        assertEquals(CandleRejectReason.SESSION_NOT_STARTED,
            ((aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, session, 11, origin.plusSeconds(18), 18)).single()) as CandleUpdate.Rejected).reason)
    }

    @Test fun orderingGuardAndCandlesAgreeOnScaleDuplicateAndSameTimeAmbiguity() {
        val aggregator = eventReadyAggregator(Timeframe.M1)
        val first = quote(10, "150.000", "150.008")
        aggregator.accept(first)
        assertEquals(CandleRejectReason.DUPLICATE,
            ((aggregator.accept(first.copy(bid = BigDecimal("150.0"), ask = BigDecimal("150.0080"), eventOrdinal = 12, sequence = 12, receivedElapsedNanos = first.receivedElapsedNanos + 1)).single()) as CandleUpdate.Rejected).reason)
        val sameTimeWithoutProviderOrder = first.copy(bid = BigDecimal("150.001"), ask = BigDecimal("150.009"), eventOrdinal = 13, sequence = null, receivedElapsedNanos = first.receivedElapsedNanos + 2)
        assertEquals(CandleRejectReason.OUT_OF_ORDER, ((aggregator.accept(sameTimeWithoutProviderOrder).single()) as CandleUpdate.Rejected).reason)
        val outOfOrder = quote(9, "150.000", "150.008", ordinal = 4)
        assertEquals(CandleRejectReason.OUT_OF_ORDER, ((aggregator.accept(outOfOrder).single()) as CandleUpdate.Rejected).reason)
    }

    @Test fun unrelatedHighOrdinalEventsAndInvalidSessionSwitchDoNotConsumeOrdinalOrMutateBar() {
        val aggregator = eventReadyAggregator(Timeframe.M1)
        val first = quote(10, "150.000", "150.008", ordinal = 5)
        val firstCandle = (aggregator.accept(first).single() as CandleUpdate.Changed).candle

        val wrongPair = first.copy(pair = CurrencyPair.of("EUR", "JPY"), eventOrdinal = 10_000)
        assertEquals(CandleRejectReason.WRONG_PAIR,
            (aggregator.accept(MarketDataEvent.QuoteReceived(wrongPair)).single() as CandleUpdate.Rejected).reason)
        val wrongSource = first.copy(source = QuoteSource.Synthetic("other", 1), eventOrdinal = 10_001)
        assertEquals(CandleRejectReason.WRONG_SOURCE,
            (aggregator.accept(MarketDataEvent.QuoteReceived(wrongSource)).single() as CandleUpdate.Rejected).reason)
        val wrongSessionGap = MarketDataEvent.Gap(source, pair, "other-session", 10_002, origin.plusSeconds(20), 20, GapReason.MISSING_UPDATE)
        assertEquals(CandleRejectReason.SESSION_NOT_STARTED,
            (aggregator.accept(wrongSessionGap).single() as CandleUpdate.Rejected).reason)
        val invalidSwitch = MarketDataEvent.ConnectionChanged(
            ConnectionState.CONNECTING, source, pair, "unauthorized-session", 10_003, origin.plusSeconds(21), 21,
        )
        assertEquals(CandleRejectReason.SESSION_NOT_STARTED,
            (aggregator.accept(invalidSwitch).single() as CandleUpdate.Rejected).reason)

        val next = quote(11, "150.001", "150.009", ordinal = 6)
        val accepted = (aggregator.accept(next).single() as CandleUpdate.Changed).candle
        assertEquals(firstCandle.open, accepted.open)
        assertEquals(BigDecimal("150.005"), accepted.close)
        assertEquals(firstCandle.start, accepted.start)
    }

    @Test fun quoteBeforeConnectionOrInUnstartedSessionIsRejectedWithoutConsumingOrdinal() {
        val unstarted = CandleAggregator(pair, Timeframe.M1)
        val quote = quote(10, "150.000", "150.008", ordinal = 50_000)
        assertEquals(CandleRejectReason.SESSION_NOT_STARTED,
            (unstarted.accept(MarketDataEvent.QuoteReceived(quote)).single() as CandleUpdate.Rejected).reason)
        val started = eventReadyAggregator(Timeframe.M1)
        assertTrue(started.accept(quote(10, "150.000", "150.008", ordinal = 5)).single() is CandleUpdate.Changed)
    }

    private fun eventReadyAggregator(timeframe: Timeframe = Timeframe.M1, basis: PriceBasis = PriceBasis.MID): CandleAggregator {
        val aggregator = CandleAggregator(pair, timeframe, basis)
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING, source, pair, session, 1, origin, 0))
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA, source, pair, session, 2, origin, 0))
        aggregator.accept(MarketDataEvent.MarketStatusChanged(MarketStatus.OPEN, source, pair, session, 3, origin, 0))
        aggregator.accept(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED, source, pair, session, 4, origin, 0))
        return aggregator
    }

    private fun quote(
        second: Long,
        bid: String,
        ask: String,
        status: MarketStatus = MarketStatus.OPEN,
        receivedOffsetSeconds: Long = 0,
        anotherPair: CurrencyPair = pair,
        anotherSource: QuoteSource = source,
        sessionId: String = session,
        ordinal: Long = second + 1,
    ): MarketQuote {
        val marketTime = origin.plusSeconds(second)
        val receiveTime = marketTime.plusSeconds(receivedOffsetSeconds)
        return MarketQuote.create(
            anotherPair, BigDecimal(bid), BigDecimal(ask), marketTime, receiveTime,
            second * 1_000_000_000 + receivedOffsetSeconds * 1_000_000_000,
            anotherSource, sequence = ordinal, marketStatus = status,
            priceIncrement = BigDecimal("0.001"), generatedAt = marketTime,
            sessionId = sessionId, eventOrdinal = ordinal,
        )
    }
}
