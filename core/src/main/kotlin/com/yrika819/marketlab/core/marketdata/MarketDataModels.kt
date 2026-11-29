package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.Currency

/** A validated ISO 4217 base/quote pair. Provider-specific tick sizes do not belong here. */
data class CurrencyPair(val base: String, val quote: String) {
    val code: String get() = "$base/$quote"

    init {
        require(base.matches(CURRENCY_CODE) && quote.matches(CURRENCY_CODE)) {
            "Currency codes must be three uppercase ISO 4217 letters"
        }
        Currency.getInstance(base)
        Currency.getInstance(quote)
        require(base != quote) { "Base and quote currencies must differ" }
    }

    companion object {
        fun of(base: String, quote: String): CurrencyPair = CurrencyPair(base, quote)

        fun parse(value: String): CurrencyPair {
            val parts = value.split('/')
            require(parts.size == 2) { "Pair must use BASE/QUOTE format" }
            return of(parts[0], parts[1])
        }

        private val CURRENCY_CODE = Regex("[A-Z]{3}")
    }
}

/** Source identity is carried into every quote and candle; synthetic data is never anonymous. */
sealed interface QuoteSource {
    data class Synthetic(val scenarioId: String, val seed: Long) : QuoteSource {
        init { require(scenarioId.isNotBlank()) }
    }

    data class PublicProvider(val providerId: String) : QuoteSource {
        init { require(providerId.isNotBlank()) }
    }
}

enum class MarketStatus { OPEN, CLOSED, UNKNOWN }
enum class ConnectionState { STOPPED, CONNECTING, CONNECTED_NO_DATA, CONNECTED, DISCONNECTED }
enum class QuoteFreshness { FRESH, STALE, UNAVAILABLE, INVALID_FUTURE }
enum class QuoteAvailability { NO_DATA, AVAILABLE, STALE, MARKET_CLOSED, DISCONNECTED, DATA_UNAVAILABLE, INVALID }
enum class GapReason { MISSING_UPDATE, RECONNECT, INVALID_SEQUENCE }
enum class PriceBasis { BID, ASK, MID }

/** Tick values remain exact decimal strings/BigDecimal throughout the calculation path. */
data class MarketQuote(
    val pair: CurrencyPair,
    val bid: BigDecimal,
    val ask: BigDecimal,
    /** Exact price step supplied by instrument metadata; never guessed from a binary float. */
    val priceIncrement: BigDecimal,
    val marketTime: Instant,
    val receivedAt: Instant,
    val receivedElapsedNanos: Long,
    val source: QuoteSource,
    val sequence: Long?,
    val marketStatus: MarketStatus,
) {
    val spread: BigDecimal get() = ask.subtract(bid)

    init {
        require(bid.signum() > 0) { "Bid must be positive" }
        require(ask.signum() > 0) { "Ask must be positive" }
        require(bid <= ask) { "Bid must not exceed ask" }
        require(priceIncrement.signum() > 0) { "Price increment must be positive" }
        require(bid.remainder(priceIncrement).signum() == 0) { "Bid is not aligned to the price increment" }
        require(ask.remainder(priceIncrement).signum() == 0) { "Ask is not aligned to the price increment" }
        require(receivedElapsedNanos >= 0) { "Monotonic receive time cannot be negative" }
        require(sequence == null || sequence >= 0) { "Sequence cannot be negative" }
    }

    companion object {
        fun create(
            pair: CurrencyPair,
            bid: BigDecimal,
            ask: BigDecimal,
            marketTime: Instant,
            receivedAt: Instant,
            receivedElapsedNanos: Long,
            source: QuoteSource,
            sequence: Long? = null,
            marketStatus: MarketStatus = MarketStatus.UNKNOWN,
            priceIncrement: BigDecimal,
        ): MarketQuote {
            return MarketQuote(pair, bid, ask, priceIncrement, marketTime, receivedAt, receivedElapsedNanos, source, sequence, marketStatus)
        }
    }
}

data class FreshnessPolicy(
    val freshThrough: Duration = Duration.ofSeconds(5),
    val staleThrough: Duration = Duration.ofSeconds(30),
) {
    init {
        require(!freshThrough.isNegative && !freshThrough.isZero)
        require(staleThrough >= freshThrough)
    }
}

