package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.CurrencyPair
import com.yrika819.marketlab.core.marketdata.QuoteSource
import java.math.BigDecimal
import java.time.Instant

/** Terms for a synthetic instrument. This core intentionally supports only JPY-quoted pairs. */
data class VirtualInstrument(
    val pair: CurrencyPair,
    val priceIncrement: BigDecimal,
    val settlementCurrency: String = "JPY",
) {
    init {
        require(priceIncrement.signum() > 0)
        require(settlementCurrency == "JPY") { "Phase 2A settles virtual accounts in JPY only" }
    }
}

enum class PositionSide { LONG, SHORT }
enum class OrderAction { OPEN, CLOSE }
enum class VirtualOrderKind { MARKET, LIMIT, STOP }
enum class OrderStatus { ACCEPTED, WORKING, TRIGGERED, FILLED, CANCELLED, EXPIRED, REJECTED }
enum class ExecutionPriceSide { BID, ASK }

/** Full causal position in one ledger execution, including reconnect generation. */
data class LedgerEventCursor(
    val source: QuoteSource.Synthetic,
    val pair: CurrencyPair,
    val sessionId: String,
    val eventOrdinal: Long,
    val executionGeneration: Long,
) {
    init {
        require(sessionId.isNotBlank())
        require(eventOrdinal >= 0)
        require(executionGeneration > 0)
    }

    fun fingerprint(): String = listOf(
        source.scenarioId.length.toString() + "#" + source.scenarioId,
        source.seed.toString(), pair.code, sessionId.length.toString() + "#" + sessionId,
        eventOrdinal.toString(), executionGeneration.toString(),
    ).joinToString("|")
}

data class VirtualOrder(
    val orderId: String,
    val pair: CurrencyPair,
    val action: OrderAction,
    val side: PositionSide,
    val quantity: BigDecimal,
    val kind: VirtualOrderKind = VirtualOrderKind.MARKET,
    /** Limit or stop level; absent for MARKET. */
    val triggerPrice: BigDecimal? = null,
    /** Deterministic simulated expiry instant; no wall-clock timer is used. */
    val expiresAt: Instant? = null,
) {
    init {
        require(orderId.isNotBlank())
        require(quantity.signum() > 0)
        require(quantity.stripTrailingZeros().scale() <= 0) { "Quantity must be a positive whole number of base units" }
        require(if (kind == VirtualOrderKind.MARKET) triggerPrice == null else triggerPrice?.signum() == 1) {
            "LIMIT and STOP require a positive trigger price; MARKET does not accept one"
        }
    }
}

/** Stable identity of one accepted synthetic quote event; values are normalized for identity keys. */
data class SyntheticQuoteIdentity(
    val scenarioId: String,
    val seed: Long,
    val pair: CurrencyPair,
    val sessionId: String,
    val eventOrdinal: Long,
    val marketTime: Instant,
    val generatedAt: Instant,
    val receivedAt: Instant,
    val receivedElapsedNanos: Long,
    val bid: BigDecimal,
    val ask: BigDecimal,
    val priceIncrement: BigDecimal,
) {
    init {
        require(scenarioId.isNotBlank() && sessionId.isNotBlank())
        require(eventOrdinal >= 0 && receivedElapsedNanos >= 0)
    }

    val eventId: String
        get() = "synthetic:${stable(scenarioId)}:$seed:${stable(pair.code)}:${stable(sessionId)}:$eventOrdinal"

    companion object {
        fun decimal(value: BigDecimal): String = value.stripTrailingZeros().toPlainString()
        private fun stable(value: String) = "${value.length}#$value"
    }
}

data class VirtualLot(
    val lotId: String,
    val orderId: String,
    val fillId: String,
    val pair: CurrencyPair,
    val side: PositionSide,
    val originalQuantity: BigDecimal,
    val remainingQuantity: BigDecimal,
    val entryPrice: BigDecimal,
    val entryQuote: SyntheticQuoteIdentity,
    val policyVersion: String,
)

data class AcceptedOrder(
    val order: VirtualOrder,
    val acceptedAt: Instant,
    val acceptedElapsedNanos: Long,
    /** Last market event observed in the same synchronized ledger operation as this acceptance. */
    val acceptedCursor: LedgerEventCursor,
    val acceptedVirtualAt: Instant,
    /** Monotone ledger-local acceptance order; never derived from the caller's ID. */
    val acceptanceOrdinal: Long,
    val kind: VirtualOrderKind,
    val triggerPrice: BigDecimal?,
    val expiresAt: Instant?,
    val sessionId: String,
    val source: QuoteSource.Synthetic,
    val status: OrderStatus,
)

sealed interface LedgerEntry {
    val eventId: String
    val orderId: String
    val balanceBefore: BigDecimal
    val balanceAfter: BigDecimal

