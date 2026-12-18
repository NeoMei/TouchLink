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

    @Test fun modeSwitchStopsTimingAndBlocksAnOldRemoteSocketWithoutAnotherLaunch() {
        val usage = AppUsage()
        val local = device.copy(runMode = RunMode.LOCAL_STANDALONE)
        usage.show(device, true, 0, 1000)
        usage.show(local, false, 2100, 3100)
        assertNull(usage.drain(device, 5000))
        usage.show(device, false, 30000, 31000)
        usage.hide(33000, 34000)
        val batch = requireNotNull(usage.drain(device, 35000))
        assertEquals(3, batch.length())
        assertEquals("app_started", batch.getJSONObject(0).getString("name"))
        assertEquals(2, batch.getJSONObject(1).getInt("seconds"))
        assertEquals(3, batch.getJSONObject(2).getInt("seconds"))
    }

    @Test fun newlyEligibleSettingsStartOnceWhileVisibleOrOnNextShow() {
        for (initial in listOf(device.copy(deviceToken = ""), device.copy(runMode = RunMode.LOCAL_STANDALONE))) {
            val usage = AppUsage()
            usage.show(initial, true, 0, 100)
            usage.show(device, false, 1000, 1100)
            usage.show(device, false, 2000, 2100)
            usage.hide(4100, 4200)
            val batch = requireNotNull(usage.drain(device, 4500))
            assertEquals(2, batch.length())
            assertEquals(1100, batch.getJSONObject(0).getInt("at"))
            assertEquals(3, batch.getJSONObject(1).getInt("seconds"))
            val other = device.copy(deviceId = "new")
            usage.show(other, false, 6000, 6100, visible = false)
            assertNull(usage.drain(other, 6200))
            usage.show(other, false, 7000, 7100)
            assertNull(usage.drain(device, 7500))
            assertEquals(7100, requireNotNull(usage.drain(other, 7500)).getJSONObject(0).getInt("at"))
        }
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
