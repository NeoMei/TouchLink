package com.touchlink.android.agent

import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.RunMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostingBootReceiverTest {
    private val bound = AgentSettings(deviceId = "test-phone", deviceToken = "test-device-token")

    @Test fun requiresExplicitOptInAndAnActiveHost() {
        assertTrue(canResumeHostingAfterBoot(true, true, false, bound))
        assertFalse(canResumeHostingAfterBoot(false, true, false, bound))
        assertFalse(canResumeHostingAfterBoot(true, false, false, bound))
        assertFalse(canResumeHostingAfterBoot(true, true, true, bound))
    }

    @Test fun neverResumesUnclaimedOrLocalPhones() {
        assertFalse(canResumeHostingAfterBoot(true, true, false, bound.copy(deviceToken = "")))
        assertFalse(canResumeHostingAfterBoot(true, true, false, bound.copy(deviceId = "")))
        assertFalse(canResumeHostingAfterBoot(true, true, false, bound.copy(runMode = RunMode.LOCAL_STANDALONE)))
    }
}