object QuoteFreshnessEvaluator {
    fun classify(quote: MarketQuote, now: Instant, nowElapsedNanos: Long, policy: FreshnessPolicy): QuoteFreshness {
        if (quote.marketTime > quote.receivedAt || quote.marketTime > now || now < quote.receivedAt) {
            return QuoteFreshness.INVALID_FUTURE
        }
        if (nowElapsedNanos < quote.receivedElapsedNanos) return QuoteFreshness.INVALID_FUTURE
        val ageNanos = nowElapsedNanos - quote.receivedElapsedNanos
        return when {
            ageNanos <= policy.freshThrough.toNanos() -> QuoteFreshness.FRESH
            ageNanos <= policy.staleThrough.toNanos() -> QuoteFreshness.STALE
            else -> QuoteFreshness.UNAVAILABLE
        }
    }
}

class QuoteReadiness internal constructor(val quote: MarketQuote?, val availability: QuoteAvailability)

object QuoteAvailabilityEvaluator {
    fun classify(
        quote: MarketQuote?,
        connection: ConnectionState,
        gapActive: Boolean,
        now: Instant,
        nowElapsedNanos: Long,
        policy: FreshnessPolicy = FreshnessPolicy(),
    ): QuoteReadiness {
        val availability = when {
            connection == ConnectionState.DISCONNECTED -> QuoteAvailability.DISCONNECTED
            gapActive -> QuoteAvailability.DATA_UNAVAILABLE
            connection != ConnectionState.CONNECTED -> QuoteAvailability.NO_DATA
            quote == null -> QuoteAvailability.NO_DATA
            quote.marketTime > quote.receivedAt || quote.marketTime > now -> QuoteAvailability.INVALID
            quote.marketStatus == MarketStatus.CLOSED -> QuoteAvailability.MARKET_CLOSED
            quote.marketStatus != MarketStatus.OPEN -> QuoteAvailability.DATA_UNAVAILABLE
            else -> when (QuoteFreshnessEvaluator.classify(quote, now, nowElapsedNanos, policy)) {
                QuoteFreshness.FRESH -> QuoteAvailability.AVAILABLE
                QuoteFreshness.STALE -> QuoteAvailability.STALE
                QuoteFreshness.UNAVAILABLE -> QuoteAvailability.DATA_UNAVAILABLE
                QuoteFreshness.INVALID_FUTURE -> QuoteAvailability.INVALID
            }
        }
        return QuoteReadiness(quote, availability)
    }
}

sealed interface MarketDataEvent {
    data class ConnectionChanged(val state: ConnectionState) : MarketDataEvent
    data class MarketStatusChanged(val status: MarketStatus) : MarketDataEvent
    data class AvailabilityChanged(
        val source: QuoteSource,
        val pair: CurrencyPair,
        val availability: QuoteAvailability,
        val evaluatedAt: Instant,
        val evaluatedElapsedNanos: Long,
    ) : MarketDataEvent
    data class QuoteReceived(val quote: MarketQuote) : MarketDataEvent
    data class Gap(val source: QuoteSource, val pair: CurrencyPair, val detectedAt: Instant, val reason: GapReason) : MarketDataEvent
}

enum class Timeframe(val duration: Duration) {
    M1(Duration.ofMinutes(1)),
    M5(Duration.ofMinutes(5)),
    M15(Duration.ofMinutes(15)),
    H1(Duration.ofHours(1)),
}

/** Volume is deliberately absent: the public ticker supplies no traded volume. */
data class Candle(
    val pair: CurrencyPair,
    val source: QuoteSource,
    val timeframe: Timeframe,
    val start: Instant,
    val basis: PriceBasis,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val isFinal: Boolean,
) {
    init {
        require(open.signum() > 0 && high.signum() > 0 && low.signum() > 0 && close.signum() > 0)
        require(start.nano == 0 && Math.floorMod(start.epochSecond, timeframe.duration.seconds) == 0L) {
            "Candle start must align to its UTC timeframe boundary"
        }
        require(high >= open && high >= close && high >= low)
        require(low <= open && low <= close && low <= high)
    }

    val endExclusive: Instant get() = start.plus(timeframe.duration)
}

sealed interface CandleUpdate {
    data class Changed(val candle: Candle) : CandleUpdate
    data class MissingPeriod(val fromInclusive: Instant, val toExclusive: Instant) : CandleUpdate
    data class Rejected(val reason: CandleRejectReason) : CandleUpdate
}

enum class CandleRejectReason { WRONG_PAIR, WRONG_SOURCE, INVALID_FUTURE, DUPLICATE, OUT_OF_ORDER, MARKET_CLOSED, WINDOW_FINALIZED }
