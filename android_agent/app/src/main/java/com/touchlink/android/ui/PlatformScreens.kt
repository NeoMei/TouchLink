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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.touchlink.android.R
import com.touchlink.android.a11y.ActionRecorder
import com.touchlink.android.model.BlueprintItem
import com.touchlink.android.model.BountyItem
import com.touchlink.android.model.ExecutionItem
import com.touchlink.android.model.WalletSummary
import com.touchlink.android.net.PlatformAuthConfig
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
                        Text("登录 UniHub 后上传任务")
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
    // Sleek dark-jewel card floating on porcelain light page (high-contrast executive finish)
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(
                        painter = painterResource(R.drawable.touchlink_logo),
                        contentDescription = "TouchLink",
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                    Column {
                        Text(
                            text = if (isSignedIn) userDisplayName else "未登录 UniHub 账号",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = Color.White,
                        )
                        Text(
                            text = when {
                                isSignedIn && isAuthExpired -> "个人平台登录已过期 · 请重新登录"
                                isSignedIn -> {
                                    if (hasUniHubToken) "UniHub 统一账号 · 余额实时同步" else "本地体验模式 ($userRole)"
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
                        TextButton(onClick = onLogout) {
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
            Text("登录 UniHub · 开启灵指任务网络", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TouchLinkColors.InkPrimary)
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
                Text("使用 UniHub 登录 / 快速体验", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun UniHubLoginDialog(
    authConfig: PlatformAuthConfig?,
    defaultOrigin: String,
    defaultAppId: String,
    busy: Boolean,
    errorText: String,
    onDismiss: () -> Unit,
    onUniHubPasswordLogin: (origin: String, appId: String, idType: String, identifier: String, password: String) -> Unit,
    onDevLogin: (username: String) -> Unit,
) {
    val origin = authConfig?.unihubOrigin?.ifBlank { defaultOrigin } ?: defaultOrigin
    val appId = com.touchlink.android.model.appForAuthority(
        origin, authConfig?.unihubAppId?.ifBlank { defaultAppId } ?: defaultAppId,
    )
    var idType by remember { mutableStateOf("email") }
    var identifier by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var devUser by remember { mutableStateOf("demo_admin") }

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
                Text("UniHub 统一登录", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (authConfig?.unihubEnabled == true || origin.isNotBlank()) {
                    Text("UniHub 账号登录 (${origin.removePrefix("https://").removePrefix("http://")})", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = TouchLinkColors.BrandDark)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("email" to "邮箱", "phone" to "手机号", "username" to "用户名").forEach { (k, lbl) ->
                            FilterChip(selected = idType == k, onClick = { idType = k }, label = { Text(lbl, fontSize = 11.sp) })
                        }
                    }
                    OutlinedTextField(value = identifier, onValueChange = { identifier = it }, label = { Text("账号") }, singleLine = true, shape = RoundedCornerShape(12.dp))
                    OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("密码") }, singleLine = true, shape = RoundedCornerShape(12.dp))
                    Button(
                        onClick = { onUniHubPasswordLogin(origin, appId, idType, identifier, password) },
                        enabled = !busy && origin.isNotBlank() && appId.isNotBlank() && identifier.isNotBlank() && password.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(if (busy) "登录中..." else "登录 UniHub 并绑定本机")
                    }
                }

                if (authConfig == null || authConfig.devLoginEnabled) {
                    Spacer(Modifier.height(4.dp))
                    Text("本地快捷体验", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                    OutlinedTextField(value = devUser, onValueChange = { devUser = it }, label = { Text("体验用户名") }, singleLine = true, shape = RoundedCornerShape(12.dp))
                    OutlinedButton(
                        onClick = { onDevLogin(devUser.ifBlank { "demo_admin" }) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("一键体验登录（自动绑定本机）")
                    }
                }

                if (errorText.isNotBlank()) {
                    Text(errorText, fontSize = 12.sp, color = TouchLinkColors.RoseText)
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
