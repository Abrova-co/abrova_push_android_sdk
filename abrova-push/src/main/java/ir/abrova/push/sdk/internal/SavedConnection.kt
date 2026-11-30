package ir.abrova.push.sdk.internal

import android.content.Context
import android.content.Intent
import android.os.Build
import ir.abrova.push.sdk.AbrovaPushConfig
import ir.abrova.push.sdk.AbrovaPushService
import ir.abrova.push.sdk.Log

/**
 * The connection as it was last registered, read from the phone. For a process in which the app has not started Push:
 * Android started the service again after stopping the process, the app was updated, or the phone was restarted.
 */
internal object SavedConnection {
    private const val TAG = "SavedConnection"
    private const val PREFS_NAME = "abrova_push_prefs"

    /** Gives the saved settings to the service. False: never registered, or unregistered. */
    fun restore(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString("apiKey", null)
        val deviceId = prefs.getString("device_id", null)
        // Set by the first registration; missing = saved by a version that did not write it.
        if (apiKey == null || deviceId == null || !prefs.getBoolean("service_enabled", true)) return false
        // init() alone saves the key; the server's address comes with the first registration
        val host = prefs.getString("pnHost", null)
        if (host.isNullOrEmpty()) return false

        val config = AbrovaPushConfig(
            apiKey = apiKey,
            notificationIcon = prefs.getString("notificationIcon", null),
            showServiceNotification = prefs.getBoolean("showServiceNotification", true),
            wrapperSdkName = prefs.getString("wrapperSdkName", null),
            wrapperSdkVersion = prefs.getString("wrapperSdkVersion", null),
            sendDiagnostics = prefs.getBoolean("sendDiagnostics", true)
        )
        config.updatePushConfig(
            host = host,
            port = prefs.getInt("pnPort", config.pushPort),
            secure = prefs.getBoolean("pnSecure", config.pushSecure),
            token = prefs.getString("pnToken", null)
        )

        AbrovaPushService.config = config
        AbrovaPushService.deviceId = deviceId
        // Server-provided appId (projectId-based); the key's prefix for installs saved before it existed
        AbrovaPushService.appId = prefs.getString("appId", null) ?: apiKey.take(16)
        AbrovaPushService.appIdentifier = prefs.getString("appIdentifier", null) ?: context.packageName
        AbrovaPushService.subscriptionId = prefs.getString("subscription_id", null)
        return true
    }

    /** Restores and starts the service. Never throws. */
    fun start(context: Context) {
        if (!restore(context)) {
            Log.d(TAG, "AbrovaPush not configured - service not started")
            return
        }
        val intent = Intent(context, AbrovaPushService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            Log.d(TAG, "AbrovaPush service restarted")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restart AbrovaPush service: ${e.message}")
        }
    }
}
