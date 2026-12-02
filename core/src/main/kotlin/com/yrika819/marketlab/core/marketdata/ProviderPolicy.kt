package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.time.Instant

@JvmInline value class ProviderId(val value: String) {
    init { require(value.matches(Regex("[a-z][a-z0-9.-]{0,63}"))) }
}

enum class DataKind { SYNTHETIC_BID_ASK, PROVIDER_BID_ASK, SINGLE_REFERENCE, DAILY_REFERENCE }
enum class UpdateFrequency { REALTIME, DELAYED, DAILY, UNKNOWN }
enum class TransportCapability { IN_MEMORY, REST, WEBSOCKET }
data class PolicyKey(val id: String, val version: Int) {
    init { require(id.isNotBlank() && version > 0) }
}
data class ProviderDescriptor(
    val id: ProviderId, val origin: ProviderId, val displayName: String,
    val kinds: Set<DataKind>, val formats: Set<String>, val pairs: Set<CurrencyPair>,
    val providesBidAsk: Boolean, val providesReferenceRate: Boolean,
    val frequency: UpdateFrequency, val transports: Set<TransportCapability>,
    val policy: PolicyKey, val attributionRequired: Boolean,
) { init { require(displayName.isNotBlank() && kinds.isNotEmpty()) } }

/** Reference prices are never executable bid/ask quotes. Missing timestamps stay missing. */
data class ReferenceRate(val pair: CurrencyPair, val price: BigDecimal, val marketTime: Instant?, val receivedAt: Instant?, val kind: DataKind) {
    init { require(price.signum() > 0 && kind in setOf(DataKind.SINGLE_REFERENCE, DataKind.DAILY_REFERENCE)) }
}

enum class DataUse { DISPLAY, MEMORY, PERSIST, DISK_CACHE, EXECUTION, PROFIT_LOSS, TEMP_OHLC, PERSIST_DERIVED, EXPORT, SHARE, AI_INPUT, TRAINING, EVALUATION, DIAGNOSTICS, BACKUP }
enum class Decision { ALLOWED, DENIED, CONDITIONAL, UNKNOWN }
enum class PolicyReason { SYNTHETIC, RESTRICTED, CONDITIONS_REQUIRED, UNREGISTERED, VERSION_MISMATCH, KIND_MISMATCH, CONDITIONS_MET }
data class PolicyDecision(val decision: Decision, val reason: PolicyReason) { val permitted: Boolean get() = decision == Decision.ALLOWED }
data class Provenance(val provider: ProviderId, val origin: ProviderId, val acquisitionService: ProviderId, val kind: DataKind, val policy: PolicyKey, val fixture: Boolean)

/** Pure, fail-closed policy rules shared by provider and fixture evaluation paths. */
internal object PolicyDecisionEngine {
    private data class Profile(
        val provider: String,
        val origin: String,
        val service: String,
        val kind: DataKind,
        val policyId: String,
        val attributionRequired: Boolean,
        val uses: Set<DataUse>,
        val conditionalUses: Set<DataUse> = emptySet(),
    )

    private val profiles = listOf(
        Profile("synthetic", "synthetic", "in-memory", DataKind.SYNTHETIC_BID_ASK, "synthetic", false,
            setOf(DataUse.DISPLAY, DataUse.MEMORY, DataUse.TEMP_OHLC)),
        Profile("reference-fixture", "ecb", "frankfurter", DataKind.DAILY_REFERENCE, "reference-fixture", true,
            setOf(DataUse.DISPLAY, DataUse.MEMORY)),
        Profile("tiingo", "tiingo", "tiingo", DataKind.PROVIDER_BID_ASK, "tiingo", false,
            emptySet(), setOf(DataUse.DISPLAY, DataUse.MEMORY)),
    )

    private val ledgerOnlyUses = setOf(DataUse.PERSIST, DataUse.EXECUTION, DataUse.PROFIT_LOSS)

    fun evaluate(
        source: Provenance,
        currentPolicy: PolicyKey?,
        attributionRequired: Boolean,
        attributionSatisfied: Boolean,
        conditionsSatisfied: Boolean,
        use: DataUse,
    ): PolicyDecision = evaluateProfile(
        source, currentPolicy, attributionRequired, attributionSatisfied, conditionsSatisfied, use, ledgerPath = false,
    )

    /** Ledger-only use is available only through the typed MarketDataEvent gate below. */
    internal fun evaluateLedgerSource(source: Provenance, use: DataUse): PolicyDecision {
        if (source.fixture || use !in ledgerOnlyUses) return PolicyDecision(Decision.DENIED, PolicyReason.RESTRICTED)
        return evaluateProfile(
            source = source,
            currentPolicy = PolicyKey("synthetic", 1),
            attributionRequired = false,
            attributionSatisfied = false,
            conditionsSatisfied = false,
            use = use,
            ledgerPath = true,
        )
    }

