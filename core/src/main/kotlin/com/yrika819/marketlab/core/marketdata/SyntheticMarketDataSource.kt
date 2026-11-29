package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.Random

enum class SyntheticScenario {
    NORMAL, RISING, FALLING, SHOCK, SPREAD_WIDENING, MARKET_CLOSED,
    DISCONNECTED, STALE, MISSING, DUPLICATE, OUT_OF_ORDER,
}

data class SyntheticMarketConfig(
    val pair: CurrencyPair,
    val seed: Long,
    val scenario: SyntheticScenario,
    val startMarketTime: Instant,
    val startReceivedAt: Instant = startMarketTime,
    val startElapsedNanos: Long = 0,
    val interval: Duration = Duration.ofSeconds(1),
    val generationDelay: Duration = Duration.ZERO,
    val transportDelay: Duration = Duration.ZERO,
    val priceTick: BigDecimal = BigDecimal("0.001"),
    val initialBid: BigDecimal = BigDecimal("150.000"),
    val initialSpreadTicks: Int = 8,
    val tickCount: Int = 8,
) {
    init {
        require(startElapsedNanos >= 0)
        require(!interval.isNegative && !interval.isZero)
        require(!generationDelay.isNegative && !transportDelay.isNegative)
        require(!startReceivedAt.isBefore(startMarketTime))
        require(priceTick.signum() > 0 && initialBid.signum() > 0)
        require(initialSpreadTicks >= 0 && tickCount in 2..100)
    }
}

/** Finite, deterministic replay. Multiple collectors observe the same broadcast event stream. */
class SyntheticMarketDataSource(private val config: SyntheticMarketConfig) : MarketDataSource {
    private data class ReplayRun(
        val number: Long,
        val sessionId: String,
        val marketStart: Instant,
        val receivedStart: Instant,
        val elapsedStartNanos: Long,
    )

    private val mutableEvents = MutableSharedFlow<MarketDataEvent>(replay = 512)
    private val mutableState = MutableStateFlow(ConnectionState.STOPPED)
    private val lifecycle = Mutex()
    private var runNumber = 0L
    private var lastEventAt = config.startReceivedAt
    private var lastEventElapsedNanos = config.startElapsedNanos
    @Volatile private var activeSession: String? = null
    internal var beforeReconnectActivation: suspend () -> Unit = {}
    internal var beforeQuoteEmission: suspend (sessionId: String) -> Unit = {}
    private val source = QuoteSource.Synthetic(config.scenario.name.lowercase(), config.seed)

    override val events: Flow<MarketDataEvent> = mutableEvents.asSharedFlow()
    val connectionState = mutableState.asStateFlow()

