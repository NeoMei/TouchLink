package com.touchlink.android

import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.RunMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUsageTest {
    private val device = AgentSettings(deviceId = "local", deviceToken = "test")

    @Test fun startsOnceAndCountsOnlyVisibleIntervals() {
        val usage = AppUsage()
        usage.show(device, true, 0, 1000)
        usage.show(device, true, 500, 1500)
        usage.hide(3300, 4300)
        usage.hide(4400, 5400)
        usage.show(device, false, 12000, 13000)
        usage.hide(14000, 15000)
        assertNull(usage.drain(device.copy(deviceId = "other"), 20000))
        val batch = requireNotNull(usage.drain(device, 20000))
        assertEquals(3, batch.length())
        assertEquals("app_started", batch.getJSONObject(0).getString("name"))
        assertEquals(3, batch.getJSONObject(1).getInt("seconds"))
        assertEquals(2, batch.getJSONObject(2).getInt("seconds"))
        assertNull(usage.drain(device, 21000))
    }

    @Test fun excludesOfflineUnpairedForeignAndStaleActivity() {
        val usage = AppUsage()
        for (settings in listOf(device.copy(deviceToken = ""), device.copy(runMode = RunMode.LOCAL_STANDALONE),
            device.copy(serverWsUrl = "wss://example.invalid/ws"), device.copy(unihubAppId = "other"))) {
            usage.show(settings, true, 0, 100)
            usage.hide(5000, 5100)
            assertNull(usage.drain(settings, 6000))
        }
        usage.show(device, true, 0, 100)
        assertNull(usage.drain(device, 310000))
        usage.hide(10000, 320000)
        usage.reset()
        assertNull(usage.drain(device, 320001))
    }
}
