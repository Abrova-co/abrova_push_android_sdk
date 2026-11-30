package ir.abrova.push.sdk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ir.abrova.push.sdk.internal.SavedConnection

/**
 * Receiver to restart AbrovaPush service after device boot: the saved connection starts again
 * (after an app update: [AppUpdateReceiver]).
 */
class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "AbrovaPushBootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                Log.d(TAG, "Device booted or app updated - attempting to restart AbrovaPush service")
                SavedConnection.start(context)
            }
        }
    }
}
