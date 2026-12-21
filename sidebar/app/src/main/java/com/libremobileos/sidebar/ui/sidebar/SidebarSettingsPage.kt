/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */
 
package com.libremobileos.sidebar.ui.sidebar

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.android.settingslib.spa.framework.theme.SettingsDimension
import com.android.settingslib.spa.framework.theme.SettingsRadius
import com.android.settingslib.spa.framework.theme.SettingsSpace
import com.android.settingslib.spa.framework.theme.isSpaExpressiveEnabled
import com.android.settingslib.spa.widget.preference.MainSwitchPreference
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel
import com.android.settingslib.spa.widget.preference.SwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreferenceModel
import com.android.settingslib.spa.widget.scaffold.SettingsScaffold
import com.libremobileos.sidebar.utils.BubbleHelper
import com.libremobileos.sidebar.utils.toKey
import com.android.settingslib.spa.widget.ui.CategoryTitle
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.bean.SidebarAppInfo
import com.libremobileos.sidebar.service.SidebarMonitorService
import com.libremobileos.sidebar.ui.sidebar.SidebarSettingsViewModel.Companion.FREEFORM_BUTTON_MODE
import com.libremobileos.sidebar.ui.sidebar.SidebarSettingsViewModel.Companion.FREEFORM_GESTURE_MODE

@Composable
fun SidebarSettingsPage(
    viewModel: SidebarSettingsViewModel
) {
    val context = LocalContext.current
    val mainChecked = rememberSaveable { mutableStateOf(viewModel.getSidebarEnabled()) }
    val sidebarApps by viewModel.appListFlow.collectAsState()

    SettingsScaffold(
        title = stringResource(R.string.sidebar_label),
        actions = {
            IconButton(onClick = {
                val intent = Intent(context, SidebarCustomizationActivity::class.java)
                context.startActivity(intent)
            }) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = stringResource(R.string.sidebar_customization_title)
                )
            }
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = paddingValues
        ) {
            item(key = "preferences") {
                SidebarPreferences(viewModel, mainChecked)
            }
            if (mainChecked.value) {
                sidebarAppList(viewModel, sidebarApps)
            }
        }
    }
}

@Composable
private fun SidebarPreferences(
    viewModel: SidebarSettingsViewModel,
    mainChecked: MutableState<Boolean>
) {
    val context = LocalContext.current
    Column {
        MainSwitchPreference(object : SwitchPreferenceModel {
            override val title = stringResource(R.string.enable_sideline)
            override val checked = { mainChecked.value }
            override val changeable = { viewModel.isEnabled }
            override val onCheckedChange: (Boolean) -> Unit = {
                mainChecked.value = it
                viewModel.setSidebarEnabled(it)
                val intent = Intent(context, SidebarMonitorService::class.java)
                if (it || viewModel.getAutoEnableSelectedAppsEnabled()) {
                    context.startService(intent)
                } else {
                    context.stopService(intent)
                }
            }
        })

        val autoEnableChecked = remember { mutableStateOf(viewModel.getAutoEnableSelectedAppsEnabled()) }
        val autoEnableSummary = stringResource(R.string.sidebar_auto_enable_selected_apps_summary)
        SwitchPreference(
            model = object : SwitchPreferenceModel {
                override val title = stringResource(R.string.sidebar_auto_enable_selected_apps)
                override val summary = { autoEnableSummary }
                override val checked = { autoEnableChecked.value }
                override val changeable = { viewModel.isEnabled }
                override val onCheckedChange: (Boolean) -> Unit = {
                    autoEnableChecked.value = it
                    viewModel.setAutoEnableSelectedAppsEnabled(it)
                    val intent = Intent(context, SidebarMonitorService::class.java)
                    if (it || mainChecked.value) {
                        context.startService(intent)
                    } else {
                        context.stopService(intent)
                    }
                }
            }
        )

        if (viewModel.isLaunchModeConfigurable) {
            ModePreference(
                title = stringResource(R.string.sidebar_launch_mode),
                options = listOf(
                    BubbleHelper.LAUNCH_MODE_FREEFORM to stringResource(R.string.sidebar_launch_freeform),
                    BubbleHelper.LAUNCH_MODE_BUBBLE to stringResource(R.string.sidebar_launch_bubble)
                ),
                mode = viewModel.getLaunchMode(),
                onModeChange = { viewModel.setLaunchMode(it) }
            )
        }

        var freeformControlMode by rememberSaveable {
            mutableStateOf(viewModel.getFreeformControlMode())
        }
        ModePreference(
            title = stringResource(R.string.sidebar_freeform_control_mode),
            options = listOf(
                FREEFORM_GESTURE_MODE to stringResource(R.string.sidebar_freeform_control_gesture),
                FREEFORM_BUTTON_MODE to stringResource(R.string.sidebar_freeform_control_button)
            ),
            mode = freeformControlMode,
            onModeChange = {
                freeformControlMode = it
                viewModel.setFreeformControlMode(it)
            }
        )

        if (freeformControlMode == FREEFORM_GESTURE_MODE) {
            SidebarSettingSwitch(
                title = stringResource(R.string.sidebar_freeform_swipe_minimize),
                summary = stringResource(R.string.sidebar_freeform_swipe_minimize_summary),
                isChecked = viewModel.isSwipeMinimizeEnabled(),
                onCheckedChange = { viewModel.setSwipeMinimizeEnabled(it) }
            )
        }

        if (autoEnableChecked.value) {
            val perAppConfigSummary = stringResource(R.string.sidebar_per_app_config_summary)
            Preference(
                model = object : PreferenceModel {
                    override val title = stringResource(R.string.sidebar_per_app_config)
                    override val summary = { perAppConfigSummary }
                    override val onClick = {
                        val intent = Intent(context, SidebarPerAppConfigActivity::class.java)
                        context.startActivity(intent)
                    }
                }
            )
        }

        if (mainChecked.value) {
            SidebarSettingSwitch(
                title = stringResource(R.string.sidebar_predicted_apps),
                summary = stringResource(R.string.sidebar_predicted_apps_summary),
                isChecked = viewModel.isPredictedAppsEnabled(),
                onCheckedChange = { viewModel.setPredictedAppsEnabled(it) }
            )
        }
    }
}

