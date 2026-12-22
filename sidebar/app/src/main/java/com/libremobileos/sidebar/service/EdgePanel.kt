package com.libremobileos.sidebar.service

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt

internal val EdgeButtonSize = 40.dp
internal val EdgeButtonGap = 6.dp

internal val EdgeFilletRadius = EdgeButtonSize / 2 + EdgeButtonGap

private val ArcStrokeWidth = 5.dp
private const val ARC_SWEEP = 72f

private const val KAPPA = 0.5523f

private const val FILLET_STRIPS = 24

internal class EdgePanelShape(
    private val progress: Float,
    private val onRight: Boolean,
    private val fillet: Float,
    private val corner: Float,
    private val pill: Rect
) : Shape {
    /** The shape's key positions for a given size. Distances are from the screen edge. */
    private inner class Geometry(private val size: Size) {
        val pillNear = if (onRight) size.width - pill.right else pill.left
        val pillFar = pillNear + pill.width
        val pillRadius = pill.minDimension / 2

        val top = fillet
        val bottom = size.height - fillet
        val far = size.width
        val radius = corner
            .coerceAtMost(minOf(far - fillet, (bottom - top) / 2))
            .coerceAtLeast(0f)
        val nearDistance = lerp(pillNear, 0f, (progress * 3).coerceIn(0f, 1f))
        val near = toX(nearDistance)

        fun toX(d: Float) = if (onRight) size.width - d else d
        fun distance(pillX: Float, panelX: Float) = lerp(pillX, panelX, progress)
        fun x(pillX: Float, panelX: Float) = toX(distance(pillX, panelX))
        fun y(pillY: Float, panelY: Float) = lerp(pillY, panelY, progress)
    }

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline = with(Geometry(size)) {
        val k = 1 - KAPPA
        val r = pillRadius
        val path = Path()
        path.moveTo(near, y(pill.top + r, top - fillet))
        path.cubicTo(
            near, y(pill.top + r * k, top - fillet * k),
            x(pillNear + r * k, fillet * k), y(pill.top, top),
            x(pillNear + r, fillet), y(pill.top, top)
        )
        path.lineTo(x(pillFar - r, far - radius), y(pill.top, top))
        path.cubicTo(
            x(pillFar - r * k, far - radius * k), y(pill.top, top),
            x(pillFar, far), y(pill.top + r * k, top + radius * k),
            x(pillFar, far), y(pill.top + r, top + radius)
        )
        path.lineTo(x(pillFar, far), y(pill.bottom - r, bottom - radius))
        path.cubicTo(
            x(pillFar, far), y(pill.bottom - r * k, bottom - radius * k),
            x(pillFar - r * k, far - radius * k), y(pill.bottom, bottom),
            x(pillFar - r, far - radius), y(pill.bottom, bottom)
        )
        path.lineTo(x(pillNear + r, fillet), y(pill.bottom, bottom))
        path.cubicTo(
            x(pillNear + r * k, fillet * k), y(pill.bottom, bottom),
            near, y(pill.bottom - r * k, bottom + fillet * k),
            near, y(pill.bottom - r, bottom + fillet)
        )
        path.close()
        Outline.Generic(path)
    }

    /**
     * Covers the shape with blur regions, which can only be rounded rects: one for the body, and a
     * stack of thin strips for each of the concave fillets that join it to the screen edge.
     *
     * [onRegion] always gets the same indices. Regions that aren't needed have empty bounds.
     */
    fun forEachBlurRegion(
        size: Size,
        onRegion: (index: Int, bounds: IntRect, leftRadius: Float, rightRadius: Float) -> Unit
    ) = with(Geometry(size)) {
        val k = 1 - KAPPA
        val r = pillRadius
        val bodyTop = y(pill.top, top)
        val bodyBottom = y(pill.bottom, bottom)
        val filletStart = distance(pillNear + r, fillet)
        val filletControl = distance(pillNear + r * k, fillet * k)

        fun bounds(farDistance: Float, y1: Float, y2: Float): IntRect {
            val x = toX(farDistance)
            return IntRect(
                left = minOf(near, x).roundToInt(),
                top = minOf(y1, y2).roundToInt(),
                right = maxOf(near, x).roundToInt(),
                bottom = maxOf(y1, y2).roundToInt()
            )
        }

        // Until the fillets turn concave, the near corners are round like the pill's
        val nearRadius = (y(pill.top + r, top - fillet) - bodyTop).coerceAtLeast(0f)
        val farRadius = lerp(r, radius, progress).coerceAtLeast(0f)
        onRegion(
            0,
            bounds(distance(pillFar, far), bodyTop, bodyBottom),
            if (onRight) farRadius else nearRadius,
            if (onRight) nearRadius else farRadius
        )

        fun fillet(firstIndex: Int, tip: Float, control: Float, base: Float, concave: Boolean) {
            var previousY = tip
            for (i in 0 until FILLET_STRIPS) {
                val nextY = cubic(tip, control, base, base, (i + 1f) / FILLET_STRIPS)
                val middle = cubic(
                    nearDistance, nearDistance, filletControl, filletStart,
                    (i + 0.5f) / FILLET_STRIPS
                )
                val strip = if (concave) bounds(middle, previousY, nextY) else IntRect.Zero
                onRegion(firstIndex + i, strip, 0f, 0f)
                previousY = nextY
            }
        }

        val topTip = y(pill.top + r, top - fillet)
        fillet(1, topTip, y(pill.top + r * k, top - fillet * k), bodyTop, topTip < bodyTop)
        val bottomTip = y(pill.bottom - r, bottom + fillet)
        fillet(
            1 + FILLET_STRIPS, bottomTip, y(pill.bottom - r * k, bottom + fillet * k), bodyBottom,
            bottomTip > bodyBottom
        )
    }
}

