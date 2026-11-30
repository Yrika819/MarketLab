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
        val settlements = mutableSetOf<String>()
        var cash = initialCash
        var realized = BigDecimal.ZERO
        var lastAcceptanceOrdinal = 0L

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
                    lastAcceptanceOrdinal = entry.acceptanceOrdinal
                    orders[entry.orderId] = AcceptedOrder(
                        VirtualOrder(entry.orderId, entry.pair, entry.action, entry.side, entry.quantity),
                        entry.acceptedAt, entry.acceptedElapsedNanos, entry.acceptedAfterEventOrdinal,
                        entry.acceptanceOrdinal, entry.sessionId, entry.source, OrderStatus.ACCEPTED,
                    )
                }
                is LedgerEntry.OrderRejected -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (entry.reason.startsWith("INTEGRITY FAILURE:")) errors += "${entry.eventId}: integrity failure is recorded in journal"
                    if (order != null) {
                        if (order.status != OrderStatus.ACCEPTED) errors += "${entry.eventId}: rejected order was not pending"
                        orders[entry.orderId] = order.copy(status = OrderStatus.REJECTED)
                    } else if (!entry.reason.startsWith("INTEGRITY FAILURE:")) {
                        errors += "${entry.eventId}: rejection references an unknown order"
                    }
                }
                is LedgerEntry.OrderCancelled -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || order.status != OrderStatus.ACCEPTED) errors += "${entry.eventId}: cancellation references a non-pending order"
                    else orders[entry.orderId] = order.copy(status = OrderStatus.CANCELLED)
                }
                is LedgerEntry.Fill -> {
                    checkStableBalance(entry)
                    val order = orders[entry.orderId]
                    if (order == null || order.status != OrderStatus.ACCEPTED) errors += "${entry.eventId}: fill has no pending accepted order"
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
                        val quoteTimeValid = quote.marketTime <= quote.generatedAt && quote.generatedAt <= quote.receivedAt &&
                            quote.marketTime >= order.acceptedAt && quote.eventOrdinal > order.acceptedAfterEventOrdinal &&
                            quote.receivedElapsedNanos > order.acceptedElapsedNanos
                        if (!quoteTimeValid) errors += "${entry.eventId}: quote is not proven eligible after acceptance"
                        if (quote.bid.signum() <= 0 || quote.ask < quote.bid || quote.priceIncrement.signum() <= 0 ||
                            quote.bid.remainder(quote.priceIncrement).signum() != 0 || quote.ask.remainder(quote.priceIncrement).signum() != 0
                        ) errors += "${entry.eventId}: recorded quote prices or increment are invalid"
                        val expectedPrice = when (entry.side) {
                            PositionSide.LONG -> if (entry.action == OrderAction.OPEN) quote.ask else quote.bid
                            PositionSide.SHORT -> if (entry.action == OrderAction.OPEN) quote.bid else quote.ask
                        }
                        if (entry.price.compareTo(expectedPrice) != 0) errors += "${entry.eventId}: fill price differs from recorded quote side"
                        val synthetic = com.yrika819.marketlab.core.marketdata.QuoteSource.Synthetic(quote.scenarioId, quote.seed)
                        if (synthetic != order.source || quote.pair != request.pair) errors += "${entry.eventId}: fill crossed source or pair boundary"
                        if (fills.putIfAbsent(entry.fillId, entry) != null) errors += "${entry.eventId}: duplicate fill ID"
                        if (entry.action == OrderAction.CLOSE) closeRemainingByFill[entry.fillId] = entry.quantity
                        orders[entry.orderId] = order.copy(status = OrderStatus.FILLED)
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
        if (cash.compareTo(expectedCash) != 0) errors += "reconstructed cash differs from current account state"
        if (lots != expectedLots) errors += "reconstructed lots differ from current account state"
        if (orders != expectedOrders) errors += "reconstructed orders differ from current account state"
        return LedgerAuditResult(errors.isEmpty(), errors, cash, lots.toList(), orders.values.toList(), realized)
    }

    private fun LedgerEntry.Allocation.sideMismatch(fill: LedgerEntry.Fill) =
        quote.sessionId != fill.quote.sessionId ||
            quote.eventOrdinal != fill.quote.eventOrdinal || quote.eventId != fill.quote.eventId
}
