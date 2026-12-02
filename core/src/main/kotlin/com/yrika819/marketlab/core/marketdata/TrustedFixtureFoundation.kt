package com.yrika819.marketlab.core.marketdata

import java.math.BigDecimal
import java.util.Collections

/** Generated synthetic fixture context; not an authenticator for external data. */
class TrustedFixtureFoundation private constructor() {
    interface Value { val amount: BigDecimal }
    private data class Origin(val provider: String, val origin: String, val service: String, val kind: DataKind, val version: Int)
    private class Issued(override val amount: BigDecimal, val owner: Any, origins: List<Origin>) : Value {
        val origins: List<Origin> = Collections.unmodifiableList(ArrayList(origins))
    }
    private val identity = Any()
    fun syntheticFixture(seed: Long): Value = Issued(BigDecimal.valueOf(Math.floorMod(seed, 1000L) + 1L), identity,
        listOf(Origin("synthetic", "synthetic", "in-memory", DataKind.SYNTHETIC_BID_ASK, 1)))
    fun deriveSum(inputs: List<Value>): Value? {
        if (inputs.isEmpty()) return null
        val issued = inputs.map { (it as? Issued)?.takeIf { value -> value.owner === identity } ?: return null }
        return Issued(issued.fold(BigDecimal.ZERO) { n, value -> n.add(value.amount) }, identity, issued.flatMap { it.origins })
    }
    fun <T> use(value: Value, use: DataUse, sink: (BigDecimal) -> T): T? {
        val issued = (value as? Issued)?.takeIf { it.owner === identity } ?: return null
        if (issued.origins.isEmpty() || issued.origins.any { origin ->
            !PolicyDecisionEngine.evaluate(
                source = origin.toProvenance(),
                currentPolicy = PolicyKey(origin.provider, 1),
                attributionRequired = false,
                attributionSatisfied = false,
                conditionsSatisfied = false,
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
    companion object { fun create(): TrustedFixtureFoundation = TrustedFixtureFoundation() }
}
