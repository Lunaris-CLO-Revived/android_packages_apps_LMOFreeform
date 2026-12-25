package com.libremobileos.freeform.server.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Process
import android.provider.Settings
import android.util.Size
import android.util.Slog
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.DisplayInfo
import android.view.Gravity
import android.view.InputDevice
import android.view.MenuInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupMenu
import com.android.server.LocalServices
import com.android.server.ServiceThread
import com.android.server.wm.LMOFreeformImeHelper
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    private val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig
): TextureView.SurfaceTextureListener, ILMOFreeformDisplayCallback.Stub(), View.OnTouchListener,
    WindowManagerInternal.DisplaySecureContentListener {

    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowManagerInt = LocalServices.getService(WindowManagerInternal::class.java)
    val windowParams = WindowManager.LayoutParams()
    private var resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    var freeformLayout: ViewGroup? = null
    var freeformWindowView: ViewGroup? = null
    var freeformView: TextureView? = null
    private var moveHandleIconView: ImageView? = null
    private var minimizedIconView: View? = null
    private var minimizedAppIconView: View? = null
    private var minimizedY: Int? = null
    private var minimizedOnRight = true
    private var actionsMenu: PopupMenu? = null
    private var veilView: ViewGroup? = null
    private val hideResizeVeilRunnable = Runnable {
        freeformView?.visibility = View.VISIBLE
        veilView?.visibility = View.GONE
    }
    private var displayId = Display.INVALID_DISPLAY
    private var displayRequested = false
    private var hasTopFocus = false
    private val focusChangeListener = WindowManagerInternal.WindowFocusChangeListener {
        val focusedDisplayId = windowManagerInt.topFocusedDisplayId
        postOnHandler {
            val id = displayId
            if (id == Display.INVALID_DISPLAY) return@postOnHandler
            val focused = focusedDisplayId == id
            if (hasTopFocus != focused) {
                hasTopFocus = focused
                LMOFreeformImeHelper.clearImeRequests(id)
            }
        }
    }
    private var keepSurfaceTexture = false
    private var restoreBufferSize = false
    private val lastConfig = Configuration(context.resources.configuration)
    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isDestroyed) return
            val config = this@FreeformWindow.context.resources.configuration
            val changes = lastConfig.updateFrom(config)
            if (changes and CHROME_CONFIG_CHANGES == 0) return
            if (changes and ActivityInfo.CONFIG_DENSITY != 0 && config.densityDpi > 0) {
                freeformConfig.densityDpi = config.densityDpi
            }
            runCatching { recreateChrome() }.onFailure {
                Slog.e(TAG, "Could not refresh freeform controls", it)
                destroy("recreateChrome failed", shouldRemoveTask = true)
            }
        }
    }
    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    var defaultDisplayRotation = context.display.rotation
    private val defaultDisplayInfo = DisplayInfo()
    @Volatile private var isClosing = false
    private var isTaskRemoved = false
    private var isEnteringFullscreen = false
    private var positionAnimator: ValueAnimator? = null
    val canInteract: Boolean
        get() = !isDestroyed && !isClosing && !isEnteringFullscreen

    private val clearWindowAnimationsRunnable = Runnable {
        val host = freeformWindowView ?: return@Runnable
        if (!isDestroyed && !isClosing) clearWindowAnimations(host)
    }
    private val finishCloseRunnable = Runnable { destroy("close()", shouldRemoveTask = !isTaskRemoved) }
    // Keep blocking task and display operations off the window thread.
    private val workerThread =
        ServiceThread("FreeformWindow", Process.THREAD_PRIORITY_DISPLAY, false /* allowIo */)
            .apply { start() }
    private val workerHandler = workerThread.threadHandler
    
    @Volatile private var isDestroyed = false
    private var landscapeImeSizeLimit: Size? = null
    private val updateImeLayoutRunnable = Runnable { updateImeLayout() }

    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        private val info = DisplayInfo()

        override fun onDisplayAdded(displayId: Int) {}

        override fun onDisplayRemoved(displayId: Int) {}

        override fun onDisplayChanged(displayId: Int) {
            if (!canInteract || displayId != Display.DEFAULT_DISPLAY) return
            val display = displayManager.getDisplay(displayId) ?: return
            if (!display.getDisplayInfo(info)) return
            if (info.rotation == defaultDisplayRotation && info.appWidth == defaultDisplayWidth &&
                info.appHeight == defaultDisplayHeight
            ) return

            defaultDisplayWidth = info.appWidth
            defaultDisplayHeight = info.appHeight
            defaultDisplayRotation = info.rotation
            measureSize()
            actionsMenu?.dismiss()
            changeOrientation()
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val SIDEBAR_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APPS_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val MINIMIZED_LAYOUT = "view_freeform_minimized"
        private const val ACTIONS_MENU = "freeform_window_actions"
        private const val ENTER_ANIM_DURATION_MS = 500L
        private const val CLOSE_ANIM_DURATION_MS = 200L
        private const val CLOSE_ANIM_SCALE = 0.85f
        private val CLOSE_ANIM_INTERPOLATOR = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
        // Let a task finish transitioning to the default display before releasing its old display.
        private const val DISPLAY_RELEASE_DELAY_MS = 500L
        private const val CHROME_CONFIG_CHANGES = ActivityInfo.CONFIG_UI_MODE or
                ActivityInfo.CONFIG_DENSITY or ActivityInfo.CONFIG_FONT_SCALE or
                ActivityInfo.CONFIG_ASSETS_PATHS
        private const val CONTROL_MODE_SETTING = "freeform_control_mode"
        private const val CONTROL_MODE_BUTTON = "Button"
        private const val CONTROL_MODE_GESTURE = "Gesture"
        private const val LEGACY_BUTTON_MODE = "0"
        private const val LEGACY_GESTURE_MODE = "1"
    }

    fun initialize() {
        if (!LMOFreeformServiceHolder.ping()) {
            Slog.e(TAG, "FreeformWindow init failed: service not running")
            destroy("init:service not running")
            return
        }
        val added = runCatching {
            populateFreeformConfig()
            addFreeformView()
        }.onFailure { Slog.e(TAG, "FreeformWindow init failed", it) }.getOrDefault(false)
        if (!added) destroy("init:addFreeform failed")
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (isDestroyed || isClosing) return
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
        if (displayRequested) return
        displayRequested = true
        val config = freeformConfig.copy()
        val surface = Surface(surfaceTexture)
        workerHandler.post {
            if (isDestroyed || isClosing) {
                surface.release()
                return@post
            }
            runCatching { LMOFreeformServiceHolder.createDisplay(config, appConfig, surface, this) }
                .onFailure {
                    surface.release()
                    Slog.e(TAG, "Could not create the freeform display", it)
                    postOnHandler { destroy("createDisplay failed") }
                }
        }
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        return !keepSurfaceTexture
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        if (restoreBufferSize) {
            restoreBufferSize = false
            surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
        }
    }

    override fun onDisplayAdd(displayId: Int) {
        postOnHandler {
            if (isClosing || this.displayId != Display.INVALID_DISPLAY) return@postOnHandler
            if (displayId == Display.INVALID_DISPLAY) {
                destroy("Display unavailable")
                return@postOnHandler
            }
            this.displayId = displayId
            val listener = FreeformTaskStackListener(displayId, this)
            freeformTaskStackListener = listener
            workerHandler.post {
                if (isDestroyed || isClosing) return@post
                val launched = runCatching { launchOnDisplay(displayId, listener) }
                    .onFailure { Slog.e(TAG, "Could not launch the freeform task", it) }
                    .getOrDefault(false)
                if (!launched) postOnHandler { destroy("startApp failed") }
            }
        }
    }

    private fun launchOnDisplay(displayId: Int, listener: FreeformTaskStackListener): Boolean {
        val taskManager = SystemServiceHolder.activityTaskManager
        taskManager.registerTaskStackListener(listener)
        if (appConfig.taskId != -1) {
            listener.taskId = appConfig.taskId
            val moved = runCatching {
                taskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
            }.onFailure { Slog.w(TAG, "Could not move task ${appConfig.taskId} to display $displayId", it) }
                .isSuccess
            if (moved) return true
            listener.taskId = -1
        }
        if (isDestroyed || isClosing) return false
        if (appConfig.userId == -100) {
            val pendingIntent = appConfig.pendingIntent ?: return false
            return LMOFreeformServiceHolder.startPendingIntent(pendingIntent, displayId)
        }
        return LMOFreeformServiceHolder.startApp(context, appConfig, displayId)
    }

    override fun onDisplayHasSecureWindowOnScreenChanged(displayId: Int, hasSecureWindowOnScreen: Boolean) {
        handler.post {
            if (isDestroyed || displayId != this.displayId) return@post
            val layout = freeformWindowView ?: return@post
            windowParams.flags = if (hasSecureWindowOnScreen) {
                windowParams.flags or WindowManager.LayoutParams.FLAG_SECURE
            } else {
                windowParams.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            runCatching { windowManager.updateViewLayout(layout, windowParams) }
                .onFailure { Slog.e(TAG, "updateViewLayout failed: $it") }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        if (!canInteract || freeformConfig.isMinimized || displayId == Display.INVALID_DISPLAY) return true
        val newEvent = MotionEvent.obtain(event)
        try {
            val scaleX = freeformConfig.freeformWidth.toFloat() / view.width.coerceAtLeast(1)
            val scaleY = freeformConfig.freeformHeight.toFloat() / view.height.coerceAtLeast(1)
            val scaleMatrix = Matrix().apply { setScale(scaleX, scaleY) }
            newEvent.transform(scaleMatrix)
            newEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            LMOFreeformServiceHolder.touch(newEvent, displayId)
        } catch (e: RuntimeException) {
            Slog.w(TAG, "Could not forward touch to display $displayId", e)
        } finally {
            newEvent.recycle()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) onUserInteraction()
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        if (context.display.getDisplayInfo(defaultDisplayInfo)) {
            defaultDisplayWidth = defaultDisplayInfo.appWidth
            defaultDisplayHeight = defaultDisplayInfo.appHeight
            defaultDisplayRotation = defaultDisplayInfo.rotation
        }
        measureSize()
        measureScale()
        freeformConfig.apply {
            refreshRate = defaultDisplayInfo.refreshRate
            presentationDeadlineNanos = defaultDisplayInfo.presentationDeadlineNanos
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    fun measureSize() {
        val isPortrait = defaultDisplayRotation == Surface.ROTATION_0 ||
                defaultDisplayRotation == Surface.ROTATION_180
        freeformConfig.apply {
            height = (defaultDisplayHeight * (if (isPortrait) 0.4 else 0.7)).roundToInt()
            width = if (isPortrait) {
                (defaultDisplayWidth * 0.7).roundToInt()
            } else {
                // Landscape: increase width by 1.6x while preserving aspect ratio base
                val baseWidth = defaultDisplayHeight * defaultDisplayHeight / defaultDisplayWidth
                (baseWidth * 1.6).roundToInt()
            }
            dlog(TAG, "measureSize: isPortrait=$isPortrait width=$width height=$height")
        }
    }

    fun measureScale() {
        freeformConfig.apply {
            val widthScale = min(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / min(width, height)
            val heightScale = max(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / max(width, height)
            scale = min(widthScale, heightScale)
            freeformWidth = (width * scale).roundToInt()
            freeformHeight = (height * scale).roundToInt()
            dlog(TAG, "measureScale: $scale freeformWidth=$freeformWidth freeformHeight=$freeformHeight")
        }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        dlog(TAG, "addFreeformView")
        val view = FreeformTextureView(context).apply {
            setOnTouchListener(this@FreeformWindow)
            surfaceTextureListener = this@FreeformWindow
        }
        freeformView = view
        val windowView = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val size = freeformLayout?.layoutParams
                val limit = landscapeImeSizeLimit
                if (size == null || limit == null || freeformConfig.isMinimized) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }

                val width = size.width
                val height = size.height
                val scale = min(limit.width.toFloat() / width, limit.height.toFloat() / height)
                if (scale >= 1f) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }

                size.width = (width * scale).roundToInt().coerceIn(1, limit.width)
                size.height = (height * scale).roundToInt().coerceIn(1, limit.height)
                try {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                } finally {
                    size.width = width
                    size.height = height
                }
            }
        }.apply {
            setOnApplyWindowInsetsListener { _, insets ->
                handler.removeCallbacks(updateImeLayoutRunnable)
                handler.post(updateImeLayoutRunnable)
                insets
            }
            clipChildren = false
            clipToPadding = false
        }
        val layout = inflateChrome(resourceHolder) ?: return false
        attachChrome(windowView, layout, view)
        freeformWindowView = windowView
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            privateFlags = privateFlags or
                    WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    WindowManager.LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            receiveInsetsIgnoringZOrder = true
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setFitInsetsTypes(WindowInsets.Type.systemBars())
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }
        // Set initial positioning based on sidebar position
        setSidebarAwarePosition()
        
        runCatching {
            windowManager.addView(windowView, windowParams)
            handler.postDelayed(clearWindowAnimationsRunnable, ENTER_ANIM_DURATION_MS)
            displayManager.registerDisplayListener(displayListener, handler)
            windowManagerInt.registerDisplaySecureContentListener(this)
            windowManagerInt.registerWindowFocusChangeListener(focusChangeListener)
            context.registerReceiver(configReceiver,
                IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED), null, handler)
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun inflateChrome(resourceHolder: RemoteResourceHolder): ViewGroup? {
        val layout = resourceHolder.getLayout(FREEFORM_LAYOUT) ?: return null
        val minimized = resourceHolder.getLayout(MINIMIZED_LAYOUT) ?: return null
        val minimizedWidth = resourceHolder.getDimensionPixelSize("minimized_container_width") ?: return null
        val minimizedHeight = resourceHolder.getDimensionPixelSize("minimized_container_height") ?: return null
        minimized.layoutParams = FrameLayout.LayoutParams(minimizedWidth, minimizedHeight)
        val minimizedImage = resourceHolder.getLayoutChildViewByTag<ImageView>(
            minimized, "minimizedIconImage"
        ) ?: return null
        val handle = resourceHolder.getLayoutChildViewByTag<View>(layout, "moveHandle") ?: return null
        val moveHandleIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(layout, "moveHandleIcon") ?: return null
        val veilView = resourceHolder.getLayoutChildViewByTag<ViewGroup>(layout, "veilView") ?: return null
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(layout, "leftScaleView") ?: return null
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(layout, "rightScaleView") ?: return null
        val gesturePillTouchView = resourceHolder.getLayoutChildViewByTag<View>(layout, "gesturePillTouchView") ?: return null
        val gesturePillView = resourceHolder.getLayoutChildViewByTag<View>(layout, "gesturePill") ?: return null
        val arrowBackView = resourceHolder.getLayoutChildViewByTag<View>(layout, "arrowBack") ?: return null
        val veilAppIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(layout, "veilAppIcon") ?: return null

        val packageManager = context.packageManager
        val appIcon = runCatching { packageManager.getApplicationIcon(appConfig.packageName) }
            .onFailure { Slog.w(TAG, "Failed to load the freeform app icon", it) }
            .getOrNull()
        veilAppIconView.setImageDrawable(appIcon)
        minimizedImage.setImageDrawable(
            appIcon?.constantState?.newDrawable(minimizedImage.resources)
                ?: appIcon ?: packageManager.defaultActivityIcon
        )
        minimized.setOnClickListener { toggleMinimized() }
        minimized.setOnTouchListener(MinimizedIconTouchListener(this))
        handle.setOnClickListener { showWindowActions(it) }
        handle.setOnTouchListener(MoveTouchListener(this))
        if (isGestureMode) {
            gesturePillTouchView.setOnClickListener { goBack() }
            gesturePillTouchView.setOnTouchListener(PillGestureController(this, gesturePillView))
        } else {
            gesturePillTouchView.visibility = View.GONE
            arrowBackView.visibility = View.VISIBLE
            arrowBackView.setOnClickListener { goBack() }
        }
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        this.resourceHolder = resourceHolder
        this.moveHandleIconView = moveHandleIconView
        this.minimizedIconView = minimized
        this.minimizedAppIconView = minimizedImage
        this.veilView = veilView
        return layout
    }

    private fun attachChrome(host: ViewGroup, layout: ViewGroup, view: TextureView) {
        freeformLayout = layout
        layout.addView(view, 0, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        host.addView(layout, FrameLayout.LayoutParams(
            freeformConfig.width, freeformConfig.height, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        ))
        minimizedIconView?.let { host.addView(it) }
        updateMinimizedVisibility()
    }

    private fun recreateChrome() {
        if (isClosing) return
        val host = freeformWindowView ?: return
        val oldLayout = freeformLayout ?: return
        val oldMinimizedIcon = minimizedIconView
        val view = freeformView ?: return
        val layout = inflateChrome(RemoteResourceHolder(context, FREEFORM_PACKAGE)) ?: return
        cancelPositionAnimation()
        hideResizeVeil()
        actionsMenu?.dismiss()

        // Reuse the display's texture while moving the TextureView into the updated layout.
        val texture = view.surfaceTexture
        keepSurfaceTexture = true
        try {
            oldLayout.removeView(view)
            host.removeView(oldLayout)
            oldMinimizedIcon?.let { host.removeView(it) }
        } finally {
            keepSurfaceTexture = false
        }
        if (texture != null && view.surfaceTexture == null) {
            view.setSurfaceTexture(texture)
            restoreBufferSize = true
        }
        attachChrome(host, layout, view)
        windowParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        windowParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        if (freeformConfig.isMinimized) positionMinimizedIcon()
        windowManager.updateViewLayout(host, windowParams)
        updateImeLayout()
        resizeFreeformDisplay()
    }

    private fun clearWindowAnimations(host: View) {
        if (windowParams.windowAnimations == 0) return
        windowParams.windowAnimations = 0
        if (host.parent != null) {
            runCatching { windowManager.updateViewLayout(host, windowParams) }
                .onFailure { Slog.w(TAG, "Could not clear freeform window animations", it) }
        }
    }

    fun raise(): Boolean {
        if (!canInteract || actionsMenu != null) return false
        val host = freeformWindowView ?: return false
        if (!host.isAttachedToWindow) return false
        val view = freeformView ?: return false
        val texture = view.surfaceTexture ?: return false

        handler.removeCallbacks(clearWindowAnimationsRunnable)
        clearWindowAnimations(host)
        keepSurfaceTexture = true
        try {
            windowManager.removeViewImmediate(host)
        } catch (e: Exception) {
            Slog.e(TAG, "Could not detach freeform window to raise it", e)
            return false
        } finally {
            keepSurfaceTexture = false
        }

        return runCatching {
            view.setSurfaceTexture(texture)
            restoreBufferSize = true
            windowManager.addView(host, windowParams)
        }.onFailure {
            Slog.e(TAG, "Could not reattach freeform window", it)
            texture.release()
            destroy("raise failed", shouldRemoveTask = true)
        }.isSuccess
    }

    private fun updateImeLayout() {
        if (!canInteract) return
        val window = freeformWindowView ?: return
        if (!window.isAttachedToWindow) return

        val systemBars = WindowInsets.Type.systemBars()
        val ime = WindowInsets.Type.ime()
        val imeFitTypes = systemBars or ime or WindowInsets.Type.displayCutout()
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val sizeLimit = if (!freeformConfig.isMinimized && bounds.width() > bounds.height()) {
            val insets = metrics.windowInsets
            if (insets.getInsets(ime).bottom > 0) {
                val safeInsets = insets.getInsets(imeFitTypes)
                Size(
                    (bounds.width() - safeInsets.left - safeInsets.right).coerceAtLeast(1),
                    (bounds.height() - safeInsets.top - safeInsets.bottom).coerceAtLeast(1)
                )
            } else {
                null
            }
        } else {
            null
        }
        if (landscapeImeSizeLimit == sizeLimit) return
        landscapeImeSizeLimit = sizeLimit

        windowParams.apply {
            if (sizeLimit != null) {
                flags = flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()
                setFitInsetsTypes(imeFitTypes)
            } else {
                flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                setFitInsetsTypes(systemBars)
            }
        }
        windowManager.updateViewLayout(window, windowParams)
        window.requestLayout()
    }

    private fun showWindowActions(anchor: View) {
        if (!canInteract || !anchor.isAttachedToWindow || actionsMenu != null) return

        val resources = anchor.resources
        val menuId = resources.getIdentifier(ACTIONS_MENU, "menu", FREEFORM_PACKAGE)
        if (menuId == 0) {
            Slog.w(TAG, "Missing window actions menu")
            return
        }
        val popupContext = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault_DayNight)
        val popup = PopupMenu(popupContext, anchor, Gravity.END)
        MenuInflater(anchor.context).inflate(menuId, popup.menu)
        for (index in 0 until popup.menu.size()) {
            val item = popup.menu.getItem(index)
            when (resources.getResourceEntryName(item.itemId)) {
                "freeform_fullscreen" -> item.isVisible = canEnterFullscreen
                "freeform_minimize" -> item.isVisible = canMinimize
            }
        }
        popup.setOnMenuItemClickListener {
            when (resources.getResourceEntryName(it.itemId)) {
                "freeform_minimize" -> toggleMinimized()
                "freeform_fullscreen" -> enterFullscreen()
                "freeform_close" -> close()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.setOnDismissListener {
            actionsMenu = null
            onUserInteraction()
        }
        runCatching { popup.show() }
            .onSuccess { actionsMenu = popup }
            .onFailure { Slog.w(TAG, "Failed to show window actions", it) }
    }

    fun toggleMinimized() {
        if (!canInteract || !canMinimize) return
        val host = freeformWindowView ?: return
        val minimizing = !freeformConfig.isMinimized
        cancelPositionAnimation()
        hideResizeVeil()
        if (minimizing && freeformView?.surfaceTexture == null) {
            restoreWindowSize()
            return
        }
        freeformConfig.isMinimized = minimizing
        windowParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        windowParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        if (minimizing) {
            freeformConfig.expandedX = windowParams.x
            freeformConfig.expandedY = windowParams.y
            windowParams.flags = windowParams.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
            positionMinimizedIcon()
        } else {
            windowParams.gravity = Gravity.NO_GRAVITY
            windowParams.x = freeformConfig.expandedX
            windowParams.y = freeformConfig.expandedY
            windowParams.flags = windowParams.flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            restoreWindowSize()
        }
        updateMinimizedVisibility()
        updateImeLayout()
        windowManager.updateViewLayout(host, windowParams)
        if (!minimizing) makeSureFreeformInScreen()
        onUserInteraction()
    }

    private fun updateMinimizedVisibility() {
        val minimized = freeformConfig.isMinimized
        freeformLayout?.visibility = if (minimized) View.GONE else View.VISIBLE
        minimizedIconView?.visibility = if (minimized) View.VISIBLE else View.GONE
    }

    private fun positionMinimizedIcon() {
        val icon = minimizedIconView ?: return
        val mirror = if (minimizedOnRight) 1f else -1f
        icon.scaleX = mirror
        minimizedAppIconView?.scaleX = mirror
        val edge = if (minimizedOnRight) Gravity.RIGHT else Gravity.LEFT
        windowParams.gravity = edge or Gravity.CENTER_VERTICAL
        windowParams.x = -icon.paddingRight
        windowParams.y = clampMinimizedY(minimizedY ?: (-defaultDisplayHeight * 0.35f).roundToInt())
    }

    fun moveMinimizedIcon(y: Int, onRight: Boolean = minimizedOnRight) {
        if (!canInteract || !freeformConfig.isMinimized) return
        minimizedY = clampMinimizedY(y)
        minimizedOnRight = onRight
        positionMinimizedIcon()
        setWindowPosition(windowParams.x, windowParams.y)
    }

    private fun clampMinimizedY(y: Int): Int {
        val iconHeight = minimizedIconView?.layoutParams?.height ?: return y
        val maxY = ((defaultDisplayHeight - iconHeight) / 2).coerceAtLeast(0)
        return y.coerceIn(-maxY, maxY)
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        if (!canInteract || freeformConfig.isMinimized) return
        cancelPositionAnimation()
        val size = freeformLayout?.layoutParams ?: return
        val maxX = ((defaultDisplayWidth - size.width) / 2).coerceAtLeast(0)
        val maxY = ((defaultDisplayHeight - size.height) / 2).coerceAtLeast(0)
        val x = windowParams.x.coerceIn(-maxX, maxX)
        val y = windowParams.y.coerceIn(-maxY, maxY)
        if (x != windowParams.x || y != windowParams.y) {
            val animator = FreeformAnimation.moveInScreenAnimator(this, x, y, 300L)
            positionAnimator = animator
            animator.start()
        }
    }

    fun cancelPositionAnimation() {
        positionAnimator?.cancel()
        positionAnimator = null
    }

    fun setWindowPosition(x: Int, y: Int) {
        if (!canInteract) return
        val host = freeformWindowView ?: return
        if (host.parent == null) return
        windowParams.x = x
        windowParams.y = y
        windowManager.updateViewLayout(host, windowParams)
    }

    fun showResizeVeil() {
        handler.removeCallbacks(hideResizeVeilRunnable)
        freeformView?.visibility = View.INVISIBLE
        veilView?.visibility = View.VISIBLE
    }

    fun hideResizeVeil(delayMillis: Long = 0L) {
        handler.removeCallbacks(hideResizeVeilRunnable)
        if (delayMillis == 0L) hideResizeVeilRunnable.run()
        else handler.postDelayed(hideResizeVeilRunnable, delayMillis)
    }

    fun setWindowSize(width: Int, height: Int) {
        val layout = freeformLayout ?: return
        layout.layoutParams = layout.layoutParams.apply {
            this.width = width
            this.height = height
        }
    }

    fun resizeFreeformDisplay() {
        val width = freeformConfig.freeformWidth
        val height = freeformConfig.freeformHeight
        val densityDpi = freeformConfig.densityDpi
        freeformView?.surfaceTexture?.setDefaultBufferSize(width, height)
        workerHandler.post {
            if (!isDestroyed) {
                runCatching { LMOFreeformServiceHolder.resizeFreeform(this, width, height, densityDpi) }
                    .onFailure { Slog.e(TAG, "Could not resize the freeform display", it) }
            }
        }
    }

    fun restoreWindowSize() {
        setWindowSize(freeformConfig.width, freeformConfig.height)
    }

    fun changeOrientation() {
        if (!canInteract) return
        restoreWindowSize()
        if (freeformConfig.isMinimized) {
            positionMinimizedIcon()
            freeformWindowView?.let { windowManager.updateViewLayout(it, windowParams) }
        }
        updateImeLayout()
        makeSureFreeformInScreen()
        measureScale()
        resizeFreeformDisplay()
    }

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    fun goBack() {
        if (!canInteract || displayId == Display.INVALID_DISPLAY) return
        LMOFreeformServiceHolder.back(displayId)
        onUserInteraction()
    }

    fun onUserInteraction() {
        postOnHandler { FreeformWindowManager.raiseWindow(this) }
    }

    enum class WindowAction(val icon: String) {
        Close("ic_close"),
        Fullscreen("ic_maximize"),
        Minimize("ic_minimize")
    }

    fun showActionIcon(action: WindowAction?) {
        moveHandleIconView?.setImageDrawable(
            resourceHolder.getDrawable(action?.icon ?: "ic_move_handle")
        )
    }

    fun postOnHandler(action: FreeformWindow.() -> Unit) {
        handler.post { if (!isDestroyed) action() }
    }

    private val isSidebarAllApps: Boolean
        get() = appConfig.packageName == SIDEBAR_PACKAGE &&
                appConfig.activityName == ALL_APPS_ACTIVITY

    val canEnterFullscreen: Boolean
        get() = !isSidebarAllApps && !freeformConfig.isMinimized

    val canMinimize: Boolean
        get() = !isSidebarAllApps

    fun enterFullscreen(onFailure: () -> Unit = {}) {
        val taskId = freeformTaskStackListener?.taskId ?: -1
        if (!canInteract || !canEnterFullscreen || taskId == -1) {
            onFailure()
            return
        }
        isEnteringFullscreen = true
        cancelPositionAnimation()
        workerHandler.post {
            val moved = runCatching {
                SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY)
            }.onFailure { Slog.e(TAG, "enterFullscreen failed", it) }.isSuccess
            postOnHandler {
                if (moved && freeformTaskStackListener?.taskId == taskId) {
                    destroy("enterFullscreen", delayDisplayRelease = true)
                } else if (isEnteringFullscreen) {
                    isEnteringFullscreen = false
                    displayListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                    updateImeLayout()
                    onFailure()
                }
            }
        }
    }

    fun onTaskRemoved(taskId: Int) {
        postOnHandler {
            if (freeformTaskStackListener?.taskId != taskId) return@postOnHandler
            isTaskRemoved = true
            isEnteringFullscreen = false
            close()
        }
    }

    @JvmOverloads
    fun close(animate: Boolean = true) {
        if (!canInteract) return
        isClosing = true
        cancelPositionAnimation()
        actionsMenu?.dismiss()
        val host = freeformWindowView
        if (!animate || host == null || !host.isAttachedToWindow) {
            finishCloseRunnable.run()
            return
        }
        animateCloseInPlace(host)
    }

    private fun animateCloseInPlace(host: View) {
        // Finish even if the host detaches before the animation can call its end action.
        handler.postDelayed(finishCloseRunnable, CLOSE_ANIM_DURATION_MS * 2)
        host.animate().cancel()
        host.animate()
            .scaleX(CLOSE_ANIM_SCALE)
            .scaleY(CLOSE_ANIM_SCALE)
            .alpha(0f)
            .setDuration(CLOSE_ANIM_DURATION_MS)
            .setInterpolator(CLOSE_ANIM_INTERPOLATOR)
            .withEndAction { finishCloseRunnable.run() }
            .start()
    }

    private fun removeView() {
        actionsMenu?.dismiss()
        val layout = freeformWindowView ?: return
        if (layout.parent != null) {
            runCatching { windowManager.removeViewImmediate(layout) }
                .onFailure { Slog.e(TAG, "removeView failed", it) }
        }
    }

    @JvmOverloads
    fun destroy(
        callReason: String,
        shouldRemoveTask: Boolean = false,
        delayDisplayRelease: Boolean = false,
    ) {
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")
        
        if (isDestroyed) return
        isDestroyed = true

        handler.removeCallbacks(clearWindowAnimationsRunnable)
        handler.removeCallbacks(finishCloseRunnable)
        handler.removeCallbacks(hideResizeVeilRunnable)
        handler.removeCallbacks(updateImeLayoutRunnable)
        cancelPositionAnimation()
        actionsMenu?.dismiss()
        freeformWindowView?.let { host ->
            host.animate().cancel()
            host.alpha = 0f
            if (host.parent != null) {
                windowParams.flags = windowParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                windowParams.windowAnimations = 0
                runCatching { windowManager.updateViewLayout(host, windowParams) }
                    .onFailure { Slog.w(TAG, "Could not disable input while releasing freeform display", it) }
            }
        }

        displayManager.unregisterDisplayListener(displayListener)
        runCatching { context.unregisterReceiver(configReceiver) }
        
        FreeformWindowManager.removeWindow(this)
        windowManagerInt.unregisterDisplaySecureContentListener(this)
        windowManagerInt.unregisterWindowFocusChangeListener(focusChangeListener)

        val listener = freeformTaskStackListener
        workerHandler.postDelayed({
            if (listener != null) {
                runCatching { SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(listener) }
                    .onFailure { Slog.w(TAG, "Could not unregister the freeform task listener", it) }
            }
            val taskId = listener?.taskId ?: -1
            val didRemoveTask = taskId != -1 && shouldRemoveTask
            if (didRemoveTask) {
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(taskId) }
            }
            val releaseRunnable: () -> Unit = {
                try {
                    runCatching { LMOFreeformServiceHolder.releaseFreeform(this) }
                        .onFailure { Slog.e(TAG, "releaseFreeform failed", it) }
                } finally {
                    handler.post { removeView() }
                    workerThread.quitSafely()
                }
            }
            if (didRemoveTask) {
                workerHandler.postDelayed(releaseRunnable, DISPLAY_RELEASE_DELAY_MS)
            } else {
                releaseRunnable()
            }
        }, if (delayDisplayRelease) DISPLAY_RELEASE_DELAY_MS else 0L)
    }

    private fun setSidebarAwarePosition() {
        val isLandscape = defaultDisplayWidth > defaultDisplayHeight
        val windowWidth = freeformConfig.width
        val margin = 80 // pixels from edge
        
        windowParams.apply {
            if (isLandscape) {
                // Landscape: position on left side of screen
                x = -(defaultDisplayWidth / 2) + (windowWidth / 2) + margin
                y = 0 // center vertically
            } else {
                // Portrait: center on screen
                x = 0 // center horizontally
                y = -(defaultDisplayHeight / 8) // slightly above center
            }
        }
        
        val mode = if (isLandscape) "landscape (left side)" else "portrait (center)"
        dlog(TAG, "Orientation-aware positioning: $mode, windowX=${windowParams.x}, windowY=${windowParams.y}, screenSize=${defaultDisplayWidth}x${defaultDisplayHeight}")
    }
    
    private fun setDefaultPosition() {
        // Use the same left side positioning as default
        setSidebarAwarePosition()
    }

    private val isGestureMode: Boolean
        get() {
            val mode = Settings.System.getString(context.contentResolver, CONTROL_MODE_SETTING)
            return when {
                mode == null -> true
                mode.equals(CONTROL_MODE_BUTTON, ignoreCase = true) ||
                        mode == LEGACY_BUTTON_MODE -> false
                mode.equals(CONTROL_MODE_GESTURE, ignoreCase = true) ||
                        mode == LEGACY_GESTURE_MODE -> true
                else -> true
            }
        }
}