    private fun evaluateProfile(
        source: Provenance,
        currentPolicy: PolicyKey?,
        attributionRequired: Boolean,
        attributionSatisfied: Boolean,
        conditionsSatisfied: Boolean,
        use: DataUse,
        ledgerPath: Boolean,
    ): PolicyDecision {
        if (currentPolicy == null) return PolicyDecision(Decision.UNKNOWN, PolicyReason.UNREGISTERED)
        if (source.policy != currentPolicy) return PolicyDecision(Decision.UNKNOWN, PolicyReason.VERSION_MISMATCH)
        val profile = profiles.firstOrNull { it.provider == source.provider.value }
            ?: return PolicyDecision(Decision.UNKNOWN, PolicyReason.UNREGISTERED)
        if (source.origin.value != profile.origin || source.acquisitionService.value != profile.service ||
            source.kind != profile.kind || source.policy.id != profile.policyId ||
            attributionRequired != profile.attributionRequired
        ) return PolicyDecision(Decision.UNKNOWN, PolicyReason.KIND_MISMATCH)

        if (ledgerPath && profile.provider == "synthetic" && use in ledgerOnlyUses)
            return PolicyDecision(Decision.ALLOWED, PolicyReason.SYNTHETIC)

        if (use !in profile.uses && use !in profile.conditionalUses)
            return PolicyDecision(Decision.DENIED, PolicyReason.RESTRICTED)
        if (profile.attributionRequired && !attributionSatisfied)
            return PolicyDecision(Decision.CONDITIONAL, PolicyReason.CONDITIONS_REQUIRED)
        if (use in profile.conditionalUses && !conditionsSatisfied)
            return PolicyDecision(Decision.CONDITIONAL, PolicyReason.CONDITIONS_REQUIRED)
        return PolicyDecision(Decision.ALLOWED, if (profile.provider == "synthetic") PolicyReason.SYNTHETIC else PolicyReason.CONDITIONS_MET)
    }
}

/** Typed market-event boundary for ledger-only PERSIST, EXECUTION and PROFIT_LOSS uses. */
internal object LedgerMarketDataPolicy {
    fun evaluate(event: MarketDataEvent, use: DataUse): PolicyDecision {
        val identity = when (event) {
            is MarketDataEvent.ConnectionChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal, null)
            is MarketDataEvent.MarketStatusChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal, null)
            is MarketDataEvent.AvailabilityChanged -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal, null)
            is MarketDataEvent.Gap -> EventIdentity(event.source, event.pair, event.sessionId, event.eventOrdinal, null)
            is MarketDataEvent.QuoteReceived -> event.quote.let { quote ->
                EventIdentity(quote.source, quote.pair, quote.sessionId, quote.eventOrdinal, quote)
            }
        }
        val source = identity.source as? QuoteSource.Synthetic
            ?: return PolicyDecision(Decision.UNKNOWN, PolicyReason.UNREGISTERED)
        if (identity.sessionId.isNullOrBlank() ||
            identity.ordinal == null || identity.ordinal < 0
        ) return PolicyDecision(Decision.UNKNOWN, PolicyReason.KIND_MISMATCH)

        val quote = identity.quote
        if (quote != null && (quote.source != source || quote.pair != identity.pair ||
                quote.sessionId != identity.sessionId || quote.eventOrdinal != identity.ordinal)
        ) return PolicyDecision(Decision.UNKNOWN, PolicyReason.KIND_MISMATCH)
        if (use in setOf(DataUse.EXECUTION, DataUse.PROFIT_LOSS) &&
            (quote == null || quote.marketStatus != MarketStatus.OPEN || quote.marketTime == null || quote.generatedAt == null)
        ) return PolicyDecision(Decision.DENIED, PolicyReason.RESTRICTED)

        return PolicyDecisionEngine.evaluateLedgerSource(
            Provenance(
                provider = ProviderId("synthetic"),
                origin = ProviderId("synthetic"),
                acquisitionService = ProviderId("in-memory"),
                kind = DataKind.SYNTHETIC_BID_ASK,
                policy = PolicyKey("synthetic", 1),
                fixture = false,
            ),
            use,
        )
    }

    fun evaluate(quote: MarketQuote, use: DataUse): PolicyDecision = evaluate(MarketDataEvent.QuoteReceived(quote), use)

    private data class EventIdentity(
        val source: QuoteSource,
        val pair: CurrencyPair,
        val sessionId: String?,
        val ordinal: Long?,
        val quote: MarketQuote?,
    )
}

private class ProviderRegistry(descriptors: Collection<ProviderDescriptor>) {
    private val providers = descriptors.associateBy { it.id }
    init { require(providers.size == descriptors.size) { "duplicate provider" } }
    fun find(id: ProviderId): ProviderDescriptor? = providers[id]
}

/** Policy is evaluated anew for each use and each contributing source. */
private class UsageGate(private val registry: ProviderRegistry) {
    fun evaluate(
        source: Provenance,
        use: DataUse,
        conditionsSatisfied: Boolean = false,
        attributionSatisfied: Boolean = false,
    ): PolicyDecision {
        val descriptor = registry.find(source.provider) ?: return PolicyDecision(Decision.UNKNOWN, PolicyReason.UNREGISTERED)
        if (descriptor.policy != source.policy) return PolicyDecision(Decision.UNKNOWN, PolicyReason.VERSION_MISMATCH)
        if (descriptor.origin != source.origin || source.kind !in descriptor.kinds) return PolicyDecision(Decision.UNKNOWN, PolicyReason.KIND_MISMATCH)
        // A caller-supplied fixture flag does not establish trusted origin. Until a
        // trusted issuer and gated consumers are connected, fail closed.
        if (source.kind == DataKind.SYNTHETIC_BID_ASK)
            return PolicyDecision(Decision.UNKNOWN, PolicyReason.UNREGISTERED)
        return PolicyDecisionEngine.evaluate(
            source = source,
            currentPolicy = descriptor.policy,
            attributionRequired = descriptor.attributionRequired,
            attributionSatisfied = attributionSatisfied,
            conditionsSatisfied = conditionsSatisfied,
            use = use,
        )
    }

    fun <T> execute(
        sources: List<Provenance>,
        use: DataUse,
        conditionsSatisfied: Boolean = false,
        attributionSatisfied: Boolean = false,
        sink: () -> T,
    ): T? {
        if (sources.isEmpty() || sources.any { !evaluate(it, use, conditionsSatisfied, attributionSatisfied).permitted }) return null
        return sink()
    }
}
