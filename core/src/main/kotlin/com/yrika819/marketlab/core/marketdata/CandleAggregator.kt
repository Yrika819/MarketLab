package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.time.Instant

/** Event-time OHLC aggregation; it shares the quote ordering gate and never fabricates bars. */
class CandleAggregator(
    private val pair: CurrencyPair,
    private val timeframe: Timeframe,
    private val basis: PriceBasis = PriceBasis.MID,
) {
    private var current: MutableCandle? = null
    private var source: QuoteSource? = null
    private var sessionId: String? = null
    private var connection = ConnectionState.STOPPED
    private var marketStatus = MarketStatus.UNKNOWN
    private var gapActive = false
    private var watermark: Instant? = null
    private var coverageCursor: Instant? = null
    private var lastStreamEventOrdinal: Long? = null
    private var pendingMissingCause = MissingPeriodCause.NO_QUOTES
    private val sequenceGuard = QuoteSequenceGuard()

    /** Convenience for direct quotes; event-driven callers should send session/state events first. */
    fun accept(quote: MarketQuote): List<CandleUpdate> {
        val rejected = validateQuoteEnvelope(quote)
        if (rejected != null) return listOf(CandleUpdate.Rejected(rejected))
        val ordinal = quote.eventOrdinal ?: return listOf(CandleUpdate.Rejected(CandleRejectReason.UNKNOWN_TIME))
        if (!canAdvanceEventOrdinal(ordinal)) return listOf(CandleUpdate.Rejected(CandleRejectReason.OUT_OF_ORDER))
        lastStreamEventOrdinal = ordinal
        return acceptQuoteCore(quote)
    }

    private fun acceptQuoteCore(quote: MarketQuote): List<CandleUpdate> {
        if (quote.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        val quoteSession = quote.sessionId ?: return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        if (quote.source != source) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_SOURCE))
        if (quoteSession != sessionId) return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        if (connection != ConnectionState.CONNECTED) return listOf(CandleUpdate.Unavailable(quote.marketTime ?: quote.receivedAt, UnavailableReason.DISCONNECTED))
        if (quote.marketStatus == MarketStatus.CLOSED || marketStatus == MarketStatus.CLOSED) {
            return listOf(CandleUpdate.Unavailable(quote.marketTime ?: quote.receivedAt, UnavailableReason.MARKET_CLOSED))
        }
        if (quote.marketStatus != MarketStatus.OPEN || marketStatus != MarketStatus.OPEN) {
            return listOf(CandleUpdate.Rejected(CandleRejectReason.MARKET_CLOSED))
        }
        val marketTime = quote.marketTime ?: return listOf(CandleUpdate.Rejected(CandleRejectReason.UNKNOWN_TIME))
        val generatedAt = quote.generatedAt ?: return listOf(CandleUpdate.Rejected(CandleRejectReason.UNKNOWN_TIME))
        if (marketTime > generatedAt || generatedAt > quote.receivedAt) return listOf(CandleUpdate.Rejected(CandleRejectReason.INVALID_FUTURE))
        val bucketStart = bucketStart(marketTime)
        val confirmedThrough = watermark?.let(::floorToBoundary)
        if ((confirmedThrough != null && bucketStart < confirmedThrough) ||
            (coverageCursor != null && bucketStart < coverageCursor)
        ) {
            return listOf(CandleUpdate.Rejected(CandleRejectReason.WINDOW_FINALIZED))
        }
        if (QuoteFreshnessEvaluator.classify(quote, quote.receivedAt, quote.receivedElapsedNanos, FreshnessPolicy()) != QuoteFreshness.FRESH) {
            gapActive = true
            sequenceGuard.markGap(quote.source, pair, quoteSession)
            return listOf(CandleUpdate.Unavailable(marketTime, UnavailableReason.DATA_GAP))
        }
        val accepted = sequenceGuard.accept(quote, quote.receivedAt, quote.receivedElapsedNanos)
        if (accepted is QuoteAcceptance.Rejected) return listOf(CandleUpdate.Rejected(accepted.reason.toCandleReason()))
        if (gapActive) {
            if ((accepted as QuoteAcceptance.Accepted).recoveredFromGap) gapActive = false
            else return listOf(CandleUpdate.Unavailable(marketTime, UnavailableReason.DATA_GAP))
        }

        val price = when (basis) {
            PriceBasis.BID -> quote.bid
            PriceBasis.ASK -> quote.ask
            PriceBasis.MID -> quote.bid.add(quote.ask).divide(BigDecimal("2"))
        }
        val updates = mutableListOf<CandleUpdate>()
        val prior = current
        if (prior != null && prior.start != bucketStart) {
            if (bucketStart < prior.start) return listOf(CandleUpdate.Rejected(CandleRejectReason.OUT_OF_ORDER))
            updates += CandleUpdate.Changed(prior.snapshot(CandleFinalization.WATERMARK))
            current = null
            coverageCursor = prior.start.plus(timeframe.duration)
        }
        val next = current
        if (next == null) {
            val cursor = coverageCursor
            if (cursor != null && bucketStart > cursor) {
                updates += missingPeriod(cursor, bucketStart)
            } else if (cursor != null && bucketStart == cursor) {
                pendingMissingCause = MissingPeriodCause.NO_QUOTES
            }
            current = MutableCandle(bucketStart, quote.source, quoteSession, price)
            if (coverageCursor == null || bucketStart > cursorOrEpoch()) coverageCursor = bucketStart
        } else {
            next.add(price)
        }
        val active = current ?: error("Candle creation invariant")
        updates += CandleUpdate.Changed(active.snapshot(CandleFinalization.OPEN))
        return updates
    }

    /** Stream-aware entry point preserves close, disconnect, gap and reconnection boundaries. */
    fun accept(event: MarketDataEvent): List<CandleUpdate> {
        val envelopeFailure = validateEventEnvelope(event)
        if (envelopeFailure != null) return listOf(CandleUpdate.Rejected(envelopeFailure))
        val ordinal = when (event) {
            is MarketDataEvent.ConnectionChanged -> event.eventOrdinal
            is MarketDataEvent.MarketStatusChanged -> event.eventOrdinal
            is MarketDataEvent.AvailabilityChanged -> event.eventOrdinal
            is MarketDataEvent.Gap -> event.eventOrdinal
            is MarketDataEvent.QuoteReceived -> event.quote.eventOrdinal
        } ?: return listOf(CandleUpdate.Rejected(CandleRejectReason.UNKNOWN_TIME))
        if (!canAdvanceEventOrdinal(ordinal)) return listOf(CandleUpdate.Rejected(CandleRejectReason.OUT_OF_ORDER))
        lastStreamEventOrdinal = ordinal
        return when (event) {
            is MarketDataEvent.QuoteReceived -> acceptQuoteCore(event.quote)
            is MarketDataEvent.ConnectionChanged -> onConnection(event)
            is MarketDataEvent.MarketStatusChanged -> onMarketStatus(event)
            is MarketDataEvent.Gap -> onGap(event)
            is MarketDataEvent.AvailabilityChanged -> onAvailability(event)
        }
    }

    private fun canAdvanceEventOrdinal(value: Long): Boolean =
        value >= 0 && (lastStreamEventOrdinal == null || value > lastStreamEventOrdinal!!)

    /** Rejects unrelated or invalid session transitions before consuming their stream ordinal. */
    private fun validateEventEnvelope(event: MarketDataEvent): CandleRejectReason? {
        val eventPair = when (event) {
            is MarketDataEvent.ConnectionChanged -> event.pair
            is MarketDataEvent.MarketStatusChanged -> event.pair
            is MarketDataEvent.AvailabilityChanged -> event.pair
            is MarketDataEvent.Gap -> event.pair
            is MarketDataEvent.QuoteReceived -> event.quote.pair
        }
        if (eventPair != pair) return CandleRejectReason.WRONG_PAIR
        val eventSource = when (event) {
            is MarketDataEvent.ConnectionChanged -> event.source
            is MarketDataEvent.MarketStatusChanged -> event.source
            is MarketDataEvent.AvailabilityChanged -> event.source
            is MarketDataEvent.Gap -> event.source
            is MarketDataEvent.QuoteReceived -> event.quote.source
        }
        if (source != null && eventSource != source) return CandleRejectReason.WRONG_SOURCE
        val eventSession = when (event) {
            is MarketDataEvent.ConnectionChanged -> event.sessionId
            is MarketDataEvent.MarketStatusChanged -> event.sessionId
            is MarketDataEvent.AvailabilityChanged -> event.sessionId
            is MarketDataEvent.Gap -> event.sessionId
            is MarketDataEvent.QuoteReceived -> event.quote.sessionId
        } ?: return CandleRejectReason.SESSION_NOT_STARTED
        if (eventSession.isBlank()) return CandleRejectReason.SESSION_NOT_STARTED

        val currentSession = sessionId
        if (currentSession == null) {
            return if (event is MarketDataEvent.ConnectionChanged && event.state == ConnectionState.CONNECTING) null
            else CandleRejectReason.SESSION_NOT_STARTED
        }
        if (eventSession != currentSession) {
            val canStartNewSession = event is MarketDataEvent.ConnectionChanged &&
                event.state == ConnectionState.CONNECTING &&
                connection in setOf(ConnectionState.STOPPED, ConnectionState.DISCONNECTED)
            return if (canStartNewSession) null else CandleRejectReason.SESSION_NOT_STARTED
        }
        return null
    }

    private fun validateQuoteEnvelope(quote: MarketQuote): CandleRejectReason? {
        if (quote.pair != pair) return CandleRejectReason.WRONG_PAIR
        if (source == null) return CandleRejectReason.SESSION_NOT_STARTED
        if (quote.source != source) return CandleRejectReason.WRONG_SOURCE
        if (quote.sessionId == null || quote.sessionId != sessionId) return CandleRejectReason.SESSION_NOT_STARTED
        return null
    }

    /** Watermarks must be monotonic; confirmed empty windows are reported, never filled. */
    fun advanceWatermark(value: Instant): List<CandleUpdate> {
        val previous = watermark
        if (previous != null && value < previous) {
            return listOf(CandleUpdate.Rejected(CandleRejectReason.WATERMARK_REVERSED))
        }
        watermark = value
        val boundary = floorToBoundary(value)
        val updates = mutableListOf<CandleUpdate>()
        val active = current
        if (active != null && active.start.plus(timeframe.duration) <= value) {
            updates += CandleUpdate.Changed(active.snapshot(CandleFinalization.WATERMARK))
            current = null
            coverageCursor = active.start.plus(timeframe.duration)
        }
        val cursor = coverageCursor
        if (cursor != null && boundary > cursor) {
            updates += missingPeriod(cursor, boundary)
            coverageCursor = boundary
        } else if (cursor == null) {
            // A watermark establishes the beginning of observable coverage even before first tick.
            coverageCursor = boundary
        }
        return updates
    }

    private fun onConnection(event: MarketDataEvent.ConnectionChanged): List<CandleUpdate> {
        if (event.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        val updates = mutableListOf<CandleUpdate>()
        val oldSession = sessionId
        if (event.state == ConnectionState.CONNECTING && event.sessionId != oldSession) {
            current?.let {
                updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
                coverageCursor = it.start.plus(timeframe.duration)
                current = null
            }
            if (source != null && source != event.source) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_SOURCE))
            source = event.source
            sessionId = event.sessionId
            sequenceGuard.beginSession(event.source, pair, event.sessionId)
            gapActive = oldSession != null
            if (oldSession != null) pendingMissingCause = MissingPeriodCause.RECONNECT
            connection = ConnectionState.CONNECTING
            marketStatus = MarketStatus.UNKNOWN
        } else if (event.source != source || event.sessionId != sessionId) {
            return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        } else {
            connection = event.state
        }
        when (event.state) {
            ConnectionState.DISCONNECTED -> {
                gapActive = true
                pendingMissingCause = MissingPeriodCause.DISCONNECTED
                sequenceGuard.markGap(event.source, pair, event.sessionId)
                current?.let {
                    updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
                    coverageCursor = it.start.plus(timeframe.duration)
                    current = null
                }
                updates += CandleUpdate.Unavailable(event.at, UnavailableReason.DISCONNECTED)
            }
            ConnectionState.STOPPED -> {
                pendingMissingCause = MissingPeriodCause.DISCONNECTED
                current?.let {
                    updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
                    coverageCursor = it.start.plus(timeframe.duration)
                    current = null
                }
                connection = ConnectionState.STOPPED
            }
            ConnectionState.CONNECTED_NO_DATA -> connection = ConnectionState.CONNECTED_NO_DATA
            ConnectionState.CONNECTED -> connection = ConnectionState.CONNECTED
            ConnectionState.CONNECTING -> Unit
        }
        return updates
    }

    private fun onMarketStatus(event: MarketDataEvent.MarketStatusChanged): List<CandleUpdate> {
        if (event.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        if (event.source != source || event.sessionId != sessionId) return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        marketStatus = event.status
        if (event.status != MarketStatus.CLOSED) return emptyList()
        pendingMissingCause = MissingPeriodCause.MARKET_CLOSED
        val updates = mutableListOf<CandleUpdate>()
        current?.let {
            updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
            coverageCursor = it.start.plus(timeframe.duration)
            current = null
        }
        updates += CandleUpdate.Unavailable(event.at, UnavailableReason.MARKET_CLOSED)
        return updates
    }

    private fun onGap(event: MarketDataEvent.Gap): List<CandleUpdate> {
        if (event.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        if (event.source != source || event.sessionId != sessionId) return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        gapActive = true
        pendingMissingCause = if (event.reason == GapReason.RECONNECT) MissingPeriodCause.RECONNECT else MissingPeriodCause.SOURCE_GAP
        sequenceGuard.markGap(event.source, pair, event.sessionId)
        val updates = mutableListOf<CandleUpdate>()
        current?.let {
            updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
            coverageCursor = it.start.plus(timeframe.duration)
            current = null
        }
        updates += CandleUpdate.Unavailable(event.detectedAt,
            if (event.reason == GapReason.RECONNECT) UnavailableReason.RECONNECT else UnavailableReason.DATA_GAP)
        return updates
    }

    private fun onAvailability(event: MarketDataEvent.AvailabilityChanged): List<CandleUpdate> {
        if (event.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        if (event.source != source || event.sessionId != sessionId) return listOf(CandleUpdate.Rejected(CandleRejectReason.SESSION_NOT_STARTED))
        if (event.availability == QuoteAvailability.DATA_UNAVAILABLE || event.availability == QuoteAvailability.STALE || event.availability == QuoteAvailability.INVALID) {
            gapActive = true
            pendingMissingCause = MissingPeriodCause.SOURCE_GAP
            sequenceGuard.markGap(event.source, pair, event.sessionId)
            return listOf(CandleUpdate.Unavailable(event.evaluatedAt, UnavailableReason.DATA_GAP))
        }
        if (event.availability == QuoteAvailability.MARKET_CLOSED) {
            marketStatus = MarketStatus.CLOSED
            pendingMissingCause = MissingPeriodCause.MARKET_CLOSED
            val updates = mutableListOf<CandleUpdate>()
            current?.let {
                updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
                coverageCursor = it.start.plus(timeframe.duration)
                current = null
            }
            updates += CandleUpdate.Unavailable(event.evaluatedAt, UnavailableReason.MARKET_CLOSED)
            return updates
        }
        if (event.availability == QuoteAvailability.DISCONNECTED) {
            connection = ConnectionState.DISCONNECTED
            gapActive = true
            pendingMissingCause = MissingPeriodCause.DISCONNECTED
            sequenceGuard.markGap(event.source, pair, event.sessionId)
            val updates = mutableListOf<CandleUpdate>()
            current?.let {
                updates += CandleUpdate.Changed(it.snapshot(CandleFinalization.SESSION_INTERRUPTED))
                coverageCursor = it.start.plus(timeframe.duration)
                current = null
            }
            updates += CandleUpdate.Unavailable(event.evaluatedAt, UnavailableReason.DISCONNECTED)
            return updates
        }
        return emptyList()
    }

    private fun bucketStart(time: Instant): Instant = floorToBoundary(time)

    private fun floorToBoundary(time: Instant): Instant {
        val seconds = timeframe.duration.seconds
        return Instant.ofEpochSecond(Math.floorDiv(time.epochSecond, seconds) * seconds)
    }

    private fun cursorOrEpoch() = coverageCursor ?: Instant.MIN

    private fun missingPeriod(from: Instant, to: Instant): CandleUpdate.MissingPeriod =
        CandleUpdate.MissingPeriod(from, to, pendingMissingCause).also {
            pendingMissingCause = MissingPeriodCause.NO_QUOTES
        }

    private fun QuoteRejection.toCandleReason() = when (this) {
        QuoteRejection.INVALID_FUTURE -> CandleRejectReason.INVALID_FUTURE
        QuoteRejection.UNKNOWN_TIME -> CandleRejectReason.UNKNOWN_TIME
        QuoteRejection.CLOCK_REGRESSION -> CandleRejectReason.OUT_OF_ORDER
        QuoteRejection.DUPLICATE -> CandleRejectReason.DUPLICATE
        QuoteRejection.OUT_OF_ORDER, QuoteRejection.AMBIGUOUS_SAME_TIME -> CandleRejectReason.OUT_OF_ORDER
        QuoteRejection.SESSION_NOT_STARTED -> CandleRejectReason.SESSION_NOT_STARTED
    }

    private inner class MutableCandle(
        val start: Instant,
        val source: QuoteSource,
        val sessionId: String,
        first: BigDecimal,
    ) {
        private val open = first
        private var high = first
        private var low = first
        private var close = first
        fun add(value: BigDecimal) {
            if (value > high) high = value
            if (value < low) low = value
            close = value
        }
        fun snapshot(finalization: CandleFinalization) = Candle(
            pair, source, sessionId, timeframe, start, basis, open, high, low, close, finalization,
        )
    }
}
