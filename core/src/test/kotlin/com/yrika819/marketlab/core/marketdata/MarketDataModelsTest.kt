package com.yrika819.marketlab.core.marketdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

class MarketDataModelsTest {
    private val pair = CurrencyPair.of("USD", "JPY")
    private val source = QuoteSource.Synthetic("unit-test", 7L)
    private val time = Instant.parse("2026-11-30T01:02:03Z")
    private val session = "unit-test-session"

    @Test fun pairParsingRequiresRealDistinctIsoCurrencies() {
        assertEquals(pair, CurrencyPair.parse("USD/JPY"))
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.parse("USDJPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("usd", "JPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("ZZZ", "JPY") }
        assertThrows(IllegalArgumentException::class.java) { CurrencyPair.of("USD", "USD") }
    }

    @Test fun pricesRetainDecimalScaleAndSpreadIsCalculatedOnce() {
        val quote = quote(bid = "150.0000", ask = "150.0080", priceIncrement = BigDecimal("0.00001"))
        assertEquals(4, quote.bid.scale())
        assertEquals(4, quote.ask.scale())
        assertEquals(BigDecimal("0.00001"), quote.priceIncrement)
        assertEquals(BigDecimal("0.0080"), quote.spread)
    }

    @Test fun quoteRejectsNonPositiveCrossedAndMisalignedPrices() {
        assertThrows(IllegalArgumentException::class.java) { quote(bid = "0", ask = "1") }
        assertThrows(IllegalArgumentException::class.java) { quote(bid = "2", ask = "1") }
        assertThrows(IllegalArgumentException::class.java) {
            quote(bid = "150.0001", ask = "150.001", priceIncrement = BigDecimal("0.001"))
        }
    }

    @Test fun sourceGenerationTransferMarketAgeAndMonotonicAgeStayDistinct() {
        val delayed = quote(generatedAt = time.plusSeconds(2), receivedAt = time.plusSeconds(4))
        val assessment = QuoteFreshnessEvaluator.assess(delayed, time.plusSeconds(5), 1_000_000_000, FreshnessPolicy())
        assertEquals(QuoteFreshness.FRESH, assessment.freshness)
        assertEquals(Duration.ofSeconds(5), assessment.marketAge)
        assertEquals(Duration.ofSeconds(2), assessment.generationToReceiveDelay)
        assertEquals(Duration.ofSeconds(1), assessment.receiveAgeMonotonic)
        assertEquals(QuoteFreshness.STALE, freshness(quote(), time.plusSeconds(6), 6_000_000_000))
        val longTransfer = quote(generatedAt = time, receivedAt = time.plusSeconds(6))
        assertEquals(QuoteFreshness.UNAVAILABLE, freshness(longTransfer, time.plusSeconds(6), 0))
    }

    @Test fun futureUnknownAndRegressedClockDataFailClosed() {
        assertEquals(QuoteFreshness.INVALID_FUTURE, freshness(quote(marketTime = time.plusSeconds(1)), time, 0))
        assertEquals(QuoteFreshness.INVALID_FUTURE, freshness(quote(generatedAt = time.plusSeconds(1)), time, 0))
        assertEquals(QuoteFreshness.UNAVAILABLE, freshness(quote(marketTime = null), time, 0))
        assertEquals(QuoteFreshness.UNAVAILABLE, freshness(quote(generatedAt = null), time, 0))
        assertEquals(QuoteFreshness.CLOCK_REGRESSION, freshness(quote(receivedAt = time.plusSeconds(2)), time.plusSeconds(1), 0))
        assertEquals(QuoteFreshness.CLOCK_REGRESSION, freshness(quote(elapsed = 1_000_000_000), time, 0))
    }

