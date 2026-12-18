package com.touchlink.android

import com.touchlink.android.model.TOUCHLINK_APP_ID
import com.touchlink.android.model.UNIHUB_ORIGIN
import com.touchlink.android.model.appForAuthority
import org.junit.Assert.assertEquals
import org.junit.Test

class UniHubAppTest {
    @Test fun firstRunAndLegacyPreferencesUseTouchLink() {
        assertEquals(TOUCHLINK_APP_ID, appForAuthority(UNIHUB_ORIGIN, ""))
        assertEquals(TOUCHLINK_APP_ID, appForAuthority("$UNIHUB_ORIGIN/", "another-app"))
        assertEquals("custom", appForAuthority("https://private.example", "custom"))
    }
}
