package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.app.IActivityManager
import android.app.Service
import android.app.UserSwitchObserver
import android.content.BroadcastReceiver
import android.database.ContentObserver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.IBinder
import android.os.ServiceManager
import android.os.UserHandle
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import com.android.internal.policy.SystemBarUtils
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.utils.Logger

class SidebarService : Service(), SharedPreferences.OnSharedPreferenceChangeListener,
    GestureListener.Callback {
    private val logger = Logger(TAG)
    private lateinit var viewModel: ServiceViewModel
    private lateinit var windowManager: WindowManager
    private lateinit var iActivityManager: IActivityManager
    private lateinit var sharedPrefs: SharedPreferences
    private var userId = 0
    private var serviceStarted = false
    private var showSideline = false
    private var isShowingSidebar = false
    private var isShowingSideline = false
    private var isMovingSideline = false
    private var sidelinePositionX = 0
    private var sidelinePositionY = 0
    private var screenWidth = 0
    private var screenHeight = 0
    private val layoutParams = LayoutParams()
    private val handler = Handler()
    private var autoHideRunnable: Runnable? = null
    private val sideLineView by lazy {
        val gestureManager = MGestureManager(this@SidebarService, GestureListener(this@SidebarService))
        View(this).apply {
            background = AppCompatResources.getDrawable(this@SidebarService, R.drawable.ic_line)
            setOnTouchListener { _, event ->
            when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        cancelAutoHide()
                        restoreSliderOpacity()
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        scheduleAutoHide()
                    }
                }
                gestureManager.onTouchEvent(event)
                true
            }
        }
    }

    private var sidebarView: SidebarView? = null

    private val userSwitchObserver = object : UserSwitchObserver() {
        override fun onUserSwitchComplete(newUserId: Int) {
            logger.d("onUserSwitchComplete($userId)")
            handler.post {
                if (!serviceStarted || !showSideline) return@post
                if (newUserId != userId) {
                    removeView()
                } else {
                    showView()
                }
            }
        }
    }

    private var isGameSpaceActive = false
    private val gameSpaceObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            val active = Settings.Secure.getIntForUser(
                contentResolver, "ax_gaming_mode_active", 0, UserHandle.USER_CURRENT
            ) == 1
            if (isGameSpaceActive != active) {
                logger.d("gameSpaceObserver: active=$active")
                isGameSpaceActive = active
                updateSidebarVisibility()
            }
        }
    }

    private val isPortrait: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private val offset: Int
        get() = if (isPortrait) OFFSET_PORTRAIT else OFFSET_LANDSCAPE

    companion object {
        private const val TAG = "SidebarService"
        private const val SIDELINE_WIDTH = 100
        //侧边条移动时的宽度
        private const val SIDELINE_MOVE_WIDTH = 200
        private const val DEFAULT_SIDELINE_HEIGHT = 200
        private const val OFFSET_PORTRAIT = 20
        private const val OFFSET_LANDSCAPE = 0
        private const val PILL_WIDTH_FRACTION = 85.3f / 1024
        private const val PILL_HEIGHT_FRACTION = 853.4f / 1024
        private const val AUTO_HIDE_ALPHA = 0.01f

        const val SLIDER_TRANSPARENCY = "slider_transparency"
        const val SLIDER_LENGTH = "slider_length"
        const val SLIDER_WIDTH = "slider_width"
        const val SIDEBAR_COLUMNS = "sidebar_columns"
        const val SIDEBAR_ICON_SIZE = "sidebar_icon_size"
        const val SIDEBAR_ICON_PADDING = "sidebar_icon_padding"
        const val SIDEBAR_COLUMN_SPACING = "sidebar_column_spacing"
        const val SIDEBAR_CORNER_RADIUS = "sidebar_corner_radius"
        const val SIDEBAR_BACKGROUND_TRANSPARENCY = "sidebar_background_transparency"
        const val SIDEBAR_SHOW_SHADOW = "sidebar_show_shadow"
        const val SIDEBAR_BLUR_BACKGROUND = "sidebar_blur_background"
        const val SIDEBAR_TAP_TO_OPEN = "sidebar_tap_to_open"
        const val SIDEBAR_SWIPE_TO_OPEN = "sidebar_swipe_to_open"
        const val SIDEBAR_HIDE_ON_GAMESPACE = "sidebar_hide_on_gamespace"
        const val SIDEBAR_AUTO_HIDE_ENABLED = "sidebar_auto_hide_enabled"
        const val SIDEBAR_AUTO_HIDE_TIMEOUT = "sidebar_auto_hide_timeout"

        //是否展示侧边条
        const val SIDELINE = "sideline"
        const val SIDELINE_POSITION_LOCKED = "sideline_position_locked"
        const val SIDELINE_POSITION_X = "sideline_position_x"
        const val SIDELINE_POSITION_Y_PORTRAIT = "sideline_position_y_portrait"
        const val SIDELINE_POSITION_Y_LANDSCAPE = "sideline_position_y_landscape"
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (serviceStarted) return START_STICKY

        userId = UserHandle.myUserId()
        if (userId != 0) {
            logger.d("not starting for non-system user $userId")
            stopSelf()
            return START_STICKY // this is just to skip the rest of the code
        }

        logger.d("starting service for user $userId")
        viewModel = ServiceViewModel(application)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        iActivityManager = IActivityManager.Stub.asInterface(ServiceManager.getService(Context.ACTIVITY_SERVICE))
        screenWidth = resources.displayMetrics.widthPixels
        screenHeight = resources.displayMetrics.heightPixels
        sharedPrefs = application.applicationContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
        sharedPrefs.registerOnSharedPreferenceChangeListener(this)
        iActivityManager.registerUserSwitchObserver(userSwitchObserver, TAG)
        
        serviceStarted = true
        
        isGameSpaceActive = Settings.Secure.getIntForUser(
            contentResolver, "ax_gaming_mode_active", 0, UserHandle.USER_CURRENT
        ) == 1
        logger.d("onStartCommand: isGameSpaceActive=$isGameSpaceActive")

        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("ax_gaming_mode_active"),
            false,
            gameSpaceObserver,
            UserHandle.USER_ALL
        )

        isShowingSidebar = false
        showSideline = sharedPrefs.getBoolean(SIDELINE, false)
        val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val shouldShow = showSideline || autoEnabled
        
        logger.d("screenWidth=$screenWidth screenHeight=$screenHeight showSideline=$showSideline autoEnabled=$autoEnabled")
        if (shouldShow) showView()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val newWidth = resources.displayMetrics.widthPixels
        val newHeight = resources.displayMetrics.heightPixels
        if (newWidth == screenWidth && newHeight == screenHeight) {
            return
        }
        screenWidth = newWidth
        screenHeight = newHeight
        logger.d("onConfigChanged: screenWidth=$screenWidth height=$screenHeight" +
                " isShowingSideline=$isShowingSideline isShowingSidebar=$isShowingSidebar")

        val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
        val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val shouldShow = masterEnabled || autoEnabled
        
        if (shouldShow && isShowingSideline) {
            updateSidelinePosition()
        }
        if (isShowingSidebar) {
            sidebarView?.updateSidebarPosition()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!serviceStarted) return
        serviceStarted = false
        contentResolver.unregisterContentObserver(gameSpaceObserver)
        sharedPrefs.unregisterOnSharedPreferenceChangeListener(this)
        iActivityManager.unregisterUserSwitchObserver(userSwitchObserver)
        removeView()
        viewModel.destroy()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        when (key) {
            SIDELINE -> {
                showSideline = sharedPrefs.getBoolean(SIDELINE, false)
                val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
                val shouldShow = showSideline || autoEnabled
                
                if (shouldShow) {
                    showView()
                } else {
                    removeView()
                }
            }
            SidebarMonitorService.KEY_AUTO_ENABLED_TEMP -> {
                val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
                val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
                val shouldShow = masterEnabled || autoEnabled
                
                if (shouldShow) {
                    showView()
                } else {
                    removeView()
                }
            }
            SLIDER_TRANSPARENCY -> {
                if (isShowingSideline) {
                    val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 1.0f)
                    sideLineView.alpha = transparency
                }
            }
            SLIDER_LENGTH, SLIDER_WIDTH, SIDELINE_POSITION_X -> {
                if (isShowingSideline) {
                    layoutParams.width = getSliderWidth()
                    layoutParams.height = getSliderLength()
                    updateSidelinePosition()
                    updateViewLayout()
                }
            }
            SIDEBAR_COLUMNS, SIDEBAR_ICON_SIZE, SIDEBAR_ICON_PADDING, SIDEBAR_COLUMN_SPACING, SIDEBAR_CORNER_RADIUS, SIDEBAR_BACKGROUND_TRANSPARENCY, SIDEBAR_SHOW_SHADOW, SIDEBAR_BLUR_BACKGROUND -> {
                logger.d("Sidebar appearance setting changed: $key")
            }
            SIDEBAR_HIDE_ON_GAMESPACE -> {
                updateSidebarVisibility()
            }
            SIDEBAR_AUTO_HIDE_ENABLED, SIDEBAR_AUTO_HIDE_TIMEOUT -> {
                if (isShowingSideline) {
                    cancelAutoHide()
                    restoreSliderOpacity()
                    scheduleAutoHide()
                }
            }
        }
    }

    override fun showSidebar() {
        logger.d("showSidebar")
        if (isShowingSidebar || !isShowingSideline) return
        val view = createView()
        sidebarView = view
        isShowingSidebar = true
        view.showView()
    }

    override fun onSwipeToOpen() {
        if (sharedPrefs.getBoolean(SIDEBAR_SWIPE_TO_OPEN, true)) {
            logger.d("onSwipeToOpen: showing sidebar")
            showSidebar()
        }
    }

    override fun beginMoveSideline() {
        if (sharedPrefs.getBoolean(SIDELINE_POSITION_LOCKED, false)) {
            logger.d("beginMoveSideline: position is locked, ignoring")
            // May be stale if the view was removed in the middle of a drag
            isMovingSideline = false
            return
        }
        logger.d("beginMoveSideline")
        isMovingSideline = true
        layoutParams.apply {
            width = SIDELINE_MOVE_WIDTH
        }
        updateViewLayout()
    }

    /**
     * @param xChanged x轴变化
     * @param yChanged y轴变化
     * @param positionX 触摸的x轴绝对位置。用来判断是否需要变化侧边条展示位置
     * @param positionY 触摸的y轴绝对位置
     */
    override fun moveSideline(xChanged: Int, yChanged: Int, positionX: Int, positionY: Int) {
        if (!isMovingSideline) return
        logger.d("moveSideline xChanged=$xChanged yChanged=$yChanged x=$positionX y=$positionY")
        sidelinePositionX = if (positionX > screenWidth / 2) 1 else -1
        layoutParams.apply {
            x = sidelinePositionX * (screenWidth / 2 - offset)
            y = layoutParams.y + yChanged
        }
        updateViewLayout()
    }

    override fun endMoveSideline() {
        // Called on every touch release, even if the sideline was never dragged
        if (!isMovingSideline) return
        logger.d("endMoveSideline")
        isMovingSideline = false
        layoutParams.apply {
            width = getSliderWidth()
            y = constrainY(y)
        }
        updateViewLayout()
        setIntSp(SIDELINE_POSITION_X, sidelinePositionX)
        if (isPortrait) {
            setIntSp(SIDELINE_POSITION_Y_PORTRAIT, layoutParams.y)
        } else {
            setIntSp(SIDELINE_POSITION_Y_LANDSCAPE, layoutParams.y)
        }
    }

    override fun onSingleTapUp() {
        if (sharedPrefs.getBoolean(SIDEBAR_TAP_TO_OPEN, false)) {
            logger.d("onSingleTapUp: showing sidebar")
            showSidebar()
        }
    }

    private fun constrainY(y: Int): Int {
        // Avoid moving sideline into statusbar or navbar region
        val sbHeight = SystemBarUtils.getStatusBarHeight(this)
        val navbarHeight = if (isPortrait) {
            resources.getDimensionPixelSize(com.android.internal.R.dimen.navigation_bar_height)
        } else 0

        val half = getSliderLength() / 2
        val minVal = -(screenHeight / 2 - sbHeight - half)
        val maxVal = screenHeight / 2 - navbarHeight - half
        val newY = y.coerceIn(minVal, maxVal)
        logger.d("constrainY: $y -> $newY")
        return newY
    }

    private fun getSliderLength(): Int {
        return sharedPrefs.getInt(SLIDER_LENGTH, DEFAULT_SIDELINE_HEIGHT)
    }

    private fun getSliderWidth(): Int {
        return sharedPrefs.getInt(SLIDER_WIDTH, SIDELINE_WIDTH)
    }

    private fun createView() =
        SidebarView(this@SidebarService, viewModel, object : SidebarView.Callback {
            override fun getPillBoundsOnScreen(): RectF? {
                if (!sideLineView.isAttachedToWindow) return null
                val location = IntArray(2).also { sideLineView.getLocationOnScreen(it) }
                val halfWidth = sideLineView.width * PILL_WIDTH_FRACTION / 2
                val halfHeight = sideLineView.height * PILL_HEIGHT_FRACTION / 2
                val centerX = location[0] + sideLineView.width / 2f
                val centerY = location[1] + sideLineView.height / 2f
                return RectF(
                    centerX - halfWidth, centerY - halfHeight,
                    centerX + halfWidth, centerY + halfHeight
                )
            }

            override fun onPillReplaced() {
                cancelAutoHide()
                sideLineView.visibility = View.INVISIBLE
            }

            override fun onPillRestored() {
                sideLineView.animate().cancel()
                sideLineView.alpha = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 1.0f)
                sideLineView.visibility = View.VISIBLE
            }

            override fun onRemove() {
                logger.d("sidebar view removed")
                sidebarView = null
                isShowingSidebar = false
                onPillRestored()
                val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
                val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
                val shouldShowService = masterEnabled || autoEnabled

                logger.d("onRemove - masterEnabled: $masterEnabled, autoEnabled: $autoEnabled, shouldShowService: $shouldShowService, isShowingSideline: $isShowingSideline")

                val hideOnGameSpace = sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)
                if (shouldShowService && isShowingSideline && !(isGameSpaceActive && hideOnGameSpace)) {
                    scheduleAutoHide()
                }
            }
        })

    /**
     * 启动侧边条
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showView() {
        if (isShowingSideline) return
        if (isGameSpaceActive && sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)) {
            logger.d("showView: GameSpace is active and hide toggle is on, skipping")
            return
        }

        logger.d("showView")

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            width = getSliderWidth()
            height = getSliderLength()
            flags = LayoutParams.FLAG_NOT_FOCUSABLE or
                    LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                    LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }

        val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 1.0f)
        sideLineView.alpha = transparency

        val currentWidth = getSliderWidth()
        sideLineView.setSystemGestureExclusionRects(
            listOf(Rect(0, 0, currentWidth, getSliderLength()))
        )

        updateSidelinePosition()

        isShowingSideline = true
        runCatching {
            windowManager.addView(sideLineView, layoutParams)
        }.onSuccess {
            viewModel.registerCallbacks()
            scheduleAutoHide()
        }.onFailure { e ->
            logger.e("failed to add sideline view: ", e)
            isShowingSideline = false
        }
    }

    private fun updateSidelinePosition() {
        sidelinePositionX = sharedPrefs.getInt(SIDELINE_POSITION_X, 1)
        sidelinePositionY =
            if (isPortrait)
                sharedPrefs.getInt(SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
            else
                sharedPrefs.getInt(SIDELINE_POSITION_Y_LANDSCAPE, -screenHeight / 6)

        layoutParams.apply {
            x = sidelinePositionX * (screenWidth / 2 - offset)
            y = constrainY(sidelinePositionY)
            logger.d("updateSidelinePosition: ($x,$y)")

            if (isPortrait) {
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                flags = (flags and LayoutParams.FLAG_LAYOUT_IN_SCREEN.inv()) or
                    LayoutParams.FLAG_LAYOUT_NO_LIMITS
            } else {
                // avoid going into navbar in landscape
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                flags = (flags and LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()) or
                    LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
        }

        if (isShowingSideline) {
            updateViewLayout()
        }
    }

    private fun updateViewLayout() {
        handler.post {
            runCatching {
                windowManager.updateViewLayout(sideLineView, layoutParams)
            }.onFailure { e ->
                logger.e("failed to updateViewLayout: ", e)
            }
        }
    }

    private fun removeView() {
        logger.d("removeView")
        cancelAutoHide()
        viewModel.unregisterCallbacks()

        if (isShowingSideline) {
            isShowingSideline = false
            runCatching {
                sideLineView.animate().cancel()
                windowManager.removeViewImmediate(sideLineView)
            }.onFailure { e ->
                logger.e("failed to remove sideline view: ", e)
            }
        }

        sidebarView?.removeView() ?: logger.d("sidebarView is null")
    }

    private fun updateSidebarVisibility() {
        val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
        val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val shouldBeEnabled = masterEnabled || autoEnabled

        val hideOnGameSpace = sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)
        val shouldHide = isGameSpaceActive && hideOnGameSpace

        logger.d("updateSidebarVisibility: shouldBeEnabled=$shouldBeEnabled shouldHide=$shouldHide")
        if (shouldBeEnabled && !shouldHide) {
            showView()
        } else {
            removeView()
        }
    }

    private fun scheduleAutoHide() {
        if (!sharedPrefs.getBoolean(SIDEBAR_AUTO_HIDE_ENABLED, false)) return
        cancelAutoHide()
        val timeoutSec = sharedPrefs.getInt(SIDEBAR_AUTO_HIDE_TIMEOUT, 5)
        val runnable = Runnable {
            if (isShowingSideline) {
                logger.d("autoHide: fading slider to $AUTO_HIDE_ALPHA")
                sideLineView.animate()
                    .alpha(AUTO_HIDE_ALPHA)
                    .setDuration(400)
                    .start()
            }
        }
        autoHideRunnable = runnable
        handler.postDelayed(runnable, timeoutSec * 1000L)
    }

    private fun cancelAutoHide() {
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
    }

    private fun restoreSliderOpacity() {
        val targetAlpha = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 1.0f)
        sideLineView.animate()
            .alpha(targetAlpha)
            .setDuration(200)
            .start()
    }

    private fun setIntSp(name: String, value: Int) {
        sharedPrefs.edit().apply {
            putInt(name, value)
            apply()
        }
    }
}
