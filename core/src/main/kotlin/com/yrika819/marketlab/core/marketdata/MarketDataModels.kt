@file:UseSerializers(com.yrika819.marketlab.core.serialization.BigDecimalAsStringSerializer::class, com.yrika819.marketlab.core.serialization.InstantAsStringSerializer::class)

package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.Currency
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** A validated ISO 4217 base/quote pair. */
@Serializable
data class CurrencyPair(val base: String, val quote: String) {
    val code: String get() = "$base/$quote"

    init {
        require(base.matches(CURRENCY_CODE) && quote.matches(CURRENCY_CODE))
        Currency.getInstance(base)
        Currency.getInstance(quote)
        require(base != quote)
    }

    companion object {
        fun of(base: String, quote: String) = CurrencyPair(base, quote)
        fun parse(value: String): CurrencyPair {
            val parts = value.split('/')
            require(parts.size == 2) { "Pair must use BASE/QUOTE format" }
            return of(parts[0], parts[1])
        }
        private val CURRENCY_CODE = Regex("[A-Z]{3}")
    }
}

@Serializable
sealed interface QuoteSource {
    @Serializable
    data class Synthetic(val scenarioId: String, val seed: Long) : QuoteSource {
        init { require(scenarioId.isNotBlank()) }
    }
    @Serializable
    data class PublicProvider(val providerId: String) : QuoteSource {
        init { require(providerId.isNotBlank()) }
    }
}

@Serializable enum class MarketStatus { OPEN, CLOSED, UNKNOWN }
@Serializable enum class ConnectionState { STOPPED, CONNECTING, CONNECTED_NO_DATA, CONNECTED, DISCONNECTED }
@Serializable enum class QuoteFreshness { FRESH, STALE, UNAVAILABLE, INVALID_FUTURE, CLOCK_REGRESSION }
@Serializable enum class QuoteAvailability { NO_DATA, AVAILABLE, STALE, MARKET_CLOSED, DISCONNECTED, DATA_UNAVAILABLE, INVALID }
@Serializable enum class GapReason { MISSING_UPDATE, RECONNECT, INVALID_SEQUENCE }
@Serializable enum class PriceBasis { BID, ASK, MID }

/**
 * Source/exchange time, source generation time, local wall receipt time and local monotonic receipt
 * time are distinct. Missing source or generation time is representable for diagnostics, but is
 * never eligible for execution.
 */
@Serializable
data class MarketQuote(
    val pair: CurrencyPair,
    val bid: BigDecimal,
    val ask: BigDecimal,
    val priceIncrement: BigDecimal,
    val marketTime: Instant?,
    val generatedAt: Instant?,
    val receivedAt: Instant,
    val receivedElapsedNanos: Long,
    val source: QuoteSource,
    val sequence: Long?,
    val sessionId: String?,
    val eventOrdinal: Long?,
    val marketStatus: MarketStatus,
) {
    val spread: BigDecimal get() = ask.subtract(bid)

    init {
        require(bid.signum() > 0)
        require(ask.signum() > 0)
        require(bid <= ask)
        require(priceIncrement.signum() > 0)
        require(bid.remainder(priceIncrement).signum() == 0)
        require(ask.remainder(priceIncrement).signum() == 0)
        require(receivedElapsedNanos >= 0)
        require(sequence == null || sequence >= 0)
        require(sessionId == null || sessionId.isNotBlank())
        require(eventOrdinal == null || eventOrdinal >= 0)
    }

    companion object {
        fun create(
            pair: CurrencyPair,
            bid: BigDecimal,
            ask: BigDecimal,
            marketTime: Instant?,
            receivedAt: Instant,
            receivedElapsedNanos: Long,
            source: QuoteSource,
            sequence: Long? = null,
            marketStatus: MarketStatus = MarketStatus.UNKNOWN,
            priceIncrement: BigDecimal,
            generatedAt: Instant? = null,
            sessionId: String? = null,
            eventOrdinal: Long? = null,
        ) = MarketQuote(
            pair, bid, ask, priceIncrement, marketTime, generatedAt, receivedAt,
            receivedElapsedNanos, source, sequence, sessionId, eventOrdinal, marketStatus,
        )
    }
}

data class FreshnessPolicy(
    val freshThrough: Duration = Duration.ofSeconds(5),
    val staleThrough: Duration = Duration.ofSeconds(30),
    val maxGenerationToReceive: Duration = Duration.ofSeconds(5),
) {
    init {
        require(!freshThrough.isNegative && !freshThrough.isZero)
        require(staleThrough >= freshThrough)
        require(!maxGenerationToReceive.isNegative)
    }
}

