package com.touchlink.android.overlay

data class FloatingOverlayRenderState(
    val isShow: Boolean,
    val title: String,
    val subtitle: String,
    val running: Boolean,
    val showBackfillActions: Boolean,
    val liveActive: Boolean,
)

class FloatingOverlayCoordinator {
    private data class ReceptionOverlayState(
        val title: String,
        val subtitle: String,
        val showBackfillActions: Boolean,
        val liveActive: Boolean,
    )

    private val lock = Any()
    private var taskRunning: Boolean = false
    private var lastReceptionState: ReceptionOverlayState? = null

    fun isTaskRunning(): Boolean = synchronized(lock) { taskRunning }

    fun onTaskUpdate(
        title: String,
        subtitle: String,
        running: Boolean,
        fallbackLiveActive: Boolean = false,
    ): FloatingOverlayRenderState = synchronized(lock) {
        if (running) {
            taskRunning = true
            return@synchronized FloatingOverlayRenderState(
                isShow = true,
                title = title,
                subtitle = subtitle,
                running = true,
                showBackfillActions = lastReceptionState?.showBackfillActions ?: false,
                liveActive = lastReceptionState?.liveActive ?: fallbackLiveActive,
            )
        }
        taskRunning = false
        val rec = lastReceptionState
        if (rec != null) {
            return@synchronized FloatingOverlayRenderState(
                isShow = false,
                title = rec.title,
                subtitle = rec.subtitle,
                running = false,
                showBackfillActions = rec.showBackfillActions,
                liveActive = rec.liveActive,
            )
        }
        FloatingOverlayRenderState(
            isShow = false,
            title = title,
            subtitle = subtitle,
            running = false,
            showBackfillActions = false,
            liveActive = fallbackLiveActive,
        )
    }

    fun onReceptionUpdate(
        title: String,
        subtitle: String,
        showBackfillActions: Boolean,
        liveActive: Boolean,
        isShow: Boolean = false,
    ): FloatingOverlayRenderState? = synchronized(lock) {
        lastReceptionState = ReceptionOverlayState(
            title = title,
            subtitle = subtitle,
            showBackfillActions = showBackfillActions,
            liveActive = liveActive,
        )
        if (taskRunning) {
            return@synchronized null
        }
        FloatingOverlayRenderState(
            isShow = isShow,
            title = title,
            subtitle = subtitle,
            running = false,
            showBackfillActions = showBackfillActions,
            liveActive = liveActive,
        )
    }

    fun onStandbyShow(
        title: String,
        subtitle: String,
        showBackfillActions: Boolean,
        liveActive: Boolean,
    ): FloatingOverlayRenderState? = synchronized(lock) {
        val existing = lastReceptionState
        lastReceptionState = if (existing == null) {
            ReceptionOverlayState(
                title = title,
                subtitle = subtitle,
                showBackfillActions = showBackfillActions,
                liveActive = liveActive,
            )
        } else {
            existing.copy(
                showBackfillActions = existing.showBackfillActions || showBackfillActions,
                liveActive = liveActive,
            )
        }
        if (taskRunning) {
            return@synchronized null
        }
        val active = lastReceptionState!!
        FloatingOverlayRenderState(
            isShow = true,
            title = active.title,
            subtitle = active.subtitle,
            running = false,
            showBackfillActions = active.showBackfillActions,
            liveActive = active.liveActive,
        )
    }

    fun onEmergencyStop(
        reason: String,
        fallbackShowBackfill: Boolean,
        fallbackLiveActive: Boolean,
    ): FloatingOverlayRenderState = synchronized(lock) {
        taskRunning = false
        val showBackfill = lastReceptionState?.showBackfillActions ?: fallbackShowBackfill
        lastReceptionState = lastReceptionState?.copy(liveActive = fallbackLiveActive)
        FloatingOverlayRenderState(
            isShow = false,
            title = "TouchLink · 已暂停",
            subtitle = reason,
            running = false,
            showBackfillActions = showBackfill,
            liveActive = fallbackLiveActive,
        )
    }

    fun reset() = synchronized(lock) {
        taskRunning = false
        lastReceptionState = null
    }
}
