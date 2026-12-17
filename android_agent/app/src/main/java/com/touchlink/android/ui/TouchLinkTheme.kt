package com.touchlink.android.ui

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object TouchLinkColors {
    val CanvasBg = Color(0xFFF5F7FA)
    val CardBg = Color(0xFFFFFFFF)
    val CardBorder = Color(0xFFE6ECF2)
    val SubtleBg = Color(0xFFF1F5F9)

    val InkPrimary = Color(0xFF0F172A)
    val InkSecondary = Color(0xFF475569)
    val InkMuted = Color(0xFF94A3B8)

    val BrandMint = Color(0xFF10B981)
    val BrandCyan = Color(0xFF06B6D4)
    val BrandDark = Color(0xFF047857)
    val BrandGradient = Brush.horizontalGradient(listOf(BrandMint, BrandCyan))

    val MintSoftBg = Color(0xFFECFDF5)
    val MintSoftBorder = Color(0xFFA7F3D0)
    val CyanSoftBg = Color(0xFFECFEFF)
    val CyanText = Color(0xFF0E7490)

    val GoldBg = Color(0xFFFFFBEB)
    val GoldBorder = Color(0xFFFDE68A)
    val GoldText = Color(0xFFB45309)

    val RoseBg = Color(0xFFFFF1F2)
    val RoseText = Color(0xFFBE123C)
    val RoseSolid = Color(0xFFE11D48)

    val WalletCardBrush = Brush.linearGradient(
        listOf(Color(0xFF0D1628), Color(0xFF10253A), Color(0xFF0D363E))
    )
}

val TouchLinkLightColorScheme = lightColorScheme(
    primary = TouchLinkColors.BrandMint,
    onPrimary = Color.White,
    primaryContainer = TouchLinkColors.MintSoftBg,
    onPrimaryContainer = TouchLinkColors.BrandDark,
    secondary = TouchLinkColors.BrandCyan,
    onSecondary = Color.White,
    secondaryContainer = TouchLinkColors.CyanSoftBg,
    onSecondaryContainer = TouchLinkColors.CyanText,
    background = TouchLinkColors.CanvasBg,
    onBackground = TouchLinkColors.InkPrimary,
    surface = TouchLinkColors.CardBg,
    onSurface = TouchLinkColors.InkPrimary,
    surfaceVariant = TouchLinkColors.SubtleBg,
    onSurfaceVariant = TouchLinkColors.InkSecondary,
    outline = TouchLinkColors.CardBorder,
    error = TouchLinkColors.RoseSolid,
    onError = Color.White,
)

fun statusLabelZh(status: String): String = when (status) {
    "published" -> "已上架"
    "succeeded" -> "已完成"
    "approved" -> "已验收"
    "running" -> "执行中"
    "queued" -> "排队待执行"
    "claimed" -> "已领取"
    "await_submit" -> "待确认反馈"
    "pending" -> "待审核"
    "human_intervention" -> "需人工处理"
    "failed" -> "执行失败"
    "rejected" -> "已驳回"
    "cancelled" -> "已取消"
    else -> status
}
