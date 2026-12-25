package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.libremobileos.freeform.server.ui.FreeformWindow.WindowAction
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

class MoveTouchListener(
    private val window: FreeformWindow
) : View.OnTouchListener {
    private val touchSlop = ViewConfiguration.get(window.context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var windowStartX = 0
    private var windowStartY = 0
    private var dragging = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (!window.canInteract) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                window.cancelPositionAnimation()
                startX = event.rawX
                startY = event.rawY
                windowStartX = window.windowParams.x
                windowStartY = window.windowParams.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val deltaX = event.rawX - startX
                val deltaY = event.rawY - startY
                if (!dragging && hypot(deltaX, deltaY) <= touchSlop) return true
                dragging = true
                window.setWindowPosition(
                    windowStartX + deltaX.roundToInt(),
                    windowStartY + deltaY.roundToInt(),
                )
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    window.makeSureFreeformInScreen()
                    window.onUserInteraction()
                } else if (hypot(event.rawX - startX, event.rawY - startY) <= touchSlop) {
                    v.performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) window.makeSureFreeformInScreen()
        }
        return true
    }
}

class PillGestureController(
    private val window: FreeformWindow,
    private val pillView: View
) : View.OnTouchListener {
    companion object {
        private const val MIN_SWIPE_DP = 40
    }

    private val touchSlop = ViewConfiguration.get(pillView.context).scaledTouchSlop
    private val swipeThreshold = max(dp(MIN_SWIPE_DP), touchSlop)
    private var startX = 0f
    private var startY = 0f
    private var activeAction: WindowAction? = null
    private var finishingAction = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (finishingAction || !window.canInteract) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                window.cancelPositionAnimation()
                window.freeformLayout?.animate()?.cancel()
                updateAction(null)
                animatePressed(true)
            }
            MotionEvent.ACTION_MOVE -> {
                updateInteractiveScale(event.rawY - startY)
                updateAction(swipeAction(event.rawX - startX, event.rawY - startY))
            }
            MotionEvent.ACTION_UP -> {
                val deltaX = event.rawX - startX
                val deltaY = event.rawY - startY
                animatePressed(false)
                when (swipeAction(deltaX, deltaY)) {
                    WindowAction.Close -> animateClose()
                    WindowAction.Fullscreen -> animateFullscreen()
                    else -> {
                        animateBackToIdle()
                        if (abs(deltaX) < touchSlop && abs(deltaY) < touchSlop) v.performClick()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                animatePressed(false)
                animateBackToIdle()
            }
        }
        return true
    }

    private fun swipeAction(deltaX: Float, deltaY: Float): WindowAction? = when {
        abs(deltaY) <= abs(deltaX) -> null
        deltaY < -swipeThreshold -> WindowAction.Close
        deltaY > swipeThreshold && window.canEnterFullscreen -> WindowAction.Fullscreen
        else -> null
    }

    private fun updateAction(action: WindowAction?) {
        if (action == activeAction) return
        activeAction = action
        if (action != null) pillView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        window.showActionIcon(action)
    }

    private fun updateInteractiveScale(deltaY: Float) {
        val layout = window.freeformLayout ?: return
        val scaleDistance = max(layout.height, dp(180)).toFloat()
        val scaleDelta = if (window.canEnterFullscreen) deltaY else deltaY.coerceAtMost(0f)
        val scale = max(0.01f, 1f + scaleDelta / scaleDistance)
        updateWindowHostBounds(scale)

        layout.pivotX = layout.width / 2f
        layout.pivotY = layout.height.toFloat()
        layout.scaleX = scale
        layout.scaleY = scale
        layout.translationY = if (scale < 1f) deltaY * 0.12f else 0f
        layout.alpha = scale.coerceAtMost(1f)
    }

    private fun updateWindowHostBounds(scale: Float) {
        val layout = window.freeformLayout ?: return
        val host = window.freeformWindowView ?: return
        val expandedScale = max(scale, 1f)
        val width = ceil(layout.width * expandedScale).roundToInt()
        val height = ceil(layout.height * expandedScale).roundToInt()
        if (window.windowParams.width == width && window.windowParams.height == height) return
        window.windowParams.width = width
        window.windowParams.height = height
        runCatching { window.windowManager.updateViewLayout(host, window.windowParams) }
    }

    private fun resetWindowHostBounds() {
        val host = window.freeformWindowView ?: return
        window.windowParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
        window.windowParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
        runCatching { window.windowManager.updateViewLayout(host, window.windowParams) }
    }

    private fun animateClose() {
        val layout = window.freeformLayout ?: return
        finishingAction = true
        updateAction(WindowAction.Close)
        layout.animate()
            .translationYBy(-dp(24).toFloat())
            .alpha(0f)
            .scaleX(0.01f)
            .scaleY(0.01f)
            .setDuration(120L)
            .withEndAction {
                finishingAction = false
                window.close(animate = false)
            }
            .start()
    }

    private fun animateFullscreen() {
        val layout = window.freeformLayout ?: return
        finishingAction = true
        updateAction(WindowAction.Fullscreen)
        val targetScale = max(layout.scaleX, 1.12f)
        updateWindowHostBounds(targetScale)
        layout.animate()
            .alpha(1f)
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(90L)
            .withEndAction {
                window.enterFullscreen {
                    finishingAction = false
                    if (window.freeformLayout === layout) animateBackToIdle()
                }
            }
            .start()
    }

    private fun animateBackToIdle() {
        val layout = window.freeformLayout ?: return
        updateAction(null)
        layout.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .withEndAction { resetWindowHostBounds() }
            .start()
    }

    private fun animatePressed(pressed: Boolean) {
        pillView.animate()
            .alpha(if (pressed) 1f else 0.8f)
            .scaleX(if (pressed) 1.15f else 1f)
            .setDuration(120L)
            .start()
    }

    private fun dp(value: Int): Int = (value * pillView.resources.displayMetrics.density).roundToInt()
}

