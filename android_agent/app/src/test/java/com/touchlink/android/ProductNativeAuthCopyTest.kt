package com.touchlink.android

import com.touchlink.android.model.sanitizePlatformErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProductNativeAuthCopyTest {
    @Test
    fun sanitizePlatformErrorMessageStripsUniHubBranding() {
        assertEquals(
            "灵指账号服务暂未就绪，请稍后重试",
            sanitizePlatformErrorMessage("UNIHUB_ORIGIN / UNIHUB_APP_ID not configured"),
        )
        assertEquals(
            "当前登录凭证与 TouchLink 账号不匹配，请重新登录",
            sanitizePlatformErrorMessage("UniHub token does not match current TouchLink user"),
        )
        val cleaned = sanitizePlatformErrorMessage("请求 https://unihub.quukk.com/api/device/native/login 失败：密码错误")
        assertFalse(cleaned.contains("unihub", ignoreCase = true))
        assertFalse(cleaned.contains("归一"))
        assertTrue(cleaned.contains("密码错误"))
    }

    @Test
    fun uiScreensContainNoUserVisibleUniHubCopy() {
        val candidates = listOf(
            File("src/main/java/com/touchlink/android/ui/PlatformScreens.kt"),
            File("app/src/main/java/com/touchlink/android/ui/PlatformScreens.kt"),
        )
        val screensFile = candidates.firstOrNull { it.exists() }
        assertTrue("PlatformScreens.kt should exist for copy guard", screensFile != null)
        val text = screensFile!!.readText()
        val forbiddenPhrases = listOf(
            "登录 UniHub",
            "使用 UniHub",
            "未登录 UniHub",
            "UniHub 统一",
            "UniHub 账号",
            "归一",
        )
        for (phrase in forbiddenPhrases) {
            assertFalse("Forbidden UI copy found: $phrase", text.contains(phrase))
        }
    }
}
