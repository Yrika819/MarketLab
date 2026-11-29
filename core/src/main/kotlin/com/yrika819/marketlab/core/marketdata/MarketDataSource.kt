package com.yrika819.marketlab.core.marketdata

import kotlinx.coroutines.flow.Flow

/** Read-only stream. Starting and stopping the data source cannot submit or mutate orders. */
interface MarketDataSource {
    val events: Flow<MarketDataEvent>
    suspend fun start()
    suspend fun stop()
}

enum class QuoteRejection { INVALID_FUTURE, DUPLICATE, OUT_OF_ORDER, AMBIGUOUS_SAME_TIME }

sealed interface QuoteAcceptance {
    data class Accepted(val quote: MarketQuote, val recoveredFromGap: Boolean) : QuoteAcceptance
    data class Rejected(val reason: QuoteRejection) : QuoteAcceptance
}

/** Per-source/pair ordering and duplicate gate. A gap blocks consumers until the next valid quote. */
class QuoteSequenceGuard {
    private val lastByPair = mutableMapOf<Pair<QuoteSource, CurrencyPair>, MarketQuote>()
    private val gapPairs = mutableSetOf<Pair<QuoteSource, CurrencyPair>>()

    fun markGap(source: QuoteSource, pair: CurrencyPair) {
        gapPairs += source to pair
    }

    fun accept(quote: MarketQuote): QuoteAcceptance {
        if (quote.marketTime > quote.receivedAt) return QuoteAcceptance.Rejected(QuoteRejection.INVALID_FUTURE)
        val key = quote.source to quote.pair
        val previous = lastByPair[key]
        if (previous != null) {
            when {
                quote.receivedElapsedNanos < previous.receivedElapsedNanos -> return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
                quote.marketTime < previous.marketTime -> return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
                quote.marketTime == previous.marketTime && quote.bid == previous.bid && quote.ask == previous.ask ->
                    return QuoteAcceptance.Rejected(QuoteRejection.DUPLICATE)
                quote.marketTime == previous.marketTime -> return QuoteAcceptance.Rejected(QuoteRejection.AMBIGUOUS_SAME_TIME)
            }
            if (quote.sequence != null && previous.sequence != null && quote.sequence <= previous.sequence) {
                return QuoteAcceptance.Rejected(QuoteRejection.OUT_OF_ORDER)
            }
        }
        lastByPair[key] = quote
        val recovered = gapPairs.remove(key)
        return QuoteAcceptance.Accepted(quote, recovered)
    }
}

/** Quote contract used by future virtual fills. It contains no order API. */
object ExecutableQuotePolicy {
    fun isEligible(readiness: QuoteReadiness, orderAcceptedAt: java.time.Instant): Boolean {
        if (readiness.availability != QuoteAvailability.AVAILABLE) return false
        val quote = readiness.quote ?: return false
        if (quote.receivedAt < orderAcceptedAt || quote.marketTime < orderAcceptedAt) return false
        if (quote.marketTime > quote.receivedAt) return false
        return true
    }
}
