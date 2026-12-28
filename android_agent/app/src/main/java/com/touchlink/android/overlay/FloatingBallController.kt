package com.touchlink.android.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Frosted-glass collapsible floating widget (icon on the RIGHT):
 *  - Right circular icon ALWAYS toggles expand <-> collapse (never accidentally stops!)
 *  - Expanded (fixed 258dp x 56dp):
 *      [ Red "停" button (only when running) ] [ Title + Subtitle (tap -> open app) ] [ Right Icon (tap -> collapse) ]
 *  - Collapsed (fixed 56dp x 56dp):
 *      [ Right Icon (tap -> expand) ]
 *  - Fixed width in both states -> zero jitter/flashing on step updates.
 */
class FloatingBallController(
    private val context: Context,
    private val onTapOpenApp: () -> Unit,
    private val onTapStop: () -> Unit,
    private val onTapA11yBackfill: (() -> Unit)? = null,
    private val onTapOcrBackfill: (() -> Unit)? = null,
    private val onTapContactVerify: (() -> Unit)? = null,
    private val onTapToggleLiveReception: (() -> Unit)? = null,
    private val onTapCheckUnreadHint: (() -> Unit)? = null,
    private val onOverlayHiddenOrExited: (() -> Unit)? = null,
    private val onTapConfirmLatestBottom: (() -> Unit)? = null,
    private val onTapConfirmOperatorAction: (() -> Unit)? = null,
    private val onTapCancelOperatorAction: (() -> Unit)? = null,
) : CaptureOverlayGate {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootCard: LinearLayout? = null
    private var contentWrap: LinearLayout? = null
    private var stopPill: TextView? = null
    private var guidanceActionPill: TextView? = null
    private var backfillPill: TextView? = null
    private var ocrPill: TextView? = null
    private var verifyPill: TextView? = null
    private var livePill: TextView? = null
    private var unreadHintRow: LinearLayout? = null
    private var unreadHintBtn: TextView? = null
    private var unreadHintInfo: TextView? = null
    private var operatorActionRow: LinearLayout? = null
    private var operatorActionInfo: TextView? = null
    private var operatorConfirmBtn: TextView? = null
    private var operatorCancelBtn: TextView? = null
    private var backfillEnabled: Boolean = false
    private var liveActiveState: Boolean = false
    private var guidanceActionVisible: Boolean = false
    private var guidanceActionLabel: String = ""
    private var guidanceActionColorHex: String = "#2563EB"
    private var onTapGuidanceAction: (() -> Unit)? = null
    private var unreadHintVisible: Boolean = false
    private var unreadHintChecking: Boolean = false
    private var unreadHintDisclosureText: String = "仅在本机识别主微信顶栏和底栏，不上传"
    private var unreadHintResultText: String = ""
    private var lastUnreadHintSeq: Long = 0L
    private var operatorActionVisible: Boolean = false
    private var operatorActionBusy: Boolean = false
    private var operatorActionSummaryText: String = ""
    private var operatorActionConfirmText: String = "确认执行"
    private var awaitingBottomConfirmState: Boolean = false
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var iconBadge: OrbIconView? = null
    private var params: WindowManager.LayoutParams? = null

    private var isExpanded: Boolean = false
    private var isRunningState: Boolean = false
    private var widthAnim: ValueAnimator? = null
    @Volatile
    private var isShutdown: Boolean = false
    private val pendingDrawCleanups = LinkedHashSet<() -> Unit>()

    private val visibilityController = CaptureOverlayVisibilityController(
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        postToMain = { runnable -> mainHandler.post(runnable) },
        hasAttachedOverlay = { !isShutdown && rootCard != null },
        readCurrentVisible = { rootCard?.visibility == View.VISIBLE },
        applyHidden = {
            val card = rootCard
            val lp = params
            if (card != null && lp != null) {
                card.visibility = View.INVISIBLE
                lp.alpha = 0f
                runCatching { wm.updateViewLayout(card, lp) }
            }
        },
        applyVisible = { visible ->
            val card = rootCard
            val lp = params
            if (card != null && lp != null) {
                card.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                lp.alpha = if (visible) desiredVisibleAlpha() else 0f
                runCatching { wm.updateViewLayout(card, lp) }
            }
        },
        awaitFrameDrawn = { onDone ->
            val finished = AtomicBoolean(false)
            lateinit var timeoutRunnable: Runnable
            lateinit var finishOnce: () -> Unit
            finishOnce = {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    pendingDrawCleanups.remove(finishOnce)
                    onDone()
                }
            }
            timeoutRunnable = Runnable { finishOnce() }
            pendingDrawCleanups.add(finishOnce)
            mainHandler.postDelayed(timeoutRunnable, 120L)
            runCatching {
                Choreographer.getInstance().postFrameCallback {
                    if (isShutdown || rootCard == null) {
                        finishOnce()
                    } else {
                        Choreographer.getInstance().postFrameCallback {
                            finishOnce()
                        }
                    }
                }
            }.onFailure {
                finishOnce()
            }
        },
    )

    override suspend fun <T> withOverlayTemporarilyHidden(block: suspend () -> T): T =
        visibilityController.withOverlayTemporarilyHidden(block)

    private fun runOnMainSyncOrPost(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    private fun screenHeight(): Int = context.resources.displayMetrics.heightPixels

    private fun desiredVisibleAlpha(): Float = when {
        isExpanded || guidanceActionVisible || unreadHintVisible || operatorActionVisible -> 0.96f
        isRunningState -> 0.45f
        else -> 0.35f
    }

    private val collapsedSizePx get() = dp(48)
    private val expandedWidthPx get() = if (guidanceActionVisible) dp(312) else dp(268)
    private val baseCardHeightPx get() = dp(48)
    private val unreadHintRowHeightPx get() = dp(44)
    private val operatorActionRowHeightPx get() = dp(44)
    private val cardHeightPx: Int
        get() {
            var h = baseCardHeightPx
            if (isExpanded && !isRunningState && unreadHintVisible) {
                h += unreadHintRowHeightPx
            }
            if (isExpanded && !isRunningState && operatorActionVisible) {
                h += operatorActionRowHeightPx
            }
            return h
        }

    fun updateOperatorActionPrompt(
        visible: Boolean,
        summaryText: String = "",
        confirmLabel: String = "确认执行",
        busy: Boolean = false,
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            operatorActionVisible = visible
            operatorActionBusy = busy
            operatorActionSummaryText = summaryText
            operatorActionConfirmText = confirmLabel.ifBlank { "确认执行" }
            applyOperatorActionUiInternal()
        }
    }

    fun clearOperatorActionPrompt() {
        updateOperatorActionPrompt(visible = false)
    }

    fun updateGuidanceAction(
        visible: Boolean,
        label: String = "",
        colorHex: String = "#2563EB",
        onTap: (() -> Unit)? = null,
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            val effectiveVisible = visible && label.isNotBlank() && onTap != null
            guidanceActionVisible = effectiveVisible
            guidanceActionLabel = if (effectiveVisible) label.trim() else ""
            guidanceActionColorHex = colorHex.ifBlank { "#2563EB" }
            onTapGuidanceAction = if (effectiveVisible) onTap else null
            guidanceActionPill?.apply {
                visibility = if (!isRunningState && effectiveVisible) View.VISIBLE else View.GONE
                text = guidanceActionLabel
                (background as? GradientDrawable)?.setColor(
                    runCatching { Color.parseColor(guidanceActionColorHex) }.getOrDefault(Color.parseColor("#2563EB"))
                )
            }
            val lp = params
            val card = rootCard
            val targetW = if (isExpanded) expandedWidthPx else collapsedSizePx
            if (lp != null && card != null && isExpanded && lp.width != targetW) {
                lp.width = targetW
                runCatching { wm.updateViewLayout(card, lp) }
            }
        }
    }

    fun clearGuidanceAction() {
        updateGuidanceAction(visible = false)
    }

    fun updateUnreadHint(
        visible: Boolean,
        checking: Boolean = false,
        disclosure: String = "仅在本机识别主微信顶栏和底栏，不上传",
        resultText: String = "",
        stateSeq: Long = 0L,
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            if (stateSeq > 0L) {
                if (stateSeq < lastUnreadHintSeq) return@post
                lastUnreadHintSeq = stateSeq
            }
            unreadHintVisible = visible
            unreadHintChecking = checking
            unreadHintDisclosureText = disclosure.ifBlank { "仅在本机识别主微信顶栏和底栏，不上传" }
            unreadHintResultText = resultText
            applyUnreadHintUiInternal()
        }
    }

    fun show(
        title: String = "TouchLink · 灵指",
        subtitle: String = "待命就绪 · 轻点打开",
        running: Boolean = false,
        showBackfillActions: Boolean = false,
        liveActive: Boolean = false,
        awaitingBottomConfirm: Boolean = false,
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            backfillEnabled = showBackfillActions
            liveActiveState = liveActive
            awaitingBottomConfirmState = awaitingBottomConfirm
            if (!Settings.canDrawOverlays(context)) return@post
            visibilityController.onShowRequested()
            if (rootCard == null) {
                createWidget()
            }
            updateInternal(title, subtitle, running)
        }
    }

    fun update(
        title: String,
        subtitle: String,
        running: Boolean,
        showBackfillActions: Boolean? = null,
        liveActive: Boolean? = null,
        awaitingBottomConfirm: Boolean? = null,
    ) {
        mainHandler.post {
            if (isShutdown) return@post
            if (showBackfillActions != null) {
                backfillEnabled = showBackfillActions
            }
            if (liveActive != null) {
                liveActiveState = liveActive
            }
            if (awaitingBottomConfirm != null) {
                awaitingBottomConfirmState = awaitingBottomConfirm
            }
            if (rootCard != null) {
                updateInternal(title, subtitle, running)
            }
        }
    }

    fun hide() {
        onOverlayHiddenOrExited?.invoke()
        runOnMainSyncOrPost {
            visibilityController.onOverlayHiddenOrRemoved()
            hideInternal()
        }
    }

    fun shutdown() {
        isShutdown = true
        operatorActionVisible = false
        operatorActionBusy = false
        operatorActionSummaryText = ""
        onOverlayHiddenOrExited?.invoke()
        visibilityController.onServiceShutdown()
        runOnMainSyncOrPost {
            hideInternal()
        }
    }

    private fun hideInternal() {
        val cleanups = pendingDrawCleanups.toList()
        pendingDrawCleanups.clear()
        cleanups.forEach { runCatching { it() } }
        widthAnim?.cancel()
        widthAnim = null
        iconBadge?.stopAnim()
        rootCard?.let { v -> runCatching { wm.removeView(v) } }
        rootCard = null
        contentWrap = null
        stopPill = null
        backfillPill = null
        ocrPill = null
        verifyPill = null
        livePill = null
        unreadHintRow = null
        unreadHintBtn = null
        unreadHintInfo = null
        operatorActionRow = null
        operatorActionInfo = null
        operatorConfirmBtn = null
        operatorCancelBtn = null
        unreadHintVisible = false
        unreadHintChecking = false
        unreadHintResultText = ""
        titleView = null
        subtitleView = null
        iconBadge = null
        params = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createWidget() {
        isExpanded = false

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            background = buildGlassBackground()
            elevation = dp(4).toFloat()
            clipChildren = true
            clipToPadding = true
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }

        // Expandable left section: [ optional Stop pill ] + [ Title + Subtitle ]
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
        }

        val stop = TextView(context).apply {
            text = "停"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EF4444"))
            }
            visibility = View.GONE
        }
        val stopLp = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
            rightMargin = dp(8)
        }

        val gPill = TextView(context).apply {
            text = guidanceActionLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(runCatching { Color.parseColor(guidanceActionColorHex) }.getOrDefault(Color.parseColor("#2563EB")))
            }
            visibility = if (!isRunningState && guidanceActionVisible && guidanceActionLabel.isNotBlank()) View.VISIBLE else View.GONE
        }
        val gPillLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply {
            rightMargin = dp(8)
        }

        val bPill = TextView(context).apply {
            text = "补收"
            visibility = View.GONE
        }
        val bPillLp = LinearLayout.LayoutParams(0, 0)

        val oPill = TextView(context).apply {
            text = "识字"
            visibility = View.GONE
        }
        val oPillLp = LinearLayout.LayoutParams(0, 0)

        val vPill = TextView(context).apply {
            text = "核验"
            visibility = View.GONE
        }
        val vPillLp = LinearLayout.LayoutParams(0, 0)

        val lPill = TextView(context).apply {
            text = "接待"
            visibility = View.GONE
        }
        val lPillLp = LinearLayout.LayoutParams(0, 0)

        val textCol = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).let {
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
        }

        val title = TextView(context).apply {
            text = "TouchLink · 灵指"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        val subtitle = TextView(context).apply {
            text = "待命就绪 · 轻点打开"
            setTextColor(Color.parseColor("#D9FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, dp(2), 0, 0)
        }

        textCol.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        textCol.addView(subtitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(stop, stopLp)
        content.addView(gPill, gPillLp)
        content.addView(lPill, lPillLp)
        content.addView(vPill, vPillLp)
        content.addView(bPill, bPillLp)
        content.addView(oPill, oPillLp)
        content.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // Right: vibrant 34dp circular icon badge inside 48dp touch target (always toggles expand/collapse)
        val badgeWrap = FrameLayout(context).apply {
            val pad = dp(7)
            setPadding(pad, pad, pad, pad)
        }
        val badge = OrbIconView(context)
        badgeWrap.addView(badge, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))

        topRow.addView(content, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        topRow.addView(badgeWrap, LinearLayout.LayoutParams(collapsedSizePx, baseCardHeightPx))

        // Non-overlapping secondary row shown ONLY on eligible WECHAT_ZERO_CHILD_ROOT empty-tree reconcile.
        val hintRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(6))
            visibility = if (isExpanded && !isRunningState && unreadHintVisible) View.VISIBLE else View.GONE
        }
        val hintBtn = TextView(context).apply {
            text = if (unreadHintChecking) "核查中…" else "查看未读提示"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#0284C7"))
            }
        }
        val hintInfo = TextView(context).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(dp(6), 0, 0, 0)
        }
        hintRow.addView(hintBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        hintRow.addView(hintInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // Productized operator short-code command & cross-chat reply confirmation row
        val opRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(6))
            visibility = if (isExpanded && !isRunningState && operatorActionVisible) View.VISIBLE else View.GONE
        }
        val opInfo = TextView(context).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, 0, dp(6), 0)
        }
        val opConfirm = TextView(context).apply {
            text = operatorActionConfirmText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#059669"))
            }
        }
        val opCancel = TextView(context).apply {
            text = "取消"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#475569"))
            }
        }
        opRow.addView(opInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        opRow.addView(opConfirm, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(6)
        })
        opRow.addView(opCancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        card.addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, baseCardHeightPx))
        card.addView(hintRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, unreadHintRowHeightPx))
        card.addView(opRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, operatorActionRowHeightPx))

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        val lp = WindowManager.LayoutParams(
            if (isExpanded) expandedWidthPx else collapsedSizePx,
            cardHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            y = (screenHeight() * 0.72f).toInt()
            alpha = if (visibilityController.isSuppressed()) 0f else desiredVisibleAlpha()
        }
        if (!isExpanded) {
            content.visibility = View.GONE
        }
        if (visibilityController.isSuppressed()) {
            card.visibility = View.INVISIBLE
        }

        // Dedicated Stop button (only visible when expanded + running)
        attachDragAndTap(stop, card, lp) { onTapStop() }
        attachDragAndTap(gPill, card, lp) { onTapGuidanceAction?.invoke() }
        // User-initiated WeChat single-chat A11y backfill & One-time consent OCR triggers
        attachDragAndTap(lPill, card, lp) {
            val isExplicitBottomConfirmTap = !isRunningState &&
                !liveActiveState &&
                awaitingBottomConfirmState &&
                lPill.text?.toString() == "已到底"
            if (isExplicitBottomConfirmTap && onTapConfirmLatestBottom != null) {
                onTapConfirmLatestBottom.invoke()
            } else {
                onTapToggleLiveReception?.invoke()
            }
        }
        attachDragAndTap(bPill, card, lp) { onTapA11yBackfill?.invoke() }
        attachDragAndTap(oPill, card, lp) { onTapOcrBackfill?.invoke() }
        attachDragAndTap(vPill, card, lp) { onTapContactVerify?.invoke() }
        // Text area: tap opens app to view full logs / change goal
        attachDragAndTap(textCol, card, lp) { onTapOpenApp() }
        // Right circular icon: ALWAYS toggles expand / collapse cleanly!
        attachDragAndTap(badgeWrap, card, lp) { toggleExpanded() }
        // Explicit user tap only for local read-only top/bottom WeChat unread hint check
        attachDragAndTap(hintBtn, card, lp) {
            if (!unreadHintChecking) {
                onTapCheckUnreadHint?.invoke()
            }
        }
        attachDragAndTap(opConfirm, card, lp) {
            if (!operatorActionBusy) {
                onTapConfirmOperatorAction?.invoke()
            }
        }
        attachDragAndTap(opCancel, card, lp) {
            if (!operatorActionBusy) {
                onTapCancelOperatorAction?.invoke()
            }
        }

        runCatching {
            wm.addView(card, lp)
            rootCard = card
            contentWrap = content
            stopPill = stop
            guidanceActionPill = gPill
            backfillPill = bPill
            ocrPill = oPill
            verifyPill = vPill
            livePill = lPill
            unreadHintRow = hintRow
            unreadHintBtn = hintBtn
            unreadHintInfo = hintInfo
            operatorActionRow = opRow
            operatorActionInfo = opInfo
            operatorConfirmBtn = opConfirm
            operatorCancelBtn = opCancel
            titleView = title
            subtitleView = subtitle
            iconBadge = badge
            params = lp
            applyUnreadHintUiInternal()
            applyOperatorActionUiInternal()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTap(
        target: View,
        card: LinearLayout,
        lp: WindowManager.LayoutParams,
        onTap: () -> Unit,
    ) {
        var downRawY = 0f
        var downRawX = 0f
        var startY = 0
        var dragged = false

        target.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startY = lp.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) dragged = true
                    if (dragged) {
                        val maxY = (screenHeight() - cardHeightPx - dp(32)).coerceAtLeast(dp(48))
                        lp.y = (startY + dy).coerceIn(dp(48), maxY)
                        runCatching { wm.updateViewLayout(card, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleExpanded() {
        val card = rootCard ?: return
        val content = contentWrap ?: return
        val lp = params ?: return

        isExpanded = !isExpanded
        val fromW = lp.width
        val toW = if (isExpanded) expandedWidthPx else collapsedSizePx

        if (isExpanded) {
            content.visibility = View.VISIBLE
            content.alpha = 0f
            unreadHintRow?.visibility = if (!isRunningState && unreadHintVisible) View.VISIBLE else View.GONE
            operatorActionRow?.visibility = if (!isRunningState && operatorActionVisible) View.VISIBLE else View.GONE
        } else {
            unreadHintRow?.visibility = View.GONE
            operatorActionRow?.visibility = View.GONE
        }

        widthAnim?.cancel()
        val fromAlpha = if (visibilityController.isSuppressed()) 0f else lp.alpha
        val toAlpha = if (visibilityController.isSuppressed()) 0f else desiredVisibleAlpha()
        widthAnim = ValueAnimator.ofInt(fromW, toW).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                lp.width = anim.animatedValue as Int
                lp.height = cardHeightPx
                val frac = anim.animatedFraction
                if (!visibilityController.isSuppressed()) {
                    lp.alpha = fromAlpha + (toAlpha - fromAlpha) * frac
                }
                content.alpha = if (isExpanded) frac else (1f - frac)
                if (rootCard === card) {
                    runCatching { wm.updateViewLayout(card, lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isExpanded) {
                        content.visibility = View.GONE
                        unreadHintRow?.visibility = View.GONE
                        operatorActionRow?.visibility = View.GONE
                    } else {
                        content.alpha = 1f
                        applyUnreadHintUiInternal()
                        applyOperatorActionUiInternal()
                    }
                }
            })
            start()
        }
    }

    private fun buildGlassBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(Color.parseColor("#D91E293B"))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
    }

    private fun updateInternal(title: String, subtitle: String, running: Boolean) {
        isRunningState = running
        titleView?.text = title
        subtitleView?.text = subtitle
        stopPill?.visibility = if (running) View.VISIBLE else View.GONE
        guidanceActionPill?.apply {
            val showGuidance = !running && guidanceActionVisible && guidanceActionLabel.isNotBlank() && onTapGuidanceAction != null
            visibility = if (showGuidance) View.VISIBLE else View.GONE
            text = guidanceActionLabel
            (background as? GradientDrawable)?.setColor(
                runCatching { Color.parseColor(guidanceActionColorHex) }.getOrDefault(Color.parseColor("#2563EB"))
            )
        }
        livePill?.visibility = View.GONE
        backfillPill?.visibility = View.GONE
        ocrPill?.visibility = View.GONE
        verifyPill?.visibility = View.GONE
        val targetW = if (isExpanded) expandedWidthPx else collapsedSizePx
        val targetH = cardHeightPx
        val lp = params
        val card = rootCard
        if (lp != null && card != null) {
            var changed = false
            if (isExpanded && lp.width != targetW) {
                lp.width = targetW
                changed = true
            }
            if (lp.height != targetH) {
                lp.height = targetH
                changed = true
            }
            if (visibilityController.isSuppressed()) {
                if (card.visibility != View.INVISIBLE) {
                    card.visibility = View.INVISIBLE
                }
                if (lp.alpha != 0f) {
                    lp.alpha = 0f
                    changed = true
                }
            } else {
                val targetAlpha = desiredVisibleAlpha()
                if (kotlin.math.abs(lp.alpha - targetAlpha) > 0.01f) {
                    lp.alpha = targetAlpha
                    changed = true
                }
            }
            if (changed) {
                runCatching { wm.updateViewLayout(card, lp) }
            }
        }
        applyUnreadHintUiInternal()
        applyOperatorActionUiInternal()
        iconBadge?.setRunning(running)
    }

    private fun applyOperatorActionUiInternal() {
        val showRow = isExpanded && !isRunningState && operatorActionVisible
        operatorActionRow?.visibility = if (showRow) View.VISIBLE else View.GONE
        operatorActionInfo?.text = operatorActionSummaryText
        operatorConfirmBtn?.apply {
            text = if (operatorActionBusy) "处理中…" else operatorActionConfirmText
            alpha = if (operatorActionBusy) 0.65f else 1f
            isEnabled = !operatorActionBusy
        }
        operatorCancelBtn?.apply {
            alpha = if (operatorActionBusy) 0.55f else 1f
            isEnabled = !operatorActionBusy
        }
        val lp = params
        val card = rootCard
        if (lp != null && card != null && lp.height != cardHeightPx) {
            lp.height = cardHeightPx
            runCatching { wm.updateViewLayout(card, lp) }
        }
    }

    private fun applyUnreadHintUiInternal() {
        val showRow = isExpanded && !isRunningState && unreadHintVisible
        unreadHintRow?.visibility = if (showRow) View.VISIBLE else View.GONE
        unreadHintBtn?.apply {
            text = if (unreadHintChecking) "核查中…" else "查看未读提示"
            alpha = if (unreadHintChecking) 0.65f else 1f
            isEnabled = !unreadHintChecking
        }
        unreadHintInfo?.text = if (unreadHintResultText.isNotBlank()) {
            "$unreadHintResultText · $unreadHintDisclosureText"
        } else {
            unreadHintDisclosureText
        }
        val lp = params
        val card = rootCard
        if (lp != null && card != null && lp.height != cardHeightPx) {
            lp.height = cardHeightPx
            runCatching { wm.updateViewLayout(card, lp) }
        }
    }

    /**
     * Right circular icon:
     *  - Standby: calm static emerald green 2x2 grid
     *  - Running: vibrant blue orb with smooth rotating luminous orbital arc + clockwise 2x2 breathing wave
     */
    private class OrbIconView(context: Context) : View(context) {
        private var running = false
        private var phase = 0f // 0..1 continuous loop
        private var spinAnim: ValueAnimator? = null

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val ringTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#40FFFFFF")
        }
        private val ringArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val rect = RectF()
        private val arcRect = RectF()

        fun setRunning(isRunning: Boolean) {
            if (running == isRunning) return
            running = isRunning
            if (running) {
                startAnim()
            } else {
                stopAnim()
                phase = 0f
                invalidate()
            }
        }

        private fun startAnim() {
            spinAnim?.cancel()
            spinAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stopAnim() {
            spinAnim?.cancel()
            spinAnim = null
        }

        override fun onDetachedFromWindow() {
            stopAnim()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) / 2f

            // Inner circle slightly inset when running so the outer luminous ring breathes cleanly
            val strokeW = r * 0.14f
            val circleR = if (running) r - strokeW * 0.6f else r

            bgPaint.color = if (running) Color.parseColor("#0284C7") else Color.parseColor("#22C55E")
            canvas.drawCircle(cx, cy, circleR, bgPaint)

            if (running) {
                // Subtle outer track + smooth rotating bright orbital arc
                ringTrackPaint.strokeWidth = strokeW
                ringArcPaint.strokeWidth = strokeW
                val inset = strokeW / 2f
                arcRect.set(cx - r + inset, cy - r + inset, cx + r - inset, cy + r - inset)
                canvas.drawOval(arcRect, ringTrackPaint)

                val angle = phase * 360f
                canvas.save()
                canvas.rotate(angle, cx, cy)
                ringArcPaint.shader = SweepGradient(
                    cx, cy,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.parseColor("#66E0F2FE"),
                        Color.WHITE,
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.22f, 0.36f, 0.42f)
                )
                canvas.drawArc(arcRect, 0f, 145f, false, ringArcPaint)
                canvas.restore()
            }

            // 2x2 grid squares (clockwise phase wave when running!)
            val baseCell = circleR * 0.34f
            val gap = circleR * 0.13f
            val corner = circleR * 0.08f
            val halfOffset = gap / 2f + baseCell / 2f

            // Clockwise order: TL(0), TR(1), BR(2), BL(3)
            val centers = arrayOf(
                Pair(cx - halfOffset, cy - halfOffset),
                Pair(cx + halfOffset, cy - halfOffset),
                Pair(cx + halfOffset, cy + halfOffset),
                Pair(cx - halfOffset, cy + halfOffset),
            )

            for (i in 0..3) {
                val (qx, qy) = centers[i]
                val scale: Float
                val alphaInt: Int
                if (running) {
                    val wave = sin(2.0 * PI * (phase - i * 0.25)).toFloat() // -1..1
                    val norm = (wave + 1f) * 0.5f // 0..1
                    scale = 0.74f + 0.30f * norm
                    alphaInt = (120 + 135 * norm).toInt().coerceIn(0, 255)
                } else {
                    scale = 1f
                    alphaInt = 255
                }
                val half = (baseCell * scale) / 2f
                fgPaint.alpha = alphaInt
                rect.set(qx - half, qy - half, qx + half, qy + half)
                canvas.drawRoundRect(rect, corner, corner, fgPaint)
            }
            fgPaint.alpha = 255
        }
    }
}
