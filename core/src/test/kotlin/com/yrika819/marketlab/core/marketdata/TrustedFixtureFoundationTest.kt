package com.yrika819.marketlab.core.marketdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

class TrustedFixtureFoundationTest {
    @Test fun evaluatorFailsClosedForUnregisteredMismatchedExpiredAndInsufficientInputs() {
        fun evaluate(
            provider: String = "synthetic",
            origin: String = "synthetic",
            service: String = "in-memory",
            kind: DataKind = DataKind.SYNTHETIC_BID_ASK,
            issued: Int = 1,
            current: Int? = 1,
            attributionRequired: Boolean = provider == "reference-fixture",
            attributionSatisfied: Boolean = false,
            conditionsSatisfied: Boolean = false,
            use: DataUse = DataUse.MEMORY,
        ) = PolicyDecisionEngine.evaluate(
            source = Provenance(ProviderId(provider), ProviderId(origin), ProviderId(service), kind, PolicyKey(provider, issued), fixture = true),
            currentPolicy = current?.let { PolicyKey(provider, it) },
            attributionRequired = attributionRequired,
            attributionSatisfied = attributionSatisfied,
            conditionsSatisfied = conditionsSatisfied,
            use = use,
        )
        org.junit.Assert.assertTrue(evaluate().permitted)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(provider = "unknown").decision)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(origin = "unknown").decision)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(service = "unknown").decision)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(kind = DataKind.DAILY_REFERENCE).decision)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(current = 2).decision)
        org.junit.Assert.assertEquals(Decision.UNKNOWN, evaluate(current = null).decision)
        org.junit.Assert.assertFalse(evaluate(use = DataUse.EXECUTION).permitted)
        org.junit.Assert.assertFalse(evaluate("reference-fixture", "ecb", "frankfurter", DataKind.DAILY_REFERENCE).permitted)
        org.junit.Assert.assertTrue(evaluate("reference-fixture", "ecb", "frankfurter", DataKind.DAILY_REFERENCE, attributionRequired = true, attributionSatisfied = true).permitted)
        org.junit.Assert.assertFalse(evaluate("reference-fixture", "ecb", "frankfurter", DataKind.DAILY_REFERENCE, attributionRequired = true, attributionSatisfied = true, use = DataUse.EXECUTION).permitted)
        org.junit.Assert.assertTrue(evaluate("tiingo", "tiingo", "tiingo", DataKind.PROVIDER_BID_ASK, conditionsSatisfied = true, use = DataUse.DISPLAY).permitted)
        org.junit.Assert.assertFalse(evaluate("tiingo", "tiingo", "tiingo", DataKind.PROVIDER_BID_ASK, use = DataUse.DISPLAY).permitted)
        org.junit.Assert.assertFalse(evaluate("tiingo", "tiingo", "tiingo", DataKind.PROVIDER_BID_ASK, conditionsSatisfied = true, use = DataUse.PERSIST).permitted)
    }

    @Test fun productApiDoesNotExposePolicyMutationOrTestFixtureFactories() {
        val methods = TrustedFixtureFoundation::class.java.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic }.map { it.name }.toSet()
        assertEquals(setOf("syntheticFixture", "deriveSum", "use"), methods)
        val nested = TrustedFixtureFoundation::class.java.declaredClasses.single { it.simpleName == "Issued" }
        org.junit.Assert.assertTrue(java.lang.reflect.Modifier.isPrivate(nested.modifiers))
    }
    @Test fun productionContextsRejectCrossContextValues() {
        val first = TrustedFixtureFoundation.create()
        val second = TrustedFixtureFoundation.create()
        val value = first.syntheticFixture(5)
        var calls = 0
        assertNull(second.use(value, DataUse.MEMORY) { calls++; it })
        assertNull(second.deriveSum(listOf(value)))
        assertEquals(BigDecimal("6"), first.use(value, DataUse.MEMORY) { it })
        assertEquals(0, calls)
    }
    @Test fun deterministicFixtureAndDerivedValuesRetainRestrictedUse() {
        val foundation = TestFixtureFoundation.create()
        val first = foundation.syntheticFixture(2)
        val second = foundation.syntheticFixture(4)
        val nested = foundation.deriveSum(listOf(foundation.deriveSum(listOf(first, second))!!, first))!!
        assertEquals(BigDecimal("11"), foundation.use(nested, DataUse.MEMORY) { it })
        var calls = 0
        assertNull(foundation.use(nested, DataUse.PERSIST) { calls++; it })
        assertNull(foundation.use(nested, DataUse.EXECUTION) { calls++; it })
        assertEquals(0, calls)
    }

    @Test fun referenceAndMixedDerivationsRecheckConditionsAndPolicy() {
        val foundation = TestFixtureFoundation.create()
        val synthetic = foundation.syntheticFixture(1)
        val reference = foundation.referenceFixture(2)
        val mixed = foundation.deriveSum(listOf(synthetic, reference, reference))!!
        val nested = foundation.deriveSum(listOf(mixed, synthetic))!!
        var calls = 0
        assertNull(foundation.use(nested, DataUse.DISPLAY) { calls++; it })
        foundation.setReferenceAttribution(true)
        assertEquals(BigDecimal("10"), foundation.use(nested, DataUse.DISPLAY) { it })
        assertNull(foundation.use(reference, DataUse.EXECUTION) { calls++; it })
        assertNull(foundation.use(nested, DataUse.PERSIST_DERIVED) { calls++; it })
        foundation.updateFixturePolicy("reference-fixture", 2)
        assertNull(foundation.use(nested, DataUse.DISPLAY) { calls++; it })
        foundation.updateFixturePolicy("reference-fixture", 1)
        foundation.setReferenceAttribution(false)
        assertNull(foundation.use(nested, DataUse.DISPLAY) { calls++; it })
        foundation.updateFixturePolicy("synthetic", null)
        assertNull(foundation.use(synthetic, DataUse.MEMORY) { calls++; it })
        assertNull(foundation.deriveSum(emptyList()))
        assertEquals(0, calls)
    }

    @Test fun tiingoFixtureAllowsOnlyConditionedDisplayAndMemoryIncludingDerivedValues() {
        val foundation = TestFixtureFoundation.create()
        val tiingo = foundation.tiingoFixture(3)
        val synthetic = foundation.syntheticFixture(4)
        var calls = 0
        assertNull(foundation.use(tiingo, DataUse.DISPLAY) { calls++; it })
        assertNull(foundation.use(tiingo, DataUse.MEMORY) { calls++; it })
        assertEquals(0, calls)

        foundation.setTiingoConditionsSatisfied(true)
        assertEquals(BigDecimal("4"), foundation.use(tiingo, DataUse.DISPLAY) { it })
        assertEquals(BigDecimal("4"), foundation.use(tiingo, DataUse.MEMORY) { it })
        val mixedAndNested = foundation.deriveSum(listOf(foundation.deriveSum(listOf(tiingo, synthetic))!!, tiingo))!!
        assertEquals(BigDecimal("13"), foundation.use(mixedAndNested, DataUse.DISPLAY) { it })

        val forbiddenUses = listOf(
            DataUse.PERSIST, DataUse.DISK_CACHE, DataUse.EXECUTION, DataUse.PROFIT_LOSS,
            DataUse.TEMP_OHLC, DataUse.PERSIST_DERIVED, DataUse.EXPORT, DataUse.SHARE,
            DataUse.AI_INPUT, DataUse.TRAINING, DataUse.EVALUATION, DataUse.DIAGNOSTICS, DataUse.BACKUP,
        )
        forbiddenUses.forEach { use -> assertNull("Tiingo fixture must reject $use", foundation.use(mixedAndNested, use) { calls++; it }) }
        foundation.setTiingoConditionsSatisfied(false)
        assertNull(foundation.use(mixedAndNested, DataUse.DISPLAY) { calls++; it })
        foundation.setTiingoConditionsSatisfied(true)
        foundation.updateFixturePolicy("tiingo", 2)
        assertNull(foundation.use(tiingo, DataUse.DISPLAY) { calls++; it })
        foundation.updateFixturePolicy("tiingo", 1)
        assertEquals(BigDecimal("4"), foundation.use(tiingo, DataUse.DISPLAY) { it })
        assertEquals(0, calls)
    }
}
