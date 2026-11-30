package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant

/**
 * Deterministic in-memory paper ledger. Market events and order acceptance share this object's
 * monitor, so the acceptance cursor and subsequent quote processing have one explicit order.
 * There is deliberately no API that accepts cached QuoteReadiness or an external snapshot.
 */
class VirtualLedger(
    val accountId: String,
    val instrument: VirtualInstrument,
    initialCashJpy: BigDecimal,
    private val freshnessPolicy: FreshnessPolicy = FreshnessPolicy(),
) {
    private data class Feed(
        val source: QuoteSource.Synthetic? = null,
        val sessionId: String? = null,
        val connection: ConnectionState = ConnectionState.STOPPED,
        val marketStatus: MarketStatus = MarketStatus.UNKNOWN,
        val gapActive: Boolean = false,
        val reportedUnavailable: Boolean = false,
        val lastEventOrdinal: Long? = null,
        val latestQuote: MarketQuote? = null,
        val lastEventAt: Instant? = null,
        val lastEventElapsedNanos: Long? = null,
    )

    private data class State(
        val cash: BigDecimal,
        val lots: List<VirtualLot> = emptyList(),
        val orders: Map<String, AcceptedOrder> = emptyMap(),
        val entries: List<LedgerEntry> = emptyList(),
        val feed: Feed = Feed(),
        val marketEventFingerprints: Map<String, String> = emptyMap(),
        val seenSessionIds: Set<String> = emptySet(),
        val nextAcceptanceOrdinal: Long = 1,
        val halted: Boolean = false,
    )

    private val quoteSequenceGuard = QuoteSequenceGuard()
    private val policyVersion = "virtual-ledger-v1"
    private val roundingRuleVersion = "JPY-HALF_UP-SETTLEMENT-EVENT-v1"
    private val initialCash: BigDecimal
    private var state: State

    init {
        require(accountId.isNotBlank())
        require(initialCashJpy.signum() >= 0)
        require(initialCashJpy.stripTrailingZeros().scale() <= 0) { "JPY balance must be a whole number" }
        initialCash = initialCashJpy.setScale(0, RoundingMode.UNNECESSARY)
        state = State(initialCash)
    }

    /**
     * Call once per source event with the consumer's captured wall and monotonic clocks. This
     * method serializes quote admission, order fills and ledger commits with acceptOrder().
     */
    @Synchronized
    fun onMarketEvent(event: MarketDataEvent, evaluatedAt: Instant, evaluatedElapsedNanos: Long): MarketEventResult {
        if (state.halted) return MarketEventResult.IntegrityFailure("ledger is halted")
        if (evaluatedElapsedNanos < 0) return MarketEventResult.Rejected("negative monotonic evaluation time")

        val identity = eventIdentity(event) ?: return MarketEventResult.Rejected("event has no supported identity")
        val (source, pair, sessionId, ordinal) = identity
        if (source !is QuoteSource.Synthetic) return MarketEventResult.Ignored("only synthetic market data is accepted")
        if (pair != instrument.pair) return MarketEventResult.Ignored("event pair does not match the instrument")
        if (sessionId.isBlank() || ordinal < 0) return MarketEventResult.Rejected("invalid event session or ordinal")

        val oldFeed = state.feed
        val sourceEventId = syntheticEventId(source, pair, sessionId, ordinal)
        val fingerprint = eventFingerprint(event)
        val priorFingerprint = state.marketEventFingerprints[sourceEventId]
        if (priorFingerprint != null) {
            if (priorFingerprint == fingerprint) return MarketEventResult.Ignored("duplicate market event replay")
            haltForConflict(sourceEventId, "market event key was replayed with different contents")
            return MarketEventResult.IntegrityFailure("market event key was replayed with different contents")
        }
        val eventClock = eventClock(event) ?: return MarketEventResult.Rejected("event clock is unknown")
        val (eventAt, eventElapsed) = eventClock
        if (eventAt > evaluatedAt || eventElapsed > evaluatedElapsedNanos) {
            return MarketEventResult.Rejected("event is in the future of its evaluation clock")
        }
        if (oldFeed.lastEventAt?.let { eventAt < it } == true ||
            oldFeed.lastEventElapsedNanos?.let { eventElapsed < it } == true
        ) return MarketEventResult.Rejected("market event clock regressed")
        val startsSession = event is MarketDataEvent.ConnectionChanged &&
            event.state == ConnectionState.CONNECTING &&
            (oldFeed.sessionId == null || sessionId != oldFeed.sessionId)
        if (startsSession) {
            if (sessionId in state.seenSessionIds) return MarketEventResult.Rejected("a closed synthetic session cannot be reopened")
            if (oldFeed.sessionId != null && oldFeed.connection !in setOf(ConnectionState.STOPPED, ConnectionState.DISCONNECTED)) {
                return MarketEventResult.Rejected("session switch requires a stopped or disconnected source")
            }
        } else {
            if (oldFeed.sessionId == null || oldFeed.source != source || oldFeed.sessionId != sessionId) {
                return MarketEventResult.Ignored("event is outside the active session")
            }
            val lastOrdinal = oldFeed.lastEventOrdinal
            if (lastOrdinal == null) return MarketEventResult.Rejected("active event cursor is unknown")
            if (ordinal <= lastOrdinal) return MarketEventResult.Rejected("event ordinal is not strictly increasing")
        }

        if (!startsSession && !isLegalTransition(event, oldFeed)) {
            return MarketEventResult.Rejected("illegal market-data state transition")
        }

        var nextFeed: Feed
        var acceptedQuote: MarketQuote? = null
        var recoveryQuote = false

        if (startsSession) {
            quoteSequenceGuard.beginSession(source, pair, sessionId)
            nextFeed = Feed(
                source = source,
                sessionId = sessionId,
                connection = ConnectionState.CONNECTING,
                marketStatus = MarketStatus.UNKNOWN,
                gapActive = oldFeed.sessionId != null,
                lastEventOrdinal = ordinal,
                lastEventAt = eventAt,
                lastEventElapsedNanos = eventElapsed,
            )
        } else {
            nextFeed = oldFeed.copy(lastEventOrdinal = ordinal, lastEventAt = eventAt, lastEventElapsedNanos = eventElapsed)
            when (event) {
                is MarketDataEvent.ConnectionChanged -> {
                    if (event.state in setOf(ConnectionState.DISCONNECTED, ConnectionState.STOPPED)) {
                        quoteSequenceGuard.markGap(source, pair, sessionId)
                    }
                    nextFeed = when (event.state) {
                        ConnectionState.CONNECTING -> return MarketEventResult.Rejected("duplicate CONNECTING state")
                        ConnectionState.CONNECTED_NO_DATA -> nextFeed.copy(connection = event.state, latestQuote = null)
                        ConnectionState.CONNECTED -> nextFeed.copy(connection = event.state)
                        ConnectionState.DISCONNECTED -> nextFeed.copy(connection = event.state, gapActive = true, latestQuote = null)
                        ConnectionState.STOPPED -> nextFeed.copy(connection = event.state, gapActive = true, latestQuote = null)
                    }
                }
                is MarketDataEvent.MarketStatusChanged -> {
                    nextFeed = nextFeed.copy(
                        marketStatus = event.status,
                        latestQuote = if (event.status == MarketStatus.OPEN) null else nextFeed.latestQuote,
                    )
                }
                is MarketDataEvent.AvailabilityChanged -> {
                    nextFeed = nextFeed.copy(reportedUnavailable = event.availability != QuoteAvailability.AVAILABLE)
                }
                is MarketDataEvent.Gap -> {
                    quoteSequenceGuard.markGap(source, pair, sessionId)
                    nextFeed = nextFeed.copy(gapActive = true)
                }
                is MarketDataEvent.QuoteReceived -> {
                    val quote = event.quote
                    if (quote.source != source || quote.pair != pair || quote.sessionId != sessionId || quote.eventOrdinal != ordinal) {
                        return MarketEventResult.Rejected("quote envelope does not match its active stream")
                    }
                    if (quote.priceIncrement.compareTo(instrument.priceIncrement) != 0) {
                        return MarketEventResult.Rejected("quote price increment does not match the instrument")
                    }
                    val acceptance = quoteSequenceGuard.accept(quote, evaluatedAt, evaluatedElapsedNanos, freshnessPolicy)
                    if (acceptance !is QuoteAcceptance.Accepted) {
                        val reason = (acceptance as QuoteAcceptance.Rejected).reason.name
                        return MarketEventResult.Rejected("quote rejected: $reason")
                    }
                    acceptedQuote = quote
                    recoveryQuote = acceptance.recoveredFromGap
                    nextFeed = nextFeed.copy(
                        latestQuote = quote,
                        gapActive = if (recoveryQuote) false else nextFeed.gapActive,
                        reportedUnavailable = false,
                    )
                }
            }
        }

        val interrupted = startsSession || event is MarketDataEvent.Gap ||
            event is MarketDataEvent.ConnectionChanged && event.state in setOf(ConnectionState.DISCONNECTED, ConnectionState.STOPPED) ||
            event is MarketDataEvent.MarketStatusChanged && event.status == MarketStatus.CLOSED
        var nextOrders = state.orders
        var nextEntries = state.entries
        if (interrupted) {
            val reason = when {
                startsSession -> "market session changed"
                event is MarketDataEvent.Gap -> "market data gap"
                event is MarketDataEvent.ConnectionChanged -> "market connection unavailable"
                else -> "market closed"
            }
            val active = state.orders.values.filter { it.status == OrderStatus.ACCEPTED }
            for (order in active) {
                val entry = LedgerEntry.OrderCancelled(
                    eventId = "order:cancel:${stable(order.order.orderId)}:${stable(sourceEventId)}",
                    orderId = order.order.orderId,
                    reason = reason,
                    sourceEventId = sourceEventId,
                    balanceBefore = state.cash,
                    balanceAfter = state.cash,
                )
                nextEntries = nextEntries + entry
                nextOrders = nextOrders + (order.order.orderId to order.copy(status = OrderStatus.CANCELLED))
            }
        }

        var nextLots = state.lots
        var nextCash = state.cash
        val filledIds = mutableListOf<String>()
        if (acceptedQuote != null && !recoveryQuote && !oldFeed.gapActive) {
            val quote = acceptedQuote!!
            val snapshot = toSnapshot(nextFeed, evaluatedAt, evaluatedElapsedNanos)
            val readiness = QuoteAvailabilityEvaluator.classify(snapshot, evaluatedAt, evaluatedElapsedNanos, freshnessPolicy)
            if (readiness.availability == QuoteAvailability.AVAILABLE && quote.marketStatus == MarketStatus.OPEN) {
                val eligibleOrders = nextOrders.values
                    .filter { it.status == OrderStatus.ACCEPTED }
                    .sortedBy { it.acceptanceOrdinal }
                    .filter { isAfterAcceptance(it, quote) }
                for (accepted in eligibleOrders) {
                    val order = accepted.order
                    val available = nextLots.filter { it.pair == order.pair && it.side == order.side }
                        .fold(BigDecimal.ZERO) { sum, lot -> sum.add(lot.remainingQuantity) }
                    if (order.action == OrderAction.CLOSE && order.quantity.compareTo(available) > 0) {
                        val rejection = LedgerEntry.OrderRejected(
                            eventId = "order:reject:${stable(order.orderId)}:${stable(quoteIdentity(quote).eventId)}",
                            orderId = order.orderId,
                            reason = "close quantity exceeds open virtual quantity",
                            balanceBefore = nextCash,
                            balanceAfter = nextCash,
                        )
                        nextEntries = nextEntries + rejection
                        nextOrders = nextOrders + (order.orderId to accepted.copy(status = OrderStatus.REJECTED))
                        continue
                    }
                    val fillId = "fill:${stable(order.orderId)}:${stable(quoteIdentity(quote).eventId)}"
                    val fillPrice = executionPrice(order.action, order.side, quote)
                    val fill = LedgerEntry.Fill(
                        eventId = fillId,
                        orderId = order.orderId,
                        fillId = fillId,
                        action = order.action,
                        side = order.side,
                        quantity = order.quantity,
                        price = fillPrice,
                        priceSide = executionPriceSide(order.action, order.side),
                        quote = quoteIdentity(quote),
                        policyVersion = policyVersion,
                        balanceBefore = nextCash,
                        balanceAfter = nextCash,
                    )
                    nextEntries = nextEntries + fill
                    if (order.action == OrderAction.OPEN) {
                        val lotId = "lot:${stable(order.orderId)}:${stable(fillId)}"
                        nextLots = nextLots + VirtualLot(
                            lotId = lotId,
                            orderId = order.orderId,
                            fillId = fillId,
                            pair = order.pair,
                            side = order.side,
                            originalQuantity = order.quantity,
                            remainingQuantity = order.quantity,
                            entryPrice = fillPrice,
                            entryQuote = quoteIdentity(quote),
                            policyVersion = policyVersion,
                        )
                    } else {
                        val closeResult = try {
                            closeLots(nextLots, accepted, quote, fillId, nextCash, nextEntries)
                        } catch (failure: LedgerInvariantException) {
                            val eventId = "integrity-failure:${order.orderId}:${quoteIdentity(quote).eventId}"
                            val violation = LedgerEntry.OrderRejected(
                                eventId = eventId,
                                orderId = order.orderId,
                                reason = "INTEGRITY FAILURE: ${failure.message}",
                                balanceBefore = state.cash,
                                balanceAfter = state.cash,
                            )
                            state = state.copy(
                                entries = state.entries + violation,
                                halted = true,
                            )
                            return MarketEventResult.IntegrityFailure(failure.message ?: "ledger invariant failed")
                        }
                        nextLots = closeResult.lots
                        nextCash = closeResult.cash
                        nextEntries = closeResult.entries
                    }
                    nextOrders = nextOrders + (order.orderId to accepted.copy(status = OrderStatus.FILLED))
                    filledIds += order.orderId
                }
            }
        }

        state = state.copy(
            cash = nextCash,
            lots = nextLots,
            orders = nextOrders,
            entries = nextEntries,
            feed = nextFeed,
            marketEventFingerprints = state.marketEventFingerprints + (sourceEventId to fingerprint),
            seenSessionIds = if (startsSession) state.seenSessionIds + sessionId else state.seenSessionIds,
        )
        return MarketEventResult.Applied(sourceEventId, filledIds)
    }

    /** Re-evaluates the current ledger-owned feed snapshot at the supplied clocks. */
    @Synchronized
    fun acceptOrder(order: VirtualOrder, acceptedAt: Instant, acceptedElapsedNanos: Long): LedgerResult {
        if (state.halted) return LedgerResult.IntegrityFailure("ledger is halted")
        if (acceptedElapsedNanos < 0) return LedgerResult.Rejected("negative monotonic acceptance time", order.orderId)
        val previous = state.orders[order.orderId]
        if (previous != null) {
            if (sameOrder(previous.order, order)) return LedgerResult.Accepted(previous, idempotentReplay = true)
            haltForConflict("order:${order.orderId}", "same order ID was reused with different contents")
            return LedgerResult.IntegrityFailure("same order ID was reused with different contents")
        }
        if (order.pair != instrument.pair) return LedgerResult.Rejected("order pair does not match instrument", order.orderId)
        if (order.pair.quote != instrument.settlementCurrency) return LedgerResult.Rejected("non-JPY quote currency is unsupported", order.orderId)
        val feed = state.feed
        val source = feed.source ?: return LedgerResult.Rejected("synthetic market session has not started", order.orderId)
        val sessionId = feed.sessionId ?: return LedgerResult.Rejected("synthetic market session is unknown", order.orderId)
        val cursor = feed.lastEventOrdinal ?: return LedgerResult.Rejected("market event cursor is unknown", order.orderId)
        if (feed.connection != ConnectionState.CONNECTED || feed.marketStatus != MarketStatus.OPEN || feed.gapActive || feed.reportedUnavailable) {
            return LedgerResult.Rejected("market context is not execution-ready", order.orderId)
        }
        val snapshot = toSnapshot(feed, acceptedAt, acceptedElapsedNanos)
        val readiness = QuoteAvailabilityEvaluator.classify(snapshot, acceptedAt, acceptedElapsedNanos, freshnessPolicy)
        if (readiness.availability != QuoteAvailability.AVAILABLE) {
            return LedgerResult.Rejected("current synthetic quote is not fresh and available (${readiness.availability})", order.orderId)
        }
        val quote = feed.latestQuote ?: return LedgerResult.Rejected("no current quote", order.orderId)
        if (quote.source != source || quote.pair != order.pair || quote.sessionId != sessionId || quote.marketStatus != MarketStatus.OPEN) {
            return LedgerResult.Rejected("current quote identity does not match order context", order.orderId)
        }
        if (order.action == OrderAction.CLOSE) {
            val openQuantity = state.lots.filter { it.pair == order.pair && it.side == order.side }
                .fold(BigDecimal.ZERO) { sum, lot -> sum.add(lot.remainingQuantity) }
            if (order.quantity.compareTo(openQuantity) > 0) {
                return LedgerResult.Rejected("close quantity exceeds open virtual quantity", order.orderId)
            }
        }
        val accepted = AcceptedOrder(
            order = order.copy(quantity = order.quantity.setScale(0, RoundingMode.UNNECESSARY)),
            acceptedAt = acceptedAt,
            acceptedElapsedNanos = acceptedElapsedNanos,
            acceptedAfterEventOrdinal = cursor,
            acceptanceOrdinal = state.nextAcceptanceOrdinal,
            sessionId = sessionId,
            source = source,
            status = OrderStatus.ACCEPTED,
        )
        val entry = LedgerEntry.OrderAccepted(
            eventId = "order:accepted:${stable(order.orderId)}",
            orderId = order.orderId,
            action = order.action,
            side = order.side,
            pair = order.pair,
            quantity = accepted.order.quantity,
            acceptedAt = acceptedAt,
            acceptedElapsedNanos = acceptedElapsedNanos,
            acceptedAfterEventOrdinal = cursor,
            acceptanceOrdinal = accepted.acceptanceOrdinal,
            sessionId = sessionId,
            source = source,
            policyVersion = policyVersion,
            balanceBefore = state.cash,
            balanceAfter = state.cash,
        )
        state = state.copy(
            orders = state.orders + (order.orderId to accepted),
            entries = state.entries + entry,
            nextAcceptanceOrdinal = state.nextAcceptanceOrdinal + 1,
        )
        return LedgerResult.Accepted(accepted)
    }

    @Synchronized
    fun snapshot(): LedgerSnapshot = LedgerSnapshot(
        accountId = accountId,
        initialCashJpy = initialCash,
        cashBalanceJpy = state.cash,
        lots = state.lots.toList(),
        orders = state.orders.values.toList(),
        entries = state.entries.toList(),
        halted = state.halted,
    )

    /** Reconstructs account and position state solely from the immutable event stream. */
    @Synchronized
    fun audit(): LedgerAuditResult {
        val result = LedgerAuditor.reconstruct(initialCash, state.entries, state.cash, state.lots, state.orders)
        if (!result.valid && !state.halted) state = state.copy(halted = true)
        return result
    }

    /** One synchronized account view; open positions never turn unavailable marks into zero. */
    @Synchronized
    fun accountValuation(now: Instant, nowElapsedNanos: Long): AccountValuation {
        val realized = state.entries.filterIsInstance<LedgerEntry.Settlement>()
            .fold(BigDecimal.ZERO) { sum, entry -> sum.add(entry.roundedAmount) }
        if (state.halted) {
            return AccountValuation.Unavailable(initialCash, state.cash, realized, "ledger is halted")
        }
        if (state.lots.none { it.remainingQuantity.signum() > 0 }) {
            return AccountValuation.Available(initialCash, state.cash, realized, BigDecimal.ZERO, state.cash, null)
        }
        if (nowElapsedNanos < 0) {
            return AccountValuation.Unavailable(initialCash, state.cash, realized, "negative monotonic evaluation time")
        }
        val feed = state.feed
        val readiness = QuoteAvailabilityEvaluator.classify(toSnapshot(feed, now, nowElapsedNanos), now, nowElapsedNanos, freshnessPolicy)
        if (readiness.availability != QuoteAvailability.AVAILABLE) {
            return AccountValuation.Unavailable(initialCash, state.cash, realized, "market quote is unavailable (${readiness.availability})")
        }
        val quote = feed.latestQuote ?: return AccountValuation.Unavailable(initialCash, state.cash, realized, "no current quote")
        val unrealized = state.lots.fold(BigDecimal.ZERO) { sum, lot ->
            val mark = if (lot.side == PositionSide.LONG) quote.bid else quote.ask
            sum.add(unrealizedForLot(lot, mark))
        }
        return AccountValuation.Available(initialCash, state.cash, realized, unrealized, state.cash.add(unrealized), quoteIdentity(quote).eventId)
    }

    /** Mark-to-market never substitutes zero for missing, stale, closed or unavailable input. */
    @Synchronized
    fun unrealizedValuation(now: Instant, nowElapsedNanos: Long): UnrealizedValuation {
        if (state.halted) return UnrealizedValuation.Unavailable("ledger is halted")
        if (nowElapsedNanos < 0) return UnrealizedValuation.Unavailable("negative monotonic evaluation time")
        val feed = state.feed
        val snapshot = toSnapshot(feed, now, nowElapsedNanos)
        val readiness = QuoteAvailabilityEvaluator.classify(snapshot, now, nowElapsedNanos, freshnessPolicy)
        if (readiness.availability != QuoteAvailability.AVAILABLE) {
            return UnrealizedValuation.Unavailable("market quote is unavailable (${readiness.availability})")
        }
        val quote = feed.latestQuote ?: return UnrealizedValuation.Unavailable("no current quote")
        val amount = state.lots.fold(BigDecimal.ZERO) { sum, lot ->
            val sidePrice = if (lot.side == PositionSide.LONG) quote.bid else quote.ask
            sum.add(unrealizedForLot(lot, sidePrice))
        }
        return UnrealizedValuation.Available(amount, quoteIdentity(quote).eventId)
    }

    private data class CloseResult(
        val lots: List<VirtualLot>,
        val cash: BigDecimal,
        val entries: List<LedgerEntry>,
    )

    private fun closeLots(
        lots: List<VirtualLot>,
        accepted: AcceptedOrder,
        quote: MarketQuote,
        fillId: String,
        cash: BigDecimal,
        existingEntries: List<LedgerEntry>,
    ): CloseResult {
        var remaining = accepted.order.quantity
        var nextLots = lots
        var exactTotal = BigDecimal.ZERO
        var entries = existingEntries
        val exitPrice = executionPrice(OrderAction.CLOSE, accepted.order.side, quote)
        val matching = lots.filter { it.pair == accepted.order.pair && it.side == accepted.order.side && it.remainingQuantity.signum() > 0 }
        for (lot in matching) {
            if (remaining.signum() == 0) break
            val allocated = minOf(lot.remainingQuantity, remaining)
            val pnl = if (lot.side == PositionSide.LONG) {
                exitPrice.subtract(lot.entryPrice).multiply(allocated)
            } else {
                lot.entryPrice.subtract(exitPrice).multiply(allocated)
            }
            exactTotal = exactTotal.add(pnl)
            val allocation = LedgerEntry.Allocation(
                eventId = "allocation:${stable(fillId)}:${stable(lot.lotId)}",
                orderId = accepted.order.orderId,
                fillId = fillId,
                lotId = lot.lotId,
                quantity = allocated,
                entryPrice = lot.entryPrice,
                exitPrice = exitPrice,
                unroundedProfitLoss = pnl,
                quote = quoteIdentity(quote),
                policyVersion = policyVersion,
                balanceBefore = cash,
                balanceAfter = cash,
            )
            entries = entries + allocation
            val newRemaining = lot.remainingQuantity.subtract(allocated)
            nextLots = nextLots.map { if (it.lotId == lot.lotId) it.copy(remainingQuantity = newRemaining) else it }
            remaining = remaining.subtract(allocated)
        }
        if (remaining.signum() != 0) throw LedgerInvariantException("close allocation did not consume the validated quantity")
        val rounded = exactTotal.setScale(0, RoundingMode.HALF_UP)
        val after = cash.add(rounded).setScale(0, RoundingMode.UNNECESSARY)
        val settlement = LedgerEntry.Settlement(
            eventId = "settlement:${stable(fillId)}",
            orderId = accepted.order.orderId,
            fillId = fillId,
            quote = quoteIdentity(quote),
            currency = "JPY",
            unroundedAmount = exactTotal,
            roundedAmount = rounded,
            roundingRuleVersion = roundingRuleVersion,
            policyVersion = policyVersion,
            balanceBefore = cash,
            balanceAfter = after,
        )
        entries = entries + settlement
        return CloseResult(nextLots, after, entries)
    }

    private fun haltForConflict(key: String, reason: String) {
        val eventId = "integrity-conflict:${stable(key)}"
        val violation = LedgerEntry.OrderRejected(
            eventId = eventId,
            orderId = key,
            reason = "INTEGRITY FAILURE: $reason",
            balanceBefore = state.cash,
            balanceAfter = state.cash,
        )
        state = state.copy(
            entries = state.entries + violation,
            halted = true,
        )
    }

    private fun isAfterAcceptance(order: AcceptedOrder, quote: MarketQuote): Boolean =
        order.source == quote.source &&
            order.order.pair == quote.pair &&
            order.sessionId == quote.sessionId &&
            quote.eventOrdinal != null && quote.eventOrdinal > order.acceptedAfterEventOrdinal &&
            quote.receivedElapsedNanos > order.acceptedElapsedNanos &&
            quote.marketTime != null && quote.marketTime >= order.acceptedAt

    private fun toSnapshot(feed: Feed, now: Instant, elapsed: Long): MarketDataSnapshot {
        val source = feed.source ?: QuoteSource.Synthetic("uninitialized", 0L)
        val session = feed.sessionId ?: "uninitialized"
        return MarketDataSnapshot(
            source = source,
            pair = instrument.pair,
            sessionId = session,
            latestQuote = feed.latestQuote,
            connection = feed.connection,
            marketStatus = feed.marketStatus,
            gapActive = feed.gapActive || feed.reportedUnavailable,
            observedAt = now,
            observedElapsedNanos = elapsed,
            revision = 0,
            lastEventOrdinal = feed.lastEventOrdinal,
        )
    }

    private fun eventIdentity(event: MarketDataEvent): EventIdentity? = when (event) {
        is MarketDataEvent.ConnectionChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal)
        is MarketDataEvent.MarketStatusChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal)
        is MarketDataEvent.AvailabilityChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal)
        is MarketDataEvent.Gap -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal)
        is MarketDataEvent.QuoteReceived -> event.quote.let { quote ->
            EventIdentity(quote.source, quote.pair, quote.sessionId ?: "", quote.eventOrdinal ?: -1)
        }
    }

    private fun eventClock(event: MarketDataEvent): Pair<Instant, Long>? = when (event) {
        is MarketDataEvent.ConnectionChanged -> event.at to event.elapsedNanos
        is MarketDataEvent.MarketStatusChanged -> event.at to event.elapsedNanos
        is MarketDataEvent.AvailabilityChanged -> event.evaluatedAt to event.evaluatedElapsedNanos
        is MarketDataEvent.Gap -> event.detectedAt to event.elapsedNanos
        is MarketDataEvent.QuoteReceived -> event.quote.let { quote ->
            val marketTime = quote.marketTime ?: return null
            val generatedAt = quote.generatedAt ?: return null
            if (marketTime > generatedAt || generatedAt > quote.receivedAt) return null
            quote.receivedAt to quote.receivedElapsedNanos
        }
    }

    private fun eventFingerprint(event: MarketDataEvent): String = when (event) {
        is MarketDataEvent.ConnectionChanged -> "connection|${event.state}|${event.source}|${event.pair.code}|${event.sessionId}|${event.at}|${event.elapsedNanos}"
        is MarketDataEvent.MarketStatusChanged -> "market|${event.status}|${event.source}|${event.pair.code}|${event.sessionId}|${event.at}|${event.elapsedNanos}"
        is MarketDataEvent.AvailabilityChanged -> "availability|${event.availability}|${event.source}|${event.pair.code}|${event.sessionId}|${event.evaluatedAt}|${event.evaluatedElapsedNanos}"
        is MarketDataEvent.Gap -> "gap|${event.reason}|${event.source}|${event.pair.code}|${event.sessionId}|${event.detectedAt}|${event.elapsedNanos}"
        is MarketDataEvent.QuoteReceived -> event.quote.let { quote ->
            "quote|${quote.source}|${quote.pair.code}|${quote.sessionId}|${quote.eventOrdinal}|${quote.sequence}|" +
                "${quote.marketTime}|${quote.generatedAt}|${quote.receivedAt}|${quote.receivedElapsedNanos}|" +
                "${SyntheticQuoteIdentity.decimal(quote.bid)}|${SyntheticQuoteIdentity.decimal(quote.ask)}|" +
                "${SyntheticQuoteIdentity.decimal(quote.priceIncrement)}|${quote.marketStatus}"
        }
    }

    private fun isLegalTransition(event: MarketDataEvent, feed: Feed): Boolean = when (event) {
        is MarketDataEvent.ConnectionChanged -> when (event.state) {
            ConnectionState.CONNECTING -> false
            ConnectionState.CONNECTED_NO_DATA -> feed.connection == ConnectionState.CONNECTING
            ConnectionState.CONNECTED -> feed.connection in setOf(ConnectionState.CONNECTING, ConnectionState.CONNECTED_NO_DATA, ConnectionState.CONNECTED)
            ConnectionState.DISCONNECTED -> feed.connection !in setOf(ConnectionState.STOPPED, ConnectionState.DISCONNECTED)
            ConnectionState.STOPPED -> feed.connection != ConnectionState.STOPPED
        }
        else -> feed.sessionId != null
    }

    private fun executionPrice(action: OrderAction, side: PositionSide, quote: MarketQuote): BigDecimal = when (side) {
        PositionSide.LONG -> if (action == OrderAction.OPEN) quote.ask else quote.bid
        PositionSide.SHORT -> if (action == OrderAction.OPEN) quote.bid else quote.ask
    }

    private fun executionPriceSide(action: OrderAction, side: PositionSide): ExecutionPriceSide = when (side) {
        PositionSide.LONG -> if (action == OrderAction.OPEN) ExecutionPriceSide.ASK else ExecutionPriceSide.BID
        PositionSide.SHORT -> if (action == OrderAction.OPEN) ExecutionPriceSide.BID else ExecutionPriceSide.ASK
    }

    private fun quoteIdentity(quote: MarketQuote): SyntheticQuoteIdentity {
        val synthetic = quote.source as? QuoteSource.Synthetic ?: error("non-synthetic quote crossed execution boundary")
        return SyntheticQuoteIdentity(
            scenarioId = synthetic.scenarioId,
            seed = synthetic.seed,
            pair = quote.pair,
            sessionId = quote.sessionId ?: error("quote session is unknown"),
            eventOrdinal = quote.eventOrdinal ?: error("quote ordinal is unknown"),
            marketTime = quote.marketTime ?: error("quote market time is unknown"),
            generatedAt = quote.generatedAt ?: error("quote generation time is unknown"),
            receivedAt = quote.receivedAt,
            receivedElapsedNanos = quote.receivedElapsedNanos,
            bid = quote.bid,
            ask = quote.ask,
            priceIncrement = quote.priceIncrement,
        )
    }

    private fun syntheticEventId(source: QuoteSource.Synthetic, pair: CurrencyPair, session: String, ordinal: Long) =
        "synthetic:${stable(source.scenarioId)}:${source.seed}:${stable(pair.code)}:${stable(session)}:$ordinal"

    private fun stable(value: String) = "${value.length}#$value"

    private fun sameOrder(left: VirtualOrder, right: VirtualOrder): Boolean =
        left.orderId == right.orderId && left.pair == right.pair && left.action == right.action &&
            left.side == right.side && left.quantity.compareTo(right.quantity) == 0

    private fun unrealizedForLot(lot: VirtualLot, markPrice: BigDecimal): BigDecimal =
        if (lot.side == PositionSide.LONG) markPrice.subtract(lot.entryPrice).multiply(lot.remainingQuantity)
        else lot.entryPrice.subtract(markPrice).multiply(lot.remainingQuantity)

    private data class EventIdentity(
        val source: QuoteSource,
        val pair: CurrencyPair,
        val sessionId: String,
        val ordinal: Long,
    )

    private class LedgerInvariantException(message: String) : IllegalStateException(message)
}
