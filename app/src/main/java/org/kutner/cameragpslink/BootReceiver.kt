package org.kutner.cameragpslink

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Check if we have saved cameras using CameraSettingsManager
            val savedCameras = AppSettingsManager.getSavedCameras(context)
            DiagnosticsLog.append(context, "Boot completed (saved cameras: ${savedCameras.size}).")

            if (savedCameras.isNotEmpty()) {
                // Instead of starting the service, show a notification
                val localizedContext = LanguageManager.wrapContext(context)
                NotificationHelper(localizedContext).showBootNotification()
            }
//            val receiver = ComponentName(context, BootReceiver::class.java)
//            context.packageManager.setComponentEnabledSetting(
//                receiver,
//                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
//                PackageManager.DONT_KILL_APP
//            )
        }
        else if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val savedCameras = AppSettingsManager.getSavedCameras(context)
            DiagnosticsLog.append(context, "App updated (saved cameras: ${savedCameras.size}).")

            if (savedCameras.isNotEmpty()) {
                // The update stopped the service and it can't be restarted from here, since
                // location is only granted while the app is in use. Same as after a reboot.
                val localizedContext = LanguageManager.wrapContext(context)
                NotificationHelper(localizedContext).showBootNotification(R.string.notification_updated_message)
            }
        }
    }


}