private fun cubic(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
    val u = 1 - t
    return u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3
}

private fun DrawScope.drawArcDisc(color: Color, expansion: Float, reveal: Float, onRight: Boolean) {
    val radius = size.minDimension / 2
    if (reveal <= 0f) return
    if (expansion >= 0.999f) {
        drawCircle(color, radius)
        return
    }
    val e = expansion.coerceAtLeast(0f)
    val stroke = lerp(ArcStrokeWidth.toPx(), radius, e)
    val sweep = lerp(ARC_SWEEP, 360f, e) * reveal
    val middle = if (onRight) -45f else -135f
    drawArc(
        color = color,
        startAngle = middle - sweep / 2,
        sweepAngle = sweep,
        useCenter = false,
        topLeft = Offset(stroke / 2, stroke / 2),
        size = Size(size.width - stroke, size.height - stroke),
        style = Stroke(stroke, cap = StrokeCap.Round)
    )
}

@Composable
internal fun EdgeButton(
    icon: ImageVector,
    color: Color,
    iconColor: Color,
    blur: PanelBlur?,
    onRight: Boolean,
    shadowElevation: Dp,
    reveal: () -> Float,
    expandLabel: String,
    clickLabel: String,
    longClickLabel: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val expansion by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow),
        label = "edgeButtonExpansion"
    )
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(EdgeButtonSize)
            .graphicsLayer {
                val s = lerp(1f, reveal().coerceIn(0f, 1f), expansion.coerceIn(0f, 1f))
                scaleX = s
                scaleY = s
                shape = CircleShape
                this.shadowElevation = shadowElevation.toPx() *
                    ((expansion - 0.8f) / 0.2f).coerceIn(0f, 1f) * reveal().coerceIn(0f, 1f)
            }
            .drawBehind {
                val shown = reveal().coerceIn(0f, 1f)
                val activeBlur = blur?.takeIf { it.isActive }
                activeBlur?.drawButton(
                    scope = this,
                    alpha = ((expansion - 0.5f) / 0.5f).coerceIn(0f, 1f) * shown
                )
                drawArcDisc(
                    color = activeBlur?.tint ?: color,
                    expansion = expansion,
                    reveal = shown,
                    onRight = onRight
                )
            }
            .clip(CircleShape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = if (expanded) LocalIndication.current else null,
                onClickLabel = if (expanded) clickLabel else expandLabel,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = { if (expanded) onClick() else expanded = true }
            )
    ) {
        Icon(
            imageVector = icon,
            contentDescription = if (expanded) clickLabel else expandLabel,
            tint = iconColor,
            modifier = Modifier
                .size(22.dp)
                .graphicsLayer {
                    val shown = ((expansion - 0.4f) / 0.6f).coerceAtLeast(0f)
                    alpha = shown.coerceAtMost(1f)
                    scaleX = shown
                    scaleY = shown
                    rotationZ = (1 - shown) * if (onRight) 90f else -90f
                }
        )
    }
}
