package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.flow.Flow
import java.time.Duration
import java.time.Instant

/** Read-only stream. Starting/stopping it cannot submit or mutate orders. */
interface MarketDataSource {
    val events: Flow<MarketDataEvent>
    suspend fun start()
    suspend fun stop()
}

enum class QuoteRejection {
    INVALID_FUTURE, UNKNOWN_TIME, CLOCK_REGRESSION, DUPLICATE, OUT_OF_ORDER,
    AMBIGUOUS_SAME_TIME, SESSION_NOT_STARTED,
}

sealed interface QuoteAcceptance {
    data class Accepted(val quote: MarketQuote, val recoveredFromGap: Boolean) : QuoteAcceptance
    data class Rejected(val reason: QuoteRejection) : QuoteAcceptance
}

/**
 * Shared quote-order contract used before publication and before OHLC aggregation. Session changes
 * are explicit: sequence/clock state is never silently carried across a reconnect.
 */
class QuoteSequenceGuard {
    private data class Key(val source: QuoteSource, val pair: CurrencyPair)
    private data class State(var sessionId: String, var last: MarketQuote?, var gapActive: Boolean)
    private val states = mutableMapOf<Key, State>()

    fun beginSession(source: QuoteSource, pair: CurrencyPair, sessionId: String) {
        require(sessionId.isNotBlank())
        val key = Key(source, pair)
        val old = states[key]
        states[key] = State(sessionId, last = null, gapActive = old != null)
    }

    fun markGap(source: QuoteSource, pair: CurrencyPair, sessionId: String) {
        val state = states[Key(source, pair)] ?: return
        if (state.sessionId == sessionId) state.gapActive = true
    }

    fun isGapActive(source: QuoteSource, pair: CurrencyPair, sessionId: String): Boolean =
        states[Key(source, pair)]?.let { it.sessionId == sessionId && it.gapActive } ?: true

    fun accept(
        quote: MarketQuote,
        now: Instant,
        nowElapsedNanos: Long,
        policy: FreshnessPolicy = FreshnessPolicy(),
    ): QuoteAcceptance {
        val sessionId = quote.sessionId ?: return QuoteAcceptance.Rejected(QuoteRejection.SESSION_NOT_STARTED)
        val key = Key(quote.source, quote.pair)
        val state = states[key] ?: return QuoteAcceptance.Rejected(QuoteRejection.SESSION_NOT_STARTED)
        if (state.sessionId != sessionId) return QuoteAcceptance.Rejected(QuoteRejection.SESSION_NOT_STARTED)
        val eventOrdinal = quote.eventOrdinal ?: return QuoteAcceptance.Rejected(QuoteRejection.UNKNOWN_TIME)
        val marketTime = quote.marketTime ?: return QuoteAcceptance.Rejected(QuoteRejection.UNKNOWN_TIME)
        val generatedAt = quote.generatedAt ?: return QuoteAcceptance.Rejected(QuoteRejection.UNKNOWN_TIME)
        if (marketTime > generatedAt || generatedAt > quote.receivedAt || marketTime > now) {
            return QuoteAcceptance.Rejected(QuoteRejection.INVALID_FUTURE)
        }
        if (now < quote.receivedAt || nowElapsedNanos < quote.receivedElapsedNanos) {
            return QuoteAcceptance.Rejected(QuoteRejection.CLOCK_REGRESSION)
        }
        val previous = state.last
        if (previous != null) {
            val previousEvent = previous.eventOrdinal ?: return QuoteAcceptance.Rejected(QuoteRejection.UNKNOWN_TIME)
            val previousMarket = previous.marketTime ?: return QuoteAcceptance.Rejected(QuoteRejection.UNKNOWN_TIME)
            if (eventOrdinal <= previousEvent || quote.receivedElapsedNanos <= previous.receivedElapsedNanos) {
                return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
            }
            if (marketTime < previousMarket) return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
            if (marketTime == previousMarket) {
                if (quote.bid.compareTo(previous.bid) == 0 && quote.ask.compareTo(previous.ask) == 0) {
                    return QuoteAcceptance.Rejected(QuoteRejection.DUPLICATE)
                }
                // A coarse/equal source timestamp is usable only with explicit local event order.
                if (eventOrdinal <= previousEvent || quote.sequence == null || previous.sequence == null) {
                    return QuoteAcceptance.Rejected(QuoteRejection.AMBIGUOUS_SAME_TIME)
                }
            }
            if (quote.sequence != null && previous.sequence != null && quote.sequence <= previous.sequence) {
                return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
            }
        }
        state.last = quote
        val recovered = state.gapActive && quote.marketStatus == MarketStatus.OPEN &&
            QuoteFreshnessEvaluator.classify(quote, now, nowElapsedNanos, policy) == QuoteFreshness.FRESH
        if (recovered) state.gapActive = false
        return QuoteAcceptance.Accepted(quote, recovered)
    }
}