    override suspend fun start() {
        val run = lifecycle.withLock {
            if (activeSession != null) return
            runNumber += 1
            val offset = config.interval.multipliedBy(config.tickCount.toLong() * (runNumber - 1))
            val receivedStart = config.startReceivedAt.plus(offset)
            val marketStart = config.startMarketTime.plus(offset)
            val elapsedStart = config.startElapsedNanos + config.interval.toNanos() * config.tickCount * (runNumber - 1)
            ReplayRun(runNumber, sessionId(runNumber, reconnect = false), marketStart, receivedStart, elapsedStart).also { replay ->
                activeSession = replay.sessionId
                mutableState.value = ConnectionState.CONNECTING
                emitLocked(MarketDataEvent.ConnectionChanged(
                    ConnectionState.CONNECTING, source, config.pair, replay.sessionId, nextOrdinal(), replay.receivedStart, replay.elapsedStartNanos,
                ))
            }
        }
        val firstSession = run.sessionId
        try {
            emitState(firstSession, firstSession, ConnectionState.CONNECTED_NO_DATA, run.receivedStart, run.elapsedStartNanos)
            emitIfActive(firstSession) {
                MarketDataEvent.MarketStatusChanged(statusForScenario(), source, config.pair, firstSession,
                    nextOrdinal(), run.marketStart, run.elapsedStartNanos)
            }
            emitIfActive(firstSession) {
                MarketDataEvent.AvailabilityChanged(source, config.pair, firstSession, nextOrdinal(), QuoteAvailability.NO_DATA,
                    run.receivedStart, run.elapsedStartNanos)
            }

            val quotes = makeQuotes(run)
            var active = firstSession
            for ((index, rawQuote) in quotes.withIndex()) {
                if (!isActive(active)) break
                if (config.scenario == SyntheticScenario.DISCONNECTED && index == quotes.size / 2) {
                    emitGap(active, rawQuote, GapReason.RECONNECT)
                    if (!emitState(active, active, ConnectionState.DISCONNECTED, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)) break
                    emitAvailability(active, QuoteAvailability.DISCONNECTED, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)
                    val reconnectedSession = sessionId(run.number, reconnect = true)
                    beforeReconnectActivation()
                    if (!emitState(active, reconnectedSession, ConnectionState.CONNECTING, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)) break
                    active = reconnectedSession
                    if (!emitState(active, active, ConnectionState.CONNECTED_NO_DATA, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)) break
                    emitStatus(active, statusForScenario(), rawQuote.receivedAt, rawQuote.receivedElapsedNanos)
                }
                if (config.scenario == SyntheticScenario.MISSING && index == 1) {
                    emitGap(active, rawQuote, GapReason.MISSING_UPDATE)
                    emitAvailability(active, QuoteAvailability.DATA_UNAVAILABLE, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)
                    yield()
                    continue
                }
                val quote = rawQuote.copy(sessionId = active, eventOrdinal = null)
                beforeQuoteEmission(active)
                if (!isActive(active)) break
                if (mutableState.value == ConnectionState.CONNECTED_NO_DATA &&
                    !emitState(active, active, ConnectionState.CONNECTED, rawQuote.receivedAt, rawQuote.receivedElapsedNanos)
                ) break
                val emitted = emitIfActive(active) {
                    val orderedQuote = quote.copy(eventOrdinal = nextOrdinal())
                    MarketDataEvent.QuoteReceived(orderedQuote)
                }
                if (!emitted) break
                val stale = config.scenario == SyntheticScenario.STALE
                val evaluatedAt = if (stale) rawQuote.receivedAt.plusSeconds(6) else rawQuote.receivedAt
                val evaluatedElapsed = if (stale) rawQuote.receivedElapsedNanos + Duration.ofSeconds(6).toNanos() else rawQuote.receivedElapsedNanos
                emitAvailability(active, availabilityForQuote(), evaluatedAt, evaluatedElapsed)
                if (config.scenario == SyntheticScenario.DUPLICATE && index == 1) {
                    emitIfActive(active) { MarketDataEvent.QuoteReceived(quote.copy(eventOrdinal = nextOrdinal())) }
                }
                yield()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                lifecycle.withLock {
                    val session = activeSession
                    if (session != null && (session == firstSession || session == sessionId(run.number, reconnect = true))) {
                        activeSession = null
                        mutableState.value = ConnectionState.STOPPED
                        emitLocked(MarketDataEvent.ConnectionChanged(
                            ConnectionState.STOPPED, source, config.pair, session, nextOrdinal(), lastEventAt, lastEventElapsedNanos,
                        ))
                    }
                }
            }
        }
    }

    override suspend fun stop() {
        lifecycle.withLock {
            val session = activeSession ?: return
            activeSession = null
            mutableState.value = ConnectionState.STOPPED
            emitLocked(MarketDataEvent.ConnectionChanged(
                ConnectionState.STOPPED, source, config.pair, session, nextOrdinal(), lastEventAt, lastEventElapsedNanos,
            ))
        }
    }

    private var ordinal = 0L
    private fun nextOrdinal() = ordinal++

    private suspend fun emitIfActive(sessionId: String, event: () -> MarketDataEvent): Boolean =
        lifecycle.withLock {
            if (activeSession != sessionId) false else {
                emitLocked(event())
                true
            }
        }

    private suspend fun emitLocked(event: MarketDataEvent) {
        mutableEvents.emit(event)
        when (event) {
            is MarketDataEvent.ConnectionChanged -> { lastEventAt = event.at; lastEventElapsedNanos = event.elapsedNanos }
            is MarketDataEvent.MarketStatusChanged -> { lastEventAt = event.at; lastEventElapsedNanos = event.elapsedNanos }
            is MarketDataEvent.AvailabilityChanged -> { lastEventAt = event.evaluatedAt; lastEventElapsedNanos = event.evaluatedElapsedNanos }
            is MarketDataEvent.QuoteReceived -> { lastEventAt = event.quote.receivedAt; lastEventElapsedNanos = event.quote.receivedElapsedNanos }
            is MarketDataEvent.Gap -> { lastEventAt = event.detectedAt; lastEventElapsedNanos = event.elapsedNanos }
        }
    }

