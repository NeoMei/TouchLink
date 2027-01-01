package com.touchlink.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.touchlink.android.R
import com.touchlink.android.a11y.ActionRecorder
import com.touchlink.android.model.BlueprintItem
import com.touchlink.android.model.BountyItem
import com.touchlink.android.model.ExecutionItem
import com.touchlink.android.model.WalletSummary
import com.touchlink.android.model.sanitizePlatformErrorMessage
import com.touchlink.android.net.AuthLoginResult
import com.touchlink.android.net.PlatformApiClient
import com.touchlink.android.net.PlatformAuthConfig
import com.touchlink.android.net.UniHubAccountCandidate
import com.touchlink.android.net.UniHubAuthStepResult
import com.touchlink.android.net.UniHubNativeMethods
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

fun fmtYuan(cents: Int): String = String.format(Locale.US, "¥%.2f", cents / 100.0)

@Composable
fun StatusPill(status: String) {
    val (bg, fg) = when (status) {
        "succeeded", "approved", "published" -> TouchLinkColors.MintSoftBg to TouchLinkColors.BrandDark
        "running", "queued", "claimed" -> TouchLinkColors.CyanSoftBg to TouchLinkColors.CyanText
        "await_submit", "pending", "human_intervention" -> TouchLinkColors.GoldBg to TouchLinkColors.GoldText
        "failed", "rejected" -> TouchLinkColors.RoseBg to TouchLinkColors.RoseText
        else -> TouchLinkColors.SubtleBg to TouchLinkColors.InkSecondary
    }
    Surface(color = bg, shape = RoundedCornerShape(999.dp)) {
        Text(
            text = statusLabelZh(status),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun TaskMarketTab(
    isSignedIn: Boolean,
    bounties: List<BountyItem>,
    scope: String,
    loading: Boolean,
    onScopeChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpenLogin: () -> Unit,
    onClaimAndRun: (BountyItem) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isSignedIn) {
            SignInPromptCard(onOpenLogin = onOpenLogin)
            return
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "全部", "private" to "私有 · 视频号", "marketplace" to "悬赏广场").forEach { (k, label) ->
                    FilterChip(
                        selected = scope == k,
                        onClick = { onScopeChange(k) },
                        label = { Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = TouchLinkColors.MintSoftBg,
                            selectedLabelColor = TouchLinkColors.BrandDark,
                            containerColor = TouchLinkColors.CardBg,
                            labelColor = TouchLinkColors.InkSecondary,
                        ),
                    )
                }
            }
            TextButton(onClick = onRefresh) {
                Text(
                    text = if (loading) "刷新中" else "刷新",
                    fontSize = 12.sp,
                    color = TouchLinkColors.BrandDark,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (bounties.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Image(
                        painter = painterResource(R.drawable.touchlink_logo),
                        contentDescription = "TouchLink",
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                    Text("当前分类暂无待领任务", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                    Text(
                        text = "可点击右上角刷新，或前往「发单/我的」发布新悬赏。",
                        fontSize = 12.sp,
                        color = TouchLinkColors.InkMuted,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(bounties, key = { it.id }) { b ->
                    val progress = if (b.quotaTotal > 0) (b.quotaClaimed.toFloat() / b.quotaTotal).coerceIn(0.05f, 1f) else 0f
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                        border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Surface(
                                            color = if (b.visibility == "public") TouchLinkColors.MintSoftBg else TouchLinkColors.CyanSoftBg,
                                            shape = RoundedCornerShape(999.dp),
                                        ) {
                                            Text(
                                                text = if (b.visibility == "public") "公开悬赏" else "私有任务",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (b.visibility == "public") TouchLinkColors.BrandDark else TouchLinkColors.CyanText,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                        Surface(color = TouchLinkColors.SubtleBg, shape = RoundedCornerShape(999.dp)) {
                                            Text(
                                                text = if (b.verifyMode == "auto") "自动秒结" else "人工验收",
                                                fontSize = 10.sp,
                                                color = TouchLinkColors.InkSecondary,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        text = b.title,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        color = TouchLinkColors.InkPrimary,
                                    )
                                }

                                Spacer(Modifier.width(8.dp))

                                Surface(
                                    color = if (b.rewardCents > 0) TouchLinkColors.GoldBg else TouchLinkColors.SubtleBg,
                                    border = BorderStroke(1.dp, if (b.rewardCents > 0) TouchLinkColors.GoldBorder else TouchLinkColors.CardBorder),
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalAlignment = Alignment.End,
                                    ) {
                                        Text(
                                            text = if (b.rewardCents > 0) fmtYuan(b.rewardCents) else "私有自用",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp,
                                            color = if (b.rewardCents > 0) TouchLinkColors.GoldText else TouchLinkColors.InkSecondary,
                                        )
                                    }
                                }
                            }

                            if (b.description.isNotBlank()) {
                                Text(b.description, fontSize = 12.sp, color = TouchLinkColors.InkSecondary, lineHeight = 18.sp)
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("剩余名额 ${b.remainingQuota}/${b.quotaTotal}", fontSize = 11.sp, color = TouchLinkColors.InkMuted)
                                    Text(b.blueprintName, fontSize = 11.sp, color = TouchLinkColors.InkMuted, maxLines = 1)
                                }
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(999.dp)),
                                    color = TouchLinkColors.BrandMint,
                                    trackColor = TouchLinkColors.SubtleBg,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (!b.deviceEligible && b.ineligibleReason.isNotBlank()) {
                                    Text("提示: ${b.ineligibleReason}", fontSize = 11.sp, color = TouchLinkColors.GoldText, modifier = Modifier.weight(1f))
                                } else {
                                    Text("本机已就绪，可立即执行", fontSize = 11.sp, color = TouchLinkColors.BrandDark)
                                }
                                Button(
                                    onClick = { onClaimAndRun(b) },
                                    enabled = b.remainingQuota > 0 && b.status == "published",
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                                ) {
                                    Text("领取并执行", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RecordStudioTab(
    isSignedIn: Boolean,
    a11yConnected: Boolean,
    uploading: Boolean,
    onOpenLogin: () -> Unit,
    onOpenA11ySettings: () -> Unit,
    onUploadRecording: (name: String, desc: String, visibility: String) -> Unit,
) {
    val isRecording by ActionRecorder.isRecording.collectAsState()
    val events by ActionRecorder.events.collectAsState()

    var taskName by remember { mutableStateOf("") }
    var visibility by remember { mutableStateOf("private") }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
            border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(
                        painter = painterResource(R.drawable.touchlink_logo),
                        contentDescription = "TouchLink",
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                    Column {
                        Text("示教录制工坊", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = TouchLinkColors.InkPrimary)
                        Text("示范操作一遍，自动编译为可复用、可悬赏任务", fontSize = 11.sp, color = TouchLinkColors.InkMuted)
                    }
                }

                if (!a11yConnected) {
                    OutlinedButton(
                        onClick = onOpenA11ySettings,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("请先开启 L2 无障碍服务以启用操作录制", fontSize = 12.sp)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                if (isRecording) ActionRecorder.stopRecording() else ActionRecorder.startRecording()
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRecording) TouchLinkColors.RoseSolid else TouchLinkColors.BrandMint
                            ),
                        ) {
                            Text(
                                text = if (isRecording) "停止录制 · 已记录 ${events.size} 步" else "开始示教录制",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (events.isNotEmpty() && !isRecording) {
                            OutlinedButton(
                                onClick = { ActionRecorder.clear() },
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text("清空", fontSize = 12.sp)
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { ActionRecorder.appendExtractStep("extract_text", "page_text") },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("+ 采集页面文本", fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = { ActionRecorder.appendExtractStep("clipboard_get", "clipboard_data") },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("+ 采集剪贴板", fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        // Recorded Steps List
        Card(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
            border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
        ) {
            if (events.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "点击「开始示教录制」后，切到微信或其他 App 正常操作一遍，每一步点击、输入、滑动都会自动整理在此处（密码框自动脱敏）。",
                        fontSize = 12.sp,
                        color = TouchLinkColors.InkMuted,
                        lineHeight = 19.sp,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(events) { idx, ev ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(TouchLinkColors.CanvasBg, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(TouchLinkColors.MintSoftBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("${idx + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = TouchLinkColors.BrandDark)
                                }
                                Column {
                                    Text(ev.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = TouchLinkColors.InkPrimary)
                                    Text(
                                        text = "${ev.op} · ${ev.pkg.substringAfterLast('.')} · (${ev.x},${ev.y})" +
                                            if (ev.isVariable) " · 变量 ${ev.varName}" else "",
                                        fontSize = 10.sp,
                                        color = if (ev.isVariable) TouchLinkColors.BrandDark else TouchLinkColors.InkMuted,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (ev.op == "set_text") {
                                    TextButton(onClick = { ActionRecorder.toggleVariable(idx) }) {
                                        Text(if (ev.isVariable) "取消变量" else "设为变量", fontSize = 11.sp)
                                    }
                                }
                                TextButton(onClick = { ActionRecorder.removeAt(idx) }) {
                                    Text("删除", fontSize = 11.sp, color = TouchLinkColors.RoseText)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Upload & Compile Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
            border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = taskName,
                    onValueChange = { taskName = it },
                    label = { Text("给录制的任务起个名字") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = visibility == "private",
                        onClick = { visibility = "private" },
                        label = { Text("私有自用", fontSize = 12.sp) },
                    )
                    FilterChip(
                        selected = visibility == "public",
                        onClick = { visibility = "public" },
                        label = { Text("公开模板（可发悬赏）", fontSize = 12.sp) },
                    )
                }
                if (!isSignedIn) {
                    Button(
                        onClick = onOpenLogin,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("登录灵指账号后上传任务")
                    }
                } else {
                    Button(
                        onClick = {
                            onUploadRecording(taskName.ifBlank { "手机录制任务" }, "", visibility)
                            taskName = ""
                        },
                        enabled = events.isNotEmpty() && !isRecording && !uploading,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                    ) {
                        Text(if (uploading) "上传编译中..." else "上传并编译为标准任务 (${events.size} 步)", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
fun MyTasksAndPublishTab(
    isSignedIn: Boolean,
    executions: List<ExecutionItem>,
    blueprints: List<BlueprintItem>,
    onOpenLogin: () -> Unit,
    onRefresh: () -> Unit,
    onStartExecution: (ExecutionItem) -> Unit,
    onSubmitFeedback: (ExecutionItem, String) -> Unit,
    onAbandonExecution: (ExecutionItem) -> Unit,
    onCreateBounty: (bpId: String, title: String, visibility: String, quota: Int, rewardCents: Int, hwBonusCents: Int) -> Unit,
) {
    var showPublishDialog by remember { mutableStateOf(false) }
    var feedbackTarget by remember { mutableStateOf<ExecutionItem?>(null) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isSignedIn) {
            SignInPromptCard(onOpenLogin = onOpenLogin)
            return
        }

        // Gradient Publish Bounty Banner
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(TouchLinkColors.BrandGradient)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("发布悬赏 · 众包执行", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text("选录制蓝图或模板设奖励金，让他人帮你跑", color = Color.White.copy(alpha = 0.88f), fontSize = 11.sp)
                }
                Button(
                    onClick = { showPublishDialog = true },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = TouchLinkColors.BrandDark,
                    ),
                ) {
                    Text("+ 发悬赏", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("我领取的任务 (${executions.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
            TextButton(onClick = onRefresh) {
                Text("刷新", fontSize = 12.sp, color = TouchLinkColors.BrandDark, fontWeight = FontWeight.SemiBold)
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (executions.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                        border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                    ) {
                        Text(
                            text = "还没有已领取的任务。去「任务广场」一键领取即可在本机执行并赚取奖励金。",
                            modifier = Modifier.padding(18.dp),
                            fontSize = 13.sp,
                            color = TouchLinkColors.InkMuted,
                        )
                    }
                }
            } else {
                items(executions, key = { it.id }) { ex ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                        border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                    ) {
                        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = ex.bountyTitle,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    color = TouchLinkColors.InkPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                StatusPill(ex.status)
                            }
                            Text(
                                text = "步数 ${ex.stepCount}/${ex.maxSteps}" +
                                    (if (ex.rewardCents > 0) " · 赏金 ${fmtYuan(ex.rewardCents)}" else "") +
                                    (if (ex.reviewStatus.isNotBlank()) " · 验收：${statusLabelZh(ex.reviewStatus)}" else ""),
                                fontSize = 12.sp,
                                color = TouchLinkColors.InkSecondary,
                            )
                            if (ex.errorMessage.isNotBlank()) {
                                Text("异常：${ex.errorMessage}", fontSize = 11.sp, color = TouchLinkColors.RoseText)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (ex.status in listOf("claimed", "failed", "human_intervention")) {
                                    Button(
                                        onClick = { onStartExecution(ex) },
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                                    ) {
                                        Text("立即执行", fontSize = 12.sp)
                                    }
                                }
                                if (ex.status in listOf("await_submit", "claimed", "succeeded") && ex.reviewStatus.isBlank()) {
                                    Button(
                                        onClick = { feedbackTarget = ex },
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandCyan),
                                    ) {
                                        Text("确认并提交反馈", fontSize = 12.sp)
                                    }
                                }
                                if (ex.status in listOf("claimed", "failed")) {
                                    OutlinedButton(
                                        onClick = { onAbandonExecution(ex) },
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text("放弃", fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPublishDialog) {
        PublishBountyDialog(
            blueprints = blueprints,
            onDismiss = { showPublishDialog = false },
            onPublish = { bpId, title, vis, quota, rewardCents, hwBonus ->
                onCreateBounty(bpId, title, vis, quota, rewardCents, hwBonus)
                showPublishDialog = false
            },
        )
    }

    feedbackTarget?.let { ex ->
        var note by remember(ex.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { feedbackTarget = null },
            containerColor = TouchLinkColors.CardBg,
            title = { Text("确认并反馈任务结果", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(ex.bountyTitle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TouchLinkColors.InkPrimary)
                    Text("采集到的结构化结果预览：", fontSize = 11.sp, color = TouchLinkColors.InkMuted)
                    Text(
                        text = ex.outputResultJson.take(1200),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = TouchLinkColors.InkPrimary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TouchLinkColors.CanvasBg, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                    )
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = { Text("执行备注（选填）") },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onSubmitFeedback(ex, note)
                        feedbackTarget = null
                    },
                    shape = RoundedCornerShape(10.dp),
                ) { Text("确认提交反馈") }
            },
            dismissButton = {
                TextButton(onClick = { feedbackTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
fun WalletAndAccountCard(
    isSignedIn: Boolean,
    userDisplayName: String,
    userRole: String,
    wallet: WalletSummary,
    hasUniHubToken: Boolean,
    isAuthExpired: Boolean = false,
    onOpenLogin: () -> Unit,
    onLogout: () -> Unit,
    onClaimRewards: () -> Unit,
    onOpenStore: (category: String) -> Unit,
) {
    var confirmLogout by remember(isSignedIn, userDisplayName) { mutableStateOf(false) }
    if (isSignedIn && confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            containerColor = TouchLinkColors.CardBg,
            title = { Text("退出灵指个人账号？") },
            text = { Text("将清除本机的个人登录和个人微信核验信息。受管客服微信的绑定单独保留。") },
            confirmButton = {
                TextButton(onClick = {
                    if (confirmLogout) {
                        confirmLogout = false
                        onLogout()
                    }
                }) { Text("确认退出", color = TouchLinkColors.RoseSolid) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogout = false }) { Text("取消") }
            },
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(TouchLinkColors.WalletCardBrush)
            .padding(18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(
                        painter = painterResource(R.drawable.touchlink_logo),
                        contentDescription = "TouchLink",
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                    Column {
                        Text(
                            text = if (isSignedIn) userDisplayName else "未登录灵指账号",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            color = Color.White,
                        )
                        Text(
                            text = when {
                                isSignedIn && isAuthExpired -> "灵指登录已过期 · 请重新登录"
                                isSignedIn -> {
                                    if (hasUniHubToken) "灵指账号 · 余额实时同步" else "本地体验模式 ($userRole)"
                                }
                                else -> "登录后自动绑定手机、抢悬赏领赏金"
                            },
                            fontSize = 11.sp,
                            color = if (isSignedIn && isAuthExpired) Color(0xFFFCD34D) else Color(0xFFA7F3D0),
                        )
                    }
                }
                if (isSignedIn) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (isAuthExpired) {
                            Button(
                                onClick = onOpenLogin,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                            ) {
                                Text("重新登录", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        TextButton(onClick = { confirmLogout = true }) {
                            Text("退出", fontSize = 12.sp, color = Color.White.copy(alpha = 0.75f))
                        }
                    }
                } else {
                    Button(
                        onClick = onOpenLogin,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                    ) {
                        Text("登录", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (isSignedIn) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    WalletStat("任务金", fmtYuan(wallet.availableCents), Color(0xFF34F0AA))
                    WalletStat("AI Token", fmtTokensCompact(wallet.tokenCredits), Color(0xFF67E8F9))
                    WalletStat("待领赏金", fmtYuan(wallet.pendingClaimCents), Color(0xFFFCD34D))
                }

                if (wallet.pendingClaimCents > 0) {
                    Button(
                        onClick = onClaimRewards,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                    ) {
                        Text("一键领取奖励金 (${fmtYuan(wallet.pendingClaimCents)})", fontWeight = FontWeight.Bold)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { onOpenStore("bounty_fund") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = TouchLinkColors.InkPrimary),
                    ) {
                        Text("充任务金", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = { onOpenStore("ai_token") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                    ) {
                        Text("买 Token", fontSize = 11.5.sp, color = Color.White)
                    }
                    OutlinedButton(
                        onClick = { onOpenStore("hardware") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                    ) {
                        Text("买硬件", fontSize = 11.5.sp, color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun WalletStat(label: String, value: String, color: Color) {
    Column {
        Text(label, fontSize = 11.sp, color = Color.White.copy(alpha = 0.65f))
        Text(value, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = color)
    }
}

@Composable
private fun SignInPromptCard(onOpenLogin: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
        border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
    ) {
        Column(
            Modifier.padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.touchlink_logo),
                contentDescription = "TouchLink",
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp)),
            )
            Text("登录灵指 · 开启任务网络", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TouchLinkColors.InkPrimary)
            Text(
                text = "登录后自动绑定本机设备，一键运行微信视频号归档、抢公开悬赏单、录制上传任务并领取奖励金。",
                fontSize = 12.sp,
                color = TouchLinkColors.InkSecondary,
                lineHeight = 18.sp,
            )
            Button(
                onClick = onOpenLogin,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
            ) {
                Text("登录灵指账号 / 快速体验", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun UniHubLoginDialog(
    apiClient: PlatformApiClient,
    authConfig: PlatformAuthConfig?,
    defaultOrigin: String,
    defaultAppId: String,
    initialIdentifier: String = "",
    busy: Boolean,
    errorText: String,
    onDismiss: () -> Unit,
    onAuthCompleted: (origin: String, appId: String, result: AuthLoginResult) -> Unit,
    onDevLogin: (username: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val origin = authConfig?.unihubOrigin?.ifBlank { defaultOrigin } ?: defaultOrigin
    val appId = com.touchlink.android.model.appForAuthority(
        origin, authConfig?.unihubAppId?.ifBlank { defaultAppId } ?: defaultAppId,
    )

    var methods by remember { mutableStateOf(UniHubNativeMethods()) }
    // Primary mode: "code" (验证码登录 - UniHub recommended default), "password" (密码登录), "register" (验证码注册)
    var authMode by remember { mutableStateOf("code") }
    var idType by remember { mutableStateOf("email") }
    var identifier by remember { mutableStateOf(initialIdentifier) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }

    var verifyCode by remember { mutableStateOf("") }
    var verificationId by remember { mutableStateOf("") }
    var sentTargetKey by remember { mutableStateOf("") }
    var codeRequirePassword by remember { mutableStateOf(false) }
    var resendCountdown by remember { mutableStateOf(0) }
    var statusNotice by remember { mutableStateOf("") }
    var localErr by remember { mutableStateOf("") }
    var localBusy by remember { mutableStateOf(false) }

    // Post-verify challenges (MFA or Multi-Account picker)
    var mfaAuthId by remember { mutableStateOf("") }
    var mfaFactors by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedMfaFactor by remember { mutableStateOf("Totp") }
    var mfaCode by remember { mutableStateOf("") }

    var accountAuthId by remember { mutableStateOf("") }
    var accountCandidates by remember { mutableStateOf<List<UniHubAccountCandidate>>(emptyList()) }
    var selectedAccountId by remember { mutableStateOf("") }

    var devUser by remember { mutableStateOf("demo_admin") }

    val effectiveBusy = busy || localBusy
    val effectiveError = localErr.ifBlank { errorText }

    LaunchedEffect(origin, appId) {
        if (origin.isNotBlank() && appId.isNotBlank()) {
            runCatching { apiClient.fetchUniHubNativeMethods(origin, appId) }
                .onSuccess { fetched ->
                    methods = fetched
                    val allowedIds = fetched.signInMethods.map { it.identifier }
                    if (allowedIds.isNotEmpty() && idType !in allowedIds) {
                        idType = allowedIds.first()
                    }
                    val curMethod = fetched.signInMethods.firstOrNull { it.identifier == idType }
                    if (authMode == "code" && curMethod?.verificationCode == false && curMethod.password) {
                        authMode = "password"
                    }
                }
        }
    }

    LaunchedEffect(resendCountdown) {
        if (resendCountdown > 0) {
            delay(1_000L)
            resendCountdown = (resendCountdown - 1).coerceAtLeast(0)
        }
    }

    fun handleStepOutcome(step: UniHubAuthStepResult) {
        when (step) {
            is UniHubAuthStepResult.Completed -> {
                mfaAuthId = ""
                accountAuthId = ""
                onAuthCompleted(origin, appId, step.auth)
            }
            is UniHubAuthStepResult.MfaRequired -> {
                mfaAuthId = step.authorizationId
                mfaFactors = step.factors
                selectedMfaFactor = step.factors.firstOrNull() ?: "Totp"
                mfaCode = ""
                statusNotice = "请输入两步验证码完成身份核验"
            }
            is UniHubAuthStepResult.AccountSelectionRequired -> {
                mfaAuthId = ""
                accountAuthId = step.authorizationId
                accountCandidates = step.accounts
                selectedAccountId = step.accounts.firstOrNull { it.kind == "personal" }?.id
                    ?: step.accounts.firstOrNull()?.id.orEmpty()
                statusNotice = "请选择本次登录使用的账户主体"
            }
        }
    }

    val availableIdTypes: List<Pair<String, String>> = remember(methods, authMode) {
        val rawIds = if (authMode == "register") {
            methods.signUpIdentifiers
        } else {
            methods.signInMethods
                .filter { m -> if (authMode == "code") m.verificationCode else m.password }
                .map { it.identifier }
                .ifEmpty { methods.signInMethods.map { it.identifier } }
        }
        rawIds.mapNotNull { id ->
            when (id) {
                "email" -> "email" to "邮箱账号"
                "phone" -> "phone" to "手机号"
                "username" -> "username" to "用户名"
                else -> null
            }
        }.ifEmpty { listOf("email" to "邮箱账号", "phone" to "手机号") }
    }

    LaunchedEffect(availableIdTypes) {
        if (availableIdTypes.none { it.first == idType }) {
            idType = availableIdTypes.first().first
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TouchLinkColors.CardBg,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Image(
                    painter = painterResource(R.drawable.touchlink_logo),
                    contentDescription = "TouchLink",
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
                Column {
                    Text(
                        text = when {
                            mfaAuthId.isNotBlank() -> "两步验证"
                            accountAuthId.isNotBlank() -> "选择登录账户"
                            authMode == "register" -> "注册灵指账号"
                            else -> "登录灵指账号"
                        },
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                    )
                    Text(
                        text = "统一账号 · 支持邮箱 / 手机验证码免密登录",
                        fontSize = 11.sp,
                        color = TouchLinkColors.InkSecondary,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (mfaAuthId.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        mfaFactors.forEach { factor ->
                            val label = if (factor.equals("BackupCode", ignoreCase = true)) "备用恢复码" else "动态口令 (TOTP)"
                            FilterChip(
                                selected = selectedMfaFactor == factor,
                                onClick = { selectedMfaFactor = factor },
                                label = { Text(label, fontSize = 11.sp) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = mfaCode,
                        onValueChange = { mfaCode = it; localErr = "" },
                        label = { Text(if (selectedMfaFactor.equals("BackupCode", true)) "恢复码" else "6 位动态验证码") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (selectedMfaFactor.equals("BackupCode", true)) KeyboardType.Ascii else KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { mfaAuthId = ""; localErr = ""; statusNotice = "" },
                            enabled = !effectiveBusy,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("返回")
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    localBusy = true
                                    localErr = ""
                                    runCatching {
                                        apiClient.submitUniHubMfaStep(origin, appId, mfaAuthId, selectedMfaFactor, mfaCode)
                                    }.onSuccess { step ->
                                        handleStepOutcome(step)
                                    }.onFailure { err ->
                                        localErr = sanitizePlatformErrorMessage(err.message).ifBlank { "两步验证失败，请重试" }
                                    }
                                    localBusy = false
                                }
                            },
                            enabled = !effectiveBusy && mfaCode.trim().length >= 4,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(if (effectiveBusy) "验证中..." else "确认验证")
                        }
                    }
                } else if (accountAuthId.isNotBlank()) {
                    accountCandidates.forEach { acc ->
                        val selected = selectedAccountId == acc.id
                        val kindLabel = if (acc.kind == "enterprise") "企业账户" else "个人账户"
                        Surface(
                            onClick = { selectedAccountId = acc.id },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) TouchLinkColors.MintSoftBg else TouchLinkColors.SubtleBg,
                            border = BorderStroke(
                                1.dp,
                                if (selected) TouchLinkColors.BrandMint else TouchLinkColors.CardBorder,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(acc.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = TouchLinkColors.InkPrimary)
                                Text(kindLabel, fontSize = 11.sp, color = TouchLinkColors.BrandDark)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { accountAuthId = ""; localErr = ""; statusNotice = "" },
                            enabled = !effectiveBusy,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("返回")
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    localBusy = true
                                    localErr = ""
                                    runCatching {
                                        apiClient.authorizeUniHubAccount(origin, appId, accountAuthId, selectedAccountId)
                                    }.onSuccess { auth ->
                                        onAuthCompleted(origin, appId, auth)
                                    }.onFailure { err ->
                                        localErr = sanitizePlatformErrorMessage(err.message).ifBlank { "账户授权失败，请重试" }
                                    }
                                    localBusy = false
                                }
                            },
                            enabled = !effectiveBusy && selectedAccountId.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(if (effectiveBusy) "授权中..." else "确认登录")
                        }
                    }
                } else if (authConfig?.unihubEnabled == true || origin.isNotBlank()) {
                    // Mode Switcher: 验证码登录 (default) | 密码登录 | 注册账号
                    val modeTabs = buildList {
                        add("code" to "验证码登录")
                        add("password" to "密码登录")
                        if (methods.signUpEnabled) add("register" to "注册账号")
                    }
                    Surface(
                        color = TouchLinkColors.SubtleBg,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            modeTabs.forEach { (modeKey, modeLabel) ->
                                val selected = authMode == modeKey
                                Surface(
                                    onClick = {
                                        if (authMode != modeKey) {
                                            authMode = modeKey
                                            localErr = ""
                                            statusNotice = ""
                                            verificationId = ""
                                            verifyCode = ""
                                        }
                                    },
                                    color = if (selected) TouchLinkColors.CardBg else Color.Transparent,
                                    shape = RoundedCornerShape(9.dp),
                                    shadowElevation = if (selected) 1.dp else 0.dp,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(vertical = 7.dp),
                                    ) {
                                        Text(
                                            text = modeLabel,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) TouchLinkColors.BrandDark else TouchLinkColors.InkSecondary,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Identifier Type Chips (邮箱账号 | 手机号)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        availableIdTypes.forEach { (k, lbl) ->
                            FilterChip(
                                selected = idType == k,
                                onClick = {
                                    if (idType != k) {
                                        idType = k
                                        localErr = ""
                                        verificationId = ""
                                    }
                                },
                                label = { Text(lbl, fontSize = 11.5.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = TouchLinkColors.MintSoftBg,
                                    selectedLabelColor = TouchLinkColors.BrandDark,
                                ),
                            )
                        }
                    }

                    OutlinedTextField(
                        value = identifier,
                        onValueChange = { next ->
                            identifier = next
                            localErr = ""
                            if (next.contains("@") && idType == "phone" && availableIdTypes.any { it.first == "email" }) {
                                idType = "email"
                            }
                        },
                        label = {
                            Text(
                                when (idType) {
                                    "phone" -> "手机号"
                                    "username" -> "用户名"
                                    else -> "邮箱账号"
                                }
                            )
                        },
                        placeholder = {
                            Text(
                                when (idType) {
                                    "phone" -> "请输入手机号"
                                    "username" -> "请输入用户名"
                                    else -> "name@example.com"
                                },
                                fontSize = 12.sp,
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = when (idType) {
                                "phone" -> KeyboardType.Phone
                                "email" -> KeyboardType.Email
                                else -> KeyboardType.Ascii
                            },
                            imeAction = ImeAction.Next,
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (authMode == "code" || authMode == "register") {
                        val intent = if (authMode == "register") "register" else "login"
                        val currentTargetKey = "$intent:$idType:${identifier.trim().lowercase(Locale.ROOT)}"
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedTextField(
                                value = verifyCode,
                                onValueChange = { raw ->
                                    verifyCode = raw.filter { it.isDigit() }.take(8)
                                    localErr = ""
                                },
                                label = { Text("验证码") },
                                placeholder = { Text("6 位验证码", fontSize = 12.sp) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = if (authMode == "register") ImeAction.Next else ImeAction.Done,
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        localBusy = true
                                        localErr = ""
                                        statusNotice = ""
                                        val cleanId = identifier.trim()
                                        runCatching {
                                            if (verificationId.isNotBlank() && sentTargetKey == currentTargetKey) {
                                                val waitSec = apiClient.resendUniHubVerifyCode(origin, appId, verificationId)
                                                resendCountdown = waitSec
                                            } else {
                                                val sent = apiClient.sendUniHubVerifyCodeEx(
                                                    unihubOrigin = origin,
                                                    unihubAppId = appId,
                                                    identifierType = idType,
                                                    identifier = cleanId,
                                                    intent = intent,
                                                )
                                                verificationId = sent.verificationId
                                                sentTargetKey = currentTargetKey
                                                codeRequirePassword = sent.requirePassword
                                                resendCountdown = sent.resendAfterSec
                                            }
                                        }.onSuccess {
                                            val channelZh = if (idType == "phone") "手机短信" else "邮箱"
                                            statusNotice = "验证码已发送至 $cleanId，请查收$channelZh"
                                        }.onFailure { err ->
                                            localErr = sanitizePlatformErrorMessage(err.message).ifBlank { "发送验证码失败，请检查账号格式" }
                                        }
                                        localBusy = false
                                    }
                                },
                                enabled = !effectiveBusy && identifier.trim().length >= 3 && resendCountdown == 0,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.padding(top = 6.dp),
                            ) {
                                Text(
                                    text = when {
                                        resendCountdown > 0 -> "${resendCountdown}s 后重发"
                                        verificationId.isNotBlank() && sentTargetKey == currentTargetKey -> "重新发送"
                                        else -> "获取验证码"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    val needPasswordInput =
                        authMode == "password" ||
                            (authMode == "register" && (methods.signUpRequirePassword || codeRequirePassword)) ||
                            (authMode == "code" && codeRequirePassword)

                    if (needPasswordInput) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it; localErr = "" },
                            label = {
                                Text(
                                    if (authMode == "register") "设置密码（至少 ${methods.passwordMinLength} 位）"
                                    else "密码"
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                            trailingIcon = {
                                TextButton(onClick = { showPassword = !showPassword }) {
                                    Text(if (showPassword) "隐藏" else "显示", fontSize = 11.5.sp)
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (authMode == "password") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = {
                                    authMode = "code"
                                    localErr = ""
                                    statusNotice = "无需记住密码，点击「获取验证码」即可直接登录"
                                },
                            ) {
                                Text("忘记密码？改用验证码免密登录", fontSize = 11.5.sp, color = TouchLinkColors.BrandDark)
                            }
                        }
                    }

                    if (statusNotice.isNotBlank()) {
                        Surface(
                            color = TouchLinkColors.MintSoftBg,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = statusNotice,
                                fontSize = 11.5.sp,
                                color = TouchLinkColors.BrandDark,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }

                    val canSubmit = !effectiveBusy &&
                        origin.isNotBlank() &&
                        appId.isNotBlank() &&
                        identifier.trim().length >= 2 &&
                        when (authMode) {
                            "password" -> password.isNotBlank()
                            "register" -> verificationId.isNotBlank() &&
                                verifyCode.trim().length >= 4 &&
                                (!needPasswordInput || password.length >= methods.passwordMinLength)
                            else -> verificationId.isNotBlank() &&
                                verifyCode.trim().length >= 4 &&
                                (!needPasswordInput || password.isNotBlank())
                        }

                    Button(
                        onClick = {
                            scope.launch {
                                localBusy = true
                                localErr = ""
                                runCatching {
                                    if (authMode == "password") {
                                        apiClient.loginWithUniHubPasswordStep(
                                            unihubOrigin = origin,
                                            unihubAppId = appId,
                                            identifierType = idType,
                                            identifier = identifier.trim(),
                                            password = password,
                                        )
                                    } else {
                                        apiClient.verifyUniHubCodeStep(
                                            unihubOrigin = origin,
                                            unihubAppId = appId,
                                            verificationId = verificationId,
                                            code = verifyCode.trim(),
                                            password = if (needPasswordInput) password else "",
                                        )
                                    }
                                }.onSuccess { step ->
                                    handleStepOutcome(step)
                                }.onFailure { err ->
                                    localErr = sanitizePlatformErrorMessage(err.message).ifBlank {
                                        if (authMode == "password") "登录失败，请核对账号密码或改用验证码登录"
                                        else "验证码核验失败，请检查验证码是否正确"
                                    }
                                }
                                localBusy = false
                            }
                        },
                        enabled = canSubmit,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            when {
                                effectiveBusy -> "正在验证身份..."
                                authMode == "register" -> "注册并登录灵指"
                                authMode == "code" -> "验证码登录并绑定本机"
                                else -> "登录灵指并绑定本机"
                            }
                        )
                    }
                }

                if (authConfig == null || authConfig.devLoginEnabled) {
                    Spacer(Modifier.height(4.dp))
                    Text("本地快捷体验", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                    OutlinedTextField(value = devUser, onValueChange = { devUser = it }, label = { Text("体验用户名") }, singleLine = true, shape = RoundedCornerShape(12.dp))
                    OutlinedButton(
                        onClick = { onDevLogin(devUser.ifBlank { "demo_admin" }) },
                        enabled = !effectiveBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("一键体验登录（自动绑定本机）")
                    }
                }

                if (effectiveError.isNotBlank()) {
                    Text(effectiveError, fontSize = 12.sp, color = TouchLinkColors.RoseText)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun PublishBountyDialog(
    blueprints: List<BlueprintItem>,
    onDismiss: () -> Unit,
    onPublish: (bpId: String, title: String, visibility: String, quota: Int, rewardCents: Int, hwBonusCents: Int) -> Unit,
) {
    var selectedBpIdx by remember { mutableStateOf(0) }
    val bp = blueprints.getOrNull(selectedBpIdx)
    var title by remember { mutableStateOf(bp?.name?.let { "$it · 悬赏单" } ?: "自定义任务悬赏") }
    var visibility by remember { mutableStateOf("public") }
    var quota by remember { mutableStateOf("1") }
    var rewardYuan by remember { mutableStateOf("3.0") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TouchLinkColors.CardBg,
        title = { Text("发布悬赏任务", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (blueprints.isEmpty()) {
                    Text("暂无可用蓝图，请先录制或刷新。", fontSize = 12.sp, color = TouchLinkColors.RoseText)
                } else {
                    Text("选择任务蓝图：", fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                    blueprints.take(6).forEachIndexed { idx, item ->
                        FilterChip(
                            selected = idx == selectedBpIdx,
                            onClick = {
                                selectedBpIdx = idx
                                title = "${item.name} · 悬赏"
                            },
                            label = { Text(item.name, fontSize = 11.sp, maxLines = 1) },
                        )
                    }
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("悬赏标题") }, singleLine = true, shape = RoundedCornerShape(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = visibility == "public", onClick = { visibility = "public" }, label = { Text("公开悬赏", fontSize = 12.sp) })
                        FilterChip(selected = visibility == "private", onClick = { visibility = "private" }, label = { Text("私有任务", fontSize = 12.sp) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = quota,
                            onValueChange = { quota = it.filter { c -> c.isDigit() } },
                            label = { Text("份数") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = rewardYuan,
                            onValueChange = { rewardYuan = it },
                            label = { Text("赏金(元)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = bp != null && title.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
                onClick = {
                    val q = quota.toIntOrNull()?.coerceIn(1, 100) ?: 1
                    val r = ((rewardYuan.toDoubleOrNull() ?: 0.0) * 100).toInt().coerceAtLeast(0)
                    onPublish(bp!!.id, title.trim(), visibility, q, r, 0)
                },
            ) { Text("托管赏金并发布") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
