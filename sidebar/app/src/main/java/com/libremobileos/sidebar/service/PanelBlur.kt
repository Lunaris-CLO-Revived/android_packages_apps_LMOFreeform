package com.libremobileos.sidebar.service

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import com.android.axion.blur.AxBlurSurfaceDefaults
import com.android.axion.blur.ui.view.AxViewBackdropBlur
import com.android.internal.graphics.drawable.AxBlurCustomization
import kotlin.math.roundToInt

private const val BUTTON_KEY = "button"

/**
 * Blurs what is behind the sidebar window. The caller has to draw [tint] on top.
 *
 * The global rim and liquid glass styles are not applied, as they work per blur region and the
 * panel is made of many of them.
 */
internal class PanelBlur(private val view: View, val tint: Color) {
    private val blur = AxViewBackdropBlur(view, applyGlobalCustomization = false)
    private var invalidations by mutableIntStateOf(0)
    private val radii = FloatArray(8)

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = blur.onAttachedToWindow()
        override fun onViewDetachedFromWindow(v: View) = blur.onDetachedFromWindow()
    }

    /** False while blurs are unsupported or turned off, e.g. by battery saver. Observed in draw. */
    val isActive: Boolean
        get() = invalidations >= 0 && blur.isCrossWindowBlurActive()

    fun start() {
        blur.setOnInvalidationListener { invalidations = (invalidations + 1) and Int.MAX_VALUE }
        blur.setEnabled(true)
        view.addOnAttachStateChangeListener(attachListener)
        if (view.isAttachedToWindow) blur.onAttachedToWindow()
    }

    fun stop() {
        blur.setOnInvalidationListener(null)
        view.removeOnAttachStateChangeListener(attachListener)
        blur.onDetachedFromWindow()
    }

    fun drawPanel(scope: DrawScope, shape: EdgePanelShape, alpha: Float) {
        val canvas = scope.drawContext.canvas.nativeCanvas
        val blurAlpha = alpha.toAlphaInt()
        shape.forEachBlurRegion(scope.size) { index, bounds, leftRadius, rightRadius ->
            if (leftRadius == 0f && rightRadius == 0f) {
                blur.draw(
                    canvas, index, bounds.left, bounds.top, bounds.right, bounds.bottom,
                    0f, blurAlpha
                )
            } else {
                // Top left, top right, bottom right, bottom left
                radii.fill(rightRadius)
                radii.fill(leftRadius, 0, 2)
                radii.fill(leftRadius, 6, 8)
                blur.draw(
                    canvas, index, bounds.left, bounds.top, bounds.right, bounds.bottom,
                    radii, blurAlpha
                )
            }
        }
    }

    fun drawButton(scope: DrawScope, alpha: Float) {
        val size = scope.size
        blur.draw(
            scope.drawContext.canvas.nativeCanvas, BUTTON_KEY,
            0, 0, size.width.roundToInt(), size.height.roundToInt(),
            size.minDimension / 2, alpha.toAlphaInt()
        )
    }

    private fun Float.toAlphaInt() = (coerceIn(0f, 1f) * 255).roundToInt()
}

/**
 * Tinted with [color] at the usual AxBlur strength scaled by [alpha], unless the user has set a
 * global blur tint. Null if not [enabled], without touching any blur code.
 */
@Composable
internal fun rememberPanelBlur(enabled: Boolean, color: Color, alpha: Float): PanelBlur? {
    if (!enabled) return null
    val view = LocalView.current
    val defaultTint = AxBlurSurfaceDefaults.tintColor(color).let { it.copy(alpha = it.alpha * alpha) }
    val blur = remember(view, defaultTint) {
        val customization = AxBlurCustomization.getInstance(view.context).state
        PanelBlur(view, Color(customization.resolveTint(view.context, defaultTint.toArgb())))
    }
    DisposableEffect(blur) {
        blur.start()
        onDispose { blur.stop() }
    }
    return blur
}
