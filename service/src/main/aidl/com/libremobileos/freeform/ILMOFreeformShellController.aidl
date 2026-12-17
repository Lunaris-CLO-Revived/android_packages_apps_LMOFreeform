package com.libremobileos.freeform;

import android.app.PendingIntent;

/** {@hide} */
@PermissionManuallyEnforced
oneway interface ILMOFreeformShellController {
    void startAppInFreeform(String packageName, String activityName, int userId, int taskId,
                       in PendingIntent pendingIntent, int width, int height, int densityDpi);
    void removeFreeform(String freeformId);
}
