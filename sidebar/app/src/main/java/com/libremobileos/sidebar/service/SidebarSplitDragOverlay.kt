/*
 * Copyright (C) 2026 Lunaris CLO
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.libremobileos.sidebar.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.Choreographer
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.core.graphics.ColorUtils
import com.android.axion.blur.ui.view.AxViewBackdropBlur
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.utils.SidebarSplitHelper
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fullscreen non-touchable overlay that renders:
 *  1. A clean translucent frosted-glass drop zone on the target split half with smooth spring
 *     motion and a soft finger-following sheen highlight.
 *  2. The floating dragged app icon tracking the user's finger with velocity tilt and spring lag.
 */
class SidebarSplitDragOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {

    private var overlayView: DragOverlayView? = null
    private var attached = false

    fun show(
        appInfo: AppInfo,
        startRawX: Float,
        startRawY: Float,
        initialPosition: Int,
        fullscreenOnly: Boolean = false
    ) {
        destroyImmediate()

        val view = DragOverlayView(
            context,
            windowManager,
            appInfo,
            startRawX,
            startRawY,
            fullscreenOnly
        ) {
            detachInternal()
        }
        val lp = LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.MATCH_PARENT,
            LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_NOT_FOCUSABLE or
                LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.RGBA_8888
        ).apply {
            privateFlags = LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            windowAnimations = 0
        }

