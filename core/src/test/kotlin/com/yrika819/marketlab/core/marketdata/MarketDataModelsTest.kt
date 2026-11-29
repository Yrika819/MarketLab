package com.yrika819.marketlab.core.marketdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

class MarketDataModelsTest {
    private val pair = CurrencyPair.of("USD", "JPY")
    private val source = QuoteSource.Synthetic("unit-test", 7L)
    private val time = Instant.parse("2026-11-30T01:02:03Z")

    @Test fun pairParsingRequiresRealDistinctIsoCurrencies() {
        assertEquals(pair, CurrencyPair.parse("USD/JPY"))
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.parse("USDJPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("usd", "JPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("ZZZ", "JPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("USD", "USD") }
    }

    @Test fun pricesRetainDecimalScaleAndSpreadIsCalculatedOnce() {
        val quote = quote(bid = "150.0000", ask = "150.0080")
        assertEquals(4, quote.bid.scale())
        assertEquals(4, quote.ask.scale())
        assertEquals(BigDecimal("0.00001"), quote.priceIncrement)
        assertEquals(BigDecimal("0.0080"), quote.spread)
    }

    @Test fun quoteRejectsNonPositiveAndCrossedPrices() {
        assertThrows(IllegalArgumentException::class.java) { quote(bid = "0", ask = "1") }
        assertThrows(IllegalArgumentException::class.java) { quote(bid = "2", ask = "1") }
        assertThrows(IllegalArgumentException::class.java) {
            quote(bid = "150.0001", ask = "150.001", priceIncrement = BigDecimal("0.001"))
        }
    }

    @Test fun freshnessPolicyDistinguishesFreshStaleAndUnavailableBoundaries() {
        val quote = quote()
        val policy = FreshnessPolicy()
        assertEquals(QuoteFreshness.FRESH, freshness(quote, 5))
        assertEquals(QuoteFreshness.STALE, freshness(quote, 6))
        assertEquals(QuoteFreshness.STALE, freshness(quote, 30))
        assertEquals(QuoteFreshness.UNAVAILABLE, freshness(quote, 31))
        assertEquals(Duration.ofSeconds(5), policy.freshThrough)
    }

    @Test fun futureMarketTimeAndFutureMonotonicReceiptAreNotFresh() {
        val futureQuote = quote(marketTime = time.plusSeconds(1), receivedAt = time)
        assertEquals(QuoteFreshness.INVALID_FUTURE, freshness(futureQuote, 0))
        val normal = quote().copy(receivedElapsedNanos = 1_000_000_000)
        assertEquals(QuoteFreshness.INVALID_FUTURE, QuoteFreshnessEvaluator.classify(normal, time, 0, FreshnessPolicy()))
    }

    @Test fun executionRequiresFreshOpenPostAcceptanceQuoteAndConnection() {
        val quote = quote()
        val ready = QuoteAvailabilityEvaluator.classify(quote, ConnectionState.CONNECTED, false, time.plusSeconds(1), 1_000_000_000)
        assertTrue(ExecutableQuotePolicy.isEligible(ready, time))
        assertFalse(ExecutableQuotePolicy.isEligible(ready, time.plusSeconds(1)))
        val disconnected = QuoteAvailabilityEvaluator.classify(quote, ConnectionState.DISCONNECTED, false, time.plusSeconds(1), 1_000_000_000)
        assertFalse(ExecutableQuotePolicy.isEligible(disconnected, time))
        val closed = QuoteAvailabilityEvaluator.classify(quote.copy(marketStatus = MarketStatus.CLOSED), ConnectionState.CONNECTED, false, time.plusSeconds(1), 1_000_000_000)
        assertFalse(ExecutableQuotePolicy.isEligible(closed, time))
        val stale = QuoteAvailabilityEvaluator.classify(quote, ConnectionState.CONNECTED, false, time.plusSeconds(31), 31_000_000_000)
        assertFalse(ExecutableQuotePolicy.isEligible(stale, time))
    }

    @Test fun availabilitySeparatesNoDataGapStaleClosedDisconnectedAndInvalid() {
        assertEquals(QuoteAvailability.NO_DATA, QuoteAvailabilityEvaluator.classify(null, ConnectionState.CONNECTED_NO_DATA, false, time, 0).availability)
        assertEquals(QuoteAvailability.DATA_UNAVAILABLE, QuoteAvailabilityEvaluator.classify(quote(), ConnectionState.CONNECTED, true, time, 0).availability)
        assertEquals(QuoteAvailability.STALE, QuoteAvailabilityEvaluator.classify(quote(), ConnectionState.CONNECTED, false, time.plusSeconds(6), 6_000_000_000).availability)
        assertEquals(QuoteAvailability.MARKET_CLOSED, QuoteAvailabilityEvaluator.classify(quote().copy(marketStatus = MarketStatus.CLOSED), ConnectionState.CONNECTED, false, time, 0).availability)
        assertEquals(QuoteAvailability.DISCONNECTED, QuoteAvailabilityEvaluator.classify(quote(), ConnectionState.DISCONNECTED, false, time, 0).availability)
        assertEquals(QuoteAvailability.INVALID, QuoteAvailabilityEvaluator.classify(quote(marketTime = time.plusSeconds(1)), ConnectionState.CONNECTED, false, time.plusSeconds(1), 0).availability)
    }

    @Test fun sequenceGuardRejectsDuplicateAndReversedTimeAndRecoversAfterGap() {
        val guard = QuoteSequenceGuard()
        val first = quote(sequence = 1)
        assertTrue(guard.accept(first) is QuoteAcceptance.Accepted)
        assertEquals(QuoteRejection.DUPLICATE, (guard.accept(first) as QuoteAcceptance.Rejected).reason)
        val older = quote(marketTime = time.minusSeconds(1), receivedAt = time, sequence = 2)
        assertEquals(QuoteRejection.OUT_OF_ORDER, (guard.accept(older) as QuoteAcceptance.Rejected).reason)
        guard.markGap(source, pair)
        val next = quote(marketTime = time.plusSeconds(1), receivedAt = time.plusSeconds(1), elapsed = 1_000_000_000, sequence = 2)
        val accepted = guard.accept(next) as QuoteAcceptance.Accepted
        assertTrue(accepted.recoveredFromGap)
        assertFalse((guard.accept(quote(marketTime = time.plusSeconds(2), receivedAt = time.plusSeconds(2), elapsed = 2_000_000_000, sequence = 3)) as QuoteAcceptance.Accepted).recoveredFromGap)
        val reversedReceiveClock = quote(marketTime = time.plusSeconds(3), receivedAt = time.plusSeconds(3), elapsed = 1_500_000_000, sequence = 4)
        assertEquals(QuoteRejection.OUT_OF_ORDER, (guard.accept(reversedReceiveClock) as QuoteAcceptance.Rejected).reason)
    }

    @Test fun sequenceGuardRejectsFutureAndAmbiguousSameTimestampEvents() {
        val guard = QuoteSequenceGuard()
        assertEquals(QuoteRejection.INVALID_FUTURE, (guard.accept(quote(marketTime = time.plusSeconds(1))) as QuoteAcceptance.Rejected).reason)
        guard.accept(quote())
        val changedAtSameTime = quote(bid = "150.001", ask = "150.009")
        assertEquals(QuoteRejection.AMBIGUOUS_SAME_TIME, (guard.accept(changedAtSameTime) as QuoteAcceptance.Rejected).reason)
    }

    private fun freshness(quote: MarketQuote, ageSeconds: Long) = QuoteFreshnessEvaluator.classify(
        quote,
        time.plusSeconds(ageSeconds),
        ageSeconds * 1_000_000_000,
        FreshnessPolicy(),
    )

    private fun quote(
        bid: String = "150.000",
        ask: String = "150.008",
        marketTime: Instant = time,
        receivedAt: Instant = time,
        elapsed: Long = 0,
        sequence: Long? = 1,
        priceIncrement: BigDecimal = BigDecimal("0.00001"),
    ) = MarketQuote.create(
        pair,
        BigDecimal(bid),
        BigDecimal(ask),
        marketTime,
        receivedAt,
        elapsed,
        source,
        sequence,
        MarketStatus.OPEN,
        priceIncrement,
    )
}
