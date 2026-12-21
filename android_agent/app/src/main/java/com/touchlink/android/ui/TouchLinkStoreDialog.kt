package com.touchlink.android.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.touchlink.android.model.StoreCheckoutResult
import com.touchlink.android.model.StoreSkuItem
import com.touchlink.android.model.sanitizePlatformErrorMessage
import com.touchlink.android.net.PlatformApiClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun renderQrBitmap(content: String, sizePx: Int = 460): Bitmap? = runCatching {
    val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    for (x in 0 until sizePx) {
        for (y in 0 until sizePx) {
            bmp.setPixel(x, y, if (matrix[x, y]) 0xFF0F172A.toInt() else 0xFFFFFFFF.toInt())
        }
    }
    bmp
}.getOrNull()

fun fmtTokensCompact(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format("%.2fM", tokens / 1_000_000.0)
    tokens >= 10_000 -> String.format("%.1f万", tokens / 10_000.0)
    else -> tokens.toString()
}

@Composable
fun TouchLinkStoreDialog(
    apiClient: PlatformApiClient,
    isSignedIn: Boolean,
    initialCategory: String = "bounty_fund",
    onRequireLogin: () -> Unit,
    onPaidSuccess: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var activeTab by remember(initialCategory) { mutableStateOf(initialCategory) }
    var catalog by remember { mutableStateOf<List<StoreSkuItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var errText by remember { mutableStateOf("") }

    var selectedSku by remember { mutableStateOf<StoreSkuItem?>(null) }
    var provider by remember { mutableStateOf("wechat") }
    var shipName by remember { mutableStateOf("") }
    var shipPhone by remember { mutableStateOf("") }
    var shipAddress by remember { mutableStateOf("") }
    var creatingOrder by remember { mutableStateOf(false) }
    var activeCheckout by remember { mutableStateOf<StoreCheckoutResult?>(null) }

    LaunchedEffect(Unit) {
        loading = true
        runCatching { catalog = apiClient.fetchStoreCatalog() }
            .onFailure { errText = "加载商品卡失败：${sanitizePlatformErrorMessage(it.message).ifBlank { "网络异常" }}" }
        loading = false
    }

    LaunchedEffect(activeCheckout?.orderId) {
        val ck = activeCheckout ?: return@LaunchedEffect
        repeat(60) {
            delay(2500L)
            val paid = runCatching { apiClient.pollStoreOrder(ck.orderId) }.getOrDefault(false)
            if (paid) {
                onPaidSuccess("「${ck.title}」支付成功，已实时入账！")
                return@LaunchedEffect
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TouchLinkColors.CardBg,
        title = {
            Column {
                Text(
                    text = when {
                        activeCheckout != null -> "站内扫码支付"
                        selectedSku != null -> "确认订单"
                        else -> "灵指官方商城与充值"
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = TouchLinkColors.InkPrimary,
                )
                Text(
                    text = "任务金 / AI Token / 官方硬件 · 全程站内直购不跳转",
                    fontSize = 11.sp,
                    color = TouchLinkColors.InkMuted,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (activeCheckout != null) {
                    val ck = activeCheckout!!
                    val qrBmp = remember(ck.codeUrl) { renderQrBitmap(ck.codeUrl) }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = TouchLinkColors.CanvasBg,
                        border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(ck.title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                            Text(fmtYuan(ck.totalCents), fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, color = TouchLinkColors.BrandDark)
                            if (qrBmp != null) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color.White,
                                    border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                                ) {
                                    Image(
                                        bitmap = qrBmp.asImageBitmap(),
                                        contentDescription = "支付二维码",
                                        modifier = Modifier
                                            .size(200.dp)
                                            .padding(8.dp),
                                    )
                                }
                            }
                            Text(
                                text = "请使用${if (ck.provider == "alipay") "支付宝" else "微信"}扫码完成支付，付款后自动入账",
                                fontSize = 11.5.sp,
                                color = TouchLinkColors.InkSecondary,
                            )
                            Text("订单号：${ck.orderNo}", fontSize = 10.sp, color = TouchLinkColors.InkMuted)
                            if (ck.canDevComplete) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            runCatching { apiClient.devCompleteStoreOrder(ck.orderId) }
                                                .onSuccess { if (it) onPaidSuccess("「${ck.title}」模拟支付成功，已入账！") }
                                                .onFailure { errText = sanitizePlatformErrorMessage(it.message).ifBlank { "模拟支付失败" } }
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                                ) {
                                    Text("模拟支付成功 (Dev)", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                } else if (selectedSku != null) {
                    val sku = selectedSku!!
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = TouchLinkColors.MintSoftBg,
                        border = BorderStroke(1.dp, TouchLinkColors.MintSoftBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(sku.name, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                                Text(fmtYuan(sku.priceCents), fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = TouchLinkColors.BrandDark)
                            }
                            Text(sku.highlight, fontSize = 12.sp, color = TouchLinkColors.BrandDark)
                            Text(sku.description, fontSize = 11.sp, color = TouchLinkColors.InkSecondary)
                        }
                    }

                    if (sku.requiresShipping) {
                        Text("硬件快递收货信息（顺丰包邮）：", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TouchLinkColors.InkPrimary)
                        OutlinedTextField(
                            value = shipName,
                            onValueChange = { shipName = it },
                            label = { Text("收货人姓名 *") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = shipPhone,
                            onValueChange = { shipPhone = it },
                            label = { Text("联系手机号 *") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = shipAddress,
                            onValueChange = { shipAddress = it },
                            label = { Text("省市区与详细收货地址 *") },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Text("支付方式：", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TouchLinkColors.InkPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = provider == "wechat",
                            onClick = { provider = "wechat" },
                            label = { Text("微信支付", fontSize = 12.sp) },
                        )
                        FilterChip(
                            selected = provider == "alipay",
                            onClick = { provider = "alipay" },
                            label = { Text("支付宝", fontSize = 12.sp) },
                        )
                    }

                    if (errText.isNotBlank()) {
                        Text(errText, fontSize = 12.sp, color = TouchLinkColors.RoseText)
                    }
                } else {
                    // 4-Category Product Cards
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(
                            "service_sub" to "官方服务",
                            "bounty_fund" to "任务金",
                            "ai_token" to "Token",
                            "hardware" to "买硬件",
                        ).forEach { (id, label) ->
                            FilterChip(
                                selected = activeTab == id,
                                onClick = { activeTab = id },
                                label = { Text(label, fontSize = 11.sp) },
                            )
                        }
                    }

                    if (loading) {
                        Text("正在加载商品卡...", fontSize = 12.sp, color = TouchLinkColors.InkMuted)
                    } else if (errText.isNotBlank()) {
                        Text(errText, fontSize = 12.sp, color = TouchLinkColors.RoseText)
                    } else {
                        catalog.filter { it.category == activeTab }.forEach { sku ->
                            val recommended = sku.badge == "推荐" || sku.badge == "热销"
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = if (recommended) TouchLinkColors.MintSoftBg else TouchLinkColors.CanvasBg,
                                border = BorderStroke(
                                    1.dp,
                                    if (recommended) TouchLinkColors.BrandMint else TouchLinkColors.CardBorder,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        errText = ""
                                        if (!isSignedIn) {
                                            onRequireLogin()
                                        } else {
                                            selectedSku = sku
                                        }
                                    },
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(sku.name, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            if (sku.badge.isNotBlank()) {
                                                Box(
                                                    modifier = Modifier
                                                        .background(
                                                            if (recommended) TouchLinkColors.BrandMint else TouchLinkColors.SubtleBg,
                                                            RoundedCornerShape(999.dp),
                                                        )
                                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        sku.badge,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (recommended) Color.White else TouchLinkColors.InkSecondary,
                                                    )
                                                }
                                            }
                                            Text(
                                                fmtYuan(sku.priceCents),
                                                fontWeight = FontWeight.ExtraBold,
                                                fontSize = 15.sp,
                                                color = TouchLinkColors.BrandDark,
                                            )
                                        }
                                    }
                                    Text(sku.highlight, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TouchLinkColors.BrandDark)
                                    Text(sku.description, fontSize = 11.sp, color = TouchLinkColors.InkSecondary, lineHeight = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                activeCheckout != null -> {
                    OutlinedButton(
                        onClick = {
                            val ck = activeCheckout ?: return@OutlinedButton
                            scope.launch {
                                val paid = runCatching { apiClient.pollStoreOrder(ck.orderId) }.getOrDefault(false)
                                if (paid) onPaidSuccess("「${ck.title}」支付成功，已入账！")
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("刷新支付状态") }
                }
                selectedSku != null -> {
                    val sku = selectedSku!!
                    Button(
                        enabled = !creatingOrder,
                        onClick = {
                            errText = ""
                            if (sku.requiresShipping && (shipName.isBlank() || shipPhone.isBlank() || shipAddress.isBlank())) {
                                errText = "请完整填写收货人、手机号和收货地址"
                                return@Button
                            }
                            scope.launch {
                                creatingOrder = true
                                runCatching {
                                    apiClient.createStoreOrder(
                                        skuId = sku.skuId,
                                        provider = provider,
                                        shipName = shipName,
                                        shipPhone = shipPhone,
                                        shipAddress = shipAddress,
                                    )
                                }.onSuccess {
                                    activeCheckout = it
                                }.onFailure {
                                    errText = sanitizePlatformErrorMessage(it.message).ifBlank { "生成支付码失败" }
                                }
                                creatingOrder = false
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                    ) {
                        Text(if (creatingOrder) "生成中..." else "站内支付 ${fmtYuan(sku.priceCents)}")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    when {
                        activeCheckout != null -> activeCheckout = null
                        selectedSku != null -> {
                            selectedSku = null
                            errText = ""
                        }
                        else -> onDismiss()
                    }
                }
            ) {
                Text(if (selectedSku != null || activeCheckout != null) "返回商品卡" else "关闭", color = TouchLinkColors.InkSecondary)
            }
        },
    )
}
