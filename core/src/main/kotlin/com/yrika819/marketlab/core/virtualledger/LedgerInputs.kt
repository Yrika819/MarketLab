@file:UseSerializers(
    com.yrika819.marketlab.core.serialization.BigDecimalAsStringSerializer::class,
    com.yrika819.marketlab.core.serialization.InstantAsStringSerializer::class,
)

package com.yrika819.marketlab.core.virtualledger

import com.yrika819.marketlab.core.marketdata.FreshnessPolicy
import com.yrika819.marketlab.core.marketdata.MarketDataEvent
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

const val LEDGER_INPUT_LOG_VERSION = 1
const val LEDGER_FINANCIAL_RULE_VERSION = "JPY-HALF_UP-SETTLEMENT-EVENT-v1"

@Serializable
data class LedgerDuration(val seconds: Long, val nanos: Int) {
    init {
        require(nanos in 0..999_999_999)
    }

    fun toDuration(): Duration = Duration.ofSeconds(seconds, nanos.toLong())

    companion object {
        fun from(value: Duration) = LedgerDuration(value.seconds, value.nano)
    }
}

@Serializable
data class LedgerFreshnessPolicy(
    val freshThrough: LedgerDuration,
    val staleThrough: LedgerDuration,
    val maxGenerationToReceive: LedgerDuration,
) {
    init {
        require(!freshThrough.toDuration().isNegative && !freshThrough.toDuration().isZero)
        require(staleThrough.toDuration() >= freshThrough.toDuration())
        require(!maxGenerationToReceive.toDuration().isNegative)
    }

    fun toFreshnessPolicy() = FreshnessPolicy(
        freshThrough.toDuration(),
        staleThrough.toDuration(),
        maxGenerationToReceive.toDuration(),
    )

    companion object {
        fun from(value: FreshnessPolicy) = LedgerFreshnessPolicy(
            LedgerDuration.from(value.freshThrough),
            LedgerDuration.from(value.staleThrough),
            LedgerDuration.from(value.maxGenerationToReceive),
        )
    }
}

/** Immutable terms captured with the account-created record and reused by replay/restore. */
@Serializable
data class LedgerAccountConfiguration(
    val accountId: String,
    val initialCashJpy: BigDecimal,
    val instrument: VirtualInstrument,
    val freshnessPolicy: LedgerFreshnessPolicy,
    val financialRuleVersion: String = LEDGER_FINANCIAL_RULE_VERSION,
    val ledgerPolicyVersion: String = LEDGER_POLICY_VERSION,
    val inputLogVersion: Int = LEDGER_INPUT_LOG_VERSION,
) {
    init {
        require(accountId.isNotBlank())
        require(initialCashJpy.signum() >= 0)
        require(initialCashJpy.stripTrailingZeros().scale() <= 0)
        require(financialRuleVersion == LEDGER_FINANCIAL_RULE_VERSION)
        require(ledgerPolicyVersion == LEDGER_POLICY_VERSION)
        require(inputLogVersion == LEDGER_INPUT_LOG_VERSION)
    }
}

@Serializable
data class LedgerInputContext(
    val evaluatedAt: Instant? = null,
    val evaluatedElapsedNanos: Long? = null,
    val virtualAt: Instant? = null,
    val sessionId: String? = null,
    val executionGeneration: Long? = null,
    val eventCursor: LedgerEventCursor? = null,
) {
    init {
        require(evaluatedElapsedNanos == null || evaluatedElapsedNanos >= 0)
        require(executionGeneration == null || executionGeneration > 0)
    }
}

@Serializable
sealed interface LedgerInputPayload {
    @Serializable
    data class AccountCreated(val configuration: LedgerAccountConfiguration) : LedgerInputPayload

    @Serializable
    data class SyntheticMarketEvent(val event: MarketDataEvent) : LedgerInputPayload

    @Serializable
    data class OrderSubmitted(val order: VirtualOrder) : LedgerInputPayload

    @Serializable
    data class OrderCancellationRequested(
        val orderId: String,
        val commandId: String,
    ) : LedgerInputPayload

    @Serializable
    data class RecoveryCancellation(
        val recoveryId: String,
        val orderId: String,
        val commandId: String,
    ) : LedgerInputPayload

    @Serializable
    data class VirtualTimeAdvanced(val commandId: String) : LedgerInputPayload

    @Serializable
    data class RecoveryStarted(val recoveryId: String) : LedgerInputPayload

    @Serializable
    data class RecoveryCompleted(val recoveryId: String) : LedgerInputPayload

    @Serializable
    data class IntegrityFailure(
        val key: String,
        val reason: String,
        val causeInput: LedgerInputPayload? = null,
    ) : LedgerInputPayload
}

fun LedgerInputPayload.stableType(): String = when (this) {
    is LedgerInputPayload.AccountCreated -> "AccountCreated"
    is LedgerInputPayload.SyntheticMarketEvent -> "SyntheticMarketEvent"
    is LedgerInputPayload.OrderSubmitted -> "OrderSubmitted"
    is LedgerInputPayload.OrderCancellationRequested -> "OrderCancellationRequested"
    is LedgerInputPayload.RecoveryCancellation -> "RecoveryCancellation"
    is LedgerInputPayload.VirtualTimeAdvanced -> "VirtualTimeAdvanced"
    is LedgerInputPayload.RecoveryStarted -> "RecoveryStarted"
    is LedgerInputPayload.RecoveryCompleted -> "RecoveryCompleted"
    is LedgerInputPayload.IntegrityFailure -> "IntegrityFailure"
}

@Serializable
sealed interface LedgerInputResult {
    @Serializable
    data object AccountCreated : LedgerInputResult

    @Serializable
    data class MarketEventApplied(val eventId: String, val filledOrderIds: List<String>) : LedgerInputResult

    @Serializable
    data class CommandCommitted(val result: LedgerResult) : LedgerInputResult

    @Serializable
    data class RecoveryTransitionCommitted(val recoveryId: String) : LedgerInputResult

    @Serializable
    data class IntegrityHalted(val reason: String) : LedgerInputResult
}

@Serializable
enum class LedgerInputCommitState { COMMITTED }

/** One committed, causally ordered state-changing input. Rejections/replays do not add rows. */
@Serializable
data class LedgerInputRecord(
    val sequence: Long,
    val inputId: String,
    val payload: LedgerInputPayload,
    val context: LedgerInputContext,
    val result: LedgerInputResult,
    val commitState: LedgerInputCommitState = LedgerInputCommitState.COMMITTED,
    val policyVersion: String = LEDGER_POLICY_VERSION,
    val logFormatVersion: Int = LEDGER_INPUT_LOG_VERSION,
) {
    init {
        require(sequence > 0)
        require(inputId.isNotBlank())
        require(policyVersion == LEDGER_POLICY_VERSION)
        require(logFormatVersion == LEDGER_INPUT_LOG_VERSION)
    }
}
