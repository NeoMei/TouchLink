package com.touchlink.android.a11y

import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.PersistableBundle
import android.view.Display
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.touchlink.android.R
import com.touchlink.android.exec.SafetyGate
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class DropOutcome(val reason: String?) {
    VERIFIED(null),
    INELIGIBLE("a11y_drop_ineligible"),
    CHANGED("a11y_drop_target_changed"),
    UNSUPPORTED("a11y_drop_unsupported"),
    UNVERIFIED("a11y_drop_unverified"),
    INTERRUPTED("a11y_drop_interrupted"),
    BUSY("a11y_drop_busy"),
}

/** Transfers one plain-text item via Android drag and drop, without the shared clipboard.
 * A completed gesture alone says nothing about whether the editor accepted the item. */
internal object NativeTextDrop {
    private val inFlight = Mutex()

    // On this build a touch drag opens a covering window before reaching the field.
    // Select exactly one transport before starting. Never replay a rejected edit.
    internal fun useNodeDrop(sdk: Int, manufacturer: String, model: String): Boolean =
        sdk == 36 && manufacturer.equals("OnePlus", ignoreCase = true) && model == "PJE110"

    internal fun delivery(handled: Boolean?, value: String, expected: String): DropOutcome = when {
        handled == true && value == expected && expected.isNotEmpty() -> DropOutcome.VERIFIED
        handled == false && value.isEmpty() -> DropOutcome.UNSUPPORTED
        else -> DropOutcome.UNVERIFIED
    }

    fun eligiblePackage(pkg: String): Boolean =
        pkg.isNotBlank() && pkg != AgentAccessibilityService.OWN_PACKAGE &&
            pkg != "com.android.systemui" && pkg !in SafetyGate.PASSWORD_MANAGER_PACKAGES &&
            !WeChatInAppAccountDetector.isWeChatPackage(pkg)

    suspend fun perform(
        service: AgentAccessibilityService,
        node: AccessibilityNodeInfo,
        text: String,
        original: UiTreeSnapshot,
        guard: () -> Boolean,
    ): DropOutcome = withContext(Dispatchers.Main.immediate) {
        if (text.isEmpty() || !eligiblePackage(original.pkg) || original.windowCount != 1 ||
            original.treeHash.isBlank() || original.nodes.isEmpty() || original.loading ||
            original.truncatedNodes != 0
        ) return@withContext DropOutcome.INELIGIBLE
        if (!inFlight.tryLock()) return@withContext DropOutcome.BUSY
        try {
            Session(service, node, original, guard).run(text)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            // A disappearing window or unavailable overlay is terminal. Never replay this edit.
            DropOutcome.INTERRUPTED
        } finally {
            inFlight.unlock()
        }
    }