class ScaleTouchListener(private val window: FreeformWindow, private val isRight: Boolean = true): View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f
    private var isMinimizeTriggered = false

    companion object {
        private const val MINIMIZE_THRESHOLD_DP = 160
        private const val MIN_WINDOW_SIZE_DP = 110
    }

    private fun dp(value: Int): Int =
        (value * window.context.resources.displayMetrics.density).roundToInt()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (!window.canInteract) return true
        val layout = window.freeformLayout ?: return true
        val freeformView = window.freeformView ?: return true
        
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                isMinimizeTriggered = false
                window.cancelPositionAnimation()
                window.showResizeVeil()
            }
            MotionEvent.ACTION_MOVE -> {
                val xDelta = if (isRight) (event.rawX - startX) else (startX - event.rawX)
                val yDelta = startY - event.rawY

                val currentWidth = layout.layoutParams.width
                val currentHeight = layout.layoutParams.height
                val maxWidth = window.defaultDisplayWidth
                val maxHeight = (window.defaultDisplayHeight * 0.9).roundToInt()

                val minimizeThresholdWidth = max(dp(MINIMIZE_THRESHOLD_DP), window.freeformConfig.minimizeThresholdWidth)
                val minimizeThresholdHeight = max(dp(MINIMIZE_THRESHOLD_DP), window.freeformConfig.minimizeThresholdHeight)
                val minAllowedWidth = max(dp(MIN_WINDOW_SIZE_DP), (minimizeThresholdWidth * 0.75f).roundToInt())
                val minAllowedHeight = max(dp(MIN_WINDOW_SIZE_DP), (minimizeThresholdHeight * 0.75f).roundToInt())

                val effXDelta = if (currentWidth <= minimizeThresholdWidth && xDelta < 0) xDelta * 0.3f else xDelta
                val effYDelta = if (currentHeight <= minimizeThresholdHeight && yDelta < 0) yDelta * 0.3f else yDelta

                var targetWidth = (currentWidth + effXDelta).roundToInt()
                var targetHeight = (currentHeight + effYDelta).roundToInt()

                if (targetWidth > targetHeight) {
                    if (xDelta < 0) targetWidth = targetHeight
                    else targetHeight = targetWidth
                }

                targetWidth = targetWidth.coerceIn(minAllowedWidth.coerceAtMost(maxWidth), maxWidth)
                targetHeight = targetHeight.coerceIn(minAllowedHeight.coerceAtMost(maxHeight), maxHeight)
                window.setWindowSize(targetWidth, targetHeight)

                val shouldMinimize = window.canMinimize &&
                    (targetWidth <= minimizeThresholdWidth || targetHeight <= minimizeThresholdHeight)
                if (shouldMinimize != isMinimizeTriggered) {
                    isMinimizeTriggered = shouldMinimize
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    window.showActionIcon(if (isMinimizeTriggered) WindowAction.Minimize else null)
                }

                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP -> {
                if (isMinimizeTriggered) {
                    isMinimizeTriggered = false
                    window.showActionIcon(null)
                    window.toggleMinimized()
                    return true
                }

                val surfaceTexture = freeformView.surfaceTexture
                if (surfaceTexture == null) {
                    window.restoreWindowSize()
                    window.hideResizeVeil()
                } else {
                    window.freeformConfig.width = layout.layoutParams.width
                    window.freeformConfig.height = layout.layoutParams.height
                    window.makeSureFreeformInScreen()
                    window.measureScale()
                    window.resizeFreeformDisplay()
                    window.hideResizeVeil(delayMillis = 250L)
                }
                window.onUserInteraction()
            }
            MotionEvent.ACTION_CANCEL -> {
                isMinimizeTriggered = false
                window.showActionIcon(null)
                window.restoreWindowSize()
                window.hideResizeVeil()
            }
        }
        return true
    }
}

/** Dragging moves the icon along its edge; holding it first also lets it switch edges. */
class MinimizedIconTouchListener(private val window: FreeformWindow) : View.OnTouchListener {
    private val touchSlop = ViewConfiguration.get(window.context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var startWindowY = 0
    private var dragging = false
    private var held = false
    private var pressedView: View? = null
    private val holdRunnable = Runnable {
        held = true
        pressedView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (!window.canInteract) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                window.cancelPositionAnimation()
                startX = event.rawX
                startY = event.rawY
                startWindowY = window.windowParams.y
                dragging = false
                held = false
                pressedView = v
                v.removeCallbacks(holdRunnable)
                v.postDelayed(holdRunnable, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                val deltaY = event.rawY - startY
                val moved = hypot(event.rawX - startX, deltaY) > touchSlop
                if (moved) v.removeCallbacks(holdRunnable)
                if (dragging || abs(deltaY) > touchSlop || (held && moved)) {
                    dragging = true
                    moveIcon(event)
                }
            }
            MotionEvent.ACTION_UP -> {
                v.removeCallbacks(holdRunnable)
                if (dragging) {
                    moveIcon(event)
                    window.onUserInteraction()
                } else if (!held && hypot(event.rawX - startX, event.rawY - startY) <= touchSlop) {
                    v.performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> v.removeCallbacks(holdRunnable)
        }
        return true
    }

    private fun moveIcon(event: MotionEvent) {
        val y = startWindowY + (event.rawY - startY).roundToInt()
        if (held) window.moveMinimizedIcon(y, event.rawX > window.defaultDisplayWidth / 2f)
        else window.moveMinimizedIcon(y)
    }
}
