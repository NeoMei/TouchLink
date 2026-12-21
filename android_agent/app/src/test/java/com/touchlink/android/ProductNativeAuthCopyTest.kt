package com.touchlink.android

import com.touchlink.android.model.formatAuthStatusError
import com.touchlink.android.model.sanitizePlatformErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProductNativeAuthCopyTest {
    @Test
    fun sanitizePlatformErrorMessageStripsUniHubBrandingAndKeepsHints() {
        assertEquals(
            "灵指账号服务暂未就绪，请稍后重试",
            sanitizePlatformErrorMessage("UNIHUB_ORIGIN / UNIHUB_APP_ID not configured"),
        )
        assertEquals(
            "灵指账号服务暂未就绪，请稍后重试",
            sanitizePlatformErrorMessage("UNIHUB_CONFIG_MISSING: not configured"),
        )
        assertEquals(
            "当前登录凭证与 TouchLink 账号不匹配，请重新登录",
            sanitizePlatformErrorMessage("UniHub token does not match current TouchLink user"),
        )

        val cases = listOf(
            "UNIHUB_AUTH_EXPIRED: 请重新登录" to "登录",
            "UNIHUB_INSUFFICIENT_CREDITS: 余额不足" to "不足",
            "https://unihub.example.invalid/v1/auth：验证码已过期" to "过期",
            "UNIHUB_AUTH_EXPIRED" to "重新登录",
            "UNIHUB_INSUFFICIENT_CREDITS" to "余额不足",
            "请求 https://unihub.quukk.com/api/device/native/login 失败：密码错误" to "密码错误",
        )
        for ((raw, expected) in cases) {
            val cleaned = sanitizePlatformErrorMessage(raw)
            assertFalse("Unexpected UniHub leak in: $cleaned", cleaned.contains("unihub", ignoreCase = true))
            assertFalse("Unexpected 归一 leak in: $cleaned", cleaned.contains("归一"))
            assertFalse("Unexpected code leak in: $cleaned", Regex("_[A-Z]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned))
            assertTrue("Expected '$expected' in '$cleaned'", cleaned.contains(expected))
        }
    }

    @Test
    fun formatAuthStatusErrorNeverLeaksRawStatusCodes() {
        val expired = formatAuthStatusError("code_expired")
        assertTrue(expired.contains("过期"))
        assertFalse(expired.contains("code_expired"))

        val mfa = formatAuthStatusError("mfa_required")
        assertTrue(mfa.contains("两步验证"))
        assertFalse(mfa.contains("mfa_required"))

        val unknown = formatAuthStatusError("weird_upstream_status")
        assertFalse(unknown.contains("weird_upstream_status"))
        assertFalse(unknown.contains("_"))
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