    private class Session(
        val service: AgentAccessibilityService,
        val field: AccessibilityNodeInfo,
        val original: UiTreeSnapshot,
        val guard: () -> Boolean,
    ) {
        private val bounds = Rect().also { field.getBoundsInScreen(it) }
        private val wm = service.getSystemService(WindowManager::class.java)
        private val ended = CompletableDeferred<Boolean>()
        private val contextVersion = service.editorContextVersion
        private var active = false
        private var armed = false
        private var held: GestureDescription.StrokeDescription? = null
        private var x = 0f
        private var y = 0f

        @Suppress("DEPRECATION")
        private fun sameEditor(): Boolean {
            if (AgentAccessibilityService.instance !== service || !service.isDeviceInteractiveAndUnlocked() ||
                AgentAccessibilityService.currentPackage.value != original.pkg || !guard()
            ) return false
            if (!field.refresh() || field.packageName?.toString() != original.pkg ||
                !field.isFocused || !field.isEditable || !field.isVisibleToUser || !field.isEnabled ||
                field.isPassword || isPasswordInputType(field.inputType) ||
                (Build.VERSION.SDK_INT >= 34 && field.isAccessibilityDataSensitive) ||
                bounds != Rect().also { field.getBoundsInScreen(it) }
            ) return false
            val focused = service.findFocusedEditableNode() ?: return false
            try {
                if (field != focused) return false
            } finally {
                if (focused !== field) focused.recycle()
            }
            val windows = service.windows
            try {
                val target = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    ?: return false
                if (target.id != field.windowId || !target.isFocused || !target.isActive ||
                    (Build.VERSION.SDK_INT >= 26 && target.isInPictureInPictureMode) ||
                    (Build.VERSION.SDK_INT >= 30 && target.displayId != Display.DEFAULT_DISPLAY)
                ) return false
                val other = Rect()
                // Dialogs, IMEs and floating windows must never receive the drop.
                return windows.none {
                    if (it.id == target.id) return@none false
                    if (it.isFocused || it.isActive || (Build.VERSION.SDK_INT >= 26 && it.isInPictureInPictureMode)) {
                        return@none true
                    }
                    it.getBoundsInScreen(other)
                    it.layer > target.layer && Rect.intersects(other, bounds)
                }
            } finally {
                windows.forEach { it.recycle() }
            }
        }

        private fun unchanged(): Boolean {
            if (contextVersion != service.editorContextVersion || !sameEditor() || !empty()) return false
            val now = service.captureUiTree(maxNodes = 120, updateCache = false)
            return now.pkg == original.pkg && now.windowCount == 1 && now.treeHash == original.treeHash &&
                !now.loading && now.truncatedNodes == 0 && now.rotation == original.rotation &&
                now.screenW == original.screenW && now.screenH == original.screenH
        }

        private fun empty() = field.isShowingHintText || field.text.isNullOrEmpty()

        private fun dp(value: Int) = (value * service.resources.displayMetrics.density).roundToInt()

        // Place the visible source in the larger free area, away from the keyboard and editor.
        private fun panelLayout(): WindowManager.LayoutParams? {
            val w = original.screenW
            val h = original.screenH
            val margin = dp(24)
            val height = dp(52)
            val width = minOf(dp(212), w - 2 * margin)
            val bottom = if (original.imeVisible) {
                val top = original.imeBounds?.getOrNull(1) ?: return null
                h * top / 1000
            } else h
            if (bounds.width() < 4 || bounds.height() < 4 || width < dp(96) ||
                !Rect(0, 0, w, bottom).contains(bounds)
            ) return null
            val above = bounds.top > bottom - bounds.bottom
            val space = if (above) bounds.top else bottom - bounds.bottom
            if (space < height + 2 * margin) return null
            return WindowManager.LayoutParams(
                width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.OPAQUE,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL or (if (above) Gravity.TOP else Gravity.BOTTOM)
                y = if (above) margin else h - bottom + margin
                title = "TouchLink"
            }
        }

        // Keep track of the last pointer accepted by Android even if the caller cancels mid-stroke.
        private suspend fun stroke(toX: Float, toY: Float, duration: Long, hold: Boolean): Boolean {
            val path = Path().apply { moveTo(x, y); lineTo(toX, toY) }
            val next = held?.continueStroke(path, 0L, duration, hold)
                ?: GestureDescription.StrokeDescription(path, 0L, duration, hold)
            val gesture = GestureDescription.Builder().addStroke(next).build()
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) {
                val ok = withTimeoutOrNull(duration + 1200L) { service.dispatchGestureAsync(gesture) } == true
                if (ok) {
                    x = toX
                    y = toY
                    held = next.takeIf { hold }
                }
                ok
            }
        }

        @RequiresApi(32)
        private suspend fun dropOnNode(source: View, clip: ClipData, text: String): DropOutcome {
            currentCoroutineContext().ensureActive()
            if (!unchanged()) return DropOutcome.CHANGED
            active = source.startDragAndDrop(
                clip, View.DragShadowBuilder(source), null,
                View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_ACCESSIBILITY_ACTION,
            )
            if (!active) return DropOutcome.INTERRUPTED

            // Android advertises DROP only after the receiver accepts DRAG_STARTED.
            // A normal EditText can accept touch drags without supporting this action.
            delay(380)
            if (ended.isCompleted || !unchanged()) return DropOutcome.CHANGED
            val drop = AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_DROP.id
            if (field.actionList.none { it.id == drop }) return DropOutcome.UNSUPPORTED

            // A receiver can change its UI or withdraw the action after accepting a drag.
            delay(240)
            if (ended.isCompleted || !unchanged() || !sameEditor() || !empty() ||
                contextVersion != service.editorContextVersion || field.actionList.none { it.id == drop }
            ) return DropOutcome.CHANGED
            currentCoroutineContext().ensureActive()
            if (!field.performAction(drop)) return DropOutcome.UNVERIFIED
            return awaitDelivery(text)
        }

