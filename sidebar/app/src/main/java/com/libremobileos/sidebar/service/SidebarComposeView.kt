package com.libremobileos.sidebar.service

import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BubbleChart
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.zIndex
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo

private val PanelColor = Color.Black
private val PanelContentColor = Color.White
private val ShadowElevation = 8.dp

private val ShadowMargin = 16.dp

internal val PanelVerticalMargin = EdgeFilletRadius + EdgeButtonSize / 2

@Composable
fun SidebarComposeView(
    viewModel: ServiceViewModel,
    open: Boolean,
    pillBounds: () -> Rect?,
    pillColor: Color,
    onOpening: () -> Unit,
    onClosed: () -> Unit,
    launchApp: (AppInfo) -> Unit,
    launchAppInFreeform: (AppInfo) -> Unit,
    closeSidebar: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    var activePopup by remember { mutableStateOf<PopupState?>(null) }
    val bubbleSupported = remember { viewModel.isBubbleSupported }
    val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)

    val columnCount = sharedPrefs.getInt("sidebar_columns", 1)
    val iconSize = sharedPrefs.getInt("sidebar_icon_size", 40)
    val iconPadding = sharedPrefs.getInt("sidebar_icon_padding", 7)
    val columnSpacing = if (columnCount > 1) sharedPrefs.getInt("sidebar_column_spacing", 4) else 0
    val cornerRadius = sharedPrefs.getFloat("sidebar_corner_radius", 24f)
    val backgroundAlpha = sharedPrefs.getFloat("sidebar_background_transparency", 1f)
    val showShadow = sharedPrefs.getBoolean("sidebar_show_shadow", true)
    val blurBackground = sharedPrefs.getBoolean(SidebarService.SIDEBAR_BLUR_BACKGROUND, false)
    val onRight = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1) == 1

    val sidebarAppList by viewModel.sidebarAppListFlow.collectAsState()

    val allItems = buildList {
        sidebarAppList.forEachIndexed { index, appInfo ->
            if (!appInfo.isPinned && index > 0 && sidebarAppList[index - 1].isPinned) {
                add(SidebarItem.Divider)
            }
            add(SidebarItem.App(appInfo))
        }
    }

    val progress = remember { Animatable(0f) }
    var panelPosition by remember { mutableStateOf(Offset.Zero) }
    var pill by remember { mutableStateOf<Rect?>(null) }
    val currentOnOpening by rememberUpdatedState(onOpening)
    val currentOnClosed by rememberUpdatedState(onClosed)
    LaunchedEffect(open) {
        withFrameNanos {}
        pillBounds()?.let { pill = it }
        if (open) {
            withFrameNanos {}
            currentOnOpening()
            progress.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 300f))
        } else {
            activePopup = null
            progress.animateTo(0f, tween(300, easing = FastOutSlowInEasing))
            currentOnClosed()
        }
    }

    val cutout = WindowInsets.displayCutout
    val layoutDirection = LocalLayoutDirection.current
    val edgeInset = with(density) {
        (if (onRight) cutout.getRight(this, layoutDirection) else cutout.getLeft(this, layoutDirection))
            .toDp()
    }
    val panelColor = PanelColor.copy(alpha = backgroundAlpha)
    val panelBlur = rememberPanelBlur(blurBackground, PanelColor, backgroundAlpha)
    val shadowElevation = if (showShadow) ShadowElevation else 0.dp
    val contentWidth = (iconSize + iconPadding * 2) * columnCount +
        columnSpacing * (columnCount - 1) + 8

    fun Density.panelShape(size: Size) = EdgePanelShape(
        progress = progress.value,
        onRight = onRight,
        fillet = EdgeFilletRadius.toPx(),
        corner = cornerRadius.dp.toPx(),
        pill = pill?.translate(-panelPosition)
            ?: Rect(Offset(if (onRight) size.width else 0f, size.height / 2), 0f)
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.absolutePadding(
            left = if (onRight) ShadowMargin else 0.dp,
            right = if (onRight) 0.dp else ShadowMargin
        )
    ) {
        Box {
            Box(
                modifier = Modifier
                    .padding(vertical = EdgeButtonSize / 2)
                    .onGloballyPositioned { panelPosition = it.positionInWindow() }
                    .graphicsLayer {
                        alpha = if (pill == null && progress.value == 0f) 0f else 1f
                        shape = panelShape(size)
                        clip = true
                        this.shadowElevation = shadowElevation.toPx() * progress.value.coerceIn(0f, 1f)
                    }
                    .drawBehind {
                        val shown = (progress.value * 2.5f).coerceIn(0f, 1f)
                        val activeBlur = panelBlur?.takeIf { it.isActive }
                        activeBlur?.drawPanel(this, panelShape(size), alpha = shown)
                        val reach = size.maxDimension
                        drawRect(
                            color = lerp(pillColor, activeBlur?.tint ?: panelColor, shown),
                            topLeft = Offset(-reach, -reach),
                            size = Size(size.width + reach * 2, size.height + reach * 2)
                        )
                    }
                    .padding(vertical = EdgeFilletRadius)
                    .absolutePadding(
                        left = if (onRight) 0.dp else edgeInset,
                        right = if (onRight) edgeInset else 0.dp
                    )
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columnCount),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(columnSpacing.dp),
                    verticalArrangement = Arrangement.spacedBy(columnSpacing.dp),
                    modifier = Modifier
                        .width(contentWidth.dp)
                        .heightIn(min = (iconSize + iconPadding * 2 + 16).dp)
                        .graphicsLayer {
                            val hidden = 1 - progress.value
                            translationX = size.width * if (onRight) hidden else -hidden
                            alpha = ((progress.value - 0.3f) / 0.7f).coerceIn(0f, 1f)
                        }
                ) {
                    items(
                        items = allItems,
                        span = { item ->
                            GridItemSpan(if (item is SidebarItem.Divider) maxLineSpan else 1)
                        }
                    ) { item ->
                        SidebarItemView(
                            item = item,
                            iconSize = iconSize,
                            iconPadding = iconPadding,
                            launchApp = launchApp,
                            onLongPressed = { popup -> activePopup = popup }
                        )
                    }
                }
            }

            EdgeButton(
                icon = Icons.Outlined.Widgets,
                color = panelColor,
                iconColor = PanelContentColor,
                blur = panelBlur,
                onRight = onRight,
                shadowElevation = shadowElevation,
                reveal = { (progress.value - 0.5f) / 0.5f },
                expandLabel = stringResource(R.string.sidebar_expand_button),
                clickLabel = stringResource(R.string.sidebar_all_apps),
                longClickLabel = stringResource(R.string.sidebar_settings_description),
                onClick = { launchAppInFreeform(viewModel.allAppActivity) },
                onLongClick = {
                    viewModel.openSidebarSettings()
                    closeSidebar()
                },
                modifier = Modifier
                    .align(if (onRight) AbsoluteAlignment.BottomRight else AbsoluteAlignment.BottomLeft)
                    .absolutePadding(
                        left = if (onRight) 0.dp else EdgeButtonGap,
                        right = if (onRight) EdgeButtonGap else 0.dp
                    )
            )
        }
    }

    activePopup?.let { popup ->
        LaunchModePopup(
            anchorBounds = popup.anchorBounds,
            onRight = onRight,
            gap = (iconPadding + 12).dp,
            bubbleSupported = bubbleSupported,
            onDismiss = { activePopup = null },
            onLaunchFreeform = {
                launchAppInFreeform(popup.appInfo)
                activePopup = null
                closeSidebar()
            },
            onLaunchFullscreen = {
                val intent: Intent? = context.packageManager
                    .getLaunchIntentForPackage(popup.appInfo.packageName)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
                activePopup = null
                closeSidebar()
            },
            onLaunchBubble = {
                viewModel.launchAsBubble(popup.appInfo)
                activePopup = null
                closeSidebar()
            }
        )
    }
}

