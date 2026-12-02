package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.util.Collections

/** Isolated synthetic fixture model; this is not an external provider authenticator. */
class TestFixtureFoundation private constructor() {
    /** Consumers can read a value but cannot construct an accepted implementation. */
    interface Value { val amount: BigDecimal }
    private data class Origin(val provider: String, val origin: String, val service: String, val kind: DataKind, val version: Int)
    private class Issued(override val amount: BigDecimal, origins: List<Origin>) : Value {
        val origins: List<Origin> = Collections.unmodifiableList(ArrayList(origins))
    }
    private val versions = mutableMapOf("synthetic" to 1, "reference-fixture" to 1, "tiingo" to 1)
    private var attribution = false
    private var tiingoConditionsSatisfied = false

    fun syntheticFixture(seed: Long): Value = Issued(BigDecimal.valueOf(Math.floorMod(seed, 1000L) + 1L),
        listOf(Origin("synthetic", "synthetic", "in-memory", DataKind.SYNTHETIC_BID_ASK, 1)))

    /** Generated reference fixture; ECB is the origin and Frankfurter the hypothetical access service. */
    fun referenceFixture(seed: Long): Value = Issued(BigDecimal.valueOf(Math.floorMod(seed, 1000L) + 1L),
        listOf(Origin("reference-fixture", "ecb", "frankfurter", DataKind.DAILY_REFERENCE, 1)))

    /** Synthetic-only policy fixture; it does not connect to or contain Tiingo data. */
    fun tiingoFixture(seed: Long): Value = Issued(BigDecimal.valueOf(Math.floorMod(seed, 1000L) + 1L),
        listOf(Origin("tiingo", "tiingo", "tiingo", DataKind.PROVIDER_BID_ASK, 1)))

    fun deriveSum(inputs: List<Value>): Value? {
        if (inputs.isEmpty()) return null
        val issued = inputs.map { it as? Issued ?: return null }
        return Issued(issued.fold(BigDecimal.ZERO) { n, value -> n.add(value.amount) }, issued.flatMap { it.origins })
    }

    fun setReferenceAttribution(satisfied: Boolean) { attribution = satisfied }
    fun setTiingoConditionsSatisfied(satisfied: Boolean) { tiingoConditionsSatisfied = satisfied }
    fun updateFixturePolicy(provider: String, version: Int?) {
        require(provider == "synthetic" || provider == "reference-fixture" || provider == "tiingo")
        require(version == null || version > 0)
        if (version == null) versions.remove(provider) else versions[provider] = version
    }

    fun <T> use(value: Value, use: DataUse, sink: (BigDecimal) -> T): T? {
        val issued = value as? Issued ?: return null
        if (issued.origins.isEmpty() || issued.origins.any { source ->
            val requiresAttribution = source.provider == "reference-fixture"
            !PolicyDecisionEngine.evaluate(
                source = source.toProvenance(),
                currentPolicy = versions[source.provider]?.let { PolicyKey(source.provider, it) },
                attributionRequired = requiresAttribution,
                attributionSatisfied = !requiresAttribution || attribution,
                conditionsSatisfied = source.provider == "tiingo" && tiingoConditionsSatisfied,
                use = use,
            ).permitted
        }) return null
        return sink(issued.amount)
    }

    private fun Origin.toProvenance() = Provenance(
        provider = ProviderId(provider),
        origin = ProviderId(origin),
        acquisitionService = ProviderId(service),
        kind = kind,
        policy = PolicyKey(provider, version),
        fixture = true,
    )

    companion object { fun create(): TestFixtureFoundation = TestFixtureFoundation() }
}
