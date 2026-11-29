package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.Flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class SyntheticMarketDataSourceTest {
    private val pair = CurrencyPair.of("USD", "JPY")
    private val start = Instant.parse("2026-11-30T00:00:00Z")

    @Test fun sameSeedAndScenarioReplayIdenticalQuotes() = runBlocking {
        val first = collect(SyntheticScenario.NORMAL, 42)
        val second = collect(SyntheticScenario.NORMAL, 42)
        assertEquals(first.filterIsInstance<MarketDataEvent.QuoteReceived>(), second.filterIsInstance<MarketDataEvent.QuoteReceived>())
        assertTrue(first.filterIsInstance<MarketDataEvent.QuoteReceived>().all { it.quote.source == QuoteSource.Synthetic("normal", 42) })
    }

    @Test fun scenariosCoverTrendShockAndWideningSpread() = runBlocking {
        val rising = quotes(SyntheticScenario.RISING)
        val falling = quotes(SyntheticScenario.FALLING)
        val shock = quotes(SyntheticScenario.SHOCK)
        val widening = quotes(SyntheticScenario.SPREAD_WIDENING)
        assertTrue(rising.last().bid > rising.first().bid)
        assertTrue(falling.last().bid < falling.first().bid)
        assertTrue(shock[2].bid.subtract(shock[1].bid) > BigDecimal("0.020"))
        assertTrue(widening.last().spread > widening.first().spread)
    }

    @Test fun closedAndDisconnectedScenariosRemainExplicit() = runBlocking {
        val closed = collect(SyntheticScenario.MARKET_CLOSED)
        assertTrue(closed.filterIsInstance<MarketDataEvent.QuoteReceived>().all { it.quote.marketStatus == MarketStatus.CLOSED })
        assertTrue(closed.contains(MarketDataEvent.MarketStatusChanged(MarketStatus.CLOSED)))
        assertTrue(closed.any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.MARKET_CLOSED })
        val disconnected = collect(SyntheticScenario.DISCONNECTED)
        val disconnectedAt = disconnected.indexOf(MarketDataEvent.ConnectionChanged(ConnectionState.DISCONNECTED))
        assertTrue(disconnectedAt >= 0)
        assertTrue(disconnected.drop(disconnectedAt + 1).contains(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED_NO_DATA)))
        assertTrue(disconnected.drop(disconnectedAt + 1).contains(MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTED)))
        assertTrue(disconnected.any { it is MarketDataEvent.Gap && it.reason == GapReason.RECONNECT })
        assertTrue(disconnected.any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.DISCONNECTED })
    }

    @Test fun missingDuplicateAndReversedDataAreReproducible() = runBlocking {
        val missing = collect(SyntheticScenario.MISSING)
        assertTrue(missing.any { it is MarketDataEvent.Gap && it.reason == GapReason.MISSING_UPDATE })
        val missingStateIndex = missing.indexOfFirst { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.DATA_UNAVAILABLE }
        assertTrue(missingStateIndex >= 0)
        assertTrue(missing.drop(missingStateIndex + 1).any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.AVAILABLE })
        val duplicated = collect(SyntheticScenario.DUPLICATE).filterIsInstance<MarketDataEvent.QuoteReceived>()
        assertEquals(duplicated[1].quote, duplicated[2].quote)
        val reversed = collect(SyntheticScenario.OUT_OF_ORDER).filterIsInstance<MarketDataEvent.QuoteReceived>()
        assertTrue(reversed.last().quote.marketTime < reversed[reversed.lastIndex - 1].quote.marketTime)
    }

    @Test fun staleScenarioUsesDeterministicEventTimeNotWallClock() = runBlocking {
        val events = collect(SyntheticScenario.STALE)
        val stale = events.filterIsInstance<MarketDataEvent.QuoteReceived>().first().quote
        val staleEvent = events.filterIsInstance<MarketDataEvent.AvailabilityChanged>().single { it.availability == QuoteAvailability.STALE }
        assertEquals(QuoteAvailability.STALE, QuoteAvailabilityEvaluator.classify(
            stale, ConnectionState.CONNECTED, false, staleEvent.evaluatedAt, staleEvent.evaluatedElapsedNanos,
        ).availability)
        assertEquals(QuoteFreshness.STALE, QuoteFreshnessEvaluator.classify(stale, staleEvent.evaluatedAt, staleEvent.evaluatedElapsedNanos, FreshnessPolicy()))
    }

    @Test fun startStopIsExplicitAndIdempotent() = runBlocking {
        val source = source(SyntheticScenario.RISING)
        val collected = mutableListOf<MarketDataEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { collected += it } }
        source.start()
        source.start()
        assertFalse(source.connectionState.value == ConnectionState.STOPPED)
        source.stop()
        assertEquals(ConnectionState.STOPPED, source.connectionState.value)
        yield()
        assertTrue(collected.first() == MarketDataEvent.ConnectionChanged(ConnectionState.CONNECTING))
        assertTrue(collected.last() == MarketDataEvent.ConnectionChanged(ConnectionState.STOPPED))
        assertTrue(collected.any { it is MarketDataEvent.QuoteReceived })
        source.stop()
        yield()
        collector.cancelAndJoin()
    }

    @Test fun marketDataSourceSurfaceIsReadOnlyAndHasExplicitLifecycle() {
        val methods = MarketDataSource::class.java.methods.map { it.name }.toSet()
        assertEquals(setOf("getEvents", "start", "stop"), methods)
        assertTrue(MarketDataSource::class.java.methods.single { it.name == "getEvents" }.returnType == Flow::class.java)
        assertFalse(methods.any { it.contains("order", ignoreCase = true) || it.contains("trade", ignoreCase = true) })
    }

    private suspend fun collect(scenario: SyntheticScenario, seed: Long = 9L): List<MarketDataEvent> {
        val source = source(scenario, seed)
        val collected = mutableListOf<MarketDataEvent>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
            source.events.collect { collected += it }
        }
        source.start()
        source.stop()
        yield()
        collector.cancelAndJoin()
        return collected
    }

    private suspend fun quotes(scenario: SyntheticScenario): List<MarketQuote> =
        collect(scenario).filterIsInstance<MarketDataEvent.QuoteReceived>().map { it.quote }

    private fun source(scenario: SyntheticScenario, seed: Long = 9L) = SyntheticMarketDataSource(
        SyntheticMarketConfig(pair, seed, scenario, start, tickCount = 8),
    )
}
