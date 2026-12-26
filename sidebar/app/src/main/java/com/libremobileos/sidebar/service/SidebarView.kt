package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeRect
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.ui.theme.SidebarTheme
import com.libremobileos.sidebar.utils.BubbleHelper
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.SidebarSplitHelper
import kotlin.math.roundToInt

/**
 * @author KindBrave
 * @since 2023/9/26
 */
class SidebarView(
    private val context: Context,
    private val viewModel: ServiceViewModel,
    private val callback: Callback
) : SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle get() = lifecycleRegistry

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private val composeView: View
    private var sidebarPositionY = 0
    private var isShowing = false
    private var isRemoved = false
    private var isDetached = false
    private var open by mutableStateOf(true)
    private var isDraggingForSplit by mutableStateOf(false)
    private var isFullscreenDrag = false
    private var activeDragApp: AppInfo? = null
    private var activeDropPosition = SidebarSplitHelper.SPLIT_POSITION_UNDEFINED
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val splitDragOverlay = SidebarSplitDragOverlay(context, windowManager)
    private val layoutParams = LayoutParams()
    private val logger = Logger(TAG)
    private val handler = Handler(Looper.getMainLooper())

    private val sharedPrefs by lazy {
        context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
    }

    companion object {
        private const val PACKAGE = "com.libremobileos.freeform"
        private const val ACTION = "com.libremobileos.freeform.START_FREEFORM"
        private const val TAG = "SidebarView"
        private const val PILL_HANDOVER_MS = 50L
        private const val DETACH_TIMEOUT_MS = 700L
        private const val SPLIT_CANCEL_EDGE_DP = 40f
    }

    init {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        composeView = object : AbstractComposeView(context) {
            private val backCallback = OnBackInvokedCallback { removeView() }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    backCallback
                )
            }

            override fun onDetachedFromWindow() {
                findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
                super.onDetachedFromWindow()
            }

            @Composable
            override fun Content() {
                SidebarTheme {
                    SidebarComposeView(
                        viewModel = viewModel,
                        open = open,
                        isDraggingForSplit = isDraggingForSplit,
                        pillBounds = ::getPillBoundsInWindow,
                        pillColor = Color(context.getColor(R.color.sideline_pill))
                            .copy(alpha = sharedPrefs.getFloat(SidebarService.SLIDER_TRANSPARENCY, 1f)),
                        onOpening = { callback.onPillReplaced() },
                        onClosed = {
                            callback.onPillRestored()
                            handler.postDelayed({ detachView() }, PILL_HANDOVER_MS)
                        },
                        launchApp = { launchApp(it) },
                        launchAppInFreeform = { launchAppInFreeform(it) },
                        onSplitDragStart = ::startSplitDrag,
                        onSplitDragMove = ::updateSplitDrag,
                        onSplitDragEnd = ::finishSplitDrag,
                        closeSidebar = { removeView() },
                        modifier = Modifier
                            .fillMaxHeight()
                            .wrapContentWidth()
                    )
                }
            }
        }.apply {
            setViewTreeLifecycleOwner(this@SidebarView)
            setViewTreeSavedStateRegistryOwner(this@SidebarView)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
    }

    private fun launchApp(appInfo: AppInfo) {
        if (BubbleHelper.launchIfPreferred(context, appInfo)) {
            removeView()
        } else {
            launchAppInFreeform(appInfo)
        }
    }

    private fun launchAppFullscreen(appInfo: AppInfo) {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(appInfo.packageName, appInfo.activityName)
            setPackage(appInfo.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        val options = ActivityOptions.makeBasic().apply {
            launchWindowingMode = WindowConfiguration.WINDOWING_MODE_FULLSCREEN
        }
        runCatching {
            context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(appInfo.userId))
        }.onFailure { e ->
            logger.e("Failed to launch ${appInfo.packageName} fullscreen", e)
        }
    }

    private fun launchAppInFreeform(appInfo: AppInfo) {
        val intent = Intent(ACTION).apply {
            setPackage(PACKAGE)
            putExtra("packageName", appInfo.packageName)
            putExtra("activityName", appInfo.activityName)
            putExtra("userId", appInfo.userId)
        }
        context.sendBroadcastAsUser(intent, UserHandle(UserHandle.USER_CURRENT))
        removeView()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showView() {
        if (isShowing || isRemoved) return

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = 0
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        updateSidebarPosition()
        isShowing = true

        composeView.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP && !isDraggingForSplit) removeView()
            true
        }

        handler.post {
            if (isRemoved) return@post
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            runCatching {
                windowManager.addView(composeView, layoutParams)
            }.onFailure {
                logger.e("wm.addView failed, bail out", it)
                removeView()
            }
        }
    }

    fun removeView() {
        if (isRemoved) return

        logger.d("removeView")
        isRemoved = true
        isShowing = false
        handler.post {
            if (composeView.parent == null) {
                detachView()
                return@post
            }
            layoutParams.flags = layoutParams.flags or
                    LayoutParams.FLAG_NOT_TOUCHABLE or
                    LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { windowManager.updateViewLayout(composeView, layoutParams) }
                .onFailure { logger.e("failed to updateViewLayout: ", it) }
            open = false
            handler.postDelayed({ detachView() }, DETACH_TIMEOUT_MS)
        }
    }

    private fun detachView() {
        if (isDetached) return
        isDetached = true
        if (isDraggingForSplit) {
            val wasFullscreen = isFullscreenDrag
            isDraggingForSplit = false
            isFullscreenDrag = false
            activeDragApp = null
            activeDropPosition = SidebarSplitHelper.SPLIT_POSITION_UNDEFINED
            if (!wasFullscreen) {
                SidebarSplitHelper.cancelDragPreview()
            }
        }
        splitDragOverlay.destroyImmediate()
        if (composeView.parent != null) {
            runCatching { windowManager.removeViewImmediate(composeView) }
                .onFailure { logger.e("wm.removeViewImmediate failed", it) }
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        callback.onRemove()
    }

    private fun startSplitDrag(appInfo: AppInfo, rawX: Float, rawY: Float): Boolean {
        if (isRemoved || isDraggingForSplit) return false
        val splitPreviewReady = SidebarSplitHelper.beginDragPreview(context)
        val initialPos = resolveDropPosition(rawX, rawY)
        activeDragApp = appInfo
        activeDropPosition = initialPos
        isFullscreenDrag = !splitPreviewReady
        isDraggingForSplit = true
        splitDragOverlay.show(appInfo, rawX, rawY, initialPos, fullscreenOnly = isFullscreenDrag)
        if (!isFullscreenDrag) {
            SidebarSplitHelper.updateDragTarget(initialPos)
        }
        composeView.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
        return true
    }

    private fun updateSplitDrag(rawX: Float, rawY: Float) {
        if (!isDraggingForSplit) return
        val newPos = resolveDropPosition(rawX, rawY)
        if (newPos != activeDropPosition) {
            activeDropPosition = newPos
            if (!isFullscreenDrag) {
                SidebarSplitHelper.updateDragTarget(newPos)
                composeView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
        splitDragOverlay.updatePointer(rawX, rawY, newPos)
    }

    private fun finishSplitDrag(commit: Boolean) {
        if (!isDraggingForSplit) return
        val app = activeDragApp
        val pos = activeDropPosition
        val fullscreen = isFullscreenDrag
        isDraggingForSplit = false
        isFullscreenDrag = false
        activeDragApp = null
        activeDropPosition = SidebarSplitHelper.SPLIT_POSITION_UNDEFINED

        if (commit && app != null && pos != SidebarSplitHelper.SPLIT_POSITION_UNDEFINED) {
            composeView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            if (fullscreen) {
                splitDragOverlay.dismissWithCancel()
                launchAppFullscreen(app)
            } else {
                splitDragOverlay.dismissWithCommit(pos)
                SidebarSplitHelper.commitDrop(context, app, pos)
            }
            removeView()
        } else {
            splitDragOverlay.dismissWithCancel()
            if (!fullscreen) {
                SidebarSplitHelper.cancelDragPreview()
            }
        }
    }

    private fun resolveDropPosition(rawX: Float, rawY: Float): Int {
        val bounds = windowManager.currentWindowMetrics.bounds
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val cancelEdgePx = SPLIT_CANCEL_EDGE_DP * context.resources.displayMetrics.density
        val onRight = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1) == 1
        if ((onRight && rawX >= width - cancelEdgePx) || (!onRight && rawX <= cancelEdgePx)) {
            return SidebarSplitHelper.SPLIT_POSITION_UNDEFINED
        }
        return if (height >= width) {
            if (rawY < height * 0.5f) {
                SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT
            } else {
                SidebarSplitHelper.SPLIT_POSITION_BOTTOM_OR_RIGHT
            }
        } else {
            if (rawX < width * 0.5f) {
                SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT
            } else {
                SidebarSplitHelper.SPLIT_POSITION_BOTTOM_OR_RIGHT
            }
        }
    }

    fun updateSidebarPosition() {
        val screenHeight = context.resources.displayMetrics.heightPixels
        val sidebarHeight = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            screenHeight / 3
        } else {
            (screenHeight * 0.8f).roundToInt()
        }

        val onRight = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1) == 1
        val margins = PanelVerticalMargin.value * 2 * context.resources.displayMetrics.density
        sidebarPositionY = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
        } else {
            0
        }

        layoutParams.apply {
            width = LayoutParams.WRAP_CONTENT
            height = (sidebarHeight + margins.roundToInt()).coerceAtMost(screenHeight)
            gravity = Gravity.CENTER_VERTICAL or if (onRight) Gravity.RIGHT else Gravity.LEFT
            x = 0
            y = sidebarPositionY
        }

        logger.d("updateSidebarPosition: onRight=$onRight posY=$sidebarPositionY" +
                " lp.y=${layoutParams.y} height=${layoutParams.height}")

        if (isShowing) {
            handler.post {
                runCatching {
                    windowManager.updateViewLayout(composeView, layoutParams)
                }.onFailure { e ->
                    logger.e("failed to updateViewLayout: ", e)
                }
            }
        }
    }

    private fun getPillBoundsInWindow(): Rect? {
        val bounds = callback.getPillBoundsOnScreen() ?: return null
        val location = IntArray(2).also { composeView.getLocationOnScreen(it) }
        return bounds.toComposeRect().translate(-location[0].toFloat(), -location[1].toFloat())
    }

    interface Callback {
        fun getPillBoundsOnScreen(): RectF?
        fun onPillReplaced()
        fun onPillRestored()
        fun onRemove()
    }
}
