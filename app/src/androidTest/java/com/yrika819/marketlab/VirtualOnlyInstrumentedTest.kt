package com.yrika819.marketlab

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VirtualOnlyInstrumentedTest {
    @Test fun appIdIsMarketLab() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith("marketlab"))
    }
}