private data class PopupState(
    val appInfo: AppInfo,
    val anchorBounds: IntRect
)

@Composable
private fun SidebarItemView(
    item: SidebarItem,
    iconSize: Int,
    iconPadding: Int,
    launchApp: (AppInfo) -> Unit,
    onLongPressed: (PopupState) -> Unit
) {
    Box(
        modifier = Modifier.padding(iconPadding.dp),
        contentAlignment = Alignment.Center
    ) {
        when (item) {
            is SidebarItem.App -> {
                var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
                Image(
                    painter = rememberDrawablePainter(item.appInfo.icon),
                    contentDescription = item.appInfo.label,
                    modifier = Modifier
                        .size(iconSize.dp)
                        .onGloballyPositioned { coordinates = it }
                        .combinedClickable(
                            onClick = { launchApp(item.appInfo) },
                            onLongClick = {
                                coordinates?.takeIf { it.isAttached }?.let {
                                    val bounds = it.boundsInWindow().roundToIntRect()
                                    onLongPressed(PopupState(item.appInfo, bounds))
                                }
                            }
                        )
                )
            }
            is SidebarItem.Divider -> {
                HorizontalDivider(
                    color = PanelContentColor.copy(alpha = 0.24f),
                    modifier = Modifier.width(iconSize.dp)
                )
            }
        }
    }
}

