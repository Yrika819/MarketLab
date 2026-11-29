package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

class SyntheticMarketDataSourceTest {
    private val pair = CurrencyPair.of("USD", "JPY")
    private val start = Instant.parse("2026-11-30T00:00:00Z")

    @Test fun sameSeedAndScenarioReplayIdenticalQuotesAndBroadcastsToCollectors() = runBlocking {
        val first = source(SyntheticScenario.NORMAL, 42)
        val collectedA = mutableListOf<MarketDataEvent>()
        val collectedB = mutableListOf<MarketDataEvent>()
        val collectorA = launch(start = CoroutineStart.UNDISPATCHED) { first.events.collect { collectedA += it } }
        val collectorB = launch(start = CoroutineStart.UNDISPATCHED) { first.events.collect { collectedB += it } }
        first.start()
        val secondReplay = collect(SyntheticScenario.NORMAL, 42)
        assertEquals(collectedA, collectedB)
        assertEquals(collectedA.filterIsInstance<MarketDataEvent.QuoteReceived>(), secondReplay.filterIsInstance<MarketDataEvent.QuoteReceived>())
        assertTrue(collectedA.filterIsInstance<MarketDataEvent.QuoteReceived>().all { it.quote.source == QuoteSource.Synthetic("normal", 42) })
        assertTrue(collectedA.filterIsInstance<MarketDataEvent.QuoteReceived>().all { it.quote.sessionId != null && it.quote.eventOrdinal != null })
        collectorA.cancelAndJoin(); collectorB.cancelAndJoin()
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

    @Test fun generatedTransferAndReceiptTimesAreSeparateDeterministicInputs() = runBlocking {
        val delayed = source(SyntheticScenario.NORMAL, 3, generationDelay = Duration.ofMillis(500), transportDelay = Duration.ofMillis(700))
        val quote = delayed.collectQuotes().first()
        assertEquals(Duration.ofMillis(500), Duration.between(quote.marketTime, quote.generatedAt))
        assertEquals(Duration.ofMillis(700), Duration.between(quote.generatedAt, quote.receivedAt))
        assertEquals(Duration.ofMillis(1_200), Duration.ofNanos(quote.receivedElapsedNanos))
    }

    @Test fun closedAndDisconnectedScenariosKeepMarketAndSessionStateDistinct() = runBlocking {
        val closed = collect(SyntheticScenario.MARKET_CLOSED)
        assertTrue(closed.filterIsInstance<MarketDataEvent.QuoteReceived>().all { it.quote.marketStatus == MarketStatus.CLOSED })
        assertTrue(closed.any { it is MarketDataEvent.MarketStatusChanged && it.status == MarketStatus.CLOSED })
        assertTrue(closed.any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.MARKET_CLOSED })
        val disconnected = collect(SyntheticScenario.DISCONNECTED)
        val transitions = disconnected.filterIsInstance<MarketDataEvent.ConnectionChanged>()
        val down = transitions.first { it.state == ConnectionState.DISCONNECTED }
        val reconnect = transitions.first { it.state == ConnectionState.CONNECTING && it.eventOrdinal > down.eventOrdinal }
        assertTrue(down.sessionId != reconnect.sessionId)
        assertTrue(disconnected.any { it is MarketDataEvent.Gap && it.reason == GapReason.RECONNECT && it.sessionId == down.sessionId })
        val reconnectQuotes = disconnected.filterIsInstance<MarketDataEvent.QuoteReceived>().filter { it.quote.sessionId == reconnect.sessionId }
        assertTrue(reconnectQuotes.isNotEmpty())
        assertTrue(disconnected.any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.DISCONNECTED })
    }

    @Test fun missingDuplicateAndReversedDataAreReproducibleAndStayLabeled() = runBlocking {
        val missing = collect(SyntheticScenario.MISSING)
        assertTrue(missing.any { it is MarketDataEvent.Gap && it.reason == GapReason.MISSING_UPDATE })
        val missingStateIndex = missing.indexOfFirst { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.DATA_UNAVAILABLE }
        assertTrue(missingStateIndex >= 0)
        assertTrue(missing.drop(missingStateIndex + 1).any { it is MarketDataEvent.AvailabilityChanged && it.availability == QuoteAvailability.AVAILABLE })
        val duplicated = collect(SyntheticScenario.DUPLICATE).filterIsInstance<MarketDataEvent.QuoteReceived>()
        assertEquals(duplicated[1].quote.bid.compareTo(duplicated[2].quote.bid), 0)
        assertEquals(duplicated[1].quote.sequence, duplicated[2].quote.sequence)
        assertTrue(duplicated[1].quote.eventOrdinal!! < duplicated[2].quote.eventOrdinal!!)
        val reversed = collect(SyntheticScenario.OUT_OF_ORDER).filterIsInstance<MarketDataEvent.QuoteReceived>()
        assertTrue(reversed.last().quote.marketTime!! < reversed[reversed.lastIndex - 1].quote.marketTime!!)
        assertTrue(reversed.last().quote.eventOrdinal!! > reversed[reversed.lastIndex - 1].quote.eventOrdinal!!)
    }

    @Test fun staleScenarioUsesDeterministicEventTimeNotWallClock() = runBlocking {
        val events = collect(SyntheticScenario.STALE)
        val stale = events.filterIsInstance<MarketDataEvent.QuoteReceived>().first().quote
        val staleEvent = events.filterIsInstance<MarketDataEvent.AvailabilityChanged>().single { it.availability == QuoteAvailability.STALE }
        assertEquals(QuoteAvailability.STALE, QuoteAvailabilityEvaluator.classify(
            snapshot(stale, staleEvent.evaluatedAt, staleEvent.evaluatedElapsedNanos), staleEvent.evaluatedAt, staleEvent.evaluatedElapsedNanos,
        ).availability)
        assertEquals(QuoteFreshness.STALE, QuoteFreshnessEvaluator.classify(stale, staleEvent.evaluatedAt, staleEvent.evaluatedElapsedNanos, FreshnessPolicy()))
    }

    @Test fun concurrentStartIsIdempotentAndFiniteReplayReturnsStopped() = runBlocking {
        val source = source(SyntheticScenario.RISING)
        val collected = mutableListOf<MarketDataEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { collected += it } }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { source.start() }
        val second = async { source.start() }
        first.join(); second.await()
        assertEquals(8, collected.filterIsInstance<MarketDataEvent.QuoteReceived>().size)
        assertEquals(ConnectionState.STOPPED, source.connectionState.value)
        assertEquals(ConnectionState.STOPPED, collected.filterIsInstance<MarketDataEvent.ConnectionChanged>().last().state)
        source.stop()
        collector.cancelAndJoin()
    }

    @Test fun stopAndCancellationPreventOldSessionEventsAfterStopped() = runBlocking {
        val source = source(SyntheticScenario.RISING)
        val events = mutableListOf<MarketDataEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { events += it } }
        val replay = launch(start = CoroutineStart.UNDISPATCHED) { source.start() }
        yield()
        source.stop()
        replay.join()
        val stoppedIndex = events.indexOfLast { it is MarketDataEvent.ConnectionChanged && it.state == ConnectionState.STOPPED }
        assertTrue(stoppedIndex >= 0)
        assertTrue(events.drop(stoppedIndex + 1).none { it is MarketDataEvent.QuoteReceived })
        assertEquals(ConnectionState.STOPPED, source.connectionState.value)
        collector.cancelAndJoin()

        val cancelledSource = source(SyntheticScenario.RISING)
        val cancelledEvents = mutableListOf<MarketDataEvent>()
        val cancelledCollector = launch(start = CoroutineStart.UNDISPATCHED) { cancelledSource.events.collect { cancelledEvents += it } }
        val cancelledReplay = launch(start = CoroutineStart.UNDISPATCHED) { cancelledSource.start() }
        yield()
        cancelledReplay.cancelAndJoin()
        assertEquals(ConnectionState.STOPPED, cancelledSource.connectionState.value)
        cancelledCollector.cancelAndJoin()
    }

    @Test fun oldReconnectGenerationCannotTransitionOrStopTheNewRun() = runBlocking {
        val source = source(SyntheticScenario.DISCONNECTED, interval = Duration.ofMillis(10))
        val events = mutableListOf<MarketDataEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { events += it } }
        val oldReconnectReady = CompletableDeferred<Unit>()
        val releaseOldReconnect = CompletableDeferred<Unit>()
        val newRunReady = CompletableDeferred<Unit>()
        val releaseNewRun = CompletableDeferred<Unit>()
        var blockOldReconnect = true
        source.beforeReconnectActivation = {
            if (blockOldReconnect) {
                blockOldReconnect = false
                oldReconnectReady.complete(Unit)
                releaseOldReconnect.await()
            }
        }
        source.beforeQuoteEmission = { sessionId ->
            if ("-run-2" in sessionId && !newRunReady.isCompleted) {
                newRunReady.complete(Unit)
                releaseNewRun.await()
            }
        }

        val oldRun = launch(start = CoroutineStart.UNDISPATCHED) { source.start() }
        oldReconnectReady.await()
        source.stop()
        val newRun = launch(start = CoroutineStart.UNDISPATCHED) { source.start() }
        newRunReady.await()
        yield()
        val newRunConnectIndex = events.indexOfLast {
            it is MarketDataEvent.ConnectionChanged && it.state == ConnectionState.CONNECTING && "-run-2" in it.sessionId
        }
        assertTrue("run-2 connect event missing; connections=${events.filterIsInstance<MarketDataEvent.ConnectionChanged>()}", newRunConnectIndex >= 0)

        releaseOldReconnect.complete(Unit)
        yield()
        assertEquals(ConnectionState.CONNECTED_NO_DATA, source.connectionState.value)
        assertTrue(events.drop(newRunConnectIndex + 1).none {
            it is MarketDataEvent.ConnectionChanged && "-run-1" in it.sessionId
        })

        releaseNewRun.complete(Unit)
        oldRun.join(); newRun.join()
        assertEquals(ConnectionState.STOPPED, source.connectionState.value)
        val stoppedRun2 = events.last { it is MarketDataEvent.ConnectionChanged && it.state == ConnectionState.STOPPED }
        assertTrue((stoppedRun2 as MarketDataEvent.ConnectionChanged).sessionId.contains("-run-2"))
        collector.cancelAndJoin()
    }

    @Test fun sourceFlowFeedsIndependentExpectedOhlcForEveryTimeframe() = runBlocking {
        for (timeframe in Timeframe.entries) {
            val interval = Duration.ofSeconds(timeframe.duration.seconds / 2)
            val config = config(SyntheticScenario.RISING, seed = 21, interval = interval, tickCount = 4)
            val (events, updates) = integrate(config, timeframe)
            val firstConnection = events.indexOfFirst {
                it is MarketDataEvent.ConnectionChanged && it.state == ConnectionState.CONNECTED
            }
            val firstQuote = events.indexOfFirst { it is MarketDataEvent.QuoteReceived }
            assertTrue("$timeframe CONNECTED must precede the first quote", firstConnection in 0 until firstQuote)
            val candles = updates.filterIsInstance<CandleUpdate.Changed>().map { it.candle }.filter { it.isFinal }
            assertEquals("$timeframe should produce two observed bars: $candles; events=$events; updates=$updates", 2, candles.size)
            assertEquals(CandleFinalization.WATERMARK, candles[0].finalization)
            assertEquals(CandleFinalization.SESSION_INTERRUPTED, candles[1].finalization)
            val first = candles.first { it.start == start }
            val second = candles.first { it.start == start.plus(timeframe.duration) }
            assertEquals(BigDecimal("150.004"), first.open)
            assertEquals(BigDecimal("150.006"), first.high)
            assertEquals(BigDecimal("150.004"), first.low)
            assertEquals(BigDecimal("150.006"), first.close)
            assertEquals(BigDecimal("150.008"), second.open)
            assertEquals(BigDecimal("150.010"), second.high)
            assertEquals(BigDecimal("150.008"), second.low)
            assertEquals(BigDecimal("150.010"), second.close)
        }
    }

    @Test fun sourceFlowPreservesClosedGapReconnectAndOldSessionBoundaries() = runBlocking {
        val closed = integrate(config(SyntheticScenario.MARKET_CLOSED), Timeframe.M1).updates
        assertTrue(closed.none { it is CandleUpdate.Changed })
        assertTrue(closed.any { it is CandleUpdate.Unavailable && it.reason == UnavailableReason.MARKET_CLOSED })

        val missing = integrate(config(SyntheticScenario.MISSING, interval = Duration.ofSeconds(30)), Timeframe.M1).updates
        assertTrue(missing.any { it is CandleUpdate.Unavailable && it.reason == UnavailableReason.DATA_GAP })
        assertTrue(missing.any { it is CandleUpdate.Changed })

        val source = SyntheticMarketDataSource(config(SyntheticScenario.DISCONNECTED, interval = Duration.ofSeconds(30)))
        val aggregator = CandleAggregator(pair, Timeframe.M1)
        val events = mutableListOf<MarketDataEvent>()
        val updates = mutableListOf<CandleUpdate>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            source.events.collect { event -> events += event; updates += aggregator.accept(event) }
        }
        val reconnectReady = CompletableDeferred<Unit>()
        val releaseReconnectQuote = CompletableDeferred<Unit>()
        source.beforeQuoteEmission = { sessionId ->
            if (sessionId.endsWith("-reconnect") && !reconnectReady.isCompleted) {
                reconnectReady.complete(Unit)
                releaseReconnectQuote.await()
            }
        }
        val replay = launch(start = CoroutineStart.UNDISPATCHED) { source.start() }
        reconnectReady.await()
        val priorQuote = events.filterIsInstance<MarketDataEvent.QuoteReceived>().last().quote
        val currentOrdinal = events.maxOf { event -> when (event) {
            is MarketDataEvent.ConnectionChanged -> event.eventOrdinal
            is MarketDataEvent.MarketStatusChanged -> event.eventOrdinal
            is MarketDataEvent.AvailabilityChanged -> event.eventOrdinal
            is MarketDataEvent.Gap -> event.eventOrdinal
            is MarketDataEvent.QuoteReceived -> event.quote.eventOrdinal!!
        } }
        val oldSessionEvent = MarketDataEvent.QuoteReceived(priorQuote.copy(eventOrdinal = currentOrdinal + 10_000))
        assertEquals(CandleRejectReason.SESSION_NOT_STARTED,
            (aggregator.accept(oldSessionEvent).single() as CandleUpdate.Rejected).reason)
        releaseReconnectQuote.complete(Unit)
        replay.join()
        val currentSession = events.filterIsInstance<MarketDataEvent.ConnectionChanged>().last { it.state == ConnectionState.CONNECTED }.sessionId
        assertTrue(currentSession.endsWith("-reconnect"))
        assertTrue(updates.any { it is CandleUpdate.Changed && it.candle.sessionId == currentSession })
        assertTrue(updates.any { it is CandleUpdate.Unavailable && it.reason == UnavailableReason.DISCONNECTED })
        collector.cancelAndJoin()

        val replayA = integrate(config(SyntheticScenario.DISCONNECTED, seed = 5), Timeframe.M5).updates
        val replayB = integrate(config(SyntheticScenario.DISCONNECTED, seed = 5), Timeframe.M5).updates
        assertEquals(replayA, replayB)
    }

    @Test fun restartingCreatesANewSessionAndOldSessionCannotResumeGuard() = runBlocking {
        val source = source(SyntheticScenario.NORMAL)
        val events = mutableListOf<MarketDataEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { events += it } }
        source.start()
        val firstSession = events.filterIsInstance<MarketDataEvent.QuoteReceived>().first().quote.sessionId
        source.start()
        val secondSession = events.filterIsInstance<MarketDataEvent.QuoteReceived>().last().quote.sessionId
        assertTrue(firstSession != secondSession)
        val old = events.filterIsInstance<MarketDataEvent.QuoteReceived>().first().quote
        val newest = events.filterIsInstance<MarketDataEvent.QuoteReceived>().last().quote
        assertTrue(newest.marketTime!! > old.marketTime!!)
        assertTrue(newest.receivedElapsedNanos > old.receivedElapsedNanos)
        val guard = QuoteSequenceGuard()
        guard.beginSession(old.source, old.pair, secondSession!!)
        assertTrue(guard.accept(old, old.receivedAt, old.receivedElapsedNanos) is QuoteAcceptance.Rejected)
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
        return coroutineScope {
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { source.events.collect { collected += it } }
            source.start()
            collector.cancelAndJoin()
            collected
        }
    }

    private suspend fun SyntheticMarketDataSource.collectQuotes() = coroutineScope {
        val values = mutableListOf<MarketQuote>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { events.collect { if (it is MarketDataEvent.QuoteReceived) values += it.quote } }
        start(); collector.cancelAndJoin(); values
    }

    private suspend fun quotes(scenario: SyntheticScenario): List<MarketQuote> =
        collect(scenario).filterIsInstance<MarketDataEvent.QuoteReceived>().map { it.quote }

    private fun snapshot(quote: MarketQuote, at: Instant, elapsed: Long) = MarketDataSnapshot(
        quote.source, quote.pair, quote.sessionId!!, quote, ConnectionState.CONNECTED, quote.marketStatus,
        false, at, elapsed, revision = 1, lastEventOrdinal = quote.eventOrdinal,
    )

    private fun source(
        scenario: SyntheticScenario,
        seed: Long = 9L,
        generationDelay: Duration = Duration.ZERO,
        transportDelay: Duration = Duration.ZERO,
        interval: Duration = Duration.ofSeconds(1),
        tickCount: Int = 8,
    ) = SyntheticMarketDataSource(config(scenario, seed, generationDelay, transportDelay, interval, tickCount))

    private fun config(
        scenario: SyntheticScenario,
        seed: Long = 9L,
        generationDelay: Duration = Duration.ZERO,
        transportDelay: Duration = Duration.ZERO,
        interval: Duration = Duration.ofSeconds(1),
        tickCount: Int = 8,
    ) = SyntheticMarketConfig(
        pair, seed, scenario, start, interval = interval, generationDelay = generationDelay,
        transportDelay = transportDelay, tickCount = tickCount,
    )

    private data class IntegratedReplay(val events: List<MarketDataEvent>, val updates: List<CandleUpdate>)

    private suspend fun integrate(config: SyntheticMarketConfig, timeframe: Timeframe): IntegratedReplay {
        val source = SyntheticMarketDataSource(config)
        val aggregator = CandleAggregator(config.pair, timeframe)
        val events = mutableListOf<MarketDataEvent>()
        val updates = mutableListOf<CandleUpdate>()
        return coroutineScope {
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                source.events.collect { event -> events += event; updates += aggregator.accept(event) }
            }
            source.start()
            yield()
            collector.cancelAndJoin()
            IntegratedReplay(events.toList(), updates.toList())
        }
    }
}
