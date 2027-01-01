package com.touchlink.android.wechat

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatGuardLockOrderTest {
    @Test
    fun foregroundChangeDoesNotWaitForTheHeartbeatProfileLock() {
        val controller = WeChatIsolationController
        val profileLock = controller.javaClass.getDeclaredField("managedLock")
            .apply { isAccessible = true }.get(controller)
        val guard = WeChatGuardEngine()
        val events = Executors.newSingleThreadExecutor()
        try {
            // A heartbeat owns managedLock before entering the guard. A concurrent window
            // callback must finish without this lock. A bounded wait avoids wedging the JVM.
            synchronized(profileLock) {
                val event = events.submit {
                    guard.onForegroundOrWindowChanged(pkg = "com.android.launcher", windowId = 77)
                }
                event.get(3, TimeUnit.SECONDS)
                guard.exportPermanentVerificationVault()
            }
            controller.setPrepareFlowActive(true)
            try {
                synchronized(profileLock) {
                    assertTrue(events.submit<Boolean> { controller.isPrepareFlowActive() }.get(3, TimeUnit.SECONDS))
                }
            } finally {
                controller.setPrepareFlowActive(false)
            }
            assertFalse(events.submit<Boolean> { controller.isPrepareFlowActive() }.get(3, TimeUnit.SECONDS))
        } finally {
            events.shutdownNow()
        }
    }
}