@Composable
private fun LaunchModePopup(
    anchorBounds: IntRect,
    onRight: Boolean,
    gap: Dp,
    bubbleSupported: Boolean,
    onDismiss: () -> Unit,
    onLaunchFreeform: () -> Unit,
    onLaunchFullscreen: () -> Unit,
    onLaunchBubble: () -> Unit
) {
    val gapPx = with(LocalDensity.current) { gap.roundToPx() }
    val positionProvider = remember(anchorBounds, onRight, gapPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                parentBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ) = IntOffset(
                x = if (onRight) {
                    anchorBounds.left - gapPx - popupContentSize.width
                } else {
                    anchorBounds.right + gapPx
                },
                y = anchorBounds.center.y - popupContentSize.height / 2
            )
        }
    }

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismiss
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .width(180.dp)
                .zIndex(10f)
        ) {
            PopupMenuRow(
                icon = Icons.Outlined.OpenInNew,
                label = stringResource(R.string.sidebar_launch_freeform),
                isFirst = true,
                isLast = !bubbleSupported,
                onClick = onLaunchFreeform
            )
            PopupMenuRow(
                icon = Icons.Outlined.OpenInFull,
                label = stringResource(R.string.sidebar_launch_fullscreen),
                isFirst = false,
                isLast = !bubbleSupported,
                onClick = onLaunchFullscreen
            )
            if (bubbleSupported) {
                PopupMenuRow(
                    icon = Icons.Outlined.BubbleChart,
                    label = stringResource(R.string.sidebar_launch_bubble),
                    isFirst = false,
                    isLast = true,
                    onClick = onLaunchBubble
                )
            }
        }
    }
}

@Composable
private fun PopupMenuRow(
    icon: ImageVector,
    label: String,
    isFirst: Boolean,
    isLast: Boolean,
    onClick: () -> Unit
) {
    val topRadius = if (isFirst) 16.dp else 4.dp
    val bottomRadius = if (isLast) 16.dp else 4.dp
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(
            topStart = topRadius, topEnd = topRadius,
            bottomStart = bottomRadius, bottomEnd = bottomRadius
        ),
        color = MaterialTheme.colorScheme.surfaceBright,
        shadowElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

private sealed class SidebarItem {
    data class App(val appInfo: AppInfo) : SidebarItem()
    data object Divider : SidebarItem()
}
