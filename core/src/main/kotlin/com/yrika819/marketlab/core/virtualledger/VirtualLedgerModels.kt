@file:UseSerializers(com.yrika819.marketlab.core.serialization.BigDecimalAsStringSerializer::class, com.yrika819.marketlab.core.serialization.InstantAsStringSerializer::class)

package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.CurrencyPair
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import com.yrika819.marketlab.core.marketdata.QuoteSource
import java.math.BigDecimal
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** Terms for a synthetic instrument. This core intentionally supports only JPY-quoted pairs. */
@Serializable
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

@Serializable
enum class PositionSide { LONG, SHORT }
@Serializable
enum class OrderAction { OPEN, CLOSE }
@Serializable
enum class VirtualOrderKind { MARKET, LIMIT, STOP }
@Serializable
enum class OrderStatus { ACCEPTED, WORKING, TRIGGERED, FILLED, CANCELLED, EXPIRED, REJECTED }
@Serializable
enum class ExecutionPriceSide { BID, ASK }

/** Full causal position in one ledger execution, including reconnect generation. */
@Serializable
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

@Serializable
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
@Serializable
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

@Serializable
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

@Serializable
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

@Serializable
sealed interface LedgerEntry {
    val eventId: String
    val orderId: String
    val balanceBefore: BigDecimal
    val balanceAfter: BigDecimal

    @Serializable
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

    @Serializable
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

    @Serializable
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

    @Serializable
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

    @Serializable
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

    @Serializable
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

    @Serializable
    data class VirtualTimeAdvanced(
        override val eventId: String,
        override val orderId: String = "",
        val commandId: String,
        val virtualAt: Instant,
        val cursor: LedgerEventCursor,
        override val balanceBefore: BigDecimal,
        override val balanceAfter: BigDecimal,
    ) : LedgerEntry

    @Serializable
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

    @Serializable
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

    @Serializable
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

@Serializable
data class LedgerSnapshot(
    val accountId: String,
    val initialCashJpy: BigDecimal,
    val accountConfiguration: LedgerAccountConfiguration,
    val cashBalanceJpy: BigDecimal,
    val lots: List<VirtualLot>,
    val orders: List<AcceptedOrder>,
    val entries: List<LedgerEntry>,
    val halted: Boolean,
    val lastEventCursor: LedgerEventCursor? = null,
    val lastEventAt: Instant? = null,
    val latestVirtualTime: Instant? = null,
    val nextAcceptanceOrdinal: Long = 1,
    val nextExecutionGeneration: Long = 1,
    val seenSessionIds: Set<String> = emptySet(),
    val processedEventFingerprints: Map<String, String> = emptyMap(),
    val processedMarketEvents: Map<String, MarketDataEvent> = emptyMap(),
    val commandFingerprints: Map<String, String> = emptyMap(),
    val commandResults: Map<String, LedgerResult> = emptyMap(),
    val inputJournal: List<LedgerInputRecord> = emptyList(),
    val commitRevision: Long = 0,
)

@Serializable
sealed interface LedgerResult {
    @Serializable
    data class Accepted(val order: AcceptedOrder, val idempotentReplay: Boolean = false) : LedgerResult
    @Serializable
    data class Filled(val orderId: String, val fillId: String, val quoteEventId: String) : LedgerResult
    @Serializable
    data class Rejected(val reason: String, val orderId: String? = null) : LedgerResult
    @Serializable
    data class Ignored(val reason: String) : LedgerResult
    @Serializable
    data class IntegrityFailure(val reason: String) : LedgerResult
    @Serializable
    data class Cancelled(val orderId: String, val idempotentReplay: Boolean = false) : LedgerResult
    @Serializable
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

@Serializable
data class LedgerAuditResult(
    val valid: Boolean,
    val errors: List<String>,
    val reconstructedCashJpy: BigDecimal,
    val reconstructedLots: List<VirtualLot>,
    val reconstructedOrders: List<AcceptedOrder>,
    val realizedProfitLossJpy: BigDecimal,
)

data class LedgerReplayResult(
    val valid: Boolean,
    val errors: List<String>,
    val rebuiltSnapshot: LedgerSnapshot?,
    val audit: LedgerAuditResult?,
)