    data class OrderAccepted(
        override val eventId: String,
        override val orderId: String,
        val action: OrderAction,
        val side: PositionSide,
        val pair: CurrencyPair,
        val quantity: BigDecimal,
        val acceptedAt: Instant,
        val acceptedElapsedNanos: Long,
        val acceptedCursor: LedgerEventCursor,
        val acceptedVirtualAt: Instant,
        val acceptanceOrdinal: Long,
        val kind: VirtualOrderKind,
        val triggerPrice: BigDecimal?,
        val expiresAt: Instant?,
        val sessionId: String,
        val source: QuoteSource.Synthetic,
        val policyVersion: String,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class OrderRejected(
        override val eventId: String,
        override val orderId: String,
        val reason: String,
        val sourceEventId: String? = null,
        val commandId: String? = null,
        val virtualAt: Instant? = null,
        val cursor: LedgerEventCursor? = null,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class OrderCancelled(
        override val eventId: String,
        override val orderId: String,
        val reason: String,
        val sourceEventId: String?,
        val commandId: String?,
        val virtualAt: Instant?,
        val cursor: LedgerEventCursor?,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class OrderStateTransition(
        override val eventId: String,
        override val orderId: String,
        val from: OrderStatus,
        val to: OrderStatus,
        val reason: String,
        val sourceEventId: String?,
        val commandId: String?,
        val virtualAt: Instant?,
        val cursor: LedgerEventCursor? = null,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class OrderTriggered(
        override val eventId: String,
        override val orderId: String,
        val triggerLevel: BigDecimal,
        val observedTriggerPrice: BigDecimal,
        val priceSide: ExecutionPriceSide,
        val quote: SyntheticQuoteIdentity,
        val virtualAt: Instant,
        val cursor: LedgerEventCursor,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class OrderExpired(
        override val eventId: String,
        override val orderId: String,
        val expiresAt: Instant,
        val virtualAt: Instant,
        val cursor: LedgerEventCursor,
        val reason: String,
        val sourceEventId: String?,
        val commandId: String?,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class VirtualTimeAdvanced(
        override val eventId: String,
        override val orderId: String = "",
        val commandId: String,
        val virtualAt: Instant,
        val cursor: LedgerEventCursor,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class Fill(
        override val eventId: String,
        override val orderId: String,
        val fillId: String,
        val action: OrderAction,
        val side: PositionSide,
        val quantity: BigDecimal,
        val price: BigDecimal,
        val priceSide: ExecutionPriceSide,
        val quote: SyntheticQuoteIdentity,
        val virtualAt: Instant,
        val cursor: LedgerEventCursor,
        val policyVersion: String,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class Allocation(
        override val eventId: String,
        override val orderId: String,
        val fillId: String,
        val lotId: String,
        val quantity: BigDecimal,
        val entryPrice: BigDecimal,
        val exitPrice: BigDecimal,
        /** Exact per-lot P/L before the one settlement-event rounding operation. */
        val unroundedProfitLoss: BigDecimal,
        val quote: SyntheticQuoteIdentity,
        val policyVersion: String,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    data class Settlement(
        override val eventId: String,
        override val orderId: String,
        val fillId: String,
        val quote: SyntheticQuoteIdentity,
        val currency: String,
        val unroundedAmount: BigDecimal,
        val roundedAmount: BigDecimal,
        val roundingRuleVersion: String,
        val policyVersion: String,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry
}

data class LedgerSnapshot(
    val accountId: String,
    val initialCashJpy: BigDecimal,
    val cashBalanceJpy: BigDecimal,
    val lots: List<VirtualLot>,
    val orders: List<AcceptedOrder>,
    val entries: List<LedgerEntry>,
    val halted: Boolean,
)

sealed interface LedgerResult {
    data class Accepted(val order: AcceptedOrder, val idempotentReplay: Boolean = false) : LedgerResult
    data class Filled(val orderId: String, val fillId: String, val quoteEventId: String) : LedgerResult
    data class Rejected(val reason: String, val orderId: String? = null) : LedgerResult
    data class Ignored(val reason: String) : LedgerResult
    data class IntegrityFailure(val reason: String) : LedgerResult
    data class Cancelled(val orderId: String, val idempotentReplay: Boolean = false) : LedgerResult
    data class Expired(val orderIds: List<String>, val idempotentReplay: Boolean = false) : LedgerResult
}

sealed interface MarketEventResult {
    data class Applied(val eventId: String, val filledOrderIds: List<String> = emptyList()) : MarketEventResult
    data class Ignored(val reason: String) : MarketEventResult
    data class Rejected(val reason: String) : MarketEventResult
    data class IntegrityFailure(val reason: String) : MarketEventResult
}

sealed interface UnrealizedValuation {
    data class Available(val amountJpy: BigDecimal, val quoteEventId: String) : UnrealizedValuation
    data class Unavailable(val reason: String) : UnrealizedValuation
}

sealed interface AccountValuation {
    data class Available(
        val initialCashJpy: BigDecimal,
        val balanceJpy: BigDecimal,
        val realizedProfitLossJpy: BigDecimal,
        val unrealizedProfitLossJpy: BigDecimal,
        val netAssetJpy: BigDecimal,
        val quoteEventId: String?,
    ) : AccountValuation
    data class Unavailable(
        val initialCashJpy: BigDecimal,
        val balanceJpy: BigDecimal,
        val realizedProfitLossJpy: BigDecimal,
        val reason: String,
    ) : AccountValuation
}

data class LedgerAuditResult(
    val valid: Boolean,
    val errors: List<String>,
    val reconstructedCashJpy: BigDecimal,
    val reconstructedLots: List<VirtualLot>,
    val reconstructedOrders: List<AcceptedOrder>,
    val realizedProfitLossJpy: BigDecimal,
)
