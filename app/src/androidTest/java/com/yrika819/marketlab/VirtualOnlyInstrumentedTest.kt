package com.yrika819.marketlab

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import android.content.Intent
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VirtualOnlyInstrumentedTest {
    @Test fun appIdIsMarketLab() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith("marketlab"))
    }

    @Test fun appShowsMarketLabAndVirtualOnlyNotice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        assertNotNull("MarketLab launch intent is missing", launchIntent)
        launchIntent!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)

        assertNotNull("MarketLab title was not displayed", device.wait(Until.findObject(By.text("MarketLab")), 10_000))
        assertNotNull(
            "Virtual-only safety notice was not displayed",
            device.wait(Until.findObject(By.text("仮想取引専用 · 実資金は使用しません")), 10_000),
        )
    }
}