@Composable
fun ModePreference(
    title: String,
    options: List<Pair<String, String>>,
    mode: String,
    onModeChange: (String) -> Unit
) {
    var selectedMode by rememberSaveable { mutableStateOf(mode) }
    var showDialog by remember { mutableStateOf(false) }
    Preference(
        model = object : PreferenceModel {
            override val title = title
            override val summary = {
                options.firstOrNull { it.first.equals(selectedMode, ignoreCase = true) }?.second
                    ?: options.first().second
            }
            override val onClick = { showDialog = true }
        }
    )
    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(title) },
            text = {
                Column {
                    options.forEach { (value, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedMode = value
                                    onModeChange(value)
                                    showDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedMode.equals(value, ignoreCase = true),
                                onClick = null
                            )
                            Text(label, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = {}
        )
    }
}

private fun LazyListScope.sidebarAppList(
    viewModel: SidebarSettingsViewModel,
    sidebarApps: List<SidebarAppInfo>
) {
    if (sidebarApps.isEmpty()) return
    item(key = "app_list_title") {
        Box(modifier = Modifier.padding(horizontal = appListPadding)) {
            CategoryTitle(stringResource(R.string.sidebar_app_setting_label))
        }
    }
    itemsIndexed(
        items = sidebarApps,
        key = { _, appInfo -> appInfo.toKey() }
    ) { index, appInfo ->
        Box(modifier = Modifier.appListItem(index == 0, index == sidebarApps.lastIndex)) {
            SidebarAppListItem(
                appInfo = appInfo,
                onCheckedChange = { isChecked ->
                    if (isChecked) {
                        viewModel.addPinnedApp(appInfo)
                    } else {
                        viewModel.deletePinnedApp(appInfo)
                    }
                }
            )
        }
    }
}

private val appListPadding: Dp
    get() = if (isSpaExpressiveEnabled) SettingsSpace.small1 else 0.dp

/** Styles a lazy list item like the ones of a SPA Category, which can't hold lazy items itself. */
@Composable
private fun Modifier.appListItem(isFirst: Boolean, isLast: Boolean): Modifier {
    if (!isSpaExpressiveEnabled) return this
    val top = if (isFirst) SettingsRadius.large2 else SettingsRadius.extraSmall2
    val bottom = if (isLast) SettingsRadius.large2 else SettingsRadius.extraSmall2
    return padding(horizontal = appListPadding)
        .padding(bottom = SettingsSpace.extraSmall1)
        .clip(RoundedCornerShape(top, top, bottom, bottom))
        .background(MaterialTheme.colorScheme.surfaceBright)
}

@Composable
fun SidebarAppListItem(
    appInfo: SidebarAppInfo,
    onCheckedChange: (Boolean) -> Unit
) {
    val predictedSummary = stringResource(R.string.sidebar_app_suggested_summary)
    SwitchPreference(
        model = object : SwitchPreferenceModel {
            override val title = appInfo.label
            override val summary = {
                if (appInfo.isPredicted) predictedSummary else ""
            }
            override val icon = @Composable {
                Image(
                    painter = rememberDrawablePainter(appInfo.icon),
                    contentDescription = appInfo.label,
                    modifier = Modifier.size(SettingsDimension.appIconItemSize)
                )
            }
            override val checked = { appInfo.isPinned }
            override val onCheckedChange = onCheckedChange
        },
    )
}

@Composable
fun SidebarSettingSwitch(
    title: String,
    summary: String?,
    isChecked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    var myChecked = rememberSaveable { mutableStateOf(isChecked) }
    SwitchPreference(
        model = object : SwitchPreferenceModel {
            override val title = title
            override val summary = { summary ?: "" }
            override val checked = { myChecked.value }
            override val onCheckedChange: (Boolean) -> Unit = {
                myChecked.value = it
                onCheckedChange(it)
            }
        },
    )
}
