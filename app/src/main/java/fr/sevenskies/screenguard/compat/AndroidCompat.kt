package fr.sevenskies.screenguard.compat

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build

/**
 * Android 12/12L compatibility while retaining the Android 15 target SDK.
 * The signature permission authenticates app-private broadcasts even on
 * Android versions that do not support RECEIVER_NOT_EXPORTED.
 */
object AndroidCompat {
    private fun internalPermission(context: Context) =
        context.packageName + ".permission.INTERNAL_BROADCAST"

    fun startSpecialUseForeground(service: Service, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            // Explicitly pass NONE instead of the API 34-only manifest flag.
            service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)
        }
    }

    /** Only protected, OS-originated wake/unlock broadcasts. */
    fun registerWakeReceiver(context: Context, receiver: BroadcastReceiver) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    fun registerInternalReceiver(context: Context, receiver: BroadcastReceiver, action: String) {
        val filter = IntentFilter(action)
        val permission = internalPermission(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, permission, null, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, permission, null)
        }
    }

    fun sendInternalBroadcast(context: Context, action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName), internalPermission(context))
    }

    fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) return false
        return context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    }
}
