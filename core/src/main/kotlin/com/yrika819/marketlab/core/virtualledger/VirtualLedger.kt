package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet

private fun accountCreatedInputId(accountId: String) = "account-created:${accountId.length}#$accountId"

private fun OrderStatus.isPendingForRecovery() = this in setOf(
    OrderStatus.ACCEPTED,
    OrderStatus.WORKING,
    OrderStatus.TRIGGERED,
)

private fun LedgerResult.immutableSnapshotValue(): LedgerResult = when (this) {
    is LedgerResult.Expired -> copy(orderIds = Collections.unmodifiableList(ArrayList(orderIds)))
    else -> this
}

private fun LedgerInputResult.immutableSnapshotValue(): LedgerInputResult = when (this) {
    is LedgerInputResult.MarketEventApplied -> copy(filledOrderIds = Collections.unmodifiableList(ArrayList(filledOrderIds)))
    is LedgerInputResult.CommandCommitted -> copy(result = result.immutableSnapshotValue())
    else -> this
}

private fun LedgerInputRecord.immutableSnapshotValue(): LedgerInputRecord = copy(result = result.immutableSnapshotValue())

/** Private, one-shot identity scope around the synchronous canonical committer invocation. */
private object CanonicalLedgerCommitSnapshotRegistry {
    private class CommitScope(val snapshot: LedgerSnapshot) {
        var consumed: Boolean = false
    }

    private val activeScope = ThreadLocal<CommitScope?>()

    fun <T> withinCommit(snapshot: LedgerSnapshot, block: () -> T): T {
        check(activeScope.get() == null) { "nested canonical snapshot commit is not supported" }
        activeScope.set(CommitScope(snapshot))
        return try {
            block()
        } finally {
            activeScope.remove()
        }
    }

    fun consume(snapshot: LedgerSnapshot): Boolean {
        val scope = activeScope.get() ?: return false
        if (scope.snapshot !== snapshot || scope.consumed) return false
        scope.consumed = true
        return true
    }
}

/** Read-only persistence gate. It can inspect authorization but cannot issue it. */
object LedgerSnapshotPolicyValidator {
    internal fun validateInput(input: LedgerInputRecord): String? {
        val marketEvent = when (val payload = input.payload) {
            is LedgerInputPayload.SyntheticMarketEvent -> payload.event
            is LedgerInputPayload.IntegrityFailure -> (payload.causeInput as? LedgerInputPayload.SyntheticMarketEvent)?.event
            else -> null
        }
        if (marketEvent != null && !LedgerMarketDataPolicy.evaluate(marketEvent, DataUse.PERSIST).permitted) {
            return "market input is not permitted for ledger persistence"
        }
        return null
    }