    @Test fun quoteGuardRequiresSessionOrderAndUsesNumericDecimalEquality() {
        val guard = QuoteSequenceGuard()
        guard.beginSession(source, pair, session)
        assertTrue(guard.accept(quote(), time, 0) is QuoteAcceptance.Accepted)
        val scaleOnlyDuplicate = quote(bid = "150.0", ask = "150.0080", eventOrdinal = 2, elapsed = 1)
        assertEquals(QuoteRejection.DUPLICATE, (guard.accept(scaleOnlyDuplicate, time, 1) as QuoteAcceptance.Rejected).reason)
        val sameTimeNewEvent = quote(bid = "150.001", ask = "150.009", eventOrdinal = 3, sequence = 2, elapsed = 2)
        assertTrue(guard.accept(sameTimeNewEvent, time, 2) is QuoteAcceptance.Accepted)
        val sameTimeWithoutProviderOrder = quote(bid = "150.002", ask = "150.010", eventOrdinal = 4, sequence = null, elapsed = 3)
        assertEquals(QuoteRejection.AMBIGUOUS_SAME_TIME,
            (guard.accept(sameTimeWithoutProviderOrder, time, 3) as QuoteAcceptance.Rejected).reason)
        val reversed = quote(marketTime = time.minusSeconds(1), generatedAt = time.minusSeconds(1),
            receivedAt = time.plusSeconds(1), eventOrdinal = 4, sequence = 3, elapsed = 4)
        assertEquals(QuoteRejection.OUT_OF_ORDER, (guard.accept(reversed, time.plusSeconds(1), 4) as QuoteAcceptance.Rejected).reason)
    }

    @Test fun unstartedAndMismatchedSessionsAreRejectedBeforeQuoteFieldsOrOrdinals() {
        val guard = QuoteSequenceGuard()
        val futureUnstarted = quote(marketTime = time.plusSeconds(1), generatedAt = time.plusSeconds(2),
            receivedAt = time.plusSeconds(3), eventOrdinal = 50_000, sequence = 50_000)
        assertEquals(QuoteRejection.SESSION_NOT_STARTED,
            (guard.accept(futureUnstarted, time, 0) as QuoteAcceptance.Rejected).reason)

        guard.beginSession(source, pair, session)
        val futureWrongSession = futureUnstarted.copy(sessionId = "wrong-session", eventOrdinal = 50_001)
        assertEquals(QuoteRejection.SESSION_NOT_STARTED,
            (guard.accept(futureWrongSession, time, 0) as QuoteAcceptance.Rejected).reason)
        val valid = quote(eventOrdinal = 1, sequence = 1)
        assertTrue(guard.accept(valid, time, 0) is QuoteAcceptance.Accepted)
        val next = quote(marketTime = time.plusSeconds(1), generatedAt = time.plusSeconds(1),
            receivedAt = time.plusSeconds(1), eventOrdinal = 2, sequence = 2, elapsed = 1)
        assertTrue(guard.accept(next, time.plusSeconds(1), 1) is QuoteAcceptance.Accepted)
    }

    @Test fun gapOnlyRecoversOnFreshValidPriceAndNewSessionResetsSourceSequence() {
        val guard = QuoteSequenceGuard()
        guard.beginSession(source, pair, session)
        assertTrue(guard.accept(quote(), time, 0) is QuoteAcceptance.Accepted)
        guard.markGap(source, pair, session)
        val stale = quote(marketTime = time.plusSeconds(1), generatedAt = time.plusSeconds(1),
            receivedAt = time.plusSeconds(1), eventOrdinal = 2, sequence = 2, elapsed = 1)
        val staleAccepted = guard.accept(stale, time.plusSeconds(10), 6_000_000_000) as QuoteAcceptance.Accepted
        assertFalse(staleAccepted.recoveredFromGap)
        assertTrue(guard.isGapActive(source, pair, session))
        val fresh = quote(marketTime = time.plusSeconds(11), generatedAt = time.plusSeconds(11), receivedAt = time.plusSeconds(11),
            eventOrdinal = 3, sequence = 3, elapsed = 2)
        assertTrue((guard.accept(fresh, time.plusSeconds(11), 2) as QuoteAcceptance.Accepted).recoveredFromGap)
        val nextSession = "$session-reconnect"
        guard.beginSession(source, pair, nextSession)
        val oldSessionQuote = fresh.copy(sessionId = session, eventOrdinal = 4, sequence = 1)
        assertEquals(QuoteRejection.SESSION_NOT_STARTED,
            (guard.accept(oldSessionQuote, time.plusSeconds(11), 3) as QuoteAcceptance.Rejected).reason)
        val resetSequence = fresh.copy(sessionId = nextSession, eventOrdinal = 1, sequence = 1,
            marketTime = time.plusSeconds(12), generatedAt = time.plusSeconds(12), receivedAt = time.plusSeconds(12), receivedElapsedNanos = 3)
        assertTrue((guard.accept(resetSequence, time.plusSeconds(12), 3) as QuoteAcceptance.Accepted).recoveredFromGap)
    }

