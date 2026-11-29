package com.yrika819.marketlab.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SimulationTest {
    @Test fun virtualBalancePreservesAmount() {
        assertEquals(500_000L, VirtualBalance(500_000L).amount)
    }
}