data class AcceptedOrderPosition(
    val source: QuoteSource,
    val pair: CurrencyPair,
    val sessionId: String,
    val acceptedAt: Instant,
    val acceptedElapsedNanos: Long,
    /** Last stream event observed atomically with order acceptance; null means unknown and blocks fills. */
    val lastEventOrdinal: Long?,
) {
    init { require(sessionId.isNotBlank()); require(acceptedElapsedNanos >= 0); require(lastEventOrdinal == null || lastEventOrdinal >= 0) }

    companion object {
        /** Capture atomically from the same market snapshot used to accept the virtual order. */
        fun afterAcceptance(snapshot: MarketDataSnapshot, acceptedAt: Instant, acceptedElapsedNanos: Long) =
            AcceptedOrderPosition(
                snapshot.source, snapshot.pair, snapshot.sessionId, acceptedAt, acceptedElapsedNanos,
                snapshot.lastEventOrdinal,
            )
    }
}

enum class ExecutionRejection {
    STALE_CONTEXT, DISCONNECTED, MARKET_NOT_OPEN, GAP, NO_QUOTE, SOURCE_MISMATCH,
    PAIR_MISMATCH, SESSION_MISMATCH, QUOTE_NOT_LATEST, NOT_FRESH, ORDER_POSITION_UNKNOWN,
    NOT_AFTER_ORDER,
}

sealed interface ExecutionEligibility {
    data class Eligible(val quote: MarketQuote) : ExecutionEligibility
    data class Rejected(val reason: ExecutionRejection) : ExecutionEligibility
}

/**
 * This policy deliberately takes a fresh market snapshot for every check, never a cached
 * QuoteReadiness. Callers must obtain the snapshot atomically with current connection/status/gap and
 * latest quote state immediately before a virtual fill decision.
 */
object ExecutableQuotePolicy {
    fun evaluate(
        snapshot: MarketDataSnapshot,
        order: AcceptedOrderPosition,
        now: Instant,
        nowElapsedNanos: Long,
        freshnessPolicy: FreshnessPolicy = FreshnessPolicy(),
        maxSnapshotAge: Duration = Duration.ofMillis(250),
    ): ExecutionEligibility {
        if (now < snapshot.observedAt || nowElapsedNanos < snapshot.observedElapsedNanos ||
            Duration.ofNanos(nowElapsedNanos - snapshot.observedElapsedNanos) > maxSnapshotAge
        ) return ExecutionEligibility.Rejected(ExecutionRejection.STALE_CONTEXT)
        if (snapshot.connection != ConnectionState.CONNECTED) return ExecutionEligibility.Rejected(ExecutionRejection.DISCONNECTED)
        if (snapshot.marketStatus != MarketStatus.OPEN) return ExecutionEligibility.Rejected(ExecutionRejection.MARKET_NOT_OPEN)
        if (snapshot.gapActive) return ExecutionEligibility.Rejected(ExecutionRejection.GAP)
        val quote = snapshot.latestQuote ?: return ExecutionEligibility.Rejected(ExecutionRejection.NO_QUOTE)
        if (order.source != snapshot.source || quote.source != snapshot.source) return ExecutionEligibility.Rejected(ExecutionRejection.SOURCE_MISMATCH)
        if (order.pair != snapshot.pair || quote.pair != snapshot.pair) return ExecutionEligibility.Rejected(ExecutionRejection.PAIR_MISMATCH)
        if (order.sessionId != snapshot.sessionId || quote.sessionId != snapshot.sessionId) return ExecutionEligibility.Rejected(ExecutionRejection.SESSION_MISMATCH)
        if (quote.marketStatus != MarketStatus.OPEN || quote.eventOrdinal != snapshot.latestQuoteOrdinal ||
            snapshot.lastEventOrdinal == null || quote.eventOrdinal == null || quote.eventOrdinal > snapshot.lastEventOrdinal
        ) return ExecutionEligibility.Rejected(ExecutionRejection.QUOTE_NOT_LATEST)
        if (QuoteFreshnessEvaluator.classify(quote, now, nowElapsedNanos, freshnessPolicy) != QuoteFreshness.FRESH) {
            return ExecutionEligibility.Rejected(ExecutionRejection.NOT_FRESH)
        }
        val marketTime = quote.marketTime ?: return ExecutionEligibility.Rejected(ExecutionRejection.NOT_AFTER_ORDER)
        val generatedAt = quote.generatedAt ?: return ExecutionEligibility.Rejected(ExecutionRejection.NOT_AFTER_ORDER)
        val eventOrdinal = quote.eventOrdinal ?: return ExecutionEligibility.Rejected(ExecutionRejection.ORDER_POSITION_UNKNOWN)
        val lastSeen = order.lastEventOrdinal ?: return ExecutionEligibility.Rejected(ExecutionRejection.ORDER_POSITION_UNKNOWN)
        if (quote.receivedAt < order.acceptedAt || quote.receivedElapsedNanos <= order.acceptedElapsedNanos ||
            generatedAt < order.acceptedAt || marketTime < order.acceptedAt || eventOrdinal <= lastSeen
        ) return ExecutionEligibility.Rejected(ExecutionRejection.NOT_AFTER_ORDER)
        return ExecutionEligibility.Eligible(quote)
    }
}