        overlayView = view
        runCatching {
            windowManager.addView(view, lp)
            attached = true
            view.updateTargetPosition(initialPosition)
        }.onFailure {
            overlayView = null
            attached = false
        }
    }

    fun updatePointer(rawX: Float, rawY: Float, dropPosition: Int) {
        val view = overlayView ?: return
        view.updatePointer(rawX, rawY)
        view.updateTargetPosition(dropPosition)
    }

    fun dismissWithCommit(dropPosition: Int) {
        val view = overlayView ?: return
        view.animateDismiss(committed = true, finalPosition = dropPosition)
    }

    fun dismissWithCancel() {
        val view = overlayView ?: return
        view.animateDismiss(committed = false, finalPosition = SidebarSplitHelper.SPLIT_POSITION_UNDEFINED)
    }

    fun destroyImmediate() {
        overlayView?.stopImmediate()
        detachInternal()
    }

    private fun detachInternal() {
        val view = overlayView ?: return
        overlayView = null
        if (attached && view.parent != null) {
            runCatching { windowManager.removeViewImmediate(view) }
        }
        attached = false
    }

    private class DragOverlayView(
        context: Context,
        windowManager: WindowManager,
        private val appInfo: AppInfo,
        startX: Float,
        startY: Float,
        private val fullscreenOnly: Boolean,
        private val onFinished: () -> Unit
    ) : View(context), Choreographer.FrameCallback {

        companion object {
            private const val BLUR_KEY = "sidebar_split_drop_zone"
            private const val EDGE_MARGIN_DP = 12f
            private const val SPLIT_GAP_DP = 12f
            private const val CORNER_RADIUS_DP = 26f
            private const val FLOATING_ICON_DP = 56f

            private const val CARD_SPRING_OMEGA = 21.5f
            private const val CARD_SPRING_ZETA = 0.76f
            private const val LEAD_OMEGA_SCALE = 1.10f
            private const val TRAIL_OMEGA_SCALE = 0.92f

            private const val ICON_SPRING_OMEGA = 34f
            private const val ICON_SPRING_ZETA = 0.74f

            private const val WOBBLE_INIT_AMP = 0.018f
            private const val WOBBLE_DECAY = 7.5f
            private const val WOBBLE_FREQ = 24f
        }

        private val density = resources.displayMetrics.density
        private val edgeMarginPx = EDGE_MARGIN_DP * density
        private val splitGapPx = SPLIT_GAP_DP * density
        private val cornerRadiusPx = CORNER_RADIUS_DP * density
        private val floatingIconPx = FLOATING_ICON_DP * density

        private val displayWidth: Int
        private val displayHeight: Int
        private val isLandscape: Boolean
        private val stableBounds = Rect()

        private val blur = AxViewBackdropBlur(this, applyGlobalCustomization = false)
        private val accentColor: Int = extractAccentColor(appInfo.icon)
        private val hintLabel: String = context.getString(R.string.sidebar_drop_split_screen)
        private val appIcon: Drawable = appInfo.icon.constantState?.newDrawable(resources)?.mutate()
            ?: appInfo.icon

        private val choreographer = Choreographer.getInstance()
        private var animating = false
        private var lastFrameNanos = 0L

        private var dropPosition = SidebarSplitHelper.SPLIT_POSITION_UNDEFINED
        private var cardInitialized = false
        private var dismissing = false
        private var dismissCommitted = false
        private var dismissElapsed = 0f

        // Card spring bounds & visibility.
        private var curL = 0f
        private var curT = 0f
        private var curR = 0f
        private var curB = 0f
        private var velL = 0f
        private var velT = 0f
        private var velR = 0f
        private var velB = 0f
        private var targetL = 0f
        private var targetT = 0f
        private var targetR = 0f
        private var targetB = 0f

        private var curCardAlpha = 0f
        private var targetCardAlpha = 0f
        private var velCardAlpha = 0f

        private var curCardScale = 0.90f
        private var targetCardScale = 0.90f
        private var velCardScale = 0f

        // Subtle elastic settle wobble.
        private var wobbleAmp = 0f
        private var wobblePhase = 0f

        // Floating dragged icon spring.
        private var fingerX = startX
        private var fingerY = startY
        private var iconX = startX
        private var iconY = startY
        private var iconVelX = 0f
        private var iconVelY = 0f
        private var iconAlpha = 1f
        private var iconScale = 1.12f

        // Reusable drawing objects (zero per-frame allocations).
        private val cardRect = RectF()
        private val clipPath = Path()
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val iconShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 0, 0, 0)
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 15f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setShadowLayer(6f * density, 0f, 1.5f * density, Color.argb(90, 0, 0, 0))
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 255, 255, 255)
            textAlign = Paint.Align.CENTER
            textSize = 12.5f * density
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setShadowLayer(4f * density, 0f, 1f * density, Color.argb(80, 0, 0, 0))
        }

        init {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            displayWidth = bounds.width()
            displayHeight = bounds.height()
            isLandscape = displayWidth > displayHeight

            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            stableBounds.set(
                insets.left,
                insets.top,
                displayWidth - insets.right,
                displayHeight - insets.bottom
            )
            if (stableBounds.isEmpty) {
                stableBounds.set(0, 0, displayWidth, displayHeight)
            }

            blur.setOnInvalidationListener { postInvalidateOnAnimation() }
            blur.setEnabled(true)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            blur.onAttachedToWindow()
            startAnim()
        }

        override fun onDetachedFromWindow() {
            stopImmediate()
            super.onDetachedFromWindow()
        }

        fun updatePointer(rawX: Float, rawY: Float) {
            if (dismissing) return
            fingerX = rawX
            fingerY = rawY
            startAnim()
        }

        fun updateTargetPosition(newPos: Int) {
            if (dismissing || fullscreenOnly) return
            val normalized = when (newPos) {
                SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT,
                SidebarSplitHelper.SPLIT_POSITION_BOTTOM_OR_RIGHT -> newPos
                else -> SidebarSplitHelper.SPLIT_POSITION_UNDEFINED
            }
            if (normalized == dropPosition && cardInitialized) return

            val prevPos = dropPosition
            dropPosition = normalized

            if (normalized == SidebarSplitHelper.SPLIT_POSITION_UNDEFINED) {
                targetCardAlpha = 0f
                targetCardScale = 0.88f
                wobbleAmp = WOBBLE_INIT_AMP * 0.5f
                wobblePhase = 0f
                startAnim()
                return
            }

            computeHalfRect(normalized)
            if (!cardInitialized) {
                curL = targetL
                curT = targetT
                curR = targetR
                curB = targetB
                curCardScale = 0.86f
                curCardAlpha = 0f
                cardInitialized = true
            }

            targetCardAlpha = 1f
            targetCardScale = 1f
            wobbleAmp = if (prevPos != SidebarSplitHelper.SPLIT_POSITION_UNDEFINED) {
                WOBBLE_INIT_AMP * 1.2f
            } else {
                WOBBLE_INIT_AMP
            }
            wobblePhase = 0f
            startAnim()
        }

        fun animateDismiss(committed: Boolean, finalPosition: Int) {
            if (dismissing) return
            dismissing = true
            dismissCommitted = committed
            dismissElapsed = 0f
            if (committed && (finalPosition == SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT ||
                    finalPosition == SidebarSplitHelper.SPLIT_POSITION_BOTTOM_OR_RIGHT)) {
                computeHalfRect(finalPosition)
                fingerX = (targetL + targetR) * 0.5f
                fingerY = (targetT + targetB) * 0.5f
            }
            startAnim()
        }

        fun stopImmediate() {
            if (animating) {
                animating = false
                choreographer.removeFrameCallback(this)
            }
            blur.setOnInvalidationListener(null)
            blur.onDetachedFromWindow()
        }

        private fun computeHalfRect(position: Int) {
            val halfGap = splitGapPx * 0.5f
            if (!isLandscape) {
                val midY = (stableBounds.top + stableBounds.bottom) * 0.5f
                targetL = edgeMarginPx
                targetR = displayWidth - edgeMarginPx
                if (position == SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT) {
                    targetT = stableBounds.top + edgeMarginPx * 0.5f
                    targetB = midY - halfGap
                } else {
                    targetT = midY + halfGap
                    targetB = stableBounds.bottom - edgeMarginPx * 0.5f
                }
            } else {
                val midX = (stableBounds.left + stableBounds.right) * 0.5f
                targetT = edgeMarginPx
                targetB = displayHeight - edgeMarginPx
                if (position == SidebarSplitHelper.SPLIT_POSITION_TOP_OR_LEFT) {
                    targetL = stableBounds.left + edgeMarginPx * 0.5f
                    targetR = midX - halfGap
                } else {
                    targetL = midX + halfGap
                    targetR = stableBounds.right - edgeMarginPx * 0.5f
                }
            }
        }

        private fun startAnim() {
            if (animating) return
            animating = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!animating) return

            val rawDt = if (lastFrameNanos == 0L) (1f / 120f) else (frameTimeNanos - lastFrameNanos) * 1e-9f
            lastFrameNanos = frameTimeNanos
            val dt = rawDt.coerceIn(0.004f, 0.033f)

            // Card leading/trailing edge differential stiffness for liquid jelly glide.
            var omegaL = CARD_SPRING_OMEGA
            var omegaR = CARD_SPRING_OMEGA
            var omegaT = CARD_SPRING_OMEGA
            var omegaB = CARD_SPRING_OMEGA
            if (!isLandscape) {
                val curCy = (curT + curB) * 0.5f
                val tgtCy = (targetT + targetB) * 0.5f
                if (tgtCy > curCy + 4f) {
                    omegaB = CARD_SPRING_OMEGA * LEAD_OMEGA_SCALE
                    omegaT = CARD_SPRING_OMEGA * TRAIL_OMEGA_SCALE
                } else if (tgtCy < curCy - 4f) {
                    omegaT = CARD_SPRING_OMEGA * LEAD_OMEGA_SCALE
                    omegaB = CARD_SPRING_OMEGA * TRAIL_OMEGA_SCALE
                }
            } else {
                val curCx = (curL + curR) * 0.5f
                val tgtCx = (targetL + targetR) * 0.5f
                if (tgtCx > curCx + 4f) {
                    omegaR = CARD_SPRING_OMEGA * LEAD_OMEGA_SCALE
                    omegaL = CARD_SPRING_OMEGA * TRAIL_OMEGA_SCALE
                } else if (tgtCx < curCx - 4f) {
                    omegaL = CARD_SPRING_OMEGA * LEAD_OMEGA_SCALE
                    omegaR = CARD_SPRING_OMEGA * TRAIL_OMEGA_SCALE
                }
            }

            val subDt = dt * 0.5f
            repeat(2) {
                velL = stepSpring(curL, targetL, velL, omegaL, CARD_SPRING_ZETA, subDt)
                curL += velL * subDt
                velT = stepSpring(curT, targetT, velT, omegaT, CARD_SPRING_ZETA, subDt)
                curT += velT * subDt
                velR = stepSpring(curR, targetR, velR, omegaR, CARD_SPRING_ZETA, subDt)
                curR += velR * subDt
                velB = stepSpring(curB, targetB, velB, omegaB, CARD_SPRING_ZETA, subDt)
                curB += velB * subDt

                velCardAlpha = stepSpring(curCardAlpha, targetCardAlpha, velCardAlpha, 22f, 0.88f, subDt)
                curCardAlpha = (curCardAlpha + velCardAlpha * subDt).coerceIn(0f, 1.05f)
                velCardScale = stepSpring(curCardScale, targetCardScale, velCardScale, 21f, 0.66f, subDt)
                curCardScale += velCardScale * subDt

                iconVelX = stepSpring(iconX, fingerX, iconVelX, ICON_SPRING_OMEGA, ICON_SPRING_ZETA, subDt)
                iconX += iconVelX * subDt
                iconVelY = stepSpring(iconY, fingerY, iconVelY, ICON_SPRING_OMEGA, ICON_SPRING_ZETA, subDt)
                iconY += iconVelY * subDt
            }

            if (wobbleAmp > 0.0005f) {
                wobbleAmp *= exp(-WOBBLE_DECAY * dt)
                wobblePhase += WOBBLE_FREQ * dt
            } else {
                wobbleAmp = 0f
            }

            if (dismissing) {
                dismissElapsed += dt
                val duration = if (dismissCommitted) 0.24f else 0.16f
                val t = (dismissElapsed / duration).coerceIn(0f, 1f)
                val fade = 1f - t * t
                iconAlpha = fade
                iconScale = if (dismissCommitted) (1.12f - 0.15f * t) else (1.12f * fade)
                targetCardAlpha = 0f
                if (dismissCommitted) {
                    targetCardScale = 1.03f
                } else {
                    targetCardScale = 0.86f
                }
                if (t >= 1f) {
                    stopImmediate()
                    onFinished()
                    return
                }
            }

            invalidate()
            choreographer.postFrameCallback(this)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            val alphaClamped = curCardAlpha.coerceIn(0f, 1f)
            if (cardInitialized && alphaClamped > 0.005f) {
                drawTranslucentDropCard(canvas, alphaClamped)
            }

            if (iconAlpha > 0.01f) {
                drawFloatingIcon(canvas)
            }
        }

        private fun drawTranslucentDropCard(canvas: Canvas, alpha: Float) {
            val baseW = max(1f, curR - curL)
            val baseH = max(1f, curB - curT)
            val cx = (curL + curR) * 0.5f
            val cy = (curT + curB) * 0.5f

            val axisVel = if (isLandscape) {
                abs((velL + velR) * 0.5f) / max(1, displayWidth)
            } else {
                abs((velT + velB) * 0.5f) / max(1, displayHeight)
            }
            val velStretch = min(0.045f, axisVel * 0.038f)
            val wobble = wobbleAmp * sin(wobblePhase)
            val stretch = (velStretch + wobble).coerceIn(-0.045f, 0.055f)

            val scaleX: Float
            val scaleY: Float
            if (!isLandscape) {
                scaleY = curCardScale * (1f + stretch)
                scaleX = curCardScale / (1f + stretch * 0.65f)
            } else {
                scaleX = curCardScale * (1f + stretch)
                scaleY = curCardScale / (1f + stretch * 0.65f)
            }

            val drawW = baseW * scaleX
            val drawH = baseH * scaleY
            cardRect.set(
                cx - drawW * 0.5f,
                cy - drawH * 0.5f,
                cx + drawW * 0.5f,
                cy + drawH * 0.5f
            )

            // Subtle dark ambient backdrop behind the translucent card so edges pop cleanly.
            scrimPaint.color = Color.argb((38 * alpha).roundToInt(), 0, 0, 0)
            canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, scrimPaint)

            // Real hardware cross-window frosted blur when active.
            val blurActive = blur.isCrossWindowBlurActive()
            if (blurActive) {
                blur.draw(
                    canvas,
                    BLUR_KEY,
                    cardRect.left.roundToInt(),
                    cardRect.top.roundToInt(),
                    cardRect.right.roundToInt(),
                    cardRect.bottom.roundToInt(),
                    cornerRadiusPx,
                    (alpha * 255f).roundToInt().coerceIn(0, 255)
                )
            }

            clipPath.reset()
            clipPath.addRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

            val save = canvas.save()
            canvas.clipPath(clipPath)

            // Translucent frosted gradient tinted with the dragged app's dominant color.
            val topAlpha = ((if (blurActive) 76f else 128f) * alpha).roundToInt()
            val botAlpha = ((if (blurActive) 48f else 92f) * alpha).roundToInt()
            val topTint = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(accentColor, Color.WHITE, 0.25f),
                topAlpha
            )
            val botTint = ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(accentColor, Color.BLACK, 0.22f),
                botAlpha
            )
            fillPaint.shader = LinearGradient(
                cardRect.left, cardRect.top,
                cardRect.right, cardRect.bottom,
                topTint, botTint, Shader.TileMode.CLAMP
            )
            canvas.drawRect(cardRect, fillPaint)

            // Subtle soft finger-following light sheen across the translucent glass.
            val sheenX = fingerX.coerceIn(cardRect.left, cardRect.right)
            val sheenY = fingerY.coerceIn(cardRect.top, cardRect.bottom)
            val sheenRadius = max(cardRect.width(), cardRect.height()) * 0.62f
            sheenPaint.shader = RadialGradient(
                sheenX, sheenY, max(1f, sheenRadius),
                Color.argb((72 * alpha).roundToInt(), 255, 255, 255),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(cardRect, sheenPaint)

            // Centered app label and drop hint inside the translucent card.
            // Keep the icon strictly under the user's finger to avoid a duplicate icon overlapping text.
            labelPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawText(
                appInfo.label,
                cx,
                cy - 2f * density,
                labelPaint
            )

            hintPaint.alpha = (alpha * 210f).roundToInt().coerceIn(0, 255)
            canvas.drawText(
                hintLabel,
                cx,
                cy + 19f * density,
                hintPaint
            )

            canvas.restoreToCount(save)

            // Glossy translucent glass rim around the card.
            borderPaint.shader = LinearGradient(
                cardRect.left, cardRect.top,
                cardRect.left, cardRect.bottom,
                Color.argb((155 * alpha).roundToInt(), 255, 255, 255),
                Color.argb((45 * alpha).roundToInt(), 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }

        private fun drawFloatingIcon(canvas: Canvas) {
            val tiltDeg = (iconVelX / (1400f * density)).coerceIn(-1f, 1f) * 11f
            val speed = hypot(iconVelX.toDouble(), iconVelY.toDouble()).toFloat()
            val dynamicPop = min(0.08f, speed / (9000f * density))
            val half = (floatingIconPx * 0.5f * (iconScale + dynamicPop)).roundToInt()

            val save = canvas.save()
            canvas.translate(iconX, iconY)
            canvas.rotate(tiltDeg)

            iconShadowPaint.alpha = (76 * iconAlpha).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(0f, 5f * density, half * 0.92f, iconShadowPaint)

            appIcon.alpha = (iconAlpha * 255f).roundToInt().coerceIn(0, 255)
            appIcon.setBounds(-half, -half, half, half)
            appIcon.draw(canvas)

            canvas.restoreToCount(save)
        }

        private fun stepSpring(
            cur: Float,
            target: Float,
            vel: Float,
            omega: Float,
            zeta: Float,
            dt: Float
        ): Float {
            val acc = (omega * omega) * (target - cur) - (2f * zeta * omega) * vel
            return vel + acc * dt
        }

        private fun extractAccentColor(drawable: Drawable): Int {
            val fallback = Color.rgb(92, 138, 255)
            return runCatching {
                val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try {
                    val c = Canvas(bmp)
                    val copy = drawable.constantState?.newDrawable(resources)?.mutate() ?: drawable
                    copy.setBounds(0, 0, 16, 16)
                    copy.draw(c)
                    var rSum = 0L
                    var gSum = 0L
                    var bSum = 0L
                    var count = 0L
                    for (y in 2 until 14) {
                        for (x in 2 until 14) {
                            val px = bmp.getPixel(x, y)
                            if (Color.alpha(px) > 160) {
                                rSum += Color.red(px)
                                gSum += Color.green(px)
                                bSum += Color.blue(px)
                                count++
                            }
                        }
                    }
                    if (count == 0L) fallback else Color.rgb(
                        (rSum / count).toInt(),
                        (gSum / count).toInt(),
                        (bSum / count).toInt()
                    )
                } finally {
                    bmp.recycle()
                }
            }.getOrDefault(fallback)
        }
    }
}