    @Test fun executionReevaluatesCurrentContextAndRequiresPostAcceptanceEventProof() {
        val acceptedAt = time
        val latest = quote(marketTime = time, generatedAt = time, receivedAt = time,
            elapsed = 1_000_000_000, eventOrdinal = 12, sequence = 12)
        val snapshot = snapshot(latest, observedAt = time.plusSeconds(1), observedElapsed = 2_000_000_000, lastOrdinal = 12)
        val order = AcceptedOrderPosition(source, pair, session, acceptedAt, 0, lastEventOrdinal = 11)
        assertTrue(ExecutableQuotePolicy.evaluate(snapshot, order, time.plusSeconds(1), 2_000_000_000) is ExecutionEligibility.Eligible)
        val staleSnapshot = snapshot.copy(observedAt = time.plusSeconds(7), observedElapsedNanos = 8_000_000_000)
        assertEquals(ExecutionRejection.NOT_FRESH, rejected(staleSnapshot, order, time.plusSeconds(7), 8_000_000_000))
        assertEquals(ExecutionRejection.STALE_CONTEXT,
            rejected(snapshot, order, time.plusSeconds(1), 2_300_000_001))

        val samePositionOrder = order.copy(lastEventOrdinal = latest.eventOrdinal)
        assertEquals(ExecutionRejection.NOT_AFTER_ORDER, rejected(snapshot, samePositionOrder, time.plusSeconds(1), 2_000_000_000))
        val unknownOrderPosition = order.copy(lastEventOrdinal = null)
        assertEquals(ExecutionRejection.ORDER_POSITION_UNKNOWN,
            rejected(snapshot, unknownOrderPosition, time.plusSeconds(1), 2_000_000_000))
        val preGenerated = latest.copy(marketTime = time.minusNanos(2), generatedAt = time.minusNanos(1))
        assertEquals(ExecutionRejection.NOT_AFTER_ORDER,
            rejected(snapshot(preGenerated, observedAt = time.plusSeconds(1), observedElapsed = 2_000_000_000, lastOrdinal = 12), order,
                time.plusSeconds(1), 2_000_000_000))
    }

    @Test fun executionRechecksConnectionMarketGapSourcePairAndSession() {
        val latest = quote(marketTime = time, generatedAt = time, receivedAt = time, elapsed = 1_000_000_000, eventOrdinal = 12, sequence = 12)
        val snap = snapshot(latest, time.plusSeconds(1), 2_000_000_000, 12)
        val order = AcceptedOrderPosition(source, pair, session, time, 0, 11)
        assertEquals(ExecutionRejection.DISCONNECTED, rejected(snap.copy(connection = ConnectionState.DISCONNECTED), order, time.plusSeconds(1), 2_000_000_000))
        assertEquals(ExecutionRejection.MARKET_NOT_OPEN, rejected(snap.copy(marketStatus = MarketStatus.CLOSED), order, time.plusSeconds(1), 2_000_000_000))
        assertEquals(ExecutionRejection.GAP, rejected(snap.copy(gapActive = true), order, time.plusSeconds(1), 2_000_000_000))
        assertEquals(ExecutionRejection.SOURCE_MISMATCH, rejected(snap.copy(source = QuoteSource.PublicProvider("other")), order, time.plusSeconds(1), 2_000_000_000))
        assertEquals(ExecutionRejection.PAIR_MISMATCH, rejected(snap.copy(pair = CurrencyPair.of("EUR", "JPY")), order, time.plusSeconds(1), 2_000_000_000))
        assertEquals(ExecutionRejection.SESSION_MISMATCH, rejected(snap.copy(sessionId = "other-session"), order, time.plusSeconds(1), 2_000_000_000))
        assertFalse(ExecutableQuotePolicy::class.java.methods.any { method ->
            method.parameterTypes.any { it == QuoteReadiness::class.java }
        })
    }