data class QuoteTimeAssessment(
    val freshness: QuoteFreshness,
    val marketAge: Duration?,
    val generationToReceiveDelay: Duration?,
    val receiveAgeMonotonic: Duration?,
)

object QuoteFreshnessEvaluator {
    fun assess(
        quote: MarketQuote,
        now: Instant,
        nowElapsedNanos: Long,
        policy: FreshnessPolicy,
    ): QuoteTimeAssessment {
        val marketTime = quote.marketTime
            ?: return QuoteTimeAssessment(QuoteFreshness.UNAVAILABLE, null, null, null)
        val generatedAt = quote.generatedAt
            ?: return QuoteTimeAssessment(QuoteFreshness.UNAVAILABLE, null, null, null)
        if (marketTime > generatedAt || generatedAt > quote.receivedAt || marketTime > now) {
            return QuoteTimeAssessment(QuoteFreshness.INVALID_FUTURE, null, null, null)
        }
        if (now < quote.receivedAt || nowElapsedNanos < quote.receivedElapsedNanos) {
            return QuoteTimeAssessment(QuoteFreshness.CLOCK_REGRESSION, null, null, null)
        }
        val marketAge = Duration.between(marketTime, now)
        val transportDelay = Duration.between(generatedAt, quote.receivedAt)
        val receiveAge = Duration.ofNanos(nowElapsedNanos - quote.receivedElapsedNanos)
        if (transportDelay > policy.maxGenerationToReceive) {
            return QuoteTimeAssessment(QuoteFreshness.UNAVAILABLE, marketAge, transportDelay, receiveAge)
        }
        val conservativeAge = maxOf(marketAge, receiveAge)
        val freshness = when {
            conservativeAge <= policy.freshThrough -> QuoteFreshness.FRESH
            conservativeAge <= policy.staleThrough -> QuoteFreshness.STALE
            else -> QuoteFreshness.UNAVAILABLE
        }
        return QuoteTimeAssessment(freshness, marketAge, transportDelay, receiveAge)
    }

    fun classify(quote: MarketQuote, now: Instant, nowElapsedNanos: Long, policy: FreshnessPolicy) =
        assess(quote, now, nowElapsedNanos, policy).freshness
}

/** A point-in-time source snapshot; execution code must obtain a current one for each decision. */
data class MarketDataSnapshot(
    val source: QuoteSource,
    val pair: CurrencyPair,
    val sessionId: String,
    val latestQuote: MarketQuote?,
    val connection: ConnectionState,
    val marketStatus: MarketStatus,
    val gapActive: Boolean,
    val observedAt: Instant,
    val observedElapsedNanos: Long,
    val revision: Long,
    val lastEventOrdinal: Long?,
    val latestQuoteOrdinal: Long? = latestQuote?.eventOrdinal,
) {
    init {
        require(sessionId.isNotBlank())
        require(observedElapsedNanos >= 0 && revision >= 0)
        require(lastEventOrdinal == null || lastEventOrdinal >= 0)
        require(latestQuoteOrdinal == latestQuote?.eventOrdinal)
        require(latestQuoteOrdinal == null || lastEventOrdinal != null && lastEventOrdinal >= latestQuoteOrdinal)
    }
}

data class QuoteReadiness(
    val snapshot: MarketDataSnapshot,
    val availability: QuoteAvailability,
    val freshness: QuoteFreshness?,
    val evaluatedAt: Instant,
    val evaluatedElapsedNanos: Long,
)

