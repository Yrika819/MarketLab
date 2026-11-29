package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.Random

enum class SyntheticScenario {
    NORMAL,
    RISING,
    FALLING,
    SHOCK,
    SPREAD_WIDENING,
    MARKET_CLOSED,
    DISCONNECTED,
    STALE,
    MISSING,
    DUPLICATE,
    OUT_OF_ORDER,
}

data class SyntheticMarketConfig(
    val pair: CurrencyPair,
    val seed: Long,
    val scenario: SyntheticScenario,
    val startMarketTime: Instant,
    val startReceivedAt: Instant = startMarketTime,
    val startElapsedNanos: Long = 0,
    val interval: Duration = Duration.ofSeconds(1),
    val priceTick: BigDecimal = BigDecimal("0.001"),
    val initialBid: BigDecimal = BigDecimal("150.000"),
    val initialSpreadTicks: Int = 8,
    val tickCount: Int = 8,
) {
    init {
        require(startElapsedNanos >= 0)
        require(!interval.isNegative && !interval.isZero)
        require(priceTick.signum() > 0)
        require(initialBid.signum() > 0)
        require(initialSpreadTicks >= 0)
        require(tickCount in 2..100)
    }
}

/**
 * Finite deterministic replay source. It emits no network traffic and uses no wall-clock randomness.
 * Scenario prices are synthetic and carry the seed/scenario identity in every quote.
 */
class SyntheticMarketDataSource(private val config: SyntheticMarketConfig) : MarketDataSource {
    private val mutableEvents = MutableSharedFlow<MarketDataEvent>(replay = 512)
    private val mutableState = MutableStateFlow(ConnectionState.STOPPED)
    private var running = false
    private val source = QuoteSource.Synthetic(config.scenario.name.lowercase(), config.seed)

    override val events: Flow<MarketDataEvent> = mutableEvents.asSharedFlow()
    val connectionState = mutableState.asStateFlow()

    override suspend fun start() {
        if (running) return
        running = true
        transition(ConnectionState.CONNECTING)
        transition(ConnectionState.CONNECTED_NO_DATA)
        mutableEvents.emit(MarketDataEvent.AvailabilityChanged(
            source, config.pair, QuoteAvailability.NO_DATA, config.startReceivedAt, config.startElapsedNanos,
        ))
        mutableEvents.emit(MarketDataEvent.MarketStatusChanged(statusForScenario()))

        val quotes = makeQuotes()
        for ((index, quote) in quotes.withIndex()) {
            if (!running) break
            if (config.scenario == SyntheticScenario.MISSING && index == 1) {
                mutableEvents.emit(MarketDataEvent.Gap(source, config.pair, quote.marketTime, GapReason.MISSING_UPDATE))
                mutableEvents.emit(MarketDataEvent.AvailabilityChanged(
                    source, config.pair, QuoteAvailability.DATA_UNAVAILABLE, quote.marketTime, quote.receivedElapsedNanos,
                ))
                continue
            }
            if (config.scenario == SyntheticScenario.DISCONNECTED && index == quotes.size / 2) {
                transition(ConnectionState.DISCONNECTED)
                mutableEvents.emit(MarketDataEvent.Gap(source, config.pair, quote.marketTime, GapReason.RECONNECT))
                mutableEvents.emit(MarketDataEvent.AvailabilityChanged(
                    source, config.pair, QuoteAvailability.DISCONNECTED, quote.marketTime, quote.receivedElapsedNanos,
                ))
                transition(ConnectionState.CONNECTING)
                transition(ConnectionState.CONNECTED_NO_DATA)
            }
            mutableEvents.emit(MarketDataEvent.QuoteReceived(quote))
            if (mutableState.value == ConnectionState.CONNECTED_NO_DATA) transition(ConnectionState.CONNECTED)
            val evaluatedAt = if (config.scenario == SyntheticScenario.STALE) quote.receivedAt.plusSeconds(6) else quote.receivedAt
            val evaluatedElapsed = if (config.scenario == SyntheticScenario.STALE) {
                quote.receivedElapsedNanos + Duration.ofSeconds(6).toNanos()
            } else quote.receivedElapsedNanos
            mutableEvents.emit(MarketDataEvent.AvailabilityChanged(
                source, config.pair, availabilityForQuote(), evaluatedAt, evaluatedElapsed,
            ))
            when (config.scenario) {
                SyntheticScenario.DUPLICATE -> if (index == 1) mutableEvents.emit(MarketDataEvent.QuoteReceived(quote))
                else -> Unit
            }
        }
        if (config.scenario == SyntheticScenario.DISCONNECTED && running) transition(ConnectionState.DISCONNECTED)
    }

    override suspend fun stop() {
        if (!running && mutableState.value == ConnectionState.STOPPED) return
        running = false
        transition(ConnectionState.STOPPED)
    }

    private suspend fun transition(state: ConnectionState) {
        mutableState.value = state
        mutableEvents.emit(MarketDataEvent.ConnectionChanged(state))
    }

    private fun statusForScenario(): MarketStatus =
        if (config.scenario == SyntheticScenario.MARKET_CLOSED) MarketStatus.CLOSED else MarketStatus.OPEN

    private fun availabilityForQuote(): QuoteAvailability = when (config.scenario) {
        SyntheticScenario.MARKET_CLOSED -> QuoteAvailability.MARKET_CLOSED
        SyntheticScenario.STALE -> QuoteAvailability.STALE
        else -> QuoteAvailability.AVAILABLE
    }

    private fun makeQuotes(): List<MarketQuote> {
        val random = Random(config.seed)
        val first = quoteAt(0, 0, config.initialSpreadTicks)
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
            val spread = when (config.scenario) {
                SyntheticScenario.SPREAD_WIDENING -> if (index >= config.tickCount / 2) config.initialSpreadTicks * 4 else config.initialSpreadTicks
                else -> config.initialSpreadTicks
            }
            generated += quoteAt(index, cumulativeTicks, spread)
        }
        return when (config.scenario) {
            SyntheticScenario.OUT_OF_ORDER -> generated.toMutableList().apply {
                add(generated[1])
            }
            else -> generated
        }
    }

    private fun quoteAt(index: Int, movementTicks: Int, spreadTicks: Int): MarketQuote {
        val marketTime = config.startMarketTime.plus(config.interval.multipliedBy(index.toLong()))
        val bid = config.initialBid.add(config.priceTick.multiply(BigDecimal.valueOf(movementTicks.toLong())))
        val ask = bid.add(config.priceTick.multiply(BigDecimal.valueOf(spreadTicks.toLong())))
        val receivedAt = config.startReceivedAt.plus(config.interval.multipliedBy(index.toLong()))
        val elapsed = config.startElapsedNanos + config.interval.toNanos() * index
        return MarketQuote.create(
            pair = config.pair,
            bid = bid,
            ask = ask,
            priceIncrement = config.priceTick,
            marketTime = marketTime,
            receivedAt = receivedAt,
            receivedElapsedNanos = elapsed,
            source = source,
            sequence = index.toLong(),
            marketStatus = statusForScenario(),
        )
    }
}