    fun validate(snapshot: LedgerSnapshot): String? {
        if (!CanonicalLedgerCommitSnapshotRegistry.consume(snapshot)) {
            return "snapshot is not an unused exact instance from the canonical VirtualLedger commit path"
        }
        if (snapshot.inputJournal.isEmpty()) return "snapshot has no unified input journal"
        for (input in snapshot.inputJournal) {
            validateInput(input)?.let { return it }
        }
        return null
    }
}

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
    private var snapshotCommitter: LedgerSnapshotCommitter? = null,
) {
    private data class Feed(
        val source: QuoteSource.Synthetic? = null,
        val sessionId: String? = null,
        val executionGeneration: Long = 0,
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
        val processedMarketEvents: Map<String, MarketDataEvent> = emptyMap(),
        val seenSessionIds: Set<String> = emptySet(),
        val nextAcceptanceOrdinal: Long = 1,
        val nextExecutionGeneration: Long = 1,
        val commandFingerprints: Map<String, String> = emptyMap(),
        val commandResults: Map<String, LedgerResult> = emptyMap(),
        val inputJournal: List<LedgerInputRecord> = emptyList(),
        val latestVirtualTime: Instant? = null,
        val latestEvaluatedAt: Instant? = null,
        val latestEvaluatedElapsedNanos: Long? = null,
        val halted: Boolean = false,
        val commitRevision: Long = 0,
    )

    private val quoteSequenceGuard = QuoteSequenceGuard()
    private val policyVersion = "virtual-ledger-v1"
    private val roundingRuleVersion = LEDGER_FINANCIAL_RULE_VERSION
    private val initialCash: BigDecimal
    private val accountConfiguration: LedgerAccountConfiguration
    private var state: State
    private var lastPersistenceFailure: LedgerCommitOutcome? = null

    init {
        require(accountId.isNotBlank())
        require(initialCashJpy.signum() >= 0)
        require(initialCashJpy.stripTrailingZeros().scale() <= 0) { "JPY balance must be a whole number" }
        initialCash = initialCashJpy.setScale(0, RoundingMode.UNNECESSARY)
        accountConfiguration = LedgerAccountConfiguration(
            accountId = accountId,
            initialCashJpy = initialCash,
            instrument = instrument,
            freshnessPolicy = LedgerFreshnessPolicy.from(freshnessPolicy),
            financialRuleVersion = roundingRuleVersion,
            ledgerPolicyVersion = policyVersion,
        )
        val createdRecord = LedgerInputRecord(
            sequence = 1,
            inputId = accountCreatedInputId(accountId),
            payload = LedgerInputPayload.AccountCreated(accountConfiguration),
            context = LedgerInputContext(),
            result = LedgerInputResult.AccountCreated,
        )
        state = State(initialCash, inputJournal = listOf(createdRecord))
        snapshotCommitter?.let { committer ->
            val initial = snapshotForCommit(state.copy(commitRevision = 1))
            val outcome = try {
                CanonicalLedgerCommitSnapshotRegistry.withinCommit(initial) {
                    committer.commit(expectedRevision = null, snapshot = initial)
                }
            } catch (failure: Exception) {
                LedgerCommitOutcome.OutcomeUnknown(failure.message ?: failure::class.java.simpleName)
            }
            when (outcome) {
                is LedgerCommitOutcome.Committed -> {
                    if (outcome.revision != 1L) {
                        throw LedgerAccountCreationException(LedgerCommitOutcome.OutcomeUnknown("create returned revision ${outcome.revision}, expected 1"))
                    }
                    state = state.copy(commitRevision = 1)
                }
                else -> throw LedgerAccountCreationException(outcome)
            }
        }
    }

    /**
     * Call once per source event with the consumer's captured wall and monotonic clocks. This
     * method serializes quote admission, order fills and ledger commits with acceptOrder().
     */
    @Synchronized
    fun onMarketEvent(
        event: MarketDataEvent,
        evaluatedAt: Instant,
        evaluatedElapsedNanos: Long,
        virtualAt: Instant,
    ): MarketEventResult {
        if (state.halted) return MarketEventResult.IntegrityFailure("ledger is halted")
        if (evaluatedElapsedNanos < 0) return MarketEventResult.Rejected("negative monotonic evaluation time")

        val identity = eventIdentity(event) ?: return MarketEventResult.Rejected("event has no supported identity")
        val (source, pair, sessionId, ordinal) = identity
        if (source !is QuoteSource.Synthetic) return MarketEventResult.Ignored("only synthetic market data is accepted")
        val persistenceDecision = LedgerMarketDataPolicy.evaluate(event, DataUse.PERSIST)
        if (!persistenceDecision.permitted) return MarketEventResult.Rejected("market event is not permitted for ledger persistence")
        if (pair != instrument.pair) return MarketEventResult.Ignored("event pair does not match the instrument")
        if (sessionId.isBlank() || ordinal < 0) return MarketEventResult.Rejected("invalid event session or ordinal")

        val oldFeed = state.feed
        val candidateQuote = (event as? MarketDataEvent.QuoteReceived)?.quote
        val mayReachExecution = candidateQuote != null && candidateQuote.marketStatus == MarketStatus.OPEN &&
            oldFeed.connection == ConnectionState.CONNECTED && !oldFeed.gapActive &&
            state.orders.values.any { it.status.isPending() && isAfterAcceptance(it, candidateQuote) }
        if (mayReachExecution && !LedgerMarketDataPolicy.evaluate(candidateQuote!!, DataUse.EXECUTION).permitted) {
            return MarketEventResult.Rejected("quote is not permitted for virtual execution")
        }
        if (mayReachExecution && state.orders.values.any {
                it.status.isPending() && it.order.action == OrderAction.CLOSE && isAfterAcceptance(it, candidateQuote!!)
            } && !LedgerMarketDataPolicy.evaluate(candidateQuote!!, DataUse.PROFIT_LOSS).permitted
        ) return MarketEventResult.Rejected("quote is not permitted for virtual profit/loss calculation")
        val sourceEventId = syntheticEventId(source, pair, sessionId, ordinal)
        val fingerprint = eventFingerprint(event)
        val priorFingerprint = state.marketEventFingerprints[sourceEventId]
        if (priorFingerprint != null) {
            if (priorFingerprint == fingerprint) return MarketEventResult.Ignored("duplicate market event replay")
            haltForConflict(
                sourceEventId,
                "market event key was replayed with different contents",
                LedgerInputPayload.SyntheticMarketEvent(event),
                LedgerInputContext(evaluatedAt, evaluatedElapsedNanos, virtualAt, sessionId, oldFeed.executionGeneration.takeIf { it > 0 }, currentEventCursor()),
            )
            return MarketEventResult.IntegrityFailure("market event key was replayed with different contents")
        }
        if (state.latestEvaluatedAt?.let { evaluatedAt < it } == true ||
            state.latestEvaluatedElapsedNanos?.let { evaluatedElapsedNanos < it } == true
        ) return MarketEventResult.Rejected("evaluation clock regressed")
        val eventClock = eventClock(event) ?: return MarketEventResult.Rejected("event clock is unknown")
        val (eventAt, eventElapsed) = eventClock
        if (eventAt > evaluatedAt || eventElapsed > evaluatedElapsedNanos) {
            return MarketEventResult.Rejected("event is in the future of its evaluation clock")
        }
        if (oldFeed.lastEventAt?.let { eventAt < it } == true ||
            oldFeed.lastEventElapsedNanos?.let { eventElapsed < it } == true
        ) return MarketEventResult.Rejected("market event clock regressed")
        if (state.latestEvaluatedAt?.let { eventAt < it } == true) {
            return MarketEventResult.Rejected("market event receive time precedes the latest observed evaluation")
        }
        if (state.latestVirtualTime?.let { virtualAt < it } == true) {
            return MarketEventResult.Rejected("simulation virtual time regressed")
        }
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
            // A session can also switch its source identity (for example, a fresh synthetic
            // replay seed after process recovery). Preserve the ledger's prior-feed gap even
            // when the sequence guard has no state under the new source key.
            if (oldFeed.sessionId != null) quoteSequenceGuard.markGap(source, pair, sessionId)
            nextFeed = Feed(
                source = source,
                sessionId = sessionId,
                executionGeneration = state.nextExecutionGeneration,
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

        val eventCursor = LedgerEventCursor(source, pair, sessionId, ordinal, nextFeed.executionGeneration)

        var nextOrders = state.orders
        var nextEntries = state.entries
        for (pending in state.orders.values.filter { it.status.isPending() && it.order.expiresAt?.let { expiry -> expiry <= virtualAt } == true }
            .sortedBy { it.acceptanceOrdinal }
        ) {
            val expiry = requireNotNull(pending.order.expiresAt)
            val expired = LedgerEntry.OrderExpired(
                eventId = "order:expired:${stable(pending.order.orderId)}:${stable(sourceEventId)}",
                orderId = pending.order.orderId,
                expiresAt = expiry,
                virtualAt = virtualAt,
                cursor = eventCursor,
                reason = "virtual expiry reached before this market event",
                sourceEventId = sourceEventId,
                commandId = null,
                balanceBefore = state.cash,
                balanceAfter = state.cash,
            )
            nextEntries = nextEntries + expired + transitionEntry(
                pending, OrderStatus.EXPIRED, "virtual expiry reached before this market event", sourceEventId, null, virtualAt, cursor = eventCursor,
            )
            nextOrders = nextOrders + (pending.order.orderId to pending.copy(status = OrderStatus.EXPIRED))
        }

        val interrupted = startsSession || event is MarketDataEvent.Gap ||
            event is MarketDataEvent.ConnectionChanged && event.state in setOf(ConnectionState.DISCONNECTED, ConnectionState.STOPPED) ||
            event is MarketDataEvent.MarketStatusChanged && event.status == MarketStatus.CLOSED
        if (interrupted) {
            val reason = when {
                startsSession -> "market session changed"
                event is MarketDataEvent.Gap -> "market data gap"
                event is MarketDataEvent.ConnectionChanged -> "market connection unavailable"
                else -> "market closed"
            }
            val active = nextOrders.values.filter { it.status.isPending() }
            for (order in active) {
                val entry = LedgerEntry.OrderCancelled(
                    eventId = "order:cancel:${stable(order.order.orderId)}:${stable(sourceEventId)}",
                    orderId = order.order.orderId,
                    reason = reason,
                    sourceEventId = sourceEventId,
                    commandId = null,
                    virtualAt = virtualAt,
                    cursor = eventCursor,
                    balanceBefore = state.cash,
                    balanceAfter = state.cash,
                )
                nextEntries = nextEntries + entry + transitionEntry(
                    order, OrderStatus.CANCELLED, reason, sourceEventId, null, virtualAt, cursor = eventCursor,
                )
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
                    .filter { it.status.isPending() }
                    .sortedBy { it.acceptanceOrdinal }
                    .filter { isAfterAcceptance(it, quote) }
                for (accepted in eligibleOrders) {
                    if (!LedgerMarketDataPolicy.evaluate(quote, DataUse.EXECUTION).permitted) {
                        return MarketEventResult.Rejected("quote is not permitted for virtual execution")
                    }
                    var current = nextOrders[accepted.order.orderId] ?: accepted
                    val order = current.order
                    val price = executionPrice(order.action, order.side, quote)
                    if (!triggerSatisfied(order, price)) continue
                    if (order.action == OrderAction.CLOSE &&
                        !LedgerMarketDataPolicy.evaluate(quote, DataUse.PROFIT_LOSS).permitted
                    ) return MarketEventResult.Rejected("quote is not permitted for virtual profit/loss calculation")
                    if (order.kind == VirtualOrderKind.STOP) {
                        val trigger = LedgerEntry.OrderTriggered(
                            eventId = "order:trigger:${stable(order.orderId)}:${stable(quoteIdentity(quote).eventId)}",
                            orderId = order.orderId,
                            triggerLevel = requireNotNull(order.triggerPrice),
                            observedTriggerPrice = price,
                            priceSide = executionPriceSide(order.action, order.side),
                            quote = quoteIdentity(quote),
                            virtualAt = virtualAt,
                            cursor = eventCursor,
                            balanceBefore = nextCash,
                            balanceAfter = nextCash,
                        )
                        nextEntries = nextEntries + trigger + transitionEntry(
                            current, OrderStatus.TRIGGERED, "stop threshold reached", sourceEventId, null, virtualAt, nextCash, eventCursor,
                        )
                        current = current.copy(status = OrderStatus.TRIGGERED)
                        nextOrders = nextOrders + (order.orderId to current)
                    }
                    val available = nextLots.filter { it.pair == order.pair && it.side == order.side }
                        .fold(BigDecimal.ZERO) { sum, lot -> sum.add(lot.remainingQuantity) }
                    if (order.action == OrderAction.CLOSE && order.quantity.compareTo(available) > 0) {
                        val rejection = LedgerEntry.OrderRejected(
                            eventId = "order:reject:${stable(order.orderId)}:${stable(quoteIdentity(quote).eventId)}",
                            orderId = order.orderId,
                            reason = "close quantity exceeds open virtual quantity",
                            sourceEventId = sourceEventId,
                            virtualAt = virtualAt,
                            cursor = eventCursor,
                            balanceBefore = nextCash,
                            balanceAfter = nextCash,
                        )
                        nextEntries = nextEntries + rejection + transitionEntry(
                            current, OrderStatus.REJECTED, "close quantity is unavailable at the candidate quote", sourceEventId, null, virtualAt, nextCash, eventCursor,
                        )
                        nextOrders = nextOrders + (order.orderId to current.copy(status = OrderStatus.REJECTED))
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
                        virtualAt = virtualAt,
                        cursor = eventCursor,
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
                            closeLots(nextLots, current, quote, fillId, nextCash, nextEntries)
                        } catch (failure: LedgerInvariantException) {
                            val eventId = "integrity-failure:${order.orderId}:${quoteIdentity(quote).eventId}"
                            val violation = LedgerEntry.OrderRejected(
                                eventId = eventId,
                                orderId = order.orderId,
                                reason = "INTEGRITY FAILURE: ${failure.message}",
                                balanceBefore = state.cash,
                                balanceAfter = state.cash,
                            )
                            commitState(state.copy(
                                entries = state.entries + violation,
                                halted = true,
                            ), LedgerInputRecord(
                                sequence = state.inputJournal.last().sequence + 1,
                                inputId = sourceEventId,
                                payload = LedgerInputPayload.SyntheticMarketEvent(event),
                                context = LedgerInputContext(evaluatedAt, evaluatedElapsedNanos, virtualAt, sessionId, eventCursor.executionGeneration, eventCursor),
                                result = LedgerInputResult.IntegrityHalted(failure.message ?: "ledger invariant failed"),
                            ))
                            return MarketEventResult.IntegrityFailure(failure.message ?: "ledger invariant failed")
                        }
                        nextLots = closeResult.lots
                        nextCash = closeResult.cash
                        nextEntries = closeResult.entries
                    }
                    nextEntries = nextEntries + transitionEntry(
                        current, OrderStatus.FILLED, "eligible synthetic quote filled the order", sourceEventId, null, virtualAt, nextCash, eventCursor,
                    )
                    nextOrders = nextOrders + (order.orderId to current.copy(status = OrderStatus.FILLED))
                    filledIds += order.orderId
                }
            }
        }

        val nextState = state.copy(
            cash = nextCash,
            lots = nextLots,
            orders = nextOrders,
            entries = nextEntries,
            feed = nextFeed,
            marketEventFingerprints = state.marketEventFingerprints + (sourceEventId to fingerprint),
            processedMarketEvents = state.processedMarketEvents + (sourceEventId to event),
            seenSessionIds = if (startsSession) state.seenSessionIds + sessionId else state.seenSessionIds,
            nextExecutionGeneration = if (startsSession) state.nextExecutionGeneration + 1 else state.nextExecutionGeneration,
            latestVirtualTime = virtualAt,
            latestEvaluatedAt = evaluatedAt,
            latestEvaluatedElapsedNanos = evaluatedElapsedNanos,
        )
        if (!commitState(nextState, LedgerInputRecord(
                sequence = state.inputJournal.last().sequence + 1,
                inputId = sourceEventId,
                payload = LedgerInputPayload.SyntheticMarketEvent(event),
                context = LedgerInputContext(evaluatedAt, evaluatedElapsedNanos, virtualAt, sessionId, eventCursor.executionGeneration, eventCursor),
                result = LedgerInputResult.MarketEventApplied(sourceEventId, filledIds.toList()),
            ))) return MarketEventResult.IntegrityFailure(commitFailureMessage())
        return MarketEventResult.Applied(sourceEventId, filledIds)
    }

    /** Re-evaluates the current ledger-owned feed snapshot at the supplied clocks. */
    @Synchronized
    fun acceptOrder(order: VirtualOrder, acceptedAt: Instant, acceptedElapsedNanos: Long, virtualAt: Instant): LedgerResult {
        if (state.halted) return LedgerResult.IntegrityFailure("ledger is halted")
        if (acceptedElapsedNanos < 0) return LedgerResult.Rejected("negative monotonic acceptance time", order.orderId)
        if (state.latestEvaluatedAt?.let { acceptedAt < it } == true ||
            state.latestEvaluatedElapsedNanos?.let { acceptedElapsedNanos < it } == true
        ) return LedgerResult.Rejected("order acceptance evaluation clock regressed", order.orderId)
        val previous = state.orders[order.orderId]
        if (previous != null) {
            if (sameOrder(previous.order, order)) {
                if (previous.acceptedCursor == currentEventCursor() && previous.acceptedVirtualAt == virtualAt) {
                    return LedgerResult.Accepted(previous, idempotentReplay = true)
                }
                return LedgerResult.Rejected("order ID replay belongs to a different session or virtual-time context", order.orderId)
            }
            val cursor = currentEventCursor()
            haltForConflict(
                "order:${order.orderId}",
                "same order ID was reused with different contents",
                LedgerInputPayload.OrderSubmitted(order),
                LedgerInputContext(acceptedAt, acceptedElapsedNanos, virtualAt, cursor?.sessionId, cursor?.executionGeneration, cursor),
            )
            return LedgerResult.IntegrityFailure("same order ID was reused with different contents")
        }
        if (order.pair != instrument.pair) return LedgerResult.Rejected("order pair does not match instrument", order.orderId)
        if (order.pair.quote != instrument.settlementCurrency) return LedgerResult.Rejected("non-JPY quote currency is unsupported", order.orderId)
        if (order.triggerPrice?.let { it.remainder(instrument.priceIncrement).signum() != 0 } == true) {
            return LedgerResult.Rejected("order trigger/limit price is not aligned to the instrument increment", order.orderId)
        }
        if (state.latestVirtualTime?.let { virtualAt < it } == true) {
            return LedgerResult.Rejected("order acceptance virtual time regressed", order.orderId)
        }
        if (order.expiresAt?.let { it <= virtualAt } == true) {
            return LedgerResult.Rejected("virtual expiry must be later than acceptance", order.orderId)
        }
        val feed = state.feed
        val source = feed.source ?: return LedgerResult.Rejected("synthetic market session has not started", order.orderId)
        val sessionId = feed.sessionId ?: return LedgerResult.Rejected("synthetic market session is unknown", order.orderId)
        val cursor = feed.lastEventOrdinal ?: return LedgerResult.Rejected("market event cursor is unknown", order.orderId)
        if (feed.lastEventAt?.let { acceptedAt < it } == true ||
            feed.lastEventElapsedNanos?.let { acceptedElapsedNanos < it } == true
        ) return LedgerResult.Rejected("order acceptance clock precedes the latest market event", order.orderId)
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
        if (!LedgerMarketDataPolicy.evaluate(quote, DataUse.PERSIST).permitted) {
            return LedgerResult.Rejected("current quote is not permitted for ledger persistence", order.orderId)
        }
        if (order.action == OrderAction.CLOSE) {
            val openQuantity = state.lots.filter { it.pair == order.pair && it.side == order.side }
                .fold(BigDecimal.ZERO) { sum, lot -> sum.add(lot.remainingQuantity) }
            if (order.quantity.compareTo(openQuantity) > 0) {
                return LedgerResult.Rejected("close quantity exceeds open virtual quantity", order.orderId)
            }
        }
        val ledgerCursor = LedgerEventCursor(source, instrument.pair, sessionId, cursor, feed.executionGeneration)
        val acceptanceEventId = "order:accepted:${stable(order.orderId)}"
        val expirations = expireDue(state.orders, state.entries, virtualAt, ledgerCursor, acceptanceEventId, commandId = null)
        val accepted = AcceptedOrder(
            order = order.copy(quantity = order.quantity.setScale(0, RoundingMode.UNNECESSARY)),
            acceptedAt = acceptedAt,
            acceptedElapsedNanos = acceptedElapsedNanos,
            acceptedCursor = ledgerCursor,
            acceptedVirtualAt = virtualAt,
            acceptanceOrdinal = state.nextAcceptanceOrdinal,
            kind = order.kind,
            triggerPrice = order.triggerPrice,
            expiresAt = order.expiresAt,
            sessionId = sessionId,
            source = source,
            status = if (order.kind == VirtualOrderKind.MARKET) OrderStatus.ACCEPTED else OrderStatus.WORKING,
        )
        val entry = LedgerEntry.OrderAccepted(
            eventId = acceptanceEventId,
            orderId = order.orderId,
            action = order.action,
            side = order.side,
            pair = order.pair,
            quantity = accepted.order.quantity,
            acceptedAt = acceptedAt,
            acceptedElapsedNanos = acceptedElapsedNanos,
            acceptedCursor = ledgerCursor,
            acceptedVirtualAt = virtualAt,
            acceptanceOrdinal = accepted.acceptanceOrdinal,
            kind = order.kind,
            triggerPrice = order.triggerPrice,
            expiresAt = order.expiresAt,
            sessionId = sessionId,
            source = source,
            policyVersion = policyVersion,
            balanceBefore = state.cash,
            balanceAfter = state.cash,
        )
        val nextState = state.copy(
            orders = expirations.first + (order.orderId to accepted),
            entries = expirations.second + entry + if (accepted.status == OrderStatus.WORKING) listOf(
                transitionEntry(accepted.copy(status = OrderStatus.ACCEPTED), OrderStatus.WORKING, "limit/stop order entered working state", null, null, virtualAt, cursor = ledgerCursor),
            ) else emptyList(),
            nextAcceptanceOrdinal = state.nextAcceptanceOrdinal + 1,
            latestVirtualTime = virtualAt,
            latestEvaluatedAt = acceptedAt,
            latestEvaluatedElapsedNanos = acceptedElapsedNanos,
        )
        if (!commitState(nextState, LedgerInputRecord(
                sequence = state.inputJournal.last().sequence + 1,
                inputId = "order-submit:${stable(order.orderId)}",
                payload = LedgerInputPayload.OrderSubmitted(order),
                context = LedgerInputContext(acceptedAt, acceptedElapsedNanos, virtualAt, sessionId, ledgerCursor.executionGeneration, ledgerCursor),
                result = LedgerInputResult.CommandCommitted(LedgerResult.Accepted(accepted)),
            ))) return LedgerResult.IntegrityFailure(commitFailureMessage())
        return LedgerResult.Accepted(accepted)
    }

    /**
     * Deterministic virtual cancellation. eventCursor must still identify the latest processed
     * source event, so whichever synchronized command/event runs first determines the race.
     */
    @Synchronized
    fun cancelOrder(orderId: String, commandId: String, virtualAt: Instant, eventCursor: LedgerEventCursor, recoveryId: String? = null): LedgerResult {
        if (state.halted) return LedgerResult.IntegrityFailure("ledger is halted")
        if (commandId.isBlank() || orderId.isBlank()) return LedgerResult.Rejected("invalid cancellation command")
        val fingerprint = "cancel|${stable(orderId)}|$virtualAt|${eventCursor.fingerprint()}"
        state.commandFingerprints[commandId]?.let { prior ->
            if (prior != fingerprint) {
                haltForConflict(
                    "command:$commandId", "command ID was reused with different contents",
                    LedgerInputPayload.OrderCancellationRequested(orderId, commandId),
                    LedgerInputContext(virtualAt = virtualAt, sessionId = eventCursor.sessionId, executionGeneration = eventCursor.executionGeneration, eventCursor = eventCursor),
                )
                return LedgerResult.IntegrityFailure("command ID was reused with different contents")
            }
            return state.commandResults.getValue(commandId).asIdempotentReplay()
        }
        if (eventCursor != currentEventCursor()) return LedgerResult.Rejected("cancellation event cursor is stale or belongs to another session")
        if (state.latestVirtualTime?.let { virtualAt < it } == true) return LedgerResult.Rejected("cancellation virtual time regressed")

        val expired = expireDue(state.orders, state.entries, virtualAt, eventCursor, null, commandId)
        val target = expired.first[orderId] ?: return LedgerResult.Rejected("order does not exist", orderId)
        var orders = expired.first
        var entries = expired.second
        val result: LedgerResult
        if (target.status == OrderStatus.EXPIRED) {
            result = LedgerResult.Expired(listOf(orderId))
        } else if (!target.status.isPending()) {
            return LedgerResult.Rejected("order is already ${target.status}", orderId)
        } else {
            entries = entries + LedgerEntry.OrderCancelled(
                eventId = "order:cancel:${stable(orderId)}:${stable(commandId)}",
                orderId = orderId,
                reason = if (recoveryId == null) "cancelled by virtual command" else "cancelled during process recovery",
                sourceEventId = null,
                commandId = commandId,
                virtualAt = virtualAt,
            cursor = eventCursor,
                balanceBefore = state.cash,
                balanceAfter = state.cash,
            ) + transitionEntry(target, OrderStatus.CANCELLED, if (recoveryId == null) "cancelled by virtual command" else "cancelled during process recovery", null, commandId, virtualAt, cursor = eventCursor)
            orders = orders + (orderId to target.copy(status = OrderStatus.CANCELLED))
            result = LedgerResult.Cancelled(orderId)
        }
        val nextState = state.copy(
            orders = orders,
            entries = entries,
            commandFingerprints = state.commandFingerprints + (commandId to fingerprint),
            commandResults = state.commandResults + (commandId to result),
            latestVirtualTime = virtualAt,
        )
        if (!commitState(nextState, LedgerInputRecord(
                sequence = state.inputJournal.last().sequence + 1,
                inputId = "cancel:${stable(commandId)}",
                payload = if (recoveryId == null) {
                    LedgerInputPayload.OrderCancellationRequested(orderId, commandId)
                } else {
                    LedgerInputPayload.RecoveryCancellation(recoveryId, orderId, commandId)
                },
                context = LedgerInputContext(virtualAt = virtualAt, sessionId = eventCursor.sessionId, executionGeneration = eventCursor.executionGeneration, eventCursor = eventCursor),
                result = LedgerInputResult.CommandCommitted(result),
            ))) return LedgerResult.IntegrityFailure(commitFailureMessage())
        return result
    }

    /** Advance only simulated time; pending orders expire in acceptance order. */
    @Synchronized
    fun advanceVirtualTime(commandId: String, virtualAt: Instant, eventCursor: LedgerEventCursor): LedgerResult {
        if (state.halted) return LedgerResult.IntegrityFailure("ledger is halted")
        if (commandId.isBlank()) return LedgerResult.Rejected("invalid virtual-time command")
        val fingerprint = "advance-time|$virtualAt|${eventCursor.fingerprint()}"
        state.commandFingerprints[commandId]?.let { prior ->
            if (prior != fingerprint) {
                haltForConflict(
                    "command:$commandId", "command ID was reused with different contents",
                    LedgerInputPayload.VirtualTimeAdvanced(commandId),
                    LedgerInputContext(virtualAt = virtualAt, sessionId = eventCursor.sessionId, executionGeneration = eventCursor.executionGeneration, eventCursor = eventCursor),
                )
                return LedgerResult.IntegrityFailure("command ID was reused with different contents")
            }
            return state.commandResults.getValue(commandId).asIdempotentReplay()
        }
        if (eventCursor != currentEventCursor()) return LedgerResult.Rejected("virtual-time event cursor is stale or belongs to another session")
        if (state.latestVirtualTime?.let { virtualAt < it } == true) return LedgerResult.Rejected("virtual time regressed")

        val advance = LedgerEntry.VirtualTimeAdvanced(
            eventId = "time:${stable(commandId)}",
            commandId = commandId,
            virtualAt = virtualAt,
            cursor = eventCursor,
            balanceBefore = state.cash,
            balanceAfter = state.cash,
        )
        val expired = expireDue(state.orders, state.entries + advance, virtualAt, eventCursor, null, commandId)
        val expiredIds = state.orders.values.filter { it.status.isPending() && it.order.expiresAt?.let { at -> at <= virtualAt } == true }
            .sortedBy { it.acceptanceOrdinal }.map { it.order.orderId }
        val result = LedgerResult.Expired(expiredIds)
        val nextState = state.copy(
            orders = expired.first,
            entries = expired.second,
            commandFingerprints = state.commandFingerprints + (commandId to fingerprint),
            commandResults = state.commandResults + (commandId to result),
            latestVirtualTime = virtualAt,
        )
        if (!commitState(nextState, LedgerInputRecord(
                sequence = state.inputJournal.last().sequence + 1,
                inputId = "virtual-time:${stable(commandId)}",
                payload = LedgerInputPayload.VirtualTimeAdvanced(commandId),
                context = LedgerInputContext(virtualAt = virtualAt, sessionId = eventCursor.sessionId, executionGeneration = eventCursor.executionGeneration, eventCursor = eventCursor),
                result = LedgerInputResult.CommandCommitted(result),
            ))) return LedgerResult.IntegrityFailure(commitFailureMessage())
        return result
    }

    @Synchronized
    fun snapshot(): LedgerSnapshot = snapshotOf(state)

    private fun snapshotOf(candidate: State): LedgerSnapshot = LedgerSnapshot(
        accountId = accountId,
        initialCashJpy = initialCash,
        accountConfiguration = accountConfiguration,
        cashBalanceJpy = candidate.cash,
        lots = Collections.unmodifiableList(ArrayList(candidate.lots)),
        orders = Collections.unmodifiableList(ArrayList(candidate.orders.values)),
        entries = Collections.unmodifiableList(ArrayList(candidate.entries)),
        halted = candidate.halted,
        lastEventCursor = currentCursor(candidate.feed),
        lastEventAt = candidate.feed.lastEventAt,
        latestVirtualTime = candidate.latestVirtualTime,
        nextAcceptanceOrdinal = candidate.nextAcceptanceOrdinal,
        nextExecutionGeneration = candidate.nextExecutionGeneration,
        seenSessionIds = Collections.unmodifiableSet(LinkedHashSet(candidate.seenSessionIds)),
        processedEventFingerprints = Collections.unmodifiableMap(LinkedHashMap(candidate.marketEventFingerprints)),
        processedMarketEvents = Collections.unmodifiableMap(LinkedHashMap(candidate.processedMarketEvents)),
        commandFingerprints = Collections.unmodifiableMap(LinkedHashMap(candidate.commandFingerprints)),
        commandResults = Collections.unmodifiableMap(
            LinkedHashMap(candidate.commandResults.mapValues { (_, result) -> result.immutableSnapshotValue() }),
        ),
        inputJournal = Collections.unmodifiableList(ArrayList(candidate.inputJournal.map { it.immutableSnapshotValue() })),
        commitRevision = candidate.commitRevision,
    )

    /** The only snapshot authorization route; called only immediately before committer invocation. */
    private fun snapshotForCommit(candidate: State): LedgerSnapshot = snapshotOf(candidate)

    /** A command must echo this complete cursor; ordinals alone are unsafe across reconnects. */
    @Synchronized
    fun currentEventCursor(): LedgerEventCursor? = currentCursor(state.feed)

    private fun currentCursor(feed: Feed): LedgerEventCursor? {
        val source = feed.source ?: return null
        val sessionId = feed.sessionId ?: return null
        val ordinal = feed.lastEventOrdinal ?: return null
        if (feed.executionGeneration <= 0) return null
        return LedgerEventCursor(source, instrument.pair, sessionId, ordinal, feed.executionGeneration)
    }

    private fun commitState(candidate: State, input: LedgerInputRecord): Boolean {
        val policyError = LedgerSnapshotPolicyValidator.validateInput(input)
        if (policyError != null) {
            lastPersistenceFailure = LedgerCommitOutcome.NotCommitted(policyError)
            return false
        }
        val expectedRevision = state.commitRevision
        val nextRevision = try {
            Math.addExact(expectedRevision, 1L)
        } catch (_: ArithmeticException) {
            lastPersistenceFailure = LedgerCommitOutcome.NotCommitted("account revision is exhausted")
            state = state.copy(halted = true)
            return false
        }
        val expectedInputSequence = (state.inputJournal.lastOrNull()?.sequence ?: 0L) + 1L
        if (input.sequence != expectedInputSequence) {
            lastPersistenceFailure = LedgerCommitOutcome.NotCommitted("input sequence ${input.sequence} does not match expected $expectedInputSequence")
            state = state.copy(halted = true)
            return false
        }
        val withInput = candidate.copy(inputJournal = state.inputJournal + input)
        if (snapshotCommitter == null) {
            state = withInput.copy(commitRevision = nextRevision)
            return true
        }
        val outcome = try {
            val snapshot = snapshotForCommit(withInput.copy(commitRevision = nextRevision))
            snapshotCommitter?.let { committer ->
                CanonicalLedgerCommitSnapshotRegistry.withinCommit(snapshot) {
                    committer.commit(expectedRevision, snapshot)
                }
            }
                ?: LedgerCommitOutcome.OutcomeUnknown("snapshot committer disappeared")
        } catch (failure: Exception) {
            LedgerCommitOutcome.OutcomeUnknown(failure.message ?: failure::class.java.simpleName)
        }
        if (outcome is LedgerCommitOutcome.Committed && outcome.revision == nextRevision) {
            state = withInput.copy(commitRevision = outcome.revision)
            lastPersistenceFailure = null
            return true
        }
        lastPersistenceFailure = when {
            outcome is LedgerCommitOutcome.Committed -> LedgerCommitOutcome.OutcomeUnknown(
                "committer acknowledged revision ${outcome.revision}, expected $nextRevision",
            )
            else -> outcome
        }
        // A sequence guard can already have observed the input. Never continue from a divergent writer.
        state = state.copy(halted = true)
        return false
    }

    @Synchronized
    fun persistenceCommitFailure(): LedgerCommitOutcome? = lastPersistenceFailure

    private fun applyRecoveryStarted(recoveryId: String, context: LedgerInputContext) {
        require(recoveryId.isNotBlank())
        require(context.eventCursor == currentEventCursor()) { "recovery input cursor does not match replayed cursor" }
        val oldFeed = state.feed
        val nextFeed = oldFeed.copy(
            connection = ConnectionState.STOPPED,
            marketStatus = MarketStatus.UNKNOWN,
            gapActive = true,
            reportedUnavailable = true,
            latestQuote = null,
            lastEventElapsedNanos = null,
        )
        val generationAfterRestart = if (oldFeed.executionGeneration > 0) oldFeed.executionGeneration + 1 else state.nextExecutionGeneration
        val nextState = state.copy(
            feed = nextFeed,
            seenSessionIds = state.seenSessionIds + listOfNotNull(oldFeed.sessionId),
            nextExecutionGeneration = maxOf(state.nextExecutionGeneration, generationAfterRestart),
            latestEvaluatedElapsedNanos = null,
        )
        commitState(nextState, LedgerInputRecord(
            sequence = state.inputJournal.last().sequence + 1,
            inputId = "recovery-start:${stable(recoveryId)}",
            payload = LedgerInputPayload.RecoveryStarted(recoveryId),
            context = context,
            result = LedgerInputResult.RecoveryTransitionCommitted(recoveryId),
        ))
    }

    private fun applyRecoveryCompleted(recoveryId: String, context: LedgerInputContext) {
        require(recoveryId.isNotBlank())
        require(state.orders.values.none { it.status.isPendingForRecovery() }) {
            "recovery cannot complete while old-session orders remain pending"
        }
        commitState(state, LedgerInputRecord(
            sequence = state.inputJournal.last().sequence + 1,
            inputId = "recovery-complete:${stable(recoveryId)}",
            payload = LedgerInputPayload.RecoveryCompleted(recoveryId),
            context = context,
            result = LedgerInputResult.RecoveryTransitionCommitted(recoveryId),
        ))
    }

    private fun activeRecoveryId(inputs: List<LedgerInputRecord>): String? {
        var active: String? = null
        for (input in inputs) {
            when (val payload = input.payload) {
                is LedgerInputPayload.RecoveryStarted -> active = payload.recoveryId
                is LedgerInputPayload.RecoveryCompleted -> if (active == payload.recoveryId) active = null
                else -> Unit
            }
        }
        return active
    }

    private fun beginOrResumeRecovery(): String {
        val active = activeRecoveryId(state.inputJournal)
        if (active != null) return active
        val cursor = currentEventCursor()
        val recoveryId = "recovery:${stable(accountId)}:${state.inputJournal.last().sequence + 1}"
        val context = LedgerInputContext(
            virtualAt = state.latestVirtualTime,
            sessionId = cursor?.sessionId,
            executionGeneration = cursor?.executionGeneration,
            eventCursor = cursor,
        )
        applyRecoveryStarted(recoveryId, context)
        return recoveryId
    }

    private fun finishRecovery(recoveryId: String) {
        val cursor = currentEventCursor()
        applyRecoveryCompleted(
            recoveryId,
            LedgerInputContext(
                virtualAt = state.latestVirtualTime,
                sessionId = cursor?.sessionId,
                executionGeneration = cursor?.executionGeneration,
                eventCursor = cursor,
            ),
        )
    }

    private fun commitFailureMessage(): String = when (val failure = lastPersistenceFailure) {
        is LedgerCommitOutcome.NotCommitted -> "durable commit did not commit: ${failure.reason}; ledger halted"
        is LedgerCommitOutcome.Conflict -> "durable commit revision conflict: expected ${failure.expectedRevision}, actual ${failure.actualRevision}; ledger halted"
        is LedgerCommitOutcome.OutcomeUnknown -> "durable commit outcome is unknown: ${failure.reason}; reload and audit before retry"
        is LedgerCommitOutcome.CorruptAccount -> "persisted account data is corrupt: ${failure.reason}; refusing to initialize"
        is LedgerCommitOutcome.Committed, null -> "durable ledger commit failed; ledger halted"
    }

    /** Restore only a journal-audited checkpoint. The feed is always stopped and has no mark. */
    companion object {
        /** Replays every committed input from AccountCreated; stored projections are comparison targets only. */
        fun replay(snapshot: LedgerSnapshot): LedgerReplayResult = try {
            val rebuilt = replayToLedger(snapshot).snapshot()
            val audit = LedgerAuditor.reconstruct(
                rebuilt.initialCashJpy,
                rebuilt.entries,
                rebuilt.cashBalanceJpy,
                rebuilt.lots,
                rebuilt.orders.associateBy { it.order.orderId },
            )
            val errors = buildList {
                if (!audit.valid) addAll(audit.errors.map { "independent ledger audit: $it" })
                if (rebuilt != snapshot) add("deterministic input replay does not match the persisted checkpoint")
            }
            LedgerReplayResult(errors.isEmpty(), errors, rebuilt, audit)
        } catch (failure: Exception) {
            LedgerReplayResult(false, listOf(failure.message ?: failure::class.java.simpleName), null, null)
        }

        private fun replayToLedger(snapshot: LedgerSnapshot): VirtualLedger {
            val configuration = snapshot.accountConfiguration
            require(configuration.accountId == snapshot.accountId)
            require(configuration.initialCashJpy.compareTo(snapshot.initialCashJpy) == 0)
            require(configuration.financialRuleVersion == LEDGER_FINANCIAL_RULE_VERSION)
            require(configuration.ledgerPolicyVersion == LEDGER_POLICY_VERSION)
            require(configuration.inputLogVersion == LEDGER_INPUT_LOG_VERSION)
            require(snapshot.inputJournal.isNotEmpty()) { "account has no committed input journal" }
            require(snapshot.inputJournal.first().payload == LedgerInputPayload.AccountCreated(configuration)) {
                "input journal does not start with the immutable account-created record"
            }
            require(snapshot.inputJournal.first().inputId == accountCreatedInputId(snapshot.accountId))
            require(snapshot.inputJournal.map { it.inputId }.distinct().size == snapshot.inputJournal.size) {
                "input journal contains duplicate input IDs"
            }
            snapshot.inputJournal.forEachIndexed { index, record ->
                require(record.sequence == index + 1L) { "input sequence gap or reordering at ${index + 1}" }
                require(record.commitState == LedgerInputCommitState.COMMITTED) { "input sequence contains an uncommitted record" }
                require(record.policyVersion == configuration.ledgerPolicyVersion)
                require(record.logFormatVersion == configuration.inputLogVersion)
            }
            val baseRevision = snapshot.commitRevision - (snapshot.inputJournal.last().sequence - 1L)
            require(baseRevision in 0L..1L) { "commit revision count does not match committed input count" }

            val ledger = VirtualLedger(
                accountId = configuration.accountId,
                instrument = configuration.instrument,
                initialCashJpy = configuration.initialCashJpy,
                freshnessPolicy = configuration.freshnessPolicy.toFreshnessPolicy(),
            )
            require(ledger.state.inputJournal.single() == snapshot.inputJournal.first()) {
                "account-created input is not canonical"
            }
            ledger.state = ledger.state.copy(commitRevision = baseRevision)

            for (expected in snapshot.inputJournal.drop(1)) {
                val before = ledger.state.inputJournal.size
                when (val payload = expected.payload) {
                    is LedgerInputPayload.AccountCreated -> error("account-created record is only valid as input sequence 1")
                    is LedgerInputPayload.SyntheticMarketEvent -> {
                        val context = expected.context
                        val evaluatedAt = requireNotNull(context.evaluatedAt) { "market input lacks evaluation time" }
                        val elapsed = requireNotNull(context.evaluatedElapsedNanos) { "market input lacks monotonic evaluation time" }
                        val virtualAt = requireNotNull(context.virtualAt) { "market input lacks virtual time" }
                        val actualResult = ledger.onMarketEvent(payload.event, evaluatedAt, elapsed, virtualAt)
                        val expectedResult = when (actualResult) {
                            is MarketEventResult.Applied -> LedgerInputResult.MarketEventApplied(actualResult.eventId, actualResult.filledOrderIds)
                            is MarketEventResult.IntegrityFailure -> LedgerInputResult.IntegrityHalted(actualResult.reason)
                            else -> error("committed market input replay returned $actualResult")
                        }
                        require(expectedResult == expected.result) { "market input result changed at sequence ${expected.sequence}" }
                    }
                    is LedgerInputPayload.OrderSubmitted -> {
                        val context = expected.context
                        val actual = ledger.acceptOrder(
                            payload.order,
                            requireNotNull(context.evaluatedAt) { "order input lacks evaluation time" },
                            requireNotNull(context.evaluatedElapsedNanos) { "order input lacks monotonic time" },
                            requireNotNull(context.virtualAt) { "order input lacks virtual time" },
                        )
                        require(LedgerInputResult.CommandCommitted(actual) == expected.result) {
                            "order acceptance result changed at sequence ${expected.sequence}"
                        }
                    }
                    is LedgerInputPayload.OrderCancellationRequested -> {
                        val context = expected.context
                        val actual = ledger.cancelOrder(
                            payload.orderId,
                            payload.commandId,
                            requireNotNull(context.virtualAt) { "cancellation input lacks virtual time" },
                            requireNotNull(context.eventCursor) { "cancellation input lacks event cursor" },
                        )
                        require(LedgerInputResult.CommandCommitted(actual) == expected.result) {
                            "cancellation result changed at sequence ${expected.sequence}"
                        }
                    }
                    is LedgerInputPayload.VirtualTimeAdvanced -> {
                        val context = expected.context
                        val actual = ledger.advanceVirtualTime(
                            payload.commandId,
                            requireNotNull(context.virtualAt) { "virtual-time input lacks virtual time" },
                            requireNotNull(context.eventCursor) { "virtual-time input lacks event cursor" },
                        )
                        require(LedgerInputResult.CommandCommitted(actual) == expected.result) {
                            "virtual-time result changed at sequence ${expected.sequence}"
                        }
                    }
                    is LedgerInputPayload.RecoveryStarted -> {
                        ledger.applyRecoveryStarted(payload.recoveryId, expected.context)
                        require(LedgerInputResult.RecoveryTransitionCommitted(payload.recoveryId) == expected.result)
                    }
                    is LedgerInputPayload.RecoveryCancellation -> {
                        val context = expected.context
                        val actual = ledger.cancelOrder(
                            payload.orderId,
                            payload.commandId,
                            requireNotNull(context.virtualAt),
                            requireNotNull(context.eventCursor),
                            recoveryId = payload.recoveryId,
                        )
                        require(LedgerInputResult.CommandCommitted(actual) == expected.result)
                    }
                    is LedgerInputPayload.RecoveryCompleted -> {
                        ledger.applyRecoveryCompleted(payload.recoveryId, expected.context)
                        require(LedgerInputResult.RecoveryTransitionCommitted(payload.recoveryId) == expected.result)
                    }
                    is LedgerInputPayload.IntegrityFailure -> {
                        if (payload.key == "ledger-audit") {
                            val audit = ledger.audit()
                            require(!audit.valid && audit.errors.joinToString("; ") == payload.reason) {
                                "integrity audit input no longer reproduces its failure"
                            }
                        } else {
                            ledger.haltForConflict(payload.key, payload.reason, payload.causeInput, expected.context)
                        }
                        require(LedgerInputResult.IntegrityHalted(payload.reason) == expected.result)
                    }
                }
                require(ledger.state.inputJournal.size == before + 1) {
                    "input at sequence ${expected.sequence} did not produce exactly one committed state transition"
                }
                require(ledger.state.inputJournal.last() == expected) {
                    "input record changed during replay at sequence ${expected.sequence}"
                }
            }
            val rebuilt = ledger.snapshot()
            require(rebuilt == snapshot) { "replayed ledger projection differs from saved checkpoint" }
            val audit = LedgerAuditor.reconstruct(
                rebuilt.initialCashJpy, rebuilt.entries, rebuilt.cashBalanceJpy, rebuilt.lots,
                rebuilt.orders.associateBy { it.order.orderId },
            )
            require(audit.valid) { "replayed ledger fails independent audit: ${audit.errors.joinToString()}" }
            return ledger
        }

        fun restore(
            snapshot: LedgerSnapshot,
            committer: LedgerSnapshotCommitter,
        ): VirtualLedger {
            val configuration = snapshot.accountConfiguration
            return restore(
                snapshot,
                configuration.instrument,
                configuration.freshnessPolicy.toFreshnessPolicy(),
                committer,
            )
        }

        fun restore(
            snapshot: LedgerSnapshot,
            instrument: VirtualInstrument,
            freshnessPolicy: FreshnessPolicy = FreshnessPolicy(),
            committer: LedgerSnapshotCommitter,
        ): VirtualLedger {
            require(snapshot.accountConfiguration.accountId == snapshot.accountId)
            require(snapshot.accountConfiguration.instrument == instrument &&
                snapshot.accountConfiguration.freshnessPolicy == LedgerFreshnessPolicy.from(freshnessPolicy)
            ) {
                "supplied account settings disagree with immutable persisted account configuration"
            }
            val ledger = replayToLedger(snapshot)
            ledger.snapshotCommitter = committer
            if (ledger.state.halted) return ledger

            val recoveryId = ledger.beginOrResumeRecovery()
            // A failed/ambiguous durable RecoveryStarted commit halts the local instance. Do not
            // attempt any cancellation or recovery-complete write against an uncertain revision.
            if (ledger.state.halted) return ledger
            for (order in ledger.state.orders.values.filter { it.status.isPendingForRecovery() }.sortedBy { it.acceptanceOrdinal }) {
                val recoveryCursor = ledger.currentEventCursor() ?: order.acceptedCursor
                val recoveryTime = ledger.state.latestVirtualTime ?: order.acceptedVirtualAt
                val orderId = order.order.orderId
                val commandId = "recovery-cancel:${order.acceptedCursor.executionGeneration}:${orderId.length}#$orderId"
                val result = ledger.cancelOrder(order.order.orderId, commandId, recoveryTime, recoveryCursor, recoveryId)
                if (result is LedgerResult.IntegrityFailure) return ledger
                if (result is LedgerResult.Rejected) {
                    ledger.haltForConflict(
                        "recovery:${order.order.orderId}", "recovery cancellation was rejected",
                        LedgerInputPayload.RecoveryCancellation(recoveryId, orderId, commandId),
                        LedgerInputContext(virtualAt = recoveryTime, sessionId = recoveryCursor.sessionId, executionGeneration = recoveryCursor.executionGeneration, eventCursor = recoveryCursor),
                    )
                    return ledger
                }
            }
            ledger.finishRecovery(recoveryId)
            return ledger
        }
    }

    /** Reconstructs account and position state solely from the immutable event stream. */
    @Synchronized
    fun audit(): LedgerAuditResult {
        val result = LedgerAuditor.reconstruct(initialCash, state.entries, state.cash, state.lots, state.orders)
        if (!result.valid && !state.halted) {
            val reason = result.errors.joinToString("; ")
            commitState(
                state.copy(halted = true),
                LedgerInputRecord(
                    sequence = state.inputJournal.last().sequence + 1,
                    inputId = "integrity:audit:${state.commitRevision + 1}",
                    payload = LedgerInputPayload.IntegrityFailure("ledger-audit", reason),
                    context = LedgerInputContext(),
                    result = LedgerInputResult.IntegrityHalted(reason),
                ),
            )
        }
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
        if (!LedgerMarketDataPolicy.evaluate(quote, DataUse.PROFIT_LOSS).permitted) {
            return AccountValuation.Unavailable(initialCash, state.cash, realized, "current quote is not permitted for profit/loss calculation")
        }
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
        if (!LedgerMarketDataPolicy.evaluate(quote, DataUse.PROFIT_LOSS).permitted) {
            return UnrealizedValuation.Unavailable("current quote is not permitted for profit/loss calculation")
        }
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

    private fun expireDue(
        orders: Map<String, AcceptedOrder>,
        entries: List<LedgerEntry>,
        virtualAt: Instant,
        eventCursor: LedgerEventCursor,
        sourceEventId: String?,
        commandId: String?,
    ): Pair<Map<String, AcceptedOrder>, List<LedgerEntry>> {
        var nextOrders = orders
        var nextEntries = entries
        for (pending in orders.values.filter { it.status.isPending() && it.order.expiresAt?.let { at -> at <= virtualAt } == true }
            .sortedBy { it.acceptanceOrdinal }
        ) {
            val expiry = requireNotNull(pending.order.expiresAt)
            val key = sourceEventId ?: commandId ?: "time:$eventCursor"
            nextEntries = nextEntries + LedgerEntry.OrderExpired(
                eventId = "order:expired:${stable(pending.order.orderId)}:${stable(key)}",
                orderId = pending.order.orderId,
                expiresAt = expiry,
                virtualAt = virtualAt,
                cursor = eventCursor,
                reason = "virtual expiry reached before later order processing",
                sourceEventId = sourceEventId,
                commandId = commandId,
                balanceBefore = state.cash,
                balanceAfter = state.cash,
            ) + transitionEntry(pending, OrderStatus.EXPIRED, "virtual expiry reached", sourceEventId, commandId, virtualAt, cursor = eventCursor)
            nextOrders = nextOrders + (pending.order.orderId to pending.copy(status = OrderStatus.EXPIRED))
        }
        return nextOrders to nextEntries
    }

    private fun transitionEntry(
        order: AcceptedOrder,
        to: OrderStatus,
        reason: String,
        sourceEventId: String?,
        commandId: String?,
        virtualAt: Instant?,
        balance: BigDecimal = state.cash,
        cursor: LedgerEventCursor? = null,
    ) = LedgerEntry.OrderStateTransition(
        eventId = "order:transition:${stable(order.order.orderId)}:${order.status}->${to}:${stable(sourceEventId ?: commandId ?: virtualAt.toString())}",
        orderId = order.order.orderId,
        from = order.status,
        to = to,
        reason = reason,
        sourceEventId = sourceEventId,
        commandId = commandId,
        virtualAt = virtualAt,
        cursor = cursor,
        balanceBefore = balance,
        balanceAfter = balance,
    )

    private fun triggerSatisfied(order: VirtualOrder, quoteSidePrice: BigDecimal): Boolean {
        if (order.kind == VirtualOrderKind.MARKET) return true
        val level = order.triggerPrice ?: return false
        val isBuy = executionPriceSide(order.action, order.side) == ExecutionPriceSide.ASK
        return when (order.kind) {
            VirtualOrderKind.MARKET -> true
            VirtualOrderKind.LIMIT -> if (isBuy) quoteSidePrice <= level else quoteSidePrice >= level
            VirtualOrderKind.STOP -> if (isBuy) quoteSidePrice >= level else quoteSidePrice <= level
        }
    }

    private fun OrderStatus.isPending() = this in setOf(OrderStatus.ACCEPTED, OrderStatus.WORKING, OrderStatus.TRIGGERED)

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

    private fun haltForConflict(
        key: String,
        reason: String,
        causeInput: LedgerInputPayload? = null,
        context: LedgerInputContext = LedgerInputContext(),
    ) {
        val eventId = "integrity-conflict:${stable(key)}"
        val violation = LedgerEntry.OrderRejected(
            eventId = eventId,
            orderId = key,
            reason = "INTEGRITY FAILURE: $reason",
            balanceBefore = state.cash,
            balanceAfter = state.cash,
        )
        commitState(
            state.copy(entries = state.entries + violation, halted = true),
            LedgerInputRecord(
                sequence = state.inputJournal.last().sequence + 1,
                inputId = "integrity:${stable(key)}",
                payload = LedgerInputPayload.IntegrityFailure(key, reason, causeInput),
                context = context,
                result = LedgerInputResult.IntegrityHalted(reason),
            ),
        )
    }

    private fun isAfterAcceptance(order: AcceptedOrder, quote: MarketQuote): Boolean =
        order.source == quote.source && order.order.pair == quote.pair &&
            order.sessionId == quote.sessionId && quote.eventOrdinal != null &&
            quote.eventOrdinal > order.acceptedCursor.eventOrdinal &&
            quote.receivedElapsedNanos > order.acceptedElapsedNanos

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
            left.side == right.side && left.quantity.compareTo(right.quantity) == 0 && left.kind == right.kind &&
            compareNullable(left.triggerPrice, right.triggerPrice) && left.expiresAt == right.expiresAt

    private fun compareNullable(left: BigDecimal?, right: BigDecimal?) = when {
        left == null || right == null -> left == right
        else -> left.compareTo(right) == 0
    }

    private fun LedgerResult.asIdempotentReplay(): LedgerResult = when (this) {
        is LedgerResult.Cancelled -> copy(idempotentReplay = true)
        is LedgerResult.Expired -> copy(idempotentReplay = true)
        else -> this
    }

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