    private suspend fun emitState(
        expectedSessionId: String,
        nextSessionId: String,
        state: ConnectionState,
        at: Instant,
        elapsed: Long,
    ): Boolean = lifecycle.withLock {
        if (activeSession != expectedSessionId || nextSessionId.isBlank() ||
            (nextSessionId != expectedSessionId && state != ConnectionState.CONNECTING)
        ) return@withLock false
        activeSession = nextSessionId
        mutableState.value = state
        emitLocked(
            MarketDataEvent.ConnectionChanged(state, source, config.pair, nextSessionId, nextOrdinal(), at, elapsed),
        )
        true
    }

    private suspend fun emitStatus(sessionId: String, status: MarketStatus, at: Instant, elapsed: Long) = emitIfActive(sessionId) {
        MarketDataEvent.MarketStatusChanged(status, source, config.pair, sessionId, nextOrdinal(), at, elapsed)
    }

    private suspend fun emitAvailability(sessionId: String, availability: QuoteAvailability, at: Instant, elapsed: Long) = emitIfActive(sessionId) {
        MarketDataEvent.AvailabilityChanged(source, config.pair, sessionId, nextOrdinal(), availability, at, elapsed)
    }

    private suspend fun emitGap(sessionId: String, quote: MarketQuote, reason: GapReason) = emitIfActive(sessionId) {
        MarketDataEvent.Gap(source, config.pair, sessionId, nextOrdinal(), quote.receivedAt, quote.receivedElapsedNanos, reason)
    }

    private fun isActive(sessionId: String) = activeSession == sessionId

    private fun sessionId(run: Long, reconnect: Boolean) = "${config.scenario.name.lowercase()}-${config.seed}-run-$run" +
        if (reconnect) "-reconnect" else ""

    private fun statusForScenario() = if (config.scenario == SyntheticScenario.MARKET_CLOSED) MarketStatus.CLOSED else MarketStatus.OPEN
    private fun availabilityForQuote() = when (config.scenario) {
        SyntheticScenario.MARKET_CLOSED -> QuoteAvailability.MARKET_CLOSED
        SyntheticScenario.STALE -> QuoteAvailability.STALE
        else -> QuoteAvailability.AVAILABLE
    }

    private fun makeQuotes(run: ReplayRun): List<MarketQuote> {
        val random = Random(config.seed)
        val first = quoteAt(run, 0, 0, config.initialSpreadTicks)
        if (config.scenario == SyntheticScenario.STALE) return listOf(first)
        val generated = mutableListOf(first)
        var cumulativeTicks = 0
        for (index in 1 until config.tickCount) {
            val movement = when (config.scenario) {
                SyntheticScenario.RISING -> 2
                SyntheticScenario.FALLING -> -2
                SyntheticScenario.SHOCK -> if (index == 2) 25 else 0
                SyntheticScenario.NORMAL -> random.nextInt(5) - 2
                else -> 0
            }
            cumulativeTicks += movement
            val spread = if (config.scenario == SyntheticScenario.SPREAD_WIDENING && index >= config.tickCount / 2) {
                config.initialSpreadTicks * 4
            } else config.initialSpreadTicks
            generated += quoteAt(run, index, cumulativeTicks, spread)
        }
        return if (config.scenario == SyntheticScenario.OUT_OF_ORDER) generated + generated[1] else generated
    }

    private fun quoteAt(run: ReplayRun, index: Int, movementTicks: Int, spreadTicks: Int): MarketQuote {
        val marketTime = run.marketStart.plus(config.interval.multipliedBy(index.toLong()))
        val generatedAt = marketTime.plus(config.generationDelay)
        val receivedAt = run.receivedStart.plus(config.interval.multipliedBy(index.toLong()))
            .plus(config.generationDelay).plus(config.transportDelay)
        val elapsed = run.elapsedStartNanos + config.interval.toNanos() * index + config.generationDelay.toNanos() + config.transportDelay.toNanos()
        val bid = config.initialBid.add(config.priceTick.multiply(BigDecimal.valueOf(movementTicks.toLong())))
        val ask = bid.add(config.priceTick.multiply(BigDecimal.valueOf(spreadTicks.toLong())))
        return MarketQuote.create(
            pair = config.pair, bid = bid, ask = ask, priceIncrement = config.priceTick,
            marketTime = marketTime, generatedAt = generatedAt, receivedAt = receivedAt,
            receivedElapsedNanos = elapsed, source = source, sequence = index.toLong(),
            sessionId = "pending", eventOrdinal = index.toLong(), marketStatus = statusForScenario(),
        )
    }
}
