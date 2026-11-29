package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.time.Instant

/** Event-time OHLC aggregation. Missing windows are reported and never filled with fabricated bars. */
class CandleAggregator(
    private val pair: CurrencyPair,
    private val timeframe: Timeframe,
    private val basis: PriceBasis = PriceBasis.MID,
) {
    private var current: MutableCandle? = null
    private var source: QuoteSource? = null
    private var closedThrough: Instant? = null
    private var lastMarketTime: Instant? = null
    private var lastBid: BigDecimal? = null
    private var lastAsk: BigDecimal? = null

    fun accept(quote: MarketQuote): List<CandleUpdate> {
        if (quote.pair != pair) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_PAIR))
        if (source != null && quote.source != source) return listOf(CandleUpdate.Rejected(CandleRejectReason.WRONG_SOURCE))
        if (quote.marketTime > quote.receivedAt) return listOf(CandleUpdate.Rejected(CandleRejectReason.INVALID_FUTURE))
        if (quote.marketStatus != MarketStatus.OPEN) return listOf(CandleUpdate.Rejected(CandleRejectReason.MARKET_CLOSED))
        val bucketStart = bucketStart(quote.marketTime)
        if (closedThrough != null && bucketStart < closedThrough) {
            return listOf(CandleUpdate.Rejected(CandleRejectReason.WINDOW_FINALIZED))
        }

        val previousTime = lastMarketTime
        if (previousTime != null) {
            if (quote.marketTime < previousTime) return listOf(CandleUpdate.Rejected(CandleRejectReason.OUT_OF_ORDER))
            if (quote.marketTime == previousTime) {
                return listOf(
                    CandleUpdate.Rejected(
                        if (quote.bid == lastBid && quote.ask == lastAsk) CandleRejectReason.DUPLICATE else CandleRejectReason.OUT_OF_ORDER,
                    ),
                )
            }
        }

        val price = when (basis) {
            PriceBasis.BID -> quote.bid
            PriceBasis.ASK -> quote.ask
            PriceBasis.MID -> quote.bid.add(quote.ask).divide(BigDecimal("2"))
        }
        val prior = current
        val updates = mutableListOf<CandleUpdate>()
        when {
            prior == null -> {
                source = quote.source
                current = MutableCandle(bucketStart, quote.source, price)
            }
            bucketStart == prior.start -> prior.add(price)
            bucketStart > prior.start -> {
                updates += CandleUpdate.Changed(prior.snapshot(isFinal = true))
                closedThrough = prior.start.plus(timeframe.duration)
                if (bucketStart > prior.start.plus(timeframe.duration)) {
                    updates += CandleUpdate.MissingPeriod(prior.start.plus(timeframe.duration), bucketStart)
                }
                current = MutableCandle(bucketStart, quote.source, price)
            }
            else -> return listOf(CandleUpdate.Rejected(CandleRejectReason.OUT_OF_ORDER))
        }
        lastMarketTime = quote.marketTime
        lastBid = quote.bid
        lastAsk = quote.ask
        updates += CandleUpdate.Changed(current!!.snapshot(isFinal = false))
        return updates
    }

    /** Finalizes only when a caller-provided event-time watermark has passed the window end. */
    fun advanceWatermark(watermark: Instant): List<CandleUpdate> {
        val active = current ?: return emptyList()
        val candleEnd = active.start.plus(timeframe.duration)
        if (watermark < candleEnd) return emptyList()
        current = null
        closedThrough = candleEnd
        return listOf(CandleUpdate.Changed(active.snapshot(isFinal = true)))
    }

    private fun bucketStart(time: Instant): Instant {
        val bucketSeconds = timeframe.duration.seconds
        val bucketEpochSeconds = Math.floorDiv(time.epochSecond, bucketSeconds) * bucketSeconds
        return Instant.ofEpochSecond(bucketEpochSeconds)
    }

    private inner class MutableCandle(val start: Instant, val source: QuoteSource, first: BigDecimal) {
        private val open = first
        private var high = first
        private var low = first
        private var close = first

        fun add(value: BigDecimal) {
            if (value > high) high = value
            if (value < low) low = value
            close = value
        }

        fun snapshot(isFinal: Boolean) = Candle(
            pair = pair,
            source = source,
            timeframe = timeframe,
            start = start,
            basis = basis,
            open = open,
            high = high,
            low = low,
            close = close,
            isFinal = isFinal,
        )
    }
}