        private suspend fun awaitDelivery(text: String): DropOutcome {
            val handled = withTimeoutOrNull(900) { ended.await() }
            delay(180)
            if (!sameEditor()) return DropOutcome.UNVERIFIED
            val value = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
            return delivery(handled, value, text)
        }

        suspend fun run(text: String): DropOutcome {
            val layout = panelLayout() ?: return DropOutcome.INELIGIBLE
            if (!unchanged()) return DropOutcome.CHANGED
            val source = TextView(service).apply {
                setText(R.string.native_text_drop)
                textSize = 15f
                gravity = Gravity.CENTER
                setBackgroundColor(0xff105744.toInt())
                setTextColor(0xffffffff.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            // Never put the payload in the visible card, drag shadow, label or logs.
            val clip = ClipData.newPlainText("TouchLink", text)
            clip.description.extras = PersistableBundle().apply {
                val sensitive = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE
                    else "android.content.extra.IS_SENSITIVE"
                putBoolean(sensitive, true)
            }
            source.setOnDragListener { _, event ->
                if (event.action == DragEvent.ACTION_DRAG_ENDED) ended.complete(event.result)
                true
            }
            source.setOnTouchListener { view, event ->
                if (armed && event.actionMasked == MotionEvent.ACTION_DOWN &&
                    abs(event.rawX - x) <= dp(3) && abs(event.rawY - y) <= dp(3)
                ) {
                    armed = false
                    active = runCatching {
                        sameEditor() && empty() &&
                            view.startDragAndDrop(clip, View.DragShadowBuilder(view), null, View.DRAG_FLAG_GLOBAL)
                    }.getOrDefault(false)
                }
                true
            }

            wm.addView(source, layout)
            try {
                delay(220)
                val visible = Rect()
                if (!source.isShown || !source.getGlobalVisibleRect(visible) ||
                    visible.width() != layout.width || visible.height() != layout.height
                ) return DropOutcome.INELIGIBLE
                val position = IntArray(2)
                source.getLocationOnScreen(position)
                visible.offsetTo(position[0], position[1])
                if (Rect.intersects(visible, bounds) || !unchanged()) return DropOutcome.CHANGED
                if (Build.VERSION.SDK_INT >= 32 && useNodeDrop(Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.MODEL)) {
                    return dropOnNode(source, clip, text)
                }
                x = visible.exactCenterX()
                y = visible.exactCenterY() + dp(6)
                armed = true
                if (!stroke(x, visible.exactCenterY(), 180, true) || !active) return DropOutcome.INTERRUPTED
                delay(180)
                if (ended.isCompleted || !unchanged()) return DropOutcome.CHANGED
                if (!stroke(bounds.exactCenterX(), bounds.exactCenterY(), 360, true)) return DropOutcome.INTERRUPTED
                // A receiver may navigate as soon as the drag enters. Check again before release.
                delay(240)
                if (ended.isCompleted || !unchanged()) return DropOutcome.CHANGED
                if (!stroke(x, y + 1, 42, false)) return DropOutcome.UNVERIFIED
                return awaitDelivery(text)
            } finally {
                armed = false
                withContext(NonCancellable) {
                    try {
                        if (active && !ended.isCompleted) {
                            runCatching { source.cancelDragAndDrop() }
                            withTimeoutOrNull(400) { ended.await() }
                        }
                        // If cancellation was not acknowledged, finish back on the source.
                        if (held != null) {
                            val pos = IntArray(2)
                            source.getLocationOnScreen(pos)
                            stroke(pos[0] + source.width / 2f, pos[1] + source.height / 2f + 1f, 90, false)
                        }
                    } finally {
                        wm.removeViewImmediate(source)
                    }
                }
            }
        }
    }
}
