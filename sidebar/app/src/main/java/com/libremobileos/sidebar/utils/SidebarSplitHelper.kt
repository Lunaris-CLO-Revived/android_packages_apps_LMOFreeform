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

package com.libremobileos.sidebar.utils

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.UserHandle
import android.util.Log
import com.android.wm.shell.splitscreen.ISidebarSplitController
import com.libremobileos.sidebar.bean.AppInfo

object SidebarSplitHelper {

    private const val TAG = "SidebarSplitHelper"
    private const val SPLIT_ACTION = "com.android.systemui.action.SIDEBAR_SPLIT_LAUNCHER"
    private const val SYSUI_PACKAGE = "com.android.systemui"

    const val SPLIT_POSITION_UNDEFINED = -1
    const val SPLIT_POSITION_TOP_OR_LEFT = 0
    const val SPLIT_POSITION_BOTTOM_OR_RIGHT = 1

    private val clientToken = Binder()
    @Volatile
    private var controller: ISidebarSplitController? = null
    @Volatile
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            controller = ISidebarSplitController.Stub.asInterface(service)
            Log.d(TAG, "SidebarSplitLauncherService connected")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            controller = null
            bound = false
            Log.d(TAG, "SidebarSplitLauncherService disconnected")
        }

        override fun onBindingDied(name: ComponentName) {
            controller = null
            bound = false
            Log.w(TAG, "SidebarSplitLauncherService binding died")
        }
    }

    fun bind(context: Context) {
        if (bound && controller != null) return
        val appContext = context.applicationContext
        val intent = Intent(SPLIT_ACTION).setPackage(SYSUI_PACKAGE)
        runCatching {
            bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure { e ->
            Log.e(TAG, "Failed to bind SidebarSplitLauncherService", e)
            bound = false
        }
    }

    fun beginDragPreview(context: Context): Boolean {
        val service = controller ?: run {
            bind(context)
            return false
        }
        return runCatching {
            service.beginDragPreview(clientToken)
        }.onFailure { e ->
            Log.e(TAG, "beginDragPreview failed", e)
        }.getOrDefault(false)
    }

    fun updateDragTarget(dropPosition: Int) {
        val service = controller ?: return
        runCatching {
            service.updateDragTarget(dropPosition)
        }.onFailure { e ->
            Log.e(TAG, "updateDragTarget failed", e)
        }
    }

    fun commitDrop(context: Context, appInfo: AppInfo, dropPosition: Int): Boolean {
        val service = controller ?: return false
        val launchIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(appInfo.packageName, appInfo.activityName)
            setPackage(appInfo.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val requestCode = (appInfo.packageName.hashCode() * 31) xor appInfo.userId
        val pendingIntent = runCatching {
            PendingIntent.getActivityAsUser(
                context.applicationContext,
                requestCode,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                null,
                UserHandle.of(appInfo.userId)
            )
        }.onFailure { e ->
            Log.e(TAG, "Failed to create PendingIntent for ${appInfo.packageName}", e)
        }.getOrNull() ?: return false

        return runCatching {
            service.commitDrop(pendingIntent, appInfo.userId, null, dropPosition)
        }.onFailure { e ->
            Log.e(TAG, "commitDrop failed for ${appInfo.packageName}", e)
        }.isSuccess
    }

    fun cancelDragPreview() {
        val service = controller ?: return
        runCatching {
            service.cancelDragPreview()
        }.onFailure { e ->
            Log.e(TAG, "cancelDragPreview failed", e)
        }
    }
}