object QuoteAvailabilityEvaluator {
    fun classify(
        snapshot: MarketDataSnapshot,
        now: Instant,
        nowElapsedNanos: Long,
        policy: FreshnessPolicy = FreshnessPolicy(),
    ): QuoteReadiness {
        val quote = snapshot.latestQuote
        val assessment = quote?.let { QuoteFreshnessEvaluator.assess(it, now, nowElapsedNanos, policy) }
        val availability = when {
            snapshot.connection == ConnectionState.DISCONNECTED || snapshot.connection == ConnectionState.STOPPED -> QuoteAvailability.DISCONNECTED
            snapshot.gapActive -> QuoteAvailability.DATA_UNAVAILABLE
            snapshot.connection != ConnectionState.CONNECTED -> QuoteAvailability.NO_DATA
            quote == null -> QuoteAvailability.NO_DATA
            quote.source != snapshot.source || quote.pair != snapshot.pair || quote.sessionId != snapshot.sessionId -> QuoteAvailability.INVALID
            snapshot.marketStatus == MarketStatus.CLOSED -> QuoteAvailability.MARKET_CLOSED
            snapshot.marketStatus != MarketStatus.OPEN || quote.marketStatus != MarketStatus.OPEN -> QuoteAvailability.DATA_UNAVAILABLE
            assessment?.freshness == QuoteFreshness.FRESH -> QuoteAvailability.AVAILABLE
            assessment?.freshness == QuoteFreshness.STALE -> QuoteAvailability.STALE
            assessment?.freshness == QuoteFreshness.UNAVAILABLE -> QuoteAvailability.DATA_UNAVAILABLE
            else -> QuoteAvailability.INVALID
        }
        return QuoteReadiness(snapshot, availability, assessment?.freshness, now, nowElapsedNanos)
    }
}

@Serializable
sealed interface MarketDataEvent {
    @Serializable
    data class ConnectionChanged(val state: ConnectionState, val source: QuoteSource, val pair: CurrencyPair, val sessionId: String, val eventOrdinal: Long, val at: Instant, val elapsedNanos: Long) : MarketDataEvent
    @Serializable
    data class MarketStatusChanged(val status: MarketStatus, val source: QuoteSource, val pair: CurrencyPair, val sessionId: String, val eventOrdinal: Long, val at: Instant, val elapsedNanos: Long) : MarketDataEvent
    @Serializable
    data class AvailabilityChanged(
        val source: QuoteSource,
        val pair: CurrencyPair,
        val sessionId: String,
        val eventOrdinal: Long,
        val availability: QuoteAvailability,
        val evaluatedAt: Instant,
        val evaluatedElapsedNanos: Long,
    ) : MarketDataEvent
    @Serializable
    data class QuoteReceived(val quote: MarketQuote) : MarketDataEvent
    @Serializable
    data class Gap(val source: QuoteSource, val pair: CurrencyPair, val sessionId: String, val eventOrdinal: Long, val detectedAt: Instant, val elapsedNanos: Long, val reason: GapReason) : MarketDataEvent
}

enum class Timeframe(val duration: Duration) {
    M1(Duration.ofMinutes(1)), M5(Duration.ofMinutes(5)), M15(Duration.ofMinutes(15)), H1(Duration.ofHours(1)),
}

/** No volume: a quote stream contains no observation of traded volume. */
data class Candle(
    val pair: CurrencyPair,
    val source: QuoteSource,
    val sessionId: String,
    val timeframe: Timeframe,
    val start: Instant,
    val basis: PriceBasis,
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
    val finalization: CandleFinalization,
) {
    init {
        require(sessionId.isNotBlank())
        require(open.signum() > 0 && high.signum() > 0 && low.signum() > 0 && close.signum() > 0)
        require(start.nano == 0 && Math.floorMod(start.epochSecond, timeframe.duration.seconds) == 0L)
        require(high >= open && high >= close && high >= low)
        require(low <= open && low <= close && low <= high)
    }
    val isFinal: Boolean get() = finalization != CandleFinalization.OPEN
    val endExclusive: Instant get() = start.plus(timeframe.duration)
}

enum class CandleFinalization { OPEN, WATERMARK, SESSION_INTERRUPTED }

sealed interface CandleUpdate {
    data class Changed(val candle: Candle) : CandleUpdate
    data class MissingPeriod(val fromInclusive: Instant, val toExclusive: Instant, val cause: MissingPeriodCause = MissingPeriodCause.NO_QUOTES) : CandleUpdate
    data class Unavailable(val at: Instant, val reason: UnavailableReason) : CandleUpdate
    data class Rejected(val reason: CandleRejectReason) : CandleUpdate
}

enum class UnavailableReason { MARKET_CLOSED, DISCONNECTED, DATA_GAP, RECONNECT }
enum class MissingPeriodCause { NO_QUOTES, MARKET_CLOSED, DISCONNECTED, SOURCE_GAP, RECONNECT }
enum class CandleRejectReason {
    WRONG_PAIR, WRONG_SOURCE, INVALID_FUTURE, UNKNOWN_TIME, DUPLICATE, OUT_OF_ORDER,
    MARKET_CLOSED, WINDOW_FINALIZED, WATERMARK_REVERSED, SESSION_NOT_STARTED,
}