    @Test fun snapshotPinsLatestQuoteOrderAndOrderAcceptanceCursor() {
        val latest = quote(marketTime = time, generatedAt = time, receivedAt = time, elapsed = 1, eventOrdinal = 12, sequence = 12)
        val current = snapshot(latest, time, 1, lastOrdinal = 14)
        assertEquals(12L, current.latestQuoteOrdinal)
        assertEquals(14L, AcceptedOrderPosition.afterAcceptance(current, time, 2).lastEventOrdinal)
        assertThrows(IllegalArgumentException::class.java) { current.copy(latestQuoteOrdinal = 13) }
        assertThrows(IllegalArgumentException::class.java) { current.copy(lastEventOrdinal = 11) }
    }

    @Test fun availabilitySeparatesNoDataGapStaleClosedDisconnectedAndInvalid() {
        assertEquals(QuoteAvailability.NO_DATA, QuoteAvailabilityEvaluator.classify(snapshot(null, time, 0, null).copy(connection = ConnectionState.CONNECTED_NO_DATA), time, 0).availability)
        assertEquals(QuoteAvailability.DATA_UNAVAILABLE, QuoteAvailabilityEvaluator.classify(snapshot(quote(), time, 0, 1).copy(gapActive = true), time, 0).availability)
        assertEquals(QuoteAvailability.STALE, QuoteAvailabilityEvaluator.classify(snapshot(quote(), time, 0, 1), time.plusSeconds(6), 6_000_000_000).availability)
        assertEquals(QuoteAvailability.MARKET_CLOSED, QuoteAvailabilityEvaluator.classify(snapshot(quote(status = MarketStatus.CLOSED), time, 0, 1).copy(marketStatus = MarketStatus.CLOSED), time, 0).availability)
        assertEquals(QuoteAvailability.DISCONNECTED, QuoteAvailabilityEvaluator.classify(snapshot(quote(), time, 0, 1).copy(connection = ConnectionState.DISCONNECTED), time, 0).availability)
    }

    private fun rejected(snapshot: MarketDataSnapshot, order: AcceptedOrderPosition, now: Instant, elapsed: Long) =
        (ExecutableQuotePolicy.evaluate(snapshot, order, now, elapsed) as ExecutionEligibility.Rejected).reason

    private fun snapshot(quote: MarketQuote?, observedAt: Instant, observedElapsed: Long, lastOrdinal: Long?) = MarketDataSnapshot(
        source, pair, session, quote, ConnectionState.CONNECTED, MarketStatus.OPEN, false,
        observedAt, observedElapsed, revision = 1, lastEventOrdinal = lastOrdinal,
    )

    private fun freshness(quote: MarketQuote, now: Instant, elapsed: Long) =
        QuoteFreshnessEvaluator.classify(quote, now, elapsed, FreshnessPolicy())

    private fun quote(
        bid: String = "150.000",
        ask: String = "150.008",
        marketTime: Instant? = time,
        generatedAt: Instant? = marketTime,
        receivedAt: Instant = time,
        elapsed: Long = 0,
        sequence: Long? = 1,
        eventOrdinal: Long? = sequence,
        priceIncrement: BigDecimal = BigDecimal("0.00001"),
        status: MarketStatus = MarketStatus.OPEN,
    ) = MarketQuote.create(
        pair, BigDecimal(bid), BigDecimal(ask), marketTime, receivedAt, elapsed, source,
        sequence = sequence, marketStatus = status, priceIncrement = priceIncrement,
        generatedAt = generatedAt, sessionId = session, eventOrdinal = eventOrdinal,
    )
}
