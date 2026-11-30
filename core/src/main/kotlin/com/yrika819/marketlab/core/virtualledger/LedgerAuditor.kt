package com.yrika819.marketlab.core.virtualledger

import java.math.BigDecimal
import java.math.RoundingMode

/** Independent journal replay. It does not consult the live reducer's derived state. */
internal object LedgerAuditor {
    fun reconstruct(
        initialCash: BigDecimal,
        entries: List<LedgerEntry>,
        expectedCash: BigDecimal,
        expectedLots: List<VirtualLot>,
        expectedOrders: Map<String, AcceptedOrder>,
    ): LedgerAuditResult {
        val errors = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        val orders = linkedMapOf<String, AcceptedOrder>()
        val lots = mutableListOf<VirtualLot>()
        val fills = linkedMapOf<String, LedgerEntry.Fill>()
        val allocationsByFill = linkedMapOf<String, MutableList<LedgerEntry.Allocation>>()
        val closeRemainingByFill = linkedMapOf<String, BigDecimal>()
        val stopTriggerQuotes = linkedMapOf<String, String>()
        val settlements = mutableSetOf<String>()
        val triggeredOrders = mutableSetOf<String>()
        val filledOrderIds = mutableSetOf<String>()
        val timeAdvanceCommands = mutableSetOf<String>()
        var cash = initialCash
        var realized = BigDecimal.ZERO
        var lastAcceptanceOrdinal = 0L
        var virtualTime: java.time.Instant? = null

        fun checkBalance(entry: LedgerEntry) {
            if (entry.balanceBefore.compareTo(cash) != 0) errors += "${entry.eventId}: balanceBefore does not match replay balance"
        }
        fun checkStableBalance(entry: LedgerEntry) {
            checkBalance(entry)
            if (entry.balanceAfter.compareTo(cash) != 0) errors += "${entry.eventId}: non-settlement event changed balance"
        }

        entries.forEach { entry ->
            if (entry.eventId.isBlank() || !ids.add(entry.eventId)) errors += "duplicate or blank event ID: ${entry.eventId}"
            when (entry) {
                is LedgerEntry.OrderAccepted -> {
                    checkStableBalance(entry)
                    if (orders.containsKey(entry.orderId)) errors += "${entry.eventId}: duplicate order acceptance"
                    if (entry.acceptanceOrdinal <= lastAcceptanceOrdinal) errors += "${entry.eventId}: acceptance ordinal is not increasing"
                    if (entry.acceptedElapsedNanos < 0 || entry.acceptedAfterEventOrdinal < 0 || entry.acceptanceOrdinal < 1) errors += "${entry.eventId}: invalid order acceptance cursor"
                    if (entry.expiresAt?.let { it <= entry.acceptedAt } == true) errors += "${entry.eventId}: expiry does not follow acceptance"
                    lastAcceptanceOrdinal = entry.acceptanceOrdinal
                    val acceptedRequest = runCatching {
                        VirtualOrder(entry.orderId, entry.pair, entry.action, entry.side, entry.quantity, entry.kind, entry.triggerPrice, entry.expiresAt)
                    }.getOrElse {
                        errors += "${entry.eventId}: invalid accepted order: ${it.message}"
                        null
                    }
                    if (acceptedRequest != null) {
                        orders[entry.orderId] = AcceptedOrder(
                            acceptedRequest,
                            entry.acceptedAt, entry.acceptedElapsedNanos, entry.acceptedAfterEventOrdinal,
                            entry.acceptanceOrdinal, entry.kind, entry.triggerPrice, entry.expiresAt,
                            entry.sessionId, entry.source, OrderStatus.ACCEPTED,
                        )
                    }
                }
                is LedgerEntry.OrderRejected -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (entry.reason.startsWith("INTEGRITY FAILURE:")) errors += "${entry.eventId}: integrity failure is recorded in journal"
                    if (order != null) {
                        if (!order.status.isPending()) errors += "${entry.eventId}: rejected order was not pending"
                    } else if (!entry.reason.startsWith("INTEGRITY FAILURE:")) {
                        errors += "${entry.eventId}: rejection references an unknown order"
                    }
                }
                is LedgerEntry.OrderCancelled -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || !order.status.isPending()) errors += "${entry.eventId}: cancellation references a non-pending order"
                    if (entry.virtualAt == null || entry.eventCursor == null || entry.eventCursor < 0 ||
                        (entry.sourceEventId.isNullOrBlank() && entry.commandId.isNullOrBlank())
                    ) errors += "${entry.eventId}: cancellation has no causal event or command"
                }
                is LedgerEntry.OrderStateTransition -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null) errors += "${entry.eventId}: transition references an unknown order"
                    else {
                        if (order.status != entry.from) errors += "${entry.eventId}: transition source status differs from reconstructed status"
                        if (!validTransition(entry.from, entry.to, order.order.kind)) errors += "${entry.eventId}: illegal order state transition"
                        if (entry.to == OrderStatus.FILLED && entry.orderId !in filledOrderIds) errors += "${entry.eventId}: FILLED transition has no fill record"
                        orders[entry.orderId] = order.copy(status = entry.to)
                    }
                    if (entry.virtualAt != null) {
                        if (virtualTime?.let { entry.virtualAt < it } == true) errors += "${entry.eventId}: transition virtual time regressed"
                        virtualTime = maxOf(virtualTime ?: entry.virtualAt, entry.virtualAt)
                    }
                }
                is LedgerEntry.OrderTriggered -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || order.status != OrderStatus.WORKING || order.order.kind != VirtualOrderKind.STOP) {
                        errors += "${entry.eventId}: trigger has no working STOP order"
                    } else {
                        if (entry.triggerLevel.compareTo(order.order.triggerPrice ?: BigDecimal.ZERO) != 0) errors += "${entry.eventId}: trigger level differs from accepted order"
                        if (entry.quote.priceIncrement.signum() > 0 && entry.triggerLevel.remainder(entry.quote.priceIncrement).signum() != 0) errors += "${entry.eventId}: trigger level is not aligned to the instrument increment"
                        if (entry.priceSide != executionPriceSide(order.order.action, order.order.side)) errors += "${entry.eventId}: trigger quote side is wrong"
                        if (entry.observedTriggerPrice.compareTo(priceFor(entry.priceSide, entry.quote)) != 0) errors += "${entry.eventId}: observed trigger price differs from quote"
                        if (!triggerSatisfied(order.order, entry.observedTriggerPrice)) errors += "${entry.eventId}: STOP condition was not met"
                        if (entry.quote.pair != order.order.pair || entry.quote.sessionId != order.sessionId ||
                            com.yrika819.marketlab.core.marketdata.QuoteSource.Synthetic(entry.quote.scenarioId, entry.quote.seed) != order.source ||
                            !quoteAfterAcceptance(entry.quote, order)
                        ) errors += "${entry.eventId}: trigger quote is outside the accepted order context"
                        if (!triggeredOrders.add(entry.orderId)) errors += "${entry.eventId}: order triggered more than once"
                        stopTriggerQuotes[entry.orderId] = entry.quote.eventId
                    }
                }
                is LedgerEntry.OrderExpired -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || !order.status.isPending()) errors += "${entry.eventId}: expiry references a non-pending order"
                    else if (order.order.expiresAt != entry.expiresAt || entry.virtualAt < entry.expiresAt) errors += "${entry.eventId}: invalid expiry time"
                    if (entry.eventCursor < 0 || entry.sourceEventId.isNullOrBlank() && entry.commandId.isNullOrBlank()) errors += "${entry.eventId}: expiry has no causal command or market event"
                    if (virtualTime?.let { entry.virtualAt < it } == true) errors += "${entry.eventId}: expiry virtual time regressed"
                    virtualTime = maxOf(virtualTime ?: entry.virtualAt, entry.virtualAt)
                }
                is LedgerEntry.VirtualTimeAdvanced -> {
                    checkStableBalance(entry)
                    if (entry.commandId.isBlank() || !timeAdvanceCommands.add(entry.commandId)) errors += "${entry.eventId}: virtual time command is blank or duplicated"
                    if (entry.eventCursor < 0 || virtualTime?.let { entry.virtualAt < it } == true) errors += "${entry.eventId}: virtual time command regressed or has invalid cursor"
                    virtualTime = maxOf(virtualTime ?: entry.virtualAt, entry.virtualAt)
                }
                is LedgerEntry.Fill -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || !order.status.isPending()) errors += "${entry.eventId}: fill has no pending accepted order"
                    else {
                        val request = order.order
                        if (entry.action != request.action || entry.side != request.side || entry.quantity.compareTo(request.quantity) != 0) {
                            errors += "${entry.eventId}: fill differs from its accepted order"
                        }
                        val expectedSide = when (entry.side) {
                            PositionSide.LONG -> if (entry.action == OrderAction.OPEN) ExecutionPriceSide.ASK else ExecutionPriceSide.BID
                            PositionSide.SHORT -> if (entry.action == OrderAction.OPEN) ExecutionPriceSide.BID else ExecutionPriceSide.ASK
                        }
                        if (entry.priceSide != expectedSide) errors += "${entry.eventId}: execution side is inconsistent"
                        if (entry.quote.pair != request.pair || entry.quote.sessionId != order.sessionId) errors += "${entry.eventId}: quote identity is inconsistent"
                        val quote = entry.quote
                        val quoteTimeValid = quoteAfterAcceptance(quote, order)
                        if (!quoteTimeValid) errors += "${entry.eventId}: quote is not proven eligible after acceptance"
                        if (quote.bid.signum() <= 0 || quote.ask < quote.bid || quote.priceIncrement.signum() <= 0 ||
                            quote.bid.remainder(quote.priceIncrement).signum() != 0 || quote.ask.remainder(quote.priceIncrement).signum() != 0
                        ) errors += "${entry.eventId}: recorded quote prices or increment are invalid"
                        val expectedPrice = when (entry.side) {
                            PositionSide.LONG -> if (entry.action == OrderAction.OPEN) quote.ask else quote.bid
                            PositionSide.SHORT -> if (entry.action == OrderAction.OPEN) quote.bid else quote.ask
                        }
                        if (entry.price.compareTo(expectedPrice) != 0) errors += "${entry.eventId}: fill price differs from recorded quote side"
                        if (request.kind == VirtualOrderKind.STOP && order.status != OrderStatus.TRIGGERED) errors += "${entry.eventId}: STOP fill lacks its trigger transition"
                        if (request.kind == VirtualOrderKind.STOP && stopTriggerQuotes[entry.orderId] != quote.eventId) errors += "${entry.eventId}: STOP fill quote differs from the triggering quote"
                        if (request.kind == VirtualOrderKind.LIMIT && !orderConditionSatisfied(request, entry.price)) errors += "${entry.eventId}: fill does not satisfy its LIMIT condition"
                        if (request.kind == VirtualOrderKind.LIMIT && !limitNotWorse(request, entry.price)) errors += "${entry.eventId}: LIMIT fill is worse than the accepted limit"
                        if (request.triggerPrice != null && quote.priceIncrement.signum() > 0 && request.triggerPrice.remainder(quote.priceIncrement).signum() != 0) {
                            errors += "${entry.eventId}: order price is not aligned to the quote increment"
                        }
                        val synthetic = com.yrika819.marketlab.core.marketdata.QuoteSource.Synthetic(quote.scenarioId, quote.seed)
                        if (synthetic != order.source || quote.pair != request.pair) errors += "${entry.eventId}: fill crossed source or pair boundary"
                        if (!filledOrderIds.add(entry.orderId)) errors += "${entry.eventId}: order has more than one fill"
                        if (fills.putIfAbsent(entry.fillId, entry) != null) errors += "${entry.eventId}: duplicate fill ID"
                        if (entry.action == OrderAction.CLOSE) closeRemainingByFill[entry.fillId] = entry.quantity
                        if (entry.action == OrderAction.OPEN) {
                            lots += VirtualLot(
                                lotId = "lot:${entry.orderId.length}#${entry.orderId}:${entry.fillId.length}#${entry.fillId}",
                                orderId = entry.orderId, fillId = entry.fillId, pair = request.pair, side = entry.side,
                                originalQuantity = entry.quantity, remainingQuantity = entry.quantity,
                                entryPrice = entry.price, entryQuote = entry.quote, policyVersion = entry.policyVersion,
                            )
                        }
                    }
                }
                is LedgerEntry.Allocation -> {
                    checkStableBalance(entry)
                    val fill = fills[entry.fillId]
                    if (fill == null || fill.action != OrderAction.CLOSE || fill.orderId != entry.orderId) {
                        errors += "${entry.eventId}: allocation has no matching close fill"
                    } else {
                        val candidates = lots.filter { it.pair == fill.quote.pair && it.side == fill.side && it.remainingQuantity.signum() > 0 }
                        val first = candidates.firstOrNull()
                        if (first == null || first.lotId != entry.lotId) errors += "${entry.eventId}: FIFO lot order is violated"
                        val pnl = if (fill.side == PositionSide.LONG) entry.exitPrice.subtract(entry.entryPrice).multiply(entry.quantity)
                        else entry.entryPrice.subtract(entry.exitPrice).multiply(entry.quantity)
                        if (pnl.compareTo(entry.unroundedProfitLoss) != 0) errors += "${entry.eventId}: allocation P/L does not recompute"
                        val lotIndex = lots.indexOfFirst { it.lotId == entry.lotId }
                        if (lotIndex < 0) errors += "${entry.eventId}: allocation references an unknown lot"
                        else {
                            val lot = lots[lotIndex]
                            val closeRemaining = closeRemainingByFill[entry.fillId] ?: BigDecimal.ZERO
                            val expectedAllocation = minOf(lot.remainingQuantity, closeRemaining)
                            if (entry.quantity.signum() <= 0 || entry.quantity > lot.remainingQuantity ||
                                entry.entryPrice.compareTo(lot.entryPrice) != 0 || entry.sideMismatch(fill) ||
                                entry.quantity.compareTo(expectedAllocation) != 0
                            ) errors += "${entry.eventId}: allocation quantity or lot metadata is invalid"
                            else {
                                lots[lotIndex] = lot.copy(remainingQuantity = lot.remainingQuantity.subtract(entry.quantity))
                                closeRemainingByFill[entry.fillId] = closeRemaining.subtract(entry.quantity)
                            }
                        }
                        allocationsByFill.getOrPut(entry.fillId) { mutableListOf() } += entry
                    }
                }
                is LedgerEntry.Settlement -> {
                    checkBalance(entry)
                    val fill = fills[entry.fillId]
                    val allocations = allocationsByFill[entry.fillId].orEmpty()
                    if (fill == null || fill.action != OrderAction.CLOSE || fill.orderId != entry.orderId) errors += "${entry.eventId}: settlement has no close fill"
                    if (!settlements.add(entry.fillId)) errors += "${entry.eventId}: duplicate settlement"
                    val exact = allocations.fold(BigDecimal.ZERO) { sum, row -> sum.add(row.unroundedProfitLoss) }
                    if (entry.currency != "JPY" || entry.roundingRuleVersion != "JPY-HALF_UP-SETTLEMENT-EVENT-v1") errors += "${entry.eventId}: unsupported settlement policy"
                    if (entry.unroundedAmount.compareTo(exact) != 0) errors += "${entry.eventId}: settlement exact amount differs from allocations"
                    if (fill != null && (entry.quote.eventId != fill.quote.eventId || entry.quote.pair != fill.quote.pair)) errors += "${entry.eventId}: settlement quote differs from its fill"
                    val rounded = exact.setScale(0, RoundingMode.HALF_UP)
                    if (entry.roundedAmount.compareTo(rounded) != 0) errors += "${entry.eventId}: settlement rounding differs from HALF_UP"
                    val after = cash.add(rounded)
                    if (entry.balanceAfter.compareTo(after) != 0) errors += "${entry.eventId}: settlement balanceAfter is incorrect"
                    cash = after
                    realized = realized.add(rounded)
                }
            }
        }

        fills.values.filter { it.action == OrderAction.CLOSE }.forEach { fill ->
            if (fill.fillId !in settlements) errors += "${fill.fillId}: close fill has no settlement"
            val allocated = allocationsByFill[fill.fillId].orEmpty().fold(BigDecimal.ZERO) { sum, row -> sum.add(row.quantity) }
            if (allocated.compareTo(fill.quantity) != 0) errors += "${fill.fillId}: close allocations do not equal fill quantity"
        }
        fills.values.forEach { fill ->
            if (orders[fill.orderId]?.status != OrderStatus.FILLED) errors += "${fill.fillId}: fill has no terminal FILLED transition"
        }
        if (cash.compareTo(expectedCash) != 0) errors += "reconstructed cash differs from current account state"
        if (lots != expectedLots) errors += "reconstructed lots differ from current account state"
        if (orders != expectedOrders) errors += "reconstructed orders differ from current account state"
        return LedgerAuditResult(errors.isEmpty(), errors, cash, lots.toList(), orders.values.toList(), realized)
    }

    private fun LedgerEntry.Allocation.sideMismatch(fill: LedgerEntry.Fill) =
        quote.sessionId != fill.quote.sessionId ||
            quote.eventOrdinal != fill.quote.eventOrdinal || quote.eventId != fill.quote.eventId

    private fun OrderStatus.isPending() = this in setOf(OrderStatus.ACCEPTED, OrderStatus.WORKING, OrderStatus.TRIGGERED)

    private fun validTransition(from: OrderStatus, to: OrderStatus, kind: VirtualOrderKind): Boolean = when (from) {
        OrderStatus.ACCEPTED -> to in setOf(OrderStatus.FILLED, OrderStatus.WORKING, OrderStatus.CANCELLED, OrderStatus.EXPIRED, OrderStatus.REJECTED)
        OrderStatus.WORKING -> to in setOf(OrderStatus.TRIGGERED, OrderStatus.FILLED, OrderStatus.CANCELLED, OrderStatus.EXPIRED, OrderStatus.REJECTED)
        OrderStatus.TRIGGERED -> to in setOf(OrderStatus.FILLED, OrderStatus.REJECTED)
        else -> false
    } && !(from == OrderStatus.ACCEPTED && to == OrderStatus.WORKING && kind == VirtualOrderKind.MARKET)

    private fun triggerSatisfied(order: VirtualOrder, price: BigDecimal): Boolean {
        val level = order.triggerPrice ?: return false
        val buy = executionPriceSide(order.action, order.side) == ExecutionPriceSide.ASK
        return if (buy) price >= level else price <= level
    }

    private fun orderConditionSatisfied(order: VirtualOrder, price: BigDecimal): Boolean {
        val level = order.triggerPrice ?: return order.kind == VirtualOrderKind.MARKET
        val buy = executionPriceSide(order.action, order.side) == ExecutionPriceSide.ASK
        return if (buy) price <= level else price >= level
    }

    private fun limitNotWorse(order: VirtualOrder, price: BigDecimal): Boolean {
        val level = order.triggerPrice ?: return false
        val buy = executionPriceSide(order.action, order.side) == ExecutionPriceSide.ASK
        return if (buy) price <= level else price >= level
    }

    private fun executionPriceSide(action: OrderAction, side: PositionSide) = when (side) {
        PositionSide.LONG -> if (action == OrderAction.OPEN) ExecutionPriceSide.ASK else ExecutionPriceSide.BID
        PositionSide.SHORT -> if (action == OrderAction.OPEN) ExecutionPriceSide.BID else ExecutionPriceSide.ASK
    }

    private fun priceFor(side: ExecutionPriceSide, quote: SyntheticQuoteIdentity) =
        if (side == ExecutionPriceSide.ASK) quote.ask else quote.bid

    private fun quoteAfterAcceptance(quote: SyntheticQuoteIdentity, order: AcceptedOrder) =
        quote.marketTime <= quote.generatedAt && quote.generatedAt <= quote.receivedAt &&
            quote.marketTime >= order.acceptedAt && quote.eventOrdinal > order.acceptedAfterEventOrdinal &&
            quote.receivedElapsedNanos > order.acceptedElapsedNanos
}
