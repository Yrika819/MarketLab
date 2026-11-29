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

    @Test fun midCandleUsesExactBidAskMidAndCorrectOhlc() {
        val aggregator = CandleAggregator(pair, Timeframe.M1, PriceBasis.MID)
        aggregator.accept(quote("00:00:10Z", "150.000", "150.008"))
        val update = aggregator.accept(quote("00:00:40Z", "150.010", "150.018")).last() as CandleUpdate.Changed
        assertEquals(BigDecimal("150.004"), update.candle.open)
        assertEquals(BigDecimal("150.014"), update.candle.high)
        assertEquals(BigDecimal("150.004"), update.candle.low)
        assertEquals(BigDecimal("150.014"), update.candle.close)
        assertEquals(PriceBasis.MID, update.candle.basis)
        assertEquals(source, update.candle.source)
        assertFalse(update.candle.isFinal)
    }

    @Test fun bidAndAskBasesAreExplicitAndHaveNoVolumeField() {
        val bidAggregator = CandleAggregator(pair, Timeframe.M5, PriceBasis.BID)
        val askAggregator = CandleAggregator(pair, Timeframe.M5, PriceBasis.ASK)
        val quote = quote("00:00:10Z", "150.000", "150.008")
        val bid = (bidAggregator.accept(quote).single() as CandleUpdate.Changed).candle
        val ask = (askAggregator.accept(quote).single() as CandleUpdate.Changed).candle
        assertEquals(PriceBasis.BID, bid.basis)
        assertEquals(BigDecimal("150.000"), bid.close)
        assertEquals(PriceBasis.ASK, ask.basis)
        assertEquals(BigDecimal("150.008"), ask.close)
    }

    @Test fun timeframesUseUtcEpochAlignedBoundaries() {
        val boundaries = listOf(
            Timeframe.M1 to "00:01:00Z",
            Timeframe.M5 to "00:05:00Z",
            Timeframe.M15 to "00:15:00Z",
            Timeframe.H1 to "01:00:00Z",
        )
        for ((timeframe, boundary) in boundaries) {
            val aggregator = CandleAggregator(pair, timeframe)
            aggregator.accept(quote("00:00:59Z", "150.000", "150.008"))
            val changes = aggregator.accept(quote(boundary, "150.001", "150.009"))
            val previous = changes.filterIsInstance<CandleUpdate.Changed>().first()
            assertTrue(previous.candle.isFinal)
            assertEquals(Instant.parse("2026-11-30T00:00:00Z"), previous.candle.start)
            assertEquals(Instant.parse("2026-11-30T${boundary}"), previous.candle.endExclusive)
        }
    }

    @Test fun skippedPeriodsAreReportedWithoutSyntheticBars() {
        val aggregator = CandleAggregator(pair, Timeframe.M1)
        aggregator.accept(quote("00:00:10Z", "150.000", "150.008"))
        val changes = aggregator.accept(quote("00:03:00Z", "150.001", "150.009"))
        val missing = changes.filterIsInstance<CandleUpdate.MissingPeriod>().single()
        assertEquals(Instant.parse("2026-11-30T00:01:00Z"), missing.fromInclusive)
        assertEquals(Instant.parse("2026-11-30T00:03:00Z"), missing.toExclusive)
        assertEquals(2, changes.filterIsInstance<CandleUpdate.Changed>().size)
    }

    @Test fun openCandleOnlyFinalizesAfterWatermarkCrossesEnd() {
        val aggregator = CandleAggregator(pair, Timeframe.M1)
        val oldQuote = quote("00:00:10Z", "150.000", "150.008")
        aggregator.accept(oldQuote)
        assertTrue(aggregator.advanceWatermark(Instant.parse("2026-11-30T00:00:59Z")).isEmpty())
        val final = aggregator.advanceWatermark(Instant.parse("2026-11-30T00:01:00Z")).single() as CandleUpdate.Changed
        assertTrue(final.candle.isFinal)
        assertTrue(aggregator.advanceWatermark(Instant.parse("2026-11-30T00:02:00Z")).isEmpty())
        assertEquals(CandleRejectReason.WINDOW_FINALIZED, ((aggregator.accept(oldQuote).single()) as CandleUpdate.Rejected).reason)
    }

    @Test fun wrongPairClosedFutureDuplicateAndOutOfOrderQuotesAreRejected() {
        val aggregator = CandleAggregator(pair, Timeframe.M1)
        val initial = quote("00:00:10Z", "150.000", "150.008")
        aggregator.accept(initial)
        assertEquals(CandleRejectReason.DUPLICATE, ((aggregator.accept(initial).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.OUT_OF_ORDER, ((aggregator.accept(quote("00:00:09Z", "150.000", "150.008" )).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.MARKET_CLOSED, ((aggregator.accept(quote("00:00:20Z", "150.000", "150.008", status = MarketStatus.CLOSED)).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.INVALID_FUTURE, ((aggregator.accept(quote("00:00:20Z", "150.000", "150.008", receivedOffsetSeconds = -1)).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.WRONG_PAIR, ((aggregator.accept(quote("00:00:20Z", "150.000", "150.008", anotherPair = CurrencyPair.of("EUR", "JPY"))).single()) as CandleUpdate.Rejected).reason)
        assertEquals(CandleRejectReason.WRONG_SOURCE, ((aggregator.accept(quote("00:00:21Z", "150.000", "150.008", anotherSource = QuoteSource.Synthetic("different", 2))).single()) as CandleUpdate.Rejected).reason)
    }

    private fun quote(
        time: String,
        bid: String,
        ask: String,
        status: MarketStatus = MarketStatus.OPEN,
        receivedOffsetSeconds: Long = 0,
        anotherPair: CurrencyPair = pair,
        anotherSource: QuoteSource = source,
    ): MarketQuote {
        val marketTime = Instant.parse("2026-11-30T$time")
        return MarketQuote.create(
            anotherPair,
            BigDecimal(bid),
            BigDecimal(ask),
            marketTime,
            marketTime.plusSeconds(receivedOffsetSeconds),
            10_000_000_000,
            anotherSource,
            sequence = marketTime.epochSecond,
            marketStatus = status,
            priceIncrement = BigDecimal("0.001"),
        )
    }
}